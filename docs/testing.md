# Testing guide

This guide describes how the HookRelay backend test suite is organised, the shared test harness in
`backend/src/test/java/com/hookrelay/testsupport/`, and the rules every new test follows. The
engineering contract is [`AGENTS.md`](../AGENTS.md) section 12; workstation setup is in
[`docs/development/local-environment.md`](development/local-environment.md). Design decisions are
recorded as ADR-014 in [`docs/architecture.md`](architecture.md).

**Phase 9 hand-off (2026-12-06, step A.9 of [`AUTH_PLAN.md`](AUTH_PLAN.md)).** Phase 9 must also run
S-A1 to S-A5 and G-A1 to G-A4, see [`docs/verification/phase-a-identity.md`](verification/phase-a-identity.md):
the identity failure-injection scenarios for R9.1 and the identity game-day scenarios for R9.2,
which the frozen master plan does not list. Remediation step R9.1 runs S-A1 to S-A5 in process
(the failure-injection suite below; results in
[`docs/verification/FAILURE_INJECTION_EVIDENCE.md`](verification/FAILURE_INJECTION_EVIDENCE.md));
G-A1 to G-A4 stay with R9.2 on the staging VM.

Gradle commands (`./gradlew ...`) run from `backend/`, where the Wrapper lives. The repository
checks under `scripts/` (`python3 scripts/...` and `python3 -m unittest discover -s scripts ...`)
run from the repository root, as in CI. `./gradlew check` needs Docker (Testcontainers).

## Test layers

| Layer | How | Example |
|---|---|---|
| Unit | JUnit 5 + Mockito (`@ExtendWith(MockitoExtension.class)`), no Spring, no I/O | `PublicInternetAddressPolicyTest`, `RetrySchedulerTest` |
| Store/SQL | real PostgreSQL through `SharedContainers`, no Spring | `DeliveryStoreIntegrationTest`, `OutboxStoreIntegrationTest`, `SchemaUpgradeIntegrationTest` |
| Spring integration | `extends AbstractHookRelayIntegrationTest` | `EndpointControllerIntegrationTest`, `FanoutIntegrationTest` |
| HTTP | the Spring base plus `@SpringBootTest(webEnvironment = RANDOM_PORT)` on the class | `HttpSecurityIntegrationTest` |
| Delivery engine end to end | `extends AbstractDispatcherEnabledIntegrationTest`, `@Tag(Tags.E2E)`, plus `@SpringBootTest(webEnvironment = RANDOM_PORT)` to ingest over HTTP | `EndToEndDeliveryIntegrationTest` |

Behaviour that depends on SQL, locking, broker acknowledgements, sockets or TLS is proven against
real infrastructure, never against mocks of the component under test.

## Shared infrastructure and isolation

`SharedContainers` starts one `postgres:18.7-alpine` and one `rabbitmq:4.4.1-management` container
per test JVM, lazily, on first use. The image tags are defined there and nowhere else. The
containers are not managed by the Testcontainers JUnit extension: do not declare container fields
in test classes. The Testcontainers Ryuk sidecar removes the containers when the JVM exits.
Two classes start a PostgreSQL server of their own and stop it after the class:
`BackupRestoreDrillIntegrationTest` (a fresh server to restore into) and
`AdmissionCommitStallIntegrationTest` (it stalls every synchronous commit of the server, which would
hang any other session of the shared one).

Isolation replaces the old "one container per class" model:

| Consumer | Isolation unit | Created by |
|---|---|---|
| Spring context | its own database `hr_ctx_<8 hex>` and RabbitMQ virtual host `hr_ctx_<8 hex>` | `AbstractHookRelayIntegrationTest`, once per context build |
| `AbstractDeliveryIntegrationTest` subclasses | one schema per test method on the shared server's default database | the base class `setUp` |
| A test marked `@UsesSeededFixture` (EXPLAIN gates) | its own copy of a seeded template database, dropped after the test | `AbstractDeliveryIntegrationTest.useFixture` |
| A test that migrates from empty | its own database (`SharedContainers.newDatabase("upgrade")`) | the test |

`SharedContainers.newDatabase(prefix)` and `SharedContainers.newVhost(prefix)` accept a lowercase
alphanumeric prefix of up to 16 characters; any other value is rejected before a statement is sent.
Virtual hosts are created with `rabbitmqctl` inside the container because the Testcontainers
RabbitMQ module has no vhost builder.

A test that opens its own broker connection must join the context's virtual host, for example
`client.setVirtualHost(connectionFactory.getVirtualHost())` with the context's Spring AMQP
`ConnectionFactory`.

### Seeded fixtures for EXPLAIN gates

The plan tests (`DeliveryClaimPlanIntegrationTest`, `DeliveryHousekeepingPlanIntegrationTest`,
`RetentionPlanIntegrationTest` and the index plan tests of `DeliveryQueryRepositoryIntegrationTest`)
assert plans over tens of thousands of seeded rows. Seeding and `ANALYZE` are most of their cost,
so each workload is seeded once per class and every test runs on its own copy of it:

- Mark the test, or the whole class, `@UsesSeededFixture`. The base class then creates no schema
  for it in `setUp`.
- Call `useFixture(name, seeder)` (or `useFixture(name, type, seeder)` when the tests need a value
  the seeder computes) before the test touches the database. The first call for a name in a class
  creates a template database (`SharedContainers.newDatabase(name)`), migrates a schema in it like
  `setUp` does, seeds the same identity rows, runs the seeder (its own `ANALYZE` included) and
  records the identity and the seeder's value. Every call, the first included, then creates the
  test's copy with `SharedContainers.copyDatabase` (`CREATE DATABASE ... TEMPLATE`, about 0.1 s)
  and points `source`, `jdbc`, `tx`, `deliveries`, `schema` and the identity fields at it.
- The copy holds the template's rows in the same pages with the same planner statistics
  (`pg_statistic` and `pg_class` are per-database catalogs; `SharedContainersTest` compares them).
  Autovacuum is disabled on the template's tables (and therefore on every copy), so no background
  vacuum or analyze can change the statistics between two copies. A test may change its copy (for
  example `RetentionPlanIntegrationTest` adds fan-out rejections and analyzes them); the change is
  never seen by another test, so the method order does not matter.
- The copy is dropped after the test (`SharedContainers.dropDatabase`, `WITH (FORCE)`), the
  templates after the class.
- One name always comes with one seeder, and the seeder must not depend on the test that happens
  to run it first: parameters that change the data (for example the URL width of the reconcile
  gate) are part of the name. Time-relative rows (`clock_timestamp() - interval '1 minute'`) keep
  their meaning because every window the gates assert is hours or days wide, far beyond a class's
  run time.

### Keycloak (`testsupport/keycloak/KeycloakTestContainer`, step A.1)

`KeycloakTestContainer.instance()` starts one Keycloak per test JVM, lazily, like
`SharedContainers`, and Ryuk removes it at JVM exit. Its image is built with `ImageFromDockerfile`
from `deploy/keycloak/Dockerfile` (the deployment's optimized build of the digest-pinned official
image), named `hookrelay-keycloak-test:<16 hex of the Dockerfile's SHA-256>` and kept after the
run, so only the first run after a Dockerfile change pulls and builds (a few minutes). It imports
the local realm file `config/keycloak/hookrelay-realm.local.json` and uses a fresh database
`keycloak_<n>` of the shared PostgreSQL server, which it reaches through
`host.testcontainers.internal` (`Testcontainers.exposeHostPorts`), because the shared server runs
without a Testcontainers network. Memory is limited to 1 GiB.

- **Issuer.** The HTTP listener is bound to the fixed loopback port **18180** and `KC_HOSTNAME` is
  `http://localhost:18180`, so every token's `iss` is `http://localhost:18180/realms/hookrelay`.
  Browser-side requests use `frontendUrl(...)` (`localhost`); backchannel requests (token endpoint,
  JWKS, Admin REST API) use `backchannelUrl(...)` (`127.0.0.1`), which
  `KC_HOSTNAME_BACKCHANNEL_DYNAMIC` serves without changing the issuer. The helper fails with a
  clear message when port 18180 is in use; stop the process holding it.
- **Administrator.** A random bootstrap administrator exists in the test container only (test
  code); the deployment never has one at rest.
- **Cookies.** Keycloak marks its cookies `Secure`; the tests' small cookie helper sends them over
  plain `http://localhost` as a browser does for localhost.
- `anotherContainer(database)` returns a second, unstarted Keycloak of the same image for tests
  that need their own database (the second-start import test; the Keycloak restore drill). Reuse
  the singleton for anything else (step A.9).
- **Helpers (step A.9).** `KeycloakHttp` (one JDK `HttpClient` that never follows a redirect, form
  and query helpers, JWT decoding for inspection), `KeycloakBrowser` (the cookie manager above and
  the login form), `Pkce` (an S256 verifier and challenge) and `KeycloakAdmin` (the Admin REST API
  as the bootstrap administrator: client secrets, the service account's roles, verified users with
  a random password per run). `KeycloakRealmImportE2ETest` and `ConsoleKeycloakE2ETest` use them.
- **The backend against the real Keycloak (`identity.ConsoleKeycloakE2ETest`, step A.9).** The
  application on a random port with `hookrelay.console.enabled`, the issuer
  `http://localhost:18180/realms/hookrelay` as the browser sees it, and the JWKS and Admin REST API
  on the backchannel host `http://127.0.0.1:18180`. Its `@BeforeAll` does what
  `configure-realm.sh` does on the host: random per-run secrets for `hookrelay-dashboard` and
  `hookrelay-backend-admin`, and exactly `manage-users` and `view-users` for the service account.
  The test plays the dashboard's BFF: it drives the code flow with PKCE in a `KeycloakBrowser`,
  captures the callback redirect without following it and exchanges the code with
  `client_secret_basic`.
