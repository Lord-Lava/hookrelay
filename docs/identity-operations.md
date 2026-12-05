# Identity operations: organizations, owners and the organization audit log

Operator procedures for the console's authorization data (steps A.3 and A.4 of
[AUTH_PLAN.md](AUTH_PLAN.md), [ADR-030](architecture.md#adr-030-organizations-memberships-roles-and-the-console-permission-model)
and [ADR-031](architecture.md#adr-031-human-actors-and-the-organization-audit-log)): assigning an
owner to an organization that has none, reactivating a deactivated organization, reading the
organization audit log, and revoking every open invitation of an organization in an incident. Keycloak procedures (users, email verification, client secrets) are in
[runbooks/keycloak-operations.md](runbooks/keycloak-operations.md).

Customers manage members themselves through the console API; these procedures are for the cases
the API cannot reach. Every one of them needs a support ticket or change record that names the
requester and how their identity and authority over the organization were confirmed, because an
owner can do everything in the organization (Section 6.2 of the plan).

## Conventions

The SQL runs in `psql` on the beta host as the schema owner, in `/opt/hookrelay`:

```shell
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml exec postgres psql -v ON_ERROR_STOP=1 -U hookrelay -d hookrelay
```

The values come from `psql` variables, set first with `\set` (the values below are examples), so
each statement runs as written. A lookup that finds no row, or more than one, is an error before
anything is written: with a script on standard input, `ON_ERROR_STOP=1` ends `psql` and the open
transaction rolls back; in an interactive session `psql` prints the error, leaves the variable that
`\gset` would have set as it was (the owner assignment unsets it first, so a later statement that
uses it fails instead of using an old value), and you type `ROLLBACK`. Run a procedure's statements
one at a time and read each result before the next one; end with `COMMIT` only when every result is
the one described, otherwise `ROLLBACK`. These procedures were run against a PostgreSQL 18.7
database migrated to V28 when step A.3 wrote them; the invitation procedure against one migrated
to V29 (step A.4).

Rules that hold for every procedure:

- Lock in the order of ADR-030: the user row first, then the organization row, then membership
  and invitation rows. Never hold the transaction open while waiting for a person; prepare the values first.
- Never update or delete `organization_audit_events` rows. The table's trigger refuses it; the
  only exception is the retention job, which sets `hookrelay.audit_purge` for its own transaction.
  Never set that setting by hand.
- Write audit rows only with an action and target type of `AuditAction` and `AuditTargetType`
  and only with the details keys of that action: the table's CHECK accepts any upper-case
  identifier, and the console shows owners and admins whatever the row holds.
- Never change memberships of an organization that has an owner: owners and admins do that
  through the console. The procedures below refuse it.

## Assigning an owner to an organization without one

Organizations created before step A.3 (by SQL, or by the `local` profile's development seed) have
no members: their API keys keep working, but nobody can open them in the console. An organization
deactivated after its last owner's account was deleted (step A.7) is in the same position and
needs an owner before it can be reactivated.

1. Confirm the requester's identity and authority out of band (the support ticket).
2. The requester signs in to the dashboard once, so that their user row exists (users are created
   on their first console request), and their email address is verified in Keycloak.
3. Find organizations without an owner, if the organization ID is not known yet:

   ```sql
   SELECT o.id, o.name, o.created_at, o.deactivated_at
   FROM organizations o
   WHERE NOT EXISTS (SELECT 1 FROM organization_memberships m
                     WHERE m.organization_id = o.id AND m.role = 'owner')
   ORDER BY o.created_at
   LIMIT 100;
   ```

4. Set the two values, and clear the user ID that step 5 looks up:

   ```text
   \set email 'owner@example.com'
   \set organization_id '0e2b7f3a-81c4-4d5e-a6f7-1b2c3d4e5f60'
   \unset user_id
   ```

5. In one transaction, lock the user, then the organization, then insert the owner membership and
   its audit row:

   ```sql
   BEGIN;
   -- (a) The ACTIVE user with this verified address, locked first. When no row or more than one
   --     row matches, \gset fails and leaves user_id unset, so (c) fails too: ROLLBACK and
   --     resolve it in Keycloak before you continue.
   SELECT id AS user_id
   FROM users
   WHERE email_normalized = lower(:'email') AND status = 'ACTIVE' AND email_verified
   FOR NO KEY UPDATE \gset
   -- (b) The organization, locked second. Expect one row; deactivated_at may be set (step 6).
   SELECT id, name, deactivated_at
   FROM organizations
   WHERE id = CAST(:'organization_id' AS uuid)
   FOR NO KEY UPDATE;
   -- (c) The owner membership and its audit row, only while the organization has no owner.
   --     Expect INSERT 0 1. INSERT 0 0 means it has an owner after all (or does not exist): ROLLBACK.
   WITH added AS (
       INSERT INTO organization_memberships (organization_id, user_id, role)
       SELECT o.id, CAST(:'user_id' AS uuid), 'owner'
       FROM organizations o
       WHERE o.id = CAST(:'organization_id' AS uuid)
         AND NOT EXISTS (SELECT 1 FROM organization_memberships m
                         WHERE m.organization_id = o.id AND m.role = 'owner')
       RETURNING organization_id, user_id
   )
   INSERT INTO organization_audit_events
       (id, organization_id, actor_type, action, target_type, target_id, details)
   SELECT gen_random_uuid(), organization_id, 'OPERATOR', 'MEMBERSHIP_ADDED', 'MEMBERSHIP', user_id,
          '{"reason": "legacy-owner-assignment"}'::jsonb
   FROM added;
   COMMIT;
   ```

   A membership of this user in this organization with another role makes step (c) fail on the
   primary key; nothing is written. Such a member is promoted by an owner, and an organization with
   members but no owner is a deactivated one (step A.7): assign the owner to another verified
   person, or ask on the ticket.

6. Verify: the requester's `GET /v1/console/me` lists the organization with role `owner` (an
   active organization only), and the audit log (below) shows the `MEMBERSHIP_ADDED` row with actor
   `OPERATOR`. For a deactivated organization, continue with the reactivation.

Rollback: an owner removes the membership through the console (`DELETE
/v1/console/organizations/{organizationId}/members/{userId}`; the last owner cannot be removed while
the organization is active). The audit row stays.

## Reactivating a deactivated organization

Deactivation is a console operation of the owner (step A.7); reactivation is operator-only. It
needs an owner whose account is ACTIVE: when there is none, assign one first (previous section);
the reactivation refuses otherwise and leaves `deactivated_at` unchanged. API keys revoked by the
deactivation stay revoked; the owners create new keys.

```text
\set organization_id '0e2b7f3a-81c4-4d5e-a6f7-1b2c3d4e5f60'
```

```sql
BEGIN;
SELECT id, name, deactivated_at
FROM organizations
WHERE id = CAST(:'organization_id' AS uuid)
FOR NO KEY UPDATE;
-- Expect UPDATE 1. UPDATE 0: the organization is active already, or has no ACTIVE owner: ROLLBACK.
UPDATE organizations o
SET deactivated_at = NULL, deactivated_by_user_id = NULL, updated_at = now()
WHERE o.id = CAST(:'organization_id' AS uuid)
  AND o.deactivated_at IS NOT NULL
  AND EXISTS (SELECT 1 FROM organization_memberships m
              JOIN users u ON u.id = m.user_id
              WHERE m.organization_id = o.id AND m.role = 'owner' AND u.status = 'ACTIVE');
COMMIT;
```

`AuditAction` has no reactivation action, so this procedure writes no audit row; the change record
is the record. Verify with the owner's `GET /v1/console/me`, which lists the organization again.
Rollback: the owner deactivates it again through the console (step A.7).

## Reading the organization audit log

Owners and admins read their organization's log through `GET
/v1/console/organizations/{organizationId}/audit-events`. In an incident, the operator reads it by
SQL, always for one organization:

```text
\set organization_id '0e2b7f3a-81c4-4d5e-a6f7-1b2c3d4e5f60'
```

```sql
SELECT a.created_at, a.action, a.target_type, a.target_id, a.project_id,
       a.actor_type, a.actor_user_id, u.email AS actor_email, a.details, a.request_id
FROM organization_audit_events a
LEFT JOIN users u ON u.id = a.actor_user_id
WHERE a.organization_id = CAST(:'organization_id' AS uuid)
ORDER BY a.created_at DESC, a.id DESC
LIMIT 100;
```

`request_id` is the request's `X-Request-Id` (the client's value when acceptable, otherwise one the
backend generated), which every backend log line of that request carries as `requestId`. `actor_email` is empty for an OPERATOR or SYSTEM row and for a deleted user. The
`details` objects hold only allowlisted values (role names, a fixed reason), never names, email
addresses, secrets or payloads. Rows older than `hookrelay.retention.organization-audit-age` (400
days) are deleted by the retention job (rule R8), so older history is only in backups within their
own retention.

## Revoking every open invitation of an organization (incident)

Use this when invitation links of one organization must stop working at once, for example after an
owner's or admin's account was taken over and may have invited strangers, or a link was posted
where others can read it. Owners and admins revoke single invitations themselves through `DELETE
/v1/console/organizations/{organizationId}/invitations/{invitationId}`. HookRelay stores only the
SHA-256 of each token, so nobody can recover a link from the database; revoking the rows is what
makes the links invalid. Accepted invitations are not touched: a membership that was already
created is removed by an owner through the console (or with the owner procedures above).

1. Confirm the requester's identity and their ownership of the organization out of band (the
   support ticket). The revocation is recorded as done by that owner (`revoked_by_user_id`) and by
   the operator (the audit rows' actor `OPERATOR`).
2. Set the values and clear the user ID that step 3 looks up:

   ```text
   \set email 'owner@example.com'
   \set organization_id '0e2b7f3a-81c4-4d5e-a6f7-1b2c3d4e5f60'
   \unset user_id
   ```

3. In one transaction, lock the requesting owner's user row, then the organization, then revoke
   every open invitation (pending or expired) and write one audit row for each:

   ```sql
   BEGIN;
   -- (a) The requesting owner: ACTIVE, verified, an owner of this organization, locked first.
   --     No row (or more than one): \gset fails and leaves user_id unset, so (c) fails: ROLLBACK.
   SELECT u.id AS user_id
   FROM users u
   JOIN organization_memberships m
     ON m.user_id = u.id AND m.organization_id = CAST(:'organization_id' AS uuid) AND m.role = 'owner'
   WHERE u.email_normalized = lower(:'email') AND u.status = 'ACTIVE' AND u.email_verified
   FOR NO KEY UPDATE OF u \gset
   -- (b) The organization, locked second. Expect one row; deactivated_at may be set.
   SELECT id, name, deactivated_at
   FROM organizations
   WHERE id = CAST(:'organization_id' AS uuid)
   FOR NO KEY UPDATE;
   -- (c) Revoke the open invitations and record each. Expect INSERT 0 n, n the number of open
   --     invitations (INSERT 0 0: there were none).
   WITH revoked AS (
       UPDATE organization_invitations i
       SET revoked_at = now(), revoked_by_user_id = CAST(:'user_id' AS uuid)
       WHERE i.organization_id = CAST(:'organization_id' AS uuid)
         AND i.accepted_at IS NULL AND i.revoked_at IS NULL
       RETURNING i.id, i.organization_id, i.role
   )
   INSERT INTO organization_audit_events
       (id, organization_id, actor_type, action, target_type, target_id, details)
   SELECT gen_random_uuid(), organization_id, 'OPERATOR', 'INVITATION_REVOKED', 'INVITATION', id,
          jsonb_build_object('role', role, 'reason', 'operator-revocation')
   FROM revoked;
   COMMIT;
   ```

4. Verify: the owner's `GET /v1/console/organizations/{organizationId}/invitations` lists none, an
   old link answers 404 `invitation-invalid` (the same answer as an unknown token), and the audit
   log (above) shows one `INVITATION_REVOKED` row per invitation with actor `OPERATOR`. Then
   review the organization's members and recent `MEMBERSHIP_ADDED` rows with the owner.

When HookRelay itself has to stop the links and no owner can be reached (for example the only
owner's account is the compromised one), end their validity instead; this needs no user, writes no
audit row (`AuditAction` has no such action; the change record is the record) and leaves the rows
for the investigation and for retention rule R9. Set `organization_id` as in step 2, then:

```sql
BEGIN;
SELECT id, name, deactivated_at
FROM organizations
WHERE id = CAST(:'organization_id' AS uuid)
FOR NO KEY UPDATE;
-- Expect UPDATE n, n the number of pending invitations.
UPDATE organization_invitations
SET expires_at = now()
WHERE organization_id = CAST(:'organization_id' AS uuid)
  AND accepted_at IS NULL AND revoked_at IS NULL AND expires_at > now();
COMMIT;
```

The invitations are then listed as `EXPIRED`; owners revoke them or invite again through the
console. Rollback: none for either form. Revoked or expired invitations cannot be reopened; the
owners invite the people again, which issues new links.
