# HookRelay

> **Status (2026-11-23): not production-ready.** An independent audit of commit `6c31087`
> ([`docs/PRODUCTION_READINESS_AUDIT.md`](docs/PRODUCTION_READINESS_AUDIT.md)) rated the service
> NOT READY. The outbound delivery engine is switched off by default
> (`hookrelay.delivery.dispatcher.enabled` defaults to `false`) and has not yet delivered a
> webhook through its production code path. Remediation follows
> [`docs/PRODUCTION_REMEDIATION_MASTER_PLAN.md`](docs/PRODUCTION_REMEDIATION_MASTER_PLAN.md).
> Where other statements in this README conflict with the audit, the audit is authoritative until
> the documentation is rewritten.

A production-oriented starter for a multi-tenant webhook delivery platform.

## Current stack baseline

Verified against official release and compatibility sources on **2026-11-13**. See [`docs/stack-versions.md`](docs/stack-versions.md) for the detailed matrix, source links, and checksums.

- Java: Eclipse Temurin 25.0.5+8 (LTS)
- Spring Boot: 4.1.2 (latest stable; Boot 4.2.0-RC2 is a preview and is not used)
- Gradle: 9.9.3 (latest 9.9.x patch; Gradle 8.13 is not supported by Boot 4.1.2)
- PostgreSQL: 18.7
- RabbitMQ: 4.4.1
- Next.js: 16.4.6 planned; frontend scaffold not yet created
- Node.js: 26.13.0 LTS planned for the frontend

The backend dependencies managed by Spring Boot use its 4.1.2 BOM. It currently manages Spring Framework 7.0.10, Jackson 3.1.7, Micrometer 1.17.2, Flyway 12.4.0, PostgreSQL JDBC 42.7.14, and Spring AMQP 4.1.2. Do not hardcode independent versions for these libraries.

## Included in this starter

- Java 25 / Spring Boot 4.1.2 backend built with Gradle Kotlin DSL 9.9.3
- PostgreSQL 18.7 with Flyway migrations
- RabbitMQ 4.4.1 with durable exchange, ingestion queue, and broker-level dead-letter queue
- Project-scoped API key authentication (`X-Api-Key`)
- `POST /v1/events` with payload validation and idempotency
- Endpoint management: create/list/get/update/enable/disable, event-type subscriptions, and one-time signing-secret creation/rotation (`POST /v1/endpoints`, `GET /v1/endpoints`, `GET|PATCH|DELETE /v1/endpoints/{id}`, `POST /v1/endpoints/{id}/{enable|disable|rotate-secret}`, `PUT|DELETE /v1/endpoints/{id}/subscriptions/{eventType}`)
- Manual replay of a dead-lettered delivery in a new audited cycle (`POST /v1/deliveries/{id}/replay`, ADR-020)
- Transactional outbox with index-ordered batch claims (`FOR UPDATE SKIP LOCKED`), expiring leases, persistent JSON AMQP messages, one confirm deadline per batch, fenced batched marking, bounded failure reasons, retry scheduling and backlog gauges (ADR-021)
- Phase 3 Steps 1–2: delivery persistence and opt-in RabbitMQ fan-out with transactional subscription snapshots, duplicate handling and acknowledgement after commit (no dispatcher or outbound HTTP yet)
- Delivery dispatcher and worker: implemented but disabled by default (`DELIVERY_DISPATCHER_ENABLED=false`) and not yet production-verified; enabling it requires `SIGNING_ENCRYPTION_KEY` and timing settings in which an attempt ends before its lease, otherwise startup fails. Attempts run on a bounded worker pool (16 threads by default) with a total deadline of 10 s per attempt, a finished attempt, or a project's start-rate window freeing up, starts the next claim at once instead of after the 250 ms polling interval (claims stay at least `min-claim-interval` apart: 25 ms by default, or the polling interval when that is shorter), each scheduled loop has its own thread, and shutdown drains in-flight attempts (ADR-017, [delivery engine section 7](docs/PHASE_3_DELIVERY_ENGINE.md))
- HTTP admission controls: default-deny API-key authentication on every path of the public listener, decided on the decoded and normalized request path (non-canonical paths such as `//`, `..` or encoded separators are rejected with 400), project rate limiting, streaming request-body caps on every request, 8 KiB header cap, `WWW-Authenticate` and `Cache-Control: no-store` on every 401, and Cache-Control/no-store on secret-bearing responses (ADR-016)
- Local-only seed organization, project, and API key; the secret is not printed to logs
- Actuator health, liveness and readiness probes, Prometheus metrics and build info on a private management listener (port 9090, loopback by default, never published by Compose); the public listener serves no Actuator path. Readiness is the application's readiness state plus PostgreSQL, liveness never checks a dependency, and no health check depends on RabbitMQ. The metrics catalogue and tag policy are in [`docs/observability.md`](docs/observability.md) (ADR-022)
- Console logs in Spring Boot's Elastic Common Schema JSON format (plain text under the `local` profile), with `requestId`, `projectId`, `eventId`, `deliveryId`, `attempt` and the other correlation identifiers on every line, and an `X-Request-Id` header on every response ([`docs/observability.md`](docs/observability.md), "Logs")
- Spotless Java formatting, legacy-import guard, OWASP Dependency-Check, Gradle dependency locking, dependency verification metadata, and CycloneDX SBOM generation

Pinned Gradle plugin versions live in `backend/gradle/libs.versions.toml`; Spring runtime libraries are governed by the Spring Boot 4.1.2 BOM.

The actual outbound HTTP delivery worker, customer dashboard, billing, and customer-visible delivery DLQ are deliberately not implemented yet. The RabbitMQ dead-letter queue in this starter protects broker-consumer failures; it is not a substitute for the persistent delivery-failure/DLQ domain model.

Fan-out is disabled by default. See [Step 2 rollout and verification](docs/PHASE_3_STEP_2_VERIFICATION.md) before enabling it. Projects may register at most 1,000 nondeleted endpoints; additional creation returns 409.

## Prerequisites

- Docker Engine + Docker Compose v2
- Temurin JDK 25 (for host-side builds)
- Docker is also used once to generate a trusted Gradle Wrapper if the launcher files are absent from the archive

## Generate the Gradle Wrapper (one time)

Do not run `gradle` from your PATH. A machine may have Gradle 8.13 or another version installed; that is not the project build version. The committed `gradle-wrapper.properties` pins Gradle 9.9.3 and its distribution checksum.

Linux/macOS (from repository root):

```bash
./backend/generate-wrapper.sh
```

Windows PowerShell (from repository root):

```powershell
.\backend\generate-wrapper.ps1
```

The script uses the official `gradle:9.9.3-jdk25` image, generates the Wrapper launchers/JAR, and verifies the Wrapper JAR SHA-256. Commit these generated files (`backend/gradlew`, `backend/gradlew.bat`, and `backend/gradle/wrapper/gradle-wrapper.jar`).