- **Shared state.** One test restarts the singleton container (`docker restart`: same container,
  database and fixed host port 18180) and waits with `Poll` until the realm is served again. Other
  host ports of the container (the management port 9000) may change on a restart, so a test never
  reads them after its start; the key-rotation test deletes the realm key it adds.

## Spring context flavours

### `AbstractHookRelayIntegrationTest`

- `@SpringBootTest(webEnvironment = NONE)`, `@ActiveProfiles("test")`,
  `@Import(HookRelayTestConfiguration.class)`, `@DirtiesContext(classMode = AFTER_CLASS)`.
- One `@DynamicPropertySource` method registers the database, broker (host, port, credentials,
  virtual host) and the `webhook-test` SSL bundle. It creates the database and virtual host
  eagerly in the method body: suppliers registered with `DynamicPropertyRegistry` are re-evaluated
  on every property read and must not have side effects.
- `AFTER_CLASS` closes each class's context, which closes its connection pool, schedulers and
  listener containers. That makes "one database per context" exact and keeps the shared server
  within its connection budget.
- A subclass may declare its own `@SpringBootTest` to change the web environment (the closest
  annotation wins) and its own `@DynamicPropertySource` for deviations, for example
  `hookrelay.outbox.enabled=true` in `OutboxIntegrationTest`.
- Register each property key at one level only. spring-test calls a subclass's
  `@DynamicPropertySource` methods before its superclasses' methods, so if both register the same
  key, the superclass value wins.

### `AbstractDispatcherEnabledIntegrationTest`

Extends the plain base. It enables the outbox publisher with scheduling (poll interval 200 ms),
fan-out (reviewed rollout, cutoff 2000-01-01) and the delivery dispatcher (polling 100 ms, recovery
1 s). It starts a `TlsReceiver` in `@BeforeAll` and closes it in `@AfterAll`. Its first consumer is
`DispatcherEnabledContextIntegrationTest` (R1.1). That test proves the dispatcher-enabled context
starts and has one bean definition per delivery component. It also proves that a blank signing
key aborts startup.

`EndToEndDeliveryIntegrationTest` (R1.4, tag `e2e`) is the executed proof of the delivery pipeline.
It ingests events with a real `POST /v1/events` and lets the scheduled outbox publisher, the fan-out
consumer, the dispatcher, the worker and the transport deliver them to the receiver over real TLS.
It verifies each signature with its own JDK implementation of
[`receiving-webhooks.md`](receiving-webhooks.md), never with the production signer. Each scenario
seeds its own project and gives its receiver path its own script, so scenarios cannot answer each
other's requests.

### Test profile (`src/test/resources/application-test.yml`)

The profile holds static, infrastructure-independent defaults: the synthetic all-zero signing key,
`hookrelay.signing.key-version=v1`, outbox, fan-out and dispatcher disabled, fan-out cutoff
2000-01-01, and a Hikari pool of at most 20 with 1 idle connection. The maximum is the largest
connection budget a test context needs (dispatcher, fan-out and outbox enabled: 6 + 2 + 8 + 4, see
`ConnectionBudgetValidator`); ruling X-22 approved 6, remediation step R3.4 raised it to 18 when the
startup budget check was added, remediation step R5.2 to 19 for the fifth scheduler thread (the
retention loop) and step A.7 of `docs/AUTH_PLAN.md` to 20 for the sixth (the offboarding loop).
The retention job stays disabled in the profile; tests that need it enable it or construct it.
The offboarding job's interval is `1h` in the profile, so its scheduled run stays out of every
test class; the tests call `UserOffboardingJob.runOnce()` themselves. Hikari opens connections beyond the idle one only on demand, and
contexts close after each class, so the shared server stays within its connection limit. Values that come from containers or the run stay in
`@DynamicPropertySource`. The file is in the test source set and is never packaged in the boot jar.
No production YAML file has a test profile.

## Test seams and their production counterparts

`HookRelayTestConfiguration` is a `@TestConfiguration`. It is excluded from component scanning and
only takes effect when it is imported, which the Spring base class does. Never add `@Component` to
test-support classes: anything under `com.hookrelay` in the test source set would join every
context.

| Seam (production interface) | Production bean | Test bean (`@Primary`) | Test behaviour |
|---|---|---|---|
| `DnsResolver` | `SystemDnsResolver` (bounded platform DNS) | `StaticDnsResolver` | `receiver.test` and `other.test` resolve to `127.0.0.1`; every other host fails with `UnknownHostException`; lookups are counted per host |
| `SsrfAddressPolicy` | `PublicInternetAddressPolicy` (public addresses, port 443 only) | `LoopbackReceiverAddressPolicy` | admits exactly `127.0.0.1` plus the ports of running `TlsReceiver` fixtures; every other address and port is decided by the production policy |
| `hookrelay.delivery.transport.ssl-bundle` | unset: the JDK default trust store | `webhook-test` | trusts only the per-run test certificates |

Because the test policy delegates to the production policy, `::1`, RFC 1918, link-local and
`169.254.169.254` stay rejected in tests, and SSRF negative tests keep their meaning
(`HarnessContextIntegrationTest` proves this inside a real context).

## TLS receiver and certificates

`TestCertificates` generates the test PKI once per JVM with the JDK's `keytool`, in a fresh
temporary directory that is deleted on exit. Nothing is committed. All stores share one random
password per run, which is passed to `keytool` through the environment.

- `receiver.p12`: EC P-256 key, `CN=receiver.test`, SAN `dns:receiver.test, ip:127.0.0.1`,
  serverAuth, valid for 2 days.
- `other.p12`: `CN=other.test`, SAN `dns:other.test`, for hostname-mismatch tests.
- `truststore.p12`: both certificates as trusted entries. `clientSslContext()` builds a client
  context from it.

`TlsReceiver` (`com.sun.net.httpserver.HttpsServer`) binds `127.0.0.1` on an ephemeral port. No
privileged port and no `sysctl` are needed on any platform, and a bind failure throws instead of
skipping the test. It offers TLS 1.3 and 1.2 only, records SNI per handshake, runs handlers on
virtual threads, and records every request as a `RecordedRequest`: method, the request target
exactly as it appeared in the request line, the HTTP version from the request line (for example
`HTTP/1.1`), raw path and raw query (percent-encoding preserved),
case-insensitive headers (stored with lower-case names, so `equals` and `hashCode` agree), body (capped at 1 MiB), receive time, SNI names, TLS protocol and the
client's remote address. Assert on `requestTarget` when the exact bytes matter: `rawPath` comes
from re-parsing the target, which reads a leading `//` as an authority. Since JDK 25.0.5 the
server answers a target that starts with `//` with `400 Bad Request` before any handler runs, so
such targets never reach `TlsReceiver`; the double-slash transport test in
`SsrfSafeWebhookTransportTlsIntegrationTest` reads the raw request line from a plain TLS socket
instead. Responses come from a
`ReceiverScript` (first in, first out, then a default `204`). `script()` answers every path;
`script(path)` gives one path its own script, matched against the request target without its
query, so several endpoints can get different replies at the same time. `ScriptedResponse`
factories cover
these cases:
`ok()`, `status(int)`, `retryAfterSeconds(int)`, `redirect(location)`,
`slowDrip(body, chunk, delay)`, `oversized(bytes)`, `dropConnection()`,
`withHeaderDelay(Duration)`, `withChunkedTransferEncoding()` (the body without a
`Content-Length`), and `heldUntil(CountDownLatch)`. A held reply is recorded at once and
answered only after the test counts the latch down (or the receiver closes), so a test can keep a
request in flight for exactly as long as a scenario needs, without a fixed delay.

### Registering the receiver as an endpoint (ruling X-01)

`EndpointUrls.canonical` drops ports, and the production policy allows only port 443. An
end-to-end test therefore does the following:

1. Create the endpoint through the production path: `EndpointService.createEndpoint(project,
   receiver.url("/hooks"), ...)`, which stores `https://receiver.test/hooks`.
2. Store `receiver.deliveryUrl("/hooks")` (`https://receiver.test:<port>/hooks`) through the
   repository or SQL, so the transport connects to the receiver's ephemeral port.

This is a documented test-only workaround. The test policy accepts the port only while that
receiver is running.

## Raw HTTP requests

`java.net.http.HttpClient` needs a `java.net.URI`, which rejects malformed escapes such as `%zz`
and may re-encode other request-targets. `RawHttpClient` (`testsupport.http`) writes the request
line byte-for-byte over a plain socket, sends `Connection: close` and reads the response to end of
stream, de-chunking `Transfer-Encoding: chunked` bodies; `RawHttpResponse` exposes the status,
the first value of each header (case-insensitive) and the body. `HttpSecurityIntegrationTest`
uses it for the admission matrix (path parameters, percent-encoded prefixes, `//`, dot segments,
encoded separators and control characters).

## API contract (`docs/openapi.yaml`)

`docs/openapi.yaml` is the API contract (AGENTS.md section 11), checked in both directions.

