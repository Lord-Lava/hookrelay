# Configuration reference and environment matrix

This document lists every configuration key of HookRelay with its default, its value in each
environment, its sensitivity and the remediation step that owns it (remediation step R8.1, audit
M-03). It also defines the Spring profiles, the production configuration guard and the CI hygiene
check that keep test-only and local-only settings out of deployments.

`backend/src/main/resources/application.yml` holds every default. A value is changed through an
environment variable (the explicit `${NAME:default}` placeholder where `application.yml` has one,
otherwise Spring Boot's relaxed name: dots become underscores, dashes are removed, upper case, for
example `HOOKRELAY_OUTBOX_POLLINTERVAL`), a command-line argument, or, under the `prod` profile, a
file under `/run/secrets/` whose name is the property name (configuration tree import; the secret
wiring of the beta deployment is remediation step R8.3, `deploy/compose.prod.yml`; rendering from
the secret store, the binding tests and the precedence between files and variables are R8.4,
[secrets.md](secrets.md)). Every record-backed `hookrelay.*` block
validates its values when the application starts. These blocks also refuse unknown keys, so a
misspelt key fails startup: `hookrelay.outbox`, `hookrelay.retention`, `hookrelay.endpoints`,
`hookrelay.replay`, `hookrelay.metrics.sampler`, `hookrelay.delivery.dispatcher`,
`hookrelay.delivery.retry`, `hookrelay.http.tomcat` and `hookrelay.notification.email`.