The Wrapper launchers/JAR are not included in this source archive because the artifact-generation environment did not have Gradle or Docker installed. The exact Wrapper properties and a checksum-verifying bootstrap script are included. Generate the Wrapper before building the Docker image. The previous archive omitted the Wrapper launcher/JAR, so invoking `gradle` directly could pick up a machine-wide Gradle 8.13 installation. This revision pins Gradle 9.9.3 and makes the Docker build invoke the repository Wrapper from a JDK-only image; after generating and committing the Wrapper files, it cannot silently select a different system Gradle version.

## Build and test

After generating and committing the Wrapper:

```bash
cd backend
./gradlew --version        # must report Gradle 9.9.3
./gradlew spotlessApply    # format the existing source tree once before the first check
./gradlew clean check bootJar
./gradlew securityAudit    # NVD_API_KEY is read by the Dependency-Check configuration
./gradlew dependencies --write-locks
./gradlew --write-verification-metadata sha256 help
```

Inspect and review generated lock and verification metadata before committing. Do not blindly accept generated checksums. On Windows, use `gradlew.bat`.

`check` runs tests, Spotless checks, and the import-hygiene guard. `securityAudit` runs OWASP Dependency-Check (fails at CVSS 7.0 or higher) and creates a CycloneDX SBOM. A stale/unavailable vulnerability database is an inconclusive scan, not a clean report.

## Run locally

```bash
cp .env.example .env
# Generate a signing encryption key and set it (required for endpoint creation):
#   openssl rand -base64 32   -> put the result in .env as SIGNING_ENCRYPTION_KEY
# Change passwords and the local API key before exposing any ports beyond your machine.
docker compose up --build
```

Services:

| Service | Address |
|---|---|
| Backend | http://localhost:8080 |
| Management (health, probes, Prometheus, info) | `backend:9090` on the Compose network only; not published to the host |
| PostgreSQL | localhost:5432 |
| RabbitMQ AMQP | localhost:5672 |
| RabbitMQ management | http://localhost:15672 |
| Prometheus (observability profile) | http://localhost:9091 |
| Grafana (observability profile) | http://localhost:3000 (login `GRAFANA_ADMIN_USER` / `GRAFANA_ADMIN_PASSWORD`) |
| Alertmanager (observability profile) | http://localhost:9093 |

The last three run only with the opt-in observability profile, which adds Prometheus (scraping
`backend:9090` on the Compose network), Alertmanager (a placeholder receiver only) and Grafana with
three provisioned dashboards, all on loopback ports:

```bash
docker compose --profile observability up --build
```

Alert rules are in [`deploy/alerts/`](deploy/alerts/hookrelay.rules.yml) and each links a runbook in
[`docs/runbooks/`](docs/runbooks/README.md); [`docs/observability.md`](docs/observability.md)
describes the profile, the dashboards and the alert thresholds.

Admission on the backend port is default-deny: every path answers 401 without a valid
`X-Api-Key`. The backend port serves no Actuator path; with a key, any `/actuator/...` path
answers 404. Health (`/actuator/health`, `/actuator/health/liveness`,
`/actuator/health/readiness`), `/actuator/prometheus` and `/actuator/info` are served without
credentials on the private management listener (`MANAGEMENT_SERVER_PORT`, default 9090;
`MANAGEMENT_SERVER_ADDRESS`, default `127.0.0.1`, set to `0.0.0.0` by the container image).
Compose does not publish that port: reach it from a container on the Compose network as
`backend:9090`, or, when the backend runs outside a container, on `127.0.0.1:9090`. Never publish
it; it has no authentication of its own (ADR-011, ADR-022, [`docs/observability.md`](docs/observability.md)).

Probe URLs (management port only):

| Probe | URL | Components | 503 when |
|---|---|---|---|
| Readiness | `http://backend:9090/actuator/health/readiness` | `readinessState`, `db` | shutting down (`OUT_OF_SERVICE`) or PostgreSQL unreachable |
| Liveness | `http://backend:9090/actuator/health/liveness` | `livenessState`, `ping` | the application reported itself broken |
| Aggregate | `http://backend:9090/actuator/health` | `db`, `diskSpace`, `livenessState`, `ping`, `readinessState`, `ssl` | any of them is down |

RabbitMQ is deliberately in none of them (audit M-02): during a broker outage the API keeps
accepting events into the outbox, and `hookrelay_broker_connected` plus the outbox backlog gauges
report the outage instead. Give every probe consumer a timeout and treat a timeout as a failure.

Network boundary of port 9090: without any credential it serves detailed health (database,
disk space with its free and total bytes, SSL), every metric of the instance (fleet-wide counts,
queue depths and ages, outcome and error-code rates, JVM, pool and HTTP route metrics; no tenant
identifiers, payloads or secrets, by the tag policy of ADR-022) and the build version. Every
container or host that can reach the port can read all of it, so it must stay on a private
network: never publish it (`ports:`, a load-balancer listener, a port forward), and restrict it
with a firewall or security group to the probe and scrape sources (R8.3 adds the network policy of
shared hosts). It serves no tenant API: every `/v1/...` path answers 404 there.

Upgrading to this release (Phase 6, remediation step R6.1) moves the probes off the API port: the
public listener 8080 answers 401 for every `/actuator/...` path, so a liveness or readiness probe
left on 8080 fails once the instance runs this build. Move the probes to port 9090 in the same
change that deploys the new image (for each instance, its probe configuration and its image
change together): liveness `/actuator/health/liveness`, readiness `/actuator/health/readiness`;
the Prometheus scrape, new in this release, is `/actuator/prometheus` on the same port. Rolling
back to a build before Phase 6 needs the reverse: such a build has no management listener (nothing
answers on 9090) and no Prometheus endpoint, and serves the unauthenticated probes
`/actuator/health/liveness` and `/actuator/health/readiness` on 8080. Move the probes back to 8080
with the rollback, and expect the scrape to fail (`HookRelayTargetDown`) until the instance runs a
Phase 6 build again. `docker-compose.yml` defines no backend probe, and its scraper
(`deploy/observability/prometheus/prometheus.yml`) already targets `backend:9090` (ADR-022,
"Upgrade and rollback of probes").

