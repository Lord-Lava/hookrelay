# Authentication failure spike

First-response runbook for many requests answered 401 (remediation steps R6.3 and R8.6).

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

**Console (dashboard) requests** have their own outcomes (`docs/observability.md`): `unauthenticated`
(401: no, a rejected or an expired token, or a user being deleted), `email_unverified`, `forbidden`,
`not_found` and, from step A.8, `rate_limited` (429 `console-rate-limited`: a user's request
window of `hookrelay.console.rate-limit.requests` per `window-seconds`, default 600 per 60 s, or a
limited action's quota, such as 20 invitation acceptances per user and hour):

```promql
sum by (outcome) (rate(hookrelay_console_requests_total[5m]))
```

Which users or subjects are at a limit now (identifiers only; no address or token is stored):

```sql
SELECT user_id, requests, window_end FROM console_request_limits WHERE window_end > now() ORDER BY requests DESC LIMIT 20;
SELECT action, subject_id, count, window_end FROM console_action_limits WHERE window_end > now() ORDER BY count DESC LIMIT 20;
```

Many `invitation-accept` windows at 20 with few accepted invitations is token guessing through the
dashboard (each failed guess is charged); one user at the request limit is usually a dashboard
loop or a script using a session.

## Actions

1. A known client with an old key: contact the owning project; it updates the key.
2. Guessing from a few sources: block them at the edge (WAF, CDN or Caddy rate limits, ruling
   X-19). Do not weaken admission or add exemptions.
3. A key that leaked: follow [api-key-compromise.md](api-key-compromise.md).
4. Console `rate_limited` from one user or subject: the limit is doing its job; find the cause
   (a dashboard bug, a script, guessing) before changing anything. Raise a limit only by
   configuration (`hookrelay.console.rate-limit.*`, [configuration](../configuration.md), a
   restart) when legitimate use needs it; never delete limiter rows to let a client through, and
   do not lower the limits below the approved values without a maintainer decision.

## Verification

- `sum(rate(hookrelay_auth_requests_total{outcome="unauthenticated"}[5m]))` falls under 5 and the
  alert resolves.
- For the console, `sum(rate(hookrelay_console_requests_total{outcome=~"unauthenticated|rate_limited"}[5m]))`
  returns to its usual level.

## Rollback

Remove an edge block once the source has stopped.

## Escalation

Escalate to the HookRelay maintainer and treat it as a security incident
([incident-response.md](incident-response.md)) when the failures come from many sources or are
followed by successful authentications from unknown clients. Paging and contacts: [incident-response.md](incident-response.md#alert-routing-and-paging).
