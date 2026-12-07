# API key compromise

Procedure runbook for a leaked project API key (remediation steps R6.3 and R8.6; console revocation
since step A.5 of [AUTH_PLAN.md](../AUTH_PLAN.md)).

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
before the next underscore). Since step A.5 a key may have been created or revoked by a dashboard
user through the console: `created_by_user_id` and `revoked_by_user_id` name that user, and both
stay empty for a key an operator created or revoked with SQL:

```sql
SELECT id, project_id, name, key_prefix, created_at, last_used_at, revoked_at, created_by_user_id, revoked_by_user_id FROM api_keys WHERE key_prefix = 'verifybb';
SELECT k.id, k.key_prefix, cu.email AS created_by, ru.email AS revoked_by FROM api_keys k LEFT JOIN users cu ON cu.id = k.created_by_user_id LEFT JOIN users ru ON ru.id = k.revoked_by_user_id WHERE k.project_id = '22222222-2222-4222-8222-222222222222' ORDER BY k.created_at DESC LIMIT 20;
SELECT action, target_id, actor_user_id, details, created_at FROM organization_audit_events WHERE project_id = '22222222-2222-4222-8222-222222222222' AND action IN ('API_KEY_CREATED', 'API_KEY_REVOKED') ORDER BY created_at DESC LIMIT 20;
SELECT count(*), min(created_at), max(created_at) FROM events WHERE project_id = '22222222-2222-4222-8222-222222222222' AND created_at > now() - interval '1 day';
SELECT action, endpoint_id, created_at FROM endpoint_audit_events WHERE project_id = '22222222-2222-4222-8222-222222222222' AND created_at > now() - interval '7 days' ORDER BY created_at DESC LIMIT 20;
```

`last_used_at` is sampled (it is written at most once per sampling window), so it shows recent use,
not every request.

## Actions

1. Revoke the key at once. The next request with it is answered 401 (the per-request
   `revoked_at IS NULL` check, ADR-011).
   - **Through the console (first choice, step A.5).** An owner, admin or developer of the project's
     organization revokes it in the dashboard, which calls
     `DELETE /v1/console/projects/{projectId}/api-keys/{apiKeyId}`. The row records the revoking
     user in `revoked_by_user_id` and the organization's audit log gets an `API_KEY_REVOKED` row;
     revoking it again changes nothing.
   - **Break-glass with SQL**, when no member can act (the console is down or the dashboard not
     deployed): set `revoked_at` on exactly that key. `revoked_by_user_id` stays empty, which marks
     an operator revocation, and no audit row is written:

   ```sql
   UPDATE api_keys SET revoked_at = now() WHERE project_id = '22222222-2222-4222-8222-222222222222' AND key_prefix = 'verifybb' AND revoked_at IS NULL;
   ```

   The `local` profile re-seeds the development key on startup and clears its `revoked_at` and
   `revoked_by_user_id`, unless its organization is deactivated; that key is never used outside
   local development.
2. Issue a new key.
   - **Through the console (first choice).** A member with `API_KEY_MANAGE` creates it in the
     dashboard (`POST /v1/console/projects/{projectId}/api-keys`); the response shows the whole key
     once (`hr_live_<12 letters or digits>_<43 base64url characters>`) and HookRelay stores only its
     SHA-256. A project holds at most `hookrelay.console.api-keys.max-active-per-project` active keys
     (20 by default), so revoke the leaked key first.
   - **Break-glass with SQL.** The key has the form `hr_live_<prefix>_<secret>` (prefix 4 to 16
     alphanumeric characters, secret 16 or more characters of `A-Za-z0-9_-`) and only the SHA-256 of
     the whole key is stored. On the maintainer's workstation, never on a shared host:
     `key="hr_live_$(openssl rand -hex 4)_$(openssl rand -hex 24)"; printf '%s' "$key" | shasum -a 256`
     (keep `$key` out of shell history and logs). Insert the hash, not the key, and hand the key to
     the project once over a channel the project trusts:

   First check that the project's organization is active. The machine API checks only the key's
   own `revoked_at`, never `organizations.deactivated_at`, so a key inserted into a deactivated
   organization's project would be accepted while the console answers 404 for the organization.
   Never issue a key for a deactivated organization; its owner asks the operator to reactivate it
   first (`docs/identity-operations.md`).

   ```sql
   SELECT o.id, o.deactivated_at FROM projects p JOIN organizations o ON o.id = p.organization_id WHERE p.id = '22222222-2222-4222-8222-222222222222';
   ```

   `deactivated_at` must be empty. The insert repeats the check, so it inserts nothing (`INSERT 0 0`)
   for a deactivated organization:

   ```sql
   -- DANGEROUS: mutates state
   INSERT INTO api_keys (id, project_id, name, key_prefix, key_hash) SELECT '33333333-3333-4333-8333-333333333333', p.id, 'replacement key', 'a1b2c3d4', '0000000000000000000000000000000000000000000000000000000000000000' FROM projects p JOIN organizations o ON o.id = p.organization_id WHERE p.id = '22222222-2222-4222-8222-222222222222' AND o.deactivated_at IS NULL;
   ```

   Tell the project which key was revoked and when, and that requests with it were refused from
   that moment. A key inserted this way has no `created_by_user_id`; the console lists it with no
   creator.
3. Review the endpoint audit trail for endpoints the holder created or changed, and have the project
   disable or delete them.

## Verification

- A request with the revoked key answers 401, and `revoked_at` is set on the row (with
  `revoked_by_user_id` when it was revoked through the console).
- No further events arrive for the project from the old key's clients.

## Rollback

A revocation is not undone; issue a new key instead (step 2).

## Escalation

Every compromise is a security incident: escalate to the HookRelay maintainer and follow
[incident-response.md](incident-response.md). Paging and contacts: [incident-response.md](incident-response.md#alert-routing-and-paging).