Operator switches: `docker-compose.yml` forwards `FANOUT_ENABLED`, `FANOUT_ROLLOUT_REVIEWED`,
`FANOUT_ACCEPT_EVENTS_FROM`, `DELIVERY_DISPATCHER_ENABLED` and `RETENTION_ENABLED` from `.env` (or
the shell) to the backend. An empty or unset value means the default: fan-out and the dispatcher
off, retention on for the local stack. A changed value takes effect only when the container is
recreated, `docker compose up -d --no-deps backend`; `docker compose restart backend` keeps the
old environment ([runbook conventions](docs/runbooks/README.md#conventions)).

Logs: outside the `local` profile the console prints one Elastic Common Schema JSON object per line
(`LOGGING_STRUCTURED_FORMAT_CONSOLE`, default `ecs`; `HOOKRELAY_ENVIRONMENT` names the deployment
in `service.environment`). The `local` profile, which Compose uses, prints human-readable lines.

Database connections and request threads follow a documented budget (Hikari pool
`DB_POOL_MAX_SIZE`, default 24; `DB_CONNECTION_TIMEOUT_MS`, default 2000; Tomcat threads
`HTTP_MAX_THREADS`, default 48). Startup fails when the pool cannot cover the background
components plus a floor for HTTP requests, and a request that gets no connection in time is
answered with `503` and `Retry-After`. See "Database connection budget" in
[docs/PHASE_3_DELIVERY_ENGINE.md](docs/PHASE_3_DELIVERY_ENGINE.md) section 8.

The `local` Spring profile seeds a development organization and project and registers the API key from `HOOKRELAY_DEV_API_KEY`. Its value is supplied through `.env`; it is never logged. The sample key is local-only. Do not use it in shared, staging, or production environments.

## Send your first event

```bash
curl --fail-with-body -i http://localhost:8080/v1/events \
  -H 'Content-Type: application/json' \
  -H 'X-Api-Key: hr_live_localdev_development_only_change_me' \
  -H 'Idempotency-Key: payment-pay_123-succeeded' \
  -d '{
    "eventType": "payment.succeeded",
    "data": {
      "paymentId": "pay_123",
      "amount": 4999,
      "currency": "INR"
    }
  }'
```

Expected response: `202 Accepted` with an `eventId`, `createdAt`, and `status`. Repeat the request with the same idempotency key and identical content: the same event is returned with `Idempotent-Replayed: true`. Reuse that key with a different event type or payload: the API returns `409 Conflict`.

The API key format is `hr_live_<prefix>_<secret>`. Only a SHA-256 hash is stored in the database. The local profile logs the non-secret prefix only; it never logs the key value.

## Useful commands

Dependency scans refresh advisory data and fail on CVSS >= 7.0 or scanner errors,
with or without `NVD_API_KEY`. The optional key improves NVD rate limits and is
passed to the scanner through the environment. An unavailable advisory database
is a failed, inconclusive audit; it never disables the security gate.

```bash
# Generate the official Gradle Wrapper once (from repository root)
./backend/generate-wrapper.sh

# Format, then build and test (from backend/)
cd backend
./gradlew spotlessApply
./gradlew clean check bootJar

# Inspect resolved versions
./gradlew dependencies --configuration runtimeClasspath
./gradlew dependencyInsight --dependency jackson-databind --configuration runtimeClasspath

# Run SCA + SBOM (export NVD_API_KEY first for reliable NVD updates)
./gradlew securityAudit

# Run only PostgreSQL and RabbitMQ, then run Spring Boot on the host
cd ..
docker compose up -d postgres rabbitmq
cd backend
SPRING_PROFILES_ACTIVE=local \
SPRING_DATASOURCE_URL='jdbc:postgresql://localhost:5432/hookrelay' \
SPRING_DATASOURCE_USERNAME=hookrelay \
SPRING_DATASOURCE_PASSWORD=local_only_change_me \
SPRING_RABBITMQ_HOST=localhost \
SPRING_RABBITMQ_USERNAME=hookrelay \
SPRING_RABBITMQ_PASSWORD=local_only_change_me \
HOOKRELAY_DEV_API_KEY='hr_live_localdev_development_only_change_me' \
./gradlew bootRun

# Tail backend logs
docker compose logs -f backend

# Stop services (preserve local data)
docker compose down

# Stop and delete local database/broker volumes (DESTRUCTIVE)
docker compose down -v
```

## Capacity benchmarks

`./gradlew bench` (from `backend/`, Docker required, never part of `check`) measures outbox
drain, the outbox claim plan at 300,000 rows and dispatch throughput and isolation;
`scripts/bench/ingest_load.py` measures HTTP ingest against a disposable Compose stack. The
procedure, the targets (approved by the maintainer on 2026-12-02 and measured on the reference
environment, the GitHub-hosted ubuntu-24.04 runner of the nightly bench job) and the recorded
non-reference results are in [docs/capacity/README.md](docs/capacity/README.md).

## API contract

### `POST /v1/events`

Headers:

- `X-Api-Key` (required): project-scoped API key
- `Idempotency-Key` (optional): 1–128 characters, `[A-Za-z0-9._:-]`
- `Content-Type: application/json`

Request:

```json
{
  "eventType": "payment.succeeded",
  "data": { "paymentId": "pay_123", "amount": 4999 }
}
```

Rules:

- `eventType` must be lowercase and match `[a-z0-9]+([._-][a-z0-9]+)*` (maximum 128 characters).
- `data` must be a JSON object (not an array or scalar).
- The serialized `data` object is limited to 256 KiB (262,144 UTF-8 bytes); the HTTP request body is independently capped at 264 KiB (270,336 bytes) while it is read, before JSON parsing. Exceeding either limit returns `413` with a problem body.
- The delivered body (`eventId`, `eventType`, `createdAt`, `data`) is limited to 270,336 bytes. It is built from the stored `data`, and PostgreSQL renders numbers in plain notation (`1e300` becomes 301 digits), so a small request can produce a large body. Ingestion builds that body exactly as fan-out will and refuses the event with `413` (`Event data would exceed the 270336-byte delivery body limit after canonical numeric expansion.`) when it is too large; nothing is stored. When the expanded numbers alone already exceed the limit, the same `413` is returned before the event is written, so such a request does no database work; an idempotent repeat of an accepted event is still answered from the stored event.
- The numbers of one event may take at most 1 MiB (1,048,576 bytes) as PostgreSQL renders them in plain notation, which is what ingestion and fan-out read back; `1e-999` is delivered as `1E-999` but rendered with 1,001 characters. Beyond that the event is refused with `413` (`Event data numbers would expand beyond the 1048576-byte limit of their stored plain-notation rendering.`) before anything is written. This is a pre-beta contract change approved by the maintainer on 2026-12-02. See [Numbers in event data](#numbers-in-event-data).
- A number whose plain notation has more than 1,000 digits (for example `1e1000`, `1e-1001`) returns `400`: fan-out could not read it back, and beyond 131,072 integer or 16,383 fraction digits PostgreSQL could not store it.
- Strings and object keys anywhere in `data` must not contain a NUL character (`\u0000`); such a request returns `400`.
- Idempotency is scoped to a project. Replaying a key with a different request fingerprint returns `409`. The fingerprint covers the event type and the canonical form of `data` (keys sorted, numbers as described under [Numbers in event data](#numbers-in-event-data)), so a retry must resend the same numeric literals.
- An `Idempotency-Key` is honoured for at least 30 days after the event was first accepted, the event retention period (`hookrelay.retention.event-retention`). It becomes reusable only once the retention job has deleted the event (the job is disabled by default, and a later run or a block reason can keep the event longer); until then the same request replays the original event. Once the event is deleted, the key is free: the same request is accepted as a new event with `Idempotent-Replayed: false`. See [Data retention](#data-retention-and-broker-bounds).
- The endpoint persists the event and an outbox message in one database transaction.

Response (`202 Accepted`):

```json
{
  "eventId": "b5d9b8e3-8c52-4cf3-a704-4f9b6af3d3ec",
  "createdAt": "2026-11-10T15:30:00Z",
  "status": "ACCEPTED"
}
```

#### Numbers in event data

Numbers keep every digit the client sent, end to end. The request is parsed with arbitrary precision (`spring.jackson.deserialization.use-big-decimal-for-floats: true`; remediation step R5.5), so a float is a `BigDecimal`, never a `double`; PostgreSQL stores it as `numeric`, and the delivered body is written from that value. `1234567890.123456789012345` arrives as `1234567890.123456789012345` (a double would keep `1234567890.1234567`).

The idempotency fingerprint is `sha256(eventType + "\n" + canonicalData)`, where `canonicalData` is the JSON of `data` with keys sorted and each float written as `BigDecimal.toString()` of the parsed literal. Trailing zeros are kept and exponent forms are normalized:

| Literal in the request | Fingerprinted as | Stored by PostgreSQL | Delivered as |
|---|---|---|---|
| `1.10` | `1.10` | `1.10` | `1.10` |
| `1e2` | `1E+2` | `100` | `100` |
| `0.0000001` | `1E-7` | `0.0000001` | `1E-7` |
| `-0.0` | `0.0` | `0.0` | `0.0` |
| `100` | `100` | `100` | `100` |

So `1.10` and `1.1`, or `1e2` and `100`, are different content: reusing an `Idempotency-Key` with the other spelling returns `409`. Spellings with the same `BigDecimal` (`1e2` and `1E+2`, `0.0000001` and `1e-7`) are the same content. Integer-only payloads are fingerprinted exactly as before.

One-time change (approved before beta, ruling X-16 of the remediation plan): builds before R5.5 parsed floats as doubles and fingerprinted, for example, `1.10` as `1.1`, `1e2` as `100.0` and numbers with more than 17 significant digits rounded. An idempotent retry that straddles the deployment and carries such a float literal returns `409` once instead of `202` with `Idempotent-Replayed: true`. Payloads whose `BigDecimal` and `double` forms agree (`0.1`, `2.5`) and integer-only payloads are unaffected. Reverting the setting flips the fingerprints back and opens the same window again.

### `POST /v1/deliveries/{deliveryId}/replay`

Replays a `DEAD_LETTERED` delivery of the authenticated project in a new delivery cycle (ADR-020 in [`docs/architecture.md`](docs/architecture.md), section 5 of [docs/PHASE_3_DELIVERY_ENGINE.md](docs/PHASE_3_DELIVERY_ENGINE.md)). The new cycle gets the current retry policy (8 attempts, a deadline 24 h ahead but never later than 30 days after the event was accepted) and the endpoint's current URL; earlier cycles and attempts are kept. The delivery is due at once and the dispatcher sends it.

Headers:

- `X-Api-Key` (required): project-scoped API key
- `Idempotency-Key` (required): 1–128 characters, `[A-Za-z0-9._:-]`, scoped to the delivery
- `Content-Type: application/json` when a body is sent

Optional request body (no body means the reason `manual-replay`):

```json
{ "reason": "ops-ticket-4711" }
```

Rules:

- `reason` may have at most 160 characters as sent; it is trimmed and must then be non-empty and without control characters; the body may contain no other member. Violations, malformed JSON and an invalid or missing `Idempotency-Key` return `400`.
- The same `Idempotency-Key` and reason again returns `200` with `"replayed": false` and the first request's `cycleNumber` and `replayedAt`; the same key with a different reason returns `409`.
- `404` for an unknown delivery, another project's delivery or a deleted endpoint; `409` when the delivery is not dead-lettered, its endpoint is disabled, or its event is older than 30 days.
- Each project may send 10 replay requests per 60 seconds (`hookrelay.replay.requests`, `hookrelay.replay.window-seconds`), repeats included; the next returns `429` with `Retry-After`.
- Every replay writes one row to `delivery_replay_audit_events` (actor API key, cycle numbers, request fingerprint; no secrets or payload).

Response (`202 Accepted` for a new cycle, `200 OK` for a repeat):

```json
{
  "deliveryId": "0b6f3a52-6a0e-4f0e-9a39-2b2f0c1d7e44",
  "cycleNumber": 1,
  "replayed": true,
  "replayedAt": "2026-12-01T10:15:30.123456Z"
}
```

### Delivery history and events (read API)

Tenant-scoped reads of what happened to an event (ADR-023 in [`docs/architecture.md`](docs/architecture.md); every route needs `X-Api-Key`):

| Route | Returns |
|---|---|
| `GET /v1/deliveries` | the project's deliveries, newest first; filters `status`, `endpointId`, `eventId`, `createdAfter` (inclusive), `createdBefore` (exclusive) |
| `GET /v1/deliveries/{deliveryId}` | one delivery, including `destinationUrl`, the URL its current cycle targets |
| `GET /v1/deliveries/{deliveryId}/attempts` | its attempts over all cycles, by attempt number (default 50 per page) |
| `GET /v1/deliveries/{deliveryId}/cycles` | its cycles, by cycle number (cycle 0 is the fan-out, each replay adds one) |
| `GET /v1/events/{eventId}` | the event with its stored `data`, sent with `Cache-Control: no-store`; the only response that carries event data |
| `GET /v1/events/{eventId}/deliveries` | the deliveries of one event (filter `status`): how to find the `deliveryId` to replay |

Dead letters are `GET /v1/deliveries?status=DEAD_LETTERED`. Lists are keyset pages: `limit` is 1 to 100 (default 20 for deliveries), there is no total, and a page that is not the last carries an opaque `nextCursor`, which the client sends back as `cursor` with the same filters. A cursor is accepted only for the project, filters and resource it was issued for; anything else is `400` with the detail `Invalid cursor`. Another project's delivery or event id answers `404` exactly like an unknown one, and a list filtered by another project's endpoint or event id is empty. No delivery response contains payload, signing secrets, lease fields or replay keys. History lives as long as its event: when the retention job runs (it is disabled by default; ADR-021 retention addendum), it deletes an event with its deliveries, attempts and cycles after `hookrelay.retention.event-retention` (30 days by default), and these routes then answer `404`.

### Request IDs

Every response carries `X-Request-Id`. A client may send its own `X-Request-Id` of 1 to 64
characters from `A-Z a-z 0-9 . _ : -`; it is echoed unchanged and appears as `requestId` on every
log line of the request. Any other value, or none, is replaced by a random UUID (the client's value
is neither echoed nor logged). The header is present on every answer, including the 400, 401, 413,
429 and 503 problems that are returned before the request reaches the API.

### Authentication failures

Missing, malformed, revoked, or unknown API keys return `401 Unauthorized`. Each request is scoped to the project associated with its key. There is no client-supplied tenant/project ID.

Revocation is checked on every request: a key with `revoked_at` set is rejected by the key lookup itself. `api_keys.last_used_at` is sampled rather than written per request: it is set on a key's first use and rewritten only when it is older than `hookrelay.auth.last-used-sampling-seconds` (default 60, 1 to 3600), so it reads as "last seen, to within one sampling window" and each key's row is rewritten at most once per window. The write is best-effort: if it fails, the request still authenticates, the failure is counted in `hookrelay.auth.last_used_write_failures` and a WARN log names the key id (never key material).

A project over its request allowance gets `429 Too Many Requests` with `Retry-After` (seconds, 1 to `hookrelay.rate-limit.window-seconds`), `Cache-Control: no-store` and an `application/problem+json` body of the shape described under Error responses.

### Error responses

Errors are RFC 9457 `application/problem+json` documents with `type` (`about:blank`), `title`, `status`, `detail` and `timestamp`; bean-validation failures add an `errors` object keyed by field. Client-error details are fixed sentences that do not reflect free-form request content; a `404` may name the endpoint ID or event type it could not find, both validated first. For an authenticated request, unknown routes return `404`, unsupported methods `405` (with `Allow`), unsupported content types `415` and path or query values of the wrong type (for example a non-UUID endpoint ID) `400`. An unexpected server error returns `500` with the generic detail `An unexpected error occurred` on any operation; the cause is logged, never returned. Every status, header and problem example is documented in [`docs/openapi.yaml`](docs/openapi.yaml) (version 0.2.0) and proven by a named HTTP test.

## Endpoint management

Endpoints are destination webhook URLs owned by the authenticated project. All writes are serialized per project and require HTTPS on port 443 without credentials or fragments; hostnames are resolved and every DNS answer must be a public non-reserved address (registration-time SSRF policy). The URL in canonical form (lowercase host without a trailing dot or default port, `/` for an empty path, path and query bytes preserved) must not exceed 2048 UTF-8 bytes; a longer URL returns `400`.

- `POST /v1/endpoints` — `{"url":"https://8.8.8.8/hook","description":"..."}`. Creates an endpoint and returns a fresh `signingSecret` once (`Cache-Control: no-store`). Requires `SIGNING_ENCRYPTION_KEY`; returns 503 with `Retry-After: 5` when signing is unconfigured, as do secret rotation and replay.
- `GET /v1/endpoints` — paginated list of the project's endpoints (bounded page size).
- `GET|PATCH|DELETE /v1/endpoints/{id}` — tenant-scoped; returns 404 for unknown or other-project endpoints (never leaks existence). A `PATCH` that changes `url` also retargets the endpoint's pending, scheduled and in-flight deliveries to the new URL; attempts already sent keep their history (ADR-019). A `DELETE` soft-deletes the endpoint and cancels its pending and scheduled deliveries (`ENDPOINT_DELETED`); an attempt already in flight completes and is recorded as delivered or cancelled. It answers 503 with `Retry-After` when it cannot get its locks within 5 seconds (ADR-019).
- `POST /v1/endpoints/{id}/enable|disable` — toggles delivery; enabling requires a configured signing secret. Disabling pauses the endpoint's queued deliveries without stopping their retry horizon, so one that reaches it while disabled is dead-lettered with `ENDPOINT_DISABLED_HORIZON_EXPIRED`; enabling resumes them without resetting attempt budgets (ADR-019).
- `POST /v1/endpoints/{id}/rotate-secret` — immediately replaces the webhook signing secret, returns it once, and appends an immutable `SECRET_ROTATED` audit row. Prior ciphertext remains decryptable via the retained key version.
- `PUT|DELETE /v1/endpoints/{id}/subscriptions/{eventType}` — subscribe/unsubscribe the endpoint to an event type; concurrent identical creates collapse to one subscription. An endpoint may have at most 100 active subscriptions (`hookrelay.endpoints.max-subscriptions-per-endpoint`, 1 to 1000); one more returns `409`, while an existing one is still returned with `200`. Unsubscribed (soft-deleted) subscriptions do not count.

Concurrent requests sharing an idempotency key or subscription are resolved to a single durable record at the database level.

## Signing configuration

Endpoint signing secrets are encrypted at rest with AES-256-GCM. Provide `SIGNING_ENCRYPTION_KEY` (a base64-encoded 32-byte key, e.g. `openssl rand -base64 32`) and `SIGNING_KEY_VERSION` through external configuration; there is no default or hardcoded key. Without it, endpoint creation returns 503. Retain prior key versions under `hookrelay.signing.decryption-keys.<version>` so existing ciphertext stays decryptable; never commit keys to version control. Supply that map as YAML in external configuration or through `SPRING_APPLICATION_JSON` (for example `{"hookrelay":{"signing":{"decryption-keys":{"v1":"<base64 key>"}}}}`); entries with a blank value are ignored. Each ciphertext is bound to its project and endpoint through AES-GCM additional authenticated data (format 2), so a ciphertext copied to another endpoint row does not decrypt; rows written before this change (format 1) keep decrypting until they are re-encrypted.

| Variable | Default | Purpose |
|---|---|---|
| `SIGNING_ENCRYPTION_KEY` | none | Base64-encoded 32-byte AES-256-GCM master key (`hookrelay.signing.encryption-key`). Secret. |
| `SIGNING_KEY_VERSION` | `v1` | Label of the current key (`hookrelay.signing.key-version`), 1-32 characters from `[A-Za-z0-9_-]`. |
| `SIGNING_REENCRYPT_ON_STARTUP` | `false` | When `true`, runs the one-shot re-encryption job after startup (`hookrelay.signing.reencrypt-on-startup`): legacy format-1 ciphertexts and ciphertexts under a retired key version are re-encrypted with the current key, in batches of 100, skipping rows locked at that moment. Enable it on one instance after a key rotation (or once after deploying this build, to migrate format-1 rows), check the logged report, then set it back to `false`. |
| `SIGNING_VERIFY_ON_STARTUP` | `false` | When `true`, runs the read-only verification check after startup (`hookrelay.signing.verify-on-startup`), ordered after re-encryption when both are enabled: attempts to decrypt every nondeleted signed endpoint in batches of 100 without locking or writing, logs the exact failure count and the first undecryptable endpoint IDs, and discards every plaintext immediately. Enable it on one instance to detect damaged rows (including after a V13 overlap), rotate only the listed endpoints, re-run until `undecryptable=0`, then set it back to `false`. |

After a key rotation and a job run, confirm that nothing is left before removing the old key: `SELECT count(*) FROM endpoints WHERE deleted_at IS NULL AND signing_secret_nonce IS NOT NULL AND (signing_secret_format <> 2 OR signing_secret_key_version IS DISTINCT FROM '<current version>')`. Once format-2 rows exist, rolling back to a build older than this change breaks signing for them; roll forward instead. ADR-010 in [`docs/architecture.md`](docs/architecture.md) describes the format, the job and the operator procedure.

## Receiving webhooks

Each delivery is an HTTPS `POST` carrying the `webhook-id`, `webhook-timestamp` and `webhook-signature` headers. The signature is `v1,` plus the base64 HMAC-SHA256 of `webhook-id.webhook-timestamp.rawBody`, keyed with the base64-decoded part of the endpoint's `whsec_` secret. The scheme is Standard Webhooks compatible: new secrets are `whsec_` plus the standard base64 (padded) encoding of 32 bytes, so Standard Webhooks libraries can verify deliveries. Secrets issued earlier in the URL-safe format still sign correctly but should be rotated; section 4 of the receiver contract describes how to decode them. Receivers must verify the raw body with a constant-time comparison, reject timestamps more than 300 seconds away from their clock, and deduplicate by `webhook-id`, because delivery is at least once. [`docs/receiving-webhooks.md`](docs/receiving-webhooks.md) is the receiver contract. It covers headers, the body envelope, the secret format, retries, known-answer test vectors and verification examples in Java, Node.js and Python.

## Retry policy

A retryable failure (connection error, timeout, `408`, `429`, `5xx`) is retried on an explicit schedule, not exponential backoff (policy v2, ADR-018 in [`docs/architecture.md`](docs/architecture.md)). A delivery cycle makes 8 attempts: the retries wait 10 s, 1 min, 5 min, 30 min, 2 h, 5 h and 10 h, each drawn within +/-50 %, so the last attempt comes about 17.6 h after the first (nominal) and always before the cycle deadline 24 h after the cycle started. A receiver's `Retry-After` is honoured up to 1 hour. The delivery then records why it stopped: `RETRY_EXHAUSTED` when every attempt failed, `RETRY_HORIZON_EXPIRED` when no retry fits before the deadline, or the attempt's own code (for example `HTTP_4XX`) for a permanent failure. Section 4 of [docs/PHASE_3_DELIVERY_ENGINE.md](docs/PHASE_3_DELIVERY_ENGINE.md) has the full schedule and the reason codes.

| Key | Default | Unit and bounds |
|---|---|---|
| `hookrelay.delivery.retry.schedule` | `10s,1m,5m,30m,2h,5h,10h` | Delay before each retry, in order; 1 to 99 steps, each a whole number of seconds from 1 s to 24 h, summing to at most `cycle-horizon`. A cycle makes one more attempt than there are steps. |
| `hookrelay.delivery.retry.cycle-horizon` | `24h` | Cycle start to cycle deadline; whole seconds, 1 s to 24 h. |
| `hookrelay.delivery.retry.max-retry-after` | `1h` | Longest receiver `Retry-After` honoured; 0 to 24 h. |
| `hookrelay.delivery.retry.deadline-margin` | `60s` | No retry is scheduled later than the cycle deadline minus this; at least 0, less than `cycle-horizon`. |
| `hookrelay.delivery.retry.policy-version` | `v2` | Label stored with every new cycle, `[A-Za-z0-9_-]{1,32}`. |

These keys are not secrets. An invalid value, or an unknown key under `hookrelay.delivery.retry`, stops the application at startup. `cycle-horizon`, `policy-version` and the attempt budget (steps + 1) are stored with each cycle when it starts, so a change to them applies to cycles started afterwards and existing cycles keep their attempt budget and deadline; `schedule`, `max-retry-after` and `deadline-margin` are read at every retry, so a change to them also applies to running cycles after a restart. Override a key with Spring Boot's relaxed binding, for example `HOOKRELAY_DELIVERY_RETRY_SCHEDULE=10s,20s,40s,80s,160s,320s,640s` (the pre-v2 nominal window of about 21 minutes, kept as the documented rollback form).

## Architecture notes

### Ingestion and transactional outbox

The request transaction writes `events` and `outbox_messages`. The publisher (ADR-021 in [`docs/architecture.md`](docs/architecture.md)) runs one round every `hookrelay.outbox.poll-interval` (1 s). A round is one poll, and while each poll is saturated (every one of its `max-batches-per-poll` batches came back full and was published without a single failure), up to `max-immediate-polls` (4) further polls at once instead of after the pause; a poll that is not saturated, or that took `poll-interval` or longer because the database or broker is slow, ends the round. A round therefore publishes up to 2,500 rows before it pauses, and an idle or failing publisher polls once per second as before. A poll first returns rows whose lease expired (a crashed publisher's rows) to `PENDING` with `last_error = 'lease_expired'`, then publishes batch after batch:

1. Claim up to `batch-size` (25) due `PENDING` rows in `(available_at, created_at)` order with `FOR UPDATE SKIP LOCKED`, lease them to this instance for `lease-seconds` (30) and commit. The claim reads the partial index `idx_outbox_pending_due` in index order, so its cost does not grow with the backlog.
2. Outside any database transaction, send every row of the batch as a persistent JSON message on one channel, each with a correlated publisher confirm, then wait for all confirms against one deadline of `confirm-timeout-seconds` (5).
3. Mark the confirmed rows `PUBLISHED` in one statement fenced on `status = 'IN_FLIGHT' AND locked_by = <this instance>`. A row another owner took in the meantime is not marked, is logged as `lease_lost` and is published again. If the mark statement fails, the rows of step 4 are still released before the failure ends the poll.
4. Release every other row to `PENDING` with exponential backoff (at most `max-publish-backoff-seconds`) and one of the bounded reasons in `last_error`: `negative_confirm` (broker nack), `unroutable_return` (no queue bound to the routing key), `confirm_timeout`, `send_failed` (no connection or channel; the rest of the batch is not attempted). Each such row is counted in `hookrelay.outbox.publish_failures{reason}` and logged with the outbox ID, the reason, the cause class, the broker's reply and the retry (`retry=[<n> s]`, or `retry=[none, lease lost]` with an extra `lease_lost` count when another owner took the row first), never the payload: at WARN for the first row of each reason in a minute, at DEBUG otherwise, and each WARN line ends with `sameReasonNotLoggedAtWarn=<n>`, the exact number of rows of that reason logged at DEBUG since the previous WARN line. A broker outage therefore logs a few WARN lines per minute, not one per row.

The poll repeats while a batch came back full and published at least one row, at most `max-batches-per-poll` (20) times, so one poll publishes up to 500 rows; a send failure ends the poll after one batch. `confirm-timeout-seconds + 5` must stay below `lease-seconds`, so a batch always ends within its lease; startup fails otherwise. A crash after the broker accepted a message but before the row was marked produces a duplicate. Consumers must be idempotent using the stable `eventId`.

The publisher registers `hookrelay.outbox.backlog{status=PENDING|IN_FLIGHT}` (counts saturate above 100,000), `hookrelay.outbox.oldest_unpublished_age_seconds` (seconds since the oldest unpublished row, `PENDING` or `IN_FLIGHT`, was created; it keeps growing during a broker outage, because it does not use the retry time a failed publish pushes forward), `hookrelay.outbox.published`, `hookrelay.outbox.publish_failures{reason}` and the timer `hookrelay.outbox.batch`. The two gauges are sampled at the end of a poll at most every `metrics-sample-interval` (10 s). They are served with every other meter on the private management listener (`/actuator/prometheus` on port 9090, [`docs/observability.md`](docs/observability.md)).

The AMQP envelope is versioned (ADR-021). Ingestion writes the version 2 body `{"schemaVersion": 2, "eventId", "projectId", "outboxId"}` into the outbox row, and the publisher sends it with the outbox ID as the AMQP message ID; the event data is stored once, in `events`, and fan-out reads type, time and data from there. The consumer also accepts the five-field body (`eventId`, `projectId`, `eventType`, `createdAt`, `data`, read as version 1) that earlier builds wrote, with or without `"schemaVersion": 1`, and rejects an unknown `schemaVersion` to the broker DLQ as `UNSUPPORTED_SCHEMA_VERSION`.

Upgrade and rollback: a build older than remediation step R5.1a rejects the version 2 body as malformed. R5.1a (the tolerant reader) and R5.1b (the version 2 writer, and V18, which drops `idx_outbox_claimable` with `DROP INDEX CONCURRENTLY`) are steps of one release, Phase 5; "Release A" and "Release B" in ADR-021 are their historical names, not separate artifacts. Upgrading means a fresh install, or, for a running pre-Phase-5 fleet, stop then start: stop the fan-out consumers of every old instance before the first Phase 5 instance serves ingestion traffic (old producers may run until replaced; their version 1 rows are accepted). A mixed rolling deployment is not supported, and there is no feature flag for the version 2 writer. Supported rollback targets are this release or later; prefer fixing forward. Rolling back to the pre-Phase-5 build is unsafe while version 2 rows or messages exist (its consumer rejects them as `MALFORMED`, although its binary runs on the V17 to V23 schema); in an emergency, stop ingestion and let the Phase 5 consumers drain the outbox and the queue first, and recover any leftovers after rolling forward from the retained PUBLISHED outbox rows without a fan-out, not from the bounded DLQ. ADR-021 (section "Release B", decisions 3 and 4) lists the procedures.

Migrations V17, V19, V23, V24 and V25 build indexes under SHARE locks and start with `SET LOCAL lock_timeout = '5s'`: if a long-running writer holds one of their tables, the migration fails with SQLSTATE `55P03` after 5 s instead of queueing every later writer behind it, rolls back completely and stops startup; retry the deployment once that transaction has ended.

| Key | Default | Unit and bounds |
|---|---|---|
| `hookrelay.outbox.poll-interval` | `1000` | Milliseconds between two rounds; positive and at most 106,751 days (a `long` nanosecond count). |
| `hookrelay.outbox.batch-size` | `25` | Rows per claim and per batch; 1 to 500. |
| `hookrelay.outbox.max-batches-per-poll` | `20` | Batches per poll; 1 to 100. |
| `hookrelay.outbox.max-immediate-polls` | `4` | Polls a round starts at once after a saturated poll; 0 to 100. `0` restores one poll per `poll-interval`. |
| `hookrelay.outbox.lease-seconds` | `30` | Lease of a claimed row; at most 3600 and greater than `confirm-timeout-seconds + 5`. |
| `hookrelay.outbox.confirm-timeout-seconds` | `5` | One confirm deadline per batch; 1 to 300. |
| `hookrelay.outbox.max-publish-backoff-seconds` | `60` | Cap of the retry delay after a failed publish; 1 to 3600. |
| `hookrelay.outbox.metrics-sample-interval` | `10s` | Least time between two backlog samples; positive and at most 106,751 days. |

These keys are not secrets. An invalid value, or an unknown key under `hookrelay.outbox`, stops the application at startup, also when the publisher is disabled. The defaults were approved by the maintainer on 2026-12-02 (`max-immediate-polls` was added by remediation step R5.4b; see [docs/capacity/README.md](docs/capacity/README.md) for the measured drain rates).

### Data retention and broker bounds

A retention job (ADR-021 addendum in [`docs/architecture.md`](docs/architecture.md)) deletes data past its age in bounded batches. It is **disabled by default** (`hookrelay.retention.enabled`, `RETENTION_ENABLED`; the local Compose stack enables it). Every age below was **approved** by the maintainer on 2026-12-02; deletion is irreversible, so take a backup (R8.5) before the job runs anywhere with customer data. When enabled it runs every `interval` on its own scheduler thread (`spring.task.scheduling.pool.size` is 5: outbox, dispatch, lease recovery, horizon expiry, retention), on any number of instances at once.

| Rule | Deletes | Default age | Never deletes |
|---|---|---|---|
| Published outbox | `PUBLISHED` outbox rows | `outbox-published-age` 24 h after publication | `PENDING` or `IN_FLIGHT` rows; a row whose event has no fan-out yet |
| Events | the event with its deliveries, cycles, attempts, replay-audit rows, fan-out body and outbox row | `event-retention` 30 days after acceptance | an event with a pending, scheduled or in-progress delivery, an unpublished outbox row, a published row without fan-out, or a replay-audit row younger than `audit-age` |
| Subscriptions | soft-deleted subscriptions | `deleted-row-age` 30 days after deletion | active subscriptions |
| Endpoints | soft-deleted endpoints with their signing-secret ciphertext, subscriptions and dispatch control row | `deleted-row-age` 30 days after deletion | an endpoint that a delivery or a security audit row still references |
| Audits | `endpoint_audit_events`, `delivery_replay_audit_events` | `audit-age` 90 days | younger rows |
| Fan-out rejections | `fanout_rejections` records (see [Fan-out operations](#fan-out-operations)) | `fanout-rejection-age` 30 days | younger rows |

Each batch is one transaction of at most `batch-size` (500) rows, or 50 events with about `batch-size` deliveries, with a 2 s lock timeout and a 10 s statement timeout; each rule runs at most `max-batches-per-run` (100) batches per run. Rows another instance holds are skipped. Rows kept past their age are counted in `hookrelay.retention.blocked{reason}` (`active_deliveries`, `unpublished_outbox`, `missing_fanout`, `young_replay_audit`); they need an operator, not more time. Deletions are counted in `hookrelay.retention.deleted{table}`, and each run logs one INFO summary. A rule that fails with a database error is logged with its SQLSTATE and the other rules still run.

| Key | Default | Bounds |
|---|---|---|
| `hookrelay.retention.enabled` | `false` (`RETENTION_ENABLED`) | |
| `hookrelay.retention.interval` | `10m` | positive |
| `hookrelay.retention.initial-delay` | `2m` | not negative |
| `hookrelay.retention.batch-size` | `500` | 1 to 1000 |
| `hookrelay.retention.max-batches-per-run` | `100` | 1 to 1000, per rule |
| `hookrelay.retention.event-retention` | `30d` | at least 30 days (the cap of every delivery cycle deadline) |
| `hookrelay.retention.outbox-published-age` | `24h` | at least 1 hour |
| `hookrelay.retention.deleted-row-age` | `30d` | at least 7 days (the deleted-endpoint sweep window) |
| `hookrelay.retention.audit-age` | `90d` | positive |
| `hookrelay.retention.fanout-rejection-age` | `30d` | positive |

An invalid value, or an unknown key under `hookrelay.retention`, stops the application at startup, also when the job is disabled.

The RabbitMQ queue and DLQ are bounded by policies in [`config/rabbitmq/definitions.json`](config/rabbitmq/definitions.json), never by queue arguments (an existing queue's arguments cannot change): `hookrelay-events` holds at most 100,000 messages on `hookrelay.events.ingested.v1` with `overflow=reject-publish`, so the broker nacks further publishes and the outbox keeps those rows `PENDING` with `last_error = 'negative_confirm'` until there is room; there is no TTL on that queue. `hookrelay-dlq` holds at most 10,000 messages on the DLQ, drops the oldest first and expires them after 7 days. The limits were approved on 2026-12-02. Docker Compose imports the file through the one-shot `rabbitmq-definitions` service before the backend starts; on any other broker apply the same policies (`rabbitmqctl set_policy`, as `scripts/verify-compose.py` does) and remove one with `rabbitmqctl clear_policy <name>`. An instance with the outbox enabled and fan-out disabled logs a WARN at startup: unless another instance consumes the queue, it fills up to its bound.

### Fan-out operations

The fan-out consumer (ADR-013 in [`docs/architecture.md`](docs/architecture.md)) turns each broker notification into deliveries in one PostgreSQL transaction and acknowledges the message only after that commit. A failure is handled by its class (remediation step R5.5):

- **Infrastructure** (PostgreSQL unreachable, shutting down or out of resources: SQLSTATE `08*`, `53*`, `57P01`-`57P03`; a transaction that cannot start or commit; a failed acknowledgement): the whole consumer pauses, leaving the message unacknowledged, and restarts after 1 to 60 s with jitter. Counted as `hookrelay.fanout.messages{outcome=transient_failure}`.
- **Contention** (a 2 s lock timeout, a statement or transaction timeout, a deadlock: `55P03`, `57014`, `40P01`, `40001`): only that message is requeued (`outcome=contention_requeued`); the other consumers and tenants keep flowing, and each retry first waits out the timeout again. After `hookrelay.fanout.contention-max-redeliveries` (default 10, 1 to 100, approved) requeues on one instance, the next contention failure rejects the message as `CONTENTION_EXHAUSTED`. The count is kept in memory per instance (at most 10,000 message IDs; an eviction is counted as `outcome=requeue_count_evicted`), and it is forgotten only once the acknowledgement or reject has succeeded, so a failed rejection record keeps the message exhausted.
- **Anything else** is rejected as `INVARIANT_FAILURE`; retrying cannot change it.

Every rejected notification (also `MALFORMED`, `TOO_LARGE`, `UNKNOWN_IDENTITY`, `METADATA_MISMATCH`, `HISTORICAL_EVENT`, `UNSUPPORTED_SCHEMA_VERSION`) goes to the broker DLQ, which is bounded and drops its oldest messages, and leaves a durable row in `fanout_rejections` that is written and committed before the reject. If that row cannot be written, the message stays unacknowledged and the consumer pauses (`outcome=rejection_record_failure`), so no reject goes unrecorded. Rejections are counted in `hookrelay.fanout.rejections{reason}`. A row holds the IDs the notification named (`project_id`, `event_id` and `outbox_id` are empty when its body could not be read, and are the claimed, unverified values for `UNKNOWN_IDENTITY`), the AMQP message ID, the reason, an exception class name in `detail` (never a message, SQL or payload), the broker body size, the redelivery flag, the consumer instance and `rejected_at`. The table is operator data: no API exposes it, and every query must name the project when one is known:

```sql
-- Recent rejections, newest first
SELECT rejected_at, reason, project_id, event_id, outbox_id, message_id, detail, redelivered
FROM fanout_rejections WHERE rejected_at > now() - interval '1 day' ORDER BY rejected_at DESC LIMIT 100;

-- One project's events whose notification was rejected
SELECT event_id, reason, detail, rejected_at FROM fanout_rejections
WHERE project_id = '<project id>' ORDER BY rejected_at DESC LIMIT 100;
```

Reconciliation: `FanoutStore.findPublishedWithoutSnapshot(projectId, limit)` lists a project's events whose outbox row was published more than 60 seconds ago but that have no fan-out (at most 100 IDs, a 5 s query limit); it never republishes. Until an operator API exists, run the same query in `psql`:

```sql
SELECT e.id FROM events e WHERE e.project_id = '<project id>'
  AND EXISTS (SELECT 1 FROM outbox_messages o WHERE o.project_id = e.project_id
    AND o.aggregate_id = e.id AND o.message_type = 'EVENT_INGESTED' AND o.status = 'PUBLISHED'
    AND o.published_at < clock_timestamp() - interval '60 seconds')
  AND NOT EXISTS (SELECT 1 FROM event_fanouts f WHERE f.project_id = e.project_id AND f.event_id = e.id)
ORDER BY e.created_at, e.id LIMIT 100;
```

An event found there whose rejection was `CONTENTION_EXHAUSTED`, or an `INVARIANT_FAILURE` whose cause is fixed, can be fanned out again by returning its outbox row to the publisher (`UPDATE outbox_messages SET status = 'PENDING', available_at = now(), published_at = NULL WHERE project_id = '<project id>' AND aggregate_id = '<event id>' AND status = 'PUBLISHED'`); fan-out is idempotent, so an event that already has a fan-out is acknowledged as a duplicate. There is no automatic re-fan-out; remediation step R8.6 owns the runbook.

### Tenant isolation

The API key determines the project and organization in a request-scoped `TenantContext`. Application code must use that context; do not accept a project or organization ID from an untrusted request body. Every tenant-owned query added later must include the authenticated project/organization predicate.

### Production work still required

Before onboarding real customers, implement and review:

1. Outbound destination registration and strict SSRF defenses (private/reserved IP ranges, DNS rebinding, redirect policy, metadata endpoints, port allowlists, response-size and timeout limits).
2. Delivery creation for matching endpoint subscriptions, signed HTTP dispatch, concurrency and per-endpoint rate limits.
3. Batch replay (already implemented: single-delivery manual replay with its audit trail, ADR-020, and the delivery history and dead-letter read API, ADR-023).
4. API-key creation/rotation/revocation management, organization membership, dashboard authentication, authorization, and audit logs.
5. Secret encryption with KMS/envelope encryption (the migration reserves a ciphertext column for endpoint signing secrets).
6. Backups before the retention job is enabled with customer data (its periods were approved on 2026-12-02; the job exists and is disabled by default), data export, privacy controls, backup/restore and disaster-recovery procedures.
7. Distributed rate limiting, quotas, abuse protection, observability alerts, and load/chaos testing.
8. TLS termination, private networking, managed database/broker, non-default credentials, secret manager, and container image scanning.

Do not expose the local development profile or management ports to the public internet.

## Project layout

```text
hookrelay/
├── backend/
│   ├── Dockerfile
│   ├── build.gradle.kts
│   ├── settings.gradle.kts
│   ├── gradle/wrapper/gradle-wrapper.properties
│   ├── generate-wrapper.sh / generate-wrapper.ps1
│   └── src/
│       ├── main/java/com/hookrelay/
│       │       ├── auth/          # API-key auth + tenant context + rate limiting
│       │       ├── common/        # API errors and request constraints
│       │       ├── config/        # RabbitMQ + app + filter configuration
│       │       ├── endpoint/      # destination CRUD, subscriptions, signing secrets
│       │       ├── event/         # event API and ingestion use case
│       │       ├── outbox/        # asynchronous broker publisher
│       │       └── security/      # signing encryption and SSRF URL validation
│       ├── main/resources/
│       │   ├── db/migration/  # Flyway schema
│       │   ├── application.yml
│       │   └── application-local.yml
│       └── test/java/         # unit/contract tests
├── frontend/README.md         # Next.js app planned next
├── infrastructure/
├── docs/
│   ├── architecture.md
│   ├── stack-versions.md
│   └── openapi.yaml
├── docker-compose.yml
└── .env.example
```
