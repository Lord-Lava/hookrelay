# Disk full

Procedure runbook for disk space of PostgreSQL, RabbitMQ, Prometheus or the host (remediation step
R6.3 stub; R8.6 completes the procedure).

## Trigger

- Symptoms: PostgreSQL refuses writes (`could not extend file`, `No space left on device`),
  RabbitMQ raises a disk alarm and blocks publishers (`HookRelayOutboxPublishFailureRatio`,
  `HookRelayBrokerDisconnected`), containers fail to start, `disk_free_bytes` of the backend falls.

## Severity

Critical when PostgreSQL cannot write (no event can be accepted) or the broker blocks publishers;
warning below 15 % free space.

## Diagnosis

```shell
df -h
docker system df
docker compose exec -T postgres df -h /var/lib/postgresql
docker compose exec -T rabbitmq rabbitmq-diagnostics -q alarms
```

```promql
disk_free_bytes{job="hookrelay-backend"} / disk_total_bytes{job="hookrelay-backend"}
prometheus_tsdb_storage_blocks_bytes
```

The largest tables, and whether retention runs:

```sql
SELECT pg_size_pretty(pg_database_size('hookrelay')) AS database_size;
SELECT relname, pg_size_pretty(pg_total_relation_size(relid)) AS total_size FROM pg_statio_user_tables ORDER BY pg_total_relation_size(relid) DESC LIMIT 10;
SELECT count(*) FROM outbox_messages WHERE status = 'PUBLISHED';
```

## Actions

1. Free space that is not product data first: old container images and build cache
   (`docker image prune`), rotated logs. Never delete files inside the PostgreSQL data directory.
2. Retention not running (`RETENTION_ENABLED`): enable it on one instance; it deletes data past its
   approved ages in bounded batches (ADR-021 addendum).
3. Prometheus: its retention is 7 days (`--storage.tsdb.retention.time`); its volume can be dropped
   without product data loss.
4. Grow the volume if product data has legitimately grown.

Procedure completed by R8.6.

## Verification

- Free space is above 15 %, the broker alarm is cleared, and PostgreSQL accepts writes
  (`hookrelay_events_ingested_total{outcome="created"}` increases).

## Rollback

Disable retention again if it was enabled only for this. Procedure completed by R8.6.

## Escalation

Escalate to the HookRelay maintainer before deleting any product data or when the database volume
cannot be grown. The paging route is defined by R8.6.
