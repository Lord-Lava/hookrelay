# HookRelay Delivery Engine — Phase 3 Step 6 Documentation

> **Historical record (pre-remediation) and maintained engine reference.** This document began as
> the Phase 3 Step 6 record (`6c31087`), which the audit
> [`PRODUCTION_READINESS_AUDIT.md`](PRODUCTION_READINESS_AUDIT.md) (2026-11-23) superseded; the
> remediation evidence of step R9.1 (pending) replaces its verification claims. Remediation steps
> R1.2 to R7.3 have since updated sections 2 to 11 to describe the code of their step, and ADR-017
> to ADR-023 in [`architecture.md`](architecture.md) record the decisions. Corrections follow
> [`VERIFICATION_POLICY.md`](VERIFICATION_POLICY.md).
>
> Claims of the pre-remediation text refuted by the audit, and where they stand:
>
> - Claims with `FOR UPDATE SKIP LOCKED` (M-28, M-12): the Step 6 claim used a waiting
>   `FOR UPDATE` behind a project-wide lock. Corrected: sections 6 and 7 describe the fair claim
>   of R3.2, which does skip locked endpoint control rows.
> - "16 concurrent claims" (M-28, H-03): processing was sequential on one scheduler thread.
>   Corrected: section 7 describes the bounded worker pool of R3.1.
> - "Diagnostic capture is opt-in" (M-28): the V10 constraint `ck_attempt_response` forbids any
>   stored response body. Struck through in section 9.
> - "HTTP 500→200 … integration tests" (M-28, H-11): `DeliveryWorkerIntegrationTest` uses real
>   PostgreSQL with a mocked transport. Corrected in section 11; the executed HTTP proof is
>   section 10.
> - "Verified" Step 6 (M-28): no Step 6 verification record exists.

This document describes the durable retry lifecycle and customer-visible dead-letter handling
implemented in Phase 3 Step 6 of HookRelay's delivery engine. It complements the step prompts in
`docs/PHASE_3_WEBHOOK_DELIVERY_ENGINE.md` and the engineering rules in `AGENTS.md`.

## 1. Overview

A delivery represents one event destined for one endpoint. After fan-out creates a delivery record
(PENDING), a delivery worker claims it, performs an HTTPS POST to the endpoint, and persists the
result. Transient failures are retried on an explicit, configurable schedule (section 4) whose due
times are persisted in PostgreSQL. Permanent failures, exhausted retry budgets and retries that no
longer fit before the cycle deadline transition the delivery to `DEAD_LETTERED`, which is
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

DEAD_LETTERED
   |
   +-- Manual replay ---> PENDING        (new cycle n+1; section 5, ADR-020)
