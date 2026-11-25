# HookRelay Delivery Engine — Phase 3 Step 6 Documentation

This document describes the durable retry lifecycle and customer-visible dead-letter handling
implemented in Phase 3 Step 6 of HookRelay's delivery engine. It complements the step prompts in
`docs/PHASE_3_WEBHOOK_DELIVERY_ENGINE.md` and the engineering rules in `AGENTS.md`.

## 1. Overview

A delivery represents one event destined for one endpoint. After fan-out creates a delivery record
(PENDING), a delivery worker claims it, performs an HTTPS POST to the endpoint, and persists the
result. Transient failures are retried on a bounded backoff schedule persisted in PostgreSQL.
Permanent failures and exhausted retry budgets transition the delivery to `DEAD_LETTERED`, which is
HookRelay's customer-visible dead-letter queue (DLQ), stored in PostgreSQL and independent of
RabbitMQ's broker-level DLQ.

## 2. Delivery state machine

```
PENDING
   |
   v
IN_PROGRESS
   |
   +-- Success -------> DELIVERED        (terminal)
   |
   +-- Retryable -----> RETRY_SCHEDULED
   |                         |
   |                         v
   |                    IN_PROGRESS      (reclaimed after backoff elapses)
   |
   +-- Permanent -----> DEAD_LETTERED    (terminal)
   |
   +-- Exhausted -----> DEAD_LETTERED    (terminal)
   |
   +-- Horizon expiry --> DEAD_LETTERED  (terminal)
```

`CANCELLED` is used for endpoint deletion/lifecycle reconciliation (Step 7) and is also terminal.

Legal transitions are enforced by `DeliveryStatus.canTransitionTo()` and by database constraints
(V10–V11). Terminal states (`DELIVERED`, `DEAD_LETTERED`, `CANCELLED`) cannot be overwritten by a
stale worker; lease fencing (`lease_token`) prevents a stale completion from corrupting a newer
state.

## 3. Retry classification

<!-- coderabbit-ai-generated:v1 -->

<!-- coderabbit-ai-generated-section:v1:cc05c90b86ec34a26c8f8474ef5eda66a7d5f545be201ab25621a3f792a1803c -->

The transport classifies HTTP responses and transport failures once, at its boundary
(`TransportException.classify` is the single classification table; its Javadoc lists every
category). For DNS failures, a timeout, executor rejection, or interruption in the cause chain
selects a dedicated code; every DNS failure is retryable. The worker uses that classification to
apply the following policy:

| Result                             | Behaviour                                    |
|------------------------------------|----------------------------------------------|
| HTTP 2xx                           | Success (`DELIVERED`)                        |
| HTTP 408                           | Retry (`HTTP_408`)                           |
| HTTP 429                           | Retry (`HTTP_429`); bounded `Retry-After` honored |
| HTTP 5xx                           | Retry (`HTTP_5XX`)                           |
| Connect, TLS handshake, read or connection-pool timeout | Retry (`TIMEOUT`)       |
| Connection refused/reset, no route, no or malformed response, other network I/O | Retry (`TRANSPORT_FAILURE`) |
| SSRF policy violation              | Permanent (`SSRF_REJECTED`) — not retried    |
| DNS lookup timeout                 | Retry (`DNS_TIMEOUT`)                        |
| DNS lookup interrupted             | Retry (`DNS_INTERRUPTED`)                    |
| DNS executor capacity unavailable  | Retry (`DNS_CAPACITY_UNAVAILABLE`)            |
| Any other DNS failure (NXDOMAIN and SERVFAIL are indistinguishable) | Retry (`DNS_FAILURE`) |
| Peer EOF or connection reset during the TLS handshake | Retry (`TRANSPORT_FAILURE`) |
| TLS I/O error after the handshake  | Retry (`TRANSPORT_FAILURE`)                  |
| Untrusted or invalid certificate, hostname mismatch, or handshake alert | Permanent (`TLS_FAILURE`) |
| Other HTTP 4xx (and any other non-2xx status) | Permanent failure (`HTTP_4XX`)    |
| HTTP 3xx                           | Not followed; permanent failure (`HTTP_3XX`) |
| Signing secret undecryptable, signing unconfigured, or signer rejects the secret (preflight) | Claim released; retry in 60 s (`SIGNING_UNAVAILABLE`); no attempt consumed |
| Frozen fan-out body missing (preflight) | Claim released; dead-letter at once (`FANOUT_BODY_MISSING`); no attempt consumed |
| Any other preflight exception (for example endpoint deleted after the claim) | Claim released; retry in 60 s (`PREFLIGHT_FAILED`); no attempt consumed |
| Max attempts exhausted             | Dead-letter (`DEAD_LETTERED`)                |
| Retry horizon exceeded             | Dead-letter (`DEAD_LETTERED`)                |