- Forward: every HTTP test asserts the status of a response to the public API through
  `OpenApiContract` (`testsupport`), never with a bare `statusCode()` comparison.
  `OpenApiContract.expect(response, status)` finds the documented operation from the request (or
  takes `method` and path template explicitly, for raw responses and a servlet context path) and
  fails when that operation does not document the status, when a required header is missing or
  does not match its schema, when the response sends a contract header (`Cache-Control`,
  `Retry-After`, `WWW-Authenticate`, `Idempotent-Replayed`, `Allow`, `Accept`) the document does
  not declare for it, or when the media type, the problem members or the top-level JSON members
  differ from the document. `expectUnmatched` covers requests that match no operation (the root
  extension `x-unmatched-requests`), `expectContainerRejection` a target the servlet container
  refuses itself, and `expectExample` compares a problem body with a component's example.
  `ContractRequests` builds a valid request for any documented operation, so a status that applies
  to every operation is proven on every operation (`ApiStatusContractIntegrationTest`,
  `PoolExhaustionHttpIntegrationTest`, `UnexpectedFaultHttpIntegrationTest`). These iterate the
  operations of one security scheme (`OpenApiContract.operations(SecurityScheme.API_KEY)`); the
  console operations (`consoleBearer`, step A.2 of `docs/AUTH_PLAN.md`) have their own
  every-operation proofs with a valid token from `testsupport.oidc.TestOidcProvider`, a loopback
  identity provider that serves a JWKS and userinfo and mints Keycloak-shaped and deliberately
  broken tokens (`ConsoleAuthenticationHttpIntegrationTest`, `ConsoleFailureHttpIntegrationTest`).
  It can hold its JWKS answers until released (a slow Keycloak, without a sleep) and publish a
  second, rotated key (`ConsoleJwksSlowEndpointHttpIntegrationTest`,
  `ConsoleJwksKeyRotationHttpIntegrationTest`, finding R9.1-D3).
  The console authorization tests (step A.3) seed users, organizations and memberships with
  `testsupport.console.ConsoleFixtures` and call the console through `testsupport.console.ConsoleHttp`;
  `ConsolePermissionMatrixHttpIntegrationTest` restates Section 6.3 of the plan as one case per
  route and role (44 in A.3, 24 more for the invitation routes of A.4, 28 for the seven project and
  API-key routes of A.5, 72 for the 18 console mirrors of the machine project routes of A.6, 8
  for the account deletion and the organization deactivation of A.7) and proves that every
  organization-scoped route answers another organization's IDs, and every project route another
  organization's project and API key, with 404 and changes no row. Step A.9 adds the five routes
  without a selector (they disclose nothing of another organization and change none of its rows,
  with its ID or invitation token in the body where the route takes one), a test pinning the
  three cross-tenant groups to the 40 documented operations, and a test that the application's
  `/v1/console` handler mappings equal the documented operations, so a console route added
  without its OpenAPI entry, and therefore without a matrix row, fails the build. The mirror tests of step A.6
  (`ConsoleEndpointHttpIntegrationTest`, `ConsoleDeliveryHttpIntegrationTest`,
  `ConsoleEventHttpIntegrationTest`) make endpoints, events and dead letters through the real
  services with `testsupport.console.ProjectResourceFixtures` and compare each console body with
  the machine API's body for the same project, called through `testsupport.console.MachineHttp`;
  `OpenApiContractTest` checks that every mirror documents its twin's parameters, body, schemas
  and statuses, plus 403, 404 and the console's own 429 instead of the project request quota's.
  The console rate limits of step A.8 have their own every-operation 429 proof
  (`ConsoleRateLimitHttpIntegrationTest`, a context with a request window of three per hour, so no
  window ends during a test; an elapsed window is made by moving the stored `window_end` one
  second ahead and polling) and `ConsoleActionQuotaHttpIntegrationTest` for the action quotas with
  the default limits, including a spy proof that the `invitation-accept` charge commits before the
  accept transaction with no connection held. `ConsoleFixtures.rowCounts()` leaves out
  `console_request_limits`, because every console request is charged to its user's window, so the
  "changes no row" assertions of refused requests stay about tenant data. Invitation tokens and their hashes are made in the fixture independently
  of the production code. Where one status of an operation can answer with more than one problem
  type (step A.4), the response references the first component and the operation's
  `x-problem-alternatives` extension (status to component names) lists the others:
  `OpenApiContract.expect` checks a problem body whose `type` is another component's example type
  against that component, records `<method> <path> <status> <component>` as evidence, and
  `OpenApiContractTest` requires a proving test for every listed alternative.
  The offboarding tests of step A.7 replace Keycloak's token endpoint and Admin REST API with
  `testsupport.keycloak.KeycloakAdminStub` (a `com.sun.net.httpserver` server on a loopback port,
  with switches for an outage, a `401`, a held answer and a failed deletion);
  `AccountDeletionHttpIntegrationTest` makes the admin client a Mockito spy that records whether a
  transaction is open at each Keycloak call and fails the test if one was. Operator SQL that a
  test must prove as documented runs through `testsupport.sql.PsqlProcedure`, which executes the
  `sql` blocks of one section of a Markdown procedure the way `psql` would (`:'name'` variables as
  parameters, `\gset`, `BEGIN`/`COMMIT`): `OrganizationDeactivationHttpIntegrationTest` runs the
  reactivation and owner assignment of `docs/identity-operations.md`, and
  `AccountDeletionHttpIntegrationTest` its data-subject deletion, so that file is a Gradle test
  input.
  A `HEAD` request is checked against the GET operation of its path (same status and headers, no
  body). Under a servlet context path, pass the context path explicitly; it is stripped once and
  the remainder must match a template in full. A JSON body must have the documented top-level
  shape (object or array) before its members are compared, and `String` and `byte[]` bodies get
  the same media-type and schema checks; any other body representation fails.
- Reverse: `OpenApiContractTest` maps every documented non-2xx status to named tests and checks by
  reflection that each is a test method of a `RANDOM_PORT` Spring Boot test. A new documented
  status without a proving test, or a deleted proving test, fails the build. It maps every 2xx
  response documented with a required `Cache-Control: no-store` to the HTTP test that asserts it
  (`NO_STORE_PROOFS`), and fails if another 2xx response with a body lacks `no-store` without an
  explained exception.
