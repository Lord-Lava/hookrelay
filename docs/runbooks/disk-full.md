# Disk full

Procedure runbook for disk space of PostgreSQL, RabbitMQ, Prometheus or the host (remediation steps R6.3 and R8.6).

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
   Never run `docker volume prune`: a real restore keeps the data directory it replaced in the
   previous, now unused volume (as large as the database), which the maintainer must confirm
   before it is removed ([restore-from-backup.md](restore-from-backup.md#actions), step 6). The
   restored volumes carry the label `com.hookrelay.restore.previous=<the volume they replaced>`
   (`docker volume ls --filter label=com.hookrelay.restore.created-by=restore-host.sh` lists them,
   `docker volume inspect <name>` shows the label), and `HOOKRELAY_PG_VOLUME` in
   `deploy/.env.prod` names the one in use. A restore needs room for the backup's size plus 10 % and 1 GiB next to the current
   volume and refuses otherwise.
2. Before retention is enabled on any instance with customer data, take a backup: retention
   deletes irreversibly, and application.yml and the README ([Retention](../../README.md#retention))
   require a backup before the job runs on customer data (the backup tooling is R8.5). Keep your
   shell in the repository root so `docker compose` finds `docker-compose.yml`, and set
   `HOOKRELAY_BACKUP_DIR` to an operator-owned directory (`0700`) on a disk that is not full (off
   the database volume). Because the dump holds customer data and signing-secret ciphertexts, keep
   the directory `0700` and the file `0600` (`umask 077`), never truncate a prior backup (`set -C`),
   and proceed only after both `pg_dump` succeeds (`&&`) and `pg_restore` reads the full archive
   stream without error (when verifying schema and data end to end, restore into a scratch
   database; R8.5 automates this):

   ```shell
   BACKUP_DIR="${HOOKRELAY_BACKUP_DIR:-$HOME/hookrelay-backups}"
   install -d -m 0700 "$BACKUP_DIR"
   BACKUP_FILE="$BACKUP_DIR/hookrelay-before-retention-$(date -u +%Y%m%dT%H%M%SZ).dump"
   (umask 077 && set -C && docker compose exec -T postgres pg_dump -U hookrelay -d hookrelay -Fc > "$BACKUP_FILE") &&
     docker compose exec -T postgres pg_restore -f /dev/null < "$BACKUP_FILE"
   ```

3. Retention not running (`RETENTION_ENABLED`), and the backup of action 2 exists: set
   `RETENTION_ENABLED=true` on one instance and recreate it with
   `docker compose up -d --no-deps backend` (a restart keeps the old environment). The job starts
   after its 2-minute initial delay and deletes data past its approved ages in bounded batches
   (ADR-021 addendum).
4. Prometheus: its retention is 7 days (`--storage.tsdb.retention.time`); its volume can be dropped
   without product data loss.
5. Grow the volume if product data has legitimately grown.

## Verification

- Free space is above 15 %, the broker alarm is cleared, and PostgreSQL accepts writes
  (`hookrelay_events_ingested_total{outcome="created"}` increases).

## Rollback

Disable retention again if it was enabled only for this (`RETENTION_ENABLED=false`, then
`docker compose up -d --no-deps backend`). Deleted rows come back only from the backup of action 2.

## Escalation

Escalate to the HookRelay maintainer before deleting any product data or when the database volume
cannot be grown. Paging and contacts: [incident-response.md](incident-response.md#alert-routing-and-paging).