SSRF rejections, TLS certificate or hostname verification failures, and TLS handshake alerts
are permanent. Every DNS failure is retryable: the JDK exposes no DNS response code, so a resolver
incident (SERVFAIL/EAI_AGAIN) cannot be told apart from a name that no longer exists (NXDOMAIN), and
a dead name now reaches `DEAD_LETTERED` (with `last_error_code=DNS_FAILURE`) through the retry
budget instead of after one attempt. Only a final 2xx response (including 202/204) marks a delivery
delivered.

`Retry-After` is honoured only on retryable responses (408, 429, 5xx). The transport accepts 1 to
19 ASCII digits of delta-seconds or an RFC 1123 HTTP date; any other value, and any value at or
before the send instant, is ignored. A hint beyond 24 hours is clamped to 24 hours (a transport
sanity bound; `RetryScheduler` then clamps it to the policy maximum). Parsing never throws, so the
real HTTP status and its error code are always recorded.

The `HTTP_*` reason codes are recorded as the attempt's `error_code` and the delivery's
`last_error_code`; a 2xx response has none. When the response body cannot be read, the outcome
still follows the status code and the reason code is `RESPONSE_READ_FAILED`.

### Preflight failures

Before it starts an attempt, the worker loads the frozen fan-out body and the endpoint's signing
secret and signs the request (preflight). When preflight fails, `DeliveryWorker` releases the
claim at once through `DeliveryStore.releasePreflightFailure` instead of letting the exception
escape, which used to hold the lease for 60 s and end in `LEASE_EXPIRED` recovery every cycle:

- The release is fenced like every other mutation: it needs the live lease token and an
  `IN_PROGRESS` row, it is project-scoped, and it is refused when a `STARTED` attempt exists.
- No attempt row is written and `attempt_count`/`cycle_attempt_count` are unchanged; a platform
  fault never spends the customer's attempt budget.
- Retryable preflight codes reschedule the delivery 60 s later. When that time lies after the
  cycle deadline, the delivery is dead-lettered with the same code, so the final reason names the
  preflight failure. `FANOUT_BODY_MISSING` dead-letters immediately, because the body is frozen
  in the same transaction as the delivery row and its absence means data loss.
- While a delivery waits for its next try, `deliveries.last_error_code` shows the preflight code.
- Every preflight failure increments the counter `hookrelay.delivery.preflight_failures` with the
  bounded tag `reason` (one of the three codes above; the name is provisional until the metrics
  catalogue). The WARN/ERROR log line carries the project, delivery and endpoint (or event) ids
  and the exception class only; exception messages are not logged because decoding and
  decryption failures may describe secret material.
- Exceptions after `startAttempt` still propagate and are handled by lease recovery, because an
  HTTP request may already have been sent.

<!-- /coderabbit-ai-generated:v1 -->

## 4. Exponential backoff and retry scheduling

`RetryScheduler` computes `next_attempt_at` using exponential backoff with equal jitter:

- For attempt number `n` (1-based): `cap = min(maxSeconds, baseSeconds * 2^(n-1))`
- Equal jitter: delay uniformly from `[cap/2, cap]`
- Retry-After: clamped to `maxSeconds`, combined as `max(jittered, retryAfterClamped)`
- Past Retry-After dates contribute zero delay (jittered backoff used)
- The cycle deadline caps the schedule; attempts beyond it are dead-lettered

### Current retry policy values

| Policy value               | Current value |
|----------------------------|-----------|
| Base backoff               | 10 s      |
| Maximum backoff            | 1 h (3600 s) |
| Max attempts per cycle     | 8         |
| Cycle deadline             | 24 h      |
| Jitter                     | equal jitter `[cap/2, cap]` |

