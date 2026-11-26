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
| Attempt still running when `total-timeout` expires, no status line yet | Retry (`TOTAL_DEADLINE_EXCEEDED`) |
| `total-timeout` expires while the response body is read | Outcome follows the status code; body dropped (`TOTAL_DEADLINE_EXCEEDED`) |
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
| Worker pool rejected a claimed delivery (defensive; impossible by construction) | Claim released; due again at once (`WORKER_SATURATED`); no attempt consumed |
| Max attempts exhausted             | Dead-letter (`DEAD_LETTERED`)                |
| Retry horizon exceeded while queued | Dead-letter by horizon expiry (`RETRY_HORIZON_EXPIRED`, `ENDPOINT_DISABLED_HORIZON_EXPIRED` or `ENDPOINT_DELETED`; section 5) |
| Lease expired before the attempt reported a result | Attempt `UNKNOWN`; retry, or dead-letter when the cycle cannot take another attempt (`LEASE_EXPIRED`; section 6) |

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
for retry times; the dispatcher claims due deliveries with `claimBatch` (section 7).

## 5. Persistent customer-visible DLQ

HookRelay's customer-visible DLQ is logically separate from RabbitMQ's broker-level dead-letter
exchange. It is represented by PostgreSQL rows in `DEAD_LETTERED` plus attempt/cycle history.

A delivery transitions to `DEAD_LETTERED` when:
1. A permanent failure occurs (most 4xx, SSRF rejection, TLS verification failure, or invalid
   destination).
2. Retry attempts are exhausted (cycle attempt count reaches `max_attempts`).
3. The retry horizon (cycle deadline) is exceeded.
4. A lease expires on the cycle's last attempt, or when the next retry would fall after the cycle
   deadline (lease recovery, section 6).

`deliveries.last_error_code` records why. The reasons written by housekeeping and by the
dispatcher's own release paths are:

| Reason | Written by | Meaning |
|---|---|---|
| `RETRY_HORIZON_EXPIRED` | horizon expiry | The cycle deadline passed while the delivery was queued (`PENDING` or `RETRY_SCHEDULED`) on an enabled endpoint. |
| `ENDPOINT_DISABLED_HORIZON_EXPIRED` | horizon expiry | The cycle deadline passed while the endpoint was disabled, so the work could not be attempted. Whether disabled endpoints keep queuing is decided by remediation step R4.2; this step only makes the reason honest. |
| `ENDPOINT_DELETED` | horizon expiry; also endpoint deletion through `cancel` | The endpoint was deleted. Horizon expiry writes it for queued work that the deleted-endpoint sweep (remediation step R4.4) has not cancelled yet; a deleted endpoint wins over a disabled one. |
| `LEASE_EXPIRED` | lease recovery | The worker's lease expired before its attempt reported a result (crash, stall or lost connection). The delivery is retried, or dead-lettered when the cycle cannot take another attempt; the attempt is `UNKNOWN`. |
| `WORKER_SATURATED` | claim hand-back (`releaseClaim`) | No worker could take a claimed delivery; it is due again at once (not a dead-letter reason, shown while it waits). |

Attempt-level codes (`HTTP_4XX`, `HTTP_5XX`, `TIMEOUT`, `TLS_FAILURE`, `SSRF_REJECTED` and the
others in section 3) are copied to `last_error_code` when an attempt result dead-letters a
delivery. Remediation step R4.1 adds `RETRY_EXHAUSTED` for attempt-budget exhaustion; until then
an exhausted delivery keeps the code of its last attempt.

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

## 6. Crash and lease recovery

- The dispatcher claims due deliveries in one set-based transaction: it locks the endpoints'
  `endpoint_dispatch_controls` rows with `FOR UPDATE SKIP LOCKED` and gives every claimed row a
  random `lease_token` and a lease expiry (`lease_expires_at`); see section 7.
- Preflight failures do not wait for lease expiry: `releasePreflightFailure` clears the lease at
  once (see "Preflight failures" in section 3). A claim the worker pool could not take is handed
  back the same way by `releaseClaim` (`WORKER_SATURATED`, due at once, no attempt).
