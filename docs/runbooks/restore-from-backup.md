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
grep '^HOOKRELAY_PG_VOLUME=' /opt/hookrelay/deploy/.env.prod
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
   `uname -n` and `HOOKRELAY_PG_VOLUME`, the volume of the current database
   ([deploy/README.md, Mandatory upgrade](../../deploy/README.md#mandatory-upgrade-hookrelay_pg_volume)),
   the loaded host firewall must be this checkout's (its chain `from_restore` filters the restore's
   network), and the host must be unlocked: after a boot render the secrets without starting the
   stack, with `ssh <host> 'sudo /opt/hookrelay/deploy/bin/unlock.sh --render-only' < <identity>`
   ([host-unlock.md](host-unlock.md)). A plain unlock would start the damaged database. Then:

   ```shell
   grep -c '^HOOKRELAY_HOST_NAME=' deploy/.env.prod; uname -n
   grep '^HOOKRELAY_PG_VOLUME=' deploy/.env.prod
   deploy/egress/load-egress-policy.sh --verify-loaded
   compose ps --status running --services
   docker volume ls --filter label=com.hookrelay.restore.created-by=restore-host.sh
   ```

   Expected: `1` and this host's name; `HOOKRELAY_PG_VOLUME=hookrelay-prod_postgres_data` (or the
   `-<UTC>` volume of an earlier restore); `load-egress-policy: the loaded table inet
   hookrelay_egress is .../hookrelay-egress.nft (...)` (otherwise `systemctl reload
   hookrelay-egress` first, [deploy/README.md, Upgrades](../../deploy/README.md#upgrades)); the
   running services; the volumes that earlier restores created. The script refuses (exit `3`,
   nothing stopped or changed) while a deployment, an unlock or a scheduled backup job runs, while
   the network `hookrelay-restore` of another restore or drill exists, and when the volume file
   system has no room for the restored copy next to the current one: the backup's size plus 10 %
   and 5 GiB ([disk-full.md](disk-full.md)).

3. **Run the restore.** With fan-out enabled in the deployment (`FANOUT_ENABLED=true`), add
   `--no-start`: step 4 must run before the backend starts, and the script refuses to start the
   stack itself while fan-out is on. Without fan-out leave it out, and the script also starts the
   stack (step 5 is then done).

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
   restore-host: plan: stop caddy frontend backend keycloak (in this order), then postgres; restore into the new volume hookrelay-prod_postgres_data-20261212T101500Z and verify it; then point HOOKRELAY_PG_VOLUME of /opt/hookrelay/deploy/.env.prod at it and keep hookrelay-prod_postgres_data untouched as the rollback copy
   restore-host: plan: start postgres with archiving on, archive the timeline history, pgbackrest check and a full backup; the rest stays stopped (--no-start)
   restore-host: type 'restore hr-beta' to continue: restore hr-beta
   restore-host: stopping caddy ... stopping keycloak
   restore-host: current WAL segment switched and archived
   restore-host: stopping postgres
   restore-host: restoring (latest) into hookrelay-prod_postgres_data-20261212T101500Z
   restore-host: restored backup set 20261212-013000F
   restore-host: recovery finished; the restored server is promoted
   restore-host: restored: flyway version 35, keycloak realm rows 1, 24 tables, 67 events
   restore-host: pgbackrest verify (repository checksums of backups and WAL)
   restore-host: backup.manifest of 20261212-013000F (as stored, encrypted): sha256 3245af3b...
   restore-host: timeline 2 is new to the repository
   restore-host: switching HOOKRELAY_PG_VOLUME in /opt/hookrelay/deploy/.env.prod from hookrelay-prod_postgres_data to hookrelay-prod_postgres_data-20261212T101500Z
   restore-host: switched; hookrelay-prod_postgres_data is kept untouched as the rollback copy
   restore-host: passwords of roles hookrelay and postgres set from the current secret files
   restore-host: timeline 2: 00000002.history archived and read back from the repository
   restore-host: pgbackrest check passed and PostgreSQL archives timeline 2; taking a full backup (the first recoverable point of the new timeline)
   restore-host: full backup taken
   restore-host: PASS (latest): backup set 20261212-013000F, timeline 2, rto_seconds=... (until the full backup), report /var/lib/hookrelay/restore-report-....json
   restore-host: the previous data directory is in volume hookrelay-prod_postgres_data, untouched: to go back, set HOOKRELAY_PG_VOLUME=hookrelay-prod_postgres_data and run deploy/bin/deploy.sh; remove it only after the maintainer confirms the restore
   ```

   The order of the stops is fixed: Caddy first (no client reaches the API), the dashboard, the
   backend (the writer drains its in-flight work), Keycloak (it uses the same cluster), then
   PostgreSQL after its last WAL segment is archived. RabbitMQ keeps running. The restore writes
   only into the new volume: until the switch of `HOOKRELAY_PG_VOLUME` nothing of the deployment
   has changed except that services are stopped. On a failure the script exits `1`, prints the
   last lines of the failing step's log and one line that says where the data is:
   `HOOKRELAY_PG_VOLUME still names ..., which is UNTOUCHED, and the new volume is removed` (start
   the old database again with `deploy/bin/deploy.sh`, or fix the cause and run the script again),
   or `HOOKRELAY_PG_VOLUME names the RESTORED volume ...; the previous volume ... is untouched`
   (fix the cause, finish the steps below, then continue with step 4). Never retry over a
   failed run by deleting volumes.

   **Finishing a run that failed after the switch.** Run what the script had not finished, in this
   order, from the step that failed on (the report's `problems` names it). The timeline history
   part is not optional: without it in the repository a later restore reuses this timeline's number,
   and its WAL collides with this timeline's in the repository.

   ```shell
   compose up --detach --wait --no-deps postgres          # archiving on (the deployment never sets HOOKRELAY_ARCHIVE)
   # the passwords of the current secret files (the restored cluster has those of its backup), statement logging off
   compose exec -T postgres psql --no-psqlrc -U postgres -d hookrelay -v ON_ERROR_STOP=1 \
     --set app_file=/run/secrets/spring.datasource.password --set superuser_file=/run/secrets/postgres-superuser-password <<'SQL'
   SET log_statement = 'none';
   SET log_min_error_statement = 'panic';
   SET log_min_duration_statement = -1;
   \set app_password `cat :'app_file'`
   ALTER ROLE hookrelay WITH PASSWORD :'app_password';
   \unset app_password
   \set superuser_password `cat :'superuser_file'`
   ALTER ROLE postgres WITH PASSWORD :'superuser_password';
   \unset superuser_password
   SQL
   # every timeline history file of pg_wal into the repository, then the new timeline's file read back
   compose exec -T postgres bash -c 'cd "$PGDATA/pg_wal" && for file in *.history; do [ -e "$file" ] || continue; pgbackrest --stanza=hookrelay archive-push "$PGDATA/pg_wal/$file" && echo "pushed $file"; done' </dev/null
   timeline=$(compose exec -T postgres psql --no-psqlrc -U postgres -d hookrelay -At -c 'SELECT timeline_id FROM pg_control_checkpoint()' </dev/null)
   compose exec -T postgres bash -c 'pgbackrest --stanza=hookrelay archive-get "$1" /tmp/history-check && cmp "$PGDATA/pg_wal/$1" /tmp/history-check && echo "read back $1"; status=$?; rm -f /tmp/history-check; exit $status' bash "$(printf '%08X.history' "$timeline")" </dev/null
   scripts/backup/pgbackrest.sh check </dev/null
   compose exec -T postgres psql --no-psqlrc -U postgres -d hookrelay -At -c 'SELECT last_archived_wal, last_failed_wal FROM pg_stat_archiver' </dev/null
   scripts/backup/pgbackrest.sh backup full </dev/null
   ```

   Expected: `pushed 0000000N.history` for each history file and `read back 0000000N.history` for
   the report's `timeline` N (as eight hexadecimal digits, `00000002` for 2); `pgbackrest.sh check`
   prints nothing and exits `0`; `last_archived_wal` starts with the same eight digits (a segment of
   the new timeline, archived by this cluster) and `last_failed_wal` is empty. Anything else, in
   particular an archive-push that reports a file "already exists in the repo1 archive with a
   different checksum", means another history used this timeline number: stop and escalate. Then
   continue with step 4.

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
   application role and the superuser from the current secret files, archived the new timeline's
   history file (`0000000N.history`: the promotion happened with archiving off, so PostgreSQL did
   not queue it) and read it back from the repository, ran `scripts/backup/pgbackrest.sh check`,
   waited until PostgreSQL itself archives the new timeline, and took `backup full`. WAL segments
   that the verifying server completed with archiving off are not in the repository, so treat the
   new full backup as the first recoverable point of the new timeline. Note that window, and with
   `--no-start` the time of the backend's readiness after `deploy.sh` (the report's `rto_seconds`
   ends at the full backup), in the incident record.

6. **Keep the previous volume** until the maintainer confirms the restore. The volume named in
   the last line (the report's `previous_volume`, for example `hookrelay-prod_postgres_data`) holds
   the data directory exactly as it was before step 3; `HOOKRELAY_PG_VOLUME` no longer names it. It
   takes as much space as the database; once the maintainer has confirmed the restore in the
   incident record, check that the deployment does not use it and remove it:

   ```shell
   grep '^HOOKRELAY_PG_VOLUME=' deploy/.env.prod       # names the restored volume, not this one
   docker volume rm hookrelay-prod_postgres_data       # DANGEROUS: deletes the only copy of the pre-restore state
   ```

## Verification

- The script's PASS line `restore-host: PASS (...)` with exit status `0`, and its report says
  `"status": "PASS"`, `"repository_verified": true`, `"history_archived": true`, the new
  `timeline`, the `backup_label` and `backup_manifest_sha256` (record both in the incident
  record), `volume` (the restored volume, which `HOOKRELAY_PG_VOLUME` now names) and
  `previous_volume`, and, with `--expected`, `"comparison": "exact"`; after a start also
  `"app_readiness_http_status": 200` and `"flyway_validated": true`.
- `flyway_schema_history` shows the expected latest version, and the backend's readiness is 200
  (`deploy.sh`'s smoke passed).
- `max(created_at)` of `events` matches the restore point.
- Once the backend has published the rows of step 4 again and fanned them out, the query of
  step 4a returns no row. A row that stays was published but not fanned out; follow
  [broker-dlq-growth.md](broker-dlq-growth.md).

## Rollback

The restore changes neither the repository's earlier backups nor the previous volume. If the
restored data is worse than expected:

- Restore again to another target with the same script; it restores into one more new volume and
  keeps the then-current one. Recovery follows the newest timeline, so a point on the timeline
  before the first restore needs `--target-timeline <n>` (the reports' `timeline` and the
  repository's history files; see [backup-restore.md](../operations/backup-restore.md#real-restore-on-the-host)).
- Putting the previous volume back into service (it is the damaged state) is a maintainer
  decision; escalate. It is the reverse switch, with the stack stopped:
  `compose stop caddy frontend backend keycloak postgres`, set `HOOKRELAY_PG_VOLUME` in
  `deploy/.env.prod` back to the previous volume, `deploy/bin/deploy.sh`, then
  `scripts/backup/pgbackrest.sh backup full`. That cluster is on the timeline before the restore,
  so every later restore needs `--target-timeline current`; `restore-drill.sh` cannot select a
  timeline yet, so its repository drills may follow the abandoned restore's timeline until the
  next restore (record it in the incident).

## Escalation

Every restore is escalated to the HookRelay maintainer before step 3. Paging and contacts: [incident-response.md](incident-response.md#alert-routing-and-paging).