The jitter source is injectable (`RetryScheduler(int, int, Duration, Random)`) for deterministic
tests; the default uses `ThreadLocalRandom.current()`. The backoff calculation is overflow-safe:
it scales iteratively and stops once the value reaches `maxSeconds`, so very large attempt numbers
cannot overflow `long`.

Retry schedules are persisted in `deliveries.next_attempt_at`. Workers never sleep while waiting
for retry times; the dispatcher polls due deliveries via `listDue`.

## 5. Persistent customer-visible DLQ

HookRelay's customer-visible DLQ is logically separate from RabbitMQ's broker-level dead-letter
exchange. It is represented by PostgreSQL rows in `DEAD_LETTERED` plus attempt/cycle history.

A delivery transitions to `DEAD_LETTERED` when:
1. A permanent failure occurs (most 4xx, SSRF rejection, unknown host, TLS verification failure,
   or invalid destination).
2. Retry attempts are exhausted (cycle attempt count reaches `max_attempts`).
3. The retry horizon (cycle deadline) is exceeded.

Terminal transitions are persisted atomically in a single database transaction via
`DeliveryStore.finishAttempt`. Dead-lettered deliveries:
- Are never automatically reclaimed (excluded from `listDue` and `claim`).
- Preserve the original event and endpoint references (foreign keys survive endpoint soft-delete).
- Retain failure category (`last_error_code`), final HTTP status, terminal timestamp, and attempt
  history.
- Retain project/tenant ownership (all queries are project-scoped).
- Are idempotent under concurrent terminalization (`finishAttempt` returns `false` on duplicate).

No sensitive response headers, plaintext secrets, or unbounded response bodies are persisted.
`response_body` is written as NULL for the MVP.

## 6. Crash and lease recovery

- Workers claim deliveries with `FOR UPDATE SKIP LOCKED` and a random `lease_token`; the lease has
  an expiry (`lease_expires_at`).
- `recoverExpired` marks leases past their expiry as having an unknown outcome and reschedules the
  delivery, fencing stale completions.
- Preflight failures do not wait for lease expiry: `releasePreflightFailure` clears the lease at
  once (see "Preflight failures" in section 3).
- `expireHorizon` transitions PENDING/RETRY_SCHEDULED deliveries whose cycle deadline has passed to
  `DEAD_LETTERED`.
- Retry schedules survive application restarts because `next_attempt_at` is persisted in
  PostgreSQL.
- No database transaction is held open during an external HTTP request.

## 7. Concurrency and failure recovery guarantees

- Lease fencing: a stale worker cannot overwrite a newer terminal or scheduled state.
- `finishAttempt` checks the lease token before mutating; stale completions are rejected.
- `DELIVERED`/`DEAD_LETTERED`/`CANCELLED` cannot be transitioned out of.
- Concurrent workers claiming the same delivery: only one succeeds (`SKIP LOCKED` + lease token).
- Duplicate terminalization is idempotent (`finishAttempt` returns `false` the second time).
- Endpoint disable/delete excludes the delivery from `listDue` (via endpoint predicate) but retains
  history.
- All state mutations respect project/tenant isolation (project-scoped queries and FKs).

HookRelay provides at-least-once delivery, not exactly-once. A small window exists in which a
delivery may be attempted more than once (e.g., worker crash after HTTP success but before
persisting the result). Consumers should deduplicate by delivery ID.

## 8. Operational configuration

Configuration lives in `DeliveryDispatcherProperties` (prefix `hookrelay.delivery.dispatcher`).
The dispatcher is disabled by default (`hookrelay.delivery.dispatcher.enabled=false`) and must be
explicitly enabled.

Key settings:
- `hookrelay.delivery.dispatcher.enabled` — enable workers (default: false). `application.yml`
  binds it to the `DELIVERY_DISPATCHER_ENABLED` environment variable.

Startup rule (fail fast): when the dispatcher is enabled, the application refuses to start unless
`hookrelay.signing.encryption-key` (`SIGNING_ENCRYPTION_KEY`, a base64-encoded 256-bit key) is
configured. `DeliveryDispatcherStartupValidator` aborts context startup with an
`IllegalStateException` that names the key; the message never contains key material. Without
this rule the process would report healthy while every delivery failed for lack of a signing key.
With the dispatcher disabled, no dispatcher, worker, signer or validator bean exists and a blank
key is still accepted at startup; endpoint creation and secret rotation then fail with
`SigningUnavailableException`, as before.

