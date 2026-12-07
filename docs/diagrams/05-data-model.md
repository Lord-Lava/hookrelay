# 5. Data model

The schema after all Flyway migrations V1 to V28 in
[`backend/src/main/resources/db/migration`](../../backend/src/main/resources/db/migration). Flyway
also keeps its own `flyway_schema_history` table, not drawn. The model is split into four diagrams
that share a few entities; a shared entity is drawn with its key columns only after its first
appearance. `PK`, `FK` and `UK` mark primary-key, foreign-key and unique columns; a dotted
relationship line is a logical reference without a foreign key. Almost every table carries
`project_id`, and the delivery tables use composite foreign keys `(project_id, ...)` so that a row
can only reference rows of its own project
([ADR-005](../architecture.md#adr-005-tenant-identity-comes-from-credentials),
[ADR-012](../architecture.md#adr-012-delivery-persistence-foundation-phase-3-step-1)).

## 5.1 Tenancy, API keys and per-project limits

`project_request_limits` and `project_replay_limits` hold one fixed-window row per project, shared
by every instance (`ProjectRateLimiter`, `ReplayAdmissionLimiter`). The columns V28 adds to
`organizations` (creator, update time, deactivation) and the user columns V30 and V31 add to
`projects` and `api_keys` (step A.5) are drawn in
[5.5](#55-users-organizations-memberships-and-the-organization-audit-log). Keys are never stored in
plaintext: `key_hash` is the SHA-256 hex of the whole key, and `key_prefix` is the indexed lookup
part. A key created through the console (step A.5) is a row of the same table.

```mermaid
erDiagram
    organizations ||--o{ projects : owns
    projects ||--o{ api_keys : "authenticated by"
    projects ||--o| project_request_limits : "request window"
    projects ||--o| project_replay_limits : "replay window"

    organizations {
        uuid id PK
        varchar name
        timestamptz created_at
    }
    projects {
        uuid id PK
        uuid organization_id FK
        varchar name "unique with organization_id, environment"
        varchar environment "development, staging or production"
        timestamptz created_at
    }
    api_keys {
        uuid id PK
        uuid project_id FK
        varchar name
        varchar key_prefix UK
        char key_hash "SHA-256 hex, 64 characters"
        timestamptz created_at
        timestamptz last_used_at "sampled, at most once per 60 s"
        timestamptz revoked_at "set means refused"
    }
    project_request_limits {
        uuid project_id PK, FK
        timestamptz window_end
        int requests
    }
    project_replay_limits {
        uuid project_id PK, FK
        timestamptz window_end
        int requests
    }
```

## 5.2 Endpoints, events, outbox and fan-out

`endpoint_subscriptions` has no `project_id`: it is reached only through its endpoint, and every
subscription query joins or locks the endpoint with the project predicate first. The outbox row
names its event in `aggregate_id` without a foreign key. `event_fanouts` is the proof that an
event was fanned out and holds the frozen body every attempt sends. `endpoint_dispatch_controls`
is the per-endpoint lock row of the claim; its `window_started_at`, `starts` and `last_served_at`
columns (V9) are not read or written by the code. `fanout_rejections` deliberately has no foreign
key: it must record notifications whose identifiers are unknown or malformed.

```mermaid
erDiagram
    projects ||--o{ endpoints : owns
    projects ||--o{ events : owns
    projects ||--o{ outbox_messages : owns
    projects ||--o{ endpoint_audit_events : owns
    endpoints ||--o{ endpoint_subscriptions : "receives event types"
    endpoints ||--o{ endpoint_audit_events : "secret rotations"
    endpoints ||--o| endpoint_dispatch_controls : "claim lock row"
    events ||..o| outbox_messages : "aggregate_id, no FK"
    events ||--o| event_fanouts : "frozen body, recipient count"
    events |o..o{ fanout_rejections : "event_id, no FK"

    projects {
        uuid id PK
    }
    endpoints {
        uuid id PK "unique with project_id"
        uuid project_id FK
        text url "canonical, unique per project while not deleted"
        varchar description
        text signing_secret_ciphertext "AES-256-GCM, base64"
        bytea signing_secret_nonce "12 bytes"
        varchar signing_secret_key_version
        smallint signing_secret_format "1 legacy, 2 bound to the row"
        boolean enabled "requires a secret"
        timestamptz url_changed_at
        timestamptz deleted_at "soft delete"
        timestamptz created_at
        timestamptz updated_at
    }
    endpoint_subscriptions {
        uuid id PK
        uuid endpoint_id FK
        varchar event_type "unique per endpoint while not deleted"
        timestamptz deleted_at "soft delete"
        timestamptz created_at
    }
    endpoint_audit_events {
        uuid id PK
        uuid project_id FK
        uuid endpoint_id FK
        varchar action "SECRET_ROTATED"
        timestamptz created_at
    }
    endpoint_dispatch_controls {
        uuid project_id PK, FK
        uuid endpoint_id PK, FK
        timestamptz window_started_at "unused"
        int starts "unused"
        timestamptz last_served_at "unused"
    }
    events {
        uuid id PK "unique with project_id"
        uuid project_id FK
        varchar event_type
        jsonb payload "JSON object"
        varchar idempotency_key "unique per project when set"
        char request_fingerprint "SHA-256 hex"
        timestamptz created_at
    }
    outbox_messages {
        uuid id PK "also the AMQP messageId"
        uuid project_id FK
        uuid aggregate_id "the event id"
        varchar message_type "EVENT_INGESTED only"
        jsonb payload "version 2 envelope"
        varchar status "PENDING, IN_FLIGHT, PUBLISHED"
        int publish_attempts
        timestamptz available_at "due time"
        timestamptz locked_until "lease"
        varchar locked_by "lease owner"
        varchar last_error "reason code"
        timestamptz created_at
        timestamptz published_at
    }
    event_fanouts {
        uuid project_id PK, FK
        uuid event_id PK, FK
        timestamptz snapshot_at
        int recipient_count "0 to 1000"
        varchar body_version "v1"
        bytea body "2 to 270336 bytes"
    }
    fanout_rejections {
        uuid id PK
        uuid project_id "nullable"
        uuid outbox_id "nullable"
        uuid event_id "nullable"
        varchar message_id
        varchar reason "MALFORMED to CONTENTION_EXHAUSTED"
        varchar detail "exception class only"
        int body_bytes
        boolean redelivered
        varchar consumer_instance
        timestamptz rejected_at
    }
```

## 5.3 Deliveries, cycles, attempts and replay audit

A delivery is one event for one endpoint (unique `(event_id, endpoint_id)`). Its current cycle is
duplicated on the row (`cycle_number`, `cycle_attempt_count`, `cycle_started_at`, `cycle_deadline`,
`policy_version`, `max_attempts`) for the claim. Cycle 0 has no actor; a replay cycle must name
exactly one actor, the API key or (from step A.6's console replay) the user that requested it
(`ck_cycle_replay_fields`, V32, which replaced V9's CHECK that required an API key); its audit
row names the same actor (`ck_replay_audit_one_actor`, V33). `fk_delivery_current_cycle` to `delivery_cycles`
is `DEFERRABLE INITIALLY DEFERRED`, so a delivery and its cycle 0 are inserted in one transaction.
`destination_url` is the URL the current cycle sends to, kept in step with the endpoint by
retargeting. `delivery_attempts.error_category` (V8) is not written by the code.

```mermaid
erDiagram
    projects ||--o{ deliveries : owns
    events ||--o{ deliveries : "one per recipient"
    endpoints ||--o{ deliveries : "sent to"
    deliveries ||--|{ delivery_cycles : "cycle 0, then one per replay"
    deliveries ||--o{ delivery_attempts : "attempt history"
    delivery_cycles ||--o{ delivery_attempts : "attempts of the cycle"
    deliveries ||--o{ delivery_replay_audit_events : "replays"
    delivery_cycles ||--o| delivery_replay_audit_events : "opened by"
    api_keys |o--o{ delivery_cycles : "actor, replay cycles only"
    api_keys |o--o{ delivery_replay_audit_events : "actor, or"
    users |o--o{ delivery_cycles : "actor (V32)"
    users |o--o{ delivery_replay_audit_events : "actor (V33)"

    projects {
        uuid id PK
    }
    events {
        uuid id PK
        uuid project_id FK
    }
    endpoints {
        uuid id PK
        uuid project_id FK
    }
    api_keys {
        uuid id PK
        uuid project_id FK
    }
    users {
        uuid id PK
    }
    deliveries {
        uuid id PK "unique with project_id"
        uuid project_id FK
        uuid event_id FK "unique with endpoint_id"
        uuid endpoint_id FK
        text destination_url "https, 9 to 2048 bytes"
        varchar status "six states, CHECK ck_delivery_status"
        int attempt_count "lifetime"
        int cycle_number FK "current cycle"
        int cycle_attempt_count "at most max_attempts"
        timestamptz cycle_started_at
        timestamptz cycle_deadline
        varchar policy_version
        int max_attempts "1 to 100"
        timestamptz next_attempt_at "only when PENDING or RETRY_SCHEDULED"
        varchar lease_owner "only when IN_PROGRESS"
        uuid lease_token "fences the attempt"
        timestamptz lease_expires_at
        timestamptz terminal_at "only when terminal"
        varchar last_error_code
        timestamptz created_at
        timestamptz updated_at
    }
    delivery_cycles {
        uuid project_id PK, FK
        uuid delivery_id PK, FK
        int cycle_number PK
        timestamptz started_at
        timestamptz deadline
        varchar policy_version
        int max_attempts
        varchar terminal_status "null while open"
        timestamptz terminal_at
        varchar replay_key "unique per delivery, cycles above 0"
        char replay_fingerprint
        uuid actor_api_key_id FK "exactly one actor on a replay cycle"
        uuid actor_user_id FK "V32"
        varchar reason
    }
    delivery_attempts {
        uuid id PK
        uuid project_id FK
        uuid delivery_id FK
        int attempt_number "unique per delivery"
        int cycle_number FK
        uuid lease_token
        varchar outcome "STARTED to ABORTED"
        int http_status
        text response_body "always NULL"
        varchar error_code
        varchar error_category "unused"
        bigint duration_ms
        timestamptz started_at
        timestamptz completed_at
        timestamptz attempted_at
    }
    delivery_replay_audit_events {
        uuid id PK
        uuid project_id FK
        uuid delivery_id FK
        int previous_cycle_number
        int new_cycle_number FK "previous plus 1"
        uuid actor_api_key_id FK "nullable since V33, exactly one actor"
        uuid actor_user_id FK "V33"
        char replay_fingerprint
        varchar action "REPLAYED"
        timestamptz created_at
    }
```

## 5.4 Important constraints and indexes

| Table | Constraint or index (migration) | Why |
|---|---|---|
| `events` | `uq_events_project_idempotency` unique `(project_id, idempotency_key)` where the key is set (V1) | the idempotency decision of ingestion, also under concurrency |
| `events`, `endpoints`, `api_keys`, `deliveries` | `UNIQUE (project_id, id)` (V10) | targets of the composite tenant foreign keys |
| `events` | `idx_events_project_created`, `idx_events_project_type_created` (V1), `idx_events_created_at` (V19) | reads by project; retention |
| `outbox_messages` | CHECK `outbox_ingestion_message_type` (V6); `idx_outbox_pending_due` and `idx_outbox_inflight_expiry` (V17); `idx_outbox_published_purge` (V19); `idx_outbox_unpublished_created` (V23); `idx_outbox_aggregate` (V1) | batch claim, lease recovery, retention, backlog age |
| `endpoints` | `idx_endpoints_project_url_active` unique `(project_id, url)` where not deleted (V5); CHECK `enabled_endpoint_has_secret` (V6); CHECK `ck_endpoint_signing_secret_format` (V13); `idx_endpoints_url_changed_at` (V16); `idx_endpoints_deleted` (V19) | URL identity; no enabled endpoint without a secret; reconciliation; retention |
| `endpoint_subscriptions` | `idx_active_endpoint_subscription` unique `(endpoint_id, event_type)` where not deleted (V2); `idx_subscriptions_type_active` (V11) | idempotent subscribe; fan-out recipient selection |
| `deliveries` | CHECKs `ck_delivery_status`, `ck_delivery_counts`, `ck_delivery_policy`, `ck_delivery_lease`, `ck_delivery_due`, `ck_delivery_terminal` (V10), `ck_delivery_destination` 2,048 bytes (V15) | the state machine's column invariants |
| `deliveries` | `idx_deliveries_endpoint_due`, `idx_deliveries_endpoint_inflight`, `idx_deliveries_lease_expiry`, `idx_deliveries_cycle_deadline` (V12); `idx_deliveries_due`, `idx_deliveries_expired_lease`, `idx_deliveries_history`, `idx_deliveries_endpoint_active` (V11) | claim head per endpoint, the in-flight check, housekeeping |
| `deliveries` | `idx_deliveries_endpoint` (V19); `idx_deliveries_dead_lettered` (V24); `idx_deliveries_endpoint_history`, `idx_deliveries_event`, `idx_deliveries_project_created` (V25) | retention, dead-letter gauges, keyset read API |
| `delivery_attempts` | `UNIQUE (delivery_id, attempt_number)` (V1); `uq_attempt_started` at most one `STARTED` per delivery (V11); CHECKs `ck_attempt_outcome`, `ck_attempt_completion`, `ck_attempt_success`, `ck_attempt_unknown`, `ck_attempt_response` (V10) | one attempt in flight; no stored response body |
| `delivery_cycles` | primary key `(project_id, delivery_id, cycle_number)`; `ck_cycle_replay_fields` (V32, replacing V9's replay-column CHECK; `num_nonnulls(actor_api_key_id, actor_user_id) = 1` on replay cycles); `fk_cycle_actor_user` (V32); `uq_delivery_cycle_replay_key` `(project_id, delivery_id, replay_key)` (V14) | replay idempotency per delivery; exactly one actor per replay |
| `delivery_replay_audit_events` | `uq_replay_audit_cycle`, CHECK `new_cycle_number = previous_cycle_number + 1` (V14); `ck_replay_audit_one_actor`, `fk_replay_audit_actor_user` (V33) | exactly one audit row per replay, naming exactly one actor |
| `fanout_rejections` | CHECK `ck_fanout_rejection_reason` and bounded-text CHECKs; `idx_fanout_rejections_time`, `idx_fanout_rejections_event` (V22) | durable record of every broker-DLQ reject |
| `users` | `uq_users_subject` unique `(identity_provider, subject)`, CHECKs `ck_users_email_pair` and `ck_users_deletion`, `idx_users_email_active` (V26) | one row per Keycloak subject; each status keeps its columns consistent |
| `projects` | `uq_projects_organization_id` unique `(organization_id, id)` (V27); `UNIQUE (organization_id, name, environment)` (V1); `fk_projects_created_by` (V30) | target of the audit log's composite tenant foreign key; the console's `ON CONFLICT` on project creation |
| `api_keys` | `key_prefix` unique (V1); `fk_api_keys_created_by`, `fk_api_keys_revoked_by`, CHECK `ck_api_keys_revoker` (a revoker only on a revoked key), `idx_api_keys_project_active` `(project_id, created_at DESC, id DESC)` where not revoked (V31) | the console's `ON CONFLICT (key_prefix)` on key creation; who created and revoked a key; the active-key list and count |
| `organization_memberships` | primary key `(organization_id, user_id)`, role CHECK; `idx_memberships_user` `(user_id, organization_id)`, `idx_memberships_org_created` (V28) | one membership per user and organization; the access lookup of every console request; member pages |
| `organization_memberships` | deferred constraint trigger `trg_organization_has_owner`, error `ck_organization_has_owner` (V28) | an active organization keeps at least one owner, checked at commit under the organization row lock ([7.4](07-identity-and-console.md#74-the-last-owner-invariant-at-commit)) |
| `organization_audit_events` | `ck_audit_actor`; `fk_org_audit_project` `(organization_id, project_id)` to `projects`; details object of at most 2,048 bytes; `idx_org_audit_org_created`, `idx_org_audit_created`; trigger `trg_org_audit_append_only` (V28) | a user actor names its user; a project only of the row's own organization; append-only except the retention purge |
| `organization_invitations` | `uq_invitation_token` unique `token_hash` (64 lower-case hex characters by CHECK); `uq_invitation_open_email` unique `(organization_id, email_normalized)` where neither accepted nor revoked; CHECKs `ck_invitation_expiry`, `ck_invitation_single_outcome`, `ck_invitation_accepted_pair`, `ck_invitation_revoked_pair`, lower-case address with an `@`, role; `idx_invitations_org_created`, `idx_invitations_closed`, `idx_invitations_open_address` (V29) | only the token's SHA-256 is stored and found by equality; one open invitation per organization and address; accepted or revoked, never both, each with its user; list pages; retention rule R9 |
| `console_request_limits`, `console_action_limits` | primary keys `user_id` and `(action, subject_id)`; CHECKs `requests > 0`, `count > 0` and the action pattern; `user_id` references `users` (V35) | the limiters' `ON CONFLICT` upsert, one row per window; its row lock serializes one subject's charges, so exactly the limit is admitted |

Removed by later migrations: table `project_dispatch_controls` (V9, dropped by V20), index
`idx_outbox_claimable` (V18), `idx_deliveries_due_global` (V21) and the project-wide
`uq_delivery_cycle_replay` (replaced by V14). Migrations are forward-only and state their lock
behaviour ([ADR-027](../architecture.md#adr-027-schema-migration-policy--forward-only-flyway-with-stated-lock-behaviour)).

## 5.5 Users, organizations, memberships and the organization audit log

`users` (V26, step A.2) holds one row per Keycloak subject, created on the subject's first console
request; it carries no role. Authority comes only from `organization_memberships` (V28, step A.3),
one row per user and organization with one of four lower-case roles. `organization_audit_events`
records every console mutation in the mutation's transaction; a USER row names its user, an
OPERATOR or SYSTEM row names none. Users are never deleted while rows reference them (step A.7
anonymises them). Legacy organizations created before V28 have no memberships until an operator
assigns an owner ([identity-operations.md](../identity-operations.md)). `organization_invitations`
(V29, step A.4) holds email-bound, single-use invitations: the SHA-256 of the token, never the
token, the invited role, the expiry by the database clock and at most one outcome (accepted or
revoked, with the user); nothing references its rows, which retention rule R9 deletes 30 days after
they closed. V30 and V31 (step A.5) record the console user who created a project or an API key
and who revoked a key; the columns stay empty for rows an operator wrote with SQL. V35 (step A.8)
adds the console limiters' fixed windows: `console_request_limits`, one row per user, and
`console_action_limits`, one row per action and subject (a user, an organization or a project, so
without a foreign key); retention rule R10 deletes rows whose window ended more than a day ago.

```mermaid
erDiagram
    users ||--o{ organization_memberships : "member through"
    organizations ||--o{ organization_memberships : "has members"
    organizations ||--o{ projects : owns
    organizations ||--o{ organization_audit_events : "audit log"
    projects |o--o{ organization_audit_events : "optional project of the same organization"
    users |o--o{ organization_audit_events : "actor of USER rows"
    users |o--o{ organizations : "created by, deactivated by"
    organizations ||--o{ organization_invitations : "invites"
    users ||--o{ organization_invitations : "created by, accepted by, revoked by"
    users |o--o{ projects : "created by (V30)"
    users ||--o| console_request_limits : "request window (V35)"
    projects ||--o{ api_keys : "authenticated by"
    users |o--o{ api_keys : "created by, revoked by (V31)"

    users {
        uuid id PK
        varchar identity_provider "keycloak"
        varchar subject UK "Keycloak sub, unique with identity_provider"
        varchar email "nullable, at most 320"
        varchar email_normalized "lower case, nullable"
        boolean email_verified "stored, authoritative"
        varchar display_name "nullable"
        varchar status "ACTIVE, DELETION_PENDING or DELETED"
        timestamptz created_at
        timestamptz last_seen_at
    }
    organizations {
        uuid id PK
        varchar name "1 to 120 characters"
        timestamptz created_at
        uuid created_by_user_id FK "V28, nullable"
        timestamptz updated_at "V28"
        timestamptz deactivated_at "V28, set means deactivated"
        uuid deactivated_by_user_id FK "V28"
    }
    organization_memberships {
        uuid organization_id PK, FK
        uuid user_id PK, FK
        varchar role "owner, admin, developer or viewer"
        timestamptz created_at "joinedAt of the member list"
        timestamptz updated_at
        uuid created_by_user_id FK "nullable"
    }
    projects {
        uuid id PK "unique with organization_id (V27)"
        uuid organization_id FK
        uuid created_by_user_id FK "V30, nullable"
        timestamptz updated_at "V30, set by a rename"
    }
    api_keys {
        uuid id PK
        uuid project_id FK
        varchar key_prefix UK
        uuid created_by_user_id FK "V31, nullable"
        timestamptz revoked_at
        uuid revoked_by_user_id FK "V31, only when revoked"
    }
    organization_audit_events {
        uuid id PK
        uuid organization_id FK
        uuid project_id FK "nullable, composite with organization_id"
        varchar actor_type "USER, OPERATOR or SYSTEM"
        uuid actor_user_id FK "set exactly for USER"
        varchar action "an AuditAction name"
        varchar target_type "an AuditTargetType name"
        uuid target_id "nullable"
        jsonb details "allowlisted object, at most 2048 bytes"
        varchar request_id "nullable, at most 64"
        timestamptz created_at
    }
    organization_invitations {
        uuid id PK
        uuid organization_id FK
        varchar email_normalized "lower case, 3 to 320, one open row per organization"
        varchar role "owner, admin, developer or viewer"
        char token_hash UK "hex SHA-256 of the token"
        uuid created_by_user_id FK
        timestamptz created_at
        timestamptz expires_at "created_at plus ttl, database clock"
        timestamptz accepted_at "nullable"
        uuid accepted_by_user_id FK "set exactly with accepted_at"
        timestamptz revoked_at "nullable, never with accepted_at"
        uuid revoked_by_user_id FK "set exactly with revoked_at"
    }
    console_request_limits {
        uuid user_id PK, FK "one row per user"
        timestamptz window_end "end of the fixed window, database clock"
        integer requests "requests counted in the window, at least 1"
    }
    console_action_limits {
        varchar action PK "an action key, ^[a-z][a-z-]{2,31}$"
        uuid subject_id PK "user, organization or project ID, no foreign key"
        timestamptz window_end "end of the fixed window, database clock"
        integer count "actions counted in the window, at least 1"
    }
```

Sources: migrations
[`V26`](../../backend/src/main/resources/db/migration/V26__console_users.sql),
[`V27`](../../backend/src/main/resources/db/migration/V27__projects_organization_unique.sql),
[`V28`](../../backend/src/main/resources/db/migration/V28__organizations_memberships_audit.sql),
[`V29`](../../backend/src/main/resources/db/migration/V29__organization_invitations.sql),
[`V30`](../../backend/src/main/resources/db/migration/V30__console_project_actor_columns.sql) to
[`V34`](../../backend/src/main/resources/db/migration/V34__validate_console_actor_constraints.sql),
[`V35`](../../backend/src/main/resources/db/migration/V35__console_rate_limits.sql).
Decisions: [ADR-030](../architecture.md#adr-030-organizations-memberships-roles-and-the-console-permission-model),
[ADR-031](../architecture.md#adr-031-human-actors-and-the-organization-audit-log). The flows over
these tables are in [7](07-identity-and-console.md).
