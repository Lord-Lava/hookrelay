# Restore from backup

Procedure runbook for restoring PostgreSQL (remediation steps R6.3 and R8.6).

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
3. Before the backend starts, reconcile the outbox with the broker. The backup can hold
   `PUBLISHED` outbox rows whose fan-out committed only after the backup was taken. If the broker
   no longer holds their notification (it was consumed before the restore, or the broker was
   replaced too), nothing delivers those events: the publisher claims only `PENDING` rows.
   Retention keeps a `PUBLISHED` row whose event has no fan-out (README, "Data retention and broker
   bounds", block reason `missing_fanout`), so the rows are still there. The broker queue cannot
   be compared event by event without consuming it, and it does not need to be: fan-out is
   idempotent, so a notification that is still queued and the re-published one fan the event out
   once, and whichever arrives second is acknowledged as a duplicate. Skip this step when fan-out
   is not enabled in the deployment. With every backend stopped, run in `psql` as the schema owner:

   a. List the candidates per project. The time bound is the deployment's
      `FANOUT_ACCEPT_EVENTS_FROM` (here `2026-12-01T00:00:00Z`): fan-out rejects older events as
      `HISTORICAL_EVENT`, so re-publishing them would deliver nothing. Events with a recorded rejection are left to
      [broker-dlq-growth.md](broker-dlq-growth.md). Retention never purges a `PUBLISHED` row
      without a fan-out, but it does purge rejection records after 30 days, so the list can also
      hold events that stayed unfanned for a long time before the backup (an older rejection that
      was purged, or a fan-out outage). Re-publishing them is safe (fan-out is idempotent) but
      delivers them late: review `oldest` per project and, when only the restore window is meant,
      add `AND o.published_at >= '<backup time minus the longest expected fan-out lag>'` to the
      query of step a and the same condition on `c.published_at` to the subquery of step b.

      ```sql
      SELECT o.project_id, count(*) AS candidates, min(o.created_at) AS oldest FROM outbox_messages o WHERE o.message_type = 'EVENT_INGESTED' AND o.status = 'PUBLISHED' AND o.created_at >= '2026-12-01T00:00:00Z' AND NOT EXISTS (SELECT 1 FROM event_fanouts f WHERE f.project_id = o.project_id AND f.event_id = o.aggregate_id) AND NOT EXISTS (SELECT 1 FROM fanout_rejections r WHERE r.project_id = o.project_id AND r.event_id = o.aggregate_id) GROUP BY o.project_id ORDER BY candidates DESC LIMIT 100;
      ```

   b. For each listed project, return its rows to the publisher, as the manual re-publication of
      the README ([Fan-out operations](../../README.md#fan-out-operations)) does. One statement resets at most 500 rows of one
      project; repeat it until it reports `UPDATE 0`, then continue with the next project:

      ```sql
      UPDATE outbox_messages o SET status = 'PENDING', available_at = now(), published_at = NULL WHERE o.project_id = '22222222-2222-4222-8222-222222222222' AND o.status = 'PUBLISHED' AND o.id IN (SELECT c.id FROM outbox_messages c WHERE c.project_id = '22222222-2222-4222-8222-222222222222' AND c.message_type = 'EVENT_INGESTED' AND c.status = 'PUBLISHED' AND c.created_at >= '2026-12-01T00:00:00Z' AND NOT EXISTS (SELECT 1 FROM event_fanouts f WHERE f.project_id = c.project_id AND f.event_id = c.aggregate_id) AND NOT EXISTS (SELECT 1 FROM fanout_rejections r WHERE r.project_id = c.project_id AND r.event_id = c.aggregate_id) ORDER BY c.created_at, c.id LIMIT 500);
      ```

   c. Run the query of step a again until it returns no row (it lists at most 100 projects).

   Notifications still in the queue for events accepted after the restore point name an outbox row
   the restored database does not have; fan-out rejects them as `UNKNOWN_IDENTITY` and records
   them in `fanout_rejections` (`HookRelayFanoutRejected` fires). That is expected after a restore;
   those events are lost unless their clients resend them (Severity).
4. Before the backend starts, bring the restored database under the production compose project
   with WAL archiving **on** and re-establish the backups: `scripts/backup/pgbackrest.sh check`,
   then `scripts/backup/pgbackrest.sh backup full`. The restore started a new timeline, and the WAL
   written between promotion and this switch (archiving was off) and possibly its `.history` file
   are not in the repository, so the new full backup is the first recoverable point of the new
   timeline. For a dump, verify `sha256sum -c <base>.sha256` before decrypting. Details and the
   `--type=default` variant for "the latest point":
   [backup-restore.md](../operations/backup-restore.md#real-restore-on-the-host-summary-the-runbook-is-r86).
5. Start the backend; Flyway applies only missing forward migrations, and the outbox publishes
   every unpublished row again, including the rows of step 3 (consumers deduplicate, delivery is
   at-least-once).
6. After a restore from logical dumps (not after a repository restore), run the identity
   reconciliation of
   [backup-restore.md](../operations/backup-restore.md#identity-reconciliation-after-a-logical-restore):
   `hookrelay` and `keycloak` are dumped by separate `pg_dump` runs, so the restored pair can
   disagree on deleted accounts. Restore both dumps of the same `<UTC>` stamp; when both must agree
   exactly, prefer the repository restore (point in time or latest).

The backup tooling of remediation step R8.5 is described in full elsewhere: the tooling, schedules, targets, restore semantics and
the post-restore checklist are in [../operations/backup-restore.md](../operations/backup-restore.md);
`scripts/backup/restore-drill.sh` performs the restore into a fresh container and is the tested
form of these commands.

## Verification

- The restored database answers, `flyway_schema_history` shows the expected latest version, and
  the backend's readiness is 200.
- `max(created_at)` of `events` matches the restore point.
- Once the backend has published the rows of step 3 again and fanned them out, the query of
  step 3a returns no row. A row that stays was published but not fanned out; follow
  [broker-dlq-growth.md](broker-dlq-growth.md).

## Rollback

Switch back to the kept original volume if the restored data is worse.

## Escalation

Every restore is escalated to the HookRelay maintainer before step 2. Paging and contacts: [incident-response.md](incident-response.md#alert-routing-and-paging).
