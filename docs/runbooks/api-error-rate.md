# API error rate

First-response runbook for server errors on the public API and a high error-log rate (remediation
step R6.3 stub; R8.6 completes the procedure).

## Trigger

- `HookRelayApi5xxRatio`: more than 5 % of API responses had a 5xx status for 5 minutes.
- `HookRelayErrorLogRate`: more than 0.5 ERROR log lines per second for 10 minutes.

## Severity

Critical for the 5xx ratio (clients' events are refused and retried on their side); warning for
the error-log rate.

## Diagnosis

```promql
sum by (status, uri) (rate(http_server_requests_seconds_count{status=~"5.."}[5m]))
sum by (exception) (rate(http_server_requests_seconds_count{status=~"5.."}[5m]))
sum by (outcome) (rate(hookrelay_auth_requests_total[5m]))
sum by (level) (rate(logback_events_total{level=~"error|warn"}[5m]))
increase(hikaricp_connections_timeout_total[15m])
```

A 503 with `Retry-After` from admission (`outcome="unavailable"`) is database unavailability
([database-outage.md](database-outage.md)); a 500 is a defect.

```shell
docker compose logs --since 15m backend | grep -E " ERROR |\"level\":\"ERROR\"" | tail -50
```

Every response carries `X-Request-Id`; a client's request ID finds its log lines. Search the ID
alone as a fixed string, so the same command matches the local pattern (`requestId=...`) and the
ECS JSON lines of every other profile (`"requestId":"..."`):

```shell
docker compose logs --since 1h backend | grep -F "057e94c9-253b-46c7-a533-9d1dfbff9f95"
```

```sql
SELECT count(*) FROM events WHERE created_at > now() - interval '15 minutes';
```

## Actions

1. 503 from the database path: follow [database-outage.md](database-outage.md).
2. 500 after a deployment: roll back as in
   [deploy-rollback-rollforward.md](deploy-rollback-rollforward.md).
3. An ERROR burst from one logger without 5xx: identify the component from the logger name and
   follow its runbook (outbox: [outbox-backlog.md](outbox-backlog.md), fan-out:
   [fanout-paused.md](fanout-paused.md)).

Procedure completed by R8.6.

## Verification

- The 5xx ratio is under 5 % and the ERROR rate under 0.5 per second; the alerts resolve.

## Rollback

See [deploy-rollback-rollforward.md](deploy-rollback-rollforward.md). Procedure completed by R8.6.

## Escalation

Escalate to the HookRelay maintainer when 500s persist for 15 minutes or follow a deployment. The
paging route is defined by R8.6.