- An attempt cannot outlive its lease by construction: startup fails unless `connect-timeout +
  handshake-timeout + total-timeout + 5 s <= lease-duration` (section 8), and the total deadline
  aborts the HTTP request when it expires. A late completion after a lease expiry can therefore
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
     `RetryScheduler.nextAttemptAt(cycle_attempt_count + 1, null, dbNow)`: relative to the
     delivery's cycle, so a replayed delivery's earlier cycles do not lengthen its backoff;
  3. mark the `STARTED` attempt of that lease `UNKNOWN` with error code `LEASE_EXPIRED` (an
     attempt of an earlier lease, or one that already has a result, is never touched);
  4. move each delivery, fenced on `IN_PROGRESS`, its lease token and the expired lease, to
     `RETRY_SCHEDULED` at that time, no earlier than the database clock and no later than the cycle
     deadline, or to `DEAD_LETTERED` when the cycle's attempt budget is used or the retry would
     fall after the deadline; `last_error_code` is `LEASE_EXPIRED` and the lease columns are
     cleared;
  5. close the current cycle of every dead-lettered delivery.
  If any selected row is not transitioned, the whole batch rolls back. The dispatcher also heals
  missing endpoint control rows once at the start of every lease-recovery tick.
- **Horizon expiry** (`DeliveryStore.expireHorizons`) is one statement per batch: it locks up to
  the batch size of `PENDING` or `RETRY_SCHEDULED` rows whose cycle deadline has passed, earliest
  deadline first, derives each row's reason from its endpoint (section 5), dead-letters them
  without inventing an attempt and closes their cycles. `IN_PROGRESS` rows are left to lease
  recovery.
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

- **One scheduler thread per loop.** `spring.task.scheduling.pool.size=4` gives the outbox
  publisher, the dispatcher poll, lease recovery and horizon expiry a thread each
  (`hookrelay-sched-1` to `-4`). Every loop uses `fixedDelay`, so a loop never overlaps itself, and
  a slow loop cannot delay another one.
- **No HTTP on a scheduler thread.** `DeliveryDispatcher.pollAndDispatch` only claims. Each claimed
  delivery is handed to the delivery worker pool: `max-concurrent-claims` platform threads named
  `delivery-worker-N` (default 16), so up to 16 attempts really run at once per instance.
- **Claim budget.** Each poll reserves the free workers, `min(max-concurrent-claims, workers -
  inFlight)`, claims at most that many rows in one claim, and returns the reservations the claim
  did not use. When every worker is busy the poll claims nothing and queries nothing: due work
  waits in PostgreSQL, not in memory, and no lease is taken for work that cannot start. The pool's hand-off queue holds as many tasks as the pool has
  threads, so a submission is never rejected; the rejection branch (hand-back with
  `WORKER_SATURATED`) is kept as a guard.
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

### Guarantees

- Lease fencing: a stale worker cannot overwrite a newer terminal or scheduled state.
- `finishAttempt` checks the lease token before mutating; stale completions are rejected.
- `DELIVERED`/`DEAD_LETTERED`/`CANCELLED` cannot be transitioned out of.
- Concurrent claims of the same delivery or endpoint: only one succeeds (control-row lock with
  `SKIP LOCKED`, fenced UPDATE on a fresh snapshot, lease token).
- At most one attempt per endpoint is in flight across all instances.
- Duplicate terminalization is idempotent (`finishAttempt` returns `false` the second time).
- Endpoint disable/delete excludes the delivery from claims (via the endpoint predicate) but
  retains history.
- All state mutations respect project/tenant isolation (project-scoped queries and FKs).
- One tenant's slow endpoints occupy at most `max-concurrent-per-project` workers; other tenants'
  due deliveries are claimed by the next poll (`DeliveryExecutionIsolationIntegrationTest`).

HookRelay provides at-least-once delivery, not exactly-once. A small window exists in which a
delivery may be attempted more than once (for example a worker crash after HTTP success but
before persisting the result, or an attempt still running when the shutdown drain times out).
Consumers should deduplicate by delivery ID.

## 8. Operational configuration

Configuration lives in `DeliveryDispatcherProperties` (prefix `hookrelay.delivery.dispatcher`) and
`WebhookTransportProperties` (prefix `hookrelay.delivery.transport`). `application.yml` lists every
key with its default. The dispatcher is disabled by default
(`hookrelay.delivery.dispatcher.enabled=false`) and must be explicitly enabled.

