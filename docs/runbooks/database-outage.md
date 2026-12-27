# Database outage and connection-pool exhaustion

First-response runbook for a PostgreSQL that is lost, slow or out of connections (remediation steps R6.3 and R8.6). One runbook covers pool exhaustion and a lost database
because the symptoms overlap.

## Trigger

- `HookRelayDbPoolPending`: threads have waited for a pooled connection for 5 minutes.
- `HookRelayDbPoolTimeouts`: a connection request timed out (`DB_CONNECTION_TIMEOUT_MS`, default
  2,000 ms); the request was answered 503 with `Retry-After`.
- `HookRelayApiKeyUsageWriteFailing`: the sampled `api_keys.last_used_at` write has failed for
  15 minutes (the table is not writable; authentication still works).
- Symptoms: `HookRelayApi5xxRatio`; fan-out paused; and, when PostgreSQL itself does not answer,
  readiness (`/actuator/health/readiness` on port 9090) 503 with `db` `DOWN`.
- **Readiness stays 200 with an exhausted pool** (since v0.4.3, defect R9.2-GD3-GD1-POOL). It asks
  PostgreSQL on a session of its own, so it says whether the database answers, not whether this
  instance has a free connection. An exhausted pool therefore neither takes the instance out of
  rotation nor restarts it: the requests that find no connection get the backend's 503 with an
  `X-Request-Id`, the others are served, and only `HookRelayDbPoolTimeouts` (at once),
  `HookRelayDbPoolPending` (after 5 minutes) and `HookRelayApi5xxRatio` report it. Before v0.4.3
  readiness borrowed a pooled connection, so an exhausted pool also made Caddy answer 503 to every
  request.
- A database that hangs instead of refusing connections (a frozen host or container, a network
  partition): statements already in flight fail after the pgjdbc `socketTimeout`
  (`DB_SOCKET_TIMEOUT_SECONDS`, default 60 s) with `08006`, logged by HikariCP as `marked as broken
  because of SQLSTATE(08006)`; new connections then time out after `DB_CONNECTION_TIMEOUT_MS`.
  Each statement in flight waits up to the socket timeout, so a request can take a multiple of it:
  admission alone can take about twice (the sampled `last_used_at` write times out and is
  swallowed, then the rate-limit statement times out on another connection) before the 503
  (defect R9.1-D1). A request whose `COMMIT` reply was lost is answered 500, not 503: its outcome is
  unknown and the commit may have been applied.
- A database that stops or restarts (`docker compose stop postgres`, a host reboot, a crash and
  reset): PostgreSQL ends every session at once with `57P01` (`57P02` when it resets after a
  crashed process; `57P03` for a connection opened while it shuts down or starts up). A pooled
  connection that HikariCP hands out unchecked (one used within the last 500 ms) fails on its next
  statement, logged by HikariCP as `marked as broken because of SQLSTATE(57P01)`, and the request
  is answered 503 with `Retry-After`; new connections then time out after
  `DB_CONNECTION_TIMEOUT_MS` (503 too). Since v0.4.1; before it, those first requests after the
  stop were answered 500 (defect R9.2-GD2-DB-TRANSITION: four in the staging game day of
  2026-12-14). A request whose `COMMIT` was in flight when the session ended is still answered 500,
  for the reason above. Once readiness reports the database `DOWN` (within Caddy's 5 s health
  interval), the public edge stops routing to the backend and answers 503 itself. Since v0.4.1 that
  503 carries the same problem document as the backend's (`Database is temporarily unavailable`),
  `Retry-After: 2` and `Cache-Control: no-store`, but no `X-Request-Id`, and is logged only in
  Caddy's access log and its `edge-errors` logger (`no upstreams available`), not in the backend's
  (R9.2-D2); before v0.4.1 it was body-less, without `Retry-After`. A 503 that carries an
  `X-Request-Id` came from the backend itself. One without it only says that no backend is ready,
  whatever the cause (the same detail for a locked host, a backend that is starting, stopping or
  down, or a database outage): check the host and the backend first (`docker compose ... ps`,
  readiness on 9090; a locked host is [host-unlock.md](host-unlock.md)). Caddy's own 502 (the backend is not listening) and
  504 (no answer within 30 s) stay body-less: such a request may have been processed.

