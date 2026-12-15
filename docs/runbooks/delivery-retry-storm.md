# Delivery retry storm

Procedure runbook for many deliveries retrying at the same time (remediation steps R6.3 and R8.6). No alert maps here directly; the symptoms come with the dispatch-lag and
worker alerts.

## Trigger

- Symptoms: `hookrelay_delivery_retries_total` rises sharply, `hookrelay_delivery_queued` grows,
  `HookRelayDispatchLagWarning` or `HookRelayWorkerSaturated` fire, often after a large receiver or
  a network path failed and recovered.

## Severity

Warning. Retries follow an explicit schedule with jitter (10 s to 10 h, ADR-018) and a
per-project start rate (ADR-017), so a storm delays other work but does not starve other projects
completely.

## Diagnosis

```promql
sum by (error_code) (rate(hookrelay_delivery_retries_total[5m]))
max(hookrelay_delivery_queued)
max(hookrelay_delivery_due)
sum by (outcome) (rate(hookrelay_delivery_attempts_total[5m]))
```

One failing endpoint can fall behind its own retry schedule without any alert: each endpoint has
one attempt in flight at a time, and its project starts at most
`hookrelay.delivery.dispatcher.rate-per-project-per-second` attempts per second on each instance
(20 by default; ADR-017, amendment of 2026-12-15). An endpoint that fails at more than about 5
events per second needs more than 20 attempts per second once its second and third retries are
due (10 events per second need up to 40), so its retries start later than the schedule says while
its queue grows. This is a capacity limit, not a fault; the endpoint's owner fixing or disabling
the endpoint ends it.

Which endpoints retry, and when their next attempts are due:

```sql
SELECT project_id, endpoint_id, count(*), min(next_attempt_at) AS next_due FROM deliveries WHERE status = 'RETRY_SCHEDULED' GROUP BY project_id, endpoint_id ORDER BY count(*) DESC LIMIT 10;
SELECT date_trunc('minute', next_attempt_at) AS due_minute, count(*) FROM deliveries WHERE status = 'RETRY_SCHEDULED' AND next_attempt_at < now() + interval '30 minutes' GROUP BY due_minute ORDER BY due_minute;
```

## Actions

1. One receiver is failing: the owning project disables the endpoint
   (`POST /v1/endpoints/{endpointId}/disable`); its queued deliveries then wait for horizon expiry
   (ADR-019) instead of consuming attempts.
2. A HookRelay-side outage caused the retries (DNS, egress, TLS interception): fix the egress path;
   the queue drains at the per-project start rate.
3. Never shorten backoff or reset `next_attempt_at` by updating `deliveries`.

## Verification

- `sum(rate(hookrelay_delivery_retries_total[5m]))` returns to its usual level and
  `max(hookrelay_delivery_queued)` falls.

## Rollback

Re-enable an endpoint with `POST /v1/endpoints/{endpointId}/enable`.

## Escalation

Escalate to the HookRelay maintainer when retries do not fall within an hour after the cause is
fixed. Paging and contacts: [incident-response.md](incident-response.md#alert-routing-and-paging).