| Key | Default | Meaning |
|---|---|---|
| `hookrelay.delivery.dispatcher.enabled` | `false` | Operator switch; `application.yml` binds it to `DELIVERY_DISPATCHER_ENABLED` |
| `hookrelay.delivery.dispatcher.instance-id` | `<hostname>-<pid>` | Lease owner of claimed rows, `[A-Za-z0-9._:-]{1,80}` |
| `hookrelay.delivery.dispatcher.polling-interval` | `250ms` | Delay between two polls for due deliveries |
| `hookrelay.delivery.dispatcher.max-concurrent-claims` | `16` | Delivery worker threads and the most attempts in flight per instance |
| `hookrelay.delivery.dispatcher.lease-duration` | `60s` | Lease of a claimed delivery (1 s to 5 min) |
| `hookrelay.delivery.dispatcher.recovery-interval` | `5s` | Delay between lease-recovery ticks and between horizon-expiry ticks |
| `hookrelay.delivery.dispatcher.housekeeping-batch-size` | `500` | Rows one lease-recovery or horizon-expiry statement handles (1 to 1,000) |
| `hookrelay.delivery.dispatcher.max-batches-per-tick` | `20` | Most batches per housekeeping tick (1 to 100); a tick handles at most batch size x this many rows per job |
| `hookrelay.delivery.dispatcher.max-concurrent-per-project` | `4` | Attempts one project may have in flight on this instance, and the most rows of one project per claim; per instance, approximate |
| `hookrelay.delivery.dispatcher.rate-per-project-per-second` | `20` | Attempt starts per project per second on this instance; per instance, approximate |
| `hookrelay.delivery.transport.connect-timeout` | `3s` | TCP connect, and waiting for a pooled connection |
| `hookrelay.delivery.transport.handshake-timeout` | `3s` | Socket read timeout during the TLS handshake |
| `hookrelay.delivery.transport.response-timeout` | `5s` | Socket read timeout after the request was sent |
| `hookrelay.delivery.transport.total-timeout` | `10s` | Bound of the whole attempt (watchdog abort); must be positive |
| `hookrelay.delivery.transport.max-response-body-bytes` | `8192` | Response-body preview kept per attempt (maximum 1 MiB) |
| `hookrelay.delivery.transport.max-connections` | `16` | Connection pool size; connections are never reused |
| `hookrelay.delivery.transport.max-connections-per-route` | `max-connections` | Per pinned `IP:port`; several endpoints can share one route |
| `hookrelay.delivery.transport.ssl-bundle` | unset | Spring Boot SSL bundle that verifies receiver certificates |
| `spring.task.scheduling.pool.size` | `4` | Scheduler threads, one per loop (`hookrelay-sched-*`) |
| `spring.task.scheduling.shutdown.await-termination` | `true` | Let a loop finish its statement at shutdown |
| `spring.task.scheduling.shutdown.await-termination-period` | `15s` | Upper bound of that wait |
| `spring.lifecycle.timeout-per-shutdown-phase` | `20s` | Shutdown phase budget; the dispatcher drains for this minus 1 s |

`retry-base-seconds`, `retry-max-seconds` and `cycle-deadline` are still bound but unused;
remediation step R4.1 removes them.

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
2. `connect-timeout + handshake-timeout + total-timeout + 5 s <= lease-duration` (defaults:
   3 + 3 + 10 + 5 = 21 s, lease 60 s), so an attempt always ends before its lease.
3. `response-timeout <= total-timeout`.
4. `max-connections >= max-concurrent-claims`, so no worker waits for a connection.
5. `spring.task.scheduling.pool.size >= 4`, one scheduler thread per loop.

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
| HTTP requests (Tomcat) | `server.tomcat.threads.max`, `${HTTP_MAX_THREADS:48}` | Up to 3 short statements in the admission filter (key lookup, `last_used_at` write, rate-limit UPSERT), then the handler's transaction | Web floor of 4, plus whatever the background components leave |
| Scheduler loops | `spring.task.scheduling.pool.size` (4) | One connection at a time per loop (outbox claim and mark, dispatcher claim, housekeeping batches) | 4 |
| Fan-out listeners | `hookrelay.fanout.concurrency` (2) | One transaction per listener | 2 (0 when `hookrelay.fanout.enabled=false`) |
| Delivery workers | `hookrelay.delivery.dispatcher.max-concurrent-claims` (16) | Short transactions before and after the HTTP exchange, never during it | `min(max-concurrent-claims, 8)` (0 when the dispatcher is disabled); HTTP time dominates an attempt |
| Pool | `spring.datasource.hikari.maximum-pool-size`, `${DB_POOL_MAX_SIZE:24}` | | `>= 4 + 2 + 8 + 4 = 18` with every component on |

| Key | Default | Environment variable | Meaning |
|---|---|---|---|
| `spring.datasource.hikari.maximum-pool-size` | `24` | `DB_POOL_MAX_SIZE` | Pool size; must cover the budget above |
| `spring.datasource.hikari.minimum-idle` | `2` | `DB_POOL_MIN_IDLE` | Idle connections kept open |
| `spring.datasource.hikari.connection-timeout` | `2000` (ms) | `DB_CONNECTION_TIMEOUT_MS` | Longest wait for a pooled connection (Hikari minimum 250 ms) |
| `server.tomcat.threads.max` | `48` | `HTTP_MAX_THREADS` | Tomcat request threads |