```

`CANCELLED` is terminal too. Endpoint deletion (section 7, ADR-019) moves queued deliveries
(`PENDING`, `RETRY_SCHEDULED`) to `CANCELLED` with `last_error_code` `ENDPOINT_DELETED`; an
`IN_PROGRESS` delivery of a deleted endpoint becomes `CANCELLED` only when its attempt reports a
result other than success (a success is `DELIVERED`).
`DEAD_LETTERED` is terminal for the engine: only a manual replay, which opens a new audited cycle,
moves a delivery out of it.

Legal transitions are enforced by `DeliveryStatus.canTransitionTo()` and by database constraints
(V10–V11). Terminal states (`DELIVERED`, `DEAD_LETTERED`, `CANCELLED`) cannot be overwritten by a
stale worker; lease fencing (`lease_token`) prevents a stale completion from corrupting a newer
state.

## 3. Retry classification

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
| Attempt still running when `total-timeout` expires, no status line yet | Retry (`TOTAL_DEADLINE_EXCEEDED`) |
| `total-timeout` expires while the response body is read (at most the byte cap) | Outcome follows the status code; body dropped (`TOTAL_DEADLINE_EXCEEDED`) |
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
| Any other preflight exception (for example endpoint deleted after the claim) | Claim released; retry in 60 s (`PREFLIGHT_FAILED`); no attempt consumed. A released claim of a deleted endpoint is then cancelled (`ENDPOINT_DELETED`) by the deleted-endpoint sweep on the next lease-recovery tick (section 6) |
| Worker pool rejected a claimed delivery (defensive; impossible by construction) | Claim released; due again at once (`WORKER_SATURATED`); no attempt consumed |
| Less of the lease left than the longest attempt needs when the attempt would start (slow preparation) | Claim released without sending; due again 5 s later, capped at the cycle deadline (`LEASE_BUDGET_EXHAUSTED`); no attempt consumed; counted by `hookrelay.delivery.lease_budget_exhausted` |
| Retryable result on the cycle's last attempt (attempt budget used) | Dead-letter (`RETRY_EXHAUSTED`); the attempt keeps its own code |
| Retryable result when no retry fits before the cycle deadline minus 60 s | Dead-letter (`RETRY_HORIZON_EXPIRED`); the attempt keeps its own code |
| Retry horizon exceeded while queued | Dead-letter by horizon expiry (`RETRY_HORIZON_EXPIRED`, `ENDPOINT_DISABLED_HORIZON_EXPIRED` or `ENDPOINT_DELETED`; section 5) |
| Lease expired before the attempt reported a result | Attempt `UNKNOWN`/`LEASE_EXPIRED`; retry (`LEASE_EXPIRED`), or dead-letter with `RETRY_EXHAUSTED` or `RETRY_HORIZON_EXPIRED` when the cycle cannot take another attempt (section 6) |

SSRF rejections, TLS certificate or hostname verification failures, and TLS handshake alerts
are permanent. Every DNS failure is retryable: the JDK exposes no DNS response code, so a resolver
incident (SERVFAIL/EAI_AGAIN) cannot be told apart from a name that no longer exists (NXDOMAIN), and
a dead name now reaches `DEAD_LETTERED` through the whole retry budget (8 attempts over about
17.6 h nominal, section 4) instead of after one attempt; the delivery then records
`RETRY_EXHAUSTED` and every attempt `DNS_FAILURE`. Only a final 2xx response (including 202/204)
marks a delivery delivered.

`Retry-After` is honoured only on retryable responses (408, 429, 5xx). The transport accepts 1 to
19 ASCII digits of delta-seconds or an RFC 1123 HTTP date; any other value, and any value at or
before the instant the response was received, is ignored. Delta-seconds count from that receipt
(RFC 9110 section 10.2.3), so a slow response does not shorten the delay the receiver asked for. A hint beyond 24 hours is clamped to 24 hours (a transport
sanity bound; `RetryScheduler` then shortens it to `max-retry-after`, 1 h by default, section 4).
Parsing never throws, so the real HTTP status and its error code are always recorded. The hint
is read from the headers before the body, so it is kept when the body read then fails or outlasts
the total deadline (maintainer decision 90).

The `HTTP_*` reason codes are recorded as the attempt's `error_code`, and as the delivery's
`last_error_code` while it waits for a retry or when a permanent failure dead-letters it; a 2xx
response has none. When retries are exhausted or no retry fits before the deadline, the delivery
records `RETRY_EXHAUSTED` or `RETRY_HORIZON_EXPIRED` instead and the attempt keeps its `HTTP_*`
code (section 5). When the response body cannot be read, the outcome still follows the status
code and the reason code is `RESPONSE_READ_FAILED`. The body is never decoded and is read at most
to the byte cap, so neither its length nor its `Content-Encoding` changes the outcome (maintainer
decision 77). A response head with more than 100 header fields, or a status or header line longer
than 8192 bytes before its CRLF, is not valid for the transport: the attempt fails as the retryable
`TRANSPORT_FAILURE` without a status (maintainer decision 83). The chunk-size lines and trailer
fields of a chunked body have the same limits; beyond them the body read fails
(`RESPONSE_READ_FAILED`).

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

## 4. Retry schedule (policy v2, ADR-018)

`RetryScheduler` computes `next_attempt_at` from an explicit step schedule
(`hookrelay.delivery.retry.schedule`, remediation step R4.1). Before R4.1 an exponential formula
(10 s base, 1 h cap) gave seven retries that ended 11 to 21 minutes after the first attempt; the
documented 24 h retry window was never reached (audit M-05).

- **Steps.** After attempt `n` of a cycle fails retryably, the next attempt waits step
  `schedule[min(n, steps) - 1]`. A cycle makes `steps + 1` attempts (8 with the default 7 steps);
  `max_attempts` is persisted with the cycle, and a cycle whose `max_attempts` exceeds the current
  schedule repeats the last step.
- **Cycle-relative.** `n` is the number, within the current cycle, of the attempt that just
  failed, never the delivery's lifetime `attempt_count` (audit M-08). The worker passes
  `cycle_attempt_count + 1` from its preflight read; lease recovery and the single-row
  `recoverExpired` read the row after the attempt was counted and pass `max(cycle_attempt_count,
  1)`, so a started attempt whose lease expired is retried after its own step (the first attempt
  after step 1). All pass the cycle's persisted `cycle_deadline`, so a replayed cycle starts again
  at step 1.
- **Equal jitter.** The delay is drawn uniformly from `[ceil(step/2), step + floor(step/2) - margin]`
  whole seconds (+/-50 %, with a margin left out at the top: a quarter of the step, rounded up, at
  most 5 s). It counts from the failure, so the margin is for the attempt's duration and the retry's
  lateness, mostly its wait behind earlier due work of its endpoint: when both together take no
  longer than the margin, the next attempt starts within +/-50 % of the step after the failed one
  started, as D-04's tolerance is measured (ADR-018 amendments of 2026-12-15 and 2026-12-29). Each
  draw uses
  `ThreadLocalRandom.current()` of the thread that computes it. Until
  R4.1 the scheduler held a `ThreadLocalRandom` obtained on the thread that built the bean, so
  worker threads drew from an uninitialised seed and every application instance computed the same
  delays (remediation step R1.4 finding); `RetryJitterSourceTest` now compares two JVMs.
- **Retry-After.** A positive hint on a retryable response is honoured when it is longer than the
  jittered delay, up to `max-retry-after` (1 h); a longer hint is shortened to 1 h. Zero, negative
  or past hints are ignored. The worker reads its clock after the response arrived and rounds the
  time left until the hinted instant (receipt plus delta-seconds, or the HTTP date) up to whole
  seconds, so an honoured hint is never due early; it is due less than one second late. Only
  `max-retry-after` and the deadline clamp below can make it earlier.
- **Deadline clamp.** No retry is scheduled later than `cycle_deadline - deadline-margin` (60 s
  before the deadline), which leaves the dispatcher time to claim it. A delay that would cross that
  instant, including a long Retry-After, is clamped to it instead of losing the attempt. When that
  instant has already passed, no retry fits: the delivery is dead-lettered with
  `RETRY_HORIZON_EXPIRED`.
- **Budget.** A retryable result on the cycle's last attempt dead-letters with `RETRY_EXHAUSTED`.

### Default schedule

Times are measured from the cycle's first attempt and leave out the attempts' own duration (at
most `total-timeout`, 10 s, each) and claim latency.

| Attempt | Delay before it (step) | Jitter range of the delay | Nominal time | Earliest to latest time |
|---|---|---|---|---|
| 1 | due at fan-out | none | 0 | 0 |
| 2 | 10 s | 5 s to 12 s | 10 s | 5 s to 12 s |
| 3 | 1 min | 30 s to 85 s | 1 min 10 s | 35 s to 1 min 37 s |
| 4 | 5 min | 2.5 min to 7.5 min less 5 s | 6 min 10 s | 3 min 5 s to 9 min 2 s |
| 5 | 30 min | 15 min to 45 min less 5 s | 36 min 10 s | 18 min 5 s to 53 min 57 s |
| 6 | 2 h | 1 h to 3 h less 5 s | 2 h 36 min | 1 h 18 min to 3 h 54 min |
| 7 | 5 h | 2.5 h to 7.5 h less 5 s | 7 h 36 min | 3 h 48 min to 11 h 24 min |
| 8 | 10 h | 5 h to 15 h less 5 s | 17 h 36 min | 8 h 48 min to 23 h 59 min (clamped) |

- 8 attempts per cycle, about 17.6 h (63,370 s) nominal to the last one, inside the hard 24 h
  cycle deadline. With every delay at its maximum the schedule would take 26.4 h; the clamp
  to `deadline - 60 s` keeps the 8th attempt inside the cycle instead of dropping it.
- A 30-minute receiver outage is survived: nominally attempt 5 is at about 36 minutes, and even
  with every delay at its -50 % minimum attempts 6 to 8 come after the outage (attempt 6 no earlier
  than 1 h 18 min). An outage shorter than about 8.8 h always leaves the last attempt after it;
  one shorter than about 17.6 h does so nominally.
- No per-error-code attempt caps (ruling X-14): a permanently failing name (`DNS_FAILURE`) uses the
  whole budget.

### Configuration

| Key | Default | Meaning |
|---|---|---|
| `hookrelay.delivery.retry.schedule` | `10s,1m,5m,30m,2h,5h,10h` | Delay before each retry; 1 to 99 steps, each whole seconds from 2 s to 24 h, sum at most `cycle-horizon` |
| `hookrelay.delivery.retry.cycle-horizon` | `24h` | Cycle start to cycle deadline, persisted with each new cycle; whole seconds, 1 s to 24 h |
| `hookrelay.delivery.retry.max-retry-after` | `1h` | Longest Retry-After honoured; 0 to 24 h |
| `hookrelay.delivery.retry.deadline-margin` | `60s` | No retry later than deadline minus this; at least 0, less than `cycle-horizon` |
| `hookrelay.delivery.retry.policy-version` | `v2` | Label persisted with each new cycle, `[A-Za-z0-9_-]{1,32}` |

`RetryPolicyProperties` validates every rule when the application starts and refuses to start
when one is violated; an unknown key under `hookrelay.delivery.retry` also fails startup.
`cycle-horizon`, `policy-version` and the attempt budget (`schedule` length + 1) are persisted per
cycle when fan-out or replay starts it (through `DeliveryPolicyProvider`), so a change applies to
cycles started afterwards; a persisted cycle keeps its `max_attempts` and `cycle_deadline`. The
`schedule` steps, `max-retry-after` and `deadline-margin` are read at every retry computation, so
after a restart they also apply to running cycles (ADR-018). Cycles created before R4.1 carry `policy_version` `v1` with the same 8 attempts
and 24 h, and are retried on the new schedule.

Retry schedules are persisted in `deliveries.next_attempt_at`. Workers never sleep while waiting
for retry times; the dispatcher claims due deliveries with `claimBatch` (section 7).

## 5. Persistent customer-visible DLQ

HookRelay's customer-visible DLQ is logically separate from RabbitMQ's broker-level dead-letter
exchange. It is represented by PostgreSQL rows in `DEAD_LETTERED` plus attempt/cycle history.

A delivery transitions to `DEAD_LETTERED` when:
1. A permanent failure occurs (most 4xx, SSRF rejection, TLS verification failure, or invalid
   destination).
2. Retry attempts are exhausted: the cycle's last attempt (`cycle_attempt_count` reaches
   `max_attempts`) fails retryably or its lease expires.
3. No retry fits before the cycle deadline: the scheduler finds no time before `cycle_deadline -
   60 s`, or the deadline passes while the delivery is queued.

`deliveries.last_error_code` records why; the attempt rows keep their own outcome and
`error_code` (`HTTP_5XX`, `TIMEOUT`, `LEASE_EXPIRED`, ...), so the HTTP classification of every
attempt stays visible. The reason codes written by the delivery engine itself are
(`DeliveryErrorCodes`, ruling X-04):

| Reason | Status | Written by | Meaning |
|---|---|---|---|
| `RETRY_EXHAUSTED` | `DEAD_LETTERED` | `finishAttempt`, lease recovery | The cycle's attempt budget is used: its last attempt failed retryably or its lease expired (remediation step R4.1). |
| `RETRY_HORIZON_EXPIRED` | `DEAD_LETTERED` | `finishAttempt`, lease recovery, horizon expiry | No retry fits before the cycle deadline minus 60 s, or the deadline passed while the delivery was queued (`PENDING` or `RETRY_SCHEDULED`) on an enabled endpoint. |
| attempt code (`HTTP_4XX`, `HTTP_3XX`, `TLS_FAILURE`, `SSRF_REJECTED`, ...) | `DEAD_LETTERED` | `finishAttempt` | A permanent failure: the receiver or the destination caused it. It wins over exhaustion on the last attempt. |
| attempt code (`HTTP_5XX`, `HTTP_429`, `TIMEOUT`, `DNS_FAILURE`, ...) | `RETRY_SCHEDULED` | `finishAttempt` | The last attempt failed retryably; the next one is scheduled (section 4). |
| `ENDPOINT_DISABLED_HORIZON_EXPIRED` | `DEAD_LETTERED` | horizon expiry | The cycle deadline passed while the endpoint was disabled, so the work could not be attempted. Whether disabled endpoints keep queuing is decided by remediation step R4.2; R3.3 only made the reason honest. |
| `ENDPOINT_DELETED` | `CANCELLED` or `DEAD_LETTERED` | endpoint deletion, the deleted-endpoint sweep and `finishAttempt` (`CANCELLED`); horizon expiry (`DEAD_LETTERED`) | The endpoint was deleted (remediation step R4.4, section 7). Queued work is normally `CANCELLED` by the deletion or, within one lease-recovery tick, by the deleted-endpoint sweep; an attempt in flight ends `CANCELLED` unless it succeeded. Horizon expiry writes it, as `DEAD_LETTERED`, only for queued work the sweep has not reached by the cycle deadline (an endpoint deleted more than seven days earlier, or no dispatcher running); a deleted endpoint wins over a disabled one. |
| `LEASE_EXPIRED` | `RETRY_SCHEDULED` | lease recovery | The worker's lease expired before its attempt reported a result (crash, stall or lost connection); the attempt is `UNKNOWN`/`LEASE_EXPIRED` and the delivery is retried. |
| `SIGNING_UNAVAILABLE`, `PREFLIGHT_FAILED`, `FANOUT_BODY_MISSING` | `RETRY_SCHEDULED` or `DEAD_LETTERED` | preflight release | Preflight failed and no attempt was made (section 3); a preflight release that reaches the deadline keeps its own code. |
| `WORKER_SATURATED` | `RETRY_SCHEDULED` | claim hand-back (`releaseClaim`) | No worker could take a claimed delivery; it is due again at once (not a dead-letter reason, shown while it waits). |
| `LEASE_BUDGET_EXHAUSTED` | `RETRY_SCHEDULED` | `startAttempt` | Preparation left less of the lease than `connect-timeout + handshake-timeout + total-timeout + 5 s`, so the attempt was not started and nothing was sent; due again 5 s later, capped at the cycle deadline (not a dead-letter reason). |

Terminal transitions are persisted atomically in one database transaction: the delivery row, its
attempt (if any) and its current cycle (`terminal_status`, `terminal_at` equal to the delivery's
`terminal_at`). Dead-lettered deliveries:
- Are never automatically reclaimed (excluded from `claimBatch` and `claim`).
- Preserve the original event and endpoint references (foreign keys survive endpoint soft-delete).
- Retain failure category (`last_error_code`), final HTTP status, terminal timestamp, and attempt
  history. Horizon expiry never invents an attempt row.
- Retain project/tenant ownership (all queries are project-scoped).
- Are idempotent under concurrent terminalization (`finishAttempt` returns `false` on duplicate).

No sensitive response headers, plaintext secrets, or unbounded response bodies are persisted.
`response_body` is written as NULL for the MVP.

### Manual replay (ADR-020, remediation step R4.3)

`POST /v1/deliveries/{deliveryId}/replay` moves a `DEAD_LETTERED` delivery of the authenticated
project back to `PENDING` in a new cycle `n + 1`. PR #19 is not merged; its controller, service,
audit table and tests were re-landed on the remediated store with the defects of audit findings
M-22, M-23, L-13, L-20 and L-23 fixed.

#### Request and responses

| Part | Rule |
|---|---|
| `Idempotency-Key` header | Required, `[A-Za-z0-9._:-]{1,128}`; otherwise `400` before any database access. Scoped to the delivery: one key may be used for different deliveries. |
| Body (optional) | `{"reason": "..."}`. No body, `{}` or `"reason": null` means `manual-replay`. Otherwise the reason must be at most 160 characters as sent (the schema's `maxLength`), is stripped of surrounding whitespace and must then be non-empty and without control characters. Any other member, a non-string reason, a non-object body or malformed JSON is `400`; a non-JSON content type is `415`. |
| `202 Accepted` | This request opened the cycle: `{"deliveryId", "cycleNumber", "replayed": true, "replayedAt"}`. |
| `200 OK` | Idempotent repeat (same key, same reason): the first request's `cycleNumber` and `replayedAt`, `"replayed": false`; nothing is written. |
| `404` | Unknown delivery, another project's delivery, or a deleted endpoint. |
| `409` | Same key with a different reason; delivery not `DEAD_LETTERED`; endpoint disabled (ruling X-14; PR #19 answered `400`); event outside its 30-day retention window. |
| `429` | The project's replay quota is used for the window: `Retry-After` and `Cache-Control: no-store`. |
| `503` | Signing service not configured, or the database temporarily unavailable. |

`replayedAt` is the persisted start of the cycle (`delivery_cycles.started_at`), so a repeat
returns the same value; PR #19 returned the response time and always `replayed: true` (L-20).

#### Idempotency and the request fingerprint

The fingerprint is the SHA-256 (hex) of `replay`, the project id, the delivery id and the
effective reason, joined by newlines, and is stored with the cycle (`replay_fingerprint`). The key
is unique per delivery (`uq_delivery_cycle_replay_key (project_id, delivery_id, replay_key)`, V14;
V9's index was unique per project). Repeat versus conflict is decided under the delivery's row
lock, so eight concurrent requests with one key open one cycle and write one audit row: one
answer is `202`, the others are `200` repeats of it.

On a populated `delivery_cycles`, V14 must not be applied as it stands: its `DROP INDEX` would hold
`ACCESS EXCLUSIVE` on the table until the migration commits. The operator procedure, in which the
concurrent build of the new index and the concurrent drop of V9's index are both mandatory, is in
[`runbooks/deploy-rollback-rollforward.md`](runbooks/deploy-rollback-rollforward.md) (section B).

#### Order of a replay

1. Preflight, read-only and outside the write transaction: the delivery exists in the project,
   its endpoint is not deleted and is enabled, and its signing secret decrypts (the decryption
   never runs inside a database transaction).
2. The replay quota: `hookrelay.replay.requests` (default 10) per `hookrelay.replay.window-seconds`
   (default 60) per project, a fixed window in `project_replay_limits` shared by every instance, in
   addition to the project request quota. Repeats count; requests refused in preflight do not.
3. One transaction in `DeliveryStore.replay`: lock the endpoint row `FOR SHARE` (deleted and
   disabled are re-checked, the current URL is read), lock the delivery row `FOR UPDATE`, look the
   key up for this delivery, check the state, the URL length and the deadline, insert the cycle,
   move the delivery to `PENDING` and insert the audit row. Replay takes no control row and never
   claims; an endpoint mutation holding the endpoint row (disable, URL change, deletion) and a
   replay wait for each other in the ADR-017 order.

#### The new cycle

| Column | Value |
|---|---|
| `cycle_number` | `n + 1`; cycle `n` keeps `terminal_status = 'DEAD_LETTERED'` and its attempts |
| `policy_version`, `max_attempts` | `DeliveryPolicyProvider.current()` (policy v2, 8 attempts; ADR-018), not the old cycle's |
| `cycle_deadline` | database clock plus the cycle horizon (24 h), capped at the event's `created_at` plus 30 days |
| `destination_url` | the endpoint's current URL (ADR-019), not the URL of the dead-lettered cycle |
| `cycle_attempt_count`, `next_attempt_at` | 0, due at once (backoff is cycle-relative, so its first retry waits the first step) |
| `last_error_code`, `terminal_at` | cleared |
| `attempt_count`, attempt numbers | continue across cycles |
| `delivery_cycles.reason`, `replay_key`, `actor_api_key_id` | the effective reason, the key and the authenticated API key |

#### Signing-secret rotation and replay

Preflight decrypts the endpoint's current secret only to prove that it decrypts; the worker
decrypts the then-current secret when it sends, so a replay after a rotation is signed with the
new secret and no historical ciphertext is restored. A missing signing configuration refuses the
replay with `503` and an undecryptable secret with `500`, before any write. Plaintext secrets are
never stored, logged or returned.

#### Replay audit trail

Each replay writes exactly one row to `delivery_replay_audit_events` (V14) in its own transaction:
`id`, `project_id`, `delivery_id`, `previous_cycle_number`, `new_cycle_number` (always previous
plus 1), `actor_api_key_id`, `replay_fingerprint`, `action = 'REPLAYED'` and `created_at` (the new
cycle's start). The foreign keys are composite: the delivery and the cycle (both `ON DELETE
CASCADE`) and the API key of the same project; `uq_replay_audit_cycle` allows one row per cycle.
No secret, header, payload, raw key or reason is recorded in the audit row.

## 6. Crash and lease recovery

- The dispatcher claims due deliveries in one set-based transaction: it locks the endpoints'
  `endpoint_dispatch_controls` rows with `FOR UPDATE SKIP LOCKED` and gives every claimed row a
  random `lease_token` and a lease expiry (`lease_expires_at`); see section 7.
- Preflight failures do not wait for lease expiry: `releasePreflightFailure` clears the lease at
  once (see "Preflight failures" in section 3). A claim the worker pool could not take is handed
  back the same way by `releaseClaim` (`WORKER_SATURATED`, due at once, no attempt).
- An attempt cannot outlive its lease by construction: startup fails unless the attempt budget
  (`connect-timeout + handshake-timeout + total-timeout + 5 s`) plus a preparation margin fits into
  `lease-duration` (section 8), `startAttempt` starts an attempt only while at least the attempt
  budget of the lease remains, and the total deadline aborts the HTTP request when it expires. A
  claim whose preparation took longer than the margin is handed back with
  `LEASE_BUDGET_EXHAUSTED`, due again 5 s later (capped at the cycle deadline), without sending and
  without consuming an attempt. The delay keeps a slow database from being hit again at every
  poll; the counter `hookrelay.delivery.lease_budget_exhausted` (no tags) counts every hand-back,
  and the WARN line is written at most once per minute per instance (DEBUG otherwise), with the
  number of hand-backs since the previous one. A hand-back that keeps recurring means preparation
  is persistently slower than the margin (database or pool saturation); the delivery keeps its
  attempt budget and is dead-lettered with `RETRY_HORIZON_EXPIRED` only if that lasts until its
  cycle deadline. A late completion after a lease expiry can therefore
  only follow a process stall (for example a long GC pause), and is still fenced by the lease
  token.
- Retry schedules survive application restarts because `next_attempt_at` is persisted in
  PostgreSQL.
- No database transaction is held open during an external HTTP request.

### Housekeeping: lease recovery and horizon expiry (remediation step R3.3)

Lease recovery and horizon expiry each run on their own scheduler thread every
`recovery-interval` (5 s). Neither makes a network call, so neither takes per-project admission
(audit M-31: before R3.3 both asked the outbound admission limiter for every row and handled at
most 16 rows per tick, so 100,000 rows that expired together took about 28 hours).

- **Set-based batches.** Each statement handles up to `housekeeping-batch-size` rows (default 500,
  at most 1,000). A tick repeats the statement while a batch is full, at most
  `max-batches-per-tick` times (default 20, at most 100), and stops early when the dispatcher
  stops. A tick therefore handles at most 10,000 rows per job by default; the rest waits 5 s for
  the next tick. A failed batch is logged and ends that job's tick; the other job is unaffected.
  Setting `housekeeping-batch-size: 1` degrades to per-row processing without a code change.
- **Skip, never wait.** Both jobs select their rows with `FOR UPDATE SKIP LOCKED`. A row that a
  worker holds (for example while it records its result) is skipped and, if it is still expired,
  recovered by a later batch. Housekeeping therefore never blocks a worker and never waits for
  one.
- **Lease recovery** (`DeliveryStore.recoverExpiredLeases`) runs one transaction per batch:
  1. lock up to the batch size of `IN_PROGRESS` rows whose `lease_expires_at` has passed, oldest
     lease first;
  2. read the database clock once, and for each row compute the retry time with
     `RetryScheduler.nextAttemptAt(max(cycle_attempt_count, 1), null, dbNow, cycle_deadline)`:
     relative to the delivery's cycle, so a replayed delivery's earlier cycles do not lengthen its
     backoff, and clamped to the row's own deadline minus 60 s (section 4);
  3. mark the `STARTED` attempt of that lease `UNKNOWN` with error code `LEASE_EXPIRED` (an
     attempt of an earlier lease, or one that already has a result, is never touched);
  4. move each delivery, fenced on `IN_PROGRESS`, its lease token and the expired lease, to
     `RETRY_SCHEDULED` at that time, no earlier than the database clock and no later than the cycle
     deadline, with `last_error_code` `LEASE_EXPIRED`; or to `DEAD_LETTERED` with
     `RETRY_EXHAUSTED` when the cycle's attempt budget is used, or with `RETRY_HORIZON_EXPIRED`
     when no retry fits before the deadline (remediation step R4.1); the lease columns are
     cleared;
  5. close the current cycle of every dead-lettered delivery.
  If any selected row is not transitioned, the whole batch rolls back. The dispatcher also heals
  missing endpoint control rows once at the start of every lease-recovery tick.
- **Horizon expiry** (`DeliveryStore.expireHorizons`) is one statement per batch: it locks up to
  the batch size of `PENDING` or `RETRY_SCHEDULED` rows whose cycle deadline has passed, earliest
  deadline first, derives each row's reason from its endpoint (section 5), dead-letters them
  without inventing an attempt and closes their cycles. `IN_PROGRESS` rows are left to lease
  recovery.
- **Endpoint reconciliation** (remediation step R4.2, ADR-019) runs at the end of every
  lease-recovery tick, on that tick's thread, in the same bounded batches; it is not a loop of its
  own, so it adds no scheduler thread. `DeliveryStore.reconcileStaleDestinations`
  gives non-terminal deliveries of endpoints whose URL changed in the last 24 hours
  (`endpoints.url_changed_at`) their endpoint's current URL where the two differ, skipping locked rows (see "Endpoint lifecycle" in section 7). A failed
  lease-recovery batch does not stop it.
- **Deleted-endpoint sweep** (remediation step R4.4, ADR-019) follows reconciliation on the same
  tick, in the same bounded batches. `DeliveryStore.cancelQueuedDeliveriesOfDeletedEndpoints`
  cancels, with `ENDPOINT_DELETED`, the queued deliveries of endpoints deleted in the last seven
  days that the deletion did not reach: rows it skipped because another transaction held them,
  rows beyond its 10,000-row bound, rows of a fan-out that raced it, a retry an in-flight attempt
  scheduled just before the deletion committed, and claims released by preflight or lease recovery
  afterwards. It reads `endpoints`, locks delivery rows with `SKIP LOCKED` only, and probes the
  deliveries of each recently deleted endpoint separately, so its cost follows recent deletions,
  not the queue (`DeliveryHousekeepingPlanIntegrationTest`). A failed reconciliation batch does not
  stop it. A queued row of an endpoint deleted longer ago (the sweep would have to have been
  stopped for a week) is dead-lettered by horizon expiry at its cycle deadline with the same
  reason, `ENDPOINT_DELETED`.
- **Database clock only** (audit L-10). Housekeeping and every worker mutation compare
  `lease_expires_at`, `cycle_deadline` and `next_attempt_at` with PostgreSQL's clock, never the
  JVM's. The selections use `statement_timestamp()`, which the partial indexes
  `idx_deliveries_lease_expiry` and `idx_deliveries_cycle_deadline` can use as a scan bound; the
  fenced updates re-check against `clock_timestamp()`. With `clock_timestamp()` in the selection,
  PostgreSQL 18.7 read every queued row on each tick that found nothing to expire (35 ms and
  100,280 buffers for 100,000 queued rows), so the selection deliberately uses the statement
  timestamp; a row that expires while the statement runs is taken by the next batch.
- **Clock skew is tolerated, not hidden.** Workers still compute retry times from the JVM clock.
  When such a time lies before the database clock, `finishAttempt` and `releasePreflightFailure`
  clamp it to the database clock (the delivery is due at once) instead of failing, and log
  `delivery.clock_skew` at WARN with the skew in milliseconds and the delivery's ids when the skew
  exceeds 5 s. Before R3.3 a JVM clock more than a few seconds behind PostgreSQL made every
  retryable result fail with "Retry time must not be in the past".
- The single-row `recoverExpired` and `expireHorizon` remain for tests and for later replay work;
  they apply the same fences and reasons against the database clock.

## 7. Concurrency and failure recovery guarantees

### Execution model (ADR-017)

- **One scheduler thread per loop.** `spring.task.scheduling.pool.size=6` gives the outbox
  publisher, the dispatcher poll, lease recovery, horizon expiry, the retention job (remediation
  step R5.2, ADR-021 addendum; disabled by default) and, with the console enabled, the
  account-deletion retry job (step A.7 of AUTH_PLAN.md, ADR-032) a thread each
  (`hookrelay-sched-1` to `-6`).
  Every loop uses `fixedDelay`, so a loop never overlaps itself, and a slow loop cannot delay
  another one.
- **No HTTP on a scheduler thread.** `DeliveryDispatcher.dispatchRound` and `pollAndDispatch` only claim. Each claimed
  delivery is handed to the delivery worker pool: `max-concurrent-claims` platform threads named
  `delivery-worker-N` (default 16), so up to 16 attempts really run at once per instance.
- **Claim budget.** Each poll reserves the free workers, `min(max-concurrent-claims, workers -
  inFlight)`, claims at most that many rows in one claim, and returns the reservations the claim
  did not use. When every worker is busy the poll claims nothing and queries nothing: due work
  waits in PostgreSQL, not in memory, and no lease is taken for work that cannot start. The pool's hand-off queue holds as many tasks as the pool has
  threads, so a submission is never rejected; the rejection branch (hand-back with
  `WORKER_SATURATED`) is kept as a guard.
- **Completion-triggered claims (remediation step R5.4b, ADR-017 amendment).** The scheduled loop
  `dispatchRound` waits until a worker has finished an attempt since the previous claim, at most
  `polling-interval - min-claim-interval` and no longer than until a project held back by its start
  rate may start again, then claims once; its fixed delay is `min-claim-interval` (25 ms, or
  `polling-interval` when that is shorter and the setting is omitted). A
  finished attempt therefore starts the next claim at once, but never sooner than
  `min-claim-interval` after the previous one, and the completions of that time coalesce into one
  claim of every free worker. With nothing finishing and no project at its start rate, the cadence
  stays `polling-interval`. The over-selected candidates of statement 1 (four times the fleet's
  widest claim, `max-concurrent-claims`: 64 by default) let two instances that claim at the same
  moment take disjoint oldest candidates.
- **Total deadline.** `total-timeout` (default 10 s) bounds every attempt from the moment the
  request is handed to the HTTP client. A watchdog thread (`webhook-deadline`) calls
  `HttpPost.abort()` when it expires, which closes the connection whatever phase is blocked:
  connect, TLS handshake, waiting for headers, or a body that arrives one byte at a time. Per-read
  timeouts alone cannot stop such a slow drip, and blocking socket I/O is not interruptible.
- **Graceful drain.** The dispatcher is a `SmartLifecycle` in the web server's graceful-shutdown
  phase. On shutdown it stops claiming at once (a claim that had already started still hands its
  rows to the workers, and the drain waits for them), and waits for
  in-flight attempts for up to `spring.lifecycle.timeout-per-shutdown-phase` minus 1 s (19 s by
  default). Attempts still running after that are logged at WARN; their sockets are closed when
  the transport is destroyed and their leases are recovered after expiry.
- **Thread-safe admission.** `DispatchControlService` keeps the per-project counters and start
  times under one lock, and a release never drives a counter below zero. The counters are per
  instance and approximate across instances; PostgreSQL remains the source of truth for claim
  ownership.

### Fair claiming and per-endpoint exclusion (ADR-017, R3.2)

- **One claim, three statements.** `DeliveryStore.claimBatch` runs in one READ COMMITTED
  transaction: (1) pick the head delivery (oldest due row) of every active endpoint that has
  nothing in flight and whose project is not saturated, at most `max-concurrent-per-project` per
  project, oldest first, up to the free workers; (2) lock those endpoints'
  `endpoint_dispatch_controls` rows with `FOR UPDATE SKIP LOCKED`; (3) claim, with one fenced
  `UPDATE ... RETURNING` on a fresh snapshot, the heads whose control row the transaction locked.
- **Fairness.** A tenant with a large old backlog gets at most `max-concurrent-per-project` rows
  per claim, so another tenant's fresh delivery is claimed in the same poll.
- **Exactly one attempt in flight per endpoint, fleet-wide.** The control-row lock serializes
  claims of one endpoint across instances without waiting, and statement 3 re-checks that the
  endpoint has nothing in flight. An endpoint's deliveries start in due order.
- **Per-project limits are per instance and approximate.** Projects at
  `max-concurrent-per-project` attempts in flight or at `rate-per-project-per-second` starts on
  this instance are skipped by the next claim. Several instances together can exceed a project's
  limits, and the counters reset on restart.
- **Lock order.** Claims lock control rows (ordered by endpoint, skipping held rows) and then
  delivery rows; every other delivery mutation locks only its delivery row, and no transaction
  locks `project_dispatch_controls` (deprecated) or, in the delivery engine, an `endpoints` row.
  The full lock-order table is in ADR-017.
- **Control rows.** Fan-out creates the control row of every recipient, migration V12 backfilled
  existing endpoints, and the lease-recovery tick inserts any missing row
  (`ensureControlRows`).
- **Lease owner.** Claimed rows carry `hookrelay.delivery.dispatcher.instance-id` (default
  `<hostname>-<pid>`) in `lease_owner`, so an operator can see which instance holds a lease.

### Endpoint lifecycle: URL changes and disabling (ADR-019, remediation step R4.2)

`deliveries.destination_url` is the URL the delivery's current cycle is sent to. It follows the
endpoint's URL while the delivery is not terminal; a terminal delivery keeps the URL its last cycle
used.

- **URL change.** `PATCH /v1/endpoints/{id}` with a `url` whose canonical form differs from the
  stored one retargets the endpoint's `PENDING`, `RETRY_SCHEDULED` and `IN_PROGRESS` deliveries in
  the same transaction that updates the endpoint. Only `destination_url` and `updated_at` change:
  status, lease, budgets, cycles and attempt rows are untouched, and an attempt already in flight
  completes against the URL it started with. A description- or enabled-only update, or the same URL
  in another spelling, writes no delivery row.
- **Lock order.** The update locks the endpoint's `endpoint_dispatch_controls` row `FOR UPDATE`
  (creating it when the endpoint has never been fanned out), then the `endpoints` row, then delivery
  rows with `FOR UPDATE SKIP LOCKED`; this is the canonical order of ADR-017. While it holds the
  control row, claims skip the endpoint, so the first claim after the update commits reads the new
  URL. The update never waits for a worker: a delivery row a worker holds is skipped.
- **Bounded.** One retarget statement updates at most 500 rows and the update runs at most 20 of
  them, so one request retargets at most 10,000 deliveries.
- **Reconciliation.** Rows the update skipped, rows beyond its bound and rows a racing fan-out wrote
  with the previous URL (its statement read the URL before the update committed) are retargeted by
  endpoint reconciliation on the next lease-recovery tick (section 6). It is driven by
  `endpoints.url_changed_at` (V16; 24-hour lookback), which only a URL change moves, so its cost
  follows recent URL changes, not the queue depth and not secret rotations or re-encryptions:
  `DeliveryHousekeepingPlanIntegrationTest` requires `idx_endpoints_url_changed_at` to return
  exactly the endpoints whose URL changed (10 of 10,000 just after a fleet re-encryption) and those
  to drive index lookups on `idx_deliveries_endpoint_active`.
- **Disable.** `POST .../disable` (or `PATCH` with `enabled: false`) pauses the endpoint: claims
  and new fan-out exclude it, and events fanned out while it is disabled create no delivery for
  it. Queued deliveries stay `PENDING` or `RETRY_SCHEDULED`, consume no attempt and keep their
  cycle deadline: horizon expiry (section 6) dead-letters one whose deadline passes while the
  endpoint is disabled with `ENDPOINT_DISABLED_HORIZON_EXPIRED`. An attempt in flight when the
  endpoint is disabled completes and records its result.
- **Enable.** `POST .../enable` resumes claiming without resetting anything: attempt counts,
  `max_attempts`, `next_attempt_at` and the cycle deadline stay as they were, so a delivery that
  became due while the endpoint was disabled is claimed on the next poll, and deliveries
  dead-lettered while it was disabled stay dead-lettered.
- **Package boundary.** `EndpointService` reaches the engine through
  `endpoint.application.EndpointDeliveryHooks`, implemented by
  `delivery.application.DeliveryStoreEndpointDeliveryHooks`; the `endpoint` package imports nothing
  from `delivery`. The hooks and the store methods behind them refuse to run without an active
  transaction (audit L-23).

### Endpoint deletion (ADR-019, remediation step R4.4)

`DELETE /v1/endpoints/{id}` soft-deletes the endpoint and cancels its queued work in one
transaction; it returns `204` once that transaction commits.

- **Lock order.** The same as a URL change and the ADR-017 canonical order: the endpoint's
  `endpoint_dispatch_controls` row `FOR UPDATE` (created first when the endpoint has never been
  fanned out), then the `endpoints` row `FOR NO KEY UPDATE` (`FOR UPDATE` until the ADR-019
  amendment of 2026-12-15; `404` when it is missing or already deleted),
  then delivery rows with `FOR UPDATE SKIP LOCKED`. A claim that holds the control row finishes
  first (milliseconds); claims that start while the deletion holds it skip the endpoint. A URL
  change and a deletion of one endpoint serialise on the control row. A replay holds the
  `endpoints` row `FOR SHARE`, so the deletion waits for it (and then cancels the replayed cycle)
  or the replay waits for the deletion (and then answers `404`). No path takes `deliveries` before
  `endpoints` or `endpoints` before the control row, so no lock cycle exists. PR #19 locked the
  `endpoints` row first and deadlocked (`40P01`) with the store's lock order of the time (audit
  H-07); its description of the order "to avoid deadlocks" was wrong and is superseded by this
  section.
- **Queued deliveries are cancelled, in bounded batches.** `PENDING` and `RETRY_SCHEDULED`
  deliveries become `CANCELLED` with `last_error_code` `ENDPOINT_DELETED`, `next_attempt_at` and
  the lease columns cleared and `terminal_at` set from the database's `statement_timestamp()`;
  their current cycle is closed `CANCELLED` at the same time. One statement takes at most 500 rows
  and the request runs at most 20 statements, so it cancels at most 10,000 deliveries; rows another
  transaction holds are skipped, never waited for. The deleted-endpoint sweep (section 6) cancels
  the rest within one lease-recovery tick on an instance that runs the dispatcher.
- **In-flight attempts are not touched.** An `IN_PROGRESS` delivery keeps its lease and its
  `STARTED` attempt; nothing about it is written or locked. When the attempt reports, the attempt
  row records the real outcome, HTTP status and error code, and the delivery becomes `DELIVERED`
  on success, or `CANCELLED` with `ENDPOINT_DELETED` otherwise (retryable, permanent or unknown),
  instead of being rescheduled. `finishAttempt` reads the endpoint's `deleted_at` without a lock,
  so workers still lock only their delivery row. A stale worker is still fenced. PR #19 marked such
  attempts `ABORTED` while leaving the delivery `IN_PROGRESS`, so the real result of a delivered
  webhook was refused and the delivery dead-lettered up to 24 hours later (audit H-08); its claim
  that in-flight deliveries "complete normally" was wrong and is superseded by this section.
- **Bounded waiting.** The deletion sets `lock_timeout` 5 s and `statement_timeout` 10 s for its
  transaction. A deletion that cannot get its locks in time is answered `503` with `Retry-After: 2`
  (PostgreSQL's `lock_not_available`, SQLSTATE `55P03`, is translated to
  `CannotAcquireLockException` by `config.LockNotAvailableExceptionTranslator`); nothing is
  deleted or cancelled, and the request can be repeated.
- **History is kept.** Delivery, cycle and attempt rows stay; the soft-deleted endpoint row keeps
  their foreign keys valid. A deleted endpoint is excluded from claims, fan-out, `listDue` and
  replay (`404`).

### Guarantees and their tests

Each guarantee below is proven by the named tests against real PostgreSQL (and, where HTTP is
involved, the real transport and the loopback TLS receiver). `S1` to `S10` are the scenarios of the
execution-layer suite in `backend/src/test/java/com/hookrelay/delivery/execution/` (section 10),
which run two engine instances against one database with the invariant sampler active.

| Guarantee | Tests |
|---|---|
| Lease fencing: a worker whose lease expired cannot start, finish or release; its late result is refused and the newer outcome stands | `DeliveryStoreIntegrationTest.expiredWorkerCannotStartOrCompleteAndRecoveryFencesItsToken`, `givenStaleTokenTransition_whenFinishAttempt_thenDeliveryRowUnchanged`; S5 `CrashAndFencingWindowsIntegrationTest.givenLeaseExpiredDuringBlockedRequest_whenStaleWorkerFinishes_thenResultFencedAndSecondInstanceOutcomeKept` (stale `finishAttempt` returns `false`) |
| The worker returns `null` and does nothing further when the store fences it (`startAttempt` empty, `finishAttempt` false) | `DeliveryWorkerTest.givenStartAttemptFenced_whenProcess_thenReturnsNullWithoutSendingOrFinishing`, `givenFinishAttemptFenced_whenProcess_thenReturnsNullWithoutRereadingStatus` |
| The worker hands the store the transport's classification and the computed retry time | `DeliveryWorkerTest.givenHttp500_whenProcess_thenFinishAttemptCalledWithRetryableOutcomeAndComputedRetryAt`, `givenHttp400_whenProcess_thenFinishAttemptCalledWithPermanentOutcomeAndNoRetryAt` and the other outcome tests |
| `DELIVERED`, `DEAD_LETTERED` and `CANCELLED` are terminal | `DeliveryStateTest.permitsOnlyDocumentedTransitions`, `DeliveryStoreIntegrationTest.successFinalizesAttemptDeliveryAndCycleWithoutAllowingAnotherClaim` |
| Concurrent claims of one delivery: exactly one succeeds | `DeliveryStoreIntegrationTest.onlyOneConcurrentClaimAndStartSucceeds`, `givenTwoStoreInstances_whenRacingClaimBatches_thenEveryDeliveryClaimedOnceAndNoEndpointHasTwoInFlight`; S6 `TwoInstanceClaimExclusivityIntegrationTest.givenTwoInstancesAndSkewedBacklog_whenBothPollConcurrently_thenInvariantsHoldAndEveryDeliveryDeliveredExactlyOnce` (400 deliveries, each claimed once by one of two instances) |
| At most one attempt in flight per endpoint across all instances | `DeliveryStoreIntegrationTest.givenEndpointWithInFlightDelivery_whenClaimBatch_thenNoSecondClaimForThatEndpoint`, `givenCommittedInFlightAfterCandidateSelection_whenClaimBatch_thenFreshSnapshotPreventsDoubleInFlight`; INV-1 sampled every 20 ms in S1 to S10 |
| A claim never waits for a control row another session holds; it skips that endpoint and claims it on a later poll | `DeliveryStoreIntegrationTest.givenControlRowLockedByAnotherSession_whenClaimBatch_thenEndpointSkippedAndOthersClaimed`; S7 `TwoInstanceClaimExclusivityIntegrationTest.givenControlRowHeldByForeignSession_whenPolling_thenEndpointSkippedThenClaimedAfterRelease` |
| Fair claiming: a large old backlog of one tenant does not starve others | `DeliveryStoreIntegrationTest.givenTwoProjectsWithSkewedBacklog_whenClaimBatch_thenFreshProjectIsServedAndPerProjectCapHolds`; S6 with the per-poll fairness evaluation (`ClaimFairness`, unit-tested in `ClaimFairnessTest`) |
| One tenant's slow endpoints occupy at most `max-concurrent-per-project` workers; another tenant is delivered at once | S1 `SlowTenantIsolationIntegrationTest.givenSlowTenantHoldingFourSlots_whenFastTenantDue_thenFastTenantDeliveredWithinTwoSecondsAndNoHttpOnSchedulerThreads`, `DeliveryExecutionIsolationIntegrationTest` |
| No webhook HTTP on a scheduler thread | INV-7 in S1 to S10 (client-side thread names, all `delivery-worker-N`), `DeliveryExecutionIsolationIntegrationTest` |
| In-flight attempts never exceed the worker pool, and a full pool claims nothing and hands nothing back | S9 `SlowTenantIsolationIntegrationTest.givenPoolOfTwoAndTenBlockedDeliveries_whenPollingRepeatedly_thenNeverMoreThanTwoInFlightAndNoWorkerSaturatedRows`; INV-2 in S1 to S10; `DeliveryDispatcherTest.givenPoolFull_whenPoll_thenNoClaimAttempted` |
| The total deadline bounds a whole attempt, whatever phase stalls | S2 `TotalDeadlineIntegrationTest.givenSlowDripReceiver_whenDispatched_thenAttemptSucceededWithTotalDeadlineExceededWithinBudget`, S2b `givenReceiverNeverSendsStatus_whenDispatched_thenRetryScheduledWithTotalDeadlineExceeded`; `SsrfSafeWebhookTransportDeadlineIntegrationTest` |
| A crash before HTTP consumes no attempt; another instance recovers and delivers | S3 `CrashAndFencingWindowsIntegrationTest.givenClaimWithoutStart_whenLeaseExpiresAndOtherInstanceRecovers_thenNoAttemptConsumedAndDeliveredOnce`; `DeliveryStoreIntegrationTest.abandonedClaimBeforeStartConsumesNoAttempt` |
| A crash after HTTP is recorded as an `UNKNOWN` attempt and the delivery is sent again (the at-least-once window) | S4 `CrashAndFencingWindowsIntegrationTest.givenCrashAfterHttpBeforeFinish_whenOtherInstanceRecoversAndRedelivers_thenExactlyOneDuplicateAndUnknownAttemptRecorded` |
| In S1 to S10, which script no retryable failure after the receiver has processed a request, every duplicate a receiver sees belongs to a delivery with an `UNKNOWN` attempt (the other source of duplicates is described below the table) | INV-6 in S1 to S10 (receiver request log against `delivery_attempts`) |
| Attempt accounting: `attempt_count` equals the attempt rows and `cycle_attempt_count <= max_attempts`; one `STARTED` attempt per delivery | INV-5 and INV-3 in S1 to S10; `uq_attempt_started` (V11) |
| The V10 shape constraints are never violated by the engine | INV-4 in S1 to S10 (constraints present and validated; no integrity violation raised or logged) |
| Duplicate terminalization is idempotent | `DeliveryStoreIntegrationTest.concurrentCompletionsFinalizeExactlyOneStoredResult`, `givenRecoveryAndFinishAttemptRacing_whenBoth_thenExactlyOneOutcomePersisted` |
| Endpoint disable or delete excludes deliveries from claims and keeps their history | `DeliveryStoreIntegrationTest.disabledEndpointCannotBeClaimedOrStarted`, `givenDisabledOrDeletedEndpoint_whenClaimBatch_thenExcluded`, `cancellationWinsOverLateCompletionAndRetainsDeletedEndpointHistory` |
| A URL change retargets the endpoint's non-terminal deliveries only, touching nothing but `destination_url`, and never another tenant's rows | `EndpointLifecycleIntegrationTest.givenQueuedAndInFlightDeliveries_whenPatchUrl_thenNonTerminalRowsRetargetedAndTerminalRowsUntouched`, `givenEndpointOfOtherProject_whenPatchUrl_thenOtherTenantsDeliveriesUntouched`, `givenOtherProjectsEndpointId_whenPatchUrl_thenNotFoundAndNothingRetargeted`; `DeliveryStoreIntegrationTest.givenForeignProject_whenLockControlRowOrRetarget_thenNothingLockedCreatedOrChanged` |
| A URL change takes the control row before the endpoint row, never waits for a worker and does not deadlock with claims | `EndpointLifecycleIntegrationTest.givenPatchedField_whenUpdatedInsideTransaction_thenControlRowLockedOnlyForUrlChange`, `givenEndpointRowHeldByAnotherSession_whenPatchUrl_thenControlRowAlreadyHeldAndClaimsSkipTheEndpoint`, `givenWorkerHoldsDeliveryRowLock_whenPatchUrl_thenPatchSkipsThatRowAndSweepRetargetsItLater`, `givenPatchUrlAndClaimRace_whenRepeated_thenNoDeadlockAndEveryClaimedRowHasOldOrNewUrlOnly` |
| Retargeting is bounded (statements of at most 500 rows, at most 20 per request) and reconciliation retargets the rest, rows skipped and rows of a racing fan-out | `EndpointLifecycleIntegrationTest.givenTwelveHundredQueuedDeliveries_whenPatchUrl_thenAllRetargetedInThreeBatches`; `DeliveryStoreIntegrationTest.givenQueuedDeliveries_whenRetargetInTransaction_thenBoundedStatementsAndReconciliationRetargetsTheRest`, `givenStaleRowFromFanoutRace_whenReconcileRuns_thenRetargeted`, `givenStaleDestination_whenLeaseRecoveryTickRuns_thenReconciledInTheSameTick`; `DeliveryHousekeepingPlanIntegrationTest` (EXPLAIN gate) |
| Endpoint deletion cancels the endpoint's queued deliveries with `ENDPOINT_DELETED` and closes their cycles, leaving other endpoints' and other tenants' rows untouched; an unknown, foreign or already deleted endpoint is `404` and changes nothing | `EndpointDeletionIntegrationTest.givenQueuedDeliveries_whenDeleteEndpoint_thenPendingAndRetryScheduledCancelledWithEndpointDeletedAndCyclesClosed`, `givenEndpointNotDeletableInProject_whenDeleteEndpoint_thenNotFoundAndNothingCancelled`; `DeliveryStoreIntegrationTest.givenForeignProject_whenCancelQueuedDeliveriesForEndpoint_thenNothingCancelled`; `EndpointDeletionHttpIntegrationTest.givenQueuedDelivery_whenDeleteOverHttp_then204AndDeliveryCancelledWithEndpointDeleted` |
| An attempt in flight when its endpoint is deleted records its real result: `DELIVERED` on success, `CANCELLED`/`ENDPOINT_DELETED` otherwise; its `STARTED` attempt is never aborted and stale workers stay fenced | `EndpointDeletionIntegrationTest.givenEndpointDeletedWhileAttemptInFlight_whenFinishAttemptRetryable_thenDeliveryCancelledAndRealOutcomeRecorded`, `givenEndpointDeletedWhileAttemptInFlight_whenFinishAttemptSucceeds_thenDelivered`, `givenInProgressDelivery_whenEndpointDeleted_thenAttemptOutcomeIsNotAborted`, `givenStaleWorker_whenFinishAttemptAfterDeletion_thenFencingStillRejects`; `DeliveryStoreIntegrationTest.givenDeletedEndpoint_whenFinishAttempt_thenAttemptKeepsResultAndDeliveryCancelledUnlessSucceeded` |
| A deletion takes the control row, then the `endpoints` row, then delivery rows with `SKIP LOCKED`; it never deadlocks with claims, workers, housekeeping, URL changes or replays | `EndpointDeletionLockOrderIntegrationTest` (ten two-session and race tests, including `givenClaimTransactionHoldsEndpointControlRow_whenDeleteEndpoint_thenDeleteWaitsThenCompletesWithoutDeadlock`, `givenDeleteHoldsControlAndEndpointRows_whenClaimRunsWithSkipLocked_thenClaimReturnsNoRowsImmediately` and 20-round races against PATCH, replay and workers with housekeeping) |
| Deletion is bounded (statements of at most 500 rows, at most 20 per request), times out with `503` and `Retry-After`, and the deleted-endpoint sweep cancels what it left | `EndpointDeletionIntegrationTest.givenTwelveHundredFiftyQueuedDeliveries_whenDeleteWithMaxTwoBatches_thenOneThousandCancelledInRequestAndSweepCancelsTheRest`, `givenLockTimeoutWaitingForControlRow_whenDeleteEndpoint_thenServiceUnavailableWithRetryAfter`, `givenPendingDeliveryInsertedAfterEndpointSoftDelete_whenSweepRuns_thenCancelledWithEndpointDeleted`, `givenDeletedEndpointOlderThanSevenDays_whenSweepRuns_thenRowLeftForHorizonSweep`; `DeliveryStoreIntegrationTest.givenQueuedDeliveriesOfDeletedEndpoint_whenCancelInTransaction_thenBoundedStatementsAndSweepCancelsTheRest`, `givenDeletedEndpointQueuedRow_whenLeaseRecoveryTickRuns_thenCancelledInTheSameTick`; `EndpointDeletionHttpIntegrationTest.givenLockTimeoutWaitingForControlRow_whenDeleteOverHttp_then503WithRetryAfterAndNoInternals`; `DeliveryHousekeepingPlanIntegrationTest` (EXPLAIN gate of the sweep) |
| A disabled endpoint's queued work expires with `ENDPOINT_DISABLED_HORIZON_EXPIRED`; re-enabling resets no budget | `EndpointLifecycleIntegrationTest.givenDisabledEndpointWithQueuedDelivery_whenHorizonPasses_thenDeadLetteredWithEndpointDisabledHorizonExpired`, `givenDisabledEndpoint_whenReenabled_thenDeliveryClaimableAndBudgetsUnchanged`, `givenDisabledEndpoint_whenListDue_thenExcluded` |
| Tenant isolation of every store read and mutation | `DeliveryStoreIntegrationTest.crossTenantReadsAndMutationsAreDenied`, `databaseRejectsCrossProjectReferencesInvalidStateAndRawResponseStorage` |
| Housekeeping is set-based, needs no admission and compares on the database clock | `DeliveryStoreIntegrationTest.givenThousandExpiredLeases_whenRecoverExpiredLeasesLoop_thenAllRecoveredWithinThreeBatchesAndNoAdmission`, `givenTwelveHundredExpiredQueuedRows_whenExpireHorizonsLoop_thenThreeBatchesAndAllDeadLettered`, `givenJvmClockBehindDatabase_whenFinishAttemptRetryable_thenDueTimeClampedNotThrown` |
| Graceful drain: shutdown finishes in-flight attempts within the phase timeout and claims nothing after stop | S8 `DeliveryEngineLifecycleIntegrationTest.givenInFlightAttempts_whenContextCloses_thenDrainedWithoutNewClaimsWithinPhaseTimeout`, `DeliveryDispatcherLifecycleIntegrationTest` |
| The outbox publisher keeps publishing while every delivery worker is busy | S10 `DeliveryEngineLifecycleIntegrationTest.givenSaturatedWorkers_whenOutboxRowPending_thenPublishedWithinTwoSeconds` |

HookRelay provides at-least-once delivery, not exactly-once. A receiver can be sent a request it
has already processed in two ways, and both reuse the `webhook-id`:

1. **Lease expiry.** A worker sent the request but its result was not recorded before its lease
   expired: the process crashed or stalled after the HTTP exchange (S4), the lease expired while
   the request was still running (S5), or an attempt was still running when the shutdown drain
   timed out. Lease recovery records the attempt as `UNKNOWN` with `LEASE_EXPIRED` and the
   delivery is sent again.
2. **A retryable outcome for a request the receiver had processed.** The receiver committed its
   work, but HookRelay saw a retryable result: the connection was reset or failed after the
   request was sent (`TRANSPORT_FAILURE`), a read or the total deadline expired before the status
   line arrived (`TIMEOUT`, `TOTAL_DEADLINE_EXCEEDED`), or a proxy or load balancer in front of the
   receiver answered `5xx`, `408` or `429` after the origin had processed the request. The attempt
   is recorded as `RETRYABLE_FAILURE` with that code, not as `UNKNOWN`, and the delivery is retried
   on the schedule of section 4 while its cycle can take another attempt. HookRelay cannot tell
   this case from a request that never reached the receiver; it is inherent to HTTP, and no
   timeout setting removes it.

S4 and S5 prove the first kind. The second follows from the classification table in section 3:
every retry of a delivery carries the same `webhook-id` and body. A manual replay of a
dead-lettered delivery (section 5) is also sent with the same `webhook-id`, because it opens a new
cycle of the same delivery. Consumers must deduplicate by `webhook-id` (the delivery id); see
[`receiving-webhooks.md`](receiving-webhooks.md) section 7.

## 8. Operational configuration

Configuration lives in `DeliveryDispatcherProperties` (prefix `hookrelay.delivery.dispatcher`),
`RetryPolicyProperties` (prefix `hookrelay.delivery.retry`) and `WebhookTransportProperties` (prefix
`hookrelay.delivery.transport`). `application.yml` lists every key with its default. The dispatcher is disabled by default
(`hookrelay.delivery.dispatcher.enabled=false`) and must be explicitly enabled.

| Key | Default | Meaning |
|---|---|---|
| `hookrelay.delivery.dispatcher.enabled` | `false` | Operator switch; `application.yml` binds it to `DELIVERY_DISPATCHER_ENABLED` |
| `hookrelay.delivery.dispatcher.instance-id` | `<hostname>-<pid>` | Lease owner of claimed rows, `[A-Za-z0-9._:-]{1,80}` |
| `hookrelay.delivery.dispatcher.polling-interval` | `250ms` | Longest pause between two claims: the cadence while no attempt finishes |
| `hookrelay.delivery.dispatcher.min-claim-interval` | `25ms`, or `polling-interval` when that is shorter (not set in `application.yml`) | Shortest pause between two claims; a finished attempt ends the pause early, not before this (an explicit value must be positive and at most `polling-interval`, otherwise startup fails; equal to it turns the completion trigger off) |
| `hookrelay.delivery.dispatcher.max-concurrent-claims` | `16` | Delivery worker threads and the most attempts in flight per instance |
| `hookrelay.delivery.dispatcher.lease-duration` | `60s` | Lease of a claimed delivery (1 s to 5 min) |
| `hookrelay.delivery.dispatcher.recovery-interval` | `5s` | Delay between lease-recovery ticks (each followed by endpoint reconciliation) and between horizon-expiry ticks |
| `hookrelay.delivery.dispatcher.housekeeping-batch-size` | `500` | Rows one lease-recovery, horizon-expiry or endpoint-reconciliation statement handles (1 to 1,000) |
| `hookrelay.delivery.dispatcher.max-batches-per-tick` | `20` | Most batches per housekeeping tick (1 to 100); a tick handles at most batch size x this many rows per job |
| `hookrelay.delivery.dispatcher.max-concurrent-per-project` | `4` | Attempts one project may have in flight on this instance, and the most rows of one project per claim; per instance, approximate |
| `hookrelay.delivery.dispatcher.rate-per-project-per-second` | `20` | Attempt starts per project per second on this instance; per instance, approximate |
| `hookrelay.delivery.retry.schedule` | `10s,1m,5m,30m,2h,5h,10h` | Retry steps; a cycle makes steps + 1 attempts (section 4) |
| `hookrelay.delivery.retry.cycle-horizon` | `24h` | Cycle start to deadline (1 s to 24 h) |
| `hookrelay.delivery.retry.max-retry-after` | `1h` | Longest Retry-After honoured (0 to 24 h) |
| `hookrelay.delivery.retry.deadline-margin` | `60s` | No retry later than deadline minus this |
| `hookrelay.delivery.retry.policy-version` | `v2` | Label persisted with each new cycle |
| `hookrelay.delivery.transport.connect-timeout` | `3s` | TCP connect, and waiting for a pooled connection |
| `hookrelay.delivery.transport.handshake-timeout` | `3s` | Socket read timeout during the TLS handshake |
| `hookrelay.delivery.transport.response-timeout` | `5s` | Socket read timeout after the request was sent |
| `hookrelay.delivery.transport.total-timeout` | `10s` | Bound of the whole attempt (watchdog abort); must be positive |
| `hookrelay.delivery.transport.max-response-body-bytes` | `8192` | Response-body bytes read and held per attempt, counted as received (maximum 1 MiB); a longer body's exchange is aborted without reading the rest, and no body is stored |
| `hookrelay.delivery.transport.max-connections` | `16` | Connection pool size; connections are never reused |
| `hookrelay.delivery.transport.max-connections-per-route` | `max-connections` | Per pinned `IP:port`; several endpoints can share one route |
| `hookrelay.delivery.transport.ssl-bundle` | unset | Spring Boot SSL bundle that verifies receiver certificates |
| `spring.task.scheduling.pool.size` | `6` | Scheduler threads, one per loop (`hookrelay-sched-*`): outbox, dispatch, lease recovery, horizon expiry, retention, offboarding (console only) |
| `spring.task.scheduling.shutdown.await-termination` | `true` | Let a loop finish its statement at shutdown |
| `spring.task.scheduling.shutdown.await-termination-period` | `15s` | Upper bound of that wait |
| `spring.lifecycle.timeout-per-shutdown-phase` | `20s` | Shutdown phase budget; the dispatcher drains for this minus 1 s |

`retry-base-seconds`, `retry-max-seconds` and `cycle-deadline` under `hookrelay.delivery.dispatcher`
were bound but never read; remediation step R4.1 removed them (audit M-04). Because an unknown key
fails startup, a deployment that still sets one of them must drop it, and set the retry policy under
`hookrelay.delivery.retry` instead. The retry policy beans exist with the dispatcher disabled, so an
invalid `hookrelay.delivery.retry` block fails every startup.

Per-endpoint concurrency is not configurable: exactly one attempt per endpoint is in flight
fleet-wide (section 7). Remediation step R3.2 removed `max-concurrent-per-endpoint` and
`rate-per-endpoint-per-second`. An unknown key under `hookrelay.delivery.dispatcher` fails startup
("left unbound"), so a removed key cannot stay in a deployment unnoticed.

Startup rules (fail fast). When the dispatcher is enabled, the application refuses to start
unless:

1. `hookrelay.signing.encryption-key` (`SIGNING_ENCRYPTION_KEY`, a base64-encoded 256-bit key) is
   configured. `DeliveryDispatcherStartupValidator` aborts context startup with an
   `IllegalStateException` that names the key; the message never contains key material. Without
   this rule the process would report healthy while every delivery failed for lack of a signing
   key.
2. `attempt budget + preparation margin <= lease-duration`, so a claim can prepare and then run
   its attempt within its lease. The attempt budget is `connect-timeout + handshake-timeout +
   total-timeout + 5 s` (3 + 3 + 10 + 5 = 21 s by default). The preparation margin is the larger
   of 5 s and 4 x `spring.datasource.hikari.connection-timeout` (8 s with the default 2 s), read
   from the running Hikari pool, also behind a JDBC wrapper (another pool gets the 5 s floor and a
   WARN at startup): the worker takes a pooled connection four times between the claim
   and the start of the attempt, and each wait may last up to that timeout and still succeed. The
   shortest accepted lease is therefore 29 s by default; the default 60 s leaves 31 s. At run time
   an attempt starts only while at least the attempt budget of its lease remains (ADR-017
   decision 4); a lease equal to the attempt budget alone would hand back every claim.
3. `response-timeout <= total-timeout`.
4. `max-connections >= max-concurrent-claims`, so no worker waits for a connection.
5. `spring.task.scheduling.pool.size >= 4`, one scheduler thread per loop. With
   `hookrelay.retention.enabled=true` the retention job's configuration requires one more
   (remediation step R5.2): the pool must cover every loop the instance runs.

`DeliveryTimingInvariants` checks rules 2 to 5 and reports every violation in one
`IllegalStateException` that names the keys and their values. With the dispatcher disabled, no
dispatcher, worker, signer, worker pool or validator bean exists and a blank key is still accepted
at startup; endpoint creation and secret rotation then fail with `SigningUnavailableException`, as
before.

Sizing. Raising `max-concurrent-claims` raises the worker threads, and `max-connections` must
follow (rule 4). Each running attempt uses a database connection only for its short start and
finish transactions. The database pool is sized against these threads below.

### Database connection budget (remediation step R3.4)

One Hikari pool serves Tomcat request threads, the scheduler loops, the fan-out listeners and the
delivery workers. Each component reserves connections as follows:

| Component | Threads | Connection use | Connections reserved |
|---|---|---|---|
| HTTP requests (Tomcat) | `server.tomcat.threads.max`, `${HTTP_MAX_THREADS:48}` | Up to 3 short statements in the admission filter (key lookup, `last_used_at` write at most once per key per sampling window (R5.3), rate-limit UPSERT), then the handler's transaction | Web floor of 4, plus whatever the background components leave |
| Scheduler loops | `spring.task.scheduling.pool.size` (6) | One connection at a time per loop (outbox claim and mark, dispatcher claim, housekeeping batches, retention batches, the offboarding job's short transactions, never during its Keycloak calls) | 6 |
| Fan-out listeners | `hookrelay.fanout.concurrency` (2) | One transaction per listener | 2 (0 when `hookrelay.fanout.enabled=false`) |
| Delivery workers | `hookrelay.delivery.dispatcher.max-concurrent-claims` (16) | Short transactions before and after the HTTP exchange, never during it | `min(max-concurrent-claims, 8)` (0 when the dispatcher is disabled); HTTP time dominates an attempt |
| Delivery queue sampler (R6.1, ADR-022) | 1 daemon thread, `metrics-sampler`, with the dispatcher enabled | One read-only statement per `hookrelay.metrics.sampler.interval` (30 s), at most 2 s (statement timeout) | 0: not reserved; a pool timeout fails only that sample, which the next interval retries |
| Pool | `spring.datasource.hikari.maximum-pool-size`, `${DB_POOL_MAX_SIZE:24}` | | `>= 6 + 2 + 8 + 4 = 20` with every component on |

| Key | Default | Environment variable | Meaning |
|---|---|---|---|
| `spring.datasource.hikari.maximum-pool-size` | `24` | `DB_POOL_MAX_SIZE` | Pool size; must cover the budget above |
| `spring.datasource.hikari.minimum-idle` | `2` | `DB_POOL_MIN_IDLE` | Idle connections kept open |
| `spring.datasource.hikari.connection-timeout` | `2000` (ms) | `DB_CONNECTION_TIMEOUT_MS` | Longest wait for a pooled connection (Hikari minimum 250 ms) |
| `server.tomcat.threads.max` | `48` | `HTTP_MAX_THREADS` | Tomcat request threads |
| `spring.datasource.hikari.data-source-properties.socketTimeout` | `60` (s) | `DB_SOCKET_TIMEOUT_SECONDS` | pgjdbc read timeout of every pooled connection; `0` disables it (never in production) |
| `hookrelay.database.migration-socket-timeout-seconds` | `0` (s, no bound) | `DB_MIGRATION_SOCKET_TIMEOUT_SECONDS` | Read timeout of Flyway's migration connections, replacing `socketTimeout` while Flyway holds them |

Startup rule (fail fast). `ConnectionBudgetValidator` aborts startup with an
`IllegalStateException` when `maximum-pool-size < spring.task.scheduling.pool.size +
fan-out listeners + min(workers, 8) + 4`. The message names the keys and their values only. A
component that is switched off reserves nothing, so a deployment with fan-out and the dispatcher
disabled needs 6 + 4 = 10 connections (the scheduler pool counts whether or not each loop runs). When `server.tomcat.threads.max` is more than twice the pool,
startup logs a WARN but continues: those requests can only wait for a connection.

Exhaustion behaviour. A request that gets no connection within `connection-timeout` is answered
at once with `503 Service Unavailable`, `application/problem+json` detail "Database is temporarily
unavailable", `Retry-After: 2` and `Cache-Control: no-store`, both from the admission filter and
from controllers (a `@Transactional` method reports the timeout as
`CannotCreateTransactionException`, which is mapped only when a pool timeout caused it). Transient
database failures (query timeouts, lock timeouts, deadlocks) and connections lost while a statement
runs (below) get the same 503. Integrity violations and other non-transient failures stay 500. The
response never contains SQL, SQL states, host names or exception messages. Ingestion durability is
unchanged: a 503 means nothing of the failed transaction was committed, and the client retries.
The signing-unavailable 503 now also carries `Retry-After: 5` and `Cache-Control: no-store`.

The maintainer approved these numbers on 2026-12-02 as the private-beta budget; the capacity
benchmarks (remediation steps R5.4 and R5.4b, docs/capacity/README.md) did not require a change,
and the completion-triggered claim of R5.4b still holds one connection at a time on the dispatch
thread. Environment variables change them without a rebuild.

Database hang behaviour (defect R9.1-D1, a follow-up of this step, 2026-12-11). A database that
stops answering without closing its connections (a frozen host or container, a network partition)
used to block every thread that had a statement in flight, without limit: PostgreSQL's
`statement_timeout` and `lock_timeout` cannot fire on a frozen server, the cancel request of a JDBC
query timeout is not answered either, and HikariCP validates a borrowed connection only after
500 ms of idleness, so a recently used one is handed out unchecked. R9.1's failure injection
(`docker pause` of PostgreSQL) reproduced it on the fan-out listener, blocked in
`PgConnection.getTransactionIsolation` under `EventFanoutService.fanOut`. pgjdbc's `socketTimeout`
now bounds every read on a pooled connection (`DB_SOCKET_TIMEOUT_SECONDS`, default 60 s); it is a
driver property, so it covers HTTP request threads, the fan-out listeners, the outbox publisher, the
dispatcher and workers and every scheduler loop alike.

- The bound is twice the longest legitimate wait for one reply. Statements with a server-side bound
  take at most 10 s (`statement_timeout` of fan-out, retention batches and endpoint deletion; the
  metrics sampler 2 s). Spring transaction timeouts (fan-out and delivery worker 10 s, rejection
  record 5 s, retention batch 30 s) end a transaction's statements at most 30 s after it began.
  Statements without a server bound (claims, `FOR UPDATE` and `pg_advisory_xact_lock` waits, HTTP
  handlers) wait only for those transactions.
- Startup refuses a value that is not a whole number of seconds from 0 to 2147483
  (`DatabaseSocketTimeoutValidator`, a bean post-processor on the `HikariDataSource`, so before the
  pool connects or Flyway migrates): pgjdbc 42.7.14 ignores a negative value and overflows a larger
  one. Production rule CFG-17 also refuses 0, which disables the bound. A `socketTimeout` parameter
  in `SPRING_DATASOURCE_URL` wins over the property, in pgjdbc and in both checks.
  `deploy/compose.prod.yml` does not forward the variable, so production runs with the default.
- On expiry pgjdbc closes the connection (`08006`, "An I/O error occurred while sending to the
  backend"), and HikariCP evicts it. In a transaction the rollback then fails on the closed
  connection (`Connection is closed`, no SQLSTATE) and Spring reports a `TransactionSystemException`
  that keeps the statement's failure as its application exception. The fan-out consumer classifies
  both as infrastructure: it pauses with backoff and leaves the notification unacknowledged, so
  nothing is rejected or dead-lettered, and the event fans out once after the database answers.
  `DatabaseUnavailability` classifies the lost-connection SQLSTATEs (`08000`, `08001`, `08003`,
  `08004`, `08006`; not `08P01` protocol violation, `08007` transaction resolution unknown, or
  pgjdbc's `08S01`, which reports an oversized result, an unexpected end-of-stream message or a
  failed network-timeout change and repeats on retry), the server-shutdown SQLSTATEs (`57P01`,
  `57P02`, `57P03`: a stopping, crash-resetting or starting server ended or refused the session,
  defect R9.2-GD2-DB-TRANSITION), and a failed rollback after a temporary failure, as temporary, so
  HTTP requests get the 503 above. Background loops log the failure and retry on their next run.
- A connection lost during `COMMIT` stays a 500: the rollback after the failed commit fails on the
  closed connection, and Spring raises a `TransactionSystemException` without an application
  exception ("Commit exception overridden by rollback exception"), which is not temporary, because
  the server may have applied the `COMMIT` (the review's probe found the row committed once the
  paused server resumed). A client that retries an ingestion with the same `Idempotency-Key` gets
  the original event if it was committed (`Idempotent-Replayed: true`). The fan-out consumer pauses
  on it as on any `TransactionSystemException`.
- A 503 therefore means that nothing of the failed transaction was committed, not that nothing of
  the request was. A request that runs several transactions can be answered 503 after an earlier
  one committed (account deletion's first transaction, as with the pool-timeout 503 above). A
  statement outside a transaction (autocommit) whose reply is lost after the server applied it is a
  503 although its effect persists. On HTTP paths those are bookkeeping writes that a retry repeats:
  the machine API's rate-limit counter (`ProjectRateLimiter`), the console's charge-on-attempt quota
  charges (`ConsoleActionLimiter`), the replay quota charge (`ReplayAdmissionLimiter`) and the
  console user upsert (`UserProvisioningService.resolve`, `UserRepository.upsertFromToken`). The
  sampled `api_keys.last_used_at` write never produces a 503: `ApiKeyAuthService` logs and swallows
  its failure.
- PostgreSQL itself is not told. The server-side session of a timed-out connection keeps running,
  with its locks and its connection slot, until it notices the closed socket: when it next writes
  to the client, or when its own timeout fires once the server runs again. On a slow but alive
  database this means the client gives up after 60 s while the statement may still run. It never
  commits a transaction whose `COMMIT` was not sent.
- A write waiting behind a long lock holder, such as a transactional index build of a migration run
  by another instance during a rolling deploy, fails after 60 s as a connection failure and is
  retried, instead of waiting for the migration.
- Flyway's migrations do not use the runtime bound (`FlywayMigrationSocketTimeout` sets
  `DB_MIGRATION_SOCKET_TIMEOUT_SECONDS`, default 0, no bound, on each connection Flyway takes;
  HikariCP restores `socketTimeout` when Flyway returns it). A migration's index builds and
  backfills grow with the data, and a migration cut off by the runtime bound would fail every start.
  A start that hangs on a frozen database is visible: readiness never turns UP.
- `tcpKeepAlive`, `keepalive-time` and `max-lifetime` are unchanged: they detect dead idle
  connections, which HikariCP's validation on borrow already covers, and do not bound a read in
  progress.

Follow-up, not done (2026-12-11): bound the server side as well, so a session whose client gave up
does not keep running on a slow but alive database. Candidates are a role-level
`statement_timeout` below 60 s for the application role (`ALTER ROLE ... SET statement_timeout`;
the per-transaction `SET LOCAL` values override it, and because the same role runs the Flyway
migrations, migrations would need their own role or a `SET` of their own first) and
`client_connection_check_interval`, which makes PostgreSQL notice a closed client socket during a
long statement, plus `max_connections` headroom for abandoned sessions while they finish.

`DatabaseSocketTimeoutIntegrationTest` proves it with a 3 s bound: with PostgreSQL paused while the
fan-out waits inside a statement, the consumer pauses within the bound plus 5 s, without a
contention requeue, rejects nothing, and fans the event out exactly once after the pause ends; a
statement on a recently used connection fails within the bound as a temporary unavailability; a
lost `COMMIT` is not temporary and is answered 500; Flyway migrates through the unbounded wrapper
while pool connections keep the runtime bound. `DatabaseHangHttpIntegrationTest` proves the 503
over HTTP: a request waiting in the admission filter's rate-limit statement when PostgreSQL freezes
is answered 503 with `Retry-After` after the bound. Without the setting the hang tests block until
the database answers. `DatabaseSocketTimeoutStartupIntegrationTest` proves that a refused value
stops startup before any session to the database and before Flyway.

Saturation behaviour. With every worker busy, the poller claims nothing until a worker is free;
due deliveries stay `PENDING` or `RETRY_SCHEDULED` in PostgreSQL. A slow tenant holds at most
`max-concurrent-per-project` workers, so other tenants keep being delivered.

## 9. Known limitations

- At-least-once delivery: a receiver can be sent a request it has already processed, always with
  the same `webhook-id` (section 7). This happens (1) when a sent request's result is not recorded
  before its lease expires (a crash or stall after the HTTP exchange, a lease that expires while
  the request runs, or an attempt still running when the shutdown drain times out), which leaves
  an `UNKNOWN`/`LEASE_EXPIRED` attempt; and (2) when the receiver processed a request but HookRelay
  recorded a retryable outcome for it (a transport failure after the request was sent, a read or
  total-deadline timeout, or a proxy's `5xx`, `408` or `429`), which leaves a `RETRYABLE_FAILURE`
  attempt with that code. Scenarios S4 and S5 (section 10) prove the lease-expiry windows; the
  second kind is inherent to HTTP and cannot be ruled out by HookRelay. Receivers deduplicate by
  `webhook-id`.
- The total deadline starts when the request is handed to the HTTP client. DNS resolution and URL
  validation run before it and are bounded by the resolver's own timeout.
- Per-project admission limits are per instance and approximate (audit M-30, accepted): several
  instances together can exceed a project's limits, and a restart resets the counters. One claim
  can also take up to `max-concurrent-per-project` rows of a project that already has attempts in
  flight on that instance, so an instance can briefly run more than the limit. Per-endpoint
  concurrency (exactly one in flight) is enforced fleet-wide in PostgreSQL. Scenario S6 runs two
  instances with the limits active.
- Under contention a claim can come away with less than it could have taken. Statement 1 ranks a
  project's oldest heads before statement 2 skips the control rows another claim holds, so when
  two instances claim at the same moment the second may get none of the rows the first holds,
  although the project has further idle endpoints. The project is still served by the first claim
  in that round, and the next poll claims the rest. S6 counts these skips
  (`skipsServedByOverlappingClaim`: 1 to 5 of 238 to 269 polls per run in six local runs).
- There is no per-endpoint start-rate limit; with one attempt in flight per endpoint, the start
  rate is bounded by the receiver's latency.
- Each poll probes the head of every active endpoint, so its cost grows with the number of active
  endpoints even when nothing is due.
- A delivery whose endpoint lacks a control row is not claimable until the next lease-recovery
  tick creates the row.
- Replay (section 5, ADR-020) is per delivery: there is no batch replay, `CANCELLED` deliveries
  cannot be replayed, cycles are listed by `GET /v1/deliveries/{deliveryId}/cycles` (R7.1,
  ADR-023) and no API lists the replay audit rows. Eligibility is
  checked before the key, so a repeat sent after the endpoint was disabled or deleted gets `409` or
  `404` rather than the earlier result. The quota counts requests that the replay transaction then
  refuses with `409`.
- ~~No customer-facing DLQ API yet (Step 8).~~ Dead letters are listed by
  `GET /v1/deliveries?status=DEAD_LETTERED` since remediation step R7.1 (ADR-023).
- `response_body` is never stored: ~~not captured by default (NULL); diagnostic capture is opt-in
  and bounded.~~ The V10 constraint `ck_attempt_response` requires it to be NULL (audit M-28);
  an attempt records its outcome, HTTP status, error code, duration and timestamps only.
- Endpoint disable pauses queued work; re-enable resumes without resetting budgets. The cycle
  deadline still applies while an endpoint is disabled: queued work that reaches it is
  dead-lettered with `ENDPOINT_DISABLED_HORIZON_EXPIRED`, and events fanned out while it is disabled
  create no delivery for it (ADR-019).
- Endpoint deletion cancels at most 10,000 queued deliveries in its own transaction; the rest, and
  rows another transaction held at that moment, are cancelled by the deleted-endpoint sweep on the
  next lease-recovery tick, which runs only where the dispatcher is enabled. Until then they stay
  `PENDING` or `RETRY_SCHEDULED` but are never claimed. The sweep looks back seven days; queued work
  of an endpoint deleted longer ago is dead-lettered at its deadline with `ENDPOINT_DELETED`.
  Deleting an endpoint does not cancel an attempt in flight: a webhook already being sent may still
  arrive, and is recorded as `DELIVERED`. Soft-deleted endpoints are never purged yet (R5.2).
- The deletion's 5 s `lock_timeout` turns a long wait for the endpoint's control row (held by a
  claim or a URL change) or for its `endpoints` row (held by a disable, rotation or replay) into a
  `503` with `Retry-After: 2`; the client repeats the request.
- After an endpoint URL change, a delivery that a worker held during the update or that a racing
  fan-out wrote can still be claimed with the previous URL until the next lease-recovery tick
  reconciles it (5 s by default, on an instance with the dispatcher enabled). Endpoints whose URL
  changed more than 24 hours ago are not reconciled.
- Endpoint and delivery URL limits are equal (2,048 canonical bytes; V15 widened
  `ck_delivery_destination` from 2,000, ADR-019), so every accepted URL is fanned out, retargeted,
  reconciled and replayed to. Endpoint reconciliation reads the endpoints whose URL changed recently
  through `idx_endpoints_url_changed_at` and then looks up only their deliveries.
- Housekeeping handles at most `housekeeping-batch-size x max-batches-per-tick` rows per job and
  tick (10,000 every 5 s by default). A larger backlog of expired leases or deadlines drains over
  several ticks.
- Worker retry times still come from the JVM clock; a skew of more than 5 s is logged
  (`delivery.clock_skew`) and clamped, not corrected. Keep the hosts synchronized (NTP).
- Retry policy (section 4): the schedule, attempts and horizon are global, not per tenant or per
  endpoint; there are no per-error-code attempt caps, so a dead destination uses all 8 attempts over
  about 17.6 h. A receiver's `Retry-After` is honoured only up to 1 h and never past the cycle
  deadline minus 60 s, so near the end of a cycle a retry can come earlier than the receiver asked.
  The cycle horizon cannot exceed 24 h (the `DeliveryPolicy` limit). A cycle keeps the horizon,
  policy version and attempt budget it started with; the schedule steps, `max-retry-after` and
  `deadline-margin` are read at every retry, so changing them also affects cycles already in
  progress (ADR-018).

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

The Compose smoke test proves the same flow against the packaged image (remediation step R7.3):
`scripts/verify-compose.py --e2e` enables fan-out and the dispatcher and adds an HTTPS receiver
container (`scripts/smoke-receiver.py`) at `receiver.smoke.test` on a globally routable address of
the disposable Compose network, trusted through the JVM's standard trust-store properties. It
reads the outcomes through the public read API and verifies every signature in Python: `200`
delivered with one `SUCCEEDED` attempt, `410` dead-lettered with `HTTP_4XX` and replayed into a
second dead-lettered cycle, `503` then `200` delivered on attempt 2, and `wrong.smoke.test` (same
receiver, name absent from the certificate) dead-lettered with `TLS_FAILURE`. No application
property is set or relaxed. Without `--e2e`, `--fanout` still stops at a committed `PENDING`
delivery.

### Execution-layer verification suite (remediation step R3.5)

`backend/src/test/java/com/hookrelay/delivery/execution/` turns the execution guarantees of
section 7 into repeatable scenarios. The scenarios are tagged `e2e` and run in `./gradlew check`.

- **Engine instances.** `EngineInstance` builds one complete engine from the production classes:
  its own Hikari pool, store, fan-out store, endpoint service, worker with the real
  `SsrfSafeWebhookTransport` and HMAC signer, admission, the production worker pool
  (`delivery-worker-N`) and a dispatcher with its own `instance-id`. Two instances share only
  PostgreSQL and the receiver, which is all two application instances share, because claim
  exclusion, lease fencing and recovery live in the database. The test drives each dispatcher loop
  explicitly on the instance's own scheduler thread (`hookrelay-sched-<id>`), so interleavings are
  decided by latches and database state, never by sleeps. Two separate JVMs are not yet
  evidenced: the Compose smoke test (R7.3) runs one backend container, so that evidence is
  deferred to the staging game day (R9.2), as ADR-017's R3.5 addendum records.
- **Evidence.** The transport is wrapped in a client-side thread recorder; the store and worker are
  subclasses that call the production code unchanged and record every claim (time window, free
  workers, admission view, rows), every returned attempt and every exception. The receiver records
  each request with its `webhook-id` and receive time, and can hold a reply until the test opens a
  latch (`ScriptedResponse.heldUntil`).
- **Invariants.** `InvariantSampler` checks INV-1 (no endpoint with two `IN_PROGRESS` rows),
  INV-2 (`IN_PROGRESS` rows per lease owner never above that instance's pool), INV-3 (one
  `STARTED` attempt per delivery) and INV-5 (attempt accounting) every 20 ms and at the end, and
  verifies the INV-4 constraints are present and validated. At the end of every scenario the
  suite checks INV-4 (no integrity violation raised or logged by any thread), INV-6 (the
  `webhook-id`s the receiver saw more than once are exactly the deliveries with an `UNKNOWN`
  attempt) and INV-7 (every client-side send ran on a `delivery-worker-N` thread).

| Scenario | Test class | Proven outcome |
|---|---|---|
| S1 slow tenant | `SlowTenantIsolationIntegrationTest` | 8 held deliveries of tenant A, 1 of tenant B, one poll: A holds exactly 4 workers, B is delivered within 2 s (27 to 58 ms locally); after release all 8 of A are delivered on their first attempt |
| S9 saturation | `SlowTenantIsolationIntegrationTest` | pool of 2 and 10 held deliveries: never more than 2 in flight, no claim while the pool is full, no hand-back and no `WORKER_SATURATED` row; all 10 delivered, each claimed once |
| S2 slow drip | `TotalDeadlineIntegrationTest` | `200` then one byte every 2 s with a 3 s total deadline: attempt `SUCCEEDED`/`TOTAL_DEADLINE_EXCEEDED`, delivered and worker free within 4 s |
| S2b no status | `TotalDeadlineIntegrationTest` | no status line: attempt `RETRYABLE_FAILURE`/`TOTAL_DEADLINE_EXCEEDED`, `RETRY_SCHEDULED` within 4 s |
| S3 crash before HTTP | `CrashAndFencingWindowsIntegrationTest` | A claims with a 1 s lease and dies; B recovers (`LEASE_EXPIRED`, no attempt) and delivers; one attempt, one request |
| S4 crash after HTTP | `CrashAndFencingWindowsIntegrationTest` | A sends, the receiver answers `200`, A dies before recording; B recovers (`UNKNOWN`/`LEASE_EXPIRED`) and delivers: two requests with one `webhook-id`, the one permitted duplicate |
| S5 lease expiry during a request | `CrashAndFencingWindowsIntegrationTest` | A's request is held past its lease; B recovers and delivers; A's late `finishAttempt` returns `false` and B's `DELIVERED` stands |
| S6 two instances | `TwoInstanceClaimExclusivityIntegrationTest` | 400 deliveries, 16 endpoints, 4 projects (one holding 250): all delivered, each claimed exactly once, 400 requests with 400 distinct `webhook-id`s, every poll with spare workers served every project that had an idle endpoint with work (or an overlapping claim of the other instance served it) |
| S7 contended control row | `TwoInstanceClaimExclusivityIntegrationTest` | a foreign session holds one endpoint's control row: that endpoint is skipped without waiting, the others are claimed, and it is claimed by the first poll after the session commits |
| S8 graceful drain | `DeliveryEngineLifecycleIntegrationTest` | closing a dispatcher-enabled application with 4 attempts in flight returns after they finish (2 s, phase timeout 20 s), leaves nothing in flight and does not claim the deliveries queued behind them |
| S10 outbox under saturation | `DeliveryEngineLifecycleIntegrationTest` | with every worker held, an accepted event's outbox row is published within 2 s (90 to 165 ms locally) |

Each scenario logs a one-line `R3.5 <scenario> summary` with its counts, the sampler summary and
its durations; the lines are in the JUnit XML `system-out` of the `e2eTest` task. The suite ran
in 28 to 46 s locally, including the container starts.

## 11. Files affected

- `backend/src/main/java/com/hookrelay/endpoint/application/EndpointService.java` — deletion in one
  transaction with `lock_timeout`/`statement_timeout`: control row, endpoint row, soft delete,
  bounded cancellation (R4.4)
- `backend/src/main/java/com/hookrelay/endpoint/application/EndpointDeliveryHooks.java` and
  `backend/src/main/java/com/hookrelay/delivery/application/DeliveryStoreEndpointDeliveryHooks.java`
  — `cancelQueuedDeliveries` (R4.4)
- `backend/src/main/java/com/hookrelay/delivery/repository/DeliveryStore.java` — bounded
  `cancelQueuedDeliveriesForEndpoint`, the deleted-endpoint sweep
  `cancelQueuedDeliveriesOfDeletedEndpoints`, and `finishAttempt` cancelling the delivery of a
  deleted endpoint unless the attempt succeeded (R4.4)
- `backend/src/main/java/com/hookrelay/delivery/application/DeliveryDispatcher.java` — the sweep
  after endpoint reconciliation in the lease-recovery tick (R4.4)
- `backend/src/main/java/com/hookrelay/config/LockNotAvailableExceptionTranslator.java` — SQLSTATE
  `55P03` as `CannotAcquireLockException`, answered `503` (R4.4)
- `backend/src/test/java/com/hookrelay/endpoint/application/EndpointDeletionIntegrationTest.java`,
  `EndpointDeletionLockOrderIntegrationTest.java`,
  `backend/src/test/java/com/hookrelay/endpoint/api/EndpointDeletionHttpIntegrationTest.java`,
  `backend/src/test/java/com/hookrelay/config/LockNotAvailableExceptionTranslatorTest.java` and the
  deletion cases of `DeliveryStoreIntegrationTest`, `DeliveryHousekeepingPlanIntegrationTest`,
  `DeliveryDispatcherTest` and `DeliveryStoreEndpointDeliveryHooksTest` (R4.4)

- `backend/src/main/resources/db/migration/V14__replay_audit_and_delivery_scoped_replay_keys.sql`
  — per-delivery replay keys, `delivery_replay_audit_events` with composite foreign keys,
  `project_replay_limits` (R4.3)
- `backend/src/main/resources/db/migration/V15__align_delivery_destination_limit.sql` —
  `ck_delivery_destination` widened to 2,048 bytes (R4.2b; deploy runbook section C)
- `backend/src/main/resources/db/migration/V16__add_endpoint_url_change_time.sql` —
  `endpoints.url_changed_at` with `idx_endpoints_url_changed_at` (R4.2b; deploy runbook section C).
  It is a separate migration from V15 so that no migration transaction locks both `endpoints` and
  `deliveries`, which would deadlock with the previous build during a rolling deployment.
- `backend/src/main/java/com/hookrelay/delivery/api/DeliveryReplayController.java`,
  `ReplayRequest.java`, `ReplayResponse.java` — `POST /v1/deliveries/{deliveryId}/replay`, key and
  body validation, `202`/`200` (R4.3)
- `backend/src/main/java/com/hookrelay/delivery/application/DeliveryReplayService.java`,
  `ReplayAdmissionLimiter.java`, `ReplayAdmissionProperties.java` and the exceptions
  `DeliveryNotFoundException`, `EndpointDisabledException`, `InvalidDeliveryStateException`,
  `ReplayKeyConflictException`, `ReplayRateLimitedException` — preflight, quota, fingerprint and the
  outside-the-transaction residual catch (R4.3)
- `backend/src/main/java/com/hookrelay/delivery/repository/DeliveryStore.java` — `replay` and
  `findReplay`; `EVENT_RETENTION`, also used by `FanoutStore` (R4.3)
- `backend/src/main/java/com/hookrelay/delivery/domain/ReplayResult.java`,
  `backend/src/main/java/com/hookrelay/auth/ProjectIdentity.java` (`apiKeyId`) and
  `ApiKeyAuthService.java`, `backend/src/main/java/com/hookrelay/common/ApiExceptionHandler.java`
  (`404`/`409`/`429` mappings) (R4.3)
- `backend/src/test/java/com/hookrelay/delivery/application/DeliveryReplayIntegrationTest.java`,
  `DeliveryReplaySigningUnavailableIntegrationTest.java`,
  `backend/src/test/java/com/hookrelay/delivery/api/DeliveryReplayHttpIntegrationTest.java` and the
  replay cases of `SchemaUpgradeIntegrationTest`, `OpenApiContractTest` and `ApiKeyAuthServiceTest`
  (R4.3)

- `backend/src/main/java/com/hookrelay/endpoint/application/EndpointDeliveryHooks.java` and
  `backend/src/main/java/com/hookrelay/delivery/application/DeliveryStoreEndpointDeliveryHooks.java`
  — what an endpoint mutation needs from the engine, without an `endpoint` → `delivery` import
  (R4.2)
- `backend/src/main/java/com/hookrelay/endpoint/application/EndpointService.java` — URL updates take
  the control row, then the endpoint row, and retarget non-terminal deliveries (R4.2)
- `backend/src/main/java/com/hookrelay/delivery/repository/DeliveryStore.java` —
  `lockEndpointDispatchControl`, bounded `retargetNonTerminalDeliveries`,
  `reconcileStaleDestinations` and the active-transaction guard (R4.2)
- `backend/src/main/java/com/hookrelay/delivery/application/DeliveryDispatcher.java` —
  `reconcileEndpointChanges()` at the end of the lease-recovery tick (R4.2)
- `backend/src/test/java/com/hookrelay/endpoint/application/EndpointLifecycleIntegrationTest.java`,
  `backend/src/test/java/com/hookrelay/delivery/application/DeliveryStoreEndpointDeliveryHooksTest.java`
  and the endpoint-lifecycle cases of `DeliveryStoreIntegrationTest`,
  `DeliveryHousekeepingPlanIntegrationTest` and `DeliveryDispatcherTest` (R4.2)

- `backend/src/main/java/com/hookrelay/delivery/application/RetryPolicyProperties.java`,
  `DeliveryPolicyProvider.java`, `RetrySchedulerConfiguration.java` and `RetryScheduler.java` —
  explicit retry schedule (`hookrelay.delivery.retry`), fail-fast validation, one cycle-policy
  source, jitter drawn on the calling thread, deadline clamp (R4.1)
- `backend/src/main/java/com/hookrelay/delivery/domain/DeliveryErrorCodes.java` — the engine's
  reason codes, including the new `RETRY_EXHAUSTED` (R4.1)
- `backend/src/main/java/com/hookrelay/delivery/repository/DeliveryStore.java` — terminal decision
  with distinct `RETRY_EXHAUSTED` and `RETRY_HORIZON_EXPIRED` reasons in `finishAttempt` and lease
  recovery (R4.1)
- `backend/src/main/java/com/hookrelay/delivery/application/DeliveryWorker.java` — cycle-relative
  attempt number and the persisted cycle deadline for backoff (R4.1)
- `backend/src/main/java/com/hookrelay/delivery/application/EventFanoutService.java` — cycle policy
  from `DeliveryPolicyProvider` (R4.1)
- `backend/src/main/java/com/hookrelay/delivery/application/DeliveryDispatcherProperties.java` —
  unused retry fields removed (R4.1)
- `backend/src/test/java/com/hookrelay/delivery/application/RetrySchedulerTest.java`,
  `RetryPolicyPropertiesTest.java`, `RetryPolicyBindingTest.java`, `DeliveryPolicyProviderTest.java`,
  `RetryJitterSourceTest.java` (with `RetryJitterProbe`) and the retry-policy cases of
  `DeliveryWorkerIntegrationTest`, `DeliveryStoreIntegrationTest` and `FanoutIntegrationTest` (R4.1)

- `backend/src/test/java/com/hookrelay/delivery/execution/` — execution-layer verification suite:
  `EngineInstance`, `EngineInfrastructure`, `InvariantSampler`, `ExecutionInvariants`,
  `ExecutionScenario`, `ClaimFairness` (with `ClaimFairnessTest`), `ThreadRecordingTransport`,
  `AbstractExecutionIntegrationTest` and the scenario classes `SlowTenantIsolationIntegrationTest`,
  `TotalDeadlineIntegrationTest`, `CrashAndFencingWindowsIntegrationTest`,
  `TwoInstanceClaimExclusivityIntegrationTest`, `DeliveryEngineLifecycleIntegrationTest` (R3.5)
- `backend/src/test/java/com/hookrelay/testsupport/tls/ScriptedResponse.java` and
  `TlsReceiver.java` — replies held until a latch opens (`heldUntil`) (R3.5)
- `backend/src/test/java/com/hookrelay/delivery/application/DeliveryWorkerTest.java` — outcome
  assertions on the `finishAttempt` arguments instead of stubbed statuses; worker-level fencing
  outcomes (audit M-27) (R3.5)

- `backend/src/main/java/com/hookrelay/delivery/repository/DeliveryStore.java` — set-based
  `recoverExpiredLeases` and `expireHorizons` with distinct expiry reasons, database-clock
  selections, retry times clamped to the database clock with a `delivery.clock_skew` WARN;
  `listExpiredLeases` and `listExpiredDeliveries` removed (R3.3)
- `backend/src/main/java/com/hookrelay/delivery/application/DeliveryDispatcher.java` — bounded
  housekeeping batch loops without admission (R3.3)
- `backend/src/main/java/com/hookrelay/delivery/application/DeliveryDispatcherProperties.java` —
  `housekeeping-batch-size` and `max-batches-per-tick` (R3.3)
- `backend/src/test/java/com/hookrelay/delivery/repository/DeliveryStoreIntegrationTest.java` and
  `DeliveryHousekeepingPlanIntegrationTest.java` — housekeeping throughput, fencing, race, reasons,
  clock-skew clamp and the EXPLAIN gate of the expiry selection (R3.3)

- `backend/src/main/java/com/hookrelay/delivery/repository/DeliveryStore.java` — `claimBatch`
  (three-statement fair claim), single-row `claim` on the same path, `ensureControlRows`, worker
  mutations on a single delivery-row lock, token-fenced transition; `lock()` removed (R3.2)
- `backend/src/main/java/com/hookrelay/delivery/repository/FanoutStore.java` — control rows for
  recipients in the fan-out statement (R3.2)
- `backend/src/main/java/com/hookrelay/delivery/application/DispatchControlService.java` —
  per-project admission only, `saturatedProjects`, `acquire` (R3.2)
- `backend/src/main/java/com/hookrelay/delivery/application/DeliveryDispatcher.java` — one batch
  claim per poll, control-row self-heal on the recovery tick (R3.2)
- `backend/src/main/java/com/hookrelay/delivery/application/DeliveryDispatcherProperties.java` —
  per-endpoint keys removed, unknown keys fail binding (R3.2)
- `backend/src/main/resources/db/migration/V12__fleet_claim_indexes_and_control_backfill.sql` —
  fleet-wide work indexes, control-row backfill, `project_dispatch_controls` deprecated (R3.2)
- `backend/src/test/java/com/hookrelay/delivery/repository/DeliveryClaimPlanIntegrationTest.java`
  and `FanoutStoreIntegrationTest.java` — EXPLAIN gate and fan-out control rows (R3.2)

- `backend/src/main/java/com/hookrelay/delivery/application/DeliveryDispatcher.java` — claim budget,
  hand-off to the worker pool, `WORKER_SATURATED` hand-back, `SmartLifecycle` drain (R3.1)
- `backend/src/main/java/com/hookrelay/delivery/application/DeliveryDispatcherConfiguration.java` —
  bounded `deliveryWorkerExecutor`, `DeliveryTimingInvariants` (R3.1)
- `backend/src/main/java/com/hookrelay/delivery/application/DeliveryTimingInvariants.java` — startup
  timing and sizing rules (R3.1)
- `backend/src/main/java/com/hookrelay/delivery/application/DispatchControlService.java` — locked
  admission, non-negative release, injectable clock (R3.1)
- `backend/src/main/java/com/hookrelay/delivery/transport/SsrfSafeWebhookTransport.java` — total
  deadline watchdog (R3.1)
- `backend/src/main/java/com/hookrelay/delivery/repository/DeliveryStore.java` — `releaseClaim`
  (R3.1)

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
  HTTP 500→200, 429→200, 400→dead-letter, timeout and preflight failure scenarios against real
  PostgreSQL with a mocked `WebhookTransport` (audit H-11: these send no HTTP; the executed HTTP
  proof is `EndToEndDeliveryIntegrationTest`, section 10)
- `backend/src/test/java/com/hookrelay/delivery/repository/DeliveryStoreIntegrationTest.java` —
  horizon expiry, DLQ state, duplicate terminalization, restart recovery, attempt history,
  preflight release fencing
- `backend/src/test/java/com/hookrelay/delivery/EndToEndDeliveryIntegrationTest.java` — executed
  end-to-end delivery over real PostgreSQL, RabbitMQ and TLS with independent signature checks
  (section 10)