## Severity

Critical for timeouts or readiness 503: no event can be accepted, and every background loop fails.
Warning for pending threads or failing usage writes.

## Diagnosis

```promql
hikaricp_connections_active
hikaricp_connections_pending
hikaricp_connections_max
increase(hikaricp_connections_timeout_total[15m])
sum by (outcome) (rate(hookrelay_auth_requests_total[5m]))
increase(hookrelay_auth_last_used_write_failures_total[1h])
```

From inside the Compose network:

```shell
docker compose ps postgres
docker compose exec -T postgres pg_isready -U hookrelay -d hookrelay
docker compose exec -T postgres wget -q -O - http://backend:9090/actuator/health/readiness
docker compose logs --since 30m --tail 200 postgres
```

Readiness tells the two cases apart (since v0.4.3): 503 with `db` `DOWN` is a database that does not
answer; 200 while the timeout counter grows is an exhausted pool. Then find out what the connections
wait for.

**Slow commits** exhaust the pool without any long transaction. A commit holds its connection until
its WAL is on the disk, and a second writer of the same row waits for that commit with a connection of
its own. Look in PostgreSQL's log (statements and lock waits above 1 s are logged, without parameter
values):

```shell
docker compose logs --since 30m postgres | grep -E 'duration: [0-9.]+ ms .*COMMIT|still waiting for ShareLock|checkpoint (starting|complete)'
```

- `duration: ... COMMIT`: commits that took more than 1 s. Shorter ones are not logged, and they can
  exhaust the pool too when many run at once.
- `still waiting for ShareLock on transaction ...`: a session waits for another transaction to end,
  usually one whose commit is slow.
- `checkpoint starting` and `checkpoint complete` around those times: the checkpoint's writes compete
  with the WAL for the same disk. Its `write=`, `sync=` and `longest=` times say how slow the disk was.

