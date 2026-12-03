# API key compromise

Procedure runbook for a leaked project API key (remediation step R6.3 stub; R8.6 completes the
procedure; the API-key management API is later work, README [Status by capability](../../README.md#status-by-capability)).

## Trigger

- A project API key appeared in a repository, log, ticket or chat, or a project reports events it
  did not send.
- `HookRelayAuthFailureSpike` together with successful authentications from unknown clients.

## Severity

Critical: a key lets its holder send events as that project and manage its endpoints. Keys are
scoped to one project; other tenants are not exposed.

## Diagnosis

```promql
sum by (outcome) (rate(hookrelay_auth_requests_total[5m]))
sum by (outcome) (rate(hookrelay_events_ingested_total[5m]))
```

The key's use (keys are stored as SHA-256 hashes; the prefix is the part after `hr_live_` and
before the next underscore):

```sql
SELECT id, project_id, name, key_prefix, created_at, last_used_at, revoked_at FROM api_keys WHERE key_prefix = 'verifybb';
SELECT count(*), min(created_at), max(created_at) FROM events WHERE project_id = '22222222-2222-4222-8222-222222222222' AND created_at > now() - interval '1 day';
SELECT action, endpoint_id, created_at FROM endpoint_audit_events WHERE project_id = '22222222-2222-4222-8222-222222222222' AND created_at > now() - interval '7 days' ORDER BY created_at DESC LIMIT 20;
```

`last_used_at` is sampled (it is written at most once per sampling window), so it shows recent use,
not every request.

## Actions

1. Revoke the key at once. Until a management API exists, set `revoked_at` on exactly that key; the
   next request with it is answered 401:

   ```sql
   UPDATE api_keys SET revoked_at = now() WHERE project_id = '22222222-2222-4222-8222-222222222222' AND key_prefix = 'verifybb' AND revoked_at IS NULL;
   ```

   The `local` profile re-seeds the development key on startup and clears its `revoked_at`; that key
   is never used outside local development.
2. Issue a new key to the project through the operator procedure of R8.6, and tell the project.
3. Review the endpoint audit trail for endpoints the holder created or changed, and have the project
   disable or delete them.

Procedure completed by R8.6 (key issuance and customer communication).

## Verification

- A request with the revoked key answers 401, and `revoked_at` is set on the row.
- No further events arrive for the project from the old key's clients.

## Rollback

A revocation is not undone; issue a new key instead. Procedure completed by R8.6.

## Escalation

Every compromise is a security incident: escalate to the HookRelay maintainer and follow
[incident-response.md](incident-response.md). The paging route is defined by R8.6.