- Run-time evidence: a name in the map is not enough. `ContractEvidenceExtension`, registered on
  `AbstractHookRelayIntegrationTest`, records every `<method> <path> <status>` that a passing
  `OpenApiContract` assertion proved for the running test, and after the last test of a class
  fails the class if a successful test the map credits never asserted one of its keys. It relies
  on JUnit running the tests of a class one at a time (the build's default); with `--tests` it
  checks the tests that ran.

Statuses of the private management listener and of webhook receivers are not API responses and
are asserted directly; receiver statuses are proven for `webhooks.eventDelivered` by the transport
tests named in `OpenApiContractTest`.

## Retry parity fixtures (marketing simulation)

The marketing site's simulation engine (`marketing-site/src/sim/`) ports the retry rules of a
released backend and replays parity vectors through its TypeScript tests. The canonical vectors
live in the backend test resources, `src/test/resources/com/hookrelay/delivery/application/`
(maintainer decision 163):

- `retry-scheduler-vectors.json`: `RetryScheduler.nextAttemptAt` over a grid of three policies,
  attempts 1 to the schedule's length plus two, Retry-After hints (none, negative, zero, inside and
  beyond the bound), fractional and boundary failure instants and two cycle deadlines, with the
  jitter draw forced to its lowest and its highest value; it also records the policies (attempt
  cap included) and the SHA-256 of `RetryScheduler.java` and `RetryPolicyProperties.java`. The
  format is the site's own; its `ref` is always `main`, because this copy describes the tree it is
  committed in (the site's copy names its pinned tag).
- `retry-classification-vectors.json`: the error code and outcome of every HTTP status from 100 to
  599 (`TransportResult`) and of the three transport failures the engine simulates
  (`TransportException`). The site does not consume it yet; its `classify` tests are written by
  hand. The `Retried` column of the error codes, which the engine reads from `docs/openapi.yaml`,
  is pinned by `DeliveryErrorCodeContractTest`.

`RetrySchedulerParityTest` (a pure unit test, shard N) regenerates both files in memory with
`RetrySchedulerParityVectors` from the real classes and fails on any byte of difference, replays
every vector through the real `RetryScheduler` under the policies the fixture records
(independently of the generator's grid and rendering), checks that a seeded `Random` lands between
each vector's low and high draw, that the grid still has its 2,470 vectors and covers every parity
case (both boundaries of the deadline clamp, a zero and a positive margin, every kind of
Retry-After, the last retry of the budget and attempts past the schedule) and that the recorded
source hashes are those of the files in the tree. A change to the retry rules, or to either source
file (a comment included), therefore fails the build until the fixtures are regenerated in the
same reviewed pull request. Nothing couples the site to the backend at run or build time.

Regenerate, from `backend/` with JDK 25, after reviewing the rule change:

```bash
./gradlew testClasses
java -cp build/classes/java/main:build/classes/java/test \
    com.hookrelay.delivery.application.RetrySchedulerParityVectors
```

Review the diff of both files: each changed vector is a behaviour change the site will have to
port. Never edit the files by hand, and never change production retry behaviour to make them pass.
A change to the grid (`RetrySchedulerParityVectors`) must be mirrored in the site's generator
(`marketing-site/tools/sim-parity/RetrySchedulerVectors.java`).

The site keeps its own copy (`marketing-site/src/sim/parity/retry-scheduler-vectors.json`, made by
`marketing-site/tools/sim-parity/generate.sh` from the sources at its contract pin), its TypeScript
parity tests and its source-hash tripwires; its copy describes the pinned release, not `main`. When
the site's contract pin (`marketing-site/contract-ref.json`) moves to a new tag:

1. After updating `ref` in `contract-ref.json` and syncing the contract snapshot, regenerate the
   site's copy with its own `generate.sh` (it reads the tag from `contract-ref.json`).
2. Compare it with the canonical copy at that tag, from the repository root; everything but
   `$comment` and `ref` must be equal:

   ```bash
   git show <tag>:backend/src/test/resources/com/hookrelay/delivery/application/retry-scheduler-vectors.json |
     python3 -c 'import json,sys; a=json.load(sys.stdin); b=json.load(open(sys.argv[1])); [d.pop(k) for d in (a,b) for k in ("$comment","ref")]; sys.exit(a != b)' \
       marketing-site/src/sim/parity/retry-scheduler-vectors.json
   ```

   A difference means the two generators' grids diverged: fix the site's generator, not the
   canonical fixture.
3. If vectors changed since the old pin, re-port `nextAttemptAt` in
   `marketing-site/src/sim/engine.ts` and update `marketing-site/src/sim/ported-sources.json` in
   the same reviewed change (the site's tripwire gate requires it).

## Execution-layer suite (`delivery.execution`)

Remediation step R3.5 adds scenarios that run one or two complete delivery engines against one
PostgreSQL schema and the receiver; `docs/PHASE_3_DELIVERY_ENGINE.md` section 10 lists them.

- `AbstractExecutionIntegrationTest` gives every test a fresh schema (migrated to the latest
  Flyway version), an observer pool, a fresh `TlsReceiver`, a random signing key and an
  `ExecutionScenario` for seeding through `EndpointService` and `FanoutStore`. Teardown opens
  every gate the test created, closes the instances, the receiver and the pools, drops the schema
  and fails the test if the captured output shows an integrity violation.
- `EngineInstance.start(id, settings, infrastructure)` builds one engine from the production
  classes with its own pool and `instance-id`. Drive it with `pollOnce()`, `recoverOnce()`,
  `expireOnce()` or `startPolling(delay)`/`stopPolling()`; each runs on the instance's own
  `hookrelay-sched-<id>` thread. Store-level steps use `store()`, and `sendAsWorker(delivery)` sends
  a claimed delivery the way a worker does, on one of the instance's `delivery-worker-N` threads.
  Claims, completions, hand-backs, exceptions and client-side send threads are recorded.
- `InvariantSampler.start(jdbc, poolByOwner)` checks INV-1, INV-2, INV-3 and INV-5 every 20 ms and
  once more on `close()`, which throws the first violation. Use it in `try`-with-resources.
- Short leases belong in store-level calls only (`store().claimBatch(owner, Duration.ofSeconds(1),
  ...)`); the instance's dispatcher claims with its configured lease.

## Failure-injection suite (`resilience`, remediation step R9.1)

`com.hookrelay.resilience` executes the 20 scenarios of audit Appendix A that no earlier step
covered with the required infrastructure, plus the identity scenarios S-A1 to S-A5. The classes
end in `FailureInjectionTest` and carry `@Tag(Tags.FAILURE_INJECTION)`, a marker that selects no
Gradle task: the classes without the e2e tag run in `test` (assigned to shards 1 and 2), and
the identity classes also carry `@Tag(Tags.E2E)` and run in `e2eTest` with the real Keycloak.
Select the suite with

```bash
./gradlew test --tests 'com.hookrelay.resilience.*' e2eTest --tests 'com.hookrelay.resilience.*' --rerun-tasks
```

Rules of the suite, on top of the rules for new tests:

- **Faults.** An outage is `docker pause` of a shared container
  (`testsupport.containers.ContainerPause`, always in `try`-with-resources): the mapped port keeps
  accepting TCP and the server never answers, so clients see a hung server and recovery exercises
  reconnection. A broker-side connection loss is `BrokerConnections.closeAll(vhost)` through the
  RabbitMQ management API; a new connection is listed there only after the broker's next
  statistics emission (5 s), so poll `BrokerConnections.listed(vhost)` first. Keycloak is stopped
  and started with `KeycloakSessions.stopContainer()` and `startContainer()` (same container,
  database and port 18180); a slow JWKS is `testsupport.keycloak.DelayedJwksProxy` in front of the
  real Keycloak.
- **Crashes** are owners that never make their follow-up call (no mark, no finish, no
  acknowledgement); leases are expired with the database clock, never by waiting.
- **No mocks** of `WebhookTransport`, `CloseableHttpClient`, `RabbitTemplate`, `DataSource`,
  `DeliveryStore` or `OutboxStore`; the scenarios use the context's own beans
  (`OutboxPublisher`, `FanoutConsumer`, `DeliveryDispatcher`), stopped and started through their
  lifecycle where a scenario needs it.
- **Duplicates are counted**, never hidden: the tests log one `R9.1 row <n>` or `R9.1 S-A<n>`
  line with the numbers the evidence record cites.
- **Secrets.** Raw API keys, invitation tokens, access and refresh tokens and client secrets are
  never printed: records that hold them override `toString`, and no assertion message carries
  them (`KeycloakSessions` reports status codes only).

## Concurrency and time helpers

- `Races.race(n, operation)` starts `n` threads behind a `CyclicBarrier`, so all of them are ready
  before any of them runs. It returns every result, and the first failure propagates (bounded at
  20 s). `Races.raceOutcomes(n, operation)` returns a `Success` or `Failure` per racer instead of
  throwing, for "exactly one wins" assertions. Teardown is bounded in both: after a timeout the
  unfinished racers are cancelled, the pool is shut down with `shutdownNow()` and termination is
  awaited for at most 5 s, so a stuck racer fails the test instead of hanging the build.
- `BoundedShutdown.stopOrFail(executor, bound, tasks...)` is the teardown for any other executor a
  test starts (use it in `finally`): it cancels the tasks with an interrupt, calls `shutdownNow()`
  and waits at most `bound`, failing the test when a thread is still running (`EngineInstance`
  uses it for its worker pool and scheduler). `stop` returns the result instead, for fixtures that
  report it themselves (`TlsReceiver`, `Races`). Never use `ExecutorService.close()` or an
  unbounded `awaitTermination` in tests: they wait without a bound for a thread blocked where an
  interrupt does not reach.
- `Poll.until`, `Poll.untilPresent` and `Poll.untilEquals` wait for a condition with a bound and
  fail with `"<what> not satisfied after <elapsed>"`. The pause between probes inside `Poll` is the
  only `Thread.sleep` allowed in test code. Awaitility 4.3.0 is also on the test classpath
  (transitively through `spring-boot-starter-test`) and may be used, but the build does not declare
  it.
- `MutableClock` is a thread-safe `Clock` that tests move with `advance(Duration)` and
  `set(Instant)`.
- Documented exception to the no-wall-clock rule: `ConsoleJwksOutageHttpIntegrationTest` waits on
  `Instant.now()` (through `Poll`, never a sleep) for about 60 to 90 seconds, past the 2-second
  JWKS cache and the 1-minute outage tolerance. Nimbus's JWKS cache and outage-tolerant source
  read the system time (`JWKSetBasedJWKSource` passes `System.currentTimeMillis()`, nimbus-jose-jwt
  10.9.1), so no injected `Clock` can move them; the test configures the shortest durations the
  binding accepts instead. Any other wall-clock wait needs its own entry here, with its reason.
- Second exception (remediation step R9.1): `resilience.KeycloakOutageFailureInjectionTest` waits
  on `Instant.now()` (through `Poll`) for about 2.5 seconds, twice, past its 2-second JWKS cache,
  for the same Nimbus reason: scenario S-A1 must show the cached key set serving tokens after the
  cache expired, and the failure counter staying flat once Keycloak is back.
- Third exception (remediation step R9.1): `resilience.DatabaseOutageFailureInjectionTest` holds
  PostgreSQL paused for about 23 seconds, measured on `System.nanoTime()` through `Poll`: the
  pgjdbc socket timeout (3 s in that test) plus Hikari's connection-timeout (2 s) plus
  validation-timeout (3 s) plus the fan-out transaction timeout (10 s) plus a 5-second margin. The
  timeouts that end the wait or could turn the outage into a reject are enforced by pgjdbc, Hikari
  and Spring's transaction manager on real time, so no injected `Clock` can move them; the test
  asserts that the consumer paused at or after the socket timeout and within the first three of
  them plus the margin (13 s), and every probe during the hold asserts that nothing was rejected
  or dead-lettered.

## Tags

`Tags.E2E` (`"e2e"`) marks tests that need the loopback TLS receiver and Docker-backed
infrastructure end to end. All tests live in the one `test` source set; the tag decides which
Gradle task runs them:

| Task | Runs | Floor |
|---|---|---|
| `./gradlew test` | every test except `@Tag(Tags.E2E)` and `@Tag(Tags.BENCH)` (the fast loop) | at least 250 tests |
| `./gradlew e2eTest` | only `@Tag(Tags.E2E)` tests | at least 43 tests |
| `./gradlew check` | both tasks (`e2eTest` runs after `test`), plus formatting and import hygiene | both floors |
| `./gradlew bench` | only `@Tag(Tags.BENCH)` capacity benchmarks; never part of `check` | at least 10 tests |
| `./gradlew testShard1` to `testShard3` | one shard of what `test` runs (see [Test shards](#test-shards)); never part of `check` | per shard, from `backend/test-shards.txt` |

`./gradlew test` alone does not run the end-to-end suite. Run `./gradlew check` before you report
a change as verified.

`Tags.BENCH` (`"bench"`) marks the capacity benchmarks of remediation steps R5.4 and R5.4b
(`com.hookrelay.bench.*Benchmark` and `DispatchThroughputBenchmark`, which reuses the execution
suite's `EngineInstance`). Their timings depend on the machine, so `check` excludes them; the
`bench` task runs them on demand and in the nightly workflow, writes one JSON result per benchmark
to `backend/build/reports/bench/` and is never up to date. The procedure and the approved targets
are in [`docs/capacity/README.md`](capacity/README.md). The harness's own unit tests
(`BenchmarkSupportTest`, `BenchSqlTest`, `ExplainClaimScriptTest`) are untagged and run in `test`.

## Test shards

CI does not run `test` as one task. It runs the same tests in three shards on three runners at the
same time (`test-shard-1` to `test-shard-3` in `.github/workflows/verify.yml`), and `e2eTest` after
shard 3 on its runner. `backend/test-shards.txt` defines the shards:

- `shards 3` comes first. Shards 1 and 2 run exactly the classes listed for them, one fully
  qualified top-level class per line, no patterns. Shard 3 runs every other test class (Gradle
  `excludeTestsMatching` of every listed class). Every class that `test` runs is therefore in
  exactly one shard by construction, and a new class runs in shard 3 until it is assigned.
- `floor K M` is shard K's `minimumTestCount` (the same result gate as every test task: skipped
  tests, failed tests, too few tests and no discovered tests fail the shard) and `floor total M`
  is the floor of the three shards' summed JUnit totals.
- The listed classes are the heavy ones, balanced with the class times of the JUnit XML artifacts
  (the seconds are noted next to each class). Shard 3's job also runs `e2eTest`, so shard 3 holds
  correspondingly less of `test`: with the times of Verify run 48335048627, shards 1 and 2 hold
  about 312 s and 318 s, and shard 3 about 184 s plus `e2eTest`'s 128 s. Shard 1 holds only classes
  that start neither a Spring context nor RabbitMQ; a class's time includes its own setup, except
  that the first Spring class of a job also pays the broker's and the first context's start.
  Rebalance by moving classes between shards 1 and 2 or by listing a class of shard 3 when one job
  runs clearly longer than the others; adjust the floors in the same change (lowering a floor
  needs a justification in the PR).

`backend/build.gradle.kts` registers `testShard1` to `testShard3` from the file; each runs what
`test` runs (e2e and bench tags excluded) narrowed to its shard. Run one shard locally exactly as
CI does, from `backend/`:

```bash
./gradlew clean testShard2
./gradlew clean testShard3 e2eTest
```

`./gradlew test` and `./gradlew check` still run every test in one task; the shards exist for CI.

`python3 scripts/check-test-shards.py` (the `checks` job runs it on every change) is the
completeness guard. It fails when the file is malformed, a floor is missing, a class is assigned
twice, assigned to shard 3, not an existing non-abstract `*Test` class (for example after a
rename), declares a `@Nested` class (Gradle's class filter must name exactly one class) or carries
a class-level e2e or bench tag (no shard would run it). It also fails when a source file declares
JUnit test methods without being named `*Test`, or `*Benchmark` with a class-level
`@Tag(Tags.BENCH)`: Gradle hands every compiled test class to JUnit, which runs any class with
tests whatever its name, so an untagged benchmark would run in shard 3, while the guard finds test
classes by the `*Test` suffix. It then confirms that each test class without a class-level e2e or
bench tag is in exactly one shard. A class-level tag is one on the class or on a superclass in the
test sources (JUnit inherits `@Tag`); such e2e-tagged classes are e2e-only and run only in
`e2eTest`. The `build` job checks the
actual results afterwards (`check-test-shards.py verify-results` over the JUnit summaries each
shard job passes on): no skipped or failed test, every shard at least at its floor, the shards
together at least at the total floor, every listed class run in its own shard, every other class
run in shard 3, every e2e-only class run in `e2eTest`, and no class run in two shards. A class
with only some e2e-tagged methods, such as `TlsReceiverTest`, must run in its shard even though
`e2eTest` also reports it.

## CI gates

These conditions fail the build locally and in CI (`.github/workflows/verify.yml`):

- **A skipped test.** After each test task, the build reads the task's JUnit XML files
  (`build/test-results/<task>/TEST-*.xml`) and fails when any test is skipped, whatever the cause
  (`@Disabled`, a failed assumption, a disabled condition). The failure lists every skipped test.
- **Too few tests.** Each test task declares `extra["minimumTestCount"]` in
  `backend/build.gradle.kts` (`test` 250, `e2eTest` 43: 30 since step A.1 added eight Keycloak
  tests, 43 since step A.9 added the thirteen of `ConsoleKeycloakE2ETest`; `bench` 10). A task that ran fewer tests
  fails with `<task> ran N tests, floor M`. The floors catch accidental filtering; they are not
  exact counts.
  Lowering a floor needs a justification in the PR. A run narrowed with `--tests` (for example
  `./gradlew test --tests 'com.hookrelay.delivery.*'`) waives only the floor for that task; the
  skipped-test gate still applies. The waiver reads the task's own `--tests` filter after Gradle has
  resolved the task name, so abbreviated names (`./gradlew e2eT --tests '…'`) are waived too.
- **No tests discovered.** `failOnNoDiscoveredTests` is set on every test task.
- **Import hygiene.** `./gradlew verifyImportHygiene` (part of `check`) scans every Java file
  under `backend/src` and rejects Jackson 2 core/databind imports, retired Java EE `javax.*`
  imports, and inline fully-qualified `com.hookrelay` class names in code (AGENTS.md section 3.4,
  audit L-16; remediation step R7.4). Import the class and use its simple name. `import` and
  `package` lines, comments (Javadoc `{@link}` included), string literals and text blocks are
  exempt, because a class name there is text, not code; code after the closing `"""` of a text
  block is checked. A line that genuinely needs the qualified name (two same-named classes from
  different packages) ends with `// import-hygiene: allow`.
  The task also enforces package direction (ruling X-09, AGENTS.md section 6, step X-09): a
  production file under `backend/src/main/java/com/hookrelay/common/` may import only
  `com.hookrelay.common` types from the project. Any other `com.hookrelay` import, the root package
  included, fails `check` with "Package-direction violation: com.hookrelay.common must not import
  feature packages" and the offending file and line. Tests are not checked: they are not part of the
  runtime dependency graph, and some deliberately cross the boundary (`HookRelayMetersTest` pins the
  metric vocabulary against `delivery` and `security` constants, ruling X-04; `testsupport`
  fixtures). Inline qualified names of feature-package classes cannot bypass the rule: the naming rule
  above rejects them, and its allow marker is reserved for same-named classes.
  X-09 is resolved: `ApiExceptionHandler`, which imported the exception types of `auth`,
  `delivery.application`, `endpoint.application`, `event.application`, `security` and
  `security.ssrf`, moved unchanged to the feature-neutral package `com.hookrelay.api` (maintainer
  decision 2026-12-03). That package holds the HTTP error contract; it may depend on feature
  exception types and on `common`, and no feature package depends on it (documented in its
  `package-info.java`, not enforced by the build). `Problems` stays in `common` and became `public`
  so the handler can reach it; no response changed, with `ApiStatusContractIntegrationTest`,
  `OpenApiContractTest`, `HttpSecurityIntegrationTest` and `ApiExceptionHandlerTest` (now in
  `com.hookrelay.api`) as the regression guard. New exception types map in
  `com.hookrelay.api.ApiExceptionHandler`, never in `common`.
  Step A.3 adds the console package map of `docs/AUTH_PLAN.md` Section 5.11 (its "must not depend
  on" column, production sources only): `com.hookrelay.console` is a leaf and may import only
  `com.hookrelay.common` and `com.hookrelay.console`; `auth` may not import `organization`,
  `endpoint` or `delivery`; `project`, `endpoint`, `delivery` and `event` may not import
  `organization` (they reach it through the leaf's interfaces, for example `ConsoleMutationGuard`).
  A violation fails `check` with "Package-direction violation of the console package map
  (docs/AUTH_PLAN.md section 5.11)", the rule, and the file and line. Later steps add the rows of
  the packages they create. Step A.6 adds the "listener interfaces only" edges of `organization`:
  from `endpoint` and `delivery` it may import `endpoint.application.EndpointMutationListener` and
  `delivery.application.DeliveryMutationListener` (with their nested types) and nothing else, so
  the console audit of endpoint and replay mutations cannot grow into a dependency on those
  packages' services or stores.
- **Documentation placeholders.** `python3 scripts/check-docs-placeholders.py` rejects unfilled
  template tokens (a line that is only an `UPPER_SNAKE` word), mustache-style template
  expressions, to-do and fix-me markers, personal home-directory paths, filler text and relative
  links or images whose target file does not exist in the README files, `AGENTS.md`,
  `CONTRIBUTING.md`, `HOOKRELAY_OVERVIEW.md` and `docs/**/*.md`; the script's docstring lists the
  exact rules. It enforces the mechanical part of
  [`docs/VERIFICATION_POLICY.md`](VERIFICATION_POLICY.md). Fenced code blocks and HTML comments are ignored. A
  line that must keep such text carries `<!-- docs-lint: allow -->`; use it rarely and explain
  why next to it. The remediation master plan, which no step may modify, quotes these patterns
  and is exempt from the path, template-expression and marker rules only (`RULE_EXEMPTIONS` in
  the script).
- **Stack-version drift.** `python3 scripts/check-stack-versions.py` compares the
  `AGENTS.md` section 2 table and `docs/stack-versions.md` with the versions the build pins and
  fails on any difference, on disagreeing copies of one pin (for example two image tags), and on a
  pin that has no `docs/stack-versions.md` row.

- **Brand registry.** `python3 scripts/build-brand.py --check` fails when an output of the brand
  registry ([`brand/README.md`](../brand/README.md)) differs from a fresh build (the docs-site,
  dashboard and marketing-site brand modules, `Brand.java`, the local realm and the design-token outputs), after the
  token gates (types, aliases, both themes, every contrast pair in both themes, no brand string in
  a token file). `python3 scripts/check-brand.py` is the repository-wide brand check: the product
  name or domain in any spelling in a customer-visible root (`brand/check-scope.json`) outside the
  generated outputs, the reasoned skips and the frozen or migrating identifiers of
  `brand/frozen-identifiers.json` fails, as do email name defaults that differ from the registry, a docs site `launched` flag that
  differs from `indexing.docs` and a sending subdomain in `deploy/bin/deploy.sh` that differs from
  `senders.subdomain`.
  `python3 scripts/build-brand.py --rehearse` builds every output and the rendered beta realm from a
  sentinel brand and fails on any leftover of the current one. All three run in the `checks` job;
  the docs site's and the marketing site's own rebrand tests build each site with a sentinel brand in its gates.
- **Keycloak realm policy.** `python3 scripts/check-keycloak-realm.py` checks both realm files
  (`deploy/keycloak/realm/hookrelay-realm.json` and the local
  `config/keycloak/hookrelay-realm.local.json`) against the realm rules of step A.1: PKCE S256 and
  the custom client profile only, no implicit or password grant, exact redirect and post-logout
  URIs, `basic` in the dashboard client's scopes, brute-force protection, token lifetimes, email
  verification (local exemption), required actions, the least-privilege service account, no
  secret values, the display names from the brand registry, and no drift of the local file beyond
  its exemptions. It also allowlists the
  realm's top-level keys and each client's keys, refuses identity providers, components,
  authentication flows, every `*Flow` binding and client-scope definitions by name, allows no
  protocol mapper beyond the dashboard's audience mapper, and bounds the client-level
  `client.session.*` lifetimes by the realm's (no `client.offline.session.*` value).

- **Configuration hygiene.** `python3 scripts/check-config-hygiene.py` refuses test-only flags
  (`scheduling-enabled: false`), the `local` profile, unsafe Actuator exposure, error-detail and
  health-detail values and the Tomcat de-hardening values in `application*.yml` (except
  `application-local.yml`) and in every deployment file under `deploy/`, and a `hookrelay.*` key
  of `application.yml` that [`configuration.md`](configuration.md) does not name (remediation
  step R8.1).

- **Test shard plan and results.** `python3 scripts/check-test-shards.py`, the `build` job's
  results check (see [Test shards](#test-shards)), and `python3 scripts/verify-dashboard-e2e.py --check-shards`
  for `frontend/e2e-shards.txt`.

The `checks` job runs these scripts from the repository root, their unit tests with
`python3 -m unittest discover -s scripts -p 'test_*.py'`, the Postman collection lint, the
cloud-init schema check and the Gradle verification tasks of `check` that are not tests
(`spotlessCheck`, `verifyImportHygiene`); it also validates the alert rules and the Prometheus and
Alertmanager configuration with the pinned `promtool` and `amtool` (skipped for a
documentation-only pull request, like the Gradle steps). Each shard job uploads its JUnit XML as
`junit-xml-shard-1` to `junit-xml-shard-3` (shard 3's includes `e2eTest`) and its
`backend/build/reports/` (test reports and the plan evidence of the EXPLAIN gates) as
`test-reports-shard-1` to `test-reports-shard-3`, kept 14 days, so test totals in a verification
record can be checked against the artifacts: the three shards' totals add up to what `test` runs.

### Required checks and the build job

Branch protection requires `build`, `dependencies` and `static-analysis`. `build` is an aggregator:
it needs every part below, runs even when one of them failed (`always()`), and fails unless each
of them succeeded and the shards' results pass the check above. A cancelled or skipped part fails
it too, except for a documentation-only pull request and the jobs that the dashboard-only and
documentation-site-only classes skip ([below](#dashboard-only-and-documentation-site-only-pull-requests)).
The parts:

- `changes`, `gradle-dependencies` (see [Caches](#caches)), `checks` and the three shard jobs.
- `sbom`: the application SBOM (`cyclonedxBom`) on a runner of its own, at the same time as
  `images`; its reports go to the artifact `package-reports`. Until 2026-12-16 it ran in `images`
  beside the five builds, where its Gradle competed with the backend image build for the runner's
  four CPUs.
- `images`: every image of the run is built once, here, and the five builds run at the same time,
  each build's log printed in a group of its own: the image built from source with strict
  dependency verification (its Gradle seeded with the restored dependency cache; see
  [Caches](#caches)), the dashboard image `hookrelay-frontend:local`, the PostgreSQL image,
  the Keycloak image and the Newman test tool, under a 20-minute step deadline (below the job's 30),
  so the `always()` upload of the build logs as `image-build-logs` (7 days) still runs after a hung
  build. No Gradle runs on the runner and no jar is built there, because the image build's own
  `bootJar` is the jar that ships. Then the dashboard image's contract and the build-context test
  `scripts/test_frontend_build_context.sh`; `scripts/ci-images.py save` records the five image IDs
  as a job output and saves the images as the artifact `e2e-images`.
- Four jobs that need `images` and run in parallel. Each downloads `e2e-images` and runs
  `scripts/ci-images.py load` with the images it uses (`--image`). The script fails unless the
  artifact holds exactly the five recorded images with their recorded archive names, IDs and
  readable non-empty archives, and every image the job names is one of them. It then loads only
  those images, failing on any gunzip or docker load error, and requires each loaded image to have
  its recorded ID:
  - `image-smoke` (backend and Newman images, with the pinned Temurin 25.0.5+8 for the `keytool`
    of `verify-compose.py --e2e`): the Compose smoke tests with Newman and the observability
    profile. Newman's JUnit XML is in the artifact `image-smoke-reports`.
  - `image-topology` (the four stack images): the nftables parse, the PostgreSQL image's CA bundle
    and pgBackRest TLS check, then `verify-compose-prod.py --live`, which checks the beta topology
    statically first (it stops on a failure) and then live.
  - `image-scans` (all five images): every Trivy gate, with the Trivy database cache: the
    application image, the Newman image and the repository's secrets, the PostgreSQL, Keycloak and
    dashboard images (the dashboard's under the report name `frontend`, with
    `scripts/check-frontend-sbom.py`), and the third-party deployment images. It puts
    `package-reports` back into `build-and-image-reports` (it needs `sbom` for that artifact only:
    its scans run whatever `sbom`'s result, and `build` fails on a failed `sbom`). When `images`
    fails, `image-scans` is skipped and `build-and-image-reports` is not uploaded at all;
    `package-reports` (uploaded by `sbom` with `if: always()`) and `image-build-logs` (each image
    build's log, also after a failure, timeout or cancellation) are then the evidence.
  - `frontend-e2e` (the four stack images, with the same pinned Temurin; step F.3: a matrix over each
    browser of `frontend/playwright.config.ts`, Chromium and Firefox, and each shard of
    `frontend/e2e-shards.txt`, each on its own runner with its own stack; each loads `e2e-images`,
    checks the same image IDs and runs `scripts/verify-dashboard-e2e.py --project <browser> --shard <n>`,
    the Playwright suite of `frontend/e2e/` from the digest-pinned Playwright image against the beta
    topology with the real Keycloak, running the `backend-401` phase only on shards whose spec files
    declare `@backend-401` tests; expected-test count, JUnit spec suites check and log-secret scan
    apply per browser shard; fail-fast is off; reports in the artifacts
    `frontend-e2e-reports-<browser>-shard-<n>`). For a matrix job, GitHub's contexts reference says only that
    `needs.<job_id>.result` "returns the result for the whole job, not individual matrix
    configurations"; that the whole job is `success` only when every matrix leg succeeded is
    GitHub's observed behaviour, not a documented rule. `build` fails closed either way: it
    requires exactly `success`, so any other aggregate (`failure`, `cancelled`, `skipped`) fails it.
- `frontend` (the dashboard's
  `npm ci --ignore-scripts`, `npm audit signatures`, `npm ls --all`, lint, type check, unit tests,
  build, the built standalone server against a fake realm and console API (`npm run test:standalone`),
  audit gate, lock-file inventory, `scripts/check-frontend.py` and generated-types freshness;
  [frontend/README.md](../frontend/README.md)) and `static-analysis-typescript` (CodeQL
  `javascript-typescript`; a job of its own because CodeQL's build mode is per job, and required
  through `build` so the required check names stay unchanged).

### Documentation-only pull requests

On `pull_request` only, the `changes` job diffs the test merge commit against its first parent
(`git diff --name-only --no-renames HEAD^1 HEAD`) and `scripts/classify-changes.py` decides
whether every changed path is a Markdown file that no build, test, image, smoke test or scanner
reads: a Markdown file at the repository root, under `docs/`, or `frontend/README.md` or
`infrastructure/README.md`, except the Gradle test inputs `docs/receiving-webhooks.md`,
`docs/observability.md`, `docs/identity-operations.md` and `docs/runbooks/`. For such a pull request the `gradle-dependencies`,
shard, `images`, `image-smoke`, `image-topology`, `image-scans`, `frontend`, `frontend-e2e`, `static-analysis-typescript`, `dependencies`, `static-analysis` and `osv-lockfile` jobs are skipped by their
conditions, which GitHub reports as successful for a required check, and `checks` runs only the documentation
checks and the script tests (which read the real documents); `build` then requires exactly that.
Every other path, an empty or failed classification, and every other event (`push` to `main`,
`schedule`, `workflow_dispatch`, and `workflow_call` from Release) run every job, except for the
narrower classes below, which skip a few jobs of a pull request that is not documentation-only.

### Dashboard-only and documentation-site-only pull requests

Two narrower classes of `scripts/classify-changes.py` (outputs of the `changes` job, again only on
`pull_request`) skip the jobs that provably read none of a change's paths, for a change that is not
documentation-only. A path counts towards a class only when it is documentation-only (above) or lies
under the class's directories; any other path, the old path of a renamed file included, an empty
list and a failed classification leave the class false, and every other event sets both to false.

- `frontend_or_docs_site_only`: every changed path is documentation-only or under `frontend/` or
  `docs-site/` (a dashboard change, a Dependabot update of either lock file, a change of the site's
  components or checks). The three shard jobs are skipped, and with them `build`'s results check:
  no Gradle task and no backend test reads either directory. `gradle-dependencies`, `checks`,
  `images` and every job on its images, both CodeQL jobs, `dependencies` and `osv-lockfile` run.
- `docs_site_only`: every changed path is documentation-only or under `docs-site/`. Also skipped:
  `frontend`, `frontend-e2e`, `image-smoke` and `image-topology`. None of their scripts (and none of
  the repository scripts those load), the dashboard's sources or the deployment, Postman and
  configuration files reads `docs-site/`, and no image is built from it. `images`, `image-scans`
  (whose secret scan reads the whole repository), the docs-site gates and `docs-site-quickstart` run.

Every documentation-only change is of both classes and every `docs_site_only` change is
`frontend_or_docs_site_only`. `build` requires exactly the skips of the change's class and success
for everything else, so a job skipped without its class, or one that failed or was cancelled, fails
it. The safety of both classes is tested, not assumed: `scripts/test_classify_changes.py` scans
`backend/` (its tracked sources, resources, build scripts and Dockerfile, outside Java and Kotlin
comments) for a path to `frontend/` or `docs-site/`, and the skipped jobs' scripts, the scripts and
modules they name or import, `frontend/`, `deploy/`, `postman/`, `config/` and the repository
root's other files for a path to `docs-site/` (a mention in a comment counts), and it checks that
the images job's build step does not name the site. A change that makes one of those read the other directory fails those
tests; widen the class's rule in the classifier or stop the read before they pass again.

Two site classes keep a change documentation-only for those jobs and still run a site's gates: a path
under `docs-site/src/content/` or `docs-site/samples/` sets `docs_site` (the `docs-site` job), and a
path under `marketing-site/src/content/` sets `marketing_site` (the `marketing-site` job, which calls
`marketing-site-gates.yml`, step MW.2 of the marketing website plan); both also run CodeQL. Every full
run includes both sites' gates, and `build` requires them except under Release. The marketing gates
also follow their shared inputs (`MARKETING_SITE_INPUTS` in `scripts/classify-changes.py`: the brand
registry `brand/`, the docs-site manifest, lock files and script library, the npm audit
gate, the site's SBOM and secret-scan scripts and its workflow).

### Caches

The `gradle-dependencies` job runs first (after `changes`, skipped for documentation-only pull
requests): it restores `~/.gradle/caches/modules-2` (downloaded modules and their metadata only),
keyed by the lockfiles, the version catalog and `gradle/verification-metadata.xml`, and, when the
key was not restored exactly, runs `./gradlew resolveDependencies` and saves the cache. That
task downloads every artifact of the project's resolvable configurations and the formatter that
Spotless resolves only when it runs; any invocation resolves the buildscript and settings
classpaths. When the key was restored exactly, the job stops after the restore: only this job saves
an entry of the prefix, and only after that task succeeded for the same key, so the entry already
holds every dependency, and each Gradle job verifies what it uses against the verification metadata
(below). That takes about half a minute off the start of every Gradle and image job. The job then
no longer resolves every configuration: a change of `build.gradle.kts` without a lock-file change
keeps the key, and the full graph is resolved by the required `dependencies` job
(`dependencyCheckAnalyze`) on every run. Every other Gradle job needs this job and restores its entry, so a cold run sends one
job's requests to Maven Central, not six jobs' at the same moment (run 47593101432 failed with
HTTP 429 that way). With only that warm-up in an empty Gradle home, each CI job's Gradle
invocation passes with `--offline`. A pull request's cache entry is scoped to its merge ref and
cannot replace `main`'s; a pull request without an entry of its own starts from `main`'s.

Gradle verifies cached artifacts against the verification metadata on every build. The local
build cache that `backend/gradle.properties` enables (`~/.gradle/caches/build-cache-1`) is never
cached, so no task output, test results included, comes from an earlier run; every job starts
from a clean checkout. Docker layers are not cached: the BuildKit cache backend for GitHub Actions
needs actions that the repository has not admitted, and every image is built from source on every
run, once, in the `images` job (the backend image with the dependency seed described below);
`image-smoke`, `image-topology`, `image-scans` and `frontend-e2e` load those images from the run's artifact `e2e-images` and check their image IDs instead of
building them again.

#### The backend image build's dependency seed

`docker build` cannot see the runner's `~/.gradle`, so before this seed the backend image build
downloaded every dependency and plugin from Maven Central and the Gradle Plugin Portal again on
every run, and the `images` job was the one CI Gradle build that the warm-up did not shield: run
48635295532 (attempt 1) of PR #73 failed there with HTTP 429 and "Did not resolve ... which is
part of the dependency lock state"; its re-run passed.

- **Seeded (`verify.yml`, job `images`).** Right after restoring the cache, before any Gradle run
  on the runner, [`scripts/gradle-seed.sh`](../scripts/gradle-seed.sh) copies
  `~/.gradle/caches/modules-2` to `$RUNNER_TEMP/gradle-seed/modules-2` without its `*.lock` and
  `gc.properties` files (Gradle's documented way to reuse a module cache:
  https://docs.gradle.org/9.9.4/userguide/dependency_caching.html, "Copying and reusing the
  cache"). A copy, because the SBOM's Gradle run writes to the live cache while the images build.
  The backend build gets it with `--build-context gradle-seed="$RUNNER_TEMP/gradle-seed"`
  (BuildKit named contexts; the ubuntu-24.04 runner has Docker 28 and Buildx 0.39).
  `backend/Dockerfile` declares `FROM scratch AS gradle-seed`, an empty stage that the named context
  replaces, and bind-mounts it read-only for one `RUN`, which copies only `modules-2` into the
  build user's Gradle home and then runs `./gradlew dependencies`. The build cache, transforms and
  compiled build scripts are never part of the seed, so the jar is still compiled and packaged
  inside the image from the copied sources; anything the seed lacks (an older entry restored by
  `restore-keys`) is downloaded as before. The seed is about 150 MB (1,458 files in a seed built
  locally on 2026-12-11; the CI cache entry was 119 MB compressed) and goes from the runner's disk
  to its own Docker daemon; nothing is uploaded. A seed holding anything but regular files and
  directories (a symlink, for example) fails the image build before anything is copied, and
  `scripts/gradle-seed.sh` refuses to write one.
- **What still checks it.** Gradle verifies every artifact file it resolves, jars and the POM or
  Gradle module file it reads, against `gradle/verification-metadata.xml`, whether the file came
  from the network or from the cache: a seeded jar or `.module` file with one changed byte fails
  the image build with "Dependency verification failed" (shown locally on 2026-12-11, see below).
  `verification-metadata.xml` has no trusted-artifact, also-trust or trusted-key rule, so every
  file needs its own checksum entry.
- **Residual risk: the parsed descriptor store.** Gradle does not re-verify its parsed descriptors
  (`metadata-2.107`) against the POM and module files on later builds; a locally tampered
  descriptor that asked for another `commons-compress` version was used, and the lock still
  resolved the locked 1.27.1. A tampered descriptor in the seed therefore cannot add a module or
  version that is not locked (locking adds every locked version as a `strictly` constraint and
  fails on a version mismatch, a missing module or an extra one:
  https://docs.gradle.org/9.9.4/userguide/dependency_locking.html), and cannot bring in a file
  without its own checksum entry (verification fails). It can, however, choose which
  already-verified files of a locked module reach the build, because locking checks module
  versions, not files: drop a locked module's jar, swap in another verified file of the same module
  (its sources jar or another classifier), or point a module at another locked module. That could
  silently change Spring Boot's class-presence auto-configuration in the CI image. The plugin
  classpath is bounded the same way (the buildscript classpath is locked; settings apply no
  plugins); the one unlocked resolution, the Spotless formatter's detached configuration, runs only
  on runners and predates this change. The risk is accepted because seeded images are only tested
  and scanned in CI and never shipped (the release image is built unseeded, below), and only a
  trusted ref (`main`, a tag) or the same pull request can write the entry a run seeds from. The
  rest of the run's Gradle jobs already place the same trust in the restored cache.
- **Who can write it.** Only `gradle-dependencies` saves the Gradle cache, on any event (pull
  requests included) whose key was not restored exactly; a pull request's entry is scoped to its
  merge ref, so a pull request can seed only its own runs, never `main`'s or a tag's.
  No step of `images` other than the copy touches the seed, nothing downloads it as an artifact,
  and no job gains `actions: write`.
- **Not seeded.** The release image (`release.yml`) is built from an empty Gradle home with no
  cache, so the shipped jar depends on no CI cache entry; there
  [`scripts/docker-build-ci.sh`](../scripts/docker-build-ci.sh) retries only a build whose Gradle
  dependency resolution failed with HTTP 429 (a "Could not GET" line followed by Gradle's "Received
  status code 429 from server: Too Many Requests"), five attempts after 60, 120, 240 and 240 s
  (the delay doubles and is capped at 240 s) with a quarter's jitter either way (no wait over
  300 s, at most 825 s in all, under a quarter of the release job's 60 minutes), never one whose
  log reports a dependency verification failure, and every other failure exits with docker's own
  status. A release run that still fails with the 429 is re-run on the same tag
  ([release-process.md, Re-running a release](release-process.md#re-running-a-release)). The
  release's own Verify run is a normal run, so its Postman, Playwright and Trivy evidence comes
  from the seeded images of its `images` job (seeded from the tag's or `main`'s cache entry); the
  `release` job then rebuilds the backend image unseeded and runs its own Trivy gate and
  `scripts/verify-compose.py --e2e` on that image, and no job of `release.yml` may load, retag or
  reuse Verify's images or outputs. The nightly restore
  drill also builds unseeded, so CI keeps proving that a plain `docker build backend` works.
- **Why not only a retry.** Gradle 9.9.x already retries a 429 itself (three attempts, 1 s and
  2 s back-off, read from the distribution's `NetworkOperationBackOffAndRetry`; its
  `org.gradle.internal.network.retry.*` properties are internal, not a public API), and once a
  request has failed it disables the repository for the rest of the build ("Repository Gradle
  Central Plugin Repository is disabled due to earlier error" in run 48635295532). A
  retry of the image build would wait and send all of its requests again; the seed removes them.
- **Pinned by tests.** `scripts/test_ci_cache_workflows.py` (`GradleSeedWorkflowTest`,
  `GradleSeedDockerfileTest`, `DependencyVerificationTest`) fails when the seed comes from another
  key, an artifact or a second writer, when Gradle runs before the copy, when a job other than the
  warm-up saves the Gradle cache, when the release takes a cache or seed, when any job of
  `release.yml` besides the call of `verify.yml` reuses what Verify built (`e2e-images`,
  `ci-images.py`, `docker load`/`import`, a `download-artifact` or `gh run download`, a
  `hookrelay-*:local` tag, `needs.*.outputs`), when the Dockerfile takes more than `modules-2`,
  accepts a symlink in the seed or takes the jar from anywhere but its own `bootJar`, and when a
  build file, workflow or the verification metadata weakens verification or locking
  (`--dependency-verification off|lenient`, `-F`, `org.gradle.dependency.verification`,
  `--offline`, `--write-verification-metadata`, `--write-locks`, `--update-locks`,
  `LockMode.LENIENT`, `ignoredDependencies`, `<verify-metadata>false`, a `<trusted-artifacts>`,
  `<trust>`, `<also-trust>`, `<trusted-key>` or `<ignored-key>` rule, the metadata kept out of the
  build context). `scripts/test_gradle_seed.py` and `scripts/test_docker_build_ci.py` test the two
  scripts.

Verified locally (2026-12-11, Docker 29.9.3, BuildKit 0.34.2, arm64): with a seed written by
`scripts/gradle-seed.sh` from a fresh Gradle home filled by `./gradlew resolveDependencies`, the
build stage built with `docker build --network none --target build` (the Wrapper distribution
supplied from the host by a test-only copy of the Dockerfile, because this workstation's builder
cannot download through the TLS-inspecting proxy), so every dependency came from the seed; a seed
with one changed byte in `spring-core-7.0.10.jar`, in `spring-boot-gradle-plugin-4.1.2.module` or
in `jsr305-3.0.2.pom` failed it with "Dependency verification failed", and a seed with a symlink
inside `modules-2`, or with `modules-2` itself a symlink, failed it with "is not a regular file or
directory; refusing the seed". Only CI shows the seeded
build on the runner, its timing and its log line `gradle-seed: N files copied`.

`scripts/gradle-ci.sh` runs every CI Gradle invocation. It retries only a build that failed with
HTTP 429 from a dependency repository or a transient NVD API error (`429`, `502`, `503`, `504` or
`NVD Update Failed: attempted to retrieve`), at most five attempts, after 10, 20, 40 and 80 s, each
with a random jitter of up to a quarter of the delay, so the waits add up to at most 187 s.

#### NVD and Trivy database caches

Dependency-Check's H2 database (`~/.cache/hookrelay/nvd-data`, cache prefix `nvd-db-v1-`) is
refreshed live by [`scripts/nvd-refresh.sh`](../scripts/nvd-refresh.sh), the one sequence that both
refresh sources run: it removes the restored stamp, runs `dependencyCheckUpdate` with `NVD_API_KEY`
and `HOOKRELAY_DEPENDENCY_CHECK_AUTO_UPDATE=true`, then stamps `odc.mv.db` and verifies it with
`scripts/nvd-cache.py verify --max-age-hours 1` (`hookrelay-nvd-meta.json`: SHA-256, size, UTC
time). The Gradle update task sets `nvd.validForHours=0` so even a recently checked database
requires a fresh NVD check before the timestamp is renewed. The cache is saved only when all
three steps pass. The refresh sources are:

- every push to `main`: the `dependencies` job of
  [`.github/workflows/verify.yml`](../.github/workflows/verify.yml) refreshes, saves the entry, and
  then runs `dependencyCheckAnalyze --rerun-tasks` with `HOOKRELAY_DEPENDENCY_CHECK_AUTO_UPDATE=false`
  against exactly the database it has just updated. Update and scan are separate steps, so a
  CVSS >= 7 finding still fails the job but does not cost the save of a good database;
- [`.github/workflows/nvd-refresh.yml`](../.github/workflows/nvd-refresh.yml), every 6 hours
  (`13 */6 * * *`) on `main`, as the backstop for quiet periods, and on manual dispatch.

Every other event that is not a pull request (`workflow_call` from Release on a tag, `schedule`,
`workflow_dispatch`) refreshes and scans the same way but saves nothing. A pull request restores
entries of its merge ref, its base branch and `main`
([GitHub, "Restrictions for accessing a cache"](https://docs.github.com/en/actions/reference/workflows-and-actions/dependency-caching#restrictions-for-accessing-a-cache)),
and no workflow saves the `nvd-db-v1-` or `trivy-` prefixes on any ref but `main`, so an entry of a
tag would serve no pull request. A stacked pull request whose base is not `main` finds no entry of
these prefixes on its base branch either and restores main's, which the same 24-hour age check
gates. Release therefore still scans
with NVD data updated in the same run. A pull request runs no update: it restores main's newest
`nvd-db-v1-` entry, verifies it fail-closed with `scripts/nvd-cache.py verify --max-age-hours 24`
and runs `dependencyCheckAnalyze --rerun-tasks` with `HOOKRELAY_DEPENDENCY_CHECK_AUTO_UPDATE=false`.
Both paths keep the gates of `backend/build.gradle.kts`: `failBuildOnCVSS = 7.0F` and
`failOnError = true`.

The trade-off: a pull request scans against NVD data up to 24 hours old, so it can miss a CVE
published since the last refresh; the live scan of the push to `main` that follows the merge
catches it. When NVD is unavailable for more than 24 hours, no refresh succeeds, the newest entry
ages past 24 hours and every pull request's `dependencies` job fails closed as stale. The remedy is
a manual run of `nvd-refresh.yml` on `main` once NVD answers again (or the next push to `main`);
never raise `--max-age-hours`.

Trivy's databases (`~/.cache/hookrelay/trivy`, prefix `trivy-Linux-0.76.2-`) are saved by the
`image-scans` job only on a push to `main`, still even when a scan fails; pull requests restore main's
newest entry and never save one (a merge-ref entry of about 1 GB would serve only re-runs of that
pull request), and Release restores without saving. Trivy 0.76.2 decides freshness itself: it
downloads the vulnerability database again when the restored one is past the `NextUpdate` in its
metadata, unless it was downloaded within the last hour, and the Java database when it is past its
`NextUpdate` and was downloaded more than a day ago (`pkg/db/db.go` and `pkg/javadb/client.go` at
the v0.76.2 tag); a failed download fails the scan. So a pull request after a quiet day on `main`
downloads instead of reusing the cache: slower, never staler than before.

After the saves of a push to `main`, the `cache-prune` job of `verify.yml` (which needs the two
jobs that save, `dependencies` and `image-scans`; and the `prune` job of `nvd-refresh.yml` for its
own save) runs
[`scripts/ci-cache-prune.py`](../scripts/ci-cache-prune.py). For each prefix it lists main's
entries, keeps the two newest (the one just saved included) and deletes older entries whose key is
the prefix followed by `<run id>-<run attempt>`. It deletes nothing when the just-saved entry is not
listed, never deletes an entry newer than that one, and never touches another prefix or ref. A
failed list or delete request is a warning, never a failure: pruning is hygiene, not a gate. The
two prune jobs are the only jobs with `actions: write`; every other job keeps `contents: read`, and
Release grants `actions: write` to its call of `verify.yml` only because a called job may not
request more than its caller grants (the job is skipped on a tag). Entries scoped to a pull request's
merge ref are not deleted from `main`; GitHub removes an entry not accessed for 7 days, and evicts
least recently used entries above the repository's 10 GB limit.

`backend/build.gradle.kts` also sets `nvd.delay` to `750` ms and `nvd.maxRetryCount` to `30` (with
`HOOKRELAY_DEPENDENCY_CHECK_DATA_DIR` and `HOOKRELAY_DEPENDENCY_CHECK_AUTO_UPDATE` overrides) so
`NvdApiRetryStrategy` backs off over roughly three and a half minutes rather than exhausting retries
immediately when `delay` is zero. The `osv-lockfile` (OSV-Scanner) and `image-scans` (Trivy) security
gates remain independent of the NVD cache.

## Rules for new tests

- Name every test method `givenX_whenY_thenZ` and structure its body with `// Given`, `// When`
  and `// Then` comments.
- Use `@ParameterizedTest` for variations of one rule. Group tests with section-header comments.
- Do not use `@Disabled`, assumptions or skip conditions. A test that cannot run must fail.
- Do not sleep for a fixed time. Use `Poll`, Awaitility, an injected `Clock` or `MutableClock`.
- Do not call real external hosts. Use `receiver.test` through the test resolver.
- Use synthetic data only. Never use real credentials or customer payloads.
- Assert API response statuses through `OpenApiContract`, and document any new status in
  `docs/openapi.yaml` with a proving test in `OpenApiContractTest`.
