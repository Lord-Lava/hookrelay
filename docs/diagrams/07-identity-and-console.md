# 7. Identity and the console API

The console API (`/v1/console/**`) serves the dashboard's backend-for-frontend (BFF) only, with
Keycloak access tokens, never with API keys ([AUTH_PLAN.md](../AUTH_PLAN.md) Section 5,
[ADR-029](../architecture.md#adr-029-console-api-authentication--spring-security-resource-server-beside-default-deny-api-key-admission)).
This file shows the authorization model of step A.3: organizations, memberships with one of four
roles, the permission check on every console request, the last-owner invariant and the
organization audit log ([ADR-030](../architecture.md#adr-030-organizations-memberships-roles-and-the-console-permission-model),
[ADR-031](../architecture.md#adr-031-human-actors-and-the-organization-audit-log)). Steps A.4 to
A.8 add their flows here. The tables are drawn in [5.5](05-data-model.md#55-users-organizations-memberships-and-the-organization-audit-log).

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
        else PATCH with the same role
            M->>M: no write, no audit row
        else DELETE
            M->>PG: DELETE FROM organization_memberships
            M->>PG: INSERT audit MEMBERSHIP_LEFT (self) or MEMBERSHIP_REMOVED, details role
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

A membership is the only source of a user's authority in an organization. Step A.3 creates one
only with a new organization (the creator becomes owner) or through the operator procedure of
[identity-operations.md](../identity-operations.md); step A.4 adds accepted invitations.

```mermaid
stateDiagram-v2
    [*] --> Owner: organization created (creator),<br/>or operator assignment to an organization without an owner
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
`MEMBERSHIP_LEFT`, `MEMBERSHIP_REMOVED`, or for creation `ORGANIZATION_CREATED` (console) and
`MEMBERSHIP_ADDED` (operator, actor `OPERATOR`).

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
