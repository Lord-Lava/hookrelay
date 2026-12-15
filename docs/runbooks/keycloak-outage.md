# Keycloak outage

Incident runbook for the dashboard identity provider (step A.1 of [AUTH_PLAN.md](../AUTH_PLAN.md),
[ADR-028](../architecture.md#adr-028-dashboard-identity--keycloak-authenticates-hookrelay-authorizes)):
Keycloak down, unhealthy, unreachable through Caddy, or its database lost. Planned procedures
(administrator, rotations, upgrades) are in [keycloak-operations.md](keycloak-operations.md).

Keycloak and the machine API have no start-up dependency in either direction: with Keycloak down,
`POST /v1/events` and every API-key request keep working (the live smoke of
`scripts/verify-compose-prod.py` proves it with Keycloak stopped). What stops is sign-in at the
sign-in host, every token refresh, and therefore console use (step A.2) within one access-token
lifetime (5 minutes): the backend keeps validating unexpired tokens against its cached key set for
at most `hookrelay.console.oidc.jwks-outage-tolerance` (1 hour), and refuses a token signed with a
key it has not cached. Such a token starts (or joins) one refetch of the key set that runs off the
request thread, and waits for it at most `hookrelay.console.oidc.jwks-unknown-kid-wait` (100 ms):
while Keycloak is slow, a flood of unknown-`kid` tokens holds each request thread, which the
machine API shares, for about 100 ms instead of the 2-second JWKS timeout (finding R9.1-D3), and is
answered with the console's ordinary 401. The refetch carries on within the JWKS timeouts, so a key
Keycloak rotated in during a slowdown validates once it completes; until then a token of the new
key is refused, and the dashboard ends that session (the user signs in again; accepted by the
maintainer on 2026-12-11). `hookrelay_console_jwks_unknown_kid_wait_expiries_total` counts the
requests refused this way: it grows while Keycloak answers more slowly than the wait, where
`hookrelay_console_jwks_fetch_failures_total` grows when a fetch fails (Keycloak unreachable, or
slower than the 2-second timeouts). The first fetch
after a backend start and the refetch after the 5-minute cache still run on a request thread,
bounded by the JWKS timeouts. A restart on the same database is safe: the realm's signing keys and
the user sessions live in database `keycloak`, so tokens and refresh tokens issued before the
restart stay valid (`ConsoleKeycloakE2ETest`, step A.9).

What a signed-in dashboard user sees (amended 2026-12-15, game day S-A1, defect
R9.2-GD2-CONSOLE-REFRESH): pages keep answering while the session's access token is valid (at most
5 minutes). Once it has expired and the dashboard's refresh fails (Keycloak unreachable, slower than
the 4-second refresh deadline, or answering 5xx), a page redirects (307 for a page load, 303 after
a form or Server Action) to `/auth/sign-in-unavailable`, which answers 503 with `Retry-After: 10`, "Sign-in is temporarily
unavailable" and a "Try again" link; the dashboard keeps the session and tries no new refresh for
10 seconds, so pages answer at once in the meantime. After Keycloak is back, "Try again" (or any
page) refreshes the kept session without a new sign-in. No dashboard page answers 5xx for this; the
503 is the sign-in route's, like the callback's 502 "Sign-in is unavailable" for a new sign-in, and
the event data that "Show all" loads answers 503 with `Retry-After` too. The first request after
each 10-second pause waits for the refresh deadline: at most 4 seconds, plus at most another 4 for
Keycloak's key set in the rare case that the token endpoint answered and the key set was not yet
fetched for refreshes (once per dashboard process, and after a key rotation). A refresh that Keycloak
completes after the deadline has rotated the refresh token: that session ends at its next refresh
and the user signs in again (through the SSO session, usually without a password). The invitation
page does not redirect: it shows its sign-in step, so it keeps removing the invitation token from
the address bar.

## Trigger

