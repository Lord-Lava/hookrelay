# 3. Fan-out and delivery

A published notification becomes one delivery per subscribed endpoint (fan-out), and the delivery
engine sends each delivery as signed HTTPS `POST`s until one attempt succeeds, the cycle's budget
or deadline runs out, or the endpoint goes away. PostgreSQL holds the whole state; RabbitMQ only
triggers the fan-out. Delivery is at least once
([ADR-004](../architecture.md#adr-004-at-least-once-not-exactly-once)): a lost `2xx`, a crash
after the request or a fenced result can send the same `webhook-id` again. Shaded `rect` blocks
are PostgreSQL transactions; no HTTP request is ever made inside one.

## 3.1 Fan-out of one notification

`FanoutConsumer` is a `SimpleMessageListenerContainer` on `hookrelay.events.ingested.v1` with
`AcknowledgeMode.MANUAL`, `hookrelay.fanout.concurrency` (2) consumers and prefetch 10. It
acknowledges only after `EventFanoutService.process` has committed. The transaction matches the
outbox row by `(project_id, id, aggregate_id)`, locks the event row, and exits early as a duplicate
when an `event_fanouts` row already exists, which is how redelivered and twice-published
notifications are absorbed. One statement then selects the recipients from a single MVCC snapshot
and inserts their control rows, deliveries and cycle 0 rows; the frozen body is stored once in
`event_fanouts`. An event with no subscribed endpoint still gets its `event_fanouts` row with
`recipient_count = 0` and is acknowledged; nothing is delivered.

```mermaid
sequenceDiagram
    autonumber
    participant MQ as RabbitMQ queue
    participant FC as FanoutConsumer
    participant NP as EventNotificationParser
    participant FS as EventFanoutService
    participant ST as FanoutStore
    participant PG as PostgreSQL

    MQ->>FC: deliver hookrelay.events.ingested.v1 message, manual acknowledgement
    FC->>NP: parse(message)
    Note over NP: application/json, at most 1 MiB, exact field set,<br/>version 2: outboxId must equal the AMQP messageId
    FC->>FS: process(notification)
    rect rgb(225, 238, 255)
        Note over FS,PG: tx: REQUIRES_NEW, READ COMMITTED, timeout 10 s, lock_timeout 2s, statement_timeout 10s
        FS->>PG: SELECT count(*) FROM outbox_messages WHERE project_id, id, aggregate_id, EVENT_INGESTED
        Note over FS,PG: no match: DUPLICATE if the row was purged after a committed fan-out, else UNKNOWN_IDENTITY
        FS->>PG: SELECT event_type, payload, created_at FROM events WHERE project_id AND id FOR UPDATE
        FS->>PG: SELECT FROM event_fanouts WHERE project_id AND event_id
        alt fan-out already committed
            FS-->>FC: DUPLICATE, nothing written
        else first fan-out of this event
            FS->>FS: created_at before hookrelay.fanout.accept-events-from: HISTORICAL_EVENT
            FS->>FS: FanoutBodyCodec.encode: eventId, eventType, createdAt, data, frozen bytes
            FS->>ST: createSubscribed(project, event, type, body, DeliveryPolicyProvider.current)
            ST->>PG: one statement: eligible endpoints (enabled, not deleted, subscribed, at most 1000),<br/>INSERT endpoint_dispatch_controls ON CONFLICT DO NOTHING,<br/>INSERT deliveries PENDING cycle 0, INSERT delivery_cycles cycle 0
            ST->>PG: INSERT INTO event_fanouts, recipient_count may be 0
            FS-->>FC: CREATED
        end
        Note over FS,PG: COMMIT
    end
    FC->>MQ: basicAck, only after the commit
    Note over FC: hookrelay.fanout.messages outcome created or duplicate, hookrelay.fanout.recipients
```

Cycle 0 gets `next_attempt_at` = now, `cycle_deadline` = now plus `cycle-horizon` (24 h), capped at
the event's `created_at` plus 30 days, and the policy version and attempt budget of
`hookrelay.delivery.retry` (`v2`, 8 attempts). Sources:
[`FanoutConsumer`](../../backend/src/main/java/com/hookrelay/delivery/messaging/FanoutConsumer.java),
[`EventNotificationParser`](../../backend/src/main/java/com/hookrelay/delivery/messaging/EventNotificationParser.java),
[`EventFanoutService`](../../backend/src/main/java/com/hookrelay/delivery/application/EventFanoutService.java),
[`FanoutStore`](../../backend/src/main/java/com/hookrelay/delivery/repository/FanoutStore.java).
Decision: [ADR-013](../architecture.md#adr-013-transactional-fan-out-and-manual-broker-acknowledgement-phase-3-step-2).

## 3.2 Fan-out failures, the rejection record and the broker DLQ

A failure is sorted by `FanoutConsumer.classify`: a PostgreSQL SQLSTATE in the cause chain decides
first, then the exception type. Infrastructure failures pause the whole container and leave the
message unacknowledged; contention requeues only that message, a bounded number of times per
instance; everything else is rejected. Every reject first commits a `fanout_rejections` row in its
own transaction, so no notification reaches the broker DLQ without a durable record. The broker DLQ
is not the customer-visible dead-letter list
([ADR-006](../architecture.md#adr-006-keep-broker-dlq-separate-from-product-dlq)).

```mermaid
flowchart TD
    msg["onMessage"] --> parsed{"EventNotificationParser.parse"}
    parsed -->|"MALFORMED, TOO_LARGE,<br/>UNSUPPORTED_SCHEMA_VERSION"| record
    parsed -->|"parsed"| process["EventFanoutService.process"]
    process -->|"CREATED or DUPLICATE, committed"| ack["basicAck"]
    process -->|"RejectedNotification: UNKNOWN_IDENTITY,<br/>METADATA_MISMATCH, HISTORICAL_EVENT"| record
    process -->|"other exception"| classify{"FanoutConsumer.classify"}
    classify -->|"INFRASTRUCTURE: SQLSTATE 08*, 53*, 57P01 to 57P03,<br/>cannot create or commit a transaction, IOException"| pause
    classify -->|"CONTENTION: 40001, 40P01, 55P03, 57014,<br/>transient data access, transaction timeout"| budget{"more than contention-max-redeliveries (10)<br/>requeues of this messageId here?"}
    budget -->|"no"| nack["basicNack with requeue"]
    budget -->|"yes: CONTENTION_EXHAUSTED"| record
    classify -->|"POISON: INVARIANT_FAILURE"| record
    record["FanoutStore.recordRejection:<br/>INSERT INTO fanout_rejections, own transaction"] --> recorded{"committed?"}
    recorded -->|"yes"| reject["basicReject without requeue"]
    recorded -->|"no"| pause["pause the container, restart after 1 to 60 s with jitter,<br/>message left unacknowledged"]
    ack -->|"acknowledgement failed"| pause
    reject --> dlx["exchange hookrelay.events.dlx,<br/>routing key events.ingested.dlq"]
    dlx --> dlq[("hookrelay.events.ingested.dlq<br/>policy hookrelay-dlq: max 10000, drop-head, TTL 7 days")]

    classDef store fill:#f5d76e,stroke:#b8a046,color:#000000
    class dlq store
```

Sources: [`FanoutConsumer`](../../backend/src/main/java/com/hookrelay/delivery/messaging/FanoutConsumer.java),
[`FanoutRejection`](../../backend/src/main/java/com/hookrelay/delivery/domain/FanoutRejection.java),
[`RabbitMqConfiguration`](../../backend/src/main/java/com/hookrelay/config/RabbitMqConfiguration.java),
[`definitions.json`](../../config/rabbitmq/definitions.json), migration
[`V22`](../../backend/src/main/resources/db/migration/V22__fanout_rejections.sql). Runbooks:
[fan-out paused](../runbooks/fanout-paused.md), [broker DLQ growth](../runbooks/broker-dlq-growth.md).

## 3.3 Claiming due deliveries

Only the scheduler thread of loop `dispatch` claims; it never makes an HTTP call. It reserves the
free workers first, so it never claims more rows than it can run, and due work waits in PostgreSQL
rather than in memory. The claim is three statements in one transaction: it takes the oldest due
delivery at the head of each endpoint, skips endpoints with an attempt in flight anywhere in the
fleet, takes at most `max-concurrent-per-project` (4) per project, and locks each endpoint's
`endpoint_dispatch_controls` row with `SKIP LOCKED`, so two instances never claim for the same
endpoint at once ([ADR-017](../architecture.md#adr-017-delivery-execution-model-and-claiming)).
The claim writes a fresh `lease_token`, which fences every later write of the attempt.

```mermaid
sequenceDiagram
    autonumber
    participant S as Scheduler thread, loop dispatch
    participant D as DeliveryDispatcher
    participant DC as DispatchControlService
    participant DS as DeliveryStore
    participant PG as PostgreSQL
    participant W as Worker pool delivery-worker-N

    S->>D: dispatchRound, fixed delay min-claim-interval (default 25 ms)
    D->>D: ClaimTrigger.awaitWorkerFreed: until an attempt finished,<br/>at most polling-interval (250 ms) minus min-claim-interval
    D->>D: free = min(max-concurrent-claims 16, workers - inFlight), reserveWorkers(free)
    D->>DC: saturatedProjects(4 in flight, 20 starts per second), this instance only
    D->>DS: claimBatch(instanceId, lease 60 s, free, 4 per project, saturated, 16)
    rect rgb(225, 238, 255)
        Note over DS,PG: tx: one READ COMMITTED transaction
        DS->>PG: 1 candidates: head of each enabled, nondeleted endpoint with nothing IN_PROGRESS,<br/>due, before cycle_deadline, below max_attempts, rank at most 4 per project, 4 x 16 rows
        DS->>PG: 2 lock endpoint_dispatch_controls rows of the candidates FOR UPDATE SKIP LOCKED LIMIT free
        DS->>PG: 3 UPDATE deliveries SET IN_PROGRESS, next_attempt_at NULL, lease_owner,<br/>lease_token gen_random_uuid(), lease_expires_at clock_timestamp() plus 60 s, predicates re-checked
        Note over DS,PG: statements 2 and 3 repeat when 3 dropped rows another instance made busy, then COMMIT
    end
    D->>D: return the reservations not used
    loop every claimed delivery
        D->>DC: acquire(projectId)
        D->>W: execute(AttemptTask projectId, deliveryId, eventId, endpointId, leaseToken)
        Note over D,W: refused by the pool: releaseClaim with WORKER_SATURATED, due again at once, no attempt used
    end
```

| Limit | Scope and enforcement | Setting |
|---|---|---|
| one attempt in flight per endpoint | fleet-wide, in PostgreSQL: the claim's `NOT EXISTS ... IN_PROGRESS` and the control-row lock | fixed |
| attempts in flight per project | this instance, in memory, approximate: at most `2 x 4 - 1` per instance, more across instances | `max-concurrent-per-project` 4 |
| attempt starts per project | this instance, sliding one-second window, approximate: the limit is checked before the claim and each claimed start is then recorded without a re-check, so up to `rate - 1 + max-concurrent-per-project` (23) starts can fall in one second | `rate-per-project-per-second` 20 |
| attempts in flight per instance | worker pool size, the claim never exceeds the free workers | `max-concurrent-claims` 16 |
| fairness between endpoints | oldest head per endpoint first, candidates over-selected 4 times so racing instances still fill their workers | `CANDIDATE_OVERSELECTION` 4 |

Sources: [`DeliveryDispatcher`](../../backend/src/main/java/com/hookrelay/delivery/application/DeliveryDispatcher.java),
[`DispatchControlService`](../../backend/src/main/java/com/hookrelay/delivery/application/DispatchControlService.java),
[`DeliveryStore`](../../backend/src/main/java/com/hookrelay/delivery/repository/DeliveryStore.java)
(`CLAIM_CANDIDATES`, `LOCK_ENDPOINT_CONTROLS`, `CLAIM_UPDATE`),
[`DeliveryDispatcherProperties`](../../backend/src/main/java/com/hookrelay/delivery/application/DeliveryDispatcherProperties.java).
Runbooks: [dispatcher stalled](../runbooks/dispatcher-stalled.md),
[worker saturation](../runbooks/worker-saturation.md).

## 3.4 One attempt

The worker prepares everything before it consumes an attempt: the frozen body, the decrypted
signing secret and the signature. A preparation failure hands the claim back without an attempt.
`startAttempt` refuses to start when less than the attempt budget (connect 3 s + handshake 3 s +
total 10 s + 5 s = 21 s) of the lease is left by the database clock. That budget covers the
transport's own timeouts; nothing re-checks the lease between the `startAttempt` commit and the
send, so a worker that stalls past its remaining lease (a long pause of the JVM, for example) can
have the delivery recovered and sent again by another worker, at least once as always. The HTTP
request runs with no transaction
open; `finishAttempt` then records the result and the transition in one transaction, fenced on the
lease token. A fenced result is discarded and counted; the receiver may still have processed it.

```mermaid
sequenceDiagram
    autonumber
    participant W as DeliveryWorker
    participant DS as DeliveryStore
    participant ES as EndpointService
    participant TR as SsrfSafeWebhookTransport
    participant PG as PostgreSQL
    participant R as Webhook receiver

    W->>DS: find(projectId, deliveryId)
    W->>PG: FanoutStore.find: frozen body from event_fanouts
    W->>ES: getSigningSecret(endpointId, projectId): AES-256-GCM decrypt
    W->>W: HmacSha256WebhookSigner.sign(deliveryId, unix seconds, body, secret)
    break preparation failed, no attempt consumed
        W->>DS: releasePreflightFailure: FANOUT_BODY_MISSING dead-letters,<br/>SIGNING_UNAVAILABLE or PREFLIGHT_FAILED is due again in 60 s
    end
    rect rgb(225, 238, 255)
        Note over W,PG: tx: startAttempt
        W->>DS: startAttempt(projectId, deliveryId, leaseToken, attempt budget 21 s)
        DS->>PG: SELECT deliveries FOR UPDATE: lease token, live lease, budget, endpoint active, no STARTED attempt
        alt less than 21 s of the lease left
            DS->>PG: RETRY_SCHEDULED due in 5 s with LEASE_BUDGET_EXHAUSTED, lease cleared, no attempt row
        else enough of the lease left
            DS->>PG: INSERT delivery_attempts outcome STARTED, attempt_count and cycle_attempt_count plus 1
        end
    end
    Note over W,R: no database transaction is open during the request
    W->>TR: send(destination_url, frozen body, webhook-id, webhook-timestamp, webhook-signature)
    TR->>TR: validate the URL again, resolve DNS, every address public,<br/>pin the first IPv4 address, else the first address
    TR->>R: HTTPS POST to the pinned IP, SNI and certificate check for the original host,<br/>no redirects, no cookies, no connection reuse, total deadline 10 s
    R-->>TR: status line and headers, Retry-After, at most 8192 body bytes read,<br/>a longer body aborts the exchange unread
    TR-->>W: TransportResult outcome, status, errorCode, retryAt, or a classified TransportException
    W->>W: retryable: RetryScheduler.nextAttemptAt(cycle attempt number, Retry-After, now, cycle_deadline)
    rect rgb(225, 238, 255)
        Note over W,PG: tx: finishAttempt
        W->>DS: finishAttempt(outcome, httpStatus, durationMs, errorCode, retryAt)
        DS->>PG: SELECT deliveries FOR UPDATE, the lease must still be owned and live
        DS->>PG: UPDATE delivery_attempts SET outcome, http_status, duration_ms, error_code, completed_at
        DS->>PG: UPDATE deliveries to DELIVERED, RETRY_SCHEDULED, DEAD_LETTERED or CANCELLED,<br/>a terminal status also closes the delivery_cycles row
    end
    Note over W: fenced: result discarded, hookrelay.delivery.fenced, the receiver may have it
    W->>W: finished: DispatchControlService.release, worker returned, ClaimTrigger.workerFreed
```

The request carries exactly three extra headers, `webhook-id` (the delivery ID, stable across
attempts and replays), `webhook-timestamp` and `webhook-signature`; the transport refuses any
other header name. Besides them the request has only `Host`, `Content-Type`, `Content-Length`,
`Connection: close` (no connection is reused) and the fixed `User-Agent: HookRelay-Webhooks/1`
(`SsrfSafeWebhookTransport.USER_AGENT`, from the backend's brand constant `Brand.PRODUCT_NAME`): no
`Accept-Encoding`, because content compression is off, and no response body is decoded. The
response head may have at most 100 header fields and 8192 bytes per status or header line before
its CRLF (httpcore5 `Http1Config`); a larger head fails the attempt as `TRANSPORT_FAILURE` before a
status is recorded, and a chunked body's chunk-size lines or trailers beyond the same limits fail
the body read as `RESPONSE_READ_FAILED`. At most the byte cap of the response body is read and held,
counted as received; a longer body aborts the exchange, which closes the connection without
reading the rest, and `delivery_attempts` stores no response body (CHECK `ck_attempt_response` of
V10). Sources:
[`DeliveryWorker`](../../backend/src/main/java/com/hookrelay/delivery/application/DeliveryWorker.java),
[`DeliveryTimingInvariants`](../../backend/src/main/java/com/hookrelay/delivery/application/DeliveryTimingInvariants.java),
[`SsrfSafeWebhookTransport`](../../backend/src/main/java/com/hookrelay/delivery/transport/SsrfSafeWebhookTransport.java),
[`HmacSha256WebhookSigner`](../../backend/src/main/java/com/hookrelay/delivery/signing/HmacSha256WebhookSigner.java).
Decisions: [ADR-015](../architecture.md#adr-015-webhook-signing-protocol--standard-webhooks-compatible),
[ADR-026](../architecture.md#adr-026-outbound-webhook-transport--connection-time-ssrf-checks-pinned-connections-original-hostname-tls).

## 3.5 Response classification, Retry-After and backoff

`SsrfSafeWebhookTransport` classifies the result once, at the boundary, and `DeliveryStore`
decides the transition. Retry policy v2 is an explicit schedule with equal jitter, not
exponential backoff ([ADR-018](../architecture.md#adr-018-retry-policy-v2--explicit-schedule-cycle-relative-backoff-clamped-deadline)).
The retry index is the attempt's number within the current cycle, never the lifetime count, and
the deadline is the cycle's persisted `cycle_deadline`. The retry time is persisted as
`next_attempt_at`; no thread sleeps, and the claim picks the row up when it is due.

```mermaid
flowchart TD
    result["TransportResult or TransportException"] --> success{"HTTP 2xx?"}
    success -->|"yes"| delivered["SUCCEEDED: DELIVERED,<br/>also when the endpoint was deleted meanwhile"]
    success -->|"no"| deleted{"endpoint deleted?"}
    deleted -->|"yes"| cancelled["CANCELLED with ENDPOINT_DELETED"]
    deleted -->|"no"| permanent{"permanent?<br/>HTTP_3XX (never followed), HTTP_4XX,<br/>TLS_FAILURE, SSRF_REJECTED"}
    permanent -->|"yes"| deadPermanent["DEAD_LETTERED with the attempt's error code"]
    permanent -->|"no: HTTP_408, HTTP_429, HTTP_5XX, TIMEOUT,<br/>TRANSPORT_FAILURE, DNS_*, TOTAL_DEADLINE_EXCEEDED"| next["RetryScheduler.nextAttemptAt"]
    next --> delay["step n of 10s, 1m, 5m, 30m, 2h, 5h, 10h, the last step repeats<br/>delay drawn from step/2 to step + step/2 - margin,<br/>margin = step/4 rounded up, at most 5 s<br/>raised to Retry-After, at most max-retry-after 1h<br/>clamped to cycle_deadline - deadline-margin 60s"]
    delay --> budget{"cycle_attempt_count reached max_attempts (8)?"}
    budget -->|"yes"| exhausted["DEAD_LETTERED with RETRY_EXHAUSTED"]
    budget -->|"no"| horizon{"no retry time fits before the deadline?"}
    horizon -->|"yes"| expired["DEAD_LETTERED with RETRY_HORIZON_EXPIRED"]
    horizon -->|"no"| scheduled["RETRY_SCHEDULED, next_attempt_at set,<br/>last_error_code = the attempt's code"]
```

`Retry-After` is read as delay-seconds or an HTTP date, bounded by the transport to 24 h and by the
policy to `max-retry-after`. It is read from the headers of a retryable status before the body, so
it also counts when the body read then fails (`RESPONSE_READ_FAILED`) or outlasts the total
deadline (`TOTAL_DEADLINE_EXCEEDED`). Sources:
[`RetryScheduler`](../../backend/src/main/java/com/hookrelay/delivery/application/RetryScheduler.java),
[`RetryPolicyProperties`](../../backend/src/main/java/com/hookrelay/delivery/application/RetryPolicyProperties.java),
[`TransportException`](../../backend/src/main/java/com/hookrelay/delivery/transport/TransportException.java),
`DeliveryStore.finishAttempt`. Runbook: [delivery retry storm](../runbooks/delivery-retry-storm.md).

## 3.6 Housekeeping: lease recovery, endpoint reconciliation and horizon expiry

Two more scheduler loops keep the state consistent without admission and without network calls.
Lease recovery, reconciliation, the deleted-endpoint sweep and horizon expiry run set-based
batches of `housekeeping-batch-size` (500) rows, at most `max-batches-per-tick` (20) per tick;
`ensureControlRows` is one `INSERT ... ON CONFLICT DO NOTHING` per tick of at most 1,000 rows.
The batched jobs select with `FOR UPDATE SKIP LOCKED`, so they never wait for a worker, and every
job compares times on the database clock only. Lease recovery is the at-least-once safety
net: an attempt whose worker died is recorded `UNKNOWN` and retried.

```mermaid
flowchart LR
    subgraph leaseLoop["Loop lease_recovery, every recovery-interval (5 s)"]
        heal["ensureControlRows:<br/>insert missing endpoint_dispatch_controls rows"] --> recover["recoverExpiredLeases:<br/>IN_PROGRESS past lease_expires_at,<br/>STARTED attempt becomes UNKNOWN with LEASE_EXPIRED,<br/>delivery RETRY_SCHEDULED or DEAD_LETTERED"]
        recover --> retarget["reconcileStaleDestinations:<br/>non-terminal deliveries get the endpoint's current URL"]
        retarget --> sweep["cancelQueuedDeliveriesOfDeletedEndpoints:<br/>queued work of endpoints deleted in the last 7 days,<br/>CANCELLED with ENDPOINT_DELETED"]
    end
    subgraph horizonLoop["Loop horizon_expiry, every recovery-interval (5 s)"]
        expire["expireHorizons:<br/>PENDING or RETRY_SCHEDULED past cycle_deadline become DEAD_LETTERED<br/>with ENDPOINT_DELETED, ENDPOINT_DISABLED_HORIZON_EXPIRED<br/>or RETRY_HORIZON_EXPIRED"]
    end
```

The five scheduler loops of an instance (`spring.task.scheduling.pool.size` 5) are `outbox`,
`dispatch`, `lease_recovery`, `horizon_expiry` and `retention`. Sources:
`DeliveryDispatcher.recoverExpiredLeases`, `DeliveryDispatcher.expireHorizon`,
[`DeliveryStore`](../../backend/src/main/java/com/hookrelay/delivery/repository/DeliveryStore.java).
Runbook: [stuck leases](../runbooks/stuck-leases.md). Decisions:
[ADR-017](../architecture.md#adr-017-delivery-execution-model-and-claiming),
[ADR-019](../architecture.md#adr-019-endpoint-lifecycle-semantics).

## 3.7 Dead letters and replay

The customer-visible dead-letter list is PostgreSQL: `GET /v1/deliveries?status=DEAD_LETTERED`
(keyset pages, at most 100 per page, with `GET /v1/deliveries/{deliveryId}`, `/attempts` and
`/cycles`, and `GET /v1/events/{eventId}/deliveries`). A replay opens a new cycle of a
dead-lettered delivery with the current retry policy and the endpoint's current URL; earlier cycles
and attempts are never rewritten, and exactly one audit row is written
([ADR-020](../architecture.md#adr-020-replay-semantics--per-delivery-idempotency-keys-reason-fingerprint-quota-audit)).
The fingerprint is `SHA-256("replay\n" + projectId + "\n" + deliveryId + "\n" + reason)`, so the
same key with the same reason repeats and with another reason conflicts. The preflight and the
quota run before the key is looked up, so a repeat returns the earlier cycle only when both pass:
with the quota used it is `429`, with the endpoint since disabled `409`, and repeats count
against the quota. The dispatcher then claims
the delivery like any other due work.

```mermaid
sequenceDiagram
    autonumber
    participant C as Customer application
    participant RC as DeliveryReplayController
    participant RS as DeliveryReplayService
    participant RL as ReplayAdmissionLimiter
    participant DS as DeliveryStore
    participant PG as PostgreSQL

    C->>RC: POST /v1/deliveries/ID/replay, Idempotency-Key required, optional reason
    RC->>RC: key 1 to 128 of letters, digits and . _ : -, reason default manual-replay (else 400)
    RC->>RS: replay(projectId, deliveryId, apiKeyId, key, reason)
    RS->>DS: preflight, read only: delivery in this project, endpoint not deleted (404) and enabled (409)
    RS->>RS: EndpointService.getSigningSecret: the secret must decrypt
    RS->>RL: acquire(projectId): project_replay_limits, 10 per 60 s window
    break replay quota used
        RC-->>C: 429 problem, Retry-After
    end
    rect rgb(225, 238, 255)
        Note over RS,PG: tx: DeliveryStore.replay
        DS->>PG: SELECT endpoints row FOR SHARE, its current URL
        DS->>PG: SELECT deliveries FOR UPDATE, concurrent replays serialize here
        DS->>PG: SELECT delivery_cycles WHERE project_id, delivery_id, replay_key
        alt key used before with the same fingerprint
            DS-->>RS: the earlier cycle, replayed false, nothing written
        else key used before with another fingerprint
            DS-->>RS: ReplayKeyConflictException, 409
        else not DEAD_LETTERED, or deadline not in the future
            DS-->>RS: InvalidDeliveryStateException, 409
        else new replay
            DS->>PG: INSERT delivery_cycles n plus 1: deadline min(now plus 24 h, event created_at plus 30 d),<br/>policy v2, 8 attempts, replay_key, replay_fingerprint, actor_api_key_id, reason
            DS->>PG: UPDATE deliveries SET PENDING, cycle_number n plus 1, cycle_attempt_count 0,<br/>next_attempt_at now, destination_url current URL
            DS->>PG: INSERT delivery_replay_audit_events action REPLAYED
        end
    end
    RC-->>C: 202 for a new cycle, 200 for an idempotent repeat
```

Sources: [`DeliveryReplayController`](../../backend/src/main/java/com/hookrelay/delivery/api/DeliveryReplayController.java),
[`DeliveryReplayService`](../../backend/src/main/java/com/hookrelay/delivery/application/DeliveryReplayService.java),
[`ReplayAdmissionLimiter`](../../backend/src/main/java/com/hookrelay/delivery/application/ReplayAdmissionLimiter.java),
`DeliveryStore.replay`, [`DeliveryController`](../../backend/src/main/java/com/hookrelay/delivery/api/DeliveryController.java),
[`KeysetCursor`](../../backend/src/main/java/com/hookrelay/common/pagination/KeysetCursor.java),
migration [`V14`](../../backend/src/main/resources/db/migration/V14__replay_audit_and_delivery_scoped_replay_keys.sql).
Decisions: [ADR-020](../architecture.md#adr-020-replay-semantics--per-delivery-idempotency-keys-reason-fingerprint-quota-audit),
[ADR-023](../architecture.md#adr-023-delivery-read-api--keyset-pages-bound-opaque-cursors-tenant-scoped-reads).
Runbook: [delivery DLQ growth](../runbooks/delivery-dlq-growth.md).

## 3.8 Delivery state machine

The six states are the `ck_delivery_status` CHECK of V10 and `DeliveryStatus`; every write goes
through `DeliveryStatus.requireTransitionTo`, and V10's CHECKs tie the columns to the state (a lease
only in `IN_PROGRESS`, a `next_attempt_at` only in `PENDING` and `RETRY_SCHEDULED`, a
`terminal_at` only in the terminal states). `DELIVERED` and `CANCELLED` are final;
`DEAD_LETTERED` is final for the engine but can be replayed.

```mermaid
stateDiagram-v2
    [*] --> PENDING : fan-out, cycle 0
    PENDING --> IN_PROGRESS : claimBatch
    RETRY_SCHEDULED --> IN_PROGRESS : claimBatch
    IN_PROGRESS --> DELIVERED : 2xx result
    IN_PROGRESS --> RETRY_SCHEDULED : retry or hand-back
    IN_PROGRESS --> DEAD_LETTERED : permanent, exhausted or out of time
    IN_PROGRESS --> CANCELLED : failed after endpoint deletion
    PENDING --> DEAD_LETTERED : expireHorizons
    RETRY_SCHEDULED --> DEAD_LETTERED : expireHorizons
    PENDING --> CANCELLED : endpoint deleted
    RETRY_SCHEDULED --> CANCELLED : endpoint deleted
    DEAD_LETTERED --> PENDING : replay, cycle n + 1
    DELIVERED --> [*]
    CANCELLED --> [*]
```

| Transition | Code path | `last_error_code` |
|---|---|---|
| `PENDING`, `RETRY_SCHEDULED` to `IN_PROGRESS` | `DeliveryStore.claimBatch` | unchanged |
| `IN_PROGRESS` to `DELIVERED` | `finishAttempt` with a 2xx | the attempt's code: normally none, `TOTAL_DEADLINE_EXCEEDED` when the deadline cut the body read |
| `IN_PROGRESS` to `RETRY_SCHEDULED` | `finishAttempt` retryable; `recoverExpiredLeases`; `releasePreflightFailure`; `startAttempt` hand-back; `releaseClaim` | the attempt's code, `LEASE_EXPIRED`, `SIGNING_UNAVAILABLE`, `PREFLIGHT_FAILED`, `LEASE_BUDGET_EXHAUSTED`, `WORKER_SATURATED` |
| `IN_PROGRESS` to `DEAD_LETTERED` | `finishAttempt` permanent, or no retry left; `recoverExpiredLeases` with no retry left; `releasePreflightFailure` | the attempt's code, `RETRY_EXHAUSTED`, `RETRY_HORIZON_EXPIRED`, `FANOUT_BODY_MISSING` (or a preflight code past the deadline) |
| `IN_PROGRESS` to `CANCELLED` | `finishAttempt` with a non-2xx result after the endpoint was deleted | `ENDPOINT_DELETED` |
| `PENDING`, `RETRY_SCHEDULED` to `DEAD_LETTERED` | `expireHorizons` at the cycle deadline | `ENDPOINT_DELETED`, `ENDPOINT_DISABLED_HORIZON_EXPIRED`, `RETRY_HORIZON_EXPIRED` |
| `PENDING`, `RETRY_SCHEDULED` to `CANCELLED` | endpoint deletion (`cancelQueuedDeliveriesForEndpoint`) and the deleted-endpoint sweep | `ENDPOINT_DELETED` |
| `DEAD_LETTERED` to `PENDING` | `DeliveryStore.replay`, new audited cycle | cleared |

Sources: [`DeliveryStatus`](../../backend/src/main/java/com/hookrelay/delivery/domain/DeliveryStatus.java),
[`DeliveryErrorCodes`](../../backend/src/main/java/com/hookrelay/delivery/domain/DeliveryErrorCodes.java),
migration [`V10`](../../backend/src/main/resources/db/migration/V10__validate_delivery_invariants.sql).
`DeliveryStore.cancel` (any non-terminal state to `CANCELLED`, marking a `STARTED` attempt
`ABORTED`) exists but no production code calls it.

## 3.9 Other state machines

**Outbox rows** (`outbox_messages.status`, CHECK of V1). `PUBLISHED` rows leave the table through
retention rule R1 (after `outbox-published-age`, 24 h, once the event has a fan-out).

```mermaid
stateDiagram-v2
    [*] --> PENDING : inserted with the event
    PENDING --> IN_FLIGHT : claimBatch, lease 30 s
    IN_FLIGHT --> PUBLISHED : confirmed and marked
    IN_FLIGHT --> PENDING : releaseForRetry with backoff
    IN_FLIGHT --> PENDING : lease expired, recovered
    PUBLISHED --> [*] : retention R1
```

**Attempts** (`delivery_attempts.outcome`, CHECKs of V10; at most one `STARTED` attempt per
delivery, unique index `uq_attempt_started` of V11).

```mermaid
stateDiagram-v2
    [*] --> STARTED : startAttempt
    STARTED --> SUCCEEDED : finishAttempt, 2xx
    STARTED --> RETRYABLE_FAILURE : finishAttempt
    STARTED --> PERMANENT_FAILURE : finishAttempt
    STARTED --> UNKNOWN : lease recovery, LEASE_EXPIRED
    STARTED --> ABORTED : DeliveryStore.cancel, no production caller
```

**Cycles** (`delivery_cycles`): a cycle is open while `terminal_status` is null and is closed with
`DELIVERED`, `DEAD_LETTERED` or `CANCELLED` in the same transaction as the delivery's terminal
transition. Cycle 0 comes from fan-out; every replay adds cycle `n + 1` with `replay_key`,
`replay_fingerprint`, `actor_api_key_id` and `reason` (V9 CHECK).
