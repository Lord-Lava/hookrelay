# Broker DLQ growth and rejected notifications

First-response runbook for fan-out notifications that were rejected to the broker's dead-letter
queue (remediation steps R6.3 and R8.6). This is the broker-level DLQ of
ingestion notifications, not the customer-visible delivery dead letters of
[delivery-dlq-growth.md](delivery-dlq-growth.md).

## Trigger

- `HookRelayFanoutRejected`: the fan-out consumer rejected at least one notification in
  15 minutes; the alert carries the `reason` label (`MALFORMED`, `TOO_LARGE`, `UNKNOWN_IDENTITY`,
  `METADATA_MISMATCH`, `HISTORICAL_EVENT`, `UNSUPPORTED_SCHEMA_VERSION`, `INVARIANT_FAILURE`,
  `CONTENTION_EXHAUSTED`).
- `HookRelayFanoutRejectionRecordFailure`: the `fanout_rejections` record of a rejection could not
  be written (the consumer then pauses and retries the message).
- `HookRelayBrokerDlqNotEmpty`: `hookrelay.events.ingested.dlq` has held ready messages for
  10 minutes.
- `HookRelayFanoutRequeueCountEvicted`: an instance's fan-out consumer forgot the contention
  requeue count of a notification because it already tracked 10,000 distinct contended messages
  (`hookrelay_fanout_messages_total{outcome="requeue_count_evicted"}`). A forgotten message that is
  still contended starts a fresh budget of `contention-max-redeliveries` requeues instead of being
  rejected as `CONTENTION_EXHAUSTED`, so its retries are no longer bounded.

## Severity

Warning. A rejected notification means an accepted event got no deliveries. Every rejection is
recorded durably in `fanout_rejections` before the reject (R5.5); the broker DLQ itself is bounded
(10,000 messages, drop-head, 7-day TTL), so PostgreSQL is the record to work from.

`HookRelayFanoutRequeueCountEvicted` is a warning too: an eviction forgets a counter and loses no
notification (the message stays in the queue and fans out once its lock is free), but it means
sustained lock contention on `events` or `deliveries` at a scale where requeues can repeat without
end, holding consumer capacity and adding lock waits for every tenant's fan-out.

## Diagnosis

```promql
sum by (reason) (increase(hookrelay_fanout_rejections_total[1h]))
sum(increase(hookrelay_fanout_messages_total{outcome="rejection_record_failure"}[1h]))
sum by (instance) (increase(hookrelay_fanout_messages_total{outcome="requeue_count_evicted"}[1h]))
sum by (instance) (rate(hookrelay_fanout_messages_total{outcome="contention_requeued"}[5m]))
rabbitmq_detailed_queue_messages_ready{queue="hookrelay.events.ingested.dlq"}
```

The durable record (identifiers of `UNKNOWN_IDENTITY` rows are what a possibly forged message
claimed, not verified ones):

```sql
SELECT reason, count(*), min(rejected_at) AS first_seen, max(rejected_at) AS last_seen FROM fanout_rejections WHERE rejected_at > now() - interval '1 day' GROUP BY reason ORDER BY count(*) DESC;
SELECT project_id, reason, count(*) FROM fanout_rejections WHERE rejected_at > now() - interval '1 day' AND project_id IS NOT NULL GROUP BY project_id, reason ORDER BY count(*) DESC LIMIT 10;
SELECT count(*) FROM outbox_messages o WHERE o.status = 'PUBLISHED' AND o.published_at < now() - interval '5 minutes' AND NOT EXISTS (SELECT 1 FROM event_fanouts f WHERE f.project_id = o.project_id AND f.event_id = o.aggregate_id);
```

The last query counts published events without a fan-out record (rejected, or published before
fan-out was enabled).

Lock contention behind `CONTENTION_EXHAUSTED` rejections and requeue-count evictions: sessions
waiting for a lock, and the oldest open transactions:

```sql
SELECT wait_event_type, wait_event, count(*) FROM pg_stat_activity WHERE datname = 'hookrelay' AND wait_event_type = 'Lock' GROUP BY wait_event_type, wait_event ORDER BY count(*) DESC;
SELECT pid, state, now() - xact_start AS transaction_age, cardinality(pg_blocking_pids(pid)) AS blocked_by FROM pg_stat_activity WHERE datname = 'hookrelay' AND xact_start IS NOT NULL ORDER BY xact_start LIMIT 10;
```

```shell
docker compose exec -T rabbitmq rabbitmqctl list_queues name messages_ready messages policy
docker compose logs --since 1h backend | grep -E "FanoutConsumer" | tail -50
```

## Actions

1. `CONTENTION_EXHAUSTED` or `INVARIANT_FAILURE`: check database locks and long transactions
   ([database-outage.md](database-outage.md)); these are defects or overload, not bad input.
2. `HookRelayFanoutRejectionRecordFailure`: the database refuses the insert; follow
   [database-outage.md](database-outage.md).
3. `HookRelayFanoutRequeueCountEvicted`: find and end the cause of the contention as in action 1
   (a long transaction holding `events` or `deliveries` rows, a stuck migration, an operator
   session). If the contention cannot be ended quickly, stop fan-out on the affected instance:
   set `FANOUT_ENABLED=false` in the deployment's `.env` and recreate the backend with
   `docker compose up -d --no-deps backend`, as in [fanout-paused.md](fanout-paused.md)
   (`docker compose restart backend` keeps the old environment, so fan-out would continue). The
   notifications wait in the bounded queue and the outbox keeps what the queue refuses. A new
   container also starts with empty in-memory requeue counts, so it is not a fix on its own.
4. `MALFORMED`, `TOO_LARGE`, `UNKNOWN_IDENTITY`, `METADATA_MISMATCH`: a producer other than the
   HookRelay outbox, or a version mismatch during a rollout; check that every instance runs the same
   build.
5. Do not move messages from the DLQ back to the main queue by hand. Re-publishing an event whose
   fan-out is missing is an outbox operation; see [broker-outage.md](broker-outage.md#actions) for the re-publish procedure.

## Verification

- `increase(hookrelay_fanout_rejections_total[15m])` is 0 for every reason and the alerts resolve.
- The published-without-fan-out count stops growing.
- `increase(hookrelay_fanout_messages_total{outcome="requeue_count_evicted"}[15m])` is 0 and the
  `contention_requeued` rate falls to its usual near-zero level.

## Rollback

The diagnosis changes nothing. A rollout that caused version mismatches is rolled back as in
[deploy-rollback-rollforward.md](deploy-rollback-rollforward.md).

## Escalation

Escalate to the HookRelay maintainer for any `INVARIANT_FAILURE`, for rejections from forged or
unknown producers (`UNKNOWN_IDENTITY`; also a security question, see
[incident-response.md](incident-response.md)), and when the DLQ approaches its 10,000-message
bound, or when requeue-count evictions continue for more than an hour (the durable delivery count
of a quorum queue is the recorded follow-up, ADR-013). Paging and contacts: [incident-response.md](incident-response.md#alert-routing-and-paging).
