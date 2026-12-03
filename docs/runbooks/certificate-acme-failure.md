# Certificate and ACME failure

Procedure runbook for TLS certificate problems (remediation step R6.3 stub; R8.6 completes the
procedure once R8.3 adds the Caddy edge with automatic ACME certificates).

## Trigger

- The public endpoint's certificate is close to expiry or was not renewed (ACME errors at the edge).
- Clients report TLS errors when they send events.
- Outbound: many attempts fail with `TLS_FAILURE` (a receiver's certificate, or TLS interception
  on HookRelay's egress path).

## Severity

Critical when the public certificate has expired (clients cannot send events); warning when it
expires within 14 days or when outbound TLS failures concentrate on HookRelay's side.

## Diagnosis

Expiry and issuer of the public certificate (replace the example host with the deployment's API
host):

```shell
echo | openssl s_client -connect api.hookrelay.example:443 -servername api.hookrelay.example 2>/dev/null | openssl x509 -noout -subject -issuer -enddate
```

Outbound TLS failures by status class (one receiver, or all of them):

```promql
sum(increase(hookrelay_delivery_attempts_total{error_code="TLS_FAILURE"}[1h]))
sum(increase(hookrelay_delivery_attempts_total[1h]))
```

```sql
SELECT project_id, endpoint_id, count(*) FROM deliveries WHERE last_error_code = 'TLS_FAILURE' AND updated_at > now() - interval '1 day' GROUP BY project_id, endpoint_id ORDER BY count(*) DESC LIMIT 10;
```

## Actions

1. Public certificate: check the edge's ACME logs (R8.3) for rate limits, DNS or port-80/443
   reachability problems, fix the cause, and let the edge retry.
2. Outbound `TLS_FAILURE` from one receiver: the receiver's certificate is invalid; the owning
   project fixes it. HookRelay never disables certificate verification.
3. Outbound failures for every receiver: inspect the egress path for TLS interception or a broken
   trust store in the image.

Procedure completed by R8.6.

## Verification

- `openssl` shows a new `notAfter` date; clients connect again.
- The `TLS_FAILURE` share of attempts returns to its usual level.

## Rollback

Nothing to roll back for a renewal. Procedure completed by R8.6.

## Escalation

Escalate to the HookRelay maintainer when the public certificate expires within 3 days without a
successful renewal. The paging route is defined by R8.6.
