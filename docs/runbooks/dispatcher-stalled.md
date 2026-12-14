# Dispatcher stalled

First-response runbook for due deliveries that are not dispatched (remediation steps R6.3 and R8.6).

## Trigger

- `HookRelayDispatchLagWarning`: the oldest due delivery of an enabled endpoint has waited more than
  60 s, for 5 minutes.
- `HookRelayDispatchLagCritical`: more than 300 s, for 5 minutes, except while the due backlog
  drains after a broker outage (game day R9.2-D5): fan-out then creates the outage's deliveries at
  once and dispatch works through them at the project start rate, which
  `HookRelayDispatchLagWarning` tickets. The exception needs more than 40 fewer due deliveries than
  2 minutes earlier, an oldest due delivery that became due after the broker's return (the last
  sample of a disconnection seen in two consecutive scrapes; a one-scrape blip does not count),
  and that return less than 30 minutes ago. A backlog that stops draining pages 7 minutes later; a
  delivery stuck before the broker came back pages as before; a drain still lagging 30 minutes
  after the return, or interrupted by a second disconnection, pages about 5 minutes later. An
  endpoint stuck after the return pages only once the rest has drained or the 30 minutes have
  passed: while `HookRelayDispatchLagWarning` fires after an outage, check that
  `max(hookrelay_delivery_due)` keeps falling.
- `HookRelaySchedulerLoopStalled`: a scheduled loop (`loop` label: `outbox`, `dispatch`,
  `lease_recovery`, `horizon_expiry`) has not finished a tick without failure for 120 s.
- `HookRelayMetricsSamplerFailing`: the delivery queue sampler has not succeeded for 300 s, so the
  queue gauges and the dispatch-lag alerts read stale values.

## Severity

Warning at 60 s of lag or a failing sampler; critical at 300 s or a stalled loop. Webhooks are
delayed; each delivery still expires only at its cycle deadline.

## Diagnosis

```promql
max(hookrelay_delivery_due_oldest_age_seconds)
max(hookrelay_delivery_due)
time() - hookrelay_scheduler_loop_last_success_seconds
sum by (loop) (rate(hookrelay_scheduler_loop_failures_total[5m]))
sum(rate(hookrelay_dispatcher_claimed_total[5m]))
time() - hookrelay_metrics_sampler_last_success_seconds
executor_active_threads{name="delivery-worker"}
```

Lag with workers idle points at the claim (database or a stalled loop); lag with every worker busy
points at [worker-saturation.md](worker-saturation.md).

The due backlog in PostgreSQL, as the claim sees it:

```sql
SELECT count(*), min(d.next_attempt_at) AS oldest_due FROM deliveries d JOIN endpoints e ON e.project_id = d.project_id AND e.id = d.endpoint_id WHERE d.status IN ('PENDING', 'RETRY_SCHEDULED') AND d.next_attempt_at <= now() AND e.enabled AND e.deleted_at IS NULL;
SELECT d.project_id, count(*) FROM deliveries d WHERE d.status IN ('PENDING', 'RETRY_SCHEDULED') AND d.next_attempt_at <= now() GROUP BY d.project_id ORDER BY count(*) DESC LIMIT 10;
SELECT status, count(*) FROM deliveries GROUP BY status ORDER BY status;
```

Is the dispatcher enabled on the instance (`docker-compose.yml` forwards the variable; an empty or
unset value means the default, `false`), and what do the loops log:

```shell
docker compose exec -T backend sh -c 'echo "DELIVERY_DISPATCHER_ENABLED=$DELIVERY_DISPATCHER_ENABLED"'
docker compose logs --since 30m backend | grep -E "DeliveryDispatcher|metrics-sampler|loop=" | tail -50
```

## Actions

1. A stalled loop on one instance: restart that instance (`docker compose restart backend`; the
   configuration is unchanged, so a restart suffices); claims of a dead instance are recovered
   after their 60 s lease.
2. Database slow or exhausted (`HookRelayDbPoolPending`): follow
   [database-outage.md](database-outage.md).
3. Lag concentrated on one project: it is limited by its own start rate (ADR-017); this is
   fairness working, not a stall. Record it for capacity planning.
4. To stop all dispatch deliberately, set `hookrelay.delivery.dispatcher.enabled=false`
   (`DELIVERY_DISPATCHER_ENABLED=false` in the deployment's `.env`) on every instance and recreate
   each backend: `docker compose up -d --no-deps backend`. `docker compose restart backend` keeps
   the old environment and dispatch would continue. Deliveries wait as `PENDING` or
   `RETRY_SCHEDULED`. Never change delivery rows by hand.

## Verification

- `max(hookrelay_delivery_due_oldest_age_seconds)` is under 60 s and the lag alerts resolve.
- `time() - hookrelay_scheduler_loop_last_success_seconds` is under 10 s for every loop.

## Rollback

Re-enable the dispatcher (`DELIVERY_DISPATCHER_ENABLED=true`; startup then requires
`SIGNING_ENCRYPTION_KEY`) and recreate the backend: `docker compose up -d --no-deps backend`. The
diagnosis command above prints the value the container really has.

## Escalation

Escalate to the HookRelay maintainer when the critical lag alert fires with idle workers and a
healthy database, or when a loop stalls again after a restart. Paging and contacts: [incident-response.md](incident-response.md#alert-routing-and-paging).
