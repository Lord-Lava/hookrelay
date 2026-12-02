# Delivery dead-letter growth

First-response runbook for deliveries that end as `DEAD_LETTERED` (remediation step R6.3 stub;
R8.6 completes the procedure). These are the customer-visible delivery dead letters in PostgreSQL;
the broker's notification DLQ is [broker-dlq-growth.md](broker-dlq-growth.md).

## Trigger

- `HookRelayDeadLetterRatio`: over 30 minutes more than 20 % of the deliveries that reached a
  terminal status were dead-lettered, for 15 minutes.
- `HookRelayDeadLetterAge`: the oldest dead letter has been terminal for more than a day, for an
  hour.

## Severity

Warning for the ratio (customers miss webhooks); info for the age (a weekly review decides whether
to replay or accept old dead letters).

## Diagnosis

```promql
sum by (reason) (increase(hookrelay_delivery_terminal_total{status="DEAD_LETTERED"}[1h]))
sum by (status) (increase(hookrelay_delivery_terminal_total[1h]))
max(hookrelay_delivery_dead_lettered)
max(hookrelay_delivery_dead_lettered_oldest_age_seconds)
```

The dead letters by cause and by project (an endpoint that answers 4xx, a receiver that is down,
TLS failures, expired horizons):

```sql
SELECT last_error_code, count(*), min(terminal_at) AS oldest, max(terminal_at) AS newest FROM deliveries WHERE status = 'DEAD_LETTERED' GROUP BY last_error_code ORDER BY count(*) DESC;
SELECT project_id, endpoint_id, last_error_code, count(*) FROM deliveries WHERE status = 'DEAD_LETTERED' AND terminal_at > now() - interval '1 day' GROUP BY project_id, endpoint_id, last_error_code ORDER BY count(*) DESC LIMIT 10;
```

## Actions

1. One endpoint dominates: it is the customer's receiver (`HTTP_4XX`, `HTTP_5XX`, `TLS_FAILURE`,
   `DNS_FAILURE`). Tell the owning project; it fixes the receiver and replays through
   `POST /v1/deliveries/{deliveryId}/replay`, which is tenant-authorized, rate-limited and audited
   (ADR-020).
2. Many endpoints with `LEASE_EXPIRED` or `RETRY_HORIZON_EXPIRED`: a HookRelay-side problem; see
   [stuck-leases.md](stuck-leases.md) and [dispatcher-stalled.md](dispatcher-stalled.md).
3. `SSRF_REJECTED`: the destination resolves to a forbidden address class; this is the policy
   working and is not replayed until the endpoint URL changes.
4. Never reset dead letters with `UPDATE deliveries`; replay creates a new cycle and keeps the
   history.

Procedure completed by R8.6 (bulk replay limits and the weekly review).

## Verification

- The dead-letter share of `hookrelay_delivery_terminal_total` falls under 20 % and the ratio alert
  resolves.
- Replayed deliveries reach `DELIVERED` (`SELECT status, count(*) FROM deliveries GROUP BY status`).

## Rollback

A replay cannot be undone, but it only sends the original payload again; receivers deduplicate.
Procedure completed by R8.6.

## Escalation

Escalate to the HookRelay maintainer when dead letters with HookRelay-side codes (`LEASE_EXPIRED`,
`LEASE_BUDGET_EXHAUSTED`, `SIGNING_UNAVAILABLE`, `PREFLIGHT_FAILED`) appear across many projects.
The paging route is defined by R8.6.