A stalled CPU or VM leaves the same lines, so compare the host and the disk that holds Docker's data
root (the VM's data disk) for the same minutes: `cat /proc/pressure/io /proc/pressure/cpu` on the host
while it lasts, and in the Azure portal, Metrics of the VM, "Data Disk IOPS Consumed Percentage",
"Data Disk Bandwidth Consumed Percentage", "Data Disk Queue Depth" and "CPU Credits Remaining".
Near 100 % consumed or a growing queue is the disk; exhausted credits are the CPU.

Connections, long transactions and locks:

```sql
SELECT state, wait_event_type, count(*) FROM pg_stat_activity WHERE datname = 'hookrelay' GROUP BY state, wait_event_type ORDER BY count(*) DESC;
SELECT wait_event_type, wait_event, count(*) FROM pg_stat_activity WHERE datname = 'hookrelay' AND state = 'active' GROUP BY wait_event_type, wait_event ORDER BY count(*) DESC;
SELECT pid, now() - xact_start AS transaction_age, state, wait_event_type, left(query, 80) AS query FROM pg_stat_activity WHERE datname = 'hookrelay' AND xact_start IS NOT NULL ORDER BY xact_start LIMIT 10;
SELECT relation::regclass AS relation, mode, granted, count(*) FROM pg_locks WHERE relation IS NOT NULL GROUP BY relation, mode, granted ORDER BY count(*) DESC LIMIT 20;
SELECT setting AS max_connections FROM pg_settings WHERE name = 'max_connections';
```

`IO` `WalSync` or `LWLock` `WALWrite` in the second query is a commit that waits for the disk; `Lock`
`transactionid` is a session that waits for another one's commit.

## Actions

1. PostgreSQL down: start it (`docker compose up -d postgres`); the backend reconnects on its own,
   readiness returns to 200 and the fan-out consumer resumes. A hung PostgreSQL (`pg_isready`
   does not answer, `docker compose ps` shows it running or paused) is the same case, unless its log
   shows `automatic recovery in progress` or `redo in progress`: then it is replaying up to 4 GB of WAL
   after a crash, which can take minutes (since v0.4.3); wait, because a restart begins again. Otherwise
   make it answer again or restart it; the backend needs no restart, because no thread waits longer than
   the socket timeout. Do not set `DB_SOCKET_TIMEOUT_SECONDS=0`: it disables the bound
   (production refuses it, rule CFG-17).
   On a slow but alive database, a request whose client side gave up after the socket timeout
   leaves its server session running, with its locks and connection slot, until PostgreSQL notices
   the closed socket. Look for old `active` sessions of the application role in `pg_stat_activity`
   (query above); they end when their statement finishes or its own timeout fires. A role-level
   `statement_timeout` and `client_connection_check_interval` are the recorded follow-up
   (docs/PHASE_3_DELIVERY_ENGINE.md, "Database hang behaviour").
2. A long transaction or lock holder outside HookRelay (a manual session): end that session with
   `SELECT pg_cancel_backend(12345);` for the pid found above, then `pg_terminate_backend` if it does
   not stop. Never terminate HookRelay's own sessions blindly; restart the instance instead.
3. Pool exhausted by load: the budget is fixed by `DB_POOL_MAX_SIZE` (default 24) and validated at
   startup (docs/PHASE_3_DELIVERY_ENGINE.md section 8). Add an instance only if PostgreSQL's
   `max_connections` has room for another pool.
   With slow commits a larger pool covers only a short stall: the cause is the disk or the host. Wait
   for a checkpoint or a backup that is running to end, and escalate when the disk or VM is at its limit.
4. **Pool still at its maximum after the load has dropped** (`hikaricp_connections_active` equals
   `hikaricp_connections_max` for more than 5 minutes, while PostgreSQL answers and its log shows no
   slow commits): connections are not coming back, for example a leak or a stuck thread. Nothing restarts
   the backend for it and, since v0.4.3, nothing takes it out of rotation, so recreate it by hand, but
   first keep the evidence that this destroys.

   a. The sessions as PostgreSQL sees them: the first three queries of Diagnosis. `idle in
      transaction` sessions of the application that stay are held by the backend.

   b. A thread dump. The image is a JRE without `jcmd` and `jstack`; the JVM prints a dump to the
      container's log when it gets `SIGQUIT`, and keeps running. Run it twice, 10 seconds apart
      (`docker compose` stands for the deployment's Compose command, as above):

      ```shell
      since=$(date -u +%Y-%m-%dT%H:%M:%SZ)
      docker compose exec -T backend bash -c 'kill -QUIT 1'; sleep 10
      docker compose exec -T backend bash -c 'kill -QUIT 1'; sleep 2
      (umask 077; docker compose logs --no-log-prefix --since "$since" backend > /var/lib/hookrelay/threads-$(date -u +%Y%m%dT%H%M%SZ).log)
      grep -c 'Full thread dump' /var/lib/hookrelay/threads-*.log
      ```

      Expected: `2` for the new file. It holds thread names and stacks and the log lines of those
      seconds, no payload and no secret. Threads in `HikariPool.getConnection` wait for a connection;
      the ones to find are those that stay in the same `com.hookrelay` or `org.postgresql` frame in
      both dumps.

   c. Recreate the backend: `deploy/bin/deploy.sh --recreate-backend`. Work in flight is safe: expired
      leases are recovered and unpublished outbox rows are published again.

   d. Attach the queries' output and the file to the incident, and escalate: a pool that does not drain
      is a defect.
5. Disk full on the database: follow [disk-full.md](disk-full.md).

## Verification

- `hikaricp_connections_pending` is 0, the timeout counter stops increasing and the alerts resolve.
- Readiness answers 200 and `hookrelay_events_ingested_total{outcome="created"}` increases. Readiness
  alone proves only that PostgreSQL answers (since v0.4.3).

## Rollback

Restarts need no rollback. A changed pool size is reverted by restoring the previous
`DB_POOL_MAX_SIZE` in the backend's environment and recreating the container
(`docker compose up -d --no-deps backend`; a restart keeps the old environment).
`docker-compose.yml` does not forward `DB_POOL_MAX_SIZE` yet (`.env.example`), so on the Compose
stack the variable is set in the backend service's `environment`.

## Escalation

Escalate to the HookRelay maintainer immediately when PostgreSQL does not start, when data
corruption is suspected, or when a restore may be needed. Paging and contacts: [incident-response.md](incident-response.md#alert-routing-and-paging).
