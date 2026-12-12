# Restore from backup

Procedure runbook for restoring PostgreSQL (remediation steps R6.3 and R8.6). The restore itself is
one script, `scripts/backup/restore-host.sh`; this runbook says when and how to run it and what to do
around it. Its contract is in [backup-restore.md](../operations/backup-restore.md#real-restore-on-the-host).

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

Run everything on the host as root, from the release checkout, with the deployment's helpers:

```shell
sudo -i
cd /opt/hookrelay
compose() { docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml "$@"; }
psql_app() { compose exec -T postgres psql -U postgres -d hookrelay -At -v ON_ERROR_STOP=1 "$@"; }
```

1. **Escalate** to the HookRelay maintainer (see Escalation) and agree on the target:

   | Situation | Target option |
   |---|---|
   | lost or corrupted volume, no logical damage | `--latest`: the newest backup plus every archived WAL segment |
   | an operator mistake or bad write at a known time | `--target-time '2026-12-12 10:15:00+00'`: a UTC time just before it |
   | a restore point taken on purpose with `scripts/backup/restore-point.sh` (before a risky change, a game day) | `--target-name gd4-tb` |

   A logical dump is the second copy for when the repository itself is lost: restore it as in
   [backup-restore.md, From a dump](../operations/backup-restore.md#real-restore-on-the-host) and
   run the identity reconciliation there; the script does not take dumps.

2. **Check the preconditions.** `deploy/.env.prod` must hold `HOOKRELAY_HOST_NAME` equal to
   `uname -n`, and the host must be unlocked: after a boot render the secrets without starting the
   stack, with `ssh <host> 'sudo /opt/hookrelay/deploy/bin/unlock.sh --render-only' < <identity>`
   ([host-unlock.md](host-unlock.md)). A plain unlock would start the damaged database. Then:

   ```shell
   grep -c '^HOOKRELAY_HOST_NAME=' deploy/.env.prod; uname -n
   compose ps --status running --services
   docker volume ls --filter label=com.hookrelay.restore.role=kept
   ```

   Expected: `1` and this host's name; the running services; the volumes kept by earlier restores.
   The script refuses (exit `3`, nothing stopped or changed) while a deployment, an unlock or a
   scheduled backup job runs, and when the Docker data root has no room for a second copy of the
   database ([disk-full.md](disk-full.md)).

3. **Run the restore.** With fan-out enabled in the deployment (`FANOUT_ENABLED=true`), add
   `--no-start`: step 4 must run before the backend starts. Without fan-out leave it out, and the
   script also starts the stack (step 5 is then done).

   ```shell
   scripts/backup/restore-host.sh --latest --stop-services --no-start \
     --report /var/lib/hookrelay/restore-report-$(date -u +%Y%m%dT%H%M%SZ).json
   ```

   The script prints its plan and asks for the host: type `restore <host name>` exactly (for example
   `restore hr-beta`); `--confirm-host <host name>` answers it on the command line instead. With
   `--expected <manifest>` (written by `restore-point.sh`, or by `manifest.sql` on an idle host) the
   restored row counts must equal it exactly. Expected output, one line per step (abridged):

   ```text
   restore-host: pre-flight: repository of hookrelay-prod (azure), image ghcr.io/lord-lava/hookrelay-postgres@sha256:...
   restore-host: plan: restore latest from the newest backup, 20261212-013000F (backups in the repository: 3, the newest 20261212-013000F)
   restore-host: plan: stop caddy frontend backend keycloak (in this order), then postgres; restore into the new volume hookrelay-prod_postgres_data-restore-20261212T101500Z and verify it; then keep the current data directory in the new volume hookrelay-prod_postgres_data-pre-restore-20261212T101500Z and make hookrelay-prod_postgres_data the restored one
   restore-host: type 'restore hr-beta' to continue: restore hr-beta
   restore-host: stopping caddy ... stopping keycloak
   restore-host: current WAL segment switched and archived
   restore-host: stopping postgres
   restore-host: restored backup set 20261212-013000F
   restore-host: recovery finished; the restored server is promoted
   restore-host: restored: flyway version 35, keycloak realm rows 1, 24 tables, 67 events
   restore-host: pgbackrest verify (repository checksums of backups and WAL)
   restore-host: backup.manifest of 20261212-013000F (as stored, encrypted): sha256 3245af3b...
   restore-host: swapped; the original data directory is kept in hookrelay-prod_postgres_data-pre-restore-20261212T101500Z
   restore-host: passwords of roles hookrelay and postgres set from the current secret files
   restore-host: full backup taken
   restore-host: PASS (latest): backup set 20261212-013000F, rto_seconds=..., report /var/lib/hookrelay/restore-report-....json
   ```

   The order of the stops is fixed: Caddy first (no client reaches the API), the dashboard, the
   backend (the writer drains its in-flight work), Keycloak (it uses the same cluster), then
   PostgreSQL after its last WAL segment is archived. RabbitMQ keeps running. Before the volumes
   are swapped nothing of the deployment has changed except that services are stopped. On a
   failure the script exits `1`, prints the last lines of the failing step's log and one line that
   says where the data is: `... is UNTOUCHED` (start the old database again with
   `deploy/bin/deploy.sh`, or fix the cause and run the script again), or `... holds the RESTORED
   database and ... the original one` (fix the cause, then continue with step 4). Never retry over a
   failed run by deleting volumes.

4. **Before the backend starts, reconcile the outbox with the broker.** The backup can hold
   `PUBLISHED` outbox rows whose fan-out committed only after the backup was taken. If the broker
   no longer holds their notification (it was consumed before the restore, or the broker was
   replaced too), nothing delivers those events: the publisher claims only `PENDING` rows.
   Retention keeps a `PUBLISHED` row whose event has no fan-out (README, "Data retention and broker
   bounds", block reason `missing_fanout`), so the rows are still there. The broker queue cannot
   be compared event by event without consuming it, and it does not need to be: fan-out is
   idempotent, so a notification that is still queued and the re-published one fan the event out
   once, and whichever arrives second is acknowledged as a duplicate. Skip this step when fan-out
   is not enabled in the deployment. With every backend stopped (step 3 with `--no-start` leaves
   only PostgreSQL and RabbitMQ running), run in `psql_app`:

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

5. **Start the stack** (only after `--no-start`): `deploy/bin/deploy.sh`. Expected: the line
   `deploy: deployed <image> ...` after the smoke (readiness 200 behind Caddy). Flyway applies only
   missing forward migrations, and the outbox publishes every unpublished row again, including the
   rows of step 4 (consumers deduplicate, delivery is at-least-once). The script already brought
   PostgreSQL back under the deployment with WAL archiving on, set the passwords of the
   application role and the superuser from the current secret files, and ran
   `scripts/backup/pgbackrest.sh check` and `backup full`: the restore started a new timeline, and
   the WAL written between promotion and that switch (archiving was off) and possibly its
   `.history` file are not in the repository, so the new full backup is the first recoverable point
   of the new timeline. Note that window in the incident record.

6. **Keep the old data directory** until the maintainer confirms the restore. The volume named in
   the PASS line (`<volume>-pre-restore-<UTC>`, label `com.hookrelay.restore.role=kept`) holds the
   data directory exactly as it was before step 3. It takes as much space as the database; once
   the maintainer has confirmed the restore in the incident record, remove it:
   `docker volume rm hookrelay-prod_postgres_data-pre-restore-20261212T101500Z` (DANGEROUS: deletes
   the only copy of the pre-restore state).

## Verification

- The script's last line is `restore-host: PASS (...)` with exit status `0`, and its report says
  `"status": "PASS"`, `"repository_verified": true`, the `backup_label` and
  `backup_manifest_sha256` (record both in the incident record), and, with `--expected`,
  `"comparison": "exact"`; after a start also `"app_readiness_http_status": 200` and
  `"flyway_validated": true`.
- `flyway_schema_history` shows the expected latest version, and the backend's readiness is 200
  (`deploy.sh`'s smoke passed).
- `max(created_at)` of `events` matches the restore point.
- Once the backend has published the rows of step 4 again and fanned them out, the query of
  step 4a returns no row. A row that stays was published but not fanned out; follow
  [broker-dlq-growth.md](broker-dlq-growth.md).

## Rollback

The restore changes neither the repository's earlier backups nor the kept volume. If the restored
data is worse than expected:

- Restore again to another target with the same script; it keeps the then-current data directory
  in one more `-pre-restore-` volume. Recovery follows the newest timeline, so a point on the
  timeline before the first restore needs `--target-timeline <n>` (the timelines are in
  `scripts/backup/pgbackrest.sh info`; see [backup-restore.md](../operations/backup-restore.md#real-restore-on-the-host)).
- Putting the kept data directory itself back into service (it is the damaged state) is a
  maintainer decision; escalate.

## Escalation

Every restore is escalated to the HookRelay maintainer before step 3. Paging and contacts: [incident-response.md](incident-response.md#alert-routing-and-paging).
