# Authentication failure spike

First-response runbook for many requests answered 401 (remediation step R6.3 stub; R8.6 completes
the procedure).

## Trigger

- `HookRelayAuthFailureSpike`: more than 5 requests per second answered 401 (`unauthenticated`)
  for 10 minutes.

## Severity

Warning. Usually a client still using a revoked or rotated key; it can also be key guessing.
Admission is default-deny, keys are stored as hashes only, and authentication failures cost one
indexed lookup.

## Diagnosis

```promql
sum by (outcome) (rate(hookrelay_auth_requests_total[5m]))
sum by (status) (rate(http_server_requests_seconds_count{status=~"401|429"}[5m]))
```

Recently revoked keys whose clients may still send them, and keys in use:

```sql
SELECT project_id, key_prefix, revoked_at, last_used_at FROM api_keys WHERE revoked_at > now() - interval '7 days' ORDER BY revoked_at DESC LIMIT 20;
SELECT project_id, count(*) AS active_keys, max(last_used_at) AS last_used FROM api_keys WHERE revoked_at IS NULL GROUP BY project_id ORDER BY last_used DESC NULLS LAST LIMIT 20;
```

The source of the requests is visible at the edge (Caddy or the load balancer, R8.3), not in the
application logs, which never log keys:

```shell
docker compose logs --since 15m backend | grep -c "401"
```

## Actions

1. A known client with an old key: contact the owning project; it updates the key.
2. Guessing from a few sources: block them at the edge (WAF, CDN or Caddy rate limits, ruling
   X-19). Do not weaken admission or add exemptions.
3. A key that leaked: follow [api-key-compromise.md](api-key-compromise.md).

Procedure completed by R8.6.

## Verification

- `sum(rate(hookrelay_auth_requests_total{outcome="unauthenticated"}[5m]))` falls under 5 and the
  alert resolves.

## Rollback

Remove an edge block once the source has stopped. Procedure completed by R8.6.

## Escalation

Escalate to the HookRelay maintainer and treat it as a security incident
([incident-response.md](incident-response.md)) when the failures come from many sources or are
followed by successful authentications from unknown clients. The paging route is defined by R8.6.
