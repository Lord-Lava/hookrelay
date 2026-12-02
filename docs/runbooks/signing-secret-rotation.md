# Endpoint signing-secret rotation

Procedure runbook for rotating the webhook signing secret of an endpoint (remediation step R6.3
stub; R8.6 completes the procedure). Rotating the signing encryption key that protects all secrets
at rest is `signing-master-key-rotation.md`, added by R8.4.

## Trigger

- A project asks for a new secret, a secret may have leaked, or a secret is in the legacy URL-safe
  format (docs/receiving-webhooks.md section 4).
- Symptoms after a rotation: receivers reject signatures; attempts fail with `HTTP_4XX` (often 401
  or 403 from the receiver).

## Severity

Warning while receivers reject signatures (deliveries retry and dead-letter at the end of their
cycle); no alert of its own.

## Diagnosis

```promql
sum by (status_class, error_code) (increase(hookrelay_delivery_attempts_total{outcome!="SUCCEEDED"}[1h]))
sum by (reason) (increase(hookrelay_delivery_preflight_failures_total[1h]))
```

Secret formats and key versions in use, and the endpoint's audit trail:

```sql
SELECT signing_secret_format, signing_secret_key_version, count(*) FROM endpoints WHERE deleted_at IS NULL GROUP BY signing_secret_format, signing_secret_key_version;
SELECT action, created_at FROM endpoint_audit_events WHERE project_id = '22222222-2222-4222-8222-222222222222' AND endpoint_id = '33333333-3333-4333-8333-333333333333' ORDER BY created_at DESC LIMIT 10;
```

## Actions

1. The owning project rotates with its own key:
   `POST /v1/endpoints/{endpointId}/rotate-secret`. The new secret is returned once and replaces the
   old one immediately; deliveries signed afterwards use it (docs/receiving-webhooks.md).
2. The receiver must be updated with the new secret at the same time; until it is, its deliveries
   fail and retry.
3. HookRelay operators never read or copy a secret; there is no API that returns an existing one.

Procedure completed by R8.6 (coordinated rotation with receivers).

## Verification

- Attempts of the endpoint succeed again (`outcome="SUCCEEDED"` in `hookrelay_delivery_attempts_total`).
- The audit trail shows the `SECRET_ROTATED` row.

## Rollback

A rotation cannot be undone; rotate again if the new secret was lost. Procedure completed by R8.6.

## Escalation

Escalate to the HookRelay maintainer when preflight failures with `SIGNING_UNAVAILABLE` appear
(the signing key or ciphertext cannot be read; see ADR-010), or when a leaked secret is suspected
([incident-response.md](incident-response.md)). The paging route is defined by R8.6.
