# Restore from backup

Procedure runbook for restoring PostgreSQL (remediation step R6.3 stub; R8.6 completes the
procedure with the backup tooling and drill of R8.5).

## Trigger

- Data loss or corruption in PostgreSQL, a lost database volume, or an operator mistake that
  deleted data. PostgreSQL is the source of truth for accepted events, outbox state and deliveries.

## Severity

Critical. A restore loses every change after the restore point; events accepted after it are gone
unless their clients resend them.

## Diagnosis

```shell
docker compose ps postgres
docker compose exec -T postgres pg_isready -U hookrelay -d hookrelay
docker volume ls --filter name=postgres_data
docker compose logs --since 1h --tail 200 postgres
```

What the database still holds:

```sql
SELECT max(created_at) AS newest_event, count(*) AS events FROM events;
SELECT version, success, installed_on FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 3;
SELECT pg_is_in_recovery(), now();
```

```promql
up{job="hookrelay-backend"}
sum(rate(hookrelay_events_ingested_total[5m]))
```

## Actions

1. Stop writers first: `docker compose stop backend` (every instance), so nothing writes into a
   database that is about to be replaced.
2. Never restore over the only remaining copy: restore into a new volume or database and keep the
   damaged one until the restore is verified.
3. After the restore, start the backend; Flyway applies only missing forward migrations, and the
   outbox publishes every unpublished row again (consumers deduplicate, delivery is at-least-once).

Procedure completed by R8.6 with the backup tooling of R8.5 (restore commands, point-in-time
recovery, broker state after a restore).

## Verification

- The restored database answers, `flyway_schema_history` shows the expected latest version, and
  the backend's readiness is 200.
- `max(created_at)` of `events` matches the restore point.

## Rollback

Switch back to the kept original volume if the restored data is worse. Procedure completed by R8.6.

## Escalation

Every restore is escalated to the HookRelay maintainer before step 2. The paging route is defined
by R8.6.
