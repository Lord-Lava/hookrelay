# Endpoint signing-secret rotation

Procedure runbook for rotating the webhook signing secret of an endpoint (remediation step R6.3
stub; R8.6 completes the procedure). Rotating the signing encryption key that protects all secrets
at rest is [signing-master-key-rotation.md](signing-master-key-rotation.md) (remediation step R8.4).

## Trigger

- A project asks for a new secret, a secret may have leaked, or a secret is in the legacy URL-safe
  format (docs/receiving-webhooks.md section 4).
- Symptoms after a rotation: receivers reject signatures; attempts fail with `HTTP_4XX` (often 401
  or 403 from the receiver).

## Severity

Warning while receivers reject signatures; no alert of its own. A 401 or 403 is a permanent
failure under the retry policy (of the HTTP statuses only 408, 429 and 5xx are retried): the
delivery is dead-lettered with `HTTP_4XX` after that one attempt and is not retried, so updating
the receiver later does not recover it. Those webhooks stay undelivered until they are replayed
(Actions, step 3).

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
2. The receiver must be updated with the new secret at the same time. Until it is, every delivery
   it rejects with 401 or 403 is dead-lettered at once (`HTTP_4XX`) and is not retried.
3. Once the receiver accepts the new secret (a new delivery succeeds, see Verification), find the
   deliveries it rejected and replay them. The dead-lettered deliveries of the endpoint whose last
   cycle got a 401 or 403 at or after the rotation, including attempts already in flight when the
   secret rotated (the IDs are not secrets; share them only with the owning project):

   ```sql
   SELECT d.id AS delivery_id, d.event_id, d.terminal_at FROM deliveries d WHERE d.project_id = '22222222-2222-4222-8222-222222222222' AND d.endpoint_id = '33333333-3333-4333-8333-333333333333' AND d.status = 'DEAD_LETTERED' AND d.last_error_code = 'HTTP_4XX' AND EXISTS (SELECT 1 FROM delivery_attempts a WHERE a.project_id = d.project_id AND a.delivery_id = d.id AND a.cycle_number = d.cycle_number AND a.http_status IN (401, 403) AND COALESCE(a.completed_at, a.started_at) >= (SELECT max(r.created_at) FROM endpoint_audit_events r WHERE r.project_id = d.project_id AND r.endpoint_id = d.endpoint_id AND r.action = 'SECRET_ROTATED')) ORDER BY d.terminal_at, d.id LIMIT 100;
   ```

   If the endpoint rotated more than once during the incident before affected deliveries were
   replayed (for example, rotating again in Rollback) or the receiver switched to the new secret
   before the rotation, `max(r.created_at)` only covers the latest rotation: replace the
   `(SELECT max(r.created_at) ...)` subquery with the earlier literal timestamp from the Diagnosis
   `endpoint_audit_events` query (`r.created_at` of the first affected `SECRET_ROTATED` row, or
   when the receiver switched). The owning project replays
   each delivery with its own key: `POST /v1/deliveries/{deliveryId}/replay` with an
   `Idempotency-Key` (README [Replay](../../README.md#replay), ADR-020). A replay
   starts a new audited cycle signed with the current secret; at most 10 replay requests per
   project per 60 seconds are admitted (`429` with `Retry-After` beyond), and an event older than
   30 days or a disabled endpoint returns `409`. Replaying before the receiver accepts the new
   secret only dead-letters the delivery again. The receiver deduplicates by `webhook-id`, which a
   replay keeps (docs/receiving-webhooks.md).
4. HookRelay operators never read or copy a secret; there is no API that returns an existing one.

Procedure completed by R8.6 (coordinated rotation with receivers).

## Verification

- Attempts of the endpoint succeed again (`outcome="SUCCEEDED"` in `hookrelay_delivery_attempts_total`).
- The query of Actions step 3 returns no row once every replay has been delivered (a delivered
  replay leaves the `DEAD_LETTERED` state).
- The audit trail shows the `SECRET_ROTATED` row.

## Rollback

A rotation cannot be undone; rotate again if the new secret was lost. Procedure completed by R8.6.

## Escalation

Escalate to the HookRelay maintainer when preflight failures with `SIGNING_UNAVAILABLE` appear
(the signing key or ciphertext cannot be read; see ADR-010), or when a leaked secret is suspected
([incident-response.md](incident-response.md)). The paging route is defined by R8.6.
