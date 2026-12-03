# Stuck leases

First-response runbook for delivery leases that expire instead of finishing (remediation step R6.3
stub; R8.6 completes the procedure).

## Trigger

- `HookRelayLeaseExpiryStorm`: lease recovery returned more than 10 claimed deliveries in
  15 minutes.
- `HookRelayDeliveryResultFenced`: an attempt finished after its lease was lost
  (`hookrelay_delivery_fenced_total{operation="finish_attempt"}`); the receiver may get the
  webhook twice.

## Severity

Warning. HookRelay is at-least-once: a recovered lease is retried, so a webhook can arrive twice
and later than planned. Receivers deduplicate by the event and delivery identifiers.

## Diagnosis

```promql
sum(increase(hookrelay_delivery_leases_recovered_total[15m]))
sum by (operation) (increase(hookrelay_delivery_fenced_total[15m]))
sum(increase(hookrelay_delivery_lease_budget_exhausted_total[15m]))
changes(process_start_time_seconds{job="hookrelay-backend"}[1h])
histogram_quantile(0.99, sum by (le) (rate(hookrelay_delivery_attempt_duration_seconds_bucket[15m])))
```

Restarts (a crashed instance leaves its claims to lease recovery) or attempts near the total
deadline are the usual causes.

```sql
SELECT lease_owner, count(*), min(lease_expires_at) AS earliest_expiry FROM deliveries WHERE status = 'IN_PROGRESS' AND lease_expires_at < now() GROUP BY lease_owner;
SELECT lease_owner, count(*) FROM deliveries WHERE status = 'IN_PROGRESS' GROUP BY lease_owner ORDER BY count(*) DESC;
SELECT last_error_code, count(*) FROM deliveries WHERE status = 'DEAD_LETTERED' AND last_error_code = 'LEASE_EXPIRED' AND terminal_at > now() - interval '1 day' GROUP BY last_error_code;
```

```shell
docker compose logs --since 30m backend | grep -E "Attempt result rejected by fencing|Attempt start rejected" | tail -20
```

## Actions

1. An instance crashed or was killed: find out why ([backend-down.md](backend-down.md),
   [jvm-resources.md](jvm-resources.md)); its leases recover on their own after 60 s.
2. Attempts run close to the lease: slow receivers; follow
   [worker-saturation.md](worker-saturation.md).
3. Clock skew between hosts: check that every host and the database use NTP; the delivery engine
   uses the database clock for leases.
4. Never release or extend a lease by updating `deliveries` by hand; lease recovery is the only
   safe path.

Procedure completed by R8.6.

## Verification

- `sum(increase(hookrelay_delivery_leases_recovered_total[15m]))` is back under 10 and the fenced
  counter stops increasing.

## Rollback

The actions change no state. Procedure completed by R8.6.

## Escalation

Escalate to the HookRelay maintainer when fenced results continue without restarts or slow
receivers (possible duplicate sends from a defect), or when leases expire on every instance at once.
The paging route is defined by R8.6.
