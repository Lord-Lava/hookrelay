# Broker DLQ growth and rejected notifications

First-response runbook for fan-out notifications that were rejected to the broker's dead-letter
queue (remediation step R6.3 stub; R8.6 completes the procedure). This is the broker-level DLQ of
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

## Severity

Warning. A rejected notification means an accepted event got no deliveries. Every rejection is
recorded durably in `fanout_rejections` before the reject (R5.5); the broker DLQ itself is bounded
(10,000 messages, drop-head, 7-day TTL), so PostgreSQL is the record to work from.

## Diagnosis

```promql
sum by (reason) (increase(hookrelay_fanout_rejections_total[1h]))
sum(increase(hookrelay_fanout_messages_total{outcome="rejection_record_failure"}[1h]))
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

```shell
docker compose exec -T rabbitmq rabbitmqctl list_queues name messages_ready messages policy
docker compose logs --since 1h backend | grep -E "FanoutConsumer" | tail -50
```

## Actions

1. `CONTENTION_EXHAUSTED` or `INVARIANT_FAILURE`: check database locks and long transactions
   ([database-outage.md](database-outage.md)); these are defects or overload, not bad input.
2. `HookRelayFanoutRejectionRecordFailure`: the database refuses the insert; follow
   [database-outage.md](database-outage.md).
3. `MALFORMED`, `TOO_LARGE`, `UNKNOWN_IDENTITY`, `METADATA_MISMATCH`: a producer other than the
   HookRelay outbox, or a version mismatch during a rollout; check that every instance runs the same
   build.
4. Do not move messages from the DLQ back to the main queue by hand. Re-publishing an event whose
   fan-out is missing is an outbox operation; procedure completed by R8.6.

## Verification

- `increase(hookrelay_fanout_rejections_total[15m])` is 0 for every reason and the alerts resolve.
- The published-without-fan-out count stops growing.

## Rollback

The diagnosis changes nothing. A rollout that caused version mismatches is rolled back as in
[deploy-rollback-rollforward.md](deploy-rollback-rollforward.md). Procedure completed by R8.6.

## Escalation

Escalate to the HookRelay maintainer for any `INVARIANT_FAILURE`, for rejections from forged or
unknown producers (`UNKNOWN_IDENTITY`; also a security question, see
[incident-response.md](incident-response.md)), and when the DLQ approaches its 10,000-message
bound. The paging route is defined by R8.6.