## 9. Known limitations

- At-least-once delivery: a delivery may be attempted more than once in failure scenarios.
- Replay of dead-lettered deliveries is Step 7 work and is not implemented in this step.
- No customer-facing DLQ API yet (Step 8).
- `response_body` is not captured by default (NULL); diagnostic capture is opt-in and bounded.
- Endpoint disable pauses queued work; re-enable resumes without resetting budgets.

## 10. Executed end-to-end verification

`backend/src/test/java/com/hookrelay/delivery/EndToEndDeliveryIntegrationTest.java` is the
executed proof of the delivery pipeline described above. It is tagged `e2e` and runs in the
`e2eTest` task, which `./gradlew check` depends on. The test boots the application with outbox
scheduling, fan-out and the dispatcher enabled against Testcontainers PostgreSQL and RabbitMQ,
ingests events with a real `POST /v1/events`, and lets the scheduled outbox publisher, the
RabbitMQ fan-out consumer, the dispatcher, the worker and the SSRF-safe transport deliver them
over real TLS to an in-process loopback receiver. Nothing in the pipeline is mocked. The only
test seams are the test DNS resolver, the loopback receiver address policy and the test trust
bundle described in [`testing.md`](testing.md).

| Scenario | Proven outcome |
|---|---|
| Receiver answers `200` | `DELIVERED` within 30 s of ingestion; one `SUCCEEDED` attempt with HTTP 200 and no error code; cycle 0 terminal `DELIVERED`; outbox row `PUBLISHED`; fan-out recipient count 1. The captured request is `POST /hook HTTP/1.1` with `Host` and SNI `receiver.test`, `Content-Type: application/json`, `webhook-id` equal to the delivery id, a fresh `webhook-timestamp` and one `v1` signature; its body is the frozen fan-out body. |
| Two endpoints, one event | Each delivery's signature verifies with its own endpoint's secret and fails with the other's. |
| Receiver answers `410` | `DEAD_LETTERED` with `HTTP_4XX` after exactly one `PERMANENT_FAILURE` attempt and one request. |
| Receiver answers `503`, then `200` | `RETRY_SCHEDULED` with `HTTP_5XX` and a persisted `next_attempt_at`, then `DELIVERED` on attempt 2; both requests carry the same `webhook-id` and body. |

The test verifies every signature with its own JDK HMAC-SHA256 code written from
[`receiving-webhooks.md`](receiving-webhooks.md) sections 4 and 5, never with the production
signer. Run against the code before remediation step R1.2, the same test fails: every delivery is
dead-lettered with `TLS_FAILURE` (audit finding C-01).

The Compose smoke test (`scripts/verify-compose.py --fanout`) still stops at a committed `PENDING`
delivery because the Compose stack has no receiver. Remediation step R7.3 adds a receiver
container to it.

## 11. Files affected

- `backend/src/main/java/com/hookrelay/delivery/application/DeliveryWorker.java` — failure
  classification, duration measurement, Retry-After overflow safety, preflight failure release
  with the `hookrelay.delivery.preflight_failures` counter
- `backend/src/main/java/com/hookrelay/delivery/repository/DeliveryStore.java` —
  `releasePreflightFailure` (fenced claim release without an attempt)
- `backend/src/main/java/com/hookrelay/delivery/application/RetryScheduler.java` — injectable
  jitter, overflow-safe backoff
- `backend/src/test/java/com/hookrelay/delivery/application/RetrySchedulerTest.java` — deterministic
  jitter, Retry-After edge cases, overflow
- `backend/src/test/java/com/hookrelay/delivery/application/DeliveryWorkerTest.java` — failure
  classification unit tests
- `backend/src/test/java/com/hookrelay/delivery/application/DeliveryWorkerIntegrationTest.java` —
  HTTP 500→200, 429→200, 400→dead-letter, timeout and preflight failure integration tests
- `backend/src/test/java/com/hookrelay/delivery/repository/DeliveryStoreIntegrationTest.java` —
  horizon expiry, DLQ state, duplicate terminalization, restart recovery, attempt history,
  preflight release fencing
- `backend/src/test/java/com/hookrelay/delivery/EndToEndDeliveryIntegrationTest.java` — executed
  end-to-end delivery over real PostgreSQL, RabbitMQ and TLS with independent signature checks
  (section 10)
