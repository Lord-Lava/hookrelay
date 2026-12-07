# Backend down

First-response runbook for a backend instance that Prometheus cannot scrape (remediation steps R6.3 and R8.6).

## Trigger

- `HookRelayTargetDown`: `up{job="hookrelay-backend"} == 0` for 2 minutes. Prometheus cannot reach
  the private management port (`backend:9090`) of an instance.
- Symptoms: the public API (port 8080) refuses connections or times out; Grafana panels of the
  instance go blank.
- On the beta host after a boot (a VM start, a reboot) the backend is down because the host is
  locked: `HookRelayHostLocked` inhibits this alert then, and [host-unlock.md](host-unlock.md) is the
  runbook (Docker refuses to start the backend while its secret files are missing).

## Severity

Critical. While every instance is down no event is accepted (clients get connection errors and
retry on their side) and no delivery is attempted. Accepted events are durable in PostgreSQL and
are published and delivered once an instance runs again.

## Diagnosis

Which targets are down and since when:

```promql
up{job="hookrelay-backend"}
changes(process_start_time_seconds{job="hookrelay-backend"}[1h])
```

Container state, restarts and the last log lines (an `ExitOnOutOfMemoryError` exit, a failed
Flyway migration or a failed connection-budget check stops the process at startup):

```shell
docker compose ps backend
docker compose ps --all --format json backend
docker inspect --format json $(docker compose ps --all --quiet backend)
docker compose logs --since 30m --tail 200 backend
docker compose exec -T postgres wget -q -O - http://backend:9090/actuator/health/liveness
```

A migration that failed at startup leaves a row with `success = false`:

```sql
SELECT version, description, success, installed_on FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 5;
```

## Actions

1. If the container exited, start it: `docker compose up -d backend`. If it restarts in a loop,
   read the first `ERROR` line of the logs before restarting again.
2. Out of memory (`"OOMKilled": true` in the inspect output, or `ExitOnOutOfMemoryError` in the logs): follow [jvm-resources.md](jvm-resources.md).
3. A failed migration: do not edit `flyway_schema_history` by hand; follow
   [deploy-rollback-rollforward.md](deploy-rollback-rollforward.md).
4. PostgreSQL unreachable at startup: follow [database-outage.md](database-outage.md).
5. The process runs but `/actuator/health/liveness` does not answer: restart it with
   `docker compose restart backend` and keep the logs of the old container first
   (`docker compose logs --no-color backend > backend-before-restart.log`).

6. A crash loop that began with a deployment: first check schema compatibility in
   [deploy-rollback-rollforward.md](deploy-rollback-rollforward.md#rollback-and-roll-forward-procedure)
   (never roll back a release labelled `no-rollback` or after format-2 writes exist):
   - If the deployment completed and was recorded in `deploy/.last-good`: roll back to
     `deploy/.last-good.previous` with `sudo deploy/bin/deploy.sh --rollback`.
   - If the deployment failed (health check, broker policies or smoke failed, so `deploy.sh` did not
     update `deploy/.last-good`): do **not** run `--rollback` (which skips `.last-good` and deploys
     `.last-good.previous`, an older release that may be incompatible with applied migrations).
     Instead, redeploy the release that was running before the failed attempt, as `deploy.sh` printed
     from `deploy/.last-good`:
     `sudo HOOKRELAY_IMAGE=$(cat deploy/.last-good) deploy/bin/deploy.sh`.

   The beta runs one backend instance, so a restart or redeploy is an ingestion outage for its
   duration; HookRelay accepts nothing meanwhile.

## Verification

- `up{job="hookrelay-backend"}` is 1 for every instance and `HookRelayTargetDown` resolves.
- `http://backend:9090/actuator/health/readiness` answers 200 from inside the Compose network.
- `hookrelay_events_ingested_total` increases again under client traffic.

## Rollback

A restart has nothing to roll back. If a new image caused the failure, roll back as described in
[deploy-rollback-rollforward.md](deploy-rollback-rollforward.md).

## Escalation

Escalate to the HookRelay maintainer (CODEOWNERS) when no instance is up after 15 minutes, when
the cause is a failed migration, or when the instance restarts more than three times in an hour.
Paging and contacts: [incident-response.md](incident-response.md#alert-routing-and-paging). Open an incident as described in
[incident-response.md](incident-response.md).
