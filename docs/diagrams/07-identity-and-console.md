# 7. Identity and the console API

The console API (`/v1/console/**`) serves the dashboard's backend-for-frontend (BFF) only, with
Keycloak access tokens, never with API keys ([AUTH_PLAN.md](../AUTH_PLAN.md) Section 5,
[ADR-029](../architecture.md#adr-029-console-api-authentication--spring-security-resource-server-beside-default-deny-api-key-admission)).
This file shows the authorization model of step A.3: organizations, memberships with one of four
roles, the permission check on every console request, the last-owner invariant and the
organization audit log ([ADR-030](../architecture.md#adr-030-organizations-memberships-roles-and-the-console-permission-model),
[ADR-031](../architecture.md#adr-031-human-actors-and-the-organization-audit-log)), and the
invitations of step A.4 (7.7 to 7.10), and the projects, API keys and explicit actor of step A.5
(7.11 to 7.13), the console mirrors of the machine project routes of step A.6 (7.14 and 7.15), and
the account deletion and organization deactivation of step A.7 (7.16 to 7.18,
[ADR-032](../architecture.md#adr-032-account-deletion-and-organization-deactivation)), and the
console rate limits of step A.8 (7.19 and 7.20; the charges also appear in 7.1, 7.2, 7.7, 7.8,
7.12, 7.14, 7.16 and 7.17), and the sign-in, token and signing-key flows that step A.9 proved
against a real Keycloak (7.21 to 7.23, [`ConsoleKeycloakE2ETest`](../../backend/src/test/java/com/hookrelay/identity/ConsoleKeycloakE2ETest.java)),
and the dashboard BFF of step F.2 of [FRONTEND_PLAN.md](../FRONTEND_PLAN.md) that runs these
flows: its proxy, sessions and loop breaker (7.24) and the session lifecycle (7.25,
[ADR-037](../architecture.md#adr-037-dashboard-backend-for-frontend--server-side-sessions-csrf-and-csp)).
The tables are drawn in [5.5](05-data-model.md#55-users-organizations-memberships-and-the-organization-audit-log).

## 7.1 One console request: authentication, then authorization

Every console route declares `@ConsolePermission(value, scope)`; a handler without it stops
start-up (`ConsolePermissionCoverageValidator`, default deny). The organization or project ID in
the path is only a selector: one SQL statement resolves it through a membership of the token's
user, and later statements bind the IDs that statement returned, never a value from the path or
the body. An unknown ID, another organization's ID and a deactivated organization all answer the
same 404, so a guessed ID discloses nothing. Roles are read on every request and never cached, so
a lowered role or a removal takes effect on the next request.

```mermaid
sequenceDiagram
    autonumber
    participant B as BFF
    participant SC as Console security chain (A.2)
    participant UI as ConsoleUserInterceptor
    participant PI as ConsolePermissionInterceptor
    participant AS as ConsoleAccessService
    participant H as Console controller and service
    participant PG as PostgreSQL

    B->>SC: request under /v1/console with Authorization: Bearer
    SC->>SC: RS256 signature (cached JWKS), iss, aud, azp, typ, iat, exp
    break token missing, malformed or rejected
        SC-->>B: 401 console-authentication-required (outcome unauthenticated)
    end
    SC->>UI: authenticated request
    UI->>PG: resolve or provision the user row from the token's subject
    break user not ACTIVE
        UI-->>B: 401 (outcome unauthenticated)
    end
    UI->>PG: charge the user's request window (console_request_limits upsert, A.8, 7.19)
    break window used
        UI-->>B: 429 console-rate-limited with Retry-After (outcome rate_limited), no context set
    end
    break stored email not verified and the handler is not @AllowUnverifiedEmail
        UI-->>B: 403 email-not-verified (outcome email_unverified)
    end
    UI->>PI: ConsoleContext holds the user (outcome authenticated)
    PI->>PI: read the handler's @ConsolePermission
    alt scope AUTHENTICATED (GET /v1/console/me, list and create organizations)
        PI->>H: no selector, no lookup
    else scope ORGANIZATION (path variable organizationId) or PROJECT (projectId)
        break the selector is not a canonical UUID
            PI-->>B: 400 Request parameter 'organizationId' has an invalid value
        end
        PI->>AS: authorizeOrganization(userId, selector, permission)
        AS->>PG: SELECT m.role FROM organization_memberships m<br/>JOIN organizations o ON o.id = m.organization_id AND o.deactivated_at IS NULL<br/>WHERE m.organization_id = ? AND m.user_id = ?
        break no row: unknown, another organization's, deactivated, or not a member
            PI-->>B: 404 Organization not found (outcome not_found)
        end
        break the role lacks the route's permission (Role.permissions())
            PI-->>B: 403 insufficient-role (outcome forbidden)
        end
        PI->>PI: ConsoleContext gets the organization, project, role and permission the lookup returned<br/>PROJECT scope also sets TenantContext to that project
        PI->>H: the handler runs
    end
    H-->>B: 2xx with Cache-Control no-store
    Note over SC,H: RequestContextCleanupFilter clears ConsoleContext, TenantContext and MDC userId in a finally block
```

The project scope runs the same way with the statement of Section 5.6 (`projects` joined to an
active organization and the user's membership; no row is 404 "Project not found"); no route of
A.3 uses it yet. Mutations repeat the check inside their transaction (7.2, 7.3). Sources:
[`ConsolePermissionInterceptor`](../../backend/src/main/java/com/hookrelay/organization/api/ConsolePermissionInterceptor.java),
[`ConsolePermissionCoverageValidator`](../../backend/src/main/java/com/hookrelay/organization/api/ConsolePermissionCoverageValidator.java),
[`ConsoleAccessService`](../../backend/src/main/java/com/hookrelay/organization/application/ConsoleAccessService.java),
[`MembershipRepository`](../../backend/src/main/java/com/hookrelay/organization/repository/MembershipRepository.java),
[`ConsoleUserInterceptor`](../../backend/src/main/java/com/hookrelay/auth/console/ConsoleUserInterceptor.java),
[`Role`](../../backend/src/main/java/com/hookrelay/console/Role.java),
[`ConsoleWebConfiguration`](../../backend/src/main/java/com/hookrelay/config/ConsoleWebConfiguration.java).

## 7.2 Creating and renaming an organization

Creation is a per-user operation: it locks the acting user's row first, which serializes one
user's concurrent creations, so the owned-organization limit holds under concurrency. A rename is
an organization mutation: its first lock is the organization row, taken only while the
organization is active, and the caller's membership and role are read again under it
(`OrganizationMutationGuard`). Organization names are never written to the audit log (they can be
personal data).

```mermaid
sequenceDiagram
    autonumber
    participant B as BFF
    participant C as OrganizationConsoleController
    participant S as OrganizationService
    participant G as OrganizationMutationGuard
    participant PG as PostgreSQL

    B->>C: POST /v1/console/organizations, body name
    C->>C: name trimmed, 1 to 120 characters, no control character (else 400)
    C->>S: create(userId, name)
    rect rgb(225, 238, 255)
        Note over S,PG: tx: one READ COMMITTED transaction (@Transactional)
        S->>PG: charge organization-create of the user: the console_action_limits upsert, the first statement (A.8, 7.19)
        break quota used
            S-->>B: 429 console-rate-limited with Retry-After, rollback
        end
        S->>PG: SELECT id FROM users WHERE id = ? AND status = 'ACTIVE' FOR NO KEY UPDATE
        break no row: the user is no longer active
            S-->>B: 401, rollback
        end
        S->>PG: count active organizations the user owns
        break at max-owned-per-user (5)
            S-->>B: 409 organization-limit-reached, Organization limit reached
        end
        S->>PG: count the user's memberships of active organizations
        break at memberships.max-per-user (100)
            S-->>B: 409 organization-limit-reached, Membership limit reached
        end
        S->>PG: INSERT organizations (created_by_user_id)
        S->>PG: INSERT organization_memberships, role owner
        S->>PG: INSERT organization_audit_events ORGANIZATION_CREATED, details empty
        Note over S,PG: COMMIT
    end
    C-->>B: 201 Organization, role owner, Location /v1/console/organizations/id

    B->>C: PATCH /v1/console/organizations/{organizationId} (ORG_UPDATE passed in 7.1)
    C->>S: rename(organizationId from ConsoleContext, name)
    rect rgb(225, 238, 255)
        Note over S,PG: tx: one READ COMMITTED transaction (@Transactional)
        S->>G: lockForCaller(organizationId)
        G->>PG: SELECT 1 FROM organizations WHERE id = ? AND deactivated_at IS NULL FOR NO KEY UPDATE
        break no row: deactivated after the interceptor's check
            G-->>B: 404 Organization not found, nothing changed
        end
        G->>PG: SELECT role FROM organization_memberships WHERE organization_id = ? AND user_id = ?
        break no membership any more, or the role lost ORG_UPDATE
            G-->>B: 404 or 403 insufficient-role, nothing changed
        end
        alt the same name
            S->>S: no write, no audit row
        else a new name
            S->>PG: UPDATE organizations SET name, updated_at WHERE id = ? AND deactivated_at IS NULL
            S->>PG: INSERT organization_audit_events ORGANIZATION_RENAMED, details empty
        end
        Note over S,PG: COMMIT
    end
    C-->>B: 200 Organization with the caller's role
```

Sources: [`OrganizationService`](../../backend/src/main/java/com/hookrelay/organization/application/OrganizationService.java),
[`OrganizationMutationGuard`](../../backend/src/main/java/com/hookrelay/organization/application/OrganizationMutationGuard.java),
[`OrganizationRepository`](../../backend/src/main/java/com/hookrelay/organization/repository/OrganizationRepository.java),
[`OrganizationConsoleController`](../../backend/src/main/java/com/hookrelay/organization/api/OrganizationConsoleController.java).

## 7.3 Changing a role, removing a member, leaving

Both member routes are annotated `MEMBER_READ`, so every member passes the interceptor; the rules
apply inside the transaction, under the organization lock, with the caller's role read again
there. The lock order is the one of ADR-030: the organization row, then the target membership
row. Each change writes exactly one audit row; the same role again is a 200 without a write.

```mermaid
sequenceDiagram
    autonumber
    participant B as BFF
    participant M as MembershipService
    participant G as OrganizationMutationGuard
    participant P as RoleChangePolicy
    participant PG as PostgreSQL

    B->>M: PATCH .../members/{userId} role, or DELETE .../members/{userId}
    rect rgb(225, 238, 255)
        Note over M,PG: tx: one READ COMMITTED transaction (@Transactional)
        M->>G: lockForCaller(organizationId)
        G->>PG: lock the active organization row FOR NO KEY UPDATE, re-read the caller's role
        break organization deactivated or caller no longer a member
            G-->>B: 404 Organization not found
        end
        M->>PG: SELECT ... FROM organization_memberships WHERE organization_id = ? AND user_id = ? FOR UPDATE
        break no such member
            M-->>B: 404 Member not found (not an idempotent 204)
        end
        alt the target is the caller (self rule)
            M->>P: mayChange(actor, actor, new, self) or mayRemove(actor, actor, self)
            Note over P: lower or keep one's own role, or leave: allowed for every role<br/>raising one's own role: refused
        else another member (rank rule)
            M->>P: actor holds MEMBER_MANAGE and mayChange or mayRemove
            Note over P: owner: any member, any role<br/>admin: only developers and viewers, only to developer or viewer<br/>developer, viewer: nobody
        end
        break refused
            M-->>B: 403 insufficient-role, nothing changed
        end
        opt the target is an owner who would stop being one
            M->>PG: SELECT count(*) ... WHERE organization_id = ? AND role = 'owner'
            break fewer than 2 owners
                M-->>B: 409 last-owner, nothing changed
            end
        end
        alt PATCH with a new role
            M->>PG: UPDATE organization_memberships SET role, updated_at
            M->>PG: INSERT audit MEMBERSHIP_ROLE_CHANGED, details from and to
            opt the role was lowered
                M->>PG: revoke the member's open invitations of roles the new role may not grant
                M->>PG: INSERT audit INVITATION_REVOKED each, reason creator-role-lowered
            end
        else PATCH with the same role
            M->>M: no write, no audit row
        else DELETE
            M->>PG: DELETE FROM organization_memberships
            M->>PG: INSERT audit MEMBERSHIP_LEFT (self) or MEMBERSHIP_REMOVED, details role
            M->>PG: revoke every open invitation the member created in the organization
            M->>PG: INSERT audit INVITATION_REVOKED each, reason creator-removed
        end
        Note over M,PG: COMMIT runs the deferred last-owner trigger (7.4)
    end
    M-->>B: 200 Member, or 204
```

Sources: [`MembershipService`](../../backend/src/main/java/com/hookrelay/organization/application/MembershipService.java),
[`RoleChangePolicy`](../../backend/src/main/java/com/hookrelay/organization/domain/RoleChangePolicy.java),
[`MemberConsoleController`](../../backend/src/main/java/com/hookrelay/organization/api/MemberConsoleController.java);
the complete self table and rank rule are Section 6.2 of [AUTH_PLAN.md](../AUTH_PLAN.md).

## 7.4 The last-owner invariant at commit

The service checks the owner count under the organization lock (7.3); the database enforces the
rule again for every path, SQL run by an operator included. `trg_organization_has_owner` is a
deferred constraint trigger on `organization_memberships` that fires only for a row whose old
role is `owner` (a demotion, a removal or a move to another organization). At commit it locks the
affected organization rows (old and new organization ID) `FOR NO KEY UPDATE` in ascending ID
order and raises `check_violation` (SQLSTATE 23514, constraint `ck_organization_has_owner`) when
an affected active organization has no owner left. A deactivated organization may lose its owners
(step A.7). The diagram shows why the trigger takes the lock: two transactions that each demote a
different owner of a two-owner organization, with no lock of their own.

```mermaid
sequenceDiagram
    autonumber
    participant T1 as Transaction 1
    participant T2 as Transaction 2
    participant PG as PostgreSQL

    Note over T1,PG: tx 1 begins
    T1->>PG: UPDATE organization_memberships SET role = 'admin' WHERE user_id = owner A
    Note over T2,PG: tx 2 begins
    T2->>PG: UPDATE organization_memberships SET role = 'admin' WHERE user_id = owner B
    T1->>PG: COMMIT: the deferred trigger runs
    PG->>PG: lock the organization row FOR NO KEY UPDATE, owner B still counts
    PG-->>T1: committed, lock released
    T2->>PG: COMMIT: the deferred trigger runs
    PG->>PG: the lock waits for tx 1, then a new snapshot sees no owner
    PG-->>T2: ERROR 23514 ck_organization_has_owner, rolled back
    Note over T2: through the application: DataIntegrityViolationException, answered 409 last-owner
```

Without the trigger's `PERFORM ... FOR NO KEY UPDATE`, both commits succeed under READ COMMITTED
(write skew); `MembershipRepositoryIntegrationTest` races this 20 times and was red against such a
trigger. An ownership transfer (promote another member to owner, then lower one's own role) can run
in either order inside one transaction, because the check runs at commit. Sources: migration
[`V28`](../../backend/src/main/resources/db/migration/V28__organizations_memberships_audit.sql),
[`ApiExceptionHandler`](../../backend/src/main/java/com/hookrelay/api/ApiExceptionHandler.java),
[`MembershipRepositoryIntegrationTest`](../../backend/src/test/java/com/hookrelay/organization/repository/MembershipRepositoryIntegrationTest.java).

## 7.5 Membership lifecycle

A membership is the only source of a user's authority in an organization. It is created with a
new organization (the creator becomes owner), through the operator procedure of
[identity-operations.md](../identity-operations.md), or by accepting an invitation (step A.4, 7.8)
with the invited role; only an owner invites to owner or admin.

```mermaid
stateDiagram-v2
    [*] --> Owner: organization created (creator),<br/>operator assignment to an organization without an owner,<br/>or an owner's invitation accepted
    [*] --> Admin: an owner's invitation accepted
    [*] --> Developer: an owner's or admin's invitation accepted
    [*] --> Viewer: an owner's or admin's invitation accepted
    Owner --> Admin: lowered by self or another owner
    Owner --> Developer: lowered by self or another owner
    Owner --> Viewer: lowered by self or another owner
    Admin --> Owner: promoted by an owner
    Admin --> Developer: lowered by self or an owner
    Admin --> Viewer: lowered by self or an owner
    Developer --> Owner: promoted by an owner
    Developer --> Admin: promoted by an owner
    Developer --> Viewer: by self, an owner or an admin
    Viewer --> Owner: promoted by an owner
    Viewer --> Admin: promoted by an owner
    Viewer --> Developer: by an owner or an admin
    Owner --> [*]: leaves or is removed by another owner
    Admin --> [*]: leaves or is removed by an owner
    Developer --> [*]: leaves or is removed by an owner or an admin
    Viewer --> [*]: leaves or is removed by an owner or an admin
    note right of Owner
        Every change away from owner, and the removal of an owner,
        needs a second owner while the organization is active
        (409 last-owner, checked by the service and at commit).
    end note
```

Every arrow writes one `organization_audit_events` row: `MEMBERSHIP_ROLE_CHANGED`,
`MEMBERSHIP_LEFT`, `MEMBERSHIP_REMOVED`, or for creation `ORGANIZATION_CREATED` (console),
`MEMBERSHIP_ADDED` (operator, actor `OPERATOR`) and, for an accepted invitation,
`INVITATION_ACCEPTED` and `MEMBERSHIP_ADDED` (actor the accepting user).

## 7.6 The organization audit log

```mermaid
flowchart LR
    mutation["console mutation in its transaction<br/>(7.2, 7.3)"]:::component
    service["OrganizationAuditService.record<br/>refuses outside a transaction,<br/>actor from ConsoleContext, request ID from MDC,<br/>details only from the action's allowlist"]:::component
    table[("organization_audit_events<br/>trigger trg_org_audit_append_only:<br/>no UPDATE, no DELETE")]:::store
    read["GET .../audit-events (AUDIT_READ: owner, admin)<br/>newest first, keyset cursor bound to<br/>organization and project filter"]:::component
    retention["RetentionJob rule R8<br/>rows older than 400 d, in batches,<br/>SET LOCAL hookrelay.audit_purge = 'on'"]:::component

    mutation --> service
    service -->|"INSERT, commits or rolls back with the mutation"| table
    read -->|"SELECT ... WHERE organization_id = ? (first)"| table
    retention -->|"the only DELETE the trigger lets through"| table

    classDef component fill:#85bbf0,stroke:#5d82a8,color:#000000
    classDef store fill:#f5d76e,stroke:#b8a046,color:#000000
```

The composite foreign key `(organization_id, project_id)` to `projects (organization_id, id)` lets
a row name only a project of its own organization. The trigger is a guard against application
bugs, not against a database superuser. Sources:
[`OrganizationAuditService`](../../backend/src/main/java/com/hookrelay/organization/application/OrganizationAuditService.java),
[`OrganizationAuditRepository`](../../backend/src/main/java/com/hookrelay/organization/repository/OrganizationAuditRepository.java),
[`AuditAction`](../../backend/src/main/java/com/hookrelay/organization/domain/AuditAction.java),
[`RetentionStore`](../../backend/src/main/java/com/hookrelay/retention/RetentionStore.java),
[identity-operations.md](../identity-operations.md#reading-the-organization-audit-log).

## 7.7 Inviting a person

An owner or admin invites an email address to a role (step A.4 H.1). The creating response is the
only one that ever carries the token: `hri_` and 43 base64url characters of 32 random bytes, inside
the accept link's URL fragment, so browsers send it to no server and it appears in no access log
or `Referer`. HookRelay stores only its SHA-256 and sends no email (decision D-A11). The
transaction first takes the address's advisory lock (7.9), then the organization lock with the
caller's role read again; an open invitation of the same address is replaced only when the caller
may revoke its role, and the pending limit is counted after that revocation.

```mermaid
sequenceDiagram
    autonumber
    participant B as BFF
    participant C as InvitationConsoleController
    participant S as InvitationService
    participant G as OrganizationMutationGuard
    participant PG as PostgreSQL

    B->>C: POST .../organizations/{organizationId}/invitations, email and role (INVITATION_MANAGE passed in 7.1)
    C->>C: email trimmed, 3 to 320 printable ASCII, one @ inside (else 400), lower-cased
    C->>S: create(organizationId from ConsoleContext, email, role)
    rect rgb(225, 238, 255)
        Note over S,PG: tx: one READ COMMITTED transaction (@Transactional)
        S->>PG: charge invitation-create of the organization: the console_action_limits upsert, the first statement (A.8, 7.19)
        break quota used
            S-->>B: 429 console-rate-limited with Retry-After, rollback
        end
        S->>PG: SELECT pg_advisory_xact_lock(first 8 bytes of SHA-256(email)), held to the end
        S->>G: lockForCaller(organizationId)
        G->>PG: lock the active organization row FOR NO KEY UPDATE, re-read the caller's role
        break organization deactivated, caller removed, or INVITATION_MANAGE lost
            G-->>B: 404 or 403 insufficient-role, nothing changed
        end
        break mayChange(actor, viewer, role): an admin invites to owner or admin
            S-->>B: 403 insufficient-role
        end
        S->>PG: a user with this address, email_verified, deletion_email_confirmed, DELETION_PENDING?
        break yes (step A.7's deletion in progress)
            S-->>B: 409 invitation-address-unavailable, generic detail
        end
        S->>PG: an ACTIVE user with this address a member of the organization?
        break yes
            S-->>B: 409 already-member
        end
        S->>PG: SELECT id, role FROM organization_invitations WHERE organization_id = ? AND email_normalized = ?<br/>AND accepted_at IS NULL AND revoked_at IS NULL FOR UPDATE
        opt an open invitation of the address, pending or expired
            break mayRemove(actor, its role): an admin and an owner or admin invitation
                S-->>B: 403 insufficient-role, the old invitation unchanged
            end
            S->>PG: UPDATE ... SET revoked_at = now(), revoked_by_user_id = caller
            S->>PG: INSERT audit INVITATION_REVOKED, details role and reason replaced
        end
        S->>PG: count open invitations with expires_at > now()
        break at max-pending-per-organization (50), an expired row never counted
            S-->>B: 409 Too many pending invitations, the revocation rolled back
        end
        S->>S: token = hri_ + base64url(32 SecureRandom bytes)
        S->>PG: INSERT organization_invitations (token_hash = hex SHA-256(token), expires_at = now() + ttl)
        S->>PG: INSERT audit INVITATION_CREATED, details role (never the address)
        S->>PG: INSERT email_messages INVITATION (due now) and INVITATION_REMINDER (72 h later), link with the token in the fragment only inside the encrypted envelope (docs/EMAIL_PLAN.md E3)
        Note over S,PG: COMMIT releases the address lock
    end
    C-->>B: 201 invitation with delivery QUEUED, no token and no link, no-store
```

Listing (`GET`, `INVITATION_MANAGE`) returns the open invitations, pending and expired, newest
first, never a token; revocation (`DELETE`) locks the organization, then the open invitation's row,
applies the same rank rule to its role (403 with nothing changed) and records
`INVITATION_REVOKED`. Sources:
[`InvitationService`](../../backend/src/main/java/com/hookrelay/organization/application/InvitationService.java),
[`InvitationRepository`](../../backend/src/main/java/com/hookrelay/organization/repository/InvitationRepository.java),
[`InvitationTokens`](../../backend/src/main/java/com/hookrelay/organization/application/InvitationTokens.java),
[`InvitationConsoleController`](../../backend/src/main/java/com/hookrelay/organization/api/InvitationConsoleController.java).

## 7.8 Accepting an invitation

The dashboard's accept page reads the token from the fragment and posts it to the BFF, which calls
`POST /v1/console/invitations/accept` with the signed-in user's token (scope `AUTHENTICATED`; the
user interceptor already requires a verified email). Acceptance is a per-user operation: the user
row is locked first and its status decides, also for a repeat. Every invalid state of the token
answers the same 404 body (apart from `timestamp`), so a token discloses nothing about why it
fails.

```mermaid
sequenceDiagram
    autonumber
    participant B as BFF
    participant C as InvitationAcceptConsoleController
    participant S as InvitationService
    participant PG as PostgreSQL

    B->>C: POST /v1/console/invitations/accept, token
    C->>C: token matches ^hri_[A-Za-z0-9_-]{43}$ (else 400, never echoed)
    C->>S: accept(userId from ConsoleContext, token)
    S->>PG: charge invitation-accept of the user: one autocommitted upsert, no transaction open,<br/>committed before the acceptance begins (A.8: failed guesses count, one connection at a time)
    break quota used (20 per hour)
        S-->>B: 429 console-rate-limited with Retry-After, nothing else ran
    end
    rect rgb(225, 238, 255)
        Note over S,PG: tx: one READ COMMITTED transaction (TransactionTemplate, after the charge)
        S->>PG: SELECT status, email_normalized, email_verified FROM users WHERE id = ? FOR NO KEY UPDATE
        break not ACTIVE (DELETION_PENDING or DELETED, also on a repeat)
            S-->>B: 401 console-authentication-required, nothing changed
        end
        break the locked row's address not verified
            S-->>B: 403 email-not-verified
        end
        S->>PG: SELECT organization_id FROM organization_invitations WHERE token_hash = ? (no lock)
        S->>PG: SELECT 1 FROM organizations WHERE id = ? AND deactivated_at IS NULL FOR NO KEY UPDATE
        S->>PG: SELECT ... FROM organization_invitations WHERE organization_id = ? AND token_hash = ? FOR UPDATE
        break unknown token or organization deactivated
            S-->>B: 404 invitation-invalid
        end
        alt accepted_by_user_id is this user, still a member
            S-->>B: 200 the same answer again, nothing changed
        else accepted by another user or by this user who has left, revoked, or expires_at <= now()
            S-->>B: 404 invitation-invalid (the same body)
        else the inviter's current role (read under the organization lock) may not grant the role
            S-->>B: 404 invitation-invalid (the same body)
        else open and pending
            break the locked user's verified address is not the invited one
                S-->>B: 403 invitation-email-mismatch, the invitation stays open
            end
            break already a member
                S-->>B: 409 already-member
            end
            break memberships.max-per-user reached
                S-->>B: 409 organization-limit-reached, Membership limit reached
            end
            S->>PG: INSERT organization_memberships (invited role, created_by_user_id = inviter)
            S->>PG: UPDATE organization_invitations SET accepted_at = now(), accepted_by_user_id
            S->>PG: INSERT audit INVITATION_ACCEPTED and MEMBERSHIP_ADDED, actor the user
            Note over S,PG: COMMIT
        end
    end
    C-->>B: 200 organizationId, organizationName, role, no-store
```

Sources: [`InvitationService`](../../backend/src/main/java/com/hookrelay/organization/application/InvitationService.java),
[`InvitationAcceptConsoleController`](../../backend/src/main/java/com/hookrelay/organization/api/InvitationAcceptConsoleController.java).

## 7.9 Address serialization with an account deletion

Invitation creation and step A.7's deletion of an account whose verified address is confirmed take
the same transaction-scoped advisory lock: the first eight bytes, big-endian, of the SHA-256 of the
normalized address as a signed 64-bit key (`InvitationAddressLock`). The deletion locks the user
row first and the address second, then the organizations; creation never locks a user row, so the
two cannot deadlock. A collision of two addresses' keys only serializes them. While the verified
account is `DELETION_PENDING`, creation answers 409; once the deletion is finalized (`DELETED`,
address cleared), the address can be invited again.

```mermaid
sequenceDiagram
    autonumber
    participant D as Account deletion (A.7)
    participant I as Invitation creation
    participant PG as PostgreSQL

    Note over D,PG: tx D begins
    D->>PG: lock the user row FOR NO KEY UPDATE
    D->>PG: SELECT pg_advisory_xact_lock(key of the verified address)
    D->>PG: UPDATE users SET status = 'DELETION_PENDING', deletion_email_confirmed = true
    Note over I,PG: tx I begins
    I->>PG: SELECT pg_advisory_xact_lock(key of the invited address)
    Note over I,PG: waits for tx D
    D->>PG: COMMIT releases the lock
    PG-->>I: lock granted
    I->>PG: lock the organization, re-check the caller's role
    I->>PG: a fresh statement sees the committed DELETION_PENDING row
    PG-->>I: 409 invitation-address-unavailable, no invitation written
```

`InvitationConsoleHttpIntegrationTest` holds the lock and the uncommitted state change on its own
connection and observes the creation waiting on the advisory lock in `pg_stat_activity` before it
commits.

## 7.10 Invitation lifecycle

`PENDING` and `EXPIRED` are derived from `expires_at` and the database clock when a row is read;
neither is stored. Accepted and revoked invitations are never returned by an invitation route.

```mermaid
stateDiagram-v2
    [*] --> Pending: created (owner any role, admin developer or viewer)
    Pending --> Expired: expires_at passes (ttl, 7 d)
    Pending --> Accepted: accepted by the user whose verified email is the invited one
    Pending --> Revoked: revoked, replaced by a new invitation to the address,<br/>or its creator removed, lowered or deleted
    Expired --> Revoked: revoked, replaced by a new invitation to the address,<br/>or its creator removed, lowered or deleted
    Accepted --> [*]: deleted by retention rule R9, 30 d after acceptance
    Revoked --> [*]: deleted by retention rule R9, 30 d after revocation
    Expired --> [*]: deleted by retention rule R9, 30 d after expiry
    note right of Pending
        At most one open (pending or expired) invitation per organization
        and address (uq_invitation_open_email). Revoking or replacing an
        owner or admin invitation needs an owner (rank rule).
    end note
```

Every transition except expiry writes one audit row (`INVITATION_CREATED`, `INVITATION_ACCEPTED`
with `MEMBERSHIP_ADDED`, `INVITATION_REVOKED`). Accepting an expired, revoked or accepted
invitation answers the single 404 of 7.8. The table is drawn in
[5.5](05-data-model.md#55-users-organizations-memberships-and-the-organization-audit-log).

## 7.11 Creating and renaming a project

Projects belong to an organization; any member reads them (`PROJECT_READ`), owners and admins
create and rename them (`PROJECT_MANAGE`). Both mutations take the organization row first, only
while it is active, and re-read the caller's role under it (`ConsoleMutationGuard`, the
`organization` implementation of the leaf interface), so the `project` package never depends on
`organization`. Project names are not written to the audit log.

```mermaid
sequenceDiagram
    autonumber
    participant B as BFF
    participant C as ProjectConsoleController
    participant S as ProjectService
    participant G as ConsoleMutationGuard
    participant A as ConsoleAuditLog
    participant PG as PostgreSQL

    B->>C: POST /v1/console/organizations/{organizationId}/projects, body name and environment
    C->>C: name 1 to 120 characters, environment development, staging or production (else 400)
    C->>S: create(organizationId from ConsoleContext, name, environment)
    rect rgb(225, 238, 255)
        Note over S,PG: tx: one READ COMMITTED transaction (@Transactional)
        S->>G: lockActiveOrganization(organizationId)
        G->>PG: SELECT 1 FROM organizations WHERE id = ? AND deactivated_at IS NULL FOR NO KEY UPDATE
        break no row, no membership any more, or the role lost PROJECT_MANAGE
            G-->>B: 404 Organization not found or 403 insufficient-role, nothing written
        end
        S->>PG: SELECT count(*) FROM projects WHERE organization_id = ?
        break at projects.max-per-organization (20)
            S-->>B: 409 Project limit reached
        end
        S->>PG: INSERT projects (created_by_user_id) ON CONFLICT (organization_id, name, environment) DO NOTHING
        break no row returned: the name exists in that environment
            S-->>B: 409 A project with this name and environment already exists
        end
        S->>A: projectCreated(organizationId, projectId)
        A->>PG: INSERT organization_audit_events PROJECT_CREATED, details empty
        Note over S,PG: COMMIT
    end
    C-->>B: 201 Project, Location /v1/console/projects/id

    B->>C: PATCH /v1/console/projects/{projectId}, body name
    C->>S: rename(organizationId, projectId from ConsoleContext, name)
    rect rgb(225, 238, 255)
        Note over S,PG: tx: one READ COMMITTED transaction (@Transactional)
        S->>G: lockActiveOrganizationOfProject(projectId)
        G->>PG: SELECT o.id FROM projects p JOIN organizations o ... FOR NO KEY UPDATE OF o
        break no row, or the caller lost PROJECT_MANAGE
            G-->>B: 404 Project not found or 403 insufficient-role
        end
        S->>PG: UPDATE projects SET name, updated_at WHERE id = ? AND organization_id = ? AND name <> ?
        Note right of PG: the row is locked FOR UPDATE until COMMIT (name is in a unique index)
        alt unique violation: the name exists in the project's environment
            S-->>B: 409, rollback
        else no row: the same name
            S->>S: no write, no audit row
        else renamed
            S->>A: projectRenamed(organizationId, projectId)
            A->>PG: INSERT organization_audit_events PROJECT_RENAMED
        end
        Note over S,PG: COMMIT
    end
    C-->>B: 200 Project
```

Sources: [`ProjectService`](../../backend/src/main/java/com/hookrelay/project/application/ProjectService.java),
[`ProjectRepository`](../../backend/src/main/java/com/hookrelay/project/repository/ProjectRepository.java),
[`ProjectConsoleController`](../../backend/src/main/java/com/hookrelay/project/api/ProjectConsoleController.java),
[`ConsoleAuditLogAdapter`](../../backend/src/main/java/com/hookrelay/organization/application/ConsoleAuditLogAdapter.java).

## 7.12 Creating and revoking an API key

A console-created key is an ordinary row of `api_keys`: the machine API authenticates it exactly
like an operator's key (ADR-011), and its revocation is effective on its next request. The whole
key exists only in the 201 response; HookRelay keeps its SHA-256 and its public prefix.
`ApiKeyAuthService` does not read `organizations`, so the creation's first lock re-checks that
the organization is still active: a deactivation committed after the permission check leaves no
usable key.

```mermaid
sequenceDiagram
    autonumber
    participant B as BFF
    participant C as ApiKeyConsoleController
    participant S as ApiKeyManagementService
    participant K as ApiKeyGenerator
    participant G as ConsoleMutationGuard
    participant PG as PostgreSQL
    participant A as ApiKeyAuthService
    participant M as Machine client

    B->>C: POST /v1/console/projects/{projectId}/api-keys, body name (API_KEY_MANAGE)
    C->>S: create(organizationId, projectId from ConsoleContext, name)
    rect rgb(225, 238, 255)
        Note over S,PG: tx: one READ COMMITTED transaction (@Transactional)
        S->>PG: charge api-key-create of the project: the console_action_limits upsert, the first statement (A.8, 7.19)
        break quota used
            S-->>B: 429 console-rate-limited with Retry-After, rollback
        end
        S->>G: lockActiveOrganizationOfProject(projectId)
        G->>PG: organization row FOR NO KEY UPDATE while active, caller's role re-read
        break deactivated or caller removed after the check
            G-->>B: 404 Project not found, no key
        end
        S->>PG: SELECT 1 FROM projects WHERE id = ? AND organization_id = ? FOR NO KEY UPDATE
        S->>PG: SELECT count(*) FROM api_keys WHERE project_id = ? AND revoked_at IS NULL
        break at api-keys.max-active-per-project (20)
            S-->>B: 409 api-key-limit-reached
        end
        loop at most 3 attempts
            S->>K: generate()
            K-->>S: hr_live_ + 12-character prefix + _ + base64url of 32 SecureRandom bytes, its SHA-256
            S->>PG: INSERT api_keys (prefix, hash, created_by_user_id) ON CONFLICT (key_prefix) DO NOTHING
        end
        Note right of S: three taken prefixes: 500 (astronomically unlikely)
        S->>PG: INSERT organization_audit_events API_KEY_CREATED, details keyPrefix
        Note over S,PG: COMMIT
    end
    C-->>B: 201 apiKey and secret, Cache-Control no-store (the only copy of the secret)

    M->>A: POST /v1/events, X-Api-Key: the secret
    A->>PG: key by prefix, revoked_at IS NULL, constant-time hash comparison
    A-->>M: 202 Accepted, the tenant's actor is ApiKeyActor(key id)

    B->>C: DELETE /v1/console/projects/{projectId}/api-keys/{apiKeyId}
    C->>S: revoke(organizationId, projectId, apiKeyId)
    rect rgb(225, 238, 255)
        Note over S,PG: tx: one READ COMMITTED transaction (@Transactional)
        S->>G: lockActiveOrganizationOfProject(projectId)
        S->>PG: UPDATE api_keys SET revoked_at = now(), revoked_by_user_id = ? WHERE id = ? AND project_id = ? AND revoked_at IS NULL
        alt one row
            S->>PG: INSERT organization_audit_events API_KEY_REVOKED
        else no row, but a key of the project: revoked already
            S->>S: no write, no audit row
        else no key of the project
            S-->>B: 404 API key not found
        end
        Note over S,PG: COMMIT
    end
    C-->>B: 204
    M->>A: POST /v1/events with the same key
    A->>PG: key by prefix, revoked_at IS NULL: no row
    A-->>M: 401
```

Sources: [`ApiKeyManagementService`](../../backend/src/main/java/com/hookrelay/auth/apikey/ApiKeyManagementService.java),
[`ApiKeyGenerator`](../../backend/src/main/java/com/hookrelay/auth/apikey/ApiKeyGenerator.java),
[`ApiKeyRepository`](../../backend/src/main/java/com/hookrelay/auth/apikey/ApiKeyRepository.java),
[`ApiKeyAuthService`](../../backend/src/main/java/com/hookrelay/auth/ApiKeyAuthService.java).

## 7.13 API key lifecycle and the actor of a request

A key is active until it is revoked; nothing re-activates it except the `local` profile's seed of
its own development key. The actor of a request is explicit (`ProjectIdentity.actor()`): a machine
request acts as its key, a console project route as its user; tables that record an actor bind
exactly one of `actor_api_key_id` and `actor_user_id`.

```mermaid
stateDiagram-v2
    [*] --> Active: created by a console user (created_by_user_id) or an operator's SQL (none)
    Active --> Revoked: console DELETE (revoked_by_user_id), operator SQL or (from step A.7) organization deactivation (none)
    Revoked --> Revoked: console DELETE again (204, no write, no audit row)
    note right of Active
        Authenticates the machine API on every request
        (revoked_at IS NULL); last_used_at is sampled.
        At most max-active-per-project (20) per project
        for creation through the console.
    end note
    note right of Revoked
        The next machine request with the key is 401.
        ck_api_keys_revoker: a revoker only on a revoked key.
    end note
```

```mermaid
flowchart LR
    K[X-Api-Key] -->|ApiKeyAuthService| AK["ProjectIdentity(org, project, ApiKeyActor(keyId))"]
    T[Bearer token on a console project route] -->|ConsolePermissionInterceptor| UA["ProjectIdentity(org, project, UserActor(userId))"]
    AK --> R{DeliveryStore.replay}
    UA --> R
    R -->|ApiKeyActor| C1["delivery_cycles / delivery_replay_audit_events<br/>actor_api_key_id = key, actor_user_id NULL"]
    R -->|UserActor, a console replay of step A.6| C2["actor_user_id = user, actor_api_key_id NULL"]
    C1 --> CHK["ck_cycle_replay_fields and ck_replay_audit_one_actor:<br/>num_nonnulls(actor_api_key_id, actor_user_id) = 1"]
    C2 --> CHK
```

The columns and constraints are drawn in [5.5](05-data-model.md#55-users-organizations-memberships-and-the-organization-audit-log).

## 7.14 An endpoint change through a console mirror

Every machine operation on endpoints, subscriptions, events, deliveries, attempts and cycles, and
replay, has a console mirror under `/v1/console/projects/{projectId}/...` (step A.6 of
[AUTH_PLAN.md](../AUTH_PLAN.md)). A mirror runs its machine twin's handler with the twin's
parameters, so the services, SQL, validation and bodies are the machine API's. The console adds
the token, the permission of Section 6.3, `Cache-Control: no-store`, and, through the mutation
listener the existing service calls inside its own transaction, the organization lock and one
audit row. A machine request (an API key) has no console caller, so the same listener does
nothing. The URL's DNS resolution and SSRF check stay before the transaction (ADR-008). After the
organization row, the listener locks the project row `FOR KEY SHARE`, the lock the audit row's
composite foreign key takes at the end anyway: a machine endpoint creation holds the project row
`FOR UPDATE` and can wait for the console change's endpoint row (the same URL in the active-URL
unique index), so a late key-share wait would close a deadlock; taken first, the creation simply
waits for the console change to commit.

```mermaid
sequenceDiagram
    autonumber
    participant B as BFF
    participant I as ConsolePermissionInterceptor
    participant C as ConsoleEndpointController
    participant T as EndpointController (twin)
    participant S as EndpointService
    participant L as ConsoleAuditMutationListeners
    participant G as ConsoleMutationGuard
    participant PG as PostgreSQL

    B->>I: POST /v1/console/projects/{projectId}/endpoints (ENDPOINT_WRITE)
    I->>PG: membership of the caller in the project's active organization
    I->>I: TenantContext = ProjectIdentity(org, project, UserActor(user)), ConsoleContext = caller
    I->>C: handler (the projectId path variable is the interceptor's only)
    C->>T: createEndpoint(request), validated by the console method
    T->>S: createEndpoint(projectId from TenantContext, url, description)
    S->>S: SSRF check and DNS resolution, outside any transaction (ADR-008)
    rect rgb(225, 238, 255)
        Note over S,PG: tx: the service's existing transaction
        S->>L: beforeMutation(projectId, CREATE), the first statement
        opt kind ROTATE_SECRET and a console caller (A.8)
            L->>PG: charge endpoint-secret-rotate of the project (console_action_limits upsert)
            break quota used
                L-->>B: 429 console-rate-limited with Retry-After, rollback
            end
        end
        L->>G: lockActiveOrganizationOfProject(projectId)
        G->>PG: organization row FOR NO KEY UPDATE while active, caller's role re-read
        break deactivated, removed or role lowered after the interceptor's check
            G-->>B: 404 Project not found or 403, nothing written
        end
        L->>PG: SELECT 1 FROM projects WHERE id = ? AND organization_id = ? FOR KEY SHARE
        Note right of L: the audit row's foreign-key lock, taken before any other row
        S->>PG: SELECT ... FROM projects FOR UPDATE, count, INSERT endpoints (unchanged)
        S->>L: onEndpointCreated(projectId, endpointId), after the row change
        L->>PG: INSERT organization_audit_events ENDPOINT_CREATED, target ENDPOINT
        Note over S,PG: COMMIT
    end
    T-->>B: 201, the twin's body with its signing secret, Cache-Control no-store
```

| Mirror | Listener calls in the service's transaction | Audit row |
|---|---|---|
| create, update, enable, disable, delete, rotate-secret | `beforeMutation` first (deletion: after its two `SET LOCAL` timeouts, so they bound the locks), `on...` after the row change | `ENDPOINT_*`, target the endpoint, no details |
| subscribe, unsubscribe | the same in `EndpointSubscriptionService` | `SUBSCRIPTION_ADDED` / `SUBSCRIPTION_REMOVED`, target the endpoint, details `eventType` |
| enable an enabled endpoint, disable a disabled one, subscribe an existing subscription | `beforeMutation` only: no row changes | none |
| any read | none | none |

Sources: [`ConsoleEndpointController`](../../backend/src/main/java/com/hookrelay/endpoint/api/ConsoleEndpointController.java),
[`EndpointMutationListener`](../../backend/src/main/java/com/hookrelay/endpoint/application/EndpointMutationListener.java),
[`ConsoleAuditMutationListeners`](../../backend/src/main/java/com/hookrelay/organization/application/ConsoleAuditMutationListeners.java),
[`MutationListenerDefaults`](../../backend/src/main/java/com/hookrelay/config/MutationListenerDefaults.java)
(the no-op listeners while the console is disabled).

## 7.15 A replay through the console

The console replay is the machine replay (ADR-020) with the user as its actor: the same
preflight, the project's replay quota (shared with the project's machine replays; the project's
request quota is not charged for console requests), and `DeliveryStore.replay`'s one transaction,
whose first statement is now the listener's organization lock. An idempotent repeat, by any member
allowed to replay or by the machine client with the same key and reason, returns the original
cycle and its original actor and writes nothing.

```mermaid
sequenceDiagram
    autonumber
    participant B as BFF
    participant C as ConsoleDeliveryReplayController
    participant R as DeliveryReplayService
    participant Q as ReplayAdmissionLimiter
    participant D as DeliveryStore
    participant L as ConsoleAuditMutationListeners
    participant PG as PostgreSQL

    B->>C: POST /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay, Idempotency-Key (DELIVERY_REPLAY)
    C->>R: the twin's replay: projectId and UserActor(user) from TenantContext, key, reason
    R->>PG: preflight, read only: the delivery of the project, its endpoint enabled, its secret decrypts
    R->>Q: acquire(projectId), its own statement
    break the project's replay quota is used
        Q-->>B: 429 Project replay limit exceeded, Retry-After
    end
    R->>D: replay(projectId, deliveryId, UserActor, key, fingerprint, reason, policy)
    rect rgb(225, 238, 255)
        Note over D,PG: tx: DeliveryStore.replay
        D->>L: beforeReplay(projectId), the first statement
        L->>PG: organization row FOR NO KEY UPDATE while active, caller's role re-read
        L->>PG: project row FOR KEY SHARE
        D->>PG: endpoint row FOR SHARE, delivery row FOR UPDATE, the key looked up
        alt same key and reason as an earlier replay
            D-->>B: 200 replayed false, the original cycle (its original actor), nothing written
        else new replay
            D->>PG: INSERT delivery_cycles (actor_user_id), UPDATE deliveries to PENDING
            D->>PG: INSERT delivery_replay_audit_events (actor_user_id)
            D->>L: onReplayed(projectId, deliveryId, cycle)
            L->>PG: INSERT organization_audit_events DELIVERY_REPLAYED, details cycleNumber
            Note over D,PG: COMMIT
            C-->>B: 202 replayed true, Cache-Control no-store
        end
    end
```

Sources: [`ConsoleDeliveryReplayController`](../../backend/src/main/java/com/hookrelay/delivery/api/ConsoleDeliveryReplayController.java),
[`DeliveryMutationListener`](../../backend/src/main/java/com/hookrelay/delivery/application/DeliveryMutationListener.java),
[`DeliveryStore`](../../backend/src/main/java/com/hookrelay/delivery/repository/DeliveryStore.java),
[`DeliveryReplayService`](../../backend/src/main/java/com/hookrelay/delivery/application/DeliveryReplayService.java).

## 7.16 Deleting an account

`DELETE /v1/console/me` in three phases, every Keycloak call outside a transaction (the admin
client refuses one inside). Only an address Keycloak confirms as verified takes the address lock
of 7.9 and reaches other organizations' invitations. When Keycloak cannot be reached, the request
ends after transaction 1 with 202, and `UserOffboardingJob` repeats the remaining phases every 5
minutes; for an unconfirmed address it first asks Keycloak again and commits the confirmation and
the revocations before it deletes the Keycloak user.

```mermaid
sequenceDiagram
    autonumber
    participant B as BFF
    participant M as ConsoleMeController
    participant S as UserOffboardingService
    participant K as Keycloak Admin REST API
    participant A as OrganizationOffboardingAdapter
    participant PG as PostgreSQL

    B->>M: DELETE /v1/console/me, X-Confirm-Delete delete-my-account
    M->>S: requestDeletion(userId, subject)
    S->>PG: charge account-delete of the user: one autocommitted upsert, no transaction open (A.8, on attempt)
    break quota used (3 per 24 h)
        S-->>B: 429 console-rate-limited, Keycloak not asked, nothing changed
    end
    S->>K: GET /admin/realms/hookrelay/users/{subject}, no transaction open
    K-->>S: 200 live address and verification, 404, or unreachable
    rect rgb(225, 238, 255)
        Note over S,PG: transaction 1
        S->>PG: users row FOR NO KEY UPDATE, must be ACTIVE, with a 200 the live address stored
        S->>A: lockAndRemoveMemberships(userId, confirmed verified address or null)
        A->>PG: pg_advisory_xact_lock(address key), only for a confirmed address
        A->>PG: organizations of the memberships and invitations WHERE id = ANY ORDER BY id FOR NO KEY UPDATE
        A->>PG: memberships re-read under the locks
        alt only owner of an active organization
            A-->>S: those organizations, sorted
            S-->>B: 409 last-owner with organizationIds, rolled back
        else
            A->>PG: DELETE memberships, USER_DELETED audit rows
            A->>PG: revoke the address's open invitations, SYSTEM INVITATION_REVOKED rows (confirmed only)
            S->>PG: status DELETION_PENDING, deletion_email_confirmed
            Note over S,PG: COMMIT: every console request of the user is 401 from here
        end
    end
    alt Keycloak unreachable in step 3, or the deletion fails
        S-->>B: 202 DELETION_PENDING, the job retries
    else
        S->>K: DELETE /admin/realms/hookrelay/users/{subject} (404 counts as deleted)
        rect rgb(225, 238, 255)
            Note over S,PG: transaction 2
            S->>PG: users row FOR NO KEY UPDATE, still DELETION_PENDING
            S->>A: revokeOpenInvitations for a persisted confirmed address (the sweep)
            S->>PG: status DELETED, email, claims and name cleared
        end
        S-->>B: 204, Cache-Control no-store
    end
```

Sources: [`UserOffboardingService`](../../backend/src/main/java/com/hookrelay/auth/user/UserOffboardingService.java),
[`UserOffboardingJob`](../../backend/src/main/java/com/hookrelay/auth/user/UserOffboardingJob.java),
[`OrganizationOffboardingAdapter`](../../backend/src/main/java/com/hookrelay/organization/application/OrganizationOffboardingAdapter.java),
[`KeycloakAdminClient`](../../backend/src/main/java/com/hookrelay/auth/keycloak/KeycloakAdminClient.java).

## 7.17 Deactivating an organization

One transaction, owners only, the current name typed as confirmation. Machine access ends with
the commit (every key of the organization's projects revoked); accepted work does not: endpoints,
subscriptions and deliveries are untouched, and the dispatcher takes queued and retrying
deliveries to their terminal states.

```mermaid
sequenceDiagram
    autonumber
    participant B as BFF
    participant C as OrganizationConsoleController
    participant D as OrganizationDeactivationService
    participant PG as PostgreSQL
    participant W as Delivery engine

    B->>C: POST /v1/console/organizations/{organizationId}/deactivate, confirmName (ORG_DEACTIVATE)
    C->>D: deactivate(organizationId, confirmName)
    rect rgb(225, 238, 255)
        Note over D,PG: one transaction
        D->>PG: charge organization-deactivate of the organization, the first statement (A.8)
        break quota used
            D-->>B: 429 console-rate-limited with Retry-After, rollback
        end
        D->>PG: organization row FOR NO KEY UPDATE while active, caller's role re-read (owner)
        alt confirmName, trimmed, is not the name
            D-->>B: 400 The confirmation does not match the organization name, nothing changed
        else
            D->>PG: UPDATE organizations SET deactivated_at, deactivated_by_user_id
            D->>PG: UPDATE api_keys FROM projects: every active key revoked
            D->>PG: UPDATE organization_invitations: every open invitation revoked
            D->>PG: INSERT ORGANIZATION_DEACTIVATED, details revokedApiKeys and revokedInvitations
            Note over D,PG: COMMIT
        end
    end
    C-->>B: 200 deactivatedAt, revokedApiKeys, revokedInvitations
    Note over B,PG: from here: the keys answer 401, every console route of the organization 404
    W->>PG: claims due deliveries as before, they reach DELIVERED or DEAD_LETTER
```

Reactivation is an operator procedure under the organization's row lock that refuses an
organization without an ACTIVE owner
([identity-operations.md](../identity-operations.md#reactivating-a-deactivated-organization)); the
revoked keys stay revoked.

## 7.18 User lifecycle

```mermaid
stateDiagram-v2
    [*] --> Active: first console request with a valid token
    Active --> DeletionPending: transaction 1 of a deletion (console, or the operator procedure)
    DeletionPending --> Deleted: transaction 2 after Keycloak deleted the user or had none
    DeletionPending --> DeletionPending: job retry while Keycloak cannot be reached
    Deleted --> [*]
    note right of DeletionPending
        No membership left, every console request is 401,
        a confirmed verified address blocks invitations (409)
        and is serialized with them by the address lock.
    end note
    note right of Deleted
        Anonymous row kept for audit references, email, name
        and claims cleared; the address can be invited again.
    end note
```

A deletion pending seven days or more whose retry fails again is logged at ERROR and counted
([runbooks/keycloak-operations.md](../runbooks/keycloak-operations.md#stuck-offboarding)). The
table is drawn in [5.5](05-data-model.md#55-users-organizations-memberships-and-the-organization-audit-log).

## 7.19 Console rate limits: the request window and the action quotas

Every console request is charged once to its user's fixed window, and seven actions also to a
quota of their own per authenticated subject (step A.8, ADR-030 amendment). Both limiters run one
statement that reads the database clock once; no returned row means refused, and the window's end
gives `Retry-After`. `ON CONFLICT DO UPDATE` locks the conflicting row even when its `WHERE` is
false, so concurrent charges of one subject serialize: exactly the limit is admitted. The limiter's
row is always the operation's first lock (Section 5.6 of [AUTH_PLAN.md](../AUTH_PLAN.md), "Combined
order"). A database failure is a 503, never an admission.

```mermaid
sequenceDiagram
    autonumber
    participant B as BFF
    participant UI as ConsoleUserInterceptor
    participant RL as ConsoleRateLimiter
    participant S as A limited operation's service
    participant AL as ConsoleActionLimiter
    participant PG as PostgreSQL

    B->>UI: console request with a valid token, user resolved
    UI->>RL: acquire(userId)
    RL->>PG: WITH clock AS MATERIALIZED (SELECT clock_timestamp())<br/>INSERT INTO console_request_limits ... ON CONFLICT (user_id) DO UPDATE<br/>SET requests = 1 or requests + 1, window_end = new or kept<br/>WHERE window_end <= now OR requests < limit RETURNING requests (autocommit)
    break no row returned: the window is used
        RL->>PG: SELECT seconds until window_end
        UI-->>B: 429 console-rate-limited, Retry-After, no-store (before the permission check)
    end
    UI->>S: verified-email rule, permission check, then the handler
    alt charge-on-attempt (invitation-accept, account-delete, and checkout-start in B.5)
        S->>AL: acquire(action, subject), no transaction open
        AL->>PG: INSERT INTO console_action_limits ... ON CONFLICT (action, subject_id) DO UPDATE ... (autocommit)
        break no row returned
            S-->>B: 429 console-rate-limited, the operation does not run
        end
        S->>PG: the operation's own transaction (a failure there keeps the charge)
    else charge-on-success (every other action)
        rect rgb(225, 238, 255)
            Note over S,PG: the operation's transaction
            S->>AL: acquire(action, subject), the first statement
            AL->>PG: the same upsert, its row lock held to the end of the transaction
            break no row returned
                S-->>B: 429 console-rate-limited, rollback
            end
            S->>PG: user row, organization row, the operation's rows
            Note over S,PG: COMMIT counts the action, a rollback (409, 404, 400, 503) does not
        end
    end
    S-->>B: the operation's answer
```

| Action | Subject | Default | Charged |
|---|---|---|---|
| request window | user | 600 per 60 s | every console request, after the user is resolved |
| `organization-create` | user | 5 per 24 h | on success |
| `invitation-create` | organization | 30 per hour | on success |
| `invitation-accept` | user | 20 per hour | on attempt |
| `api-key-create` | project | 30 per hour | on success |
| `endpoint-secret-rotate` | project | 30 per hour, console rotations only | on success |
| `account-delete` | user | 3 per 24 h | on attempt, before the Keycloak lookup |
| `organization-deactivate` | organization | 3 per 24 h | on success (a refused attempt makes no outbound call) |
| `checkout-start` (Phase B) | organization | 10 per hour | on attempt (B.5) |

`ConsoleActionLimiter` refuses a charge-on-attempt action inside a transaction and a
charge-on-success action outside one. Sources:
[`ConsoleRateLimiter`](../../backend/src/main/java/com/hookrelay/auth/console/ConsoleRateLimiter.java),
[`ConsoleActionLimiter`](../../backend/src/main/java/com/hookrelay/auth/console/ConsoleActionLimiter.java),
[`ConsoleAction`](../../backend/src/main/java/com/hookrelay/console/ConsoleAction.java),
[`ConsoleRateLimitProperties`](../../backend/src/main/java/com/hookrelay/console/ConsoleRateLimitProperties.java),
[`V35__console_rate_limits.sql`](../../backend/src/main/resources/db/migration/V35__console_rate_limits.sql).

## 7.20 A fixed window

One row per user or per action and subject. A refused charge changes nothing; the first charge
after the window ended opens a new one. Retention rule R10 deletes rows whose window ended more
than a day ago ([6.7 retention job](06-operations.md#67-retention-job)).

```mermaid
stateDiagram-v2
    [*] --> Open: first charge, count 1, window_end = now + window
    Open --> Open: charge while count < limit, count + 1
    Open --> Full: charge that reaches the limit
    Full --> Full: charge refused (429, Retry-After = window_end - now), count unchanged
    Open --> Ended: window_end passes
    Full --> Ended: window_end passes
    Ended --> Open: next charge, count 1, a new window_end
    Ended --> [*]: retention R10, more than a day after window_end
```

## 7.21 Signing in: Authorization Code with PKCE, then the first console request

The dashboard's server-side BFF (`docs/FRONTEND_PLAN.md` F.2, `frontend/src/server/oidc/`; step
A.9's E2E test plays the same part against a real Keycloak) runs the code flow; the browser only
ever talks to the sign-in host and the dashboard, and holds only the opaque `__Host-` cookies. The
code is exchanged on Keycloak's internal address, yet every token carries the public issuer
(`KC_HOSTNAME` fixed, `KC_HOSTNAME_BACKCHANNEL_DYNAMIC`), which is the issuer the backend accepts.
In the beta the sign-in host is `https://<auth host>` and the internal address
`http://keycloak-edge:8080` (Keycloak's alias on the `edge` network only); in the test they are `http://localhost:18180` and `http://127.0.0.1:18180`.
Step F.3 runs the whole flow in Chromium and Firefox through Caddy against the real Keycloak and the
dashboard image (`frontend/e2e/auth.spec.ts`, `scripts/verify-dashboard-e2e.py`), and checks that
Caddy's access log of both hosts holds none of the code, state or session-state values.

```mermaid
sequenceDiagram
    autonumber
    participant U as Browser
    participant B as Dashboard BFF (F.2)
    participant KF as Keycloak, sign-in host
    participant KB as Keycloak, internal address
    participant SC as Console security chain
    participant UI as ConsoleUserInterceptor
    participant PG as PostgreSQL

    U->>B: GET /auth/login?returnTo=(a validated same-origin path)
    B->>B: login transaction: state, nonce, PKCE verifier (32 random bytes each),<br/>single use, 10 minutes
    B-->>U: 303 to the authorization endpoint: response_type=code, S256 challenge, state, nonce,<br/>Set-Cookie __Host-hr_login (HttpOnly, Secure, SameSite=Lax, 10 minutes)
    U->>KF: GET /realms/hookrelay/protocol/openid-connect/auth
    break redirect_uri is not the registered /auth/callback
        KF-->>U: 400 error page, no redirect
    end
    KF-->>U: login form, Keycloak's cookies on the sign-in host only
    U->>KF: POST the credentials to the form's action
    break wrong password, or the account is locked after 10 failures (brute-force detection)
        KF-->>U: login form again, no code (a locked account looks like a wrong password)
    end
    KF-->>U: 302 to /auth/callback?code&state&iss
    U->>B: GET /auth/callback?code&state&iss with __Host-hr_login
    B->>B: take the login transaction (gone when unknown, used or expired)
    break no transaction, state differs (constant-time compare) or iss differs
        B-->>U: 400 "Sign-in expired, start again", no session, no code exchange
    end
    B->>KB: POST .../token: code, redirect_uri and code_verifier, with client_secret_basic
    break verifier missing or wrong
        KB-->>B: 400 invalid_grant, and the code is spent
    end
    break no answer from the internal address in time (Keycloak unreachable)
        B-->>U: 502 "Sign-in is unavailable" with the request ID, no session
    end
    KB-->>B: access token (RS256, iss = sign-in host URL, aud hookrelay-api,<br/>azp hookrelay-dashboard, typ Bearer, 5 min), refresh and ID tokens
    B->>KB: GET .../certs (openid-client's non-repudiation checks)
    B->>B: ID token: RS256 signature, iss, aud hookrelay-dashboard, nonce, exp
    B->>B: delete any session of the incoming __Host-hr_session,<br/>store a new one under a new 256-bit ID (keyed by its SHA-256)
    B-->>U: 303 to returnTo, Set-Cookie __Host-hr_session (HttpOnly, Secure, SameSite=Lax,<br/>no Max-Age), __Host-hr_login cleared
    U->>B: GET the page with __Host-hr_session
    B->>SC: GET /v1/console/me with Authorization: Bearer (never a cookie)
    SC->>KB: GET .../certs when the kid is not cached (7.23)
    SC->>SC: signature, iss, aud, azp, typ, iat, exp
    break token rejected, ID or refresh token, or only cookies
        SC-->>B: 401 console-authentication-required
    end
    SC->>UI: authenticated
    UI->>PG: resolve or provision the users row of sub (the Keycloak user ID)
    UI-->>B: 200 the profile and memberships, Cache-Control no-store
```

`sub` is the user's ID in the Admin REST API, so account deletion (7.16) and the live claim lookups
act on the same user. Sources:
[`ConsoleKeycloakE2ETest`](../../backend/src/test/java/com/hookrelay/identity/ConsoleKeycloakE2ETest.java),
[`frontend/src/server/oidc/handlers.ts`](../../frontend/src/server/oidc/handlers.ts),
[`frontend/src/server/oidc/client.ts`](../../frontend/src/server/oidc/client.ts),
[`frontend/test/oidc-flow.test.ts`](../../frontend/test/oidc-flow.test.ts),
[`config/keycloak/hookrelay-realm.local.json`](../../config/keycloak/hookrelay-realm.local.json),
[`deploy/keycloak/realm/hookrelay-realm.json`](../../deploy/keycloak/realm/hookrelay-realm.json),
[`ConsoleJwtDecoderFactory`](../../backend/src/main/java/com/hookrelay/auth/console/ConsoleJwtDecoderFactory.java).
Decisions: [ADR-028](../architecture.md#adr-028-dashboard-identity--keycloak-authenticates-hookrelay-authorizes),
[ADR-029](../architecture.md#adr-029-console-api-authentication--spring-security-resource-server-beside-default-deny-api-key-admission),
[AUTH_PLAN.md](../AUTH_PLAN.md) Section 5.4 and D-A15.

## 7.22 Refreshing and signing out

Refresh tokens rotate (`revokeRefreshToken`, `refreshTokenMaxReuse` 0): each use returns a new one
and a second use of the old one is refused. Sign-out ends the Keycloak session; its refresh token
is refused afterwards. Sessions and keys live in database `keycloak`, so a Keycloak restart signs
nobody out.

```mermaid
sequenceDiagram
    autonumber
    participant U as Browser
    participant B as Dashboard BFF (F.2)
    participant KF as Keycloak, sign-in host
    participant KB as Keycloak, internal address

    Note over B: a request finds less than 30 s of access-token life left, and concurrent<br/>requests of the same session await one refresh (single flight)
    B->>KB: POST .../token grant_type=refresh_token (refresh token R1), client_secret_basic
    KB-->>B: 200 a new access token and refresh token R2, stored in the session
    B->>KB: R1 again (a replayed or stolen copy)
    KB-->>B: 400 invalid_grant
    Note over KB: a restart on the same database keeps the session: R2 is still redeemed
    U->>B: POST /auth/logout (a plain form, Origin checked by the proxy and the handler)
    B->>B: delete the session, clear __Host-hr_session, __Host-hr_login, __Host-hr_invite
    B-->>U: 303 to the end-session endpoint
    U->>KF: GET .../logout with id_token_hint, post_logout_redirect_uri and client_id
    break the post-logout URI is not exactly the registered /signed-out
        KF-->>U: 400 error page, no redirect, the session stays
    end
    KF-->>U: 302 to /signed-out?state, no error
    B->>KB: the session's refresh token
    KB-->>B: 400 invalid_grant: the session has ended
```

Sources: [`ConsoleKeycloakE2ETest`](../../backend/src/test/java/com/hookrelay/identity/ConsoleKeycloakE2ETest.java)
(refresh, sign-out and restart tests), [`frontend/src/server/session/verify.ts`](../../frontend/src/server/session/verify.ts),
[`frontend/test/logout.test.ts`](../../frontend/test/logout.test.ts), the realm files above,
[runbooks/keycloak-outage.md](../runbooks/keycloak-outage.md).

## 7.23 Which key validates a console token

The backend keeps the realm's key set in memory (one cache per instance, no scheduled refresh) and
fetches it from the JWKS URI before any controller and outside any transaction: the first fetch
and the refetch after the cache TTL on the request thread, the refetch for an unknown `kid` on one
shared virtual thread, which the request waits for at most 100 ms (`jwks-unknown-kid-wait`,
finding R9.1-D3). A new realm key (a rotation: add an active RS256 key with a higher priority than
the current one) gives new tokens an unknown `kid`, which triggers one fetch; if it takes longer
than the wait, the request is refused and the fetch carries on, so a retry validates. The old key
stays published, so tokens it signed stay valid until they expire. Keycloak keeps its keys in its
database, so a restart publishes the same set.

```mermaid
flowchart TB
    token["console request: Bearer token whose header names a kid"]
    cached{"key set fetched less than<br/>5 minutes ago, and kid in it?"}
    shared["one shared refetch off the request thread;<br/>the request waits for it at most 100 ms"]
    allowed{"fewer than two fetches<br/>in the last 30 seconds?"}
    fetch["GET the JWKS URI: 2 s connect and read timeouts,<br/>at most 64 KiB, no proxy, no redirect"]
    fresh{"kid in the fetched set?"}
    failed["failure: hookrelay_console_jwks_fetch_failures_total + 1<br/>(alert HookRelayConsoleJwksFetchFailing)"]
    tolerated{"last good set at most 1 hour old,<br/>and kid in it?"}
    verify{"RS256 signature valid, then iss, aud,<br/>azp, typ, iat and exp?"}
    accept["the user check of 7.1"]
    reject["401 console-authentication-required"]

    token --> cached
    cached -->|"yes"| verify
    cached -->|"no: the set is older than the cache TTL<br/>(on the request thread)"| allowed
    cached -->|"no: an unknown kid"| shared
    shared -->|"the refetch: rate limit, fetch, outage tolerance"| allowed
    shared -->|"wait expired (100 ms):<br/>the refetch carries on for a retry"| reject
    allowed -->|"no"| reject
    allowed -->|"yes"| fetch
    fetch -->|"200"| fresh
    fresh -->|"yes"| verify
    fresh -->|"no"| reject
    fetch -->|"connection failure, timeout,<br/>non-2xx, too large"| failed
    failed --> tolerated
    tolerated -->|"yes: Keycloak outage, outage tolerance"| verify
    tolerated -->|"no"| reject
    verify -->|"yes"| accept
    verify -->|"no"| reject
```

The values are the defaults of `hookrelay.console.oidc.*` (`jwks-cache-ttl` 5m,
`jwks-min-refetch-interval` 30s, `jwks-outage-tolerance` 1h, `jwks-connect-timeout` and
`jwks-read-timeout` 2s, `jwks-unknown-kid-wait` 100ms; past the wait the request takes the 401 and
the refetch's result serves the retry). Sources:
[`ConsoleJwtDecoderFactory`](../../backend/src/main/java/com/hookrelay/auth/console/ConsoleJwtDecoderFactory.java),
[`ConsoleProperties`](../../backend/src/main/java/com/hookrelay/console/ConsoleProperties.java),
[`ConsoleKeycloakE2ETest`](../../backend/src/test/java/com/hookrelay/identity/ConsoleKeycloakE2ETest.java)
(rotation and restart), `ConsoleAuthenticationHttpIntegrationTest` (an unknown-kid flood costs at
most two fetches per interval; an unreachable JWKS with a cached key answers 200, with an unknown
kid 401), `ConsoleJwksSlowEndpointHttpIntegrationTest` and
`ConsoleJwksKeyRotationHttpIntegrationTest` (a slow JWKS: the unknown-kid wait, the rotation
retry). Decision:
[ADR-029](../architecture.md#adr-029-console-api-authentication--spring-security-resource-server-beside-default-deny-api-key-admission).

## 7.24 A dashboard request: the proxy, the session and the loop breaker

`proxy.ts` runs before every route except the bundler's static files and the favicon. It never
reads the session store; the DAL does, during the render. A render cannot change cookies, so a
session that ends there loses only its store entry, and `/auth/session-ended` clears the cookie.
The loop breaker stops "backend 401, silent sign-in through Keycloak's SSO session, backend 401"
after one sign-in: the new session is less than 60 seconds old (`fresh=1`), or the 60-second
marker cookie is still there. The render's decisions are made by `dal/render.ts` without Next.js;
`dal/session.ts` turns them into Next.js's `redirect()` (307). The Bff that the render uses was
built by the instrumentation bundle, whose copy of `SessionEndedError` differs from the page's, so
the render recognises the console's 401 by the error's brand (`isSessionEndedError`), never with
`instanceof`.

```mermaid
sequenceDiagram
    autonumber
    participant U as Browser
    participant P as proxy.ts
    participant R as Page render (DAL)
    participant S as Session store (memory)
    participant H as /auth/session-ended
    participant C as Console API

    U->>P: request
    break POST, PUT, PATCH or DELETE whose Origin is missing, null or not exactly<br/>the dashboard origin, or whose Sec-Fetch-Site is not same-origin
        P-->>U: 403 "Forbidden" (Server Actions and route handlers alike)
    end
    break a path outside the public list without __Host-hr_session
        P-->>U: 303 /auth/login?returnTo=(path and query)
    end
    P->>R: forwarded with x-nonce, its Content-Security-Policy, x-request-id
    P-->>U: (on the response) the same CSP, Referrer-Policy same-origin, nosniff,<br/>Permissions-Policy, COOP and CORP same-origin, Cache-Control no-store
    R->>S: get(SHA-256 of the cookie): idle and absolute timeouts
    alt no live session
        R-->>U: 307 /auth/session-ended?returnTo=
    else less than 30 s of access-token life left
        R->>R: refresh once per session (7.22), invalid_grant ends the session,<br/>Keycloak unreachable with the token expired: 307 /auth/sign-in-unavailable (503, session kept)
    end
    R->>C: GET /v1/console/me, Bearer access token, X-Request-Id, no cookie
    alt 200 (validated with zod)
        R-->>U: the page, with display DTOs only
    else 401 (for example a user in DELETION_PENDING): SessionEndedError,<br/>recognised by isSessionEndedError
        R->>S: delete the entry
        R-->>U: 307 /auth/session-ended?returnTo= (and fresh=1 when the session<br/>is less than 60 s old)
    else another problem, a timeout or an invalid answer
        R-->>U: error page, the session stays
    end
    U->>H: GET /auth/session-ended
    alt the cookie names a live session (a crafted link)
        H-->>U: 303 to returnTo, nothing changed
    else fresh=1, or the marker __Host-hr_ended is present
        H-->>U: 200 "We could not open your dashboard": request ID,<br/>"Try again" link, "Sign out" form, cookie cleared, no redirect
    else
        H-->>U: 303 /auth/login?returnTo=, cookie cleared, marker set for 60 s
    end
```

Sources: [`frontend/src/proxy.ts`](../../frontend/src/proxy.ts),
[`frontend/src/server/dal/render.ts`](../../frontend/src/server/dal/render.ts),
[`frontend/src/server/dal/session.ts`](../../frontend/src/server/dal/session.ts),
[`frontend/src/server/errors.ts`](../../frontend/src/server/errors.ts),
[`frontend/src/server/oidc/handlers.ts`](../../frontend/src/server/oidc/handlers.ts),
[`frontend/test/proxy.test.ts`](../../frontend/test/proxy.test.ts),
[`frontend/test/session-ended.test.ts`](../../frontend/test/session-ended.test.ts) (the loop with a
persistent 401), [`frontend/test/cross-bundle.test.ts`](../../frontend/test/cross-bundle.test.ts),
[`frontend/test/standalone/standalone-server.check.ts`](../../frontend/test/standalone/standalone-server.check.ts)
(the built server). Decision:
[ADR-037](../architecture.md#adr-037-dashboard-backend-for-frontend--server-side-sessions-csrf-and-csp).

## 7.25 BFF session lifecycle

One entry of the in-memory store, keyed by the SHA-256 of the `__Host-hr_session` value. Idle
timeout 30 minutes and absolute lifetime 12 hours by default
(`HOOKRELAY_SESSION_IDLE_SECONDS`, `HOOKRELAY_SESSION_ABSOLUTE_SECONDS`), at most 10 entries per
Keycloak subject (the subject's least recently used is evicted) and 10,000 in all
(`HOOKRELAY_SESSION_MAX_ENTRIES`, the least recently used is evicted); nothing survives a restart.

```mermaid
stateDiagram-v2
    [*] --> Live: callback, new random ID (an incoming one is deleted first)
    Live --> Live: read (lastSeenAt rewritten at most once a minute)
    Live --> Refreshing: less than 30 s of access-token life left
    Refreshing --> Live: refresh grant, rotated tokens stored
    Refreshing --> Ended: invalid_grant, refused or invalid answer,<br/>or the refresh token expired
    Refreshing --> Live: Keycloak unreachable, token still valid
    Refreshing --> Unavailable: Keycloak unreachable, slower than 4 s or 5xx,<br/>token expired (307 /auth/sign-in-unavailable)
    Unavailable --> Refreshing: the first request 10 s or more after the failed attempt
    Refreshing --> Ended: the entry was deleted while the grant ran<br/>(sign-out in another tab); the new tokens are dropped
    Live --> Ended: backend 401 (endSessionForRender)
    Live --> Ended: sign-out (POST /auth/logout)
    Live --> Ended: idle or absolute timeout, at the next read or the 60 s sweep
    Live --> Ended: evicted (store full, or its subject's cap of 10) or BFF restart
    Ended --> [*]: /auth/session-ended clears the cookie
```

Sources: [`frontend/src/server/session/store.ts`](../../frontend/src/server/session/store.ts),
[`frontend/src/server/session/verify.ts`](../../frontend/src/server/session/verify.ts),
[`frontend/test/session-store.test.ts`](../../frontend/test/session-store.test.ts).