The local-only variable file is [`.env.example`](../.env.example). The deployment counterpart is
[`deploy/.env.prod.example`](../deploy/.env.prod.example) (remediation step R8.3, section
[Beta deployment variables](#beta-deployment-variables) below).

## Profiles

| Profile | Used for | What it changes |
|---|---|---|
| `local` | Developer laptops (`docker-compose.yml`), and the disposable Compose stacks that `scripts/verify-compose.py` and `scripts/verify-observability.py` build with synthetic keys and remove after the run | Seeds a development organization, project and the API key from `HOOKRELAY_DEV_API_KEY` (`LocalDevDataInitializer`); prints human-readable log lines. Never shared, never exposed to a network, never combined with `prod`. |
| none | A packaged jar started without a profile, for example to inspect it | The defaults of `application.yml`, nothing else. Not a deployment profile: the guard does not run. |
| `test` | The Gradle `test` and `e2eTest` tasks, locally and in CI (`src/test/resources/application-test.yml`, never packaged) | A synthetic signing key, small pools, outbox, fan-out and dispatcher off unless a test class enables them. |
| `prod` | Private beta and every later environment | `application-prod.yml`: secrets from `/run/secrets/`, no default for the two operator switches, health details hidden, forwarded headers honoured. The production configuration guard runs. |

Activate a profile with `SPRING_PROFILES_ACTIVE`. Under `prod` the guard below runs; `prod` refuses to start together with `local`
(rule CFG-01), and the hygiene check refuses `local` in every deployment file.

## Environments

| Environment | Profile | Infrastructure | Data |
|---|---|---|---|
| Local | `local` | `docker-compose.yml` on a laptop; every port on loopback | synthetic only |
| Internal test | `test` (Gradle), `local` (the isolated Compose smoke stacks) | CI runners and Testcontainers; the disposable Compose stacks of `verify-compose.py` and `verify-observability.py` | synthetic only |
| Private beta | `prod` | One hardened Azure VM with Docker Compose, Caddy TLS, PostgreSQL and RabbitMQ as containers on an internal network (decision D-13, ADR-024; remediation steps R8.3 and R8.3a) | invited customers |
| Paid production | `prod` | Managed PostgreSQL with `sslmode=verify-full` and a managed broker over AMQPS; KMS envelope encryption for the signing master key (ADR-025) | paying customers |
| Business-critical | `prod` | As paid production, with the stricter targets and reviews of a business-critical service | customers with contractual availability |

In the tables below, `=` means the value in the Default column. "Required" means the application
does not start without a value. Sensitivity "secret" means the value is injected from a secret
store, never committed, never logged and never echoed by the guard; from the private beta on, it
is a file under `/run/secrets/` rendered by `deploy/bin/render-secrets.sh`, never an environment
variable ([secrets.md](secrets.md) lists every secret with its rotation and blast radius).
"internal" means not secret, but not for customers either.

## Production configuration guard

`com.hookrelay.config.ProductionConfigurationGuard` is a Spring Boot `EnvironmentPostProcessor`
(registered in `META-INF/spring.factories`). It runs after the configuration files are loaded and
before any bean is created, so a rejected configuration never connects to PostgreSQL or RabbitMQ,
never runs a Flyway migration and never seeds data. It is active only under the `prod` profile. It
evaluates every rule and then fails startup with one `IllegalStateException`:

```text
Production configuration guard failed: CFG-02 hookrelay.signing.encryption-key must be set; CFG-08 spring.rabbitmq.password must not be a local or default password
```

The message names properties only, never their values. No property turns the guard off: when a
rule rejects a legitimate production configuration, change the rule and its test.

| Rule | Property | Requirement under `prod` |
|---|---|---|
| CFG-01 | `spring.profiles.active` | does not include `local` |
| CFG-02 | `hookrelay.signing.encryption-key` | set (the key's format and length are checked by `AesGcmSigningSecretService`) |
| CFG-03 | `hookrelay.outbox.enabled`, `hookrelay.outbox.scheduling-enabled` | both `true`; `scheduling-enabled` exists only for tests |
| CFG-04 | `spring.flyway.enabled`, `spring.flyway.clean-disabled` | both `true` |
| CFG-05 | `management.server.port`, `management.endpoints.web.exposure.include` | a port that differs from `server.port` (`0`, a random port, is allowed); exposure lists only `health`, `prometheus`, `info` |
| CFG-06 | `server.error.include-message`, `server.error.include-binding-errors`, `server.error.include-stacktrace` | `never`, `never`, unset or `never` |
| CFG-07 | `logging.level.root`, `logging.level.org.springframework.jdbc.core` and `logging.level.org.apache.hc`, each with its child and ancestor loggers (`org.springframework.jdbc`, `org.springframework`, `org.apache`, `org`: a level set there is inherited; EMAIL_PLAN D-E55, review L4) | not `DEBUG` or `TRACE` (SQL parameter logging would print payloads and ciphertexts; Apache HttpClient 5's header and wire logging would print request headers, among them the Resend API key, [EMAIL_PLAN.md](EMAIL_PLAN.md) Section 9.6) |
| CFG-08 | `spring.datasource.password`, `spring.rabbitmq.password` | set, and not `local_only_change_me`, `guest`, `postgres` or `hookrelay` (any case) |
| CFG-09 | `hookrelay.local.dev-api-key` | unset or empty |
| CFG-10 | `hookrelay.fanout.enabled`, `hookrelay.delivery.dispatcher.enabled`, `hookrelay.console.enabled` | `true` or `false`; `false` is legal (for the first two: an API-only node, logged as a warning; for the console: no console API, not logged) |
| CFG-11 | `management.endpoint.health.show-details`, `management.endpoint.health.group.<name>.show-details` | unset, `never` or `when_authorized` |
| CFG-12 | `hookrelay.http.tomcat.*`, `server.tomcat.max-swallow-size` | `reject`, `false`, `false`; the swallow size set and at least `hookrelay.http.max-request-bytes` |
| CFG-13 | `logging.structured.format.console` | set (structured ECS logs; an empty value prints plain text) |
| CFG-14 | `hookrelay.console.oidc.*`, only when `hookrelay.console.enabled=true` (the plan's symbolic rule CFG-AUTH-OIDC, step A.2 of [AUTH_PLAN.md](AUTH_PLAN.md)) | `issuer` an `https://` URI; `jwks-uri` set, `https://`, or `http://` only to an internal service name: one label of letters, digits and hyphens starting with a letter (such as the edge-network alias `keycloak-edge`), never `localhost` or an IP literal (IPv4, an integer form or bracketed IPv6); `audience` and `authorized-party` not blank; `jwks-cache-ttl` at least `1m`; `jwks-min-refetch-interval` at least `5s` |
| CFG-15 | `hookrelay.console.dashboard-base-url`, only when `hookrelay.console.enabled=true` (the plan's symbolic rule CFG-AUTH-DASHBOARD-URL, step A.4 of [AUTH_PLAN.md](AUTH_PLAN.md)) | an `https://` URI with a host (the base default `http://localhost:3001` is refused, so production sets `HOOKRELAY_DASHBOARD_BASE_URL`) |
| CFG-16 | `hookrelay.console.keycloak-admin.client-secret` and `hookrelay.console.keycloak-admin.base-url`, only when `hookrelay.console.enabled=true` (the plan's symbolic rule CFG-AUTH-KEYCLOAK-ADMIN, step A.7 of [AUTH_PLAN.md](AUTH_PLAN.md)) | the secret set and not blank (the file secret `/run/secrets/hookrelay.console.keycloak-admin.client-secret`); the base URL `https://`, or `http://` only to an internal service name as for CFG-14 (decision D-A18), never `localhost` or an IP literal |
| CFG-17 | `spring.datasource.hikari.data-source-properties.socketTimeout` (`DB_SOCKET_TIMEOUT_SECONDS`), and a `socketTimeout` parameter of `spring.datasource.url`, which wins in pgjdbc | a whole number of seconds from 1 to 2147483 (0 disables the read bound of defect R9.1-D1; a negative value is ignored by pgjdbc, a larger one overflows) |
| CFG-18 | `hookrelay.notification.email.enabled` (`HOOKRELAY_EMAIL_ENABLED`; the plan's symbolic rule CFG-EMAIL-EXPLICIT, [EMAIL_PLAN.md](EMAIL_PLAN.md) Section 11) | `true` or `false`; `false` is legal and not logged (no transactional email: queued messages are recorded as cancelled) |
| CFG-19 | `hookrelay.notification.email.capture.directory` always; `hookrelay.notification.email.provider` when email is enabled (CFG-EMAIL-PROVIDER) | the capture directory unset (the capture provider writes messages, invitation links included, to files); the provider `resend` |
| CFG-20 | `hookrelay.notification.email.resend.api-key`, `hookrelay.notification.email.resend.base-url`, `hookrelay.notification.email.from-address` and `hookrelay.notification.email.worker.scheduling-enabled`, only when email is enabled (CFG-EMAIL-RESEND) | the API key set (the file secret `/run/secrets/hookrelay.notification.email.resend.api-key`); the base URL exactly `https://api.resend.com`; the sender set; the loop scheduled (the test-only switch not `false`, D-E65) |
| CFG-21 | `hookrelay.console.enabled` and `hookrelay.notification.email.enabled` (CFG-EMAIL-CONSOLE, [EMAIL_PLAN.md](EMAIL_PLAN.md) E3, Q-E01) | a console-enabled instance has email enabled: invitations reach their invitee by email only (fail closed) |
| CFG-22 | `hookrelay.notification.email.budget.monthly-limit` (`HOOKRELAY_EMAIL_BUDGET_MONTHLY`; CFG-EMAIL-BUDGET, [EMAIL_PLAN.md](EMAIL_PLAN.md) Section 7.5) | not `0` while email is enabled: `0` turns the monthly window off, but every Resend plan has a monthly quota (`deploy.sh` refuses it too); a daily `0` stays allowed |

A value that still contains an unresolved `${...}` placeholder counts as not set. The guard reads
values through Spring Boot's relaxed binding, so a key set as a YAML key, an environment variable
or a secret file is evaluated the same way. Outbox-only instances (publisher on, fan-out off) are
not refused: `PublishOnlyInstanceWarning` logs them, because another instance may consume.

## Configuration hygiene check

`scripts/check-config-hygiene.py` (CI step "Check configuration files for test-only flags and
unsafe values") scans `backend/src/main/resources/application*.yml` except
`application-local.yml`, and every `.yml`, `.yaml` and `.env*` file under `deploy/`. It reports
`file:line: rule: text` and exits 1 for:

- `scheduling-enabled: false` (test-only flag);
- the `local` profile in `spring.profiles.active`, `include` or `default`, in any form
  (`SPRING_PROFILES_ACTIVE: local`, `- SPRING_PROFILES_ACTIVE=local`, `--spring.profiles.active=local`);
- `show-details: always` in `application-prod.yml` and under `deploy/` (the base configuration may
  show details on the private port, ruling X-17);
- `include-stacktrace: always` or `on_param`;
- an Actuator exposure of `*`, `env`, `heapdump`, `threaddump`, `shutdown`, `configprops`, `beans`
  or `mappings`;
- the Tomcat de-hardening values `encoded-solidus-handling: decode` or `passthrough`,
  `allow-backslash: true` and `allow-trace: true`;
- a `hookrelay.*` key of `application.yml` that this document does not name.

## Tomcat connector hardening

Ruling X-08 pins four Tomcat settings in `application.yml` for every profile, so that a changed
Tomcat default cannot loosen them silently. Spring Boot 4.1.2 has a property for the swallow size
(`server.tomcat.max-swallow-size`) but no `server.tomcat.*` property for the connector attributes
`encodedSolidusHandling`, `allowBackslash` and `allowTrace`. HookRelay therefore binds them as
`hookrelay.http.tomcat.*` (`TomcatHardeningProperties`) and applies them to every connector with a
`TomcatConnectorCustomizer` (`TomcatHardeningConfiguration`). If a later Spring Boot release adds
`server.tomcat.*` equivalents, migrate the three keys to them and keep rule CFG-12 and the hygiene
patterns in step. `TomcatHardeningIntegrationTest` proves the behaviour over a real socket: an
encoded `/` (`%2F`) answers 400 and `TRACE` answers 405, both before any application filter runs.

## Accepted risk: plaintext traffic to PostgreSQL and RabbitMQ in the beta

ACCEPT RISK (private beta). On the beta host the application reaches PostgreSQL and RabbitMQ over
plaintext connections on the internal Compose network, which never leaves the host and has no
published database or broker port (ADR-024). An attacker who can read that network already
controls the host. The decision is revisited at paid production, where managed services are used
with `sslmode=verify-full` for PostgreSQL and AMQPS for RabbitMQ.

## Key reference

### Credentials and secrets

| Key | Environment variable | Default | Local | Internal test | Private beta | Paid production | Business-critical | Sensitivity | Owner |
|---|---|---|---|---|---|---|---|---|---|
| `spring.datasource.password` | `SPRING_DATASOURCE_PASSWORD` | none: required | `local_only_change_me` (Compose) | Testcontainers credential | required; file secret `/run/secrets/spring.datasource.password`, never a variable; never a local/default password (CFG-08) | as beta, managed database credential, rotated every 90 days | as paid production | secret (file) | R8.1 (guard), R8.4 (injection, rotation) |
| `spring.rabbitmq.password` | `SPRING_RABBITMQ_PASSWORD` | none: required | `local_only_change_me` (Compose) | Testcontainers credential, or a generated per-test user under `prod` | required; file secret `/run/secrets/spring.rabbitmq.password`, never a variable; never `guest` or a local/default password (CFG-08) | as beta, managed broker credential, rotated every 90 days | as paid production | secret (file) | R8.1 (guard), R8.4 (injection, rotation) |
| `hookrelay.signing.encryption-key` | `SIGNING_ENCRYPTION_KEY` | empty | generated per laptop (`openssl rand -base64 32`), Compose requires it | synthetic all-zero key (`application-test.yml`) | required (CFG-02), file secret `/run/secrets/hookrelay.signing.encryption-key` | required; KMS envelope encryption, deferred from the beta (ADR-025) | as paid production | secret (file) | R1.1, R2.3, R8.1 (guard), R8.4 |
| `hookrelay.signing.key-version` | `SIGNING_KEY_VERSION` | `v1` | = | = | version label of the current key in `deploy/.env.prod`, never a file (a `hookrelay.signing.key-version` file would override it); a new label on every rotation | = ([rotation runbook](runbooks/signing-master-key-rotation.md)) | = (rotation runbook) | internal | R2.3, R8.4 |
| `hookrelay.signing.decryption-keys.<version>` | `HOOKRELAY_SIGNING_DECRYPTIONKEYS_<VERSION>` (relaxed; versions of lower-case letters and digits only), `SPRING_APPLICATION_JSON` or a YAML map | none | unset; an override file during a local rotation | set by key-ring tests only | retired keys during a rotation only: files of `/run/secrets/hookrelay.signing.decryption-keys/` (runbook steps 1 to 5; ADR-010, rulings X-10, X-19) | as beta | as beta | secret (file) | R2.3, R8.4 |
| `hookrelay.local.dev-api-key` | `HOOKRELAY_DEV_API_KEY` (read by `application-local.yml` only) | none (not set in `application.yml`) | required by the `local` seed | unset | must be unset (CFG-09) | must be unset (CFG-09) | must be unset (CFG-09) | secret | pre-remediation; R8.1 (guard) |
| `hookrelay.console.keycloak-admin.client-secret` | none: a file secret only (never a variable or a YAML value) | none; without it the Keycloak admin client is not configured (one WARN at start-up; account deletions stay `DELETION_PENDING`) | unset (the local stack does not configure the admin client) | the test stub's synthetic secret (`KeycloakAdminStub`) | required when the console is enabled (CFG-16); file secret `/run/secrets/hookrelay.console.keycloak-admin.client-secret`, the secret of the Keycloak client `hookrelay-backend-admin` ([secrets.md](secrets.md)) | as beta | as beta | secret (file) | A.1 (secret), A.7 (use) |

### Connections and pools

| Key | Environment variable | Default | Local | Internal test | Private beta | Paid production | Business-critical | Sensitivity | Owner |
|---|---|---|---|---|---|---|---|---|---|
| `spring.datasource.url` | `SPRING_DATASOURCE_URL` | `jdbc:postgresql://localhost:5432/hookrelay` | Compose service `postgres` | per-test database (Testcontainers) | container on the internal network, plaintext (accepted risk below) | managed PostgreSQL with `sslmode=verify-full` | as paid production | internal | pre-remediation; R8.3 |
| `spring.datasource.username` | `SPRING_DATASOURCE_USERNAME` | `hookrelay` | = | Testcontainers user | `hookrelay`, a non-superuser role that owns the database and runs the migrations (`deploy/postgres/initdb/10-application-role.sh`) | as beta, managed database role | as beta | internal | pre-remediation; R8.3 |
| `spring.datasource.hikari.maximum-pool-size` | `DB_POOL_MAX_SIZE` | `24` | = | `21` (`application-test.yml`) | = (startup fails below the connection budget: 21 with every component on, seven scheduler threads since EMAIL_PLAN E5) | =, re-measured with the R5.4 bench | =, re-measured | internal | R3.4 |
| `spring.datasource.hikari.minimum-idle` | `DB_POOL_MIN_IDLE` | `2` | = | `1` | = | = | = | internal | R3.4 |
| `spring.datasource.hikari.connection-timeout` | `DB_CONNECTION_TIMEOUT_MS` | `2000` (ms) | = | = | = | = | = | internal | R3.4 |
| `spring.datasource.hikari.validation-timeout` | none (`application.yml`) | `3000` (ms) | = | = | = | = | = | internal | pre-remediation; documented in v0.1.1 |
| `spring.datasource.hikari.data-source-properties.socketTimeout` | `DB_SOCKET_TIMEOUT_SECONDS` | `60` (s; pgjdbc `socketTimeout`, longest wait for any read on a pooled connection) | = | = (`3` in `DatabaseSocketTimeoutIntegrationTest` and `DatabaseHangHttpIntegrationTest`) | = (CFG-17: 1 to 2147483; not forwarded by `deploy/compose.prod.yml`, so the default applies) | = | = | internal | R3.4 follow-up (R9.1-D1) |
| `hookrelay.database.migration-socket-timeout-seconds` | `DB_MIGRATION_SOCKET_TIMEOUT_SECONDS` | `0` (s; no bound) | = | = | = | = | = | internal | R3.4 follow-up (R9.1-D1) |
| `spring.rabbitmq.host` | `SPRING_RABBITMQ_HOST` | `localhost` | Compose service `rabbitmq` | Testcontainers broker | container on the internal network, plaintext (accepted risk below) | managed broker over AMQPS (`spring.rabbitmq.ssl.enabled=true`) | as paid production | internal | pre-remediation; R8.3 |
| `spring.rabbitmq.port` | `SPRING_RABBITMQ_PORT` | `5672` | = | Testcontainers port | = | `5671` (AMQPS) | `5671` (AMQPS) | internal | pre-remediation; R8.3 |
| `spring.rabbitmq.username` | `SPRING_RABBITMQ_USERNAME` | `hookrelay` | = | Testcontainers admin, or a generated per-test user | `hookrelay`, the only broker user: no management tag, permissions on `^hookrelay\.` (`deploy/rabbitmq/20-hookrelay-application-user.conf`) | as beta | as beta | internal | pre-remediation; R8.3 |

`validation-timeout` is more than the bound of `isValid()`: HikariCP 7.0.2 also sets it as the socket
timeout of every new connection while it sets the connection up (`PoolBase.setupConnection`: `isValid`,
then `SHOW TRANSACTION ISOLATION LEVEL`), and while it checks a borrowed connection that has been idle.
A server that answers the first connection of the pool more slowly than 3 s therefore fails startup:
pgjdbc closes the timed-out connection (`08006`), HikariCP logs `Default transaction isolation level
detection failed`, and its next call meets `08003 This connection has been closed.`. The first start of
v0.1.0 on the Azure host failed this way and Docker restarted the backend (v0.1.1 release notes).

- For any `initialization-fail-timeout` of 0 or more (the default is 1 ms), HikariCP's initial check
  does not retry a setup failure; a timeout only repeats attempts whose connection could not be opened
  at all.
- A negative value skips the initial check and the pool starts at once, but it does not recover in
  the process: HikariCP has marked the driver check done without learning the default isolation
  level, so every later setup, on a healthy server too, fails with `Transaction isolation level -1
  not supported.` and every `getConnection()` times out after `connection-timeout` (observed with
  HikariCP 7.0.2 and pgjdbc 42.7.14). Only a new process recovers, which is what Docker's restart gives.

Raising the value would hide a stalled database and lengthen every borrow-time check; investigate the
stall instead. `ConnectionPoolFirstConnectionStallIntegrationTest` pins the startup behaviour with the
packaged settings: a first `SHOW TRANSACTION ISOLATION LEVEL` held back for a third of the timeout
starts the pool; held back for twice the timeout plus 200 ms (6.2 s today) it fails after the timeout
with that signature and one connection attempt, also with `initialization-fail-timeout` at 30 s (the
negative case is not tested). If this test starts failing after a HikariCP or pgjdbc upgrade, the
v0.1.1 decision needs a new look.

`socketTimeout` (defect R9.1-D1) bounds every read on a pooled connection, so a database that stops
answering without closing its connections (a frozen host or container, a network partition) fails
the statement after 60 s with `08006` instead of blocking the thread until the database answers:
the fan-out consumer pauses, HTTP requests are answered 503 with `Retry-After` (a lost `COMMIT`
stays 500, its outcome being unknown), background loops retry on their next run. 60 s is twice the
longest legitimate wait for one reply (docs/PHASE_3_DELIVERY_ENGINE.md, "Database hang behaviour").
It is a pgjdbc connection property passed through HikariCP, in whole seconds; a `socketTimeout` in
`SPRING_DATASOURCE_URL` takes precedence over it. Before the pool connects, startup refuses a value
that is not a whole number from 0 to 2147483 (`DatabaseSocketTimeoutValidator`; pgjdbc 42.7.14
would ignore a negative value and overflow a larger one), and production rule CFG-17 also refuses
0, which disables the bound.
`deploy/compose.prod.yml` does not forward `DB_SOCKET_TIMEOUT_SECONDS`, so production runs with the
default of 60 s; this is deliberate and fails safe. Flyway's migration connections get
`hookrelay.database.migration-socket-timeout-seconds` instead (0, no bound), because a migration's
length grows with the data; a value from 0 to 2147483 is accepted, anything else fails startup.

### HTTP server and Tomcat

| Key | Environment variable | Default | Local | Internal test | Private beta | Paid production | Business-critical | Sensitivity | Owner |
|---|---|---|---|---|---|---|---|---|---|
| `server.port` | `SERVER_PORT` | `8080` | = | random port in HTTP tests | = (behind Caddy) | = | = | internal | pre-remediation |
| `server.tomcat.threads.max` | `HTTP_MAX_THREADS` | `48` | = | = | = | =, re-measured with the R5.4 bench | =, re-measured | internal | R3.4 |
| `server.tomcat.max-swallow-size` | `SERVER_TOMCAT_MAXSWALLOWSIZE` | `1MB` | = | = | =; at least `hookrelay.http.max-request-bytes` (CFG-12) | = (CFG-12) | = (CFG-12) | internal | R8.1 (ruling X-08) |
| `hookrelay.http.max-request-bytes` | `HOOKRELAY_HTTP_MAXREQUESTBYTES` (relaxed) | `270336` | = | lowered per test where a test needs it | = | = | = | internal | pre-remediation; R2.1 |
| `hookrelay.http.tomcat.encoded-solidus-handling` | `HOOKRELAY_HTTP_TOMCAT_ENCODEDSOLIDUSHANDLING` (relaxed) | `reject` | = | = | `reject` (CFG-12) | `reject` (CFG-12) | `reject` (CFG-12) | internal | R8.1 (ruling X-08) |
| `hookrelay.http.tomcat.allow-backslash` | `HOOKRELAY_HTTP_TOMCAT_ALLOWBACKSLASH` (relaxed) | `false` | = | = | `false` (CFG-12) | `false` (CFG-12) | `false` (CFG-12) | internal | R8.1 (ruling X-08) |
| `hookrelay.http.tomcat.allow-trace` | `HOOKRELAY_HTTP_TOMCAT_ALLOWTRACE` (relaxed) | `false` | = | = | `false` (CFG-12) | `false` (CFG-12) | `false` (CFG-12) | internal | R8.1 (ruling X-08) |
| `server.error.include-message` | `SERVER_ERROR_INCLUDEMESSAGE` | `never` | = | = | `never` (CFG-06) | `never` (CFG-06) | `never` (CFG-06) | internal | R2.4, R8.1 (guard) |
| `server.error.include-binding-errors` | `SERVER_ERROR_INCLUDEBINDINGERRORS` | `never` | = | = | `never` (CFG-06) | `never` (CFG-06) | `never` (CFG-06) | internal | R2.4, R8.1 (guard) |
| `server.error.include-stacktrace` | `SERVER_ERROR_INCLUDESTACKTRACE` | unset (Boot: `never`) | = | = | unset or `never` (CFG-06) | unset or `never` (CFG-06) | unset or `never` (CFG-06) | internal | R8.1 (guard) |
| `server.forward-headers-strategy` | `SERVER_FORWARDHEADERSSTRATEGY` | unset; `framework` under `prod` | unset | unset | `framework` (Caddy is the only ingress, D-13) | = under `prod` | = under `prod` | internal | R8.1 |
| `hookrelay.events.max-payload-bytes` | `HOOKRELAY_EVENTS_MAXPAYLOADBYTES` (relaxed) | `262144` | = | lowered per test where a test needs it | = | = | = | internal | pre-remediation; R2.4 |
| `hookrelay.rate-limit.requests` | `PROJECT_REQUESTS_PER_WINDOW` | `1000` | = | lowered per test where a test needs it | = (per-plan quotas are not implemented) | = | = | internal | pre-remediation |
| `hookrelay.rate-limit.window-seconds` | `PROJECT_REQUEST_WINDOW_SECONDS` | `60` | = | = | = | = | = | internal | pre-remediation |
| `hookrelay.replay.requests` | `HOOKRELAY_REPLAY_REQUESTS` (relaxed) | `10` | = | = | = | = | = | internal | R4.3 |
| `hookrelay.replay.window-seconds` | `HOOKRELAY_REPLAY_WINDOWSECONDS` (relaxed) | `60` | = | = | = | = | = | internal | R4.3 |
| `hookrelay.auth.last-used-sampling-seconds` | `HOOKRELAY_AUTH_LASTUSEDSAMPLINGSECONDS` (relaxed) | `60` | = | `1` in tests that observe every write | = | = | = | internal | R5.3 |
| `hookrelay.endpoints.max-subscriptions-per-endpoint` | `HOOKRELAY_ENDPOINTS_MAXSUBSCRIPTIONSPERENDPOINT` (relaxed) | `100` | = | = | = | = | = | internal | R5.2 |

### Management, health and logging

| Key | Environment variable | Default | Local | Internal test | Private beta | Paid production | Business-critical | Sensitivity | Owner |
|---|---|---|---|---|---|---|---|---|---|
| `management.server.port` | `MANAGEMENT_SERVER_PORT` | `9090` | = (not published by Compose) | =, or random | =; set and different from `server.port` (CFG-05) | = (CFG-05) | = (CFG-05) | internal | R6.1, R8.1 (guard) |
| `management.server.address` | `MANAGEMENT_SERVER_ADDRESS` | `127.0.0.1`; the image sets `0.0.0.0` | `0.0.0.0` on the Compose network | = | `0.0.0.0` (image); never published, reachable only from Caddy's readiness probe on the internal edge network (host policy, ADR-024) | = (network policy) | = (network policy) | internal | R6.1, R8.3 |
| `management.endpoints.web.exposure.include` | `MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE` | `health,prometheus,info` | = | = | a subset of `health`, `prometheus`, `info` (CFG-05) | = (CFG-05) | = (CFG-05) | internal | R6.1, R8.1 (guard) |
| `management.endpoint.health.show-details` | `MANAGEMENT_ENDPOINT_HEALTH_SHOWDETAILS` | `always`; `never` under `prod` | `always` (ruling X-17) | `always` | `never` (CFG-11; `when_authorized` also allowed) | `never` (CFG-11) | `never` (CFG-11) | internal | R6.1, R8.1 |
| `management.endpoint.health.group.readiness.show-details` | `MANAGEMENT_ENDPOINT_HEALTH_GROUP_READINESS_SHOWDETAILS` | `always`; `never` under `prod` | `always` | `always` | `never` (CFG-11, every health group) | `never` (CFG-11) | `never` (CFG-11) | internal | R6.2, R8.1 |
| `logging.structured.format.console` | `LOGGING_STRUCTURED_FORMAT_CONSOLE` | `ecs`; empty (plain text) under `local` | empty: human-readable lines | `ecs` | `ecs`; never empty (CFG-13) | `ecs` (CFG-13) | `ecs` (CFG-13) | internal | R6.2, R8.1 (guard) |
| `logging.structured.ecs.service.environment` | `HOOKRELAY_ENVIRONMENT` | `local` | = | = | `beta` | `production` | `production` | public | R6.2 |
| `logging.level.root` | `LOGGING_LEVEL_ROOT` | unset (Boot: `INFO`) | = | = | not `DEBUG` or `TRACE` (CFG-07) | not `DEBUG` or `TRACE` (CFG-07) | not `DEBUG` or `TRACE` (CFG-07) | internal | R8.1 (guard) |
| `logging.level.org.springframework.jdbc.core` | `LOGGING_LEVEL_ORG_SPRINGFRAMEWORK_JDBC_CORE` | `WARN` | = | = | not `DEBUG` or `TRACE`, also for its child loggers (CFG-07): `TRACE` logs bound SQL parameters, ciphertexts included | = (CFG-07) | = (CFG-07) | internal | R2.3b, R8.1 (guard) |
| `hookrelay.metrics.sampler.enabled` | `HOOKRELAY_METRICS_SAMPLER_ENABLED` (relaxed) | `true` | = | = | = | = | = | internal | R6.1 |
| `hookrelay.metrics.sampler.interval` | `HOOKRELAY_METRICS_SAMPLER_INTERVAL` (relaxed) | `30s` | = | = | = | = | = | internal | R6.1 |

### Schema migrations

| Key | Environment variable | Default | Local | Internal test | Private beta | Paid production | Business-critical | Sensitivity | Owner |
|---|---|---|---|---|---|---|---|---|---|
| `spring.flyway.enabled` | `SPRING_FLYWAY_ENABLED` | `true` | = | = | `true` (CFG-04) | `true` (CFG-04) | `true` (CFG-04) | internal | pre-remediation; R8.1 (guard) |
| `spring.flyway.clean-disabled` | `SPRING_FLYWAY_CLEANDISABLED` | `true` | = | = | `true` (CFG-04) | `true` (CFG-04) | `true` (CFG-04) | internal | pre-remediation; R8.1 (guard) |

### Operator switches

| Key | Environment variable | Default | Local | Internal test | Private beta | Paid production | Business-critical | Sensitivity | Owner |
|---|---|---|---|---|---|---|---|---|---|
| `hookrelay.fanout.enabled` | `FANOUT_ENABLED` | `false`; no default under `prod` | `false` unless set in `.env` | per test class | required, `true` or `false` (CFG-10; `false` is logged) | required (CFG-10) | required (CFG-10) | internal | pre-remediation; R5.5, R8.1 |
| `hookrelay.fanout.rollout-reviewed` | `FANOUT_ROLLOUT_REVIEWED` | `false` | = | per test class | `true` where fan-out is enabled (FanoutProperties) | as beta | as beta | internal | pre-remediation |
| `hookrelay.fanout.accept-events-from` | `FANOUT_ACCEPT_EVENTS_FROM` | empty | empty unless fan-out is enabled | `2000-01-01T00:00:00Z` | the UTC instant of the fan-out rollout, where fan-out is enabled | as beta | as beta | internal | pre-remediation |
| `hookrelay.delivery.dispatcher.enabled` | `DELIVERY_DISPATCHER_ENABLED` | `false`; no default under `prod` | `false` unless set in `.env` | per test class | required, `true` or `false` (CFG-10; `false` is logged) | required (CFG-10) | required (CFG-10) | internal | R1.1, R8.1 |
| `hookrelay.retention.enabled` | `RETENTION_ENABLED` | `false` | `true` (Compose default) | per test class | `false` until backups exist (R8.5), then `true` on one or more instances | `true` after R8.5 | `true` after R8.5 | internal | R5.2 |
| `hookrelay.outbox.enabled` | `HOOKRELAY_OUTBOX_ENABLED` (relaxed) | `true` | = | `false` unless a test class enables it | `true` (CFG-03) | `true` (CFG-03) | `true` (CFG-03) | internal | pre-remediation; R8.1 (guard) |
| `hookrelay.outbox.scheduling-enabled` | `HOOKRELAY_OUTBOX_SCHEDULINGENABLED` (relaxed) | `true` (test-only switch) | = | `false` where a test invokes the publisher directly | `true` (CFG-03; the hygiene check refuses `false`) | `true` (CFG-03) | `true` (CFG-03) | internal | pre-remediation; R8.1 (guard) |
| `hookrelay.signing.reencrypt-on-startup` | `SIGNING_REENCRYPT_ON_STARTUP` | `false` | = | per test class | `true` in `deploy/.env.prod` for one deployment after a key rotation, then `false` (runbook step 3; ADR-010) | as beta, on one instance | as paid production | internal | R2.3, R8.4 (Compose pass-through) |
| `hookrelay.signing.verify-on-startup` | `SIGNING_VERIFY_ON_STARTUP` | `false` | = | per test class | `true` in `deploy/.env.prod` for a one-shot verification after a rotation or restore | = (runbooks) | = (runbooks) | internal | PR #26, R8.4 (Compose pass-through) |

### Console API

The console API (`/v1/console/**`) is the dashboard backend-for-frontend's interface to HookRelay:
Spring Security's OAuth 2.0 resource server validates Keycloak access tokens there (step A.2 of
[AUTH_PLAN.md](AUTH_PLAN.md), ADR-029). It is internal: Caddy answers 404 for `/v1/console/*` on the
public API host. With `hookrelay.console.enabled=false` no console bean exists and console paths
behave like any unknown path. The binding refuses unknown keys under `hookrelay.console`, and an
invalid value stops start-up with a message that names the property. Durations use Spring Boot's
syntax (`500ms`, `30s`, `5m`, `1h`).

| Key | Environment variable | Default | Local | Internal test | Private beta | Paid production | Business-critical | Sensitivity | Owner |
|---|---|---|---|---|---|---|---|---|---|
| `hookrelay.console.enabled` | `HOOKRELAY_CONSOLE_ENABLED` | `false`; no default under `prod` | `true` (Compose default) | per test class | required, `true` or `false` (CFG-10); `false` until the dashboard is deployed | required (CFG-10) | required (CFG-10) | internal | A.2 |
| `hookrelay.console.oidc.issuer` | `HOOKRELAY_OIDC_ISSUER` | empty; required when the console is enabled | `http://localhost:8180/realms/hookrelay` (Compose) | the test provider's issuer | `https://<HOOKRELAY_AUTH_HOST>/realms/hookrelay`, set by `deploy/compose.prod.yml` (CFG-14) | = (CFG-14) | = (CFG-14) | internal | A.2 |
| `hookrelay.console.oidc.jwks-uri` | `HOOKRELAY_OIDC_JWKS_URI` | empty; required when the console is enabled | `http://keycloak:8080/realms/hookrelay/protocol/openid-connect/certs` (Compose) | the test provider's `/jwks` | `http://keycloak-edge:8080/realms/hookrelay/protocol/openid-connect/certs`, set by `deploy/compose.prod.yml` (CFG-14; plain HTTP on the internal network, decision D-A18; `keycloak-edge` is Keycloak's alias on `edge` only, because the service name resolves to its `data` address, which the host firewall drops for the backend) | `https://` or a dotless internal host (CFG-14) | = | internal | A.2 |
| `hookrelay.console.oidc.audience` | `HOOKRELAY_OIDC_AUDIENCE` | `hookrelay-api` | = | = | = (CFG-14: not blank) | = | = | internal | A.2 |
| `hookrelay.console.oidc.authorized-party` | `HOOKRELAY_OIDC_AUTHORIZED_PARTY` | `hookrelay-dashboard` | = | = | = (CFG-14: not blank) | = | = | internal | A.2 |
| `hookrelay.console.oidc.clock-skew` | `HOOKRELAY_CONSOLE_OIDC_CLOCKSKEW` (relaxed) | `30s`; `0s` to `2m` | = | = | = | = | = | internal | A.2 |
| `hookrelay.console.oidc.jwks-connect-timeout` | `HOOKRELAY_CONSOLE_OIDC_JWKSCONNECTTIMEOUT` (relaxed) | `2s`; `100ms` to `10s`; also the userinfo tie-break request's | = | = | = | = | = | internal | A.2 |
| `hookrelay.console.oidc.jwks-read-timeout` | `HOOKRELAY_CONSOLE_OIDC_JWKSREADTIMEOUT` (relaxed) | `2s`; `100ms` to `10s`; also the userinfo tie-break request's | = | = | = | = | = | internal | A.2 |
| `hookrelay.console.oidc.jwks-cache-ttl` | `HOOKRELAY_CONSOLE_OIDC_JWKSCACHETTL` (relaxed) | `5m` (PROPOSED); `1s` to `1h`, greater than `jwks-min-refetch-interval` | = | `2s` in the outage test | at least `1m` (CFG-14) | = | = | internal | A.2 |
| `hookrelay.console.oidc.jwks-min-refetch-interval` | `HOOKRELAY_CONSOLE_OIDC_JWKSMINREFETCHINTERVAL` (relaxed) | `30s` (PROPOSED); `500ms` to `5m`; at most two JWKS fetches per interval | = | `1s` in the outage test | at least `5s` (CFG-14) | = | = | internal | A.2 |
| `hookrelay.console.oidc.jwks-outage-tolerance` | `HOOKRELAY_CONSOLE_OIDC_JWKSOUTAGETOLERANCE` (relaxed) | `1h` (PROPOSED); `1m` to `6h`; always on | = | `1m` in the outage test | = | = | = | internal | A.2 |
| `hookrelay.console.oidc.jwks-unknown-kid-wait` | `HOOKRELAY_CONSOLE_OIDC_JWKSUNKNOWNKIDWAIT` (relaxed) | `100ms`; `0ms` to `1s`; how long a token whose `kid` the cached key set lacks waits for the one shared refetch, which runs off the request thread; beyond it the request is the console 401 and the refetch carries on, so a rotated key validates on a retry; `0ms` never waits (finding R9.1-D3) | = | = | = | = | = | internal | A.2 |
| `hookrelay.console.organizations.max-owned-per-user` | `HOOKRELAY_CONSOLE_ORGANIZATIONS_MAXOWNEDPERUSER` (relaxed) | `5` (APPROVED 2026-12-05); `1` to `100`; active organizations a user may own; one more `POST /v1/console/organizations` answers 409 `organization-limit-reached` | = | = | = | = | = | internal | A.3 |
| `hookrelay.console.memberships.max-per-user` | `HOOKRELAY_CONSOLE_MEMBERSHIPS_MAXPERUSER` (relaxed) | `100` (APPROVED 2026-12-05); `1` to `100` (the length of the unpaged organization lists, `ConsoleMembershipQuery.MAX_LISTED`, so they always hold every membership); memberships of active organizations a user may hold; creating one more organization answers 409 `organization-limit-reached` with the detail `Membership limit reached` (A.4 applies it to accepted invitations); `GET /v1/console/me` and `GET /v1/console/organizations` list them all by organization name | = | `6` in `OrganizationConsoleHttpIntegrationTest`, `3` in `InvitationConsoleHttpIntegrationTest` | = | = | = | internal | A.3 |
| `hookrelay.console.invitations.ttl` | `HOOKRELAY_CONSOLE_INVITATIONS_TTL` (relaxed) | `7d` (APPROVED 2026-12-05); `1h` to `30d`; how long an invitation link can be accepted after its creation, by the database clock | = | = | = | = | = | internal | A.4 |
| `hookrelay.console.invitations.max-pending-per-organization` | `HOOKRELAY_CONSOLE_INVITATIONS_MAXPENDINGPERORGANIZATION` (relaxed) | `50` (APPROVED 2026-12-05); `1` to `1000`; pending (open, unexpired) invitations one organization may hold; one more answers 409 `about:blank` "Too many pending invitations" (an authorized replacement of an open invitation of the same address does not count twice) | = | = | = | = | = | internal | A.4 |
| `hookrelay.console.projects.max-per-organization` | `HOOKRELAY_CONSOLE_PROJECTS_MAXPERORGANIZATION` (relaxed) | `20` (APPROVED 2026-12-05); `1` to `1000`; projects one organization may hold; one more `POST /v1/console/organizations/{organizationId}/projects` answers 409 `about:blank` "Project limit reached"; the console lists at most this many projects of an organization; Phase B replaces it with the plan's limit | = | `3` in `ProjectConsoleHttpIntegrationTest` | = | = | = | internal | A.5 |
| `hookrelay.console.api-keys.max-active-per-project` | `HOOKRELAY_CONSOLE_APIKEYS_MAXACTIVEPERPROJECT` (relaxed) | `20` (APPROVED 2026-12-05); `1` to `1000`; unrevoked API keys one project may hold when a key is created through the console (keys inserted with SQL count too); one more `POST /v1/console/projects/{projectId}/api-keys` answers 409 `urn:hookrelay:problem:api-key-limit-reached` | = | = | = | = | = | internal | A.5 |
| `hookrelay.console.keycloak-admin.base-url` | `HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL` | empty: the admin client is not configured; an absolute `http://` or `https://` URI, stored without a trailing slash | unset | the test stub's loopback URI | `http://keycloak-edge:8080`, set by `deploy/compose.prod.yml` (CFG-16; plain HTTP on the internal `edge` network by the edge-only alias, decision D-A18) | `https://` or a dotless internal host (CFG-16) | = | internal | A.7 |
| `hookrelay.console.keycloak-admin.realm` | `HOOKRELAY_CONSOLE_KEYCLOAKADMIN_REALM` (relaxed) | `hookrelay`; letters, digits, `.`, `_`, `-` | = | = | = | = | = | internal | A.7 |
| `hookrelay.console.keycloak-admin.client-id` | `HOOKRELAY_CONSOLE_KEYCLOAKADMIN_CLIENTID` (relaxed) | `hookrelay-backend-admin` (the service account with only `manage-users` and `view-users`, step A.1); letters, digits, `.`, `_`, `-` | = | = | = | = | = | internal | A.7 |
| `hookrelay.console.offboarding.retry-interval` | `HOOKRELAY_CONSOLE_OFFBOARDING_RETRYINTERVAL` (relaxed) | `5m`; `1m` to `1h`; the delay between two runs of `UserOffboardingJob` (the first run one interval after start-up), which completes account deletions left `DELETION_PENDING` | = | `1h` (`application-test.yml`: tests run the job directly) | = | = | = | internal | A.7 |
| `hookrelay.console.rate-limit.requests` | `CONSOLE_REQUESTS_PER_WINDOW` | `600` (APPROVED 2026-12-05); `1` to `100000`; console requests one user may make per window, each charged once after the token is validated and the user resolved, before the permission check; one more answers 429 `urn:hookrelay:problem:console-rate-limited` with `Retry-After`; counted in `console_request_limits` across instances; console requests are never charged by `hookrelay.rate-limit.*` | = | `3` in `ConsoleRateLimitHttpIntegrationTest`, `2` in `ConsoleContextLeakHttpIntegrationTest` | = | = | = | internal | A.8 |
| `hookrelay.console.rate-limit.window-seconds` | `CONSOLE_REQUEST_WINDOW_SECONDS` | `60` (APPROVED 2026-12-05); `1` to `3600`; the length of a user's fixed request window, by the database clock | = | `3600` in `ConsoleRateLimitHttpIntegrationTest` | = | = | = | internal | A.8 |
| `hookrelay.console.rate-limit.actions.organization-create.limit` / `hookrelay.console.rate-limit.actions.organization-create.window` | none (see below) | `5` per `24h` (APPROVED 2026-12-05); per user; `POST /v1/console/organizations`; beyond it, 429 `console-rate-limited` with `Retry-After` | = | = | = | = | = | internal | A.8 |
| `hookrelay.console.rate-limit.actions.invitation-create.limit` / `hookrelay.console.rate-limit.actions.invitation-create.window` | none (see below) | `30` per `1h` (APPROVED 2026-12-05); per organization; `POST .../invitations`; beyond it, 429 `console-rate-limited` with `Retry-After` | = | = | = | = | = | internal | A.8 |
| `hookrelay.console.rate-limit.actions.invitation-email-user.limit` / `hookrelay.console.rate-limit.actions.invitation-email-user.window` | none (see below) | `50` per `24h` (APPROVED 2026-12-12 with Q-E06, `docs/EMAIL_PLAN.md` Section 15); per inviting user, across organizations; `POST .../invitations`, charged when the creation commits, right after `invitation-create`, because each creation queues an invitation email; beyond it, 429 `console-rate-limited` with `Retry-After` | = | = | = | = | = | internal | E3 |
| `hookrelay.console.rate-limit.actions.invitation-accept.limit` / `hookrelay.console.rate-limit.actions.invitation-accept.window` | none (see below) | `20` per `1h` (APPROVED 2026-12-05); per user; `POST /v1/console/invitations/accept`, charged on every attempt before it runs, also one with an invalid token; beyond it, 429 `console-rate-limited` with `Retry-After` | = | = | = | = | = | internal | A.8 |
| `hookrelay.console.rate-limit.actions.api-key-create.limit` / `hookrelay.console.rate-limit.actions.api-key-create.window` | none (see below) | `30` per `1h` (APPROVED 2026-12-05); per project; `POST .../api-keys`; beyond it, 429 `console-rate-limited` with `Retry-After` | = | = | = | = | = | internal | A.8 |
| `hookrelay.console.rate-limit.actions.endpoint-secret-rotate.limit` / `hookrelay.console.rate-limit.actions.endpoint-secret-rotate.window` | none (see below) | `30` per `1h` (APPROVED 2026-12-05); per project; console rotations only (`POST .../endpoints/{endpointId}/rotate-secret` under `/v1/console`), machine rotations are not charged; beyond it, 429 `console-rate-limited` with `Retry-After` | = | = | = | = | = | internal | A.8 |
| `hookrelay.console.rate-limit.actions.account-delete.limit` / `hookrelay.console.rate-limit.actions.account-delete.window` | none (see below) | `3` per `24h` (APPROVED 2026-12-05); per user; `DELETE /v1/console/me`, charged on every attempt before Keycloak is asked, also one refused with 409 (sole owner); beyond it, 429 `console-rate-limited` with `Retry-After` | = | = | = | = | = | internal | A.8 |
| `hookrelay.console.rate-limit.actions.organization-deactivate.limit` / `hookrelay.console.rate-limit.actions.organization-deactivate.window` | none (see below) | `3` per `24h` (APPROVED 2026-12-05); per organization; `POST .../deactivate`; beyond it, 429 `console-rate-limited` with `Retry-After` | = | = | = | = | = | internal | A.8 |
| `hookrelay.console.rate-limit.actions.checkout-start.limit` / `hookrelay.console.rate-limit.actions.checkout-start.window` | none (see below) | `10` per `1h` (APPROVED 2026-12-05); per organization; charged on attempt by billing step B.5 (`docs/BILLING_PLAN.md`); no Phase A route charges it; beyond it, 429 `console-rate-limited` with `Retry-After` | = | = | = | = | = | internal | A.8 |
| `hookrelay.console.dashboard-base-url` | `HOOKRELAY_DASHBOARD_BASE_URL` | `http://localhost:3001` (the local dashboard port; Grafana holds `127.0.0.1:3000`); an absolute `http://` or `https://` URI without user information, query or fragment, stored without a trailing slash; invitation links are `<base>/invitations/accept#token=…` | = | `https://app.example.com` in `InvitationConsoleHttpIntegrationTest` | `https://<HOOKRELAY_DASHBOARD_HOST>`, set by `deploy/compose.prod.yml` (CFG-15) | = (CFG-15) | = (CFG-15) | internal | A.4 |

Console action quotas (step A.8 of [AUTH_PLAN.md](AUTH_PLAN.md), ADR-030 amendment): `limit` is `1`
to `1000000`, `window` whole seconds from `1s` to `31d`, and an unset value takes the action's
default. A quota is counted per authenticated subject in `console_action_limits`, across
instances. `invitation-accept`, `account-delete` and `checkout-start` are charged on attempt, in
their own statement before the operation's transaction (for `account-delete`, also before the
Keycloak lookup); every other action is charged inside the operation's
transaction and counts only when it commits. An unknown action key, an unknown setting under an
action, or a non-positive or out-of-range value fails start-up. The keys have no environment
variable, because an environment variable cannot carry the dash of a map key; override them in an
`application-<profile>.yml` or through `SPRING_APPLICATION_JSON`.

### Transactional email

The backend sends invitations, invitation reminders and security notifications through a durable
email outbox in PostgreSQL and Resend's HTTPS API ([EMAIL_PLAN.md](EMAIL_PLAN.md), decision D-E07).
`NotificationEmailProperties` binds `hookrelay.notification.email.*` in every context, also when
email is disabled; the binding refuses unknown keys, every value outside its range stops start-up
with a message that names the property, and the startup rules of the plan's Section 7.2 tie the
worker, retry and Resend timeouts together (`worker.lease` at least `worker.batch-size` x
(`resend.total-timeout` + `worker.min-send-interval`) + 10 s; `worker.tick-budget` plus that batch
time at most 110 s; `retry.max-attempts` above the 29 counted failures the default backoff fits
into `retry.max-age`). The values approved on 2026-12-12 (Q-E06 and requirement R2) are marked;
the others are the plan's proposed defaults. Durations use Spring Boot's syntax.

| Key | Environment variable | Default | Local | Internal test | Private beta | Paid production | Business-critical | Sensitivity | Owner |
|---|---|---|---|---|---|---|---|---|---|
| `hookrelay.notification.email.enabled` | `HOOKRELAY_EMAIL_ENABLED` | `false` | `true` (`application-local.yml`, capture provider) | `false`; tests enable it per class | required, no default (CFG-18); `false` while the console is disabled (D-E28) | `true` | `true` | internal | EMAIL E2 |
| `hookrelay.notification.email.provider` | `HOOKRELAY_NOTIFICATION_EMAIL_PROVIDER` (relaxed) | `resend` | `capture` | `resend` against the test fake | `resend` only (CFG-19) | = | = | internal | EMAIL E2 |
| `hookrelay.notification.email.from-address` | `HOOKRELAY_EMAIL_FROM_ADDRESS` | empty | `notifications@notify.example.com` | a placeholder | required when enabled (CFG-20): the sender on the verified sending domain, for example `notifications@notify.example.com`; `deploy.sh` requires the environment's domain, `notify.beta.<domain>` or `notify.staging.<domain>` (D-E59) | `notify.<domain>`, never a beta or staging one (`deploy.sh`) | = | internal | EMAIL E2 |
| `hookrelay.notification.email.from-name` | `HOOKRELAY_EMAIL_FROM_NAME` | `HookRelay` | = | = | = | = | = | public | EMAIL E2 |
| `hookrelay.notification.email.reply-to` | `HOOKRELAY_EMAIL_REPLY_TO` | empty (replies reach the unread sender; the mails say so) | = | = | a monitored support mailbox (recommended) | = | = | internal | EMAIL E2 |
| `hookrelay.notification.email.product-name` | `HOOKRELAY_NOTIFICATION_EMAIL_PRODUCTNAME` (relaxed) | `HookRelay` (1 to 40 displayable characters; the only brand string of the templates) | = | = | = | = | = | public | EMAIL E2 |
| `hookrelay.notification.email.environment-tag` | `HOOKRELAY_ENVIRONMENT` | `local` (1 to 32 of `[A-Za-z0-9_-]`): the provider tag and the footer of non-production mails | = | = | `beta` | `production` | `production` | public | EMAIL E2 |
| `hookrelay.notification.email.worker.instance-id` | `HOOKRELAY_NOTIFICATION_EMAIL_WORKER_INSTANCEID` (relaxed) | blank: `<hostname>-<pid>` | = | = | = | a stable name per instance | = | internal | EMAIL E5 |
| `hookrelay.notification.email.worker.poll-interval` | relaxed | `5s` (1 s to 1 min) | = | `1s` in the end-to-end stacks | = | = | = | internal | EMAIL E5 |
| `hookrelay.notification.email.worker.batch-size` | relaxed | `3` (1 to 20) | = | = | = | = | = | internal | EMAIL E5 |
| `hookrelay.notification.email.worker.max-batches-per-tick` | relaxed | `4` (1 to 20) | = | = | = | = | = | internal | EMAIL E5 |
| `hookrelay.notification.email.worker.tick-budget` | relaxed | `60s` (1 s to 100 s) | = | = | = | = | = | internal | EMAIL E5 |
| `hookrelay.notification.email.worker.lease` | relaxed | `120s` (30 s to 10 min) | = | = | = | = | = | internal | EMAIL E5 |
| `hookrelay.notification.email.worker.min-send-interval` | relaxed | `1s` (0 to 10 s): at most one request a second per instance, 3 of the shared team's 10 requests a second for three environments (D-E61) | = | = | = | = | = | internal | EMAIL E5 |
| `hookrelay.notification.email.worker.scheduling-enabled` | relaxed | `true` (test-only switch) | = | `false` where a test ticks the loop itself | `true` (CFG-20 with email enabled; the hygiene check refuses `false`) | = | = | internal | EMAIL E5 |
| `hookrelay.notification.email.retry.max-age` | relaxed | `23h` (1 h to 23 h; approved): from first due to the fixed deadline, inside Resend's 24-hour idempotency window | = | = | = | = | = | internal | EMAIL E5 |
| `hookrelay.notification.email.retry.max-attempts` | relaxed | `40` (1 to 100; approved): safety stop on counted failures (errors, timeouts, unexpected failures, crashed attempts; rate limits are bounded by `max-age` only, D-E66) | = | = | = | = | = | internal | EMAIL E5 |
| `hookrelay.notification.email.retry.base` | relaxed | `30s` (1 s to 10 min) | = | = | = | = | = | internal | EMAIL E5 |
| `hookrelay.notification.email.retry.cap` | relaxed | `1h` (base to 6 h) | = | = | = | = | = | internal | EMAIL E5 |
| `hookrelay.notification.email.retry.max-retry-after` | relaxed | `1h` (0 to 6 h) | = | = | = | = | = | internal | EMAIL E5 |
| `hookrelay.notification.email.holds.auth-pause` | relaxed | `5m` (1 min to 1 h; approved), doubling per repeat | = | = | = | = | = | internal | EMAIL E5 |
| `hookrelay.notification.email.holds.auth-pause-max` | relaxed | `30m` (auth-pause to 6 h; approved) | = | = | = | = | = | internal | EMAIL E5 |
| `hookrelay.notification.email.holds.quota-recheck` | relaxed | `1h` (1 min to 6 h) | = | = | = | = | = | internal | EMAIL E5 |
| `hookrelay.notification.email.budget.daily-limit` | `HOOKRELAY_EMAIL_BUDGET_DAILY` | `20` (0 = off, up to 1,000,000): emails per UTC calendar day; the default is a third of the backends' 60 on the shared team (R2, D-E60), the beta sets 40 | = | = | this environment's share of the Resend team quota ([EMAIL_PLAN.md](EMAIL_PLAN.md) Section 7.5) | the plan's share; `0` on a plan without a daily quota | = | internal | EMAIL E5 |
| `hookrelay.notification.email.budget.monthly-limit` | `HOOKRELAY_EMAIL_BUDGET_MONTHLY` | `500` (0 = off, up to 100,000,000): emails per rolling 31 days (D-E45), which bounds any provider calendar month or billing cycle; a third of the backends' 1,500 (D-E60), the beta sets 1000 | = | = | the environment's monthly share, greater than 0 while email is enabled (`deploy.sh` and guard rule CFG-22 refuse 0: every Resend plan has a monthly quota, review M2) | the plan's share, greater than 0 | = | internal | EMAIL E5 |
| `hookrelay.notification.email.invitations.reminder-after` | relaxed | `72h` (1 h to 29 d, `0` disables; approved) | = | = | = | = | = | internal | EMAIL E3 |
| `hookrelay.notification.email.invitations.reminder-min-remaining` | relaxed | `24h` (1 h to 7 d; approved) | = | = | = | = | = | internal | EMAIL E3 |
| `hookrelay.notification.email.limits.recipients-per-event` | relaxed | `25` (1 to 100; approved) | = | = | = | = | = | internal | EMAIL E4 |
| `hookrelay.notification.email.limits.invitation-emails-per-organization-address` | relaxed | `3` (1 to 100; approved) per `recipient-window` | = | = | = | = | = | internal | EMAIL E3 |
| `hookrelay.notification.email.limits.invitation-emails-per-address` | relaxed | `10` (the per-organization value to 1000; approved) per `recipient-window` | = | = | = | = | = | internal | EMAIL E3 |
| `hookrelay.notification.email.limits.recipient-window` | relaxed | `24h` (1 h to 7 d; approved) | = | = | = | = | = | internal | EMAIL E3 |
| `hookrelay.notification.email.limits.security-emails-per-organization` | relaxed | `100` (1 to 10,000; approved) per `security-window`, signing-secret rotations excluded | = | = | = | = | = | internal | EMAIL E4 |
| `hookrelay.notification.email.limits.security-window` | relaxed | `1h` (1 min to 24 h; approved) | = | = | = | = | = | internal | EMAIL E4 |
| `hookrelay.notification.email.limits.rotation-emails-per-organization` | relaxed | `20` (1 to 10,000; D-E69 as amended, confirmed 2026-12-13) per recipient per `security-window`: the signing-secret rotation emails one person may get from one organization, however large the group; the 100 of `security-emails-per-organization` cover the other security kinds | = | = | = | = | = | internal | EMAIL review fix |
| `hookrelay.notification.email.capture.directory` | `HOOKRELAY_EMAIL_CAPTURE_DIR` (local profile) | unset | `${java.io.tmpdir}/hookrelay-email-capture` | a temporary directory per test | refused (CFG-19) | refused | refused | local only (the files hold invitation links) | EMAIL E2 |
| `hookrelay.notification.email.capture.max-files` | relaxed | `200` (1 to 10,000; the oldest messages are deleted beyond it) | = | = | unused | unused | unused | internal | EMAIL E2 |
| `hookrelay.notification.email.resend.base-url` | relaxed | `https://api.resend.com` | = | the loopback test fake | exactly the default (CFG-20); no trust-store or proxy setting exists | = | = | internal | EMAIL E1, E2 |
| `hookrelay.notification.email.resend.api-key` | none: file only | unset | unused (capture) | synthetic keys in tests | required when enabled (CFG-20); file secret `/run/secrets/hookrelay.notification.email.resend.api-key` from the store name `resend-api-key` (`deploy/compose.email.yml`), never a variable | as beta, a separate key per environment | = | secret (file) | EMAIL E2 |
| `hookrelay.notification.email.resend.connect-timeout` | relaxed | `3s` (100 ms to 10 s) | = | shorter in failure tests | = | = | = | internal | EMAIL E1 |
| `hookrelay.notification.email.resend.response-timeout` | relaxed | `10s` (1 s to 30 s) | = | shorter in failure tests | = | = | = | internal | EMAIL E1 |
| `hookrelay.notification.email.resend.total-timeout` | relaxed | `15s` (response-timeout to 60 s) | = | shorter in failure tests | = | = | = | internal | EMAIL E1 |
| `hookrelay.notification.email.resend.max-response-bytes` | relaxed | `65536` (1 KiB to 1 MiB) | = | = | = | = | = | internal | EMAIL E1 |
| `hookrelay.notification.email.resend.max-connections` | relaxed | `4` (1 to 16) | = | = | = | = | = | internal | EMAIL E1 |

"relaxed" means Spring Boot's relaxed environment variable name (for example
`HOOKRELAY_NOTIFICATION_EMAIL_RETRY_MAXAGE`); the API key has no such form in a deployment
(`scripts/verify-compose-prod.py` refuses a variable that would bind it).

#### Local email capture

The `local` profile enables email with the capture provider, so nothing reaches a mail provider:
each message becomes `<message-id>.txt` and `<message-id>.html` (owner-only, at most 64 KiB, at
most `capture.max-files` of them) in the capture directory, and the log line names the message ID
only. Under `./gradlew bootRun` the directory is `hookrelay-email-capture` in the JVM's temporary
directory. In the local `docker-compose.yml` it is `/tmp/hookrelay-email-capture` inside the backend
container (the container's filesystem is writable; nothing is mounted). Follow an invitation link
with the newest plain-text part:

```bash
docker compose exec backend sh -c 'cat "$(ls -t /tmp/hookrelay-email-capture/*.txt | head -n 1)"'
```

The files hold invitation links, which are secrets; they disappear with the container. Set
`HOOKRELAY_EMAIL_ENABLED=false` to record queued messages as cancelled instead.

### Tuning: fan-out, outbox and broker

| Key | Environment variable | Default | Local | Internal test | Private beta | Paid production | Business-critical | Sensitivity | Owner |
|---|---|---|---|---|---|---|---|---|---|
| `hookrelay.fanout.concurrency` | `FANOUT_CONCURRENCY` | `2` | = | = | = | =, re-measured | =, re-measured | internal | pre-remediation; R3.4 |
| `hookrelay.fanout.prefetch` | `FANOUT_PREFETCH` | `10` | = | = | = | = | = | internal | pre-remediation |
| `hookrelay.fanout.contention-max-redeliveries` | `HOOKRELAY_FANOUT_CONTENTIONMAXREDELIVERIES` (relaxed) | `10` | = | = | = | = | = | internal | R5.5 |
| `hookrelay.outbox.poll-interval` | `HOOKRELAY_OUTBOX_POLLINTERVAL` (relaxed) | `1000` (ms) | = | = | = | = | = | internal | pre-remediation; R5.1a |
| `hookrelay.outbox.batch-size` | `HOOKRELAY_OUTBOX_BATCHSIZE` (relaxed) | `25` | = | = | = | = | = | internal | R5.1a |
| `hookrelay.outbox.max-batches-per-poll` | `HOOKRELAY_OUTBOX_MAXBATCHESPERPOLL` (relaxed) | `20` | = | = | = | = | = | internal | R5.1a |
| `hookrelay.outbox.max-immediate-polls` | `HOOKRELAY_OUTBOX_MAXIMMEDIATEPOLLS` (relaxed) | `4` | = | = | = | = | = | internal | R5.4b |
| `hookrelay.outbox.lease-seconds` | `HOOKRELAY_OUTBOX_LEASESECONDS` (relaxed) | `30` | = | = | = | = | = | internal | pre-remediation; R5.1a |
| `hookrelay.outbox.confirm-timeout-seconds` | `HOOKRELAY_OUTBOX_CONFIRMTIMEOUTSECONDS` (relaxed) | `5` | = | = | = | = | = | internal | pre-remediation; R5.1a |
| `hookrelay.outbox.max-publish-backoff-seconds` | `HOOKRELAY_OUTBOX_MAXPUBLISHBACKOFFSECONDS` (relaxed) | `60` | = | = | = | = | = | internal | pre-remediation; R5.1a |
| `hookrelay.outbox.metrics-sample-interval` | `HOOKRELAY_OUTBOX_METRICSSAMPLEINTERVAL` (relaxed) | `10s` (samples `hookrelay.outbox.backlog` and `hookrelay.outbox.oldest_unpublished_age_seconds`) | = | = | = | = | = | internal | R5.1a |
| `hookrelay.rabbitmq.exchange` | `HOOKRELAY_RABBITMQ_EXCHANGE` (relaxed) | `hookrelay.events` | = | = | = | = | = | internal | pre-remediation |
| `hookrelay.rabbitmq.routing-key` | `HOOKRELAY_RABBITMQ_ROUTINGKEY` (relaxed) | `events.ingested` | = | = | = | = | = | internal | pre-remediation |
| `hookrelay.rabbitmq.queue` | `HOOKRELAY_RABBITMQ_QUEUE` (relaxed) | `hookrelay.events.ingested.v1` | = | = | = | = | = | internal | pre-remediation; ADR-021 |
| `hookrelay.rabbitmq.dead-letter-exchange` | `HOOKRELAY_RABBITMQ_DEADLETTEREXCHANGE` (relaxed) | `hookrelay.events.dlx` | = | = | = | = | = | internal | pre-remediation |
| `hookrelay.rabbitmq.dead-letter-queue` | `HOOKRELAY_RABBITMQ_DEADLETTERQUEUE` (relaxed) | `hookrelay.events.ingested.dlq` | = | = | = | = | = | internal | pre-remediation; R5.2 |
| `hookrelay.rabbitmq.dead-letter-routing-key` | `HOOKRELAY_RABBITMQ_DEADLETTERROUTINGKEY` (relaxed) | `events.ingested.dlq` | = | = | = | = | = | internal | pre-remediation |

### Tuning: dispatcher, retry and transport

| Key | Environment variable | Default | Local | Internal test | Private beta | Paid production | Business-critical | Sensitivity | Owner |
|---|---|---|---|---|---|---|---|---|---|
| `hookrelay.delivery.dispatcher.instance-id` | `HOOKRELAY_DELIVERY_DISPATCHER_INSTANCEID` (relaxed) | empty: `<hostname>-<pid>` | = | = | a stable, unique name per instance | = | = | internal | R3.1 |
| `hookrelay.delivery.dispatcher.polling-interval` | `HOOKRELAY_DELIVERY_DISPATCHER_POLLINGINTERVAL` (relaxed) | `250ms` | = | = | = | = | = | internal | R3.1 |
| `hookrelay.delivery.dispatcher.min-claim-interval` | `HOOKRELAY_DELIVERY_DISPATCHER_MINCLAIMINTERVAL` (relaxed) | not set: `25ms`, or `polling-interval` when shorter | = | = | = | = | = | internal | R5.4b |
| `hookrelay.delivery.dispatcher.max-concurrent-claims` | `HOOKRELAY_DELIVERY_DISPATCHER_MAXCONCURRENTCLAIMS` (relaxed) | `16` | = | = | = | =, re-measured | =, re-measured | internal | R3.1 |
| `hookrelay.delivery.dispatcher.lease-duration` | `HOOKRELAY_DELIVERY_DISPATCHER_LEASEDURATION` (relaxed) | `60s` (counted by `hookrelay.delivery.lease_budget_exhausted` when too short) | = | = | = | = | = | internal | R3.1, R3.3 |
| `hookrelay.delivery.dispatcher.recovery-interval` | `HOOKRELAY_DELIVERY_DISPATCHER_RECOVERYINTERVAL` (relaxed) | `5s` | = | = | = | = | = | internal | R3.3 |
| `hookrelay.delivery.dispatcher.housekeeping-batch-size` | `HOOKRELAY_DELIVERY_DISPATCHER_HOUSEKEEPINGBATCHSIZE` (relaxed) | `500` | = | = | = | = | = | internal | R3.3 |
| `hookrelay.delivery.dispatcher.max-batches-per-tick` | `HOOKRELAY_DELIVERY_DISPATCHER_MAXBATCHESPERTICK` (relaxed) | `20` | = | = | = | = | = | internal | R3.3 |
| `hookrelay.delivery.dispatcher.max-concurrent-per-project` | `HOOKRELAY_DELIVERY_DISPATCHER_MAXCONCURRENTPERPROJECT` (relaxed) | `4` | = | = | = | = | = | internal | R3.2 |
| `hookrelay.delivery.dispatcher.rate-per-project-per-second` | `HOOKRELAY_DELIVERY_DISPATCHER_RATEPERPROJECTPERSECOND` (relaxed) | `20` | = | = | = | = | = | internal | R3.2 |
| `hookrelay.delivery.retry.schedule` | `HOOKRELAY_DELIVERY_RETRY_SCHEDULE` (relaxed) | `10s,1m,5m,30m,2h,5h,10h` | = | shortened per test class | = | = | = | internal | R4.1 |
| `hookrelay.delivery.retry.cycle-horizon` | `HOOKRELAY_DELIVERY_RETRY_CYCLEHORIZON` (relaxed) | `24h` | = | = | = | = | = | internal | R4.1 |
| `hookrelay.delivery.retry.max-retry-after` | `HOOKRELAY_DELIVERY_RETRY_MAXRETRYAFTER` (relaxed) | `1h` | = | = | = | = | = | internal | R4.1 |
| `hookrelay.delivery.retry.deadline-margin` | `HOOKRELAY_DELIVERY_RETRY_DEADLINEMARGIN` (relaxed) | `60s` | = | = | = | = | = | internal | R4.1 |
| `hookrelay.delivery.retry.policy-version` | `HOOKRELAY_DELIVERY_RETRY_POLICYVERSION` (relaxed) | `v2` | = | = | = | = | = | internal | R4.1 |
| `hookrelay.delivery.transport.connect-timeout` | `HOOKRELAY_DELIVERY_TRANSPORT_CONNECTTIMEOUT` (relaxed) | `3s` | = | = | = | = | = | internal | R1.2 |
| `hookrelay.delivery.transport.handshake-timeout` | `HOOKRELAY_DELIVERY_TRANSPORT_HANDSHAKETIMEOUT` (relaxed) | `3s` | = | = | = | = | = | internal | R1.2 |
| `hookrelay.delivery.transport.response-timeout` | `HOOKRELAY_DELIVERY_TRANSPORT_RESPONSETIMEOUT` (relaxed) | `5s` | = | = | = | = | = | internal | R1.2 |
| `hookrelay.delivery.transport.total-timeout` | `HOOKRELAY_DELIVERY_TRANSPORT_TOTALTIMEOUT` (relaxed) | `10s` | = | = | = | = | = | internal | R3.1 |
| `hookrelay.delivery.transport.max-response-body-bytes` | `HOOKRELAY_DELIVERY_TRANSPORT_MAXRESPONSEBODYBYTES` (relaxed) | `8192` | = | = | = | = | = | internal | R1.2 |
| `hookrelay.delivery.transport.max-connections` | `HOOKRELAY_DELIVERY_TRANSPORT_MAXCONNECTIONS` (relaxed) | `16` | = | = | = | = | = | internal | R1.2, R3.1 |
| `hookrelay.delivery.transport.max-connections-per-route` | `HOOKRELAY_DELIVERY_TRANSPORT_MAXCONNECTIONSPERROUTE` (relaxed) | not set: `max-connections` | = | = | = | = | = | internal | R3.1 |
| `hookrelay.delivery.transport.ssl-bundle` | `HOOKRELAY_DELIVERY_TRANSPORT_SSLBUNDLE` (relaxed) | not set: the JDK trust store | unset | `webhook-test` (generated test CA) | unset | unset | unset | internal | R1.2 |

### Tuning: retention

| Key | Environment variable | Default | Local | Internal test | Private beta | Paid production | Business-critical | Sensitivity | Owner |
|---|---|---|---|---|---|---|---|---|---|
| `hookrelay.retention.interval` | `HOOKRELAY_RETENTION_INTERVAL` (relaxed) | `10m` | = | = | = | = | = | internal | R5.2 |
| `hookrelay.retention.initial-delay` | `HOOKRELAY_RETENTION_INITIALDELAY` (relaxed) | `2m` | = | = | = | = | = | internal | R5.2 |
| `hookrelay.retention.batch-size` | `HOOKRELAY_RETENTION_BATCHSIZE` (relaxed) | `500` | = | = | = | = | = | internal | R5.2 |
| `hookrelay.retention.max-batches-per-run` | `HOOKRELAY_RETENTION_MAXBATCHESPERRUN` (relaxed) | `100` | = | = | = | = | = | internal | R5.2 |
| `hookrelay.retention.event-retention` | `HOOKRELAY_RETENTION_EVENTRETENTION` (relaxed) | `30d` | = | = | = (the published window; backups must not outlive it, R8.5) | = | = | internal | R5.2 |
| `hookrelay.retention.outbox-published-age` | `HOOKRELAY_RETENTION_OUTBOXPUBLISHEDAGE` (relaxed) | `24h` | = | = | = | = | = | internal | R5.2 |
| `hookrelay.retention.deleted-row-age` | `HOOKRELAY_RETENTION_DELETEDROWAGE` (relaxed) | `30d` | = | = | = | = | = | internal | R5.2 |
| `hookrelay.retention.audit-age` | `HOOKRELAY_RETENTION_AUDITAGE` (relaxed) | `90d` | = | = | = | = | = | internal | R5.2 |
| `hookrelay.retention.fanout-rejection-age` | `HOOKRELAY_RETENTION_FANOUTREJECTIONAGE` (relaxed) | `30d` | = | = | = | = | = | internal | R5.5 |
| `hookrelay.retention.organization-audit-age` | `HOOKRELAY_RETENTION_ORGANIZATIONAUDITAGE` (relaxed) | `400d` (APPROVED 2026-12-05); at least `90d`; rule R8 purges `organization_audit_events` rows older than this | = | = | = | = | = | internal | A.3 |
| `hookrelay.retention.email-message-age` | `HOOKRELAY_RETENTION_EMAILMESSAGEAGE` (relaxed) | `30d` (APPROVED 2026-12-12); at least `7d`; rule R11 purges terminal `email_messages` rows (sent, failed, cancelled) this long after their terminal transition; their content was wiped at that transition, so only delivery metadata ages out; a waiting or sending row is never purged | = | = | = | = | = | internal | EMAIL E5 |

### Local Compose and tooling variables

These variables configure the containers of `docker-compose.yml`, not the application; they are
local-only (see [`.env.example`](../.env.example)).

| Variable | Default | Used by | Sensitivity |
|---|---|---|---|
| `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD` | `hookrelay`, `hookrelay`, `local_only_change_me` | the `postgres` container and the backend's datasource | password secret |
| `RABBITMQ_DEFAULT_USER`, `RABBITMQ_DEFAULT_PASS` | `hookrelay`, `local_only_change_me` | the `rabbitmq` container, the definitions import and the backend | password secret |
| `HOOKRELAY_DEV_API_KEY` | `hr_live_localdev_development_only_change_me` | the `local` profile seed | secret |
| `GRAFANA_ADMIN_USER`, `GRAFANA_ADMIN_PASSWORD` | `admin`, `local_only_change_me` | the observability profile's Grafana | password secret |
| `KEYCLOAK_LOCAL_DB_PASSWORD` | `local_only_change_me` | the local `keycloak` container (`KC_DB_PASSWORD`) and `config/postgres/initdb-local/20-keycloak.sh` (role `keycloak`, step A.1) | password secret |

## Beta deployment variables

[`deploy/.env.prod.example`](../deploy/.env.prod.example) lists the variables of
`deploy/compose.prod.yml` (remediation step R8.3, [`deploy/README.md`](../deploy/README.md)). On the
host they live in `deploy/.env.prod` (root-owned, 0600, git-ignored); `deploy/bin/deploy.sh` refuses
placeholders and unpinned images. None is secret: passwords and keys are files.

| Variable | Used by | Value | Required |
|---|---|---|---|
| `HOOKRELAY_IMAGE` | backend image | release reference by digest (`image-digest.txt`), checked with `scripts/check-image-pins.py --reference` | yes |
| `HOOKRELAY_FRONTEND_IMAGE` | frontend image (the dashboard, step F.3) | release reference by digest (`frontend-image-digest.txt`), equal to `deploy/frontend-image-digest.txt` and checked with `scripts/check-image-pins.py --reference`; its signature and SBOM attestation are verified with `HOOKRELAY_REQUIRE_SIGNATURE=true` | yes |
| `HOOKRELAY_PUBLIC_HOST` | Caddy site address, ACME certificate | the API's public DNS name | yes |
| `ACME_EMAIL` | Caddy ACME account | operations contact address | yes |
| `HOOKRELAY_SECRETS_DIR` | every Compose secret | root-owned 0700 directory of the secret files below, on tmpfs: `/run/hookrelay/secrets` (step R8.4b, ADR-025); `deploy.sh` and `unlock.sh` refuse a directory that is not on tmpfs | yes |
| `HOOKRELAY_PGBACKREST_REPO_PATH` | `postgres` (`deploy/postgres/render-pgbackrest.sh`, pgBackRest `repo1-path`); restore drills on the host read it too (`docs/operations/backup-restore.md`, The drill) | path of the pgBackRest repository in the backup container; empty or unset is `/hookrelay`, the repository of every host deployed before the setting. A new value starts a new, empty repository and goes with a new cipher passphrase ([secrets.md](secrets.md#rotating-the-backup-cipher-passphrase-a-new-repository)). `deploy.sh` accepts only an absolute path of 1 to 100 of `[A-Za-z0-9._/-]` after the slash, without an empty, `.` or `..` segment or a trailing slash, and not under `/logical` (the dumps' prefix) | no (default `/hookrelay`) |
| `HOOKRELAY_DUMP_RECIPIENT` | the `logical-dump` job of `deploy/systemd` (`scripts/backup/pg-dump.sh --recipient`) | the age recipient (`age1...`) of the encrypted logical dumps, whose identity lives off the host; `deploy.sh` refuses an empty value once `hookrelay-logical-dump.timer` is installed (before that, the first deployment, it may stay empty) and any value that is not a classic X25519 `age1...` recipient (a post-quantum `age1pq1...` recipient, age-keygen's default since age 1.4.0, with its own message: create the key with `age-keygen -pq=false`, [secrets.md, Key type](secrets.md#the-secret-store-sops-with-age-private-beta)) | once the timers are installed |
| `SIGNING_KEY_VERSION`, `FANOUT_ENABLED`, `FANOUT_ROLLOUT_REVIEWED`, `FANOUT_ACCEPT_EVENTS_FROM`, `DELIVERY_DISPATCHER_ENABLED`, `RETENTION_ENABLED`, `HOOKRELAY_ENVIRONMENT`, `DB_POOL_MAX_SIZE` | backend; `HOOKRELAY_ENVIRONMENT` also Prometheus's `environment` label (ADR-040) | as in the key tables above; the switches must be `true` or `false`, and `deploy.sh` accepts only `beta`, `staging` or `production` as `HOOKRELAY_ENVIRONMENT` | yes, except `FANOUT_ROLLOUT_REVIEWED` and `FANOUT_ACCEPT_EVENTS_FROM` (needed when fan-out is on) and `DB_POOL_MAX_SIZE` (default 24) |
| `SIGNING_REENCRYPT_ON_STARTUP`, `SIGNING_VERIFY_ON_STARTUP` | backend | `true` or `false`, `false` outside a master-key rotation ([runbook](runbooks/signing-master-key-rotation.md)); `deploy.sh` refuses other values | no (default `false`) |
| `HOOKRELAY_INSTANCE_ID` | backend `hookrelay.delivery.dispatcher.instance-id` | stable lease-owner name, default `beta-1` | no |
| `HOOKRELAY_PG_VOLUME` | Compose (`deploy/compose.prod.yml`, the external volume `postgres_data`), `deploy/bin/deploy.sh`, `scripts/backup/restore-host.sh` | the name of the Docker volume that holds PostgreSQL's data directory. Compose neither creates nor deletes it: a new host creates it once (`docker volume create hookrelay-prod_postgres_data`), a host deployed before the setting names the volume Compose created, `hookrelay-prod_postgres_data` ([deploy/README.md, Mandatory upgrade](../deploy/README.md#mandatory-upgrade-hookrelay_pg_volume); accepted by the maintainer on 2026-12-12), and the real restore rewrites it to the new volume it restored into (`hookrelay-prod_postgres_data-<UTC>`), keeping the previous volume. `deploy.sh` refuses a missing setting, a name that is not a letter or digit followed by up to 127 of `[A-Za-z0-9_.-]`, and a name without a volume | yes |
| `HOOKRELAY_HOST_NAME` | `scripts/backup/restore-host.sh` only (not Compose) | this host's name as `uname -n` prints it (`hr-beta`, `hr-staging`): the real restore ([restore-from-backup.md](runbooks/restore-from-backup.md)) refuses on a machine with another name and asks the operator to confirm exactly this one | for a restore |
| `HOOKRELAY_EMAIL_ENABLED` | backend `hookrelay.notification.email.enabled` ([EMAIL_PLAN.md](EMAIL_PLAN.md), CFG-18); `deploy.sh` adds `deploy/compose.email.yml` when `true` | `true` or `false`; `false` only while `HOOKRELAY_CONSOLE_ENABLED=false` (decision D-E28; the beta host's console is enabled since v0.3.0, so it upgrades to v0.4.0 with `true`, D-E72, PROPOSED); `true` requires the settings below and the secret file `resend-api-key` | yes |
| `HOOKRELAY_EMAIL_FROM_ADDRESS`, `HOOKRELAY_EMAIL_FROM_NAME`, `HOOKRELAY_EMAIL_REPLY_TO` | backend, through `deploy/compose.email.yml` | the sender on this environment's verified sending domain (D-E59; `deploy.sh` checks its shape, refuses the placeholder domains `example.com`, `example.net`, `example.org`, `.example`, `.invalid`, `.localhost` and `.test` in the sender and the reply-to (D-E62), and requires the sender's domain to be the environment's, compared case-insensitively: `notify.<HOOKRELAY_ENVIRONMENT>.<domain>` on the beta and the staging host, `notify.<domain>` in production, where `notify.beta.` and `notify.staging.` are refused), its display name (default `HookRelay`, no spaces in the environment file) and an optional monitored reply-to mailbox | the sender when `HOOKRELAY_EMAIL_ENABLED=true` |
| `HOOKRELAY_EMAIL_BUDGET_DAILY`, `HOOKRELAY_EMAIL_BUDGET_MONTHLY` | backend `hookrelay.notification.email.budget.*`, through `deploy/compose.email.yml` | this environment's share of the Resend team quota per UTC day and per rolling 31 days, whole numbers (default `20` and `500`; [EMAIL_PLAN.md](EMAIL_PLAN.md) Section 7.5). The monthly budget must be greater than 0 while email is enabled (`deploy.sh` and guard rule CFG-22 refuse 0, which would mean no limit: every Resend plan has a monthly quota); a daily `0` disables the daily window (a plan without a daily quota). An environment that sends no email sets `HOOKRELAY_EMAIL_ENABLED=false` | no |
| `HOOKRELAY_CONSOLE_ENABLED` | backend `hookrelay.console.enabled` (step A.2); `compose.prod.yml` also derives `HOOKRELAY_OIDC_ISSUER` from `HOOKRELAY_AUTH_HOST` and sets the internal `HOOKRELAY_OIDC_JWKS_URI` | `true` or `false`; `false` until the dashboard is deployed, `true` with it (the `frontend` service of step F.3 calls the console API) | yes |
| `HOOKRELAY_AUTH_HOST` | Caddy's sign-in site and ACME certificate; Keycloak's `KC_HOSTNAME` (`https://<host>`, the issuer's origin); the realm's `@HOOKRELAY_AUTH_ORIGIN@` (step A.1) | the sign-in host's public DNS name, `auth.` of the API's domain; distinct from the other two hosts | yes |
| `HOOKRELAY_DASHBOARD_HOST` | the realm's `@HOOKRELAY_DASHBOARD_ORIGIN@`: the dashboard client's only redirect URI `https://<host>/auth/callback` and post-logout URI `https://<host>/signed-out`; the backend's `HOOKRELAY_DASHBOARD_BASE_URL` (`https://<host>`, the origin of invitation links, step A.4) | the dashboard's public DNS name, `app.` of the same domain; since step F.3 also Caddy's dashboard site (`deploy/caddy/dashboard-site.caddy`) and the `frontend` service's `HOOKRELAY_DASHBOARD_ORIGIN` (`https://<host>`) | yes |
| `HOOKRELAY_RUNTIME_DIR` | `deploy/keycloak/bin/render-realm.py` writes `keycloak-import/hookrelay-realm.json` there, mounted read-only into Keycloak; `render-alertmanager.py` writes `alertmanager/alertmanager.yml` there, mounted read-only into Alertmanager (ADR-040) | absolute, root-owned directory, default `/etc/hookrelay/runtime`; holds no secret | yes |
| `KEYCLOAK_IMAGE` | keycloak image | release reference by digest (`keycloak-image-digest.txt`), equal to `deploy/keycloak-image-digest.txt` | yes |
| `KEYCLOAK_SMTP_ENABLED` | `deploy.sh` (adds `deploy/compose.smtp.yml`), `configure-realm.sh` | `false` (staging outside a verification window, and the beta until its SMTP is enabled); `true` only when `HOOKRELAY_ENVIRONMENT` is `beta` or `staging`, refused for `production` until the edge abuse controls of D-A19 exist (AUTH_PLAN D-A24), with the four settings below and the secret `keycloak-smtp-password`; `true` also turns the realm's "Forgot password" on, `false` turns it off; `deploy.sh` refuses `true` while a Keycloak Trivy exception awaits its SMTP re-review approval | yes |
| `KEYCLOAK_SMTP_HOST`, `KEYCLOAK_SMTP_PORT`, `KEYCLOAK_SMTP_FROM`, `KEYCLOAK_SMTP_USER` | `configure-realm.sh` (the realm's SMTP server), `deploy.sh` (checks) | Resend: exactly the relay and port pinned in `deploy.sh` and `configure-realm.sh`, `smtp.resend.com` and `465` (implicit TLS; D-A23), `no-reply@notify.beta.hook-relay.dev` on the beta, `no-reply@notify.staging.hook-relay.dev` on staging (never a placeholder domain; `deploy.sh` requires the sender's domain to be `notify.<HOOKRELAY_ENVIRONMENT>.<domain>`, where `<domain>` has at least two labels, with the rule of `HOOKRELAY_ALERT_SMTP_FROM`, `check_notify_sender`), `resend` | only when `KEYCLOAK_SMTP_ENABLED=true` |
| `KEYCLOAK_SMTP_REPLY_TO` | `configure-realm.sh` (the realm's Reply-To), `deploy.sh` (checks) | empty (replies go to the sender) or a monitored address | no |
| `HOOKRELAY_ALERT_RECEIVER` | `deploy.sh`, `deploy/observability/bin/render-alertmanager.py` (ADR-040) | `email` (required on the beta host and in production, refused on staging) or `private` (the staging host only: `HOOKRELAY_ENVIRONMENT=staging` and a `HOOKRELAY_PUBLIC_HOST` exactly one label under `staging.hook-relay.dev`; adds `deploy/compose.alert-private.yml`, alerts are routed but sent nowhere) | yes |
| `HOOKRELAY_ALERT_SMTP_HOST`, `HOOKRELAY_ALERT_SMTP_PORT`, `HOOKRELAY_ALERT_SMTP_FROM`, `HOOKRELAY_ALERT_SMTP_TO`, `HOOKRELAY_ALERT_SMTP_USERNAME` | `render-alertmanager.py` (Alertmanager's `smtp_*` settings and both receivers' `to`) | the relay's DNS name, `465` (implicit TLS) or `587` (STARTTLS), sender and recipient address, login; the provider is Resend: `smtp.resend.com`, `465`, `resend`, a sender on the environment's notify domain (`alerts@notify.beta.hook-relay.dev` on the beta host, `alerts@notify.hook-relay.dev` in production; maintainer decision 2026-12-12, the code is domain-agnostic). `deploy.sh` refuses a sender off the environment's notify domain, with the rule of `KEYCLOAK_SMTP_FROM` (`check_notify_sender`): `notify.beta.<domain>` on the beta host, `notify.<domain>` in production but never `notify.beta.` or `notify.staging.`, where `<domain>` has at least two labels (lower-case comparison). Placeholders (`example.com`, `.test`, an address as host, other ports) are refused; the port also goes into `/etc/hookrelay/egress.conf` (`HOOKRELAY_ALERT_SMTP_PORT`: public addresses on that port; the optional `HOOKRELAY_ALERT_SMTP_V4` pins a relay with static addresses), and with it `HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true` (TCP 443 to public addresses, for the dead man's switch; `deploy.sh` requires both rules in email mode) | when `HOOKRELAY_ALERT_RECEIVER=email` |

Secret files in `HOOKRELAY_SECRETS_DIR` (each root-owned, mode 0444; rendered from the secret
store by `deploy/bin/render-secrets.sh`, which `deploy/bin/unlock.sh` runs after every boot,
[secrets.md](secrets.md#where-the-files-live-tmpfs-and-the-unlock)):

| File | Read by | Content |
|---|---|---|
| `hookrelay.signing.encryption-key` | backend, as `hookrelay.signing.encryption-key` | standard base64 of 32 random bytes |
| `spring.datasource.password` | backend, as `spring.datasource.password`; PostgreSQL's init script for the application role | at least 32 letters or digits |
| `spring.rabbitmq.password` | backend, as `spring.rabbitmq.password` | at least 32 letters or digits |
| `postgres-superuser-password` | PostgreSQL (`POSTGRES_PASSWORD_FILE`) for the operator superuser | at least 32 letters or digits, different from the application's |
| `rabbitmq-application-password.conf` | RabbitMQ `conf.d` | the line `default_pass = <spring.rabbitmq.password>` (derived by the script) |
| `hookrelay.signing.decryption-keys/` (directory, mode 0555) | backend, each file `<version>` as `hookrelay.signing.decryption-keys.<version>` | one file per retired key during a master-key rotation; empty otherwise |
| `pgbackrest-repo1-azure-key`, `pgbackrest-repo1-cipher-pass` | pgBackRest (mounted by remediation step R8.5) | the container-scoped backup SAS and the repository passphrase; optional |
| `keycloak-db-password` | PostgreSQL's init script and `deploy/postgres/bin/ensure-keycloak-database.sh` for role `keycloak` (step A.1) | at least 32 letters or digits, different from every other password |
| `keycloak.conf` | Keycloak (`--config-file`) | the line `db-password=<keycloak-db-password>` (derived by the script; never in the store) |
| `keycloak-dashboard-client-secret` | `configure-realm.sh` (client `hookrelay-dashboard`); the `frontend` service (step F.3), as `HOOKRELAY_OIDC_CLIENT_SECRET_FILE`, read once at start | at least 43 base64url characters |
| `hookrelay.console.keycloak-admin.client-secret` | `configure-realm.sh` (client `hookrelay-backend-admin`); the backend from step A.7 (offboarding) | at least 43 base64url characters |
| `keycloak-smtp-password` | `configure-realm.sh` when `KEYCLOAK_SMTP_ENABLED=true` | the SMTP provider's password; optional |
| `alertmanager-smtp-password` | Alertmanager (`smtp_auth_password_file`, ADR-040) when `HOOKRELAY_ALERT_RECEIVER=email` | the Resend API key of Alertmanager; required in email mode |
| `alertmanager-heartbeat-url` | Alertmanager (`url_file` of the receiver `heartbeat`, read at send time, ADR-040) when `HOOKRELAY_ALERT_RECEIVER=email` | the ping URL of the host's Healthchecks.io check (dead man's switch): one line, `https://`, port 443 only, no credentials or query, the ping URL itself (no trailing `/`, `/fail`, `/start`, `/log` or exit status); it holds the check's secret UUID; required in email mode |
| `alertmanager-heartbeat-fail-url` | Alertmanager (`url_file` of the receiver `heartbeat-fail`, decision 47 of ADR-040) when `HOOKRELAY_ALERT_RECEIVER=email` | `<alertmanager-heartbeat-url>/fail`, the check's failure signal (derived by the script; never in the store); required in email mode |
| `grafana-admin-password` | Grafana (`GF_SECURITY_ADMIN_PASSWORD__FILE`, ADR-040) | at least 32 letters or digits, different from every other password; required |
| `resend-api-key` | backend, as `hookrelay.notification.email.resend.api-key`, mounted by `deploy/compose.email.yml` when `HOOKRELAY_EMAIL_ENABLED=true` ([EMAIL_PLAN.md](EMAIL_PLAN.md)) | the backend's own Resend API key (sending access, restricted to the sending domain): `re_` and 20 or more of `[A-Za-z0-9_]`, never Keycloak's or Alertmanager's SMTP password (`render-secrets.sh` and `deploy.sh` refuse either); optional, required by `deploy.sh` with email enabled |

## Metric names in `application.yml`

`application.yml` also names meters that are not configuration keys: the histogram settings of
`management.metrics.distribution` apply to `hookrelay.delivery.attempt.duration` and
`http.server.requests`, and comments refer to `hookrelay.broker.connected`,
`hookrelay.delivery.queued` and `hookrelay.delivery.lease_budget_exhausted`. The catalogue of every
meter is [observability.md](observability.md).