- `deploy/bin/deploy.sh` fails in `smoke_keycloak` (discovery not 200, or not the expected issuer).
- `https://<sign-in host>/realms/hookrelay/...` answers 502 or 503, or times out.
- The `keycloak` container is `unhealthy`, restarting or exited. Its health check is the readiness
  of the management port, which includes Keycloak's database check: three failed checks, at most 54
  seconds after Keycloak loses its database, make the container `unhealthy` (amended 2026-12-15, game
  day S-A2, defect R9.2-GD2-IDENTITY-READINESS: with 20 retries it took over 5 minutes). Discovery
  can keep answering 200 from Keycloak's caches while sign-in fails, so discovery is no readiness
  signal.
- The dashboard logs `"outcome":"sign_in_unavailable"` lines (answers of the sign-in unavailable
  page and of the event data route) and `"outcome":"refresh_failed"` lines (refresh attempts that
  found Keycloak unavailable), and its `bff_stats` lines count `refreshFailures`.
- Users report that sign-in, registration or password reset fails.
- `HookRelayConsoleJwksFetchFailing` (step A.9): for 10 minutes every 10-minute window has held a
  failed request of the backend for the realm's signing keys
  (`hookrelay_console_jwks_fetch_failures_total`); Keycloak is down or unreachable from the
  backend on the `edge` network. It needs console traffic: without console requests the backend
  fetches no keys, so a Keycloak outage at night shows only in the container state below.
- `HookRelayConsoleAuthFailureSpike` together with the alert above: console requests are refused
  because their keys cannot be fetched ([auth-failure-spike.md](auth-failure-spike.md)).
- Keycloak's own metrics are not scraped (a follow-up of step A.1 that needs its own firewall rule).

## Severity

