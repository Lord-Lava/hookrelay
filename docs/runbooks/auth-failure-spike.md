# Authentication failure spike

First-response runbook for many requests answered 401 (remediation steps R6.3 and R8.6).

## Trigger

- `HookRelayAuthFailureSpike`: more than 5 requests per second answered 401 (`unauthenticated`)
  for 10 minutes.
- `HookRelayConsoleAuthFailureSpike` (step A.9): for 15 minutes more than half of the console
  (dashboard) requests of each 5-minute window, with at least 50 in it, answered 401.

## Severity

Warning. Usually a client still using a revoked or rotated key; it can also be key guessing.
Admission is default-deny, keys are stored as hashes only, and authentication failures cost one
indexed lookup. For the console alert (also warning), usually the BFF sends expired tokens (a
refresh bug, or a clock problem) or the backend cannot fetch Keycloak's keys; it can also be token
replay or forgery, which signature, issuer, audience, `azp`, `typ` and lifetime checks refuse.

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
sum(increase(hookrelay_console_requests_total{outcome="unauthenticated"}[5m])) / sum(increase(hookrelay_console_requests_total{outcome=~"authenticated|unauthenticated|email_unverified|rate_limited"}[5m]))
sum(increase(hookrelay_console_jwks_fetch_failures_total[10m]))
```

The second line is the console alert's ratio. Its denominator (`authenticated`, `unauthenticated`,
`email_unverified` and `rate_limited`) counts each console request once (`forbidden` and
`not_found` are later decisions on an `authenticated` request and are left out), except a request
refused by an action quota, which counts under both `authenticated` and `rate_limited` (a
request-window 429 counts only under `rate_limited`); that can only lower the ratio. A non-zero
third line means the backend cannot fetch the realm's keys: follow
[keycloak-outage.md](keycloak-outage.md) first. The backend never logs a token; it logs each
rejection at INFO, throttled, with the exception class and the names of the failed checks
(issuer, audience, `azp`, `typ`, lifetime):

```shell
docker compose logs --since 15m backend | grep "Console bearer token rejected" | tail -n 5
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
4. Console `unauthenticated` (the console alert): with JWKS fetch failures, fix Keycloak
   ([keycloak-outage.md](keycloak-outage.md)); without them, check the dashboard's token refresh
   and the host clocks (`timedatectl` on the beta host; Keycloak and the backend share it), then
   look at the BFF's logs for one session or source repeating rejected tokens. Never widen the
   accepted issuer, audience or clock skew to let tokens through.
5. Console `rate_limited` from one user or subject: the limit is doing its job; find the cause
   (a dashboard bug, a script, guessing) before changing anything. Raise a limit only by
   configuration (`hookrelay.console.rate-limit.*`, [configuration](../configuration.md), a
   restart) when legitimate use needs it; never delete limiter rows to let a client through, and
   do not lower the limits below the approved values without a maintainer decision.

## Verification

- `sum(rate(hookrelay_auth_requests_total{outcome="unauthenticated"}[5m]))` falls under 5 and the
  alert resolves.
- For the console, `sum(rate(hookrelay_console_requests_total{outcome=~"unauthenticated|rate_limited"}[5m]))`
  returns to its usual level and `HookRelayConsoleAuthFailureSpike` resolves.

## Rollback

Remove an edge block once the source has stopped.

## Escalation

Escalate to the HookRelay maintainer and treat it as a security incident
([incident-response.md](incident-response.md)) when the failures come from many sources or are
followed by successful authentications from unknown clients. Paging and contacts: [incident-response.md](incident-response.md#alert-routing-and-paging).
