# 1. System overview

These diagrams follow the C4 levels: context, containers, components, then the package
dependency rule. They are drawn as `flowchart` diagrams, not with Mermaid's experimental `C4Context`
syntax (see the [legend](README.md#legend)). Start with the [index](README.md) if this is your first
visit.

## 1.1 System context

HookRelay takes events from a customer's application over HTTPS and sends each one to every
webhook receiver of that customer subscribed to its event type, as a signed HTTPS `POST`. Delivery
is at least once, never exactly once ([ADR-004](../architecture.md#adr-004-at-least-once-not-exactly-once)):
a receiver deduplicates by `webhook-id`. The operator runs the single beta host: deploys releases,
renders secrets, and creates projects and API keys with SQL where no dashboard user can (step A.5
added their management through the console API). Dashboard users sign in at Keycloak, which runs
on the same host (steps A.1 to A.9 of [AUTH_PLAN.md](../AUTH_PLAN.md)), and use the dashboard's
Next.js server, the BFF that holds their tokens and calls the console API for them (sign-in and
sessions, steps F.1 and F.2 of [FRONTEND_PLAN.md](../FRONTEND_PLAN.md)); since step F.3 it is the
container `frontend` of the beta topology on the dashboard host, but it has no product page yet
(F.4 on).
Every external system below is used by code or scripts in this repository. The dashed box is
planned work with no code on this branch.

```mermaid
flowchart TB
    customerApp["Customer application<br/>sends events with X-Api-Key"]:::person
    receiver["Customer webhook receiver<br/>HTTPS on port 443"]:::person
    operator["Operator<br/>SSH to the beta host, deploy.sh, psql"]:::person
    dashboardUser["Dashboard user<br/>a person of a customer organization"]:::person

    hookrelay["HookRelay<br/>multi-tenant webhook delivery<br/>Spring Boot backend, PostgreSQL, RabbitMQ,<br/>Keycloak and the dashboard behind Caddy"]:::system

    ghcr["GitHub Container Registry<br/>signed release images by digest"]:::external
    actions["GitHub Actions<br/>Verify, Release and Nightly workflows"]:::external
    blob["Azure Blob Storage<br/>container hookrelay-backups"]:::external
    acme["Let's Encrypt<br/>ACME certificates"]:::external
    dns["DNS resolvers<br/>receiver host names"]:::external
    alerting["Resend SMTP relay<br/>smtp.resend.com:465, alert e-mail"]:::external

    planned["Planned, not on this branch:<br/>dashboard product pages (F.4 on),<br/>billing"]:::planned

    customerApp -->|"POST /v1/events, endpoint, subscription,<br/>delivery and replay APIs over HTTPS"| hookrelay
    hookrelay -->|"signed HTTPS POST: webhook-id,<br/>webhook-timestamp, webhook-signature"| receiver
    operator -->|"deploys, renders secrets,<br/>provisions API keys with SQL"| hookrelay
    dashboardUser -->|"dashboard host over HTTPS; signs in at the sign-in host:<br/>Authorization Code with PKCE (Keycloak)"| hookrelay
    dashboardUser -.->|"organizations, projects, deliveries"| planned
    actions -->|"builds, scans, signs and pushes images"| ghcr
    hookrelay -->|"deploy.sh pulls images by digest"| ghcr
    hookrelay -->|"pgBackRest WAL and base backups,<br/>age-encrypted logical dumps"| blob
    hookrelay -->|"Caddy obtains and renews certificates"| acme
    hookrelay -->|"resolves receiver host names"| dns
    hookrelay -->|"alert e-mail from Alertmanager<br/>through the SMTP relay (ADR-040)"| alerting
    planned -.- hookrelay

    classDef person fill:#08427b,stroke:#052e56,color:#ffffff
    classDef system fill:#1168bd,stroke:#0b4884,color:#ffffff
    classDef external fill:#8a8a8a,stroke:#5f5f5f,color:#ffffff
    classDef planned fill:#ffffff,stroke:#999999,color:#666666,stroke-dasharray:5 5
```

Sources: [`deploy/compose.prod.yml`](../../deploy/compose.prod.yml),
[`deploy/caddy/Caddyfile`](../../deploy/caddy/Caddyfile),
[`.github/workflows/release.yml`](../../.github/workflows/release.yml),
[`docs/operations/backup-restore.md`](../operations/backup-restore.md),
[`deploy/observability/alertmanager.yml`](../../deploy/observability/alertmanager.yml),
[`docs/AUTH_PLAN.md`](../AUTH_PLAN.md), [`docs/BILLING_PLAN.md`](../BILLING_PLAN.md),
[`docs/FRONTEND_PLAN.md`](../FRONTEND_PLAN.md). Decisions:
[ADR-001](../architecture.md#adr-001-start-as-a-modular-monolith),
[ADR-005](../architecture.md#adr-005-tenant-identity-comes-from-credentials),
[ADR-024](../architecture.md#adr-024-beta-deployment-topology--hardened-single-host-compose-kubernetes-deferred),
[ADR-040](../architecture.md#adr-040-on-host-monitoring-in-every-environment-with-email-alerting).

## 1.2 Containers

The backend is one image. Every instance serves the API and runs the outbox publisher
(`hookrelay.outbox.enabled` is `true` in `application.yml`); the fan-out consumer, the delivery
dispatcher and the retention job are switched on per instance with `FANOUT_ENABLED`,
`DELIVERY_DISPATCHER_ENABLED` and `RETENTION_ENABLED`. The `prod` profile gives the first two no
default, so an instance without them does not start; `RETENTION_ENABLED` keeps its `false` default
from `application.yml`. `deploy/compose.prod.yml` requires all three variables to be set. PostgreSQL is the source of truth
([ADR-002](../architecture.md#adr-002-postgresql-is-the-source-of-truth)); RabbitMQ only carries
"event ingested" notifications from the outbox to the fan-out consumer. Actuator is served only
on the private management port 9090, never through Caddy. Keycloak (step A.1) serves the sign-in
host only and keeps its own database `keycloak` in the same PostgreSQL cluster; the backend's
console API (`HOOKRELAY_CONSOLE_ENABLED`, steps A.2 to A.8) fetches the realm's signing keys from
it and uses its Admin REST API for account deletion, on the internal network. The dashboard
(`frontend`, step F.3) serves the dashboard host through Caddy, exchanges codes and refreshes
tokens at Keycloak's internal token endpoint, and calls the console API with the user's access
token; nothing waits for it. The observability
stack exists only as the opt-in `observability` profile of the root `docker-compose.yml`;
`deploy/README.md` states it is not part of the beta topology yet.

```mermaid
flowchart LR
    client["Customer application"]:::person
    receivers["Webhook receivers"]:::person

    subgraph host["Beta host: deploy/compose.prod.yml"]
        caddy["caddy<br/>TLS, HSTS, 1 MB body cap,<br/>/actuator answered 404"]:::container
        subgraph backend["backend container: one image, roles by switches"]
            api["API, always on<br/>public listener :8080"]:::component
            publisher["Outbox publisher<br/>hookrelay.outbox.enabled"]:::component
            fanout["Fan-out consumer<br/>FANOUT_ENABLED"]:::component
            dispatcher["Delivery dispatcher and workers<br/>DELIVERY_DISPATCHER_ENABLED"]:::component
            retention["Retention job<br/>RETENTION_ENABLED"]:::component
            console["Console API /v1/console and offboarding job<br/>HOOKRELAY_CONSOLE_ENABLED"]:::component
            mgmt["Management listener :9090<br/>health, prometheus, info"]:::component
        end
        keycloak["keycloak<br/>realm hookrelay, database keycloak<br/>admin console by SSH tunnel only"]:::container
        bff["frontend<br/>dashboard BFF (Next.js standalone server)<br/>:3000, sessions in memory"]:::container
        pg[("postgres<br/>hookrelay-postgres image<br/>PostgreSQL with pgBackRest")]:::store
        mq[("rabbitmq<br/>exchange hookrelay.events<br/>queue hookrelay.events.ingested.v1<br/>DLX hookrelay.events.dlx<br/>DLQ hookrelay.events.ingested.dlq")]:::store
    end

    subgraph obs["Monitoring on network obs (ADR-040), nothing published"]
        prometheus["Prometheus<br/>scrapes backend:9090 on edge, rabbitmq:15692 on data"]:::container
        alertmanager["Alertmanager<br/>page and ticket by e-mail; private on staging"]:::container
        grafana["Grafana<br/>SSH tunnel only"]:::container
    end

    blob["Azure Blob Storage"]:::external

    client -->|"HTTPS 443"| caddy
    caddy -->|"HTTP :8080"| api
    caddy -.->|"health_uri /actuator/health/readiness :9090"| mgmt
    api -->|"admission, event and outbox insert,<br/>endpoint and delivery reads and writes"| pg
    publisher -->|"claim and mark outbox rows"| pg
    publisher -->|"publish with confirms"| mq
    mq -->|"deliver, manual ack"| fanout
    fanout -->|"create deliveries"| pg
    dispatcher -->|"claim, start and finish attempts"| pg
    dispatcher -->|"HTTPS POST, port 443"| receivers
    retention -->|"batched deletes"| pg
    pg -->|"WAL archive and backups"| blob
    caddy -->|"sign-in host: /realms/hookrelay/*,<br/>/resources/* only"| keycloak
    console -->|"JWKS, Admin REST API<br/>(account deletion)"| keycloak
    console -->|"users, organizations, memberships,<br/>audit log, limits"| pg
    keycloak -->|"database keycloak"| pg
    caddy -->|"dashboard host, health_uri /healthz"| bff
    bff -->|"Bearer access token, HTTP :8080"| console
    bff -->|"token endpoint and JWKS, HTTP :8080"| keycloak
    prometheus -->|"scrape /actuator/prometheus"| mgmt
    prometheus -->|"scrape :15692 queue metrics"| mq
    prometheus --> alertmanager
    grafana --> prometheus

    classDef person fill:#08427b,stroke:#052e56,color:#ffffff
    classDef container fill:#438dd5,stroke:#2e6295,color:#ffffff
    classDef component fill:#85bbf0,stroke:#5d82a8,color:#000000
    classDef store fill:#f5d76e,stroke:#b8a046,color:#000000
    classDef external fill:#8a8a8a,stroke:#5f5f5f,color:#ffffff
    classDef planned fill:#ffffff,stroke:#999999,color:#666666,stroke-dasharray:5 5
```

Sources: [`application.yml`](../../backend/src/main/resources/application.yml),
[`application-prod.yml`](../../backend/src/main/resources/application-prod.yml),
[`RabbitMqConfiguration`](../../backend/src/main/java/com/hookrelay/config/RabbitMqConfiguration.java),
[`config/rabbitmq/definitions.json`](../../config/rabbitmq/definitions.json),
[`docker-compose.yml`](../../docker-compose.yml), [`deploy/README.md`](../../deploy/README.md),
[`deploy/keycloak/Dockerfile`](../../deploy/keycloak/Dockerfile),
[`frontend/Dockerfile`](../../frontend/Dockerfile).
Decisions: [ADR-003](../architecture.md#adr-003-transactional-outbox),
[ADR-011](../architecture.md#adr-011-http-limits-and-management-exposure),
[ADR-022](../architecture.md#adr-022-observability-stack--metrics-catalogue-bounded-tags-and-a-private-management-port),
[ADR-028](../architecture.md#adr-028-dashboard-identity--keycloak-authenticates-hookrelay-authorizes),
[ADR-029](../architecture.md#adr-029-console-api-authentication--spring-security-resource-server-beside-default-deny-api-key-admission),
[ADR-037](../architecture.md#adr-037-dashboard-backend-for-frontend--server-side-sessions-csrf-and-csp),
[ADR-038](../architecture.md#adr-038-frontend-toolchain-supply-chain-and-release).

## 1.3 Backend components

The base package is `com.hookrelay`; each box is a package with its main classes. Arrows are
runtime calls. A request passes three servlet filters before a controller; controllers are thin
and call application services, which own every SQL statement through `JdbcTemplate` (no JPA). The
`endpoint` package needs the delivery engine when an endpoint changes URL or is deleted, so it
declares the interface `EndpointDeliveryHooks` and `delivery` implements it
(`DeliveryStoreEndpointDeliveryHooks`). `billing` and `dlq` hold only a `package-info.java`; the
customer-visible dead-letter list and replay live in `delivery`. The console API of the identity
phase (`console`, `auth.console`, `auth.user`, `auth.apikey`, `organization` and `project`, steps
A.2 to A.5) is drawn as one box; its request flow is
[7.1](07-identity-and-console.md#71-one-console-request-authentication-then-authorization). The
console mirrors of the machine project routes (step A.6) live beside their twins in `endpoint`,
`event` and `delivery`; the services tell `organization` about a console change through the
interfaces `EndpointMutationListener` and `DeliveryMutationListener`
([7.14](07-identity-and-console.md#714-an-endpoint-change-through-a-console-mirror)).

```mermaid
flowchart TB
    filters["common + auth: filters<br/>RequestIdFilter, ApiKeyAuthenticationFilter,<br/>RequestBodySizeLimitFilter"]:::component
    authsvc["auth<br/>AdmissionPath, ApiKeyAuthService, ProjectRateLimiter,<br/>ApiKeyAuthenticationEntryPoint, TenantContext"]:::component
    errors["api + common<br/>ApiExceptionHandler (api), ProblemResponseWriter,<br/>FanoutBodyCodec, LogContext, HookRelayMeters"]:::component
    eventpkg["event<br/>EventController, ConsoleEventController,<br/>EventIngestionService, EventQueryService"]:::component
    endpointpkg["endpoint<br/>EndpointController, EndpointSubscriptionController,<br/>their console mirrors,<br/>EndpointService, EndpointSubscriptionService,<br/>SigningSecretReencryptionService and runners"]:::component
    deliveryapi["delivery.api + delivery.application<br/>DeliveryController, DeliveryReplayController,<br/>their console mirrors,<br/>DeliveryQueryService, DeliveryReplayService,<br/>ReplayAdmissionLimiter"]:::component
    outboxpkg["outbox<br/>OutboxPublisher, OutboxStore,<br/>BrokerConnectionMetrics"]:::component
    fanoutpkg["delivery.messaging + delivery.application<br/>FanoutConsumer, EventNotificationParser,<br/>EventFanoutService"]:::component
    engine["delivery.application<br/>DeliveryDispatcher, DeliveryWorker,<br/>DispatchControlService, RetryScheduler"]:::component
    stores["delivery.repository<br/>DeliveryStore, FanoutStore,<br/>DeliveryQueryRepository"]:::component
    wire["delivery.signing + delivery.transport<br/>HmacSha256WebhookSigner,<br/>SsrfSafeWebhookTransport"]:::component
    security["security<br/>AesGcmSigningSecretService,<br/>DefaultSsrfUrlValidator, PublicInternetAddressPolicy,<br/>SystemDnsResolver"]:::component
    retentionpkg["retention<br/>RetentionJob, RetentionStore"]:::component
    config["config<br/>FilterConfiguration, RabbitMqConfiguration,<br/>ProductionConfigurationGuard, ConnectionBudgetValidator,<br/>TomcatHardeningConfiguration, RetentionConfiguration"]:::component
    consolepkg["console + auth.console + auth.user + auth.apikey + organization + project<br/>console security chain, ConsoleUserInterceptor,<br/>ConsolePermissionInterceptor, ConsoleAccessService,<br/>OrganizationService, MembershipService, OrganizationAuditService,<br/>InvitationService, ProjectService, ApiKeyManagementService,<br/>ConsoleAuditMutationListeners, ConsoleRateLimiter, ConsoleActionLimiter"]:::component
    placeholders["billing, dlq<br/>package-info.java only"]:::planned

    pg[("PostgreSQL")]:::store
    mq[("RabbitMQ")]:::store

    filters --> authsvc
    filters --> eventpkg
    filters --> endpointpkg
    filters --> deliveryapi
    eventpkg -->|"tx: events + outbox_messages"| pg
    endpointpkg --> security
    endpointpkg -->|"EndpointDeliveryHooks"| stores
    deliveryapi --> stores
    deliveryapi -->|"secret preflight"| endpointpkg
    outboxpkg --> pg
    outboxpkg --> mq
    mq --> fanoutpkg
    fanoutpkg --> stores
    engine --> stores
    engine -->|"getSigningSecret"| endpointpkg
    engine --> wire
    wire --> security
    stores --> pg
    retentionpkg --> pg
    authsvc --> pg
    consolepkg -->|"users, memberships, projects, api_keys, audit log"| pg
    endpointpkg -->|"EndpointMutationListener"| consolepkg
    stores -->|"DeliveryMutationListener (replay)"| consolepkg
    config -.->|"wires and validates"| filters

    classDef component fill:#85bbf0,stroke:#5d82a8,color:#000000
    classDef store fill:#f5d76e,stroke:#b8a046,color:#000000
    classDef planned fill:#ffffff,stroke:#999999,color:#666666,stroke-dasharray:5 5
```

| Package | Owns |
|---|---|
| [`auth`](../../backend/src/main/java/com/hookrelay/auth) | default-deny admission: canonical path check, `X-Api-Key` authentication, per-project request window, tenant context with its explicit `Actor` (step A.5), 401 entry point; in `auth.console` and `auth.user`, the console's bearer-token validation and the users table (step A.2) and the console's request window and action quotas (step A.8); in `auth.apikey`, API keys created, listed and revoked through the console (step A.5) |
| [`common`](../../backend/src/main/java/com/hookrelay/common) | request ID, streaming body cap, RFC 9457 problem responses and the exception mapping, frozen-body codec, MDC keys, meter names |
| [`config`](../../backend/src/main/java/com/hookrelay/config) | filter order, broker topology, Tomcat hardening, production configuration guard (rules CFG-01 to CFG-14), connection budget, retention wiring, the console's security chain and beans |
| [`console`](../../backend/src/main/java/com/hookrelay/console) | the console's leaf primitives: configuration, request-scoped caller, `Permission`, `Role`, `@ConsolePermission` and the interfaces other packages call (`ConsoleMutationGuard`, `ConsoleMembershipQuery`, `ConsoleAuditLog`) |
| [`organization`](../../backend/src/main/java/com/hookrelay/organization) | organizations, memberships, the rank and self rules, the membership lookup and permission interceptor of every console request, the organization audit log, invitations (step A.4), the lock and audit row of a console endpoint, subscription or replay change (step A.6) |
| [`project`](../../backend/src/main/java/com/hookrelay/project) | projects listed, created, read and renamed through the console (step A.5) |
| [`event`](../../backend/src/main/java/com/hookrelay/event) | `POST /v1/events` and `GET /v1/events/{eventId}`: validation, canonical data, idempotency, the event plus outbox transaction; the console mirror of the read (step A.6) |
| [`outbox`](../../backend/src/main/java/com/hookrelay/outbox) | batch claim, publish with confirms outside a transaction, fenced mark, retry backoff, lease recovery, backlog gauges |
| [`delivery`](../../backend/src/main/java/com/hookrelay/delivery) | fan-out consumer, delivery state machine, claim and attempt execution, retry policy, signing, SSRF-safe transport, read API, dead letters and replay, and their console mirrors (step A.6) |
| [`endpoint`](../../backend/src/main/java/com/hookrelay/endpoint) | endpoints and subscriptions, URL identity, signing-secret creation, rotation, re-encryption and verification jobs; the console mirrors of the endpoint and subscription routes (step A.6) |
| [`security`](../../backend/src/main/java/com/hookrelay/security) | AES-256-GCM secret encryption with a key ring, the SSRF URL validator, address policy and bounded DNS resolver |
| [`retention`](../../backend/src/main/java/com/hookrelay/retention) | the batched retention rules R1 to R10 (disabled by default) |

Decisions: [ADR-001](../architecture.md#adr-001-start-as-a-modular-monolith),
[ADR-016](../architecture.md#adr-016-default-deny-admission-without-spring-security),
[ADR-019](../architecture.md#adr-019-endpoint-lifecycle-semantics).

## 1.4 Package dependency direction

Each arrow is a compile-time `import` between top-level packages of the production sources, read
from this branch (`grep '^import com.hookrelay'` under `src/main/java`; step A.9 redrew the view
with the identity phase's packages). `security`, `console` and `common` import no other HookRelay
package, and the feature packages depend on `common`, not on each other, except where shown.
`common` imports no feature package: step X-09 (ruling X-09) moved `ApiExceptionHandler` from
`common` to the feature-neutral package `com.hookrelay.api`, which maps the feature packages'
exceptions to the HTTP error contract. The build's import-hygiene check (`verifyImportHygiene`)
rejects any feature-package import in `common` and enforces the console package map of
[AUTH_PLAN.md](../AUTH_PLAN.md) Section 5.11: `console` is a leaf; `auth` never imports
`organization`, `endpoint` or `delivery`; `project`, `endpoint`, `delivery` and `event` never import
`organization`; `organization` imports from `endpoint` and `delivery` only their mutation listener
interfaces (step A.6), which it implements. `billing` and `dlq` hold only a `package-info.java`.

```mermaid
flowchart TB
    config["config"]
    api["api"]
    retention["retention"]
    organization["organization"]
    delivery["delivery"]
    endpoint["endpoint"]
    event["event"]
    project["project"]
    outbox["outbox"]
    auth["auth"]
    security["security"]
    console["console"]
    common["common"]

    config --> retention
    config --> organization
    config --> delivery
    config --> endpoint
    config --> project
    config --> outbox
    config --> auth
    config --> console
    config --> common
    api --> organization
    api --> delivery
    api --> endpoint
    api --> event
    api --> project
    api --> auth
    api --> security
    api --> common
    retention --> delivery
    retention --> common
    organization -->|"DeliveryMutationListener only"| delivery
    organization -->|"EndpointMutationListener only"| endpoint
    organization --> project
    organization --> auth
    organization --> console
    organization --> common
    delivery --> endpoint
    delivery --> event
    delivery --> auth
    delivery --> security
    delivery --> console
    delivery --> common
    endpoint --> auth
    endpoint --> security
    endpoint --> console
    endpoint --> common
    event --> auth
    event --> console
    event --> common
    project --> console
    project --> common
    outbox --> common
    auth --> console
    auth --> common
```

Source: the `import` lines of `backend/src/main/java/com/hookrelay/`; rule:
[`backend/build.gradle.kts`](../../backend/build.gradle.kts) (`verifyImportHygiene`). Decisions:
[ADR-001](../architecture.md#adr-001-start-as-a-modular-monolith), ruling X-09 of the
[master plan](../PRODUCTION_REMEDIATION_MASTER_PLAN.md), [AUTH_PLAN.md](../AUTH_PLAN.md) Section 5.11.
