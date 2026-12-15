# 2. Event ingestion and the transactional outbox

`POST /v1/events` is answered `202 Accepted` only after the event row and its outbox row are
committed together in PostgreSQL; nothing on this path talks to RabbitMQ
([ADR-003](../architecture.md#adr-003-transactional-outbox)). The outbox publisher then moves the
committed rows to RabbitMQ in batches, outside any database transaction, with publisher confirms
([ADR-021](../architecture.md#adr-021-outbox-batching-and-envelope-versioning)). Publication is at
least once: a row can be published twice, and the fan-out consumer deduplicates
([03-delivery.md](03-delivery.md#31-fan-out-of-one-notification)). Shaded `rect` blocks are
PostgreSQL transactions; see the [legend](README.md#legend).

## 2.1 Edge and admission filters

Every request passes Caddy, Tomcat's connector rules and three servlet filters in the order of
[`FilterConfiguration`](../../backend/src/main/java/com/hookrelay/config/FilterConfiguration.java)
before any controller runs ([ADR-016](../architecture.md#adr-016-default-deny-admission-without-spring-security)).
No path is exempt; health probes live on the management port, which runs none of these filters.
Authentication runs before the body cap, so an unauthenticated body is never buffered. The key
lookup, the `last_used_at` write and the rate-limit upsert are single autocommitted statements, not
one transaction. Answers are drawn straight to the client for brevity; they pass back through Caddy.

```mermaid
sequenceDiagram
    autonumber
    participant C as Customer application
    participant Cd as Caddy
    participant T as Tomcat connector
    participant RF as RequestIdFilter
    participant AF as ApiKeyAuthenticationFilter
    participant AS as ApiKeyAuthService
    participant RL as ProjectRateLimiter
    participant BF as RequestBodySizeLimitFilter
    participant PG as PostgreSQL

    C->>Cd: POST /v1/events with X-Api-Key, optional Idempotency-Key, JSON body
    Note over Cd: request_body max_size 1MB, /actuator paths answered 404
    Cd->>T: reverse_proxy backend:8080 on network edge
    Note over T: header above 8KB, TRACE (405) and an encoded slash in the path (400)<br/>are refused before any filter runs
    T->>RF: request
    RF->>RF: keep a valid X-Request-Id or create a UUID, set it on the response and in the MDC
    RF->>AF: request
    AF->>AF: AdmissionPath.resolve
    break path not canonical: dot or empty segment, encoded separator, control character
        AF-->>C: 400 problem, Cache-Control no-store
    end
    AF->>AS: authenticate(X-Api-Key)
    AS->>AS: format hr_live_PREFIX_SECRET, at most 256 characters
    AS->>PG: SELECT api_keys JOIN projects WHERE key_prefix = ? AND revoked_at IS NULL
    AS->>AS: SHA-256 hex of the key, MessageDigest.isEqual with key_hash
    AS->>PG: UPDATE api_keys SET last_used_at, at most once per 60 s, a failure is only counted
    break key missing, malformed, unknown, revoked or hash mismatch
        AF-->>C: 401 problem, WWW-Authenticate ApiKey challenge, Cache-Control no-store
    end
    AF->>RL: acquire(projectId)
    RL->>PG: INSERT INTO project_request_limits ON CONFLICT DO UPDATE, one fixed window per project
    break more than 1000 requests in the current 60 s window
        AF-->>C: 429 problem, Retry-After seconds left in the window
    end
    Note over AF,PG: pool timeout or database unreachable during admission: 503 problem, Retry-After 2
    AF->>AF: TenantContext.set(ProjectIdentity), projectId in the MDC
    AF->>BF: request
    break Content-Length or the streamed body above 270336 bytes
        BF-->>C: 413 problem
    end
    BF->>BF: buffer the body through a limit plus one byte window
    Note over BF: the DispatcherServlet routes to EventController.ingest (diagram 2.2)
```

Sources: [`ApiKeyAuthenticationFilter`](../../backend/src/main/java/com/hookrelay/auth/ApiKeyAuthenticationFilter.java),
[`AdmissionPath`](../../backend/src/main/java/com/hookrelay/auth/AdmissionPath.java),
[`ApiKeyAuthService`](../../backend/src/main/java/com/hookrelay/auth/ApiKeyAuthService.java),
[`ProjectRateLimiter`](../../backend/src/main/java/com/hookrelay/auth/ProjectRateLimiter.java),
[`RequestIdFilter`](../../backend/src/main/java/com/hookrelay/common/RequestIdFilter.java),
[`RequestBodySizeLimitFilter`](../../backend/src/main/java/com/hookrelay/common/RequestBodySizeLimitFilter.java),
[`TomcatHardeningConfiguration`](../../backend/src/main/java/com/hookrelay/config/TomcatHardeningConfiguration.java),
[`hookrelay-site.caddy`](../../deploy/caddy/hookrelay-site.caddy). Limits: `hookrelay.rate-limit.*`,
`hookrelay.http.max-request-bytes`, `server.max-http-request-header-size`,
`hookrelay.http.tomcat.*` in [`application.yml`](../../backend/src/main/resources/application.yml).
Decision: [ADR-011](../architecture.md#adr-011-http-limits-and-management-exposure).

## 2.2 Validation, idempotency and the event plus outbox transaction

`EventIngestionService.accept` is `@Transactional`. It canonicalises the data (object keys sorted,
recursively), so the fingerprint `SHA-256(eventType + "\n" + canonical JSON)` does not depend on key
order. A new event and its outbox row commit together; a repeat with the same `Idempotency-Key`
and the same fingerprint returns the stored event without writing; a repeat with a different
fingerprint is `409`. The outbox payload is the version 2 envelope
`schemaVersion, eventId, projectId, outboxId` only; the fan-out reads type, time and data from
`events`. Two further `413` checks (numbers whose PostgreSQL rendering would exceed 1 MiB or the
frozen-body cap) run before the `INSERT`; a repeat that trips them is still answered from the stored
event.

```mermaid
sequenceDiagram
    autonumber
    participant C as Customer application
    participant EC as EventController
    participant IS as EventIngestionService
    participant PG as PostgreSQL

    C->>EC: POST /v1/events (admitted, tenant context set)
    EC->>EC: @Valid CreateEventRequest: eventType lower case, at most 128, data is a JSON object
    break validation failed or the body is not JSON
        EC-->>C: 400 problem with errors per field
    end
    EC->>IS: accept(projectId from TenantContext, request, Idempotency-Key)
    rect rgb(225, 238, 255)
        Note over IS,PG: tx: one READ COMMITTED transaction (@Transactional)
        IS->>IS: Idempotency-Key 1 to 128 of letters, digits and . _ : - (else 400)
        IS->>IS: canonicalize data, refuse NUL bytes and numbers above 1000 plain digits (400)
        IS->>IS: serialized data above 262144 bytes: 413
        IS->>IS: fingerprint = SHA-256 of eventType, newline, canonical JSON
        break numbers would render above 1 MiB in jsonb, or the number-derived lower bound for the frozen body exceeds 270336 bytes
            IS->>PG: SELECT the stored event of this Idempotency-Key in this project, if any
            alt no stored event
                IS-->>EC: PayloadTooLargeException
                EC-->>C: 413 problem before any INSERT
            else same fingerprint, constant-time compare
                IS-->>EC: AcceptedEvent from the stored event
                EC-->>C: 202 Accepted, Idempotent-Replayed true
            else different fingerprint
                IS-->>EC: IdempotencyConflictException
                EC-->>C: 409 problem
            end
        end
        IS->>PG: INSERT INTO events ... ON CONFLICT (project_id, idempotency_key) DO NOTHING RETURNING
        alt a row was inserted
            IS->>IS: FanoutBodyCodec.encode of the stored rendering and measure exact bytes
            break exact body exceeds 270336 bytes
                Note over IS,PG: ROLLBACK: no event or outbox row is committed
                IS-->>EC: PayloadTooLargeException
                EC-->>C: 413 problem
            end
            IS->>PG: INSERT INTO outbox_messages, message_type EVENT_INGESTED, status PENDING
            Note over IS,PG: COMMIT: the event and its publish intent are durable together
        else the key is already used in this project
            IS->>PG: SELECT id, created_at, request_fingerprint FROM events WHERE project_id AND idempotency_key
            alt same fingerprint, constant-time compare
                IS->>IS: answer with the stored event, nothing written
            else different fingerprint
                IS-->>EC: IdempotencyConflictException, rollback
                EC-->>C: 409 problem
            end
        end
    end
    Note over IS: after completion: hookrelay.events.ingested outcome created, duplicate or conflict
    IS-->>EC: AcceptedEvent eventId, createdAt, replayed
    EC-->>C: 202 Accepted: eventId, createdAt, status ACCEPTED<br/>Idempotent-Replayed true or false, Cache-Control no-store
```

Sources: [`EventController`](../../backend/src/main/java/com/hookrelay/event/api/EventController.java),
[`CreateEventRequest`](../../backend/src/main/java/com/hookrelay/event/api/CreateEventRequest.java),
[`EventIngestionService`](../../backend/src/main/java/com/hookrelay/event/application/EventIngestionService.java),
[`FanoutBodyCodec`](../../backend/src/main/java/com/hookrelay/common/FanoutBodyCodec.java),
migration [`V1`](../../backend/src/main/resources/db/migration/V1__initial_schema.sql) (unique index
`uq_events_project_idempotency`). The idempotency window ends only when retention deletes the
event, so a key is honoured for at least `hookrelay.retention.event-retention` (30 days), longer
while retention is disabled or keeps the event. Decision:
[ADR-021](../architecture.md#adr-021-outbox-batching-and-envelope-versioning) (envelope version 2).

## 2.3 Two concurrent requests with the same Idempotency-Key

The uniqueness decision is made by PostgreSQL's partial unique index, not in memory. While request
A's transaction holds the new index entry, request B's `INSERT ... ON CONFLICT DO NOTHING` waits for
A to finish. If A commits, B's insert does nothing, and B's next statement (a new snapshot under
READ COMMITTED) reads A's row and compares fingerprints. If A rolls back, B's insert proceeds and B
creates the event. Exactly one event and one outbox row exist either way; the integration test
`concurrentIdenticalRequestsCreateOneEventAndOutbox` in
[`EventIngestionIntegrationTest`](../../backend/src/test/java/com/hookrelay/event/application/EventIngestionIntegrationTest.java)
covers the race.

```mermaid
sequenceDiagram
    autonumber
    participant A as Request A
    participant B as Request B, same project and key
    participant PG as PostgreSQL

    Note over A,PG: tx A begins
    A->>PG: INSERT INTO events ... ON CONFLICT DO NOTHING (row inserted, not committed)
    Note over B,PG: tx B begins
    B->>PG: INSERT INTO events ... ON CONFLICT DO NOTHING
    Note over B,PG: B waits: the conflicting entry of uq_events_project_idempotency<br/>belongs to the open transaction A
    A->>PG: INSERT INTO outbox_messages, COMMIT
    Note over A,PG: tx A committed
    A->>A: 202, Idempotent-Replayed false
    PG-->>B: conflict with a committed row: DO NOTHING, zero rows returned
    B->>PG: SELECT id, created_at, request_fingerprint FROM events WHERE project_id AND idempotency_key
    alt fingerprints equal
        B->>B: 202 with A's eventId, Idempotent-Replayed true
    else fingerprints differ
        B->>B: 409 problem, tx B rolls back
    end
    Note over A,B: had A rolled back, B's INSERT would have inserted and B would answer 202, replayed false
```

## 2.4 Outbox publisher

`OutboxPublisher.scheduledPublish` runs on its own scheduler thread (loop `outbox`) on every
instance. A round is one poll, followed by up to `max-immediate-polls` (4) further polls, each
only while the previous poll was saturated (all `max-batches-per-poll` batches full and every row
confirmed and marked) and took less than `poll-interval`; a slower poll ends the round, as does an
interrupt. Each claim commits in its own transaction (`REQUIRES_NEW`); sending, waiting for
confirms and the fenced mark happen with no transaction open, and the mark and the release are single statements fenced on `locked_by`. Defaults come from `hookrelay.outbox.*`:
batch 25, at most 20 batches per poll, lease 30 s, one confirm deadline of 5 s per batch, backoff
capped at 60 s.

```mermaid
sequenceDiagram
    autonumber
    participant S as Scheduler thread, loop outbox
    participant P as OutboxPublisher
    participant OS as OutboxStore
    participant PG as PostgreSQL
    participant MQ as RabbitMQ

    S->>P: scheduledPublish, fixed delay poll-interval 1000 ms
    loop publishRound: a poll, plus up to 4 immediate polls while the previous one was saturated and faster than poll-interval
        P->>OS: recoverExpiredLeases(25)
        OS->>PG: UPDATE IN_FLIGHT rows whose locked_until passed to PENDING, last_error lease_expired, SKIP LOCKED
        loop up to 20 batches while a batch is full and published at least one row
            rect rgb(225, 238, 255)
                P->>OS: claimBatch(owner, 30 s, 25)
                OS->>PG: WITH candidate: PENDING rows due, ORDER BY available_at, created_at, LIMIT 25, FOR UPDATE SKIP LOCKED
                OS->>PG: UPDATE to IN_FLIGHT, locked_by owner, locked_until now() plus 30 s, publish_attempts plus 1
                Note over OS,PG: tx: the claim commits on its own (REQUIRES_NEW)
            end
            Note over P,MQ: no database transaction is open from here to the end of the batch
            P->>MQ: on one channel, per row: exchange hookrelay.events, routing key events.ingested,<br/>persistent, mandatory, messageId = outbox id, correlated confirm
            MQ-->>P: basic.ack, basic.nack or basic.return per message, all awaited for at most 5 s
            P->>P: classify: return = unroutable_return, nack = negative_confirm, no confirm = confirm_timeout
            P->>OS: markPublished(confirmed ids, owner)
            OS->>PG: UPDATE to PUBLISHED WHERE id = ANY AND status IN_FLIGHT AND locked_by = owner RETURNING id
            P->>OS: releaseForRetry(each failed row, owner, delay, reason)
            OS->>PG: UPDATE to PENDING, available_at now() plus the delay: 0 s for a row never sent,<br/>else min(60, 2 ^ (attempts - 1) plus up to 20 % jitter) s
        end
        P->>OS: backlogSample, at most every 10 s
        OS->>PG: saturating PENDING and IN_FLIGHT counts, age of the oldest unpublished row
    end
```

What happens when something fails (the row states are in
[03-delivery.md, section 3.9](03-delivery.md#39-other-state-machines)):

| Situation | What the code does | Visible as |
|---|---|---|
| Broker unreachable or channel lost | no channel at all: every row of the batch is released with reason `send_failed`, due again at once (none reached the broker). A send that fails mid-batch: the rows sent before it still wait for their confirms and are marked if the broker confirms them; the failed row is released with `send_failed` and its backoff, the rows not yet attempted with `send_failed`, due again at once. Either way the poll ends after that batch (ADR-021 addendum of 2026-12-15). Ingestion keeps answering `202`, because it never touches the broker, and readiness ignores RabbitMQ | `hookrelay.broker.connected` 0, `hookrelay.outbox.publish_failures{reason=send_failed}`, growing `hookrelay.outbox.oldest_unpublished_age_seconds`; alerts `HookRelayBrokerDisconnected`, `HookRelayOutboxBacklogAge*` |
| Queue full | policy `hookrelay-events` (`max-length` 100,000, `overflow reject-publish`) makes the broker nack; the row waits in PostgreSQL with backoff | `reason=negative_confirm` |
| No queue bound to the routing key | the mandatory flag returns the message; a return wins over an ack | `reason=unroutable_return` |
| No confirm within 5 s | released for a retry; if the broker had accepted it, the retry publishes a duplicate | `reason=confirm_timeout` |
| Publisher crashes after the claim, or the mark fails | lease recovery applies to rows still `IN_FLIGHT` at the crash; rows successfully marked by `markPublished` stay `PUBLISHED`. If the mark fails without a crash, the publisher still tries to release the rows the broker failed, leaving the confirmed rows it still owns to lease recovery. Once `locked_until` passes, each poll of any instance returns at most `batch-size` (25) expired rows to `PENDING` with `last_error = 'lease_expired'`, later polls the rest, and they are published again, possibly as duplicates | WARN `Outbox lease recovery returned ... rows` |
| Another owner took the row since the claim | the fenced mark or release updates nothing; the row is published by its new owner | `reason=lease_lost` |

Sources: [`OutboxPublisher`](../../backend/src/main/java/com/hookrelay/outbox/OutboxPublisher.java),
[`OutboxStore`](../../backend/src/main/java/com/hookrelay/outbox/OutboxStore.java),
[`OutboxProperties`](../../backend/src/main/java/com/hookrelay/outbox/OutboxProperties.java),
[`PublishFailure`](../../backend/src/main/java/com/hookrelay/outbox/PublishFailure.java),
[`BrokerConnectionMetrics`](../../backend/src/main/java/com/hookrelay/outbox/BrokerConnectionMetrics.java),
[`config/rabbitmq/definitions.json`](../../config/rabbitmq/definitions.json),
migrations [`V17`](../../backend/src/main/resources/db/migration/V17__outbox_batch_indexes.sql) and
[`V23`](../../backend/src/main/resources/db/migration/V23__outbox_unpublished_age_index.sql).
Runbooks: [broker outage](../runbooks/broker-outage.md), [outbox backlog](../runbooks/outbox-backlog.md).
Decisions: [ADR-003](../architecture.md#adr-003-transactional-outbox),
[ADR-004](../architecture.md#adr-004-at-least-once-not-exactly-once),
[ADR-021](../architecture.md#adr-021-outbox-batching-and-envelope-versioning).