Startup rule (fail fast). `ConnectionBudgetValidator` aborts startup with an
`IllegalStateException` when `maximum-pool-size < spring.task.scheduling.pool.size +
fan-out listeners + min(workers, 8) + 4`. The message names the keys and their values only. A
component that is switched off reserves nothing, so a deployment with fan-out and the dispatcher
disabled needs 4 + 4 = 8 connections. When `server.tomcat.threads.max` is more than twice the pool,
startup logs a WARN but continues: those requests can only wait for a connection.

Exhaustion behaviour. A request that gets no connection within `connection-timeout` is answered
at once with `503 Service Unavailable`, `application/problem+json` detail "Database is temporarily
unavailable", `Retry-After: 2` and `Cache-Control: no-store`, both from the admission filter and
from controllers (a `@Transactional` method reports the timeout as
`CannotCreateTransactionException`, which is mapped only when a pool timeout caused it). Transient
database failures (query timeouts, lock timeouts, deadlocks) get the same 503. Integrity violations
and other non-transient failures stay 500. The response never contains SQL, SQL states, host names
or exception messages. Ingestion durability is unchanged: a 503 means nothing was committed, and the
client retries. The signing-unavailable 503 now also carries `Retry-After: 5` and `Cache-Control:
no-store`.

These numbers are starting points for the private beta, not tuned values; the capacity benchmark
(remediation step R5.4) revisits them. Environment variables change them without a rebuild.

Saturation behaviour. With every worker busy, the poller claims nothing until a worker is free;
due deliveries stay `PENDING` or `RETRY_SCHEDULED` in PostgreSQL. A slow tenant holds at most
`max-concurrent-per-project` workers, so other tenants keep being delivered.

## 9. Known limitations

- At-least-once delivery: a delivery may be attempted more than once in failure scenarios.
- The total deadline starts when the request is handed to the HTTP client. DNS resolution and URL
  validation run before it and are bounded by the resolver's own timeout.
- When a response body is longer than the preview cap, the rest of it is still read and discarded
  until the connection closes; the total deadline bounds that drain.
- Per-project admission limits are per instance and approximate (audit M-30, accepted): several
  instances together can exceed a project's limits, and a restart resets the counters. Per-endpoint
  concurrency (exactly one in flight) is enforced fleet-wide in PostgreSQL.
- There is no per-endpoint start-rate limit; with one attempt in flight per endpoint, the start
  rate is bounded by the receiver's latency.
- Each poll probes the head of every active endpoint, so its cost grows with the number of active
  endpoints even when nothing is due.
- A delivery whose endpoint lacks a control row is not claimable until the next lease-recovery
  tick creates the row.
- Replay of dead-lettered deliveries is Step 7 work and is not implemented in this step.
- No customer-facing DLQ API yet (Step 8).
- `response_body` is not captured by default (NULL); diagnostic capture is opt-in and bounded.
- Endpoint disable pauses queued work; re-enable resumes without resetting budgets. The cycle
  deadline still applies while an endpoint is disabled: queued work that reaches it is
  dead-lettered with `ENDPOINT_DISABLED_HORIZON_EXPIRED`. Remediation step R4.2 decides the
  disabled-endpoint semantics; R4.4 adds the deleted-endpoint sweep, until which queued work of a
  deleted endpoint is dead-lettered at its deadline with `ENDPOINT_DELETED`.
- Housekeeping handles at most `housekeeping-batch-size x max-batches-per-tick` rows per job and
  tick (10,000 every 5 s by default). A larger backlog of expired leases or deadlines drains over
  several ticks.
- Worker retry times still come from the JVM clock; a skew of more than 5 s is logged
  (`delivery.clock_skew`) and clamped, not corrected. Keep the hosts synchronized (NTP).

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
  HTTP 500→200, 429→200, 400→dead-letter, timeout and preflight failure integration tests
- `backend/src/test/java/com/hookrelay/delivery/repository/DeliveryStoreIntegrationTest.java` —
  horizon expiry, DLQ state, duplicate terminalization, restart recovery, attempt history,
  preflight release fencing
- `backend/src/test/java/com/hookrelay/delivery/EndToEndDeliveryIntegrationTest.java` — executed
  end-to-end delivery over real PostgreSQL, RabbitMQ and TLS with independent signature checks
  (section 10)
