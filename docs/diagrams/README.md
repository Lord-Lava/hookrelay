# HookRelay architecture diagrams

Mermaid diagrams of the whole application and of every flow implemented on this branch
(remediation phases 0 to 8, and Phase A: dashboard identity with Keycloak and the console API,
steps A.1 to A.9 of [`docs/AUTH_PLAN.md`](../AUTH_PLAN.md)). GitHub renders them in place; any
Mermaid 11 or later renderer works too. They complement, and never replace, the decisions in
[`docs/architecture.md`](../architecture.md) (ADR-001 to ADR-032) and the receiver contract in
[`docs/receiving-webhooks.md`](../receiving-webhooks.md).

**Source state.** The diagrams reflect the code, migrations V1 to V25, configuration, Compose files
and scripts of commit `2bb58f0` (`main` after the merge of remediation phase 8), read on
2026-12-05 on the branch `docs/approve-trivy-exceptions` at `73cf2da`, whose three later commits
change documentation, licence metadata and scan-exception records only. In Phase A (branch
`feature/phase-a-console-identity`), step A.3 of [`docs/AUTH_PLAN.md`](../AUTH_PLAN.md) added
[7](07-identity-and-console.md) and [5.5](05-data-model.md#55-users-organizations-memberships-and-the-organization-audit-log)
(migrations V26 to V28) and updated 1.3, 5.4 and 6.7; steps A.4 to A.8 added 7.7 to 7.20 and
extended 5.5. Step A.9 added 7.21 to 7.23 (sign-in, tokens and signing keys, as its end-to-end
tests prove them against a real Keycloak), drew Keycloak and the console in 1.1, 1.2, 6.1 and 6.6,
and redrew the package view 1.4 with the identity phase's packages. Step F.2 of
[`docs/FRONTEND_PLAN.md`](../FRONTEND_PLAN.md) drew the dashboard BFF into 7.21 and 7.22 and added
7.24 and 7.25. Where code and older prose
disagree, the diagrams follow the code. Update a diagram in the same change as the code it shows.

## Files and diagrams

| File | Diagram | Type |
|---|---|---|
| [01-system-overview.md](01-system-overview.md) | [1.1 System context](01-system-overview.md#11-system-context): actors, external systems, planned work | flowchart (C4 level 1) |
| | [1.2 Containers](01-system-overview.md#12-containers): Caddy, backend roles and the console, PostgreSQL, RabbitMQ, Keycloak, the dashboard, observability profile | flowchart (C4 level 2) |
| | [1.3 Backend components](01-system-overview.md#13-backend-components): packages and their main classes | flowchart (C4 level 3) |
| | [1.4 Package dependency direction](01-system-overview.md#14-package-dependency-direction): compile-time imports, the console package map | flowchart |
| [02-ingestion-and-outbox.md](02-ingestion-and-outbox.md) | [2.1 Edge and admission filters](02-ingestion-and-outbox.md#21-edge-and-admission-filters) | sequence |
| | [2.2 Validation, idempotency and the event plus outbox transaction](02-ingestion-and-outbox.md#22-validation-idempotency-and-the-event-plus-outbox-transaction) | sequence |
| | [2.3 Two concurrent requests with the same Idempotency-Key](02-ingestion-and-outbox.md#23-two-concurrent-requests-with-the-same-idempotency-key) | sequence |
| | [2.4 Outbox publisher](02-ingestion-and-outbox.md#24-outbox-publisher), with a failure table (broker outage, nack, return, timeout, crash, lost lease) | sequence |
| [03-delivery.md](03-delivery.md) | [3.1 Fan-out of one notification](03-delivery.md#31-fan-out-of-one-notification) | sequence |
| | [3.2 Fan-out failures, the rejection record and the broker DLQ](03-delivery.md#32-fan-out-failures-the-rejection-record-and-the-broker-dlq) | flowchart |
| | [3.3 Claiming due deliveries](03-delivery.md#33-claiming-due-deliveries), with the concurrency and fairness limits | sequence |
| | [3.4 One attempt](03-delivery.md#34-one-attempt): preflight, signing, outbound HTTP, recording | sequence |
| | [3.5 Response classification, Retry-After and backoff](03-delivery.md#35-response-classification-retry-after-and-backoff) | flowchart |
| | [3.6 Housekeeping](03-delivery.md#36-housekeeping-lease-recovery-endpoint-reconciliation-and-horizon-expiry): lease recovery, reconciliation, horizon expiry | flowchart |
| | [3.7 Dead letters and replay](03-delivery.md#37-dead-letters-and-replay) | sequence |
| | [3.8 Delivery state machine](03-delivery.md#38-delivery-state-machine), with a transition table | state |
| | [3.9 Other state machines](03-delivery.md#39-other-state-machines): outbox rows, attempts, cycles | state |
| [04-endpoints-and-security.md](04-endpoints-and-security.md) | [4.1 Endpoint registration and the signing secret](04-endpoints-and-security.md#41-endpoint-registration-and-the-signing-secret) | sequence |
| | [4.2 Changing, disabling, deleting endpoints and their subscriptions](04-endpoints-and-security.md#42-changing-disabling-deleting-endpoints-and-their-subscriptions): lock order and an operations table | flowchart |
| | [4.3 Encryption at rest, the key ring and the startup jobs](04-endpoints-and-security.md#43-encryption-at-rest-the-key-ring-and-the-startup-jobs) | flowchart |
| | [4.4 The signature a receiver verifies](04-endpoints-and-security.md#44-the-signature-a-receiver-verifies) | flowchart |
| | [4.5 SSRF protection in three layers](04-endpoints-and-security.md#45-ssrf-protection-in-three-layers) | flowchart |
| | [4.6 API-key authentication and tenant scoping](04-endpoints-and-security.md#46-api-key-authentication-and-tenant-scoping) | flowchart |
| | [4.7 Error answers](04-endpoints-and-security.md#47-error-answers-rfc-9457-problem-details): status to exception table | table |
| [05-data-model.md](05-data-model.md) | [5.1 Tenancy, API keys and per-project limits](05-data-model.md#51-tenancy-api-keys-and-per-project-limits) | entity relationship |
| | [5.2 Endpoints, events, outbox and fan-out](05-data-model.md#52-endpoints-events-outbox-and-fan-out) | entity relationship |
| | [5.3 Deliveries, cycles, attempts and replay audit](05-data-model.md#53-deliveries-cycles-attempts-and-replay-audit) | entity relationship |
| | [5.4 Important constraints and indexes](05-data-model.md#54-important-constraints-and-indexes) | table |
| | [5.5 Users, organizations, memberships and the organization audit log](05-data-model.md#55-users-organizations-memberships-and-the-organization-audit-log) | entity relationship |
| [06-operations.md](06-operations.md) | [6.1 Deployment of the beta host](06-operations.md#61-deployment-of-the-beta-host): networks, subnets, ports, egress policy, Keycloak, the dashboard | flowchart |
| | [6.2 Release pipeline](06-operations.md#62-release-pipeline) | flowchart |
| | [6.3 Deploying and rolling back with deploy.sh](06-operations.md#63-deploying-and-rolling-back-with-deploysh) | flowchart |
| | [6.4 Secrets flow](06-operations.md#64-secrets-flow), including the decided tmpfs unlock of ADR-025 | flowchart |
| | [6.5 Backups and the restore drill](06-operations.md#65-backups-and-the-restore-drill) | flowchart |
| | [6.6 Health, metrics and alert routing](06-operations.md#66-health-metrics-and-alert-routing) | flowchart |
| | [6.7 Retention job](06-operations.md#67-retention-job) | flowchart |
| [07-identity-and-console.md](07-identity-and-console.md) | [7.1 One console request: authentication, then authorization](07-identity-and-console.md#71-one-console-request-authentication-then-authorization) | sequence |
| | [7.2 Creating and renaming an organization](07-identity-and-console.md#72-creating-and-renaming-an-organization) | sequence |
| | [7.3 Changing a role, removing a member, leaving](07-identity-and-console.md#73-changing-a-role-removing-a-member-leaving) | sequence |
| | [7.4 The last-owner invariant at commit](07-identity-and-console.md#74-the-last-owner-invariant-at-commit), with two concurrent demotions | sequence |
| | [7.5 Membership lifecycle](07-identity-and-console.md#75-membership-lifecycle) | state |
| | [7.6 The organization audit log](07-identity-and-console.md#76-the-organization-audit-log) | flowchart |
| | [7.7 Inviting a person](07-identity-and-console.md#77-inviting-a-person) | sequence |
| | [7.8 Accepting an invitation](07-identity-and-console.md#78-accepting-an-invitation) | sequence |
| | [7.9 Address serialization with an account deletion](07-identity-and-console.md#79-address-serialization-with-an-account-deletion) | sequence |
| | [7.10 Invitation lifecycle](07-identity-and-console.md#710-invitation-lifecycle) | state |
| | [7.11 Creating and renaming a project](07-identity-and-console.md#711-creating-and-renaming-a-project), with the per-organization limit | sequence |
| | [7.12 Creating and revoking an API key](07-identity-and-console.md#712-creating-and-revoking-an-api-key): the raw key is shown once | sequence |
| | [7.13 API key lifecycle and the actor of a request](07-identity-and-console.md#713-api-key-lifecycle-and-the-actor-of-a-request) | state |
| | [7.14 An endpoint change through a console mirror](07-identity-and-console.md#714-an-endpoint-change-through-a-console-mirror) | sequence |
| | [7.15 A replay through the console](07-identity-and-console.md#715-a-replay-through-the-console) | sequence |
| | [7.16 Deleting an account](07-identity-and-console.md#716-deleting-an-account) | sequence |
| | [7.17 Deactivating an organization](07-identity-and-console.md#717-deactivating-an-organization) | sequence |
| | [7.18 User lifecycle](07-identity-and-console.md#718-user-lifecycle) | state |
| | [7.19 Console rate limits: the request window and the action quotas](07-identity-and-console.md#719-console-rate-limits-the-request-window-and-the-action-quotas) (step A.8) | sequence |
| | [7.20 A fixed window](07-identity-and-console.md#720-a-fixed-window) | state |
| | [7.21 Signing in: Authorization Code with PKCE, then the first console request](07-identity-and-console.md#721-signing-in-authorization-code-with-pkce-then-the-first-console-request) (step A.9) | sequence |
| | [7.22 Refreshing and signing out](07-identity-and-console.md#722-refreshing-and-signing-out) | sequence |
| | [7.23 Which key validates a console token](07-identity-and-console.md#723-which-key-validates-a-console-token): cache, rotation, outage tolerance | flowchart |
| | [7.24 A dashboard request: the proxy, the session and the loop breaker](07-identity-and-console.md#724-a-dashboard-request-the-proxy-the-session-and-the-loop-breaker) (step F.2) | sequence |
| | [7.25 BFF session lifecycle](07-identity-and-console.md#725-bff-session-lifecycle) | state |

## How to read them

1. Start with [1.1](01-system-overview.md#11-system-context) and
   [1.2](01-system-overview.md#12-containers) for the moving parts.
2. Follow one event end to end: [2.1](02-ingestion-and-outbox.md#21-edge-and-admission-filters),
   [2.2](02-ingestion-and-outbox.md#22-validation-idempotency-and-the-event-plus-outbox-transaction),
   [2.4](02-ingestion-and-outbox.md#24-outbox-publisher),
   [3.1](03-delivery.md#31-fan-out-of-one-notification),
   [3.3](03-delivery.md#33-claiming-due-deliveries), [3.4](03-delivery.md#34-one-attempt).
3. Read the state machines ([3.8](03-delivery.md#38-delivery-state-machine),
   [3.9](03-delivery.md#39-other-state-machines)) next to the data model
   ([5](05-data-model.md)): the CHECK constraints keep each state's columns consistent, and the
   application allows only the drawn transitions (`DeliveryStatus.requireTransitionTo` and the
   status predicates of each `UPDATE`); no constraint forbids a transition by itself.
4. Each diagram names its source files and ADRs below it; open them for the details the
   diagrams aggregate.

Throughout, delivery is **at least once, never exactly once**
([ADR-004](../architecture.md#adr-004-at-least-once-not-exactly-once)): outbox publication and
webhook attempts can repeat, the fan-out consumer deduplicates by event, and receivers deduplicate
by `webhook-id`.

## Legend

The C4 levels are drawn as Mermaid `flowchart` diagrams with subgraphs and one set of `classDef`
styles, because Mermaid's `C4Context` syntax is experimental and lays out poorly on GitHub.

```mermaid
flowchart LR
    person["Person or actor"]:::person
    system["HookRelay as a whole"]:::system
    container["Container or process"]:::container
    component["Component or package"]:::component
    store[("Database, queue or volume")]:::store
    external["External system"]:::external
    planned["Planned, not built"]:::planned
    decision{"Decision"}
    person -->|"solid: call, request or data flow that the code performs"| system
    container -.->|"dashed: optional, probe, profile-only or planned"| planned

    classDef person fill:#08427b,stroke:#052e56,color:#ffffff
    classDef system fill:#1168bd,stroke:#0b4884,color:#ffffff
    classDef container fill:#438dd5,stroke:#2e6295,color:#ffffff
    classDef component fill:#85bbf0,stroke:#5d82a8,color:#000000
    classDef store fill:#f5d76e,stroke:#b8a046,color:#000000
    classDef external fill:#8a8a8a,stroke:#5f5f5f,color:#ffffff
    classDef planned fill:#ffffff,stroke:#999999,color:#666666,stroke-dasharray:5 5
```

| Element | Meaning |
|---|---|
| dark blue box | a person or a customer system outside HookRelay |
| blue box | HookRelay itself (context view) or one of its containers |
| light blue box | a component: a package or class group inside the backend |
| yellow cylinder | PostgreSQL, RabbitMQ, a Docker volume or a backup repository |
| grey box | an external system HookRelay calls or is called by |
| white dashed box | planned or profile-only; no code on this branch, or not on the beta host |
| solid arrow `-->` | a call, request or data flow the code performs |
| dashed arrow `-.->` | an optional or conditional flow: a health probe, the observability profile, a planned step, an import that breaks a rule |
| shaded `rect` block in a sequence diagram, labelled `tx` | exactly one PostgreSQL transaction, from its first statement to its commit or rollback; everything outside such a block runs with no transaction open (single autocommitted statements, or no database at all). Every HTTP request and every broker call is outside |
| `Note ... tx ...` without shading | a transaction boundary where two transactions overlap in time (diagram 2.3) |
| `break` block | an early answer: the flow stops there |
| `alt` / `else` block | the branches of one decision |
| dotted relationship in an ER diagram | a logical reference without a foreign key |

Numbers in the diagrams are the defaults of [`application.yml`](../../backend/src/main/resources/application.yml)
and the record defaults of the `*Properties` classes; deployments can change them within the
validated ranges.
