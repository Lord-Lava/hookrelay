# Worker saturation

First-response runbook for a delivery worker pool that is full or slowed down by receivers
(remediation step R6.3 stub; R8.6 completes the procedure).

## Trigger

- `HookRelayWorkerSaturated`: more than 90 % of the delivery worker threads busy for 10 minutes.
- `HookRelayWorkerRejection`: the worker pool refused a claim (`WORKER_SATURATED`), an invariant
  breach because the dispatcher reserves workers before claiming (decision D-01).
- `HookRelayAttemptLatencyP95High`: attempt p95 above 5 s for 15 minutes.

## Severity

Warning for saturation and latency (dispatch slows and lag follows); critical for a rejection,
which should be impossible and indicates a defect.

## Diagnosis

```promql
executor_active_threads{name="delivery-worker"} / executor_pool_max_threads{name="delivery-worker"}
executor_queued_tasks{name="delivery-worker"}
histogram_quantile(0.95, sum by (le) (rate(hookrelay_delivery_attempt_duration_seconds_bucket[5m])))
topk(10, sum by (error_code) (rate(hookrelay_delivery_attempts_total{error_code!="none"}[5m])))
httpcomponents_httpclient_pool_total_connections{httpclient="webhook"}
httpcomponents_httpclient_pool_total_pending{httpclient="webhook"}
increase(hookrelay_dispatcher_rejections_total[1h])
```

`TIMEOUT` and `TOTAL_DEADLINE_EXCEEDED` error codes mean receivers answer slowly; a pending HTTP
pool means more concurrent attempts than connections.

Which endpoints hold the work (operator view; share only per project):

```sql
SELECT d.project_id, d.endpoint_id, count(*) FROM deliveries d WHERE d.status = 'IN_PROGRESS' GROUP BY d.project_id, d.endpoint_id ORDER BY count(*) DESC LIMIT 10;
SELECT a.error_code, count(*), avg(a.duration_ms) AS mean_ms FROM delivery_attempts a WHERE a.project_id = '22222222-2222-4222-8222-222222222222' AND a.delivery_id IN (SELECT d.id FROM deliveries d WHERE d.project_id = '22222222-2222-4222-8222-222222222222' AND d.status IN ('IN_PROGRESS', 'RETRY_SCHEDULED')) GROUP BY a.error_code;
```

```shell
docker compose logs --since 15m backend | grep -E "WORKER_SATURATED|Delivery attempt finished" | tail -20
```

## Actions

1. Slow receivers of one project: the per-project concurrency limit already isolates them
   (ADR-017); the owning project can disable its endpoint through
   `POST /v1/endpoints/{endpointId}/disable` with its own API key.
2. Fleet-wide saturation from real load: add an instance (R8.3 topology); a second engine adds
   dispatch capacity (R5.4b measurements).
3. `HookRelayWorkerRejection`: capture the logs of the instance, restart it, and escalate.

Procedure completed by R8.6 (tuning of `hookrelay.delivery.*` worker and transport limits).

## Verification

- The busy ratio falls under 0.9 and the p95 under 5 s; the alerts resolve.
- `increase(hookrelay_dispatcher_rejections_total[1h])` stays 0.

## Rollback

Remove the added instance once load has fallen; re-enable a disabled endpoint with
`POST /v1/endpoints/{endpointId}/enable`. Procedure completed by R8.6.

## Escalation

Escalate every `HookRelayWorkerRejection` to the HookRelay maintainer immediately (a defect), and
saturation that persists after scaling. The paging route is defined by R8.6.