`warning` while only sign-in and the console are unavailable (the severity of
`HookRelayConsoleJwksFetchFailing`): no event is lost and no delivery stops. `critical` when database `keycloak` is lost or damaged (accounts, credential hashes and the
realm's signing keys), when the outage follows a suspected compromise
([secret-compromise.md](secret-compromise.md)), or once the dashboard is the customers' only way to
manage endpoints.

## Diagnosis

What the backend sees: failed key fetches in the alert's window, and the console's request outcomes
(`unauthenticated` rising with the failures means tokens with an uncached key, or the outage
tolerance of 1 hour has run out):

```promql
sum(increase(hookrelay_console_jwks_fetch_failures_total[10m]))
sum by (outcome) (rate(hookrelay_console_requests_total[5m]))
```

State of the three containers involved:

```shell
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml ps -a keycloak postgres caddy
```

Exit code, OOM kill and health of the Keycloak container:

```shell
docker inspect $(docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml ps -aq keycloak) | python3 -c 'import json, sys; s = json.load(sys.stdin)[0]["State"]; print(s["Status"], "oom", s["OOMKilled"], "exit", s["ExitCode"], s.get("Health", {}).get("Status"))'
```

Recent errors (start-up failures name the cause: database, configuration option, import file):

```shell
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml logs --since 30m keycloak | grep -E 'ERROR|FATAL|WARN' | tail -n 50
```

Readiness on the management port, from inside the container. While the database is unreachable
the request hangs (the container's check gives up after 3 seconds) and later answers
`503 Service Unavailable`; measured locally with Keycloak 26.8.2 on 2026-12-15: hanging for about 2 minutes after the database
network was detached, then 503, and 200 again about 2 minutes after it was reconnected, without a
restart (put `timeout 10` before `docker compose` while it hangs):

```shell
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml exec -T keycloak bash -c 'exec 3<>/dev/tcp/127.0.0.1/9000 && printf "GET /health/ready HTTP/1.0\r\n\r\n" >&3 && cat <&3'
```

The private listener from the host, and the public path through Caddy (replace the example host
with `HOOKRELAY_AUTH_HOST`):

```shell
curl -s -o /dev/null -w '%{http_code}\n' http://172.30.0.30:8080/realms/hookrelay/.well-known/openid-configuration
curl -s -o /dev/null -w '%{http_code}\n' https://auth.hookrelay.example/realms/hookrelay/.well-known/openid-configuration
```

The realm row and Keycloak's connections (the role is limited to 20):

```shell
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml exec -T postgres psql -U postgres -d keycloak -Atc "SELECT count(*) FROM realm WHERE name = 'hookrelay'"
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml exec -T postgres psql -U postgres -d postgres -Atc "SELECT count(*) FROM pg_stat_activity WHERE usename = 'keycloak'"
```

The dashboard's side (refresh attempts that found Keycloak unavailable, and the answers that said
sign-in is unavailable):

```shell
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml logs --since 30m frontend | grep -c '"outcome":"refresh_failed"'
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml logs --since 30m frontend | grep -c '"outcome":"sign_in_unavailable"'
```

Memory against the 1,024 MiB limit, and the firewall counters (growing `edge_denied` while Caddy
answers 502 points at the `from_edge` rule for `172.30.0.30:8080`; `data_denied` at the
`from_data` rule for `172.29.0.12` to PostgreSQL):

```shell
docker stats --no-stream $(docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml ps -q keycloak)
nft list counter inet hookrelay_egress edge_denied
nft list counter inet hookrelay_egress data_denied
```

## Actions

1. **PostgreSQL is down or refusing connections**: follow [database-outage.md](database-outage.md);
   Keycloak recovers by itself once the database is back (restart it if it exited).
2. **Keycloak exited, unhealthy or OOM-killed, database fine**: restart it and wait for `healthy`:
   `docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml restart keycloak`. A
   start-up error that names an option or the import file means the configuration changed: run
   `deploy/bin/deploy.sh --check`, then `deploy/bin/deploy.sh` (it re-renders the realm import file
   and recreates the container). An OOM kill is recorded in the incident; 1,000 scripted logins
   measured about 600 MiB under the 1,024 MiB limit (step A.1), so repeated kills need the
   maintainer (Escalation) rather than a larger limit on the spot.
3. **Keycloak healthy, Caddy answers 502**: the edge path is broken. Check that the host policy is
   loaded (`nft list table inet hookrelay_egress`) and has the `from_edge` rule for
   `172.30.0.30` port 8080; reload it with `deploy/egress/load-egress-policy.sh` and run
   `deploy/egress/verify-egress.sh`. Then check Caddy's log for the auth site.
4. **Connections at the limit of 20**: restart Keycloak; if it recurs, escalate (a pool or session
   leak, or abuse of the sign-in host: check Caddy's access log for one source).
5. **Realm `hookrelay` missing or database `keycloak` damaged**: stop Keycloak first, so a start
   with `--import-realm` does not create a fresh, empty realm that hides the loss:
   `docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml stop keycloak`.
   Then **Restore**, with the maintainer:
   - Point in time (the whole cluster, both databases): [restore-from-backup.md](restore-from-backup.md).
   - Database `keycloak` alone, from the latest logical dump (`keycloak-<UTC>.dump.age` in
     `/var/backups/hookrelay`, or the `logical/` prefix of the backup container). Keep the damaged
     database under another name, recreate an empty one with its role, and restore into it.

     First stage the backup age identity of [backup-restore.md](../operations/backup-restore.md)
     in tmpfs, from the workstation (substitute the path of your existing dump identity file, such
     as `hookrelay-backup.agekey` on earlier setups, without generating a new key for an existing
     dump). It is never stored on a disk of the host (ADR-025, step R8.4b):

     ```shell
     ssh hr-beta 'sudo install -d -m 0700 /run/hookrelay/restore && sudo sh -c "umask 077; cat > /run/hookrelay/restore/backup.agekey"' < hr-beta-dumps.age.key
     ```

     Then, as root on the host, check the dump and that the identity opens it before anything
     changes. Continue only after `dump verified`:

     ```shell
     dc() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml "$@"; }
     dump=/var/backups/hookrelay/keycloak-20261205T021500Z.dump.age
     identity=/run/hookrelay/restore/backup.agekey
     (cd /var/backups/hookrelay && sha256sum -c --ignore-missing hookrelay-20261205T021500Z.sha256) &&
       age -d -i "$identity" "$dump" >/dev/null && echo 'dump verified' || echo 'STOP: checksum or decryption failed; nothing changed'
     ```

     The restore runs in a subshell that stops at the first failing step (`|| exit 1` on each:
     `set -e` would be ignored inside a subshell that is part of an `&&` list; `pipefail` makes a
     failing `age` in the pipe count). Keycloak is started only when realm `hookrelay` is back:

     ```shell
     # DANGEROUS: mutates state
     ( set -o pipefail
       dc exec -T postgres psql -v ON_ERROR_STOP=1 -U postgres -d postgres -c 'ALTER DATABASE keycloak RENAME TO keycloak_damaged_20261205' || exit 1
       deploy/postgres/bin/ensure-keycloak-database.sh || exit 1
       age -d -i "$identity" "$dump" |
         dc exec -T postgres pg_restore --no-owner --no-acl --role=keycloak --exit-on-error -U postgres -d keycloak || exit 1
       test "$(dc exec -T postgres psql -U postgres -d keycloak -Atc "SELECT count(*) FROM realm WHERE name = 'hookrelay'")" = 1 || exit 1
     ) && dc start keycloak && echo 'restored; Keycloak started' ||
       echo 'STOP: the restore or the start failed (above); Keycloak stays stopped (Rollback)'
     ```

     On `STOP` leave Keycloak stopped and follow Rollback, which puts `keycloak_damaged_20261205`
     back; never start it against a partly restored or empty database, which `--import-realm`
     would turn into a fresh, empty realm. The file names are examples: use the newest dump and
     its checksum file. Delete the identity afterwards, on success or not:
     `sudo rm -rf /run/hookrelay/restore`. Changes since the dump (new
     accounts, password changes) are lost, and accounts deleted since the dump come back in
     Keycloak; sessions end, so users sign in again. Run the
     [identity reconciliation](../operations/backup-restore.md#identity-reconciliation-after-a-logical-restore)
     once Keycloak runs. The nightly drill (`scripts/backup/drill-ci.sh --keycloak-image`)
     exercises the same restore.
6. After any restore, run `deploy/keycloak/bin/configure-realm.sh` with a temporary administrator
   ([keycloak-operations.md](keycloak-operations.md#bootstrap-administrator)), so the client secrets
   match the secrets directory.

## Verification

- `ps` shows `keycloak` `healthy`; the readiness request answers `HTTP/1.1 200`.
- Discovery answers 200 on the private listener and through Caddy, with issuer
  `https://<sign-in host>/realms/hookrelay`; `deploy/bin/deploy.sh` passes its smoke.
- The Keycloak log shows `Realm 'hookrelay' already exists. Import skipped` on the last start.
- A test account signs in at the sign-in host.
- A dashboard session that saw "Sign-in is temporarily unavailable" opens its page again with
  "Try again", without a password prompt; the dashboard's log has `refresh_ok` lines again.
- `sum(increase(hookrelay_console_jwks_fetch_failures_total[10m]))` returns to 0 and
  `HookRelayConsoleJwksFetchFailing` resolves; the backend needs no restart (its key cache
  recovers on the next fetch).

## Rollback

- A restart needs none.
- A restore of database `keycloak` alone: stop Keycloak, rename the restored (or partly restored)
  database away, or drop it if the rename to `keycloak_damaged_20261205` was the only step that ran,
  and `keycloak_damaged_20261205` back to `keycloak`, start Keycloak. Drop the kept database only after
  the maintainer has signed off the restore.
- A point-in-time restore: [restore-from-backup.md](restore-from-backup.md#rollback).

## Escalation

Escalate to the HookRelay maintainer at once for a lost or damaged database `keycloak`, a suspected
compromise, repeated OOM kills or connection exhaustion, and when Keycloak stays down for 30 minutes
after the actions above. Paging and contacts:
[incident-response.md](incident-response.md#alert-routing-and-paging).
