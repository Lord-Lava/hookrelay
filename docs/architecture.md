# Architecture decisions

Mermaid diagrams of the architecture and of every implemented flow, drawn from the code these
decisions govern, are in [diagrams/](diagrams/README.md).

## ADR-001: Start as a modular monolith

The first backend is one Spring Boot deployable with domain packages. Separate deployment units are deferred until independent scaling or operational isolation is justified.

## ADR-002: PostgreSQL is the source of truth

Events, idempotency fingerprints, outbox state, endpoint configuration, delivery state, and attempt history are persisted in PostgreSQL. RabbitMQ transports work; it is not the only durable record of a customer event.

## ADR-003: Transactional outbox

The event row and outbox row are committed atomically. An outbox publisher claims one row at a time with `FOR UPDATE SKIP LOCKED`, sets an expiring lease, commits, publishes a persistent JSON AMQP message outside the transaction, waits for correlated publisher confirms, and marks the row published. A process crash after broker acceptance but before marking the row published can produce a duplicate. Consumers must deduplicate by stable event ID.

**Amendment (remediation step R5.1a, 2026-12-01).** The publisher no longer claims one row at a time. It claims a batch of up to 25 due rows in `(available_at, created_at)` order with `FOR UPDATE SKIP LOCKED` through a matching partial index, commits, sends the batch on one channel with a correlated confirm per message, waits for all confirms against one deadline, and marks the confirmed rows in one statement under the same owner fence; expired leases are recovered by a separate statement. The guarantees above are unchanged: atomic event and outbox commit, no broker I/O inside a database transaction, at-least-once publication. ADR-021 records the design.

## ADR-004: At-least-once, not exactly-once

The product contract will be at-least-once webhook delivery. Exactly-once delivery across an external HTTP receiver cannot be guaranteed. HookRelay exposes stable event IDs and recommends idempotent receiver handling.

## ADR-005: Tenant identity comes from credentials

The ingestion API resolves project and organization from the API key. The caller cannot choose another tenant by sending an organization/project ID. All new tenant-owned queries must be scoped to the authenticated identity.

## ADR-006: Keep broker DLQ separate from product DLQ

The RabbitMQ dead-letter queue is for broker-level consumer rejection/expiry. The customer-visible delivery DLQ will be a PostgreSQL-backed domain feature that records final delivery failures, response metadata, replay state, and audit history.

**Amendment (remediation step R5.2, 2026-12-01).** The broker DLQ is bounded by the RabbitMQ policy `hookrelay-dlq` (10,000 messages, oldest dropped first, 7-day message TTL; values approved by the maintainer on 2026-12-02), so it is not a durable record: fan-out rejections become durable PostgreSQL records in remediation step R5.5. ADR-021's addendum records the policy.

**Amendment (remediation step R7.4, 2026-12-03).** The customer-visible delivery DLQ exists: a
delivery that cannot be delivered ends `DEAD_LETTERED` in PostgreSQL with its reason code, cycles
and attempts (ADR-018), tenants list dead letters with `GET /v1/deliveries?status=DEAD_LETTERED`
(ADR-023) and replay one into a new audited cycle (ADR-020). The broker DLQ still only holds
rejected fan-out notifications, each also recorded in `fanout_rejections` (R5.5, ADR-013).

## ADR-007: Runtime and framework baseline

Use Java 25 LTS and the Spring Boot 4.1, Gradle 9.9, PostgreSQL 18 and RabbitMQ 4.4 lines (initial baseline verified 2026-11-13). Compile and run with the same Java major version. Spring Boot's BOM owns the versions of Spring Framework, Jackson, Micrometer, Flyway, pgJDBC, and other managed dependencies. See `docs/stack-versions.md` for current patch-level evidence, build plugins, checksums, and official references. Update deliberately after compatibility review and all checks.

## ADR-008: Registration DNS policy and transaction boundaries

Endpoint URLs permit HTTPS on port 443, without credentials, fragments or IPv6 zone identifiers.
Literal parsing uses Java 25 `InetAddress.ofLiteral`; hostnames are resolved once and every answer
must pass the public-address policy. Special-use IPv4 ranges and non-global IPv6 ranges are denied.
DNS failures, mixed public/private answers, timeouts and resolver saturation fail closed with generic
client errors. Production resolution has four workers, a 16-request queue and a two-second caller
deadline. The platform resolver may ignore cancellation; bounded workers prevent unbounded growth.

Creation and URL updates perform DNS validation before opening their write transaction. The
registration policy is not a connection-time guarantee. There is no outbound delivery client yet;
Phase 3 must pin every connection to a validated address, preserve TLS hostname verification and
disable redirects. See the Java 25 InetAddress API for literal versus hostname resolution semantics:
https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/net/InetAddress.html

**Amendment (remediation step R7.4, 2026-12-03).** The outbound delivery client exists and meets
the three requirements above at connection time: every DNS answer is validated again, the
connection is pinned to a validated address, TLS verifies the original hostname, and redirects are
not followed. ADR-026 records the transport decisions.

## ADR-009: Endpoint mutation serialization and URL identity

Endpoint metadata updates, enable/disable, rotation and subscription mutations serialize on the
project-scoped endpoint row. DNS work completes before acquiring this lock. Metadata SQL never
rewrites encryption columns; rotation updates only encryption fields. Subscription repository
writes also require an explicit project predicate. Concurrent PUT requests return one created
subscription and subsequent existing responses, without treating uniqueness violations as 500s.

URL identity normalizes HTTPS scheme, host case/trailing dot, default port and empty path, while
preserving path/query case and escaped bytes. V5 normalizes existing URLs and replaces the old
whole-URL case-insensitive index. Before a large deployment, inspect equivalent URLs and plan the
migration's table/index locks; a normalization collision aborts migration without deleting data.
Pagination uses 64-bit offsets and a UUID tie-breaker for equal creation timestamps.

**Amendment (remediation step R4.2, see ADR-019).** A URL update now locks the endpoint's
`endpoint_dispatch_controls` row before the endpoint row and retargets the endpoint's non-terminal
deliveries in the same transaction. Description and enabled-flag updates, enable/disable, rotation
and subscription mutations still serialize on the endpoint row alone.

## ADR-010: Signing configuration and security audits

Endpoint creation/rotation returns 503 when signing encryption is unavailable; ingestion remains
available. No new unsigned endpoint is created. V6 disables legacy unsigned endpoints; rotate a
secret before re-enabling them. Creation and rotation responses use `Cache-Control: no-store` and
secret-bearing result records redact their `toString` output.

The active encryption key/version are `hookrelay.signing.encryption-key` and `key-version`.
Retain previous keys under `hookrelay.signing.decryption-keys.<version>` in external secret
configuration (never Git). New writes use the active version, reads use the stored version.
Do not remove an old key until its ciphertext has been re-encrypted or the corresponding secrets
have been rotated, including backups. KMS/envelope encryption is still a production deployment
requirement; this implementation is a locally configured keyring, not KMS.

Secret rotation immediately replaces the webhook secret. It writes a minimal immutable
`endpoint_audit_events` row in the same transaction; no secret values are recorded. V6 moves
historical rotation outbox rows into that table. Outbox rows are now constrained to EVENT_INGESTED.
Previously published rotation messages may already be in a broker queue: drain/quarantine them
before enabling the opt-in ingestion consumer. A migration cannot retract an already published message.

### Amendment (remediation steps R2.3 and R2.3b, 2026-11-26): row-bound ciphertexts, re-encryption, keyring

Addresses audit findings M-20 (AES-GCM without associated data), M-21 (no re-encryption path,
undocumented and untested keyring binding) and L-02 (plaintext-keyed HMAC key cache).

**Ciphertext format.** `V13__add_signing_secret_format.sql` adds
`endpoints.signing_secret_format SMALLINT NOT NULL DEFAULT 1` with
`CHECK (signing_secret_format IN (1, 2))`. Every row that existed before V13 reads as format 1.

- Format 1 (legacy): AES-256-GCM, random 96-bit nonce, 128-bit tag, no additional authenticated
  data (AAD). A database writer could copy `(ciphertext, nonce, key version)` from one endpoint
  row to another, and the target endpoint would then sign with the source endpoint's secret.
- Format 2: the same cipher with this AAD, passed to `Cipher.updateAAD` before `doFinal` on
  encryption and decryption:

  ```text
  AAD = ASCII "hookrelay.endpoint.signing-secret"   33 bytes, domain separation
     || 0x02                                        format byte
     || project_id    16 bytes: most significant 64 bits, then least significant, big-endian
     || endpoint_id   16 bytes, same encoding
                      66 bytes in total
  ```

Every write produces format 2 under the current key: creation, rotation and the re-encryption
job. Creation chooses the endpoint id (`UUID.randomUUID()`) before it encrypts and inserts the row
under that id (`WebhookEndpointRepository.insert`; `save` only updates). Decryption follows the
stored format: format 2 with the AAD of the row being read, format 1 without AAD, any other value
fails with `Unsupported ciphertext format`. A format-2 ciphertext copied onto another row, or
relabelled as format 1, fails the GCM tag check. The key version is not part of the AAD: a wrong
key already fails the tag. `AesGcmSigningSecretServiceTest` pins the 66-byte AAD for two fixed
UUIDs as a hex constant generated with `printf` and `xxd`, and decrypts a service ciphertext with
plain JCE and exactly those bytes.

Residual risk: format-1 rows stay unbound until the job migrates them, and a database writer could
still plant a format-1 ciphertext taken from an old backup or another row, because format 1 never
authenticated its row. Pairing the migration with a master-key rotation closes this: once the job
has moved every row to the new key and the old key leaves the keyring (operator procedure below),
a planted format-1 ciphertext names a retired key version and no longer decrypts. Without a key
change, the gap stays open until a later forward migration restricts the CHECK to format 2 and
removes the legacy decryption path. The rotation runbook
([runbooks/signing-master-key-rotation.md](runbooks/signing-master-key-rotation.md), remediation
step R8.4) lists retiring format-1 ciphertexts as a trigger and removes the old key in its step 6.

**HMAC key cache removed.** `HmacSha256WebhookSigner` derives the HMAC key from the secret on every
call and keeps no map keyed by plaintext secrets. The cost is one base64 decode per attempt.

**Keyring injection.** Two forms are supported and proven by `SigningPropertiesBindingTest`:

1. A YAML map in external configuration:

   ```yaml
   hookrelay:
     signing:
       encryption-key: ${SIGNING_ENCRYPTION_KEY:}
       key-version: ${SIGNING_KEY_VERSION:v1}
       decryption-keys:
         v1: ${SIGNING_DECRYPTION_KEY_V1:}
   ```

2. `SPRING_APPLICATION_JSON` for containers, for example
   `{"hookrelay":{"signing":{"decryption-keys":{"v1":"<base64 key>"}}}}`.

Entries whose value is blank are dropped, so an unset placeholder such as the one above does not
fail startup. A retired version equal to `key-version` or outside `[A-Za-z0-9_-]{1,32}` still fails
startup, and every key must decode to exactly 32 bytes.

Updated by remediation step R8.4 (ADR-025, [secrets.md](secrets.md#what-the-binding-tests-prove)):
the same test class now also proves the deployment form and the variable form.

3. Configuration-tree files, the beta deployment's form: `/run/secrets/hookrelay.signing.decryption-keys/<version>`
   (one file per retired version in one mounted directory) or a flat file
   `hookrelay.signing.decryption-keys.<version>`; the version is the file name as written, except
   that a leading dash is dropped (`-v1` binds as `v1`), so the deployment scripts require a letter
   or digit first.
4. Relaxed environment variables, `HOOKRELAY_SIGNING_DECRYPTIONKEYS_<VERSION>`, for local use only:
   the map key is derived from the variable name, lower-cased, with every underscore read as a
   level separator, so only versions of lower-case letters and digits can be injected this way
   (`..._V0_LEGACY` binds `v0.legacy`, which the service refuses). A relaxed variable outranks a
   configuration-tree file for the same property, and a file outranks `application.yml` and its
   placeholder variables (`SIGNING_ENCRYPTION_KEY`, `SIGNING_KEY_VERSION`). Rule
   `secret-in-environment` of `scripts/verify-compose-prod.py` therefore refuses every
   `HOOKRELAY_SIGNING_*` variable in `deploy/compose.prod.yml` and in the running backend.

**Re-encryption job.** `SigningSecretReencryptionService.reencryptPending(batchSize)` (1 to 500,
default 100) migrates every nondeleted row that has a nonce and is not in the current format under
the current key version. It walks `endpoints` in id order (keyset cursor) and commits one
transaction per batch:

- `SELECT ... WHERE deleted_at IS NULL AND signing_secret_nonce IS NOT NULL AND
  (signing_secret_format <> 2 OR signing_secret_key_version IS DISTINCT FROM <current>) AND
  id > <cursor> ORDER BY id LIMIT <batch> FOR NO KEY UPDATE SKIP LOCKED` (`IS DISTINCT FROM`, so a row
  without a key version is selected whatever its format);
- per row: decrypt with the stored format and key version and the row's `(project_id, id)`,
  encrypt with the current key, then `UPDATE endpoints SET <ciphertext, nonce, key version,
  format>, updated_at = now() WHERE id = ? AND project_id = ? AND deleted_at IS NULL AND
  <ciphertext, nonce, key version, format> = <the values read>`.

The selection is fleet-wide on purpose (operator job); every `UPDATE` carries the row's
`project_id`. A batch does no network I/O and locks only `endpoints` rows, so it fits the canonical
lock order and never waits: rows a concurrent endpoint mutation holds are skipped and picked up by
the next run, while a fan-out's foreign-key check does not block a batch (`FOR NO KEY UPDATE`
since the ADR-019 amendment of 2026-12-15; `FOR UPDATE` before). The row lock keeps other writers out between the
read and the write; the compare-and-set predicate on the values read is a second fence, so the job
never overwrites a secret it did not decrypt. The loop stops after a batch shorter than the batch
size. The job is idempotent and resumable, and writes no audit row: the plaintext secret does not
change, and `endpoint_audit_events.action` only allows `SECRET_ROTATED`.

Failures are handled per row or per run (remediation step R2.3b):

- A failure while one row is decrypted or encrypted again is confined to that row. This covers an
  unknown or missing key version (V6 allows a disabled row with a nonce but no key version), a
  failed tag check, malformed values, a secret that decrypts to a blank value, and any unexpected
  runtime exception. No SQL has run for the row, so the batch continues without it: the row is
  counted as undecryptable, logged at WARN with its endpoint id, key version (`<none>` when
  missing, `<malformed>` when it is not a valid label) and exception class, and left unchanged. The
  cursor moves past it, so one bad row never blocks the migration of the others.
- A failed write aborts the PostgreSQL transaction, so the batch cannot continue. The run stops
  loudly: an ERROR names the endpoint id and the exception class, the batch rolls back as a whole,
  and the exception propagates. Committed batches stay re-encrypted, and the next run resumes. The
  same applies if the fenced `UPDATE` matches no row, which the row lock rules out.
- Exception messages are never logged: decoding, decryption and database messages are not
  guaranteed free of ciphertext (PostgreSQL's constraint-violation detail quotes the failing row).

It returns `Report(scanned, reencrypted, undecryptable, undecryptableEndpointIds)`. The count is
exact; the list holds the first 100 undecryptable ids in id order, and the job keeps no more than
those 100 ids in memory however many rows fail.

`SigningSecretReencryptionRunner` runs the job once after startup, on the startup thread, when
`hookrelay.signing.reencrypt-on-startup` is `true` (`SIGNING_REENCRYPT_ON_STARTUP`, default `false`).
It logs the report (WARN when rows were undecryptable) and never fails startup; if the job stops,
it logs an ERROR with the exception class, committed batches stay re-encrypted and the next run
resumes. There is no scheduled re-encryption: it would occupy a scheduler thread and hide operator
intent.

**Read-only verification mode.** `SigningSecretReencryptionService.verifyAll(batchSize)` (1 to 500,
default 100) checks every nondeleted signed endpoint (`WHERE deleted_at IS NULL AND
signing_secret_nonce IS NOT NULL`) in keyset batches by `id` without taking row locks (`FOR UPDATE`)
or writing to the database. `SELECT_PENDING` filters out rows whose `signing_secret_format = 2` and
`signing_secret_key_version` matches the current key, so a damaged current-key format-2 row
(written, for example, by a pre-V13 build rotating an existing format-2 endpoint under the same
`SIGNING_KEY_VERSION`) looks already migrated to `reencryptPending` even though decryption fails.
`verifyAll` closes that blind spot by calling `decrypt` on every row with its `(project_id, id)`
binding, discarding every plaintext immediately, logging any failure at WARN with endpoint id,
sanitised key version (`loggableKeyVersion`), stored format, and exception class only, and returning
`VerifyReport(scanned, undecryptable, undecryptableEndpointIds)` (exact count and up to 100 ids in
cursor order). `SigningSecretVerificationRunner` runs `verifyAll()` once after startup—explicitly
ordered after `SigningSecretReencryptionRunner` when both flags are set—when
`hookrelay.signing.verify-on-startup` is `true` (`SIGNING_VERIFY_ON_STARTUP`, default `false`),
never fails startup, and logs INFO on zero failures, WARN with ids plus a rotation hint otherwise,
or ERROR with the exception class only on failure.

**Operator procedure** (mechanism only; the full procedure, with the beta host's commands, escrow
and rollback, is [runbooks/signing-master-key-rotation.md](runbooks/signing-master-key-rotation.md),
remediation step R8.4):

1. Deploy this build on every instance and verify it. Endpoints created or rotated from now on are
   format 2. Cut over with a stop-start, never a rolling overlap: stop every pre-V13 instance (API
   and dispatcher) before any instance of this build receives API traffic or runs the job
   (deployment rule below).
2. To rotate the master key, set the new key as `SIGNING_ENCRYPTION_KEY` with a new
   `SIGNING_KEY_VERSION` (for example `v2`) and keep the old key under
   `hookrelay.signing.decryption-keys.v1`. To migrate format-1 rows without a key change, keep
   both settings as they are.
3. Start one instance with `SIGNING_REENCRYPT_ON_STARTUP=true` and read the report in its log.
   If the log shows `Signing secret re-encryption stopped at endpoint <id>`, the run stopped on a
   failed write: fix the cause (usually database availability) and run it again.
4. Confirm that nothing is left pending:
   `SELECT count(*) FROM endpoints WHERE deleted_at IS NULL AND signing_secret_nonce IS NOT NULL
   AND (signing_secret_format <> 2 OR signing_secret_key_version IS DISTINCT FROM '<new version>')`.
   Rows the job skipped because they were locked need another run; undecryptable rows (listed in
   the WARN lines and the report) need a secret rotation (`POST /v1/endpoints/{id}/rotate-secret`),
   which also works for a disabled endpoint such as a legacy row without a key version.
5. Start one instance with `SIGNING_VERIFY_ON_STARTUP=true` and confirm `undecryptable=0` in its
   log (`Signing secret verification finished: scanned=<N>, undecryptable=0`), proving every active
   row actually decrypts regardless of stored format or key version. Rotate any endpoint listed at
   WARN and re-verify until `undecryptable=0`.
6. Set `SIGNING_REENCRYPT_ON_STARTUP` and `SIGNING_VERIFY_ON_STARTUP` back to `false`. Only then
   remove the old key from the keyring. Backups taken before the migration still need the old key,
   as stated above.

**Rollback.** V13 is additive with a default, so the previous build runs against the new schema as
long as no format-2 row exists. Once any format-2 row exists (an endpoint created or rotated by
this build, or a job run), the previous build cannot decrypt it, because it passes no AAD, and
signing fails for that endpoint. From that point roll forward with a fix instead of rolling back:
deploy, verify, run the job, and stay forward-only.

**Mixed-version overlap (deployment rule).** The same incompatibility applies while old and new
instances run at the same time, for example during a rolling deployment. Format-2 rows are written
as soon as an instance of this build serves an endpoint creation or rotation, or runs the
re-encryption job. From then on a pre-V13 instance running alongside it:

- cannot decrypt format-2 rows. Its worker fails before it starts an attempt, so no attempt is
  consumed, but deliveries to endpoints created or rotated during the overlap are delayed until an
  instance of this build claims them (the pre-remediation worker holds the claim until its lease
  expires; lease recovery then reschedules it with `LEASE_EXPIRED`);
- writes a format-1 ciphertext when it rotates a format-2 row but leaves
  `signing_secret_format = 2`, because it does not know the column. This build then cannot
  decrypt that row (`SIGNING_UNAVAILABLE` on every try until the cycle deadline; the re-encryption
  job reports it as undecryptable), and only another rotation through this build repairs it.

The rule is therefore: no old/new overlap once format-2 writes can happen. Stop every pre-V13
instance, API and dispatcher, before an instance of this build receives API traffic or runs the
job, and stay forward-only afterwards. The step-by-step cut-over, the recovery after an accidental
overlap and the diagnosis queries are in
[`runbooks/deploy-rollback-rollforward.md`](runbooks/deploy-rollback-rollforward.md) (section A).

**Amendment (step E2 of `docs/EMAIL_PLAN.md`, 2026-12-12).** The master key of
`hookrelay.signing.encryption-key` also encrypts the content of queued transactional email
(`security.EmailContentCipher`, [ADR-041](#adr-041-transactional-email-postgresql-email-outbox-provider-port-resend-https-adapter-encrypted-content-at-rest)):
AES-256-GCM with a fresh 96-bit nonce under the current key, the key version stored beside the
ciphertext, and additional data that starts with the ASCII domain label
`hookrelay.notification.email-content` and binds the message ID, so an email ciphertext can never
authenticate as a signing secret (label `hookrelay.endpoint.signing-secret`) or as another row.
`MasterKeyring` was extracted from `AesGcmSigningSecretService` without changing its bytes (pinned
test vectors). The retired-key rule above applies to email too, but the window is short: queued
content lives at most `retry.max-age` (23 hours) or until an invitation expires, so a retired key
may be removed once no waiting row names its version (`SELECT DISTINCT content_key_version FROM
email_messages WHERE content_ciphertext IS NOT NULL`); a row whose key is gone fails
`CONTENT_UNAVAILABLE` without logging content
(`EmailFailureInjectionIntegrationTest#givenRetiredKeyRemoved_whenSending_thenFailedContentUnavailableAndNothingLogged`).

## ADR-011: HTTP limits and management exposure

All `/v1/` requests authenticate and consume a project request allowance before their bodies are
read. The streaming body cap applies to every API method, including unknown-length/chunked bodies;
headers are capped at 8 KiB. The default allowance is 1,000 authenticated requests per 60-second
window, configurable through PROJECT_REQUESTS_PER_WINDOW and PROJECT_REQUEST_WINDOW_SECONDS.
A PostgreSQL row per project makes enforcement atomic across application instances. Rejected
requests return 429 and Retry-After. This fixed-window policy may allow a burst across window
boundaries; it is an admission limit, not a delivery concurrency limit. Edge/IP rate limits and
slow-client timeouts remain deployment controls for unauthenticated traffic.

Only Actuator health is exposed over HTTP by default. Do not enable metrics/info/Prometheus on the
public listener. A deployment that needs scraping must explicitly provision a private authenticated
management listener or proxy. Project API keys are not management credentials.

HTTP regression tests use a real embedded server and JDK HTTP client, including a
non-root context path, chunked bodies, revoked keys and concurrent quota exhaustion.
`ApiExceptionHandler` extends Spring MVC's `ResponseEntityExceptionHandler` (remediation
step R2.4). Spring Boot's own `ProblemDetailsExceptionHandler` is
`@ConditionalOnMissingBean(ResponseEntityExceptionHandler.class)` and backs off, so HookRelay's
advice is the only one and needs no `@Order`. The inherited mappings keep Spring MVC's statuses
(404, 405, 415, 400 for unreadable bodies, type mismatches and validation failures);
overrides keep the documented `errors` object for invalid fields, give unreadable bodies the
fixed detail "Request body is not valid JSON", replace default details that echo request
content (path, method, content type, rejected value) with fixed sentences, and add `type`
`about:blank` and `timestamp` to every problem body. Client errors are typed:
`InvalidRequestException` (400), `PayloadTooLargeException` (413) and
`SsrfValidationException` (400, fixed messages). `IllegalArgumentException` is not a client
error and is no longer mapped to 400. A catch-all `@ExceptionHandler(Exception.class)` logs the
exception at ERROR and returns 500 with the generic detail "An unexpected error occurred";
because Spring selects the closest declared exception type, it never shadows the inherited or
specific mappings. Failures raised inside servlet filters, before `DispatcherServlet`, still
reach Boot's `/error` path (`BasicErrorController`, messages hidden by
`server.error.include-message: never`); remediation step R3.4 handles database unavailability
inside the authentication filter. See
https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-rest-exceptions.html.
OpenAPI contract tests parse the specification and compare controller operations,
DTO fields, request length constraints and local schema references.

**Amendment (remediation step R2.1, 2026-11-25; see ADR-016).** The `/v1/` scope above was
enforced by a prefix check on the raw request URI, which path parameters, percent-encoding,
doubled slashes and dot segments bypassed (audit H-02). Admission is now default-deny. Every
request authenticates and consumes its project's allowance, except `GET` and `HEAD` on the three
health probe paths. The streaming body cap applies to every request. Every 401 carries
`WWW-Authenticate: ApiKey realm="hookrelay"` and `Cache-Control: no-store`. Unauthenticated
requests to other Actuator paths, including metrics, info and Prometheus, now return 401 instead
of 404; with a valid key they still return 404 because those endpoints are not exposed.

**Amendment (remediation step R5.3, 2026-12-01; audit M-13).** Authentication no longer rewrites
`api_keys.last_used_at` on every request. The write is conditional (`last_used_at IS NULL OR
last_used_at < now() - hookrelay.auth.last-used-sampling-seconds`, default 60 s, approved by
the maintainer on 2026-12-02 after R5.4 measured no p99 difference against 1 s at 500 events/s, 1 to
3600) and keeps the `project_id` predicate, so a key's row gets at most one new version per
sampling window; concurrent requests serialise on the row lock and every waiter re-checks the
predicate against the committed version and writes nothing. `last_used_at` therefore means "last
seen, to within one sampling window". Revocation stays per request: the key lookup's `revoked_at
IS NULL` predicate runs on every request, and the write no longer doubles as a second revocation
check, so a key revoked between one request's lookup and its write still completes that single
request. The write is best-effort telemetry: a `DataAccessException` from it is counted in
`hookrelay.auth.last_used_write_failures` and logged at WARN with the key id and exception class
only, and the request proceeds. An in-memory identity cache (breaks per-request revocation across
instances), an asynchronous batched writer (a thread, a queue and a loss window for an
informational value) and `UPDATE ... RETURNING` (a same-value UPDATE still writes a new row
version) were rejected. The project rate-limit UPSERT is unchanged: it is the correctness
mechanism of the fixed window and costs one bounded row per project. The filter's 429 was
reviewed against `ApiExceptionHandler`: both build the body with `Problems.of` (`type`, `title`,
`status`, `detail`, `timestamp`) and send `Retry-After` (1 to the window length) and
`Cache-Control: no-store` with `application/problem+json`; no change was needed, and
`HttpSecurityIntegrationTest` now pins that contract.

**Amendment (remediation step R6.1, 2026-12-02; decision D-11, ADR-022).** Actuator moves to a
private management listener: `management.server.port` 9090 (`MANAGEMENT_SERVER_PORT`) bound to
`management.server.address` 127.0.0.1 by default (`MANAGEMENT_SERVER_ADDRESS`; the container image
sets 0.0.0.0 and Compose never publishes the port). It serves `health` (with details and
components, ruling X-17), `prometheus` and `info` (build coordinates only), without credentials.
Spring Boot runs the management endpoints in a child context that registers no application filter
and no API controller, so the management port serves nothing else (`/v1/...` and every unexposed
Actuator endpoint answer 404 there), and the public listener serves no Actuator path at all. The
earlier rule stands in its intent: metrics are never exposed on the public listener, and project
API keys are not management credentials. The management port has no authentication of its own;
its access control is the network (a non-published port on a private network, and the R8.3 network
policy). Spring Security on the management port was rejected for the beta (decision D-07); revisit
with dashboard users. Same-port exposure behind API keys was rejected: API keys are tenant
credentials. `ManagementExposureIntegrationTest` and `scripts/verify-compose.py` verify both
listeners.

**Amendment (remediation step X-09, 2026-12-05; ruling X-09).** `ApiExceptionHandler` moved
unchanged from `com.hookrelay.common` to the feature-neutral package `com.hookrelay.api`
(maintainer decision 2026-12-03), because it imports the exception types of feature packages and
AGENTS.md section 6 forbids `common` from depending on them. The class name, its mappings, the
absence of an `@Order` and every response are unchanged; component scanning of `com.hookrelay`
still registers it as the only controller advice. `Problems` stays in `common` and is now `public`;
`ProblemResponseWriter`, `InvalidRequestException`, `PayloadTooLargeException` and
`DatabaseUnavailability` stay in `common`. `verifyImportHygiene` (part of `check`) now rejects any
`com.hookrelay` import other than `com.hookrelay.common` in production code under `common`
(`docs/testing.md`, "Import hygiene"). The `api` package may depend on feature exception types and
on `common`; no feature package depends on it.

**Amendment (staging game day 3, defect R9.2-GD3-GD1-POOL, 2026-12-27).** *Status:
Accepted (maintainer, 2026-12-27).* Admission's two writes, the project's charge in
`project_request_limits` and the sampled `api_keys.last_used_at`, commit asynchronously. This replaces the R5.3 amendment's "the project
rate-limit UPSERT is unchanged".

*Context.* Every request of a project writes the project's one limiter row, and once per sampling
window its key's row. PostgreSQL keeps a row locked until the writer's commit has ended, and a
synchronous commit ends only when its WAL is on disk. So requests of one project passed the row one
flush at a time, and every waiting request held a pooled connection. While commits took 1.5 to 2.2 s
on staging, the PostgreSQL log showed sessions waiting for the limiter row and the pool of 24
connections ran out: requests of both tenants were answered 503.

*Decision.* Each statement sets `synchronous_commit` to `off` for its own transaction, with
`set_config('synchronous_commit', 'off', true)` in a materialized CTE. That is still one statement
and one round trip, so the row is never locked across a round trip, as it would be with `SET LOCAL`
in an explicit transaction. The setting ends with the transaction; the pooled connection and every
other commit, the event's above all, stay synchronous. `ProjectRateLimiter.acquire` refuses to run
inside a caller's transaction, whose commit it would make asynchronous; the `last_used_at` write is
left out there.

*The limit stays exact while the server runs.* The row lock, the visibility of the new count and the
refusal do not depend on the flush, and a database failure is still a 503, never an admission. A
server crash can lose the charges of about the last three `wal_writer_delay` (600 ms by default)
plus the time a flush is stalled at that moment, so the project may send that many requests more in
the window. No accepted event is among them: the event's commit is synchronous and later in the WAL,
and the WAL is flushed in order, so an event that is durable has its charge on disk too. What can be
lost is the charge of requests that stored nothing (reads, requests refused after admission,
requests that the crash itself ended). A lost `last_used_at` is written again by the key's next
request (https://www.postgresql.org/docs/18/wal-async-commit.html).

*What it does not do.* The event's own transaction must wait for its flush, and holds a connection
while it does. A sustained slowdown can therefore still empty the pool and give 503s to every
tenant: at 20 requests per second, commits of 1.5 to 2.2 s need about 30 to 44 connections for the
events alone, and the pool has 24. So this amendment does not show that game day criterion 1 passes;
that needs a new run.

*Why commits were slow.* In GD-1 the data disk was at its IOPS limit: Azure's metrics show 100 % of
its IOPS consumed from 22:31Z to 22:34Z, 498 to 586 writes per second and a latency of 40 to 66 ms
(1.2 to 1.6 ms idle), with CPU at 35 to 39 % and disk bandwidth at 12 to 18 %. The disk is an E6
Standard SSD (up to 500 IOPS, 600 in bursts). In GD-3 the disk is the likely cause too, but the
per-minute averages do not show it saturated in the minutes of the stalls. This amendment removes the
wait for the admission writes' flushes; it does not lift the disk's limit.

*Rejected.* A `lock_timeout` on the charge: it turns a wait into a 503 and removes no wait. A longer
connection timeout or a larger pool alone: the row would still pass one request per flush. An
in-memory counter: not shared by instances. `synchronous_commit = off` for the role or the pool: it
would lose accepted events. *Not changed:* the replay quota and the console's request window have
the same shape (`ReplayAdmissionLimiter`, `ConsoleRateLimiter`), at far lower rates; and
`ConsoleActionLimiter` charges most actions inside the operation's transaction, which must stay
synchronous.

*Verification.* `AdmissionCommitStallIntegrationTest` stalls every synchronous commit of a real
PostgreSQL server: three times as many concurrent requests of one project (and of one key) as the
pool has connections are all answered, another tenant is served, exactly the limit is admitted, and
both writes commit with `synchronous_commit = off` on a connection that keeps `on` (all red before).

## ADR-012: Delivery persistence foundation (Phase 3 Step 1)

V8–V11 extend the existing delivery/attempt tables with explicit project ownership,
lease tokens/expiry, captured destinations, cycle limits and attempt outcomes.
Composite foreign keys prevent cross-project references. Initial delivery uniqueness
remains `(event_id, endpoint_id)`; lifetime attempt numbers remain unique per delivery.
Cycle 0 is mandatory at commit through a deferred composite foreign key. Later replay
cycles have schema support for project-scoped replay keys and actor audit metadata;
there is no replay operation yet.

`delivery.domain` owns legal states and persisted values. `delivery.repository.FanoutStore`
uses an event row lock and one transaction to insert deliveries, initial cycles and
`event_fanouts`, including an empty recipient snapshot. Stored bytes and destination
URLs are never updated by these repositories. No signing secrets or response bodies
are stored. The marker is an insert-only application contract, not a PostgreSQL trigger
that prevents a database administrator from modifying rows.

Step 2 now selects active subscriptions in
the same event-locked transaction (see ADR-013); the snapshot is at first committed fan-out processing,
not ingestion. An existing marker returns its original bytes and recipients without
adding later subscribers. The explicit-recipient persistence entry point validates internal recipient IDs; the
consumer uses the set-based subscription selection described below.

`DeliveryStore` provides scoped, bounded reads and guarded claim/start/completion,
lease-expiry recovery, cancellation and horizon expiry. Mutation lock order was project
control, endpoint control, endpoint, delivery, attempt; ADR-017 (remediation step R3.2)
replaced it with the canonical order in which no transaction locks the project control
row and worker mutations lock only their delivery row. Fresh tokens and database time
fence expired workers. A claim consumes no attempt; STARTED increments lifetime and
cycle counts atomically. Completion updates attempt, delivery and cycle in one transaction.
Recovery marks an unfinished attempt UNKNOWN without inventing an HTTP outcome.
Terminal delivery references survive endpoint soft deletion.

Dispatch control rows and due/expiry indexes are foundations, not admission enforcement
or a scheduler. No caller initiates delivery work yet. Callers must supply classified
outcomes and due times; HTTP classification, backoff, fleet quotas, polling, endpoint
reconciliation and audited replay are later steps. A queued expired horizon can be
terminalized without creating a transport attempt, even while its endpoint is disabled.

V8 stops on unexpected preexisting delivery history because historical destinations
cannot be inferred from current endpoints. The empty-history V7 upgrade preserves
existing events/endpoints; V10 enforces the new invariants. Review populated-table DDL
locks before deployment. Details and actual test outcomes are in
[Step 1 verification](PHASE_3_STEP_1_VERIFICATION.md); the
[Phase 3 prompts and architecture reference](PHASE_3_WEBHOOK_DELIVERY_ENGINE.md) remain
intact for subsequent implementation.

**Amendment (remediation step R4.2, see ADR-019).** `destination_url` is no longer frozen at
fan-out: it is the URL of the delivery's current cycle. An endpoint URL change retargets the
endpoint's non-terminal deliveries, and endpoint reconciliation fixes rows that a racing fan-out
wrote with the previous URL. Terminal deliveries, stored bodies and attempt rows are still never
rewritten.

**Amendment (remediation step R4.3, see ADR-020).** The replay operation exists. Replay keys are
unique per delivery, `(project_id, delivery_id, replay_key)` (V14 replaces V9's project-wide
`uq_delivery_cycle_replay`), and every replay writes one row to `delivery_replay_audit_events`,
whose foreign keys are composite like V10's.


## ADR-013: Transactional fan-out and manual broker acknowledgement (Phase 3 Step 2)

`EventNotificationParser` validates the existing five-field JSON envelope and outbox
message ID, rejects bodies over 1 MiB before parsing, duplicate keys, trailing JSON,
unknown fields and invalid metadata. `EventFanoutService` verifies scoped outbox
ownership/type/aggregate, locks the event and checks its type/time. It ignores broker
payload values for delivery construction and freezes body v1 from PostgreSQL:
`eventId`, `eventType`, `createdAt`, `data`; internal `projectId` is omitted.

The service owns a REQUIRES_NEW READ COMMITTED transaction with a 10-second timeout,
2-second lock timeout and 10-second SQL statement timeout. `FanoutStore` uses one
materialized recipient-selection/INSERT statement to capture exact-match active
subscriptions on enabled, nondeleted endpoints in the event's project. Deliveries,
initial cycles and the marker/body commit atomically. Concurrent edits after the
selection statement do not alter this snapshot, even before commit. Event locking
and database pair uniqueness make redelivery idempotent; empty snapshots remain final.
The set-based path rejects overflow above 1,000 recipients without partial inserts.
Endpoint creation locks its project before checking the 1,000-nondeleted-endpoint cap.
Deletion frees capacity; disabled endpoints still count. Overflow creation returns 409.

`FanoutConsumer` owns a Spring AMQP MANUAL container (default two consumers, prefetch
ten each). It calls `basicAck(tag,false)` only after the service returns from commit.
There is no listener-side HTTP, DNS or broker call inside the database transaction.
Malformed, foreign, historical and deterministic invariant failures are rejected once
without requeue to the existing internal broker DLQ. This creates no customer DLQ entry.

Transient connection/resource/transaction failures, lock timeouts and deadlocks pause
the container. A single bounded supervisor closes consumers, leaving failed work
unacknowledged for broker redelivery, and restarts after exponential 1–60-second delay
with jitter. PostgreSQL SQLSTATE checks cover failures Spring leaves uncategorized,
including lock timeout, shutdown and insufficient resources. No database transaction
or listener thread sleeps for backoff. Successful ACK resets recovery backoff. A crash
between commit and ACK can redeliver, but the committed marker prevents new recipients.
Bounded `hookrelay.fanout.messages{outcome=...}` counters report results without tenant,
URL or event labels; diagnostics omit payloads and SQL exception messages.

**Amendment (remediation step R5.1a, 2026-12-01).** The parser accepts versioned envelopes: the five-field body above (version 1, with or without `"schemaVersion": 1`) and the thin version 2 body `{schemaVersion, eventId, projectId, outboxId}`, whose `outboxId` must equal the AMQP message ID. For version 2 the type/time comparison is skipped; the scoped outbox-row match stays the identity check and type and time come from PostgreSQL as before. An unknown version is rejected as `UNSUPPORTED_SCHEMA_VERSION`. ADR-021 records the rollout rule.

**Amendment (remediation step R5.1b, 2026-12-01).** Ingestion now writes the version 2 body, so the broker message carries identity only and the type/time comparison above applies only to five-field messages written before R5.1b (or after a rollback to R5.1a), which stay accepted. ADR-021 records the deployment gate and the rollback rules.

**Amendment (remediation step R5.2, 2026-12-01): retention, idempotency window and broker bounds.** The last paragraph below no longer holds in two points. (1) A retention job now exists (`com.hookrelay.retention`, disabled by default): it deletes PUBLISHED outbox rows once their event has a fan-out, events past 30 days with their fan-out body, deliveries, cycles, attempts and outbox row, soft-deleted subscriptions and endpoints, and old audit rows. Its predicates keep everything this ADR relies on: the outbox row of an event without a fan-out stays (the scoped outbox-row match and `findPublishedWithoutSnapshot` need it), and an event whose outbox row is unpublished, whose fan-out is missing or whose deliveries are active is never deleted. A broker message that arrives after its outbox row was purged (a redelivery more than 24 hours after its fan-out committed) is acknowledged as a duplicate (`outcome=duplicate`), not rejected, when three conditions hold after the scoped outbox-row match failed: no outbox row with that ID exists in any project (an unscoped primary-key probe: an ID present anywhere, naming another event or under another project, is an identity mismatch; the probe reveals nothing, since every other outcome is a reject), the named event of the notification's project has a fan-out, and that event is older than one hour, the shortest `outbox-published-age` startup accepts (R1 deletes only rows published longer ago than that, and a row is published after its event was created, so a younger event's row cannot have been purged). `EventFanoutService` then returns `DUPLICATE` without writing anything (CodeRabbit PR #32 architecture finding; before, it was rejected as `UNKNOWN_IDENTITY` and ordinary redrive could not clear it). Any other unknown ID (fabricated or corrupted, or for an event younger than an hour) stays `UNKNOWN_IDENTITY`. Deleting an event frees its ingestion `Idempotency-Key`, so the published contract is: a key is honoured for 30 days after first acceptance. (2) The broker byte/overflow gate is met by RabbitMQ policies rather than queue arguments: `hookrelay-events` bounds `hookrelay.events.ingested.v1` with `max-length` 100,000 and `overflow=reject-publish`, so excess publishes are nacked and wait in the PostgreSQL outbox; `hookrelay-dlq` bounds the DLQ. The queue stays a classic queue (decision D-13, one node; a quorum queue needs a new queue name and a migration path, a pre-production decision). Legacy-message review and backlog decisions remain deployment gates. ADR-021's addendum records the rules, predicates, indexes and policies.

**Amendment (remediation step R5.5, 2026-12-02): pause scope, durable rejection records, frozen-body check at ingestion, arbitrary-precision numbers.** Audit findings M-16 to M-19.

1. *Pause scope.* The paragraph above on transient failures no longer holds as written: lock timeouts and deadlocks no longer pause the container. `FanoutConsumer.classify` sorts a failure into three classes. A PostgreSQL SQLSTATE anywhere in the cause chain decides first, because Spring's translation is coarser (it maps the whole SQLSTATE class `57`, statement timeouts included, to a resource failure); the exception types decide otherwise. **Infrastructure** covers `08*`, `53*`, `57P01`, `57P02`, `57P03`, `CannotCreateTransactionException`, `DataAccessResourceFailureException`, `TransactionSystemException`, `IOException` and a failed acknowledgement. It pauses the container exactly as before. **Contention** covers `40001`, `40P01`, `55P03`, `57014`, `TransientDataAccessException`, `RecoverableDataAccessException` and `TransactionTimedOutException`. It requeues only that message (`basicNack(tag, false, true)`, `outcome=contention_requeued`), so the other consumers and tenants keep flowing. Each instance counts requeues per AMQP message ID in a bounded in-memory map (10,000 IDs; the ID tracked longest is forgotten first, counted as `outcome=requeue_count_evicted`). A count is forgotten only after the message's acknowledgement or reject succeeded: when the `CONTENTION_EXHAUSTED` record or the reject itself fails, the message stays unacknowledged and its count stays exhausted, so its redelivery to the same instance is rejected again rather than given a fresh budget (CodeRabbit PR #32 X2). The map bounds memory, not retries: a still-contended message whose ID was evicted (which needs more than 10,000 distinct contended messages on one instance while it waits) starts a fresh budget there, and the eviction counter makes that visible. The durable alternative is the broker's own count, a quorum queue's `x-delivery-count` with a `delivery-limit`; the queue is a classic queue (decision D-13, amendment R5.2 above), so it is a recorded follow-up for the pre-production queue-type decision, not part of R5.5 (CodeRabbit PR #32 X3). After `hookrelay.fanout.contention-max-redeliveries` requeues (default 10, 1 to 100, approved by the maintainer on 2026-12-02), the next contention failure rejects the message as `CONTENTION_EXHAUSTED`. The bound holds per instance: a requeued message can reach another instance, which counts it again. Requeueing throttles itself, because every retry waits out the 2 s lock timeout (or the 10 s statement or transaction timeout) again; nothing sleeps. A delayed-retry queue (TTL plus a DLX back to the main exchange) is deferred until measurements ask for it. **Poison** is everything else and is rejected as `INVARIANT_FAILURE`, as before.
2. *Durable rejection records.* Every reject now writes one `fanout_rejections` row (V22) first, in its own `REQUIRES_NEW` transaction (`FanoutStore.recordRejection`), and calls `basicReject` only after that commit. If the insert fails, the failure is treated as infrastructure: the container pauses and the message stays unacknowledged, so no reject goes unrecorded. If the reject itself fails after the commit, the redelivered message can leave a second row (at least once). A row holds what the notification named. `project_id`, `event_id` and `outbox_id` are NULL when the body could not be read; for `UNKNOWN_IDENTITY` they are the claimed, unverified values, and there are no foreign keys. The row also holds the AMQP message ID (kept only when it is a short safe token), the reason, an exception class name as `detail`, the body size, the redelivery flag, the consumer instance (`<hostname>-<pid>`) and `rejected_at`. It never holds a payload, broker body, SQL or exception message, and V22's CHECKs enforce these shapes. The table is operator data: no API reads it, and a future tenant view must filter by `project_id`. `hookrelay.fanout.rejections{reason}` counts rejects. Retention rule R7 deletes rows older than `hookrelay.retention.fanout-rejection-age` (30 days). The `CONTENTION_EXHAUSTED` and `INVARIANT_FAILURE` events keep their `events` row and PUBLISHED outbox row without a marker, so `findPublishedWithoutSnapshot` lists them; the README gives the manual re-publication procedure (an automated reconciler is out of scope).
3. *Frozen body predicted at ingestion.* `com.hookrelay.common.FanoutBodyCodec` (ruling X-16) builds the body-v1 bytes from `payload::text` with the application's mapper. Fan-out and ingestion both call it. Ingestion's INSERT returns `payload::text`, so the check sees PostgreSQL's own plain-notation rendering of every number and is byte-exact with what fan-out will freeze. A newly inserted event whose body would exceed 270,336 bytes is refused with `413` (`PayloadTooLargeException`), and the transaction rolls back. An idempotent replay returns the original event without the check. A number whose plain notation has more than 1,000 digits (the mapper's `StreamReadConstraints` maximum, so fan-out could not read it back; beyond `numeric`'s range PostgreSQL could not even store it) is refused with `400`. The snapshot semantics above are unchanged: body and recipients are still captured under one snapshot at fan-out. `FanoutStore`'s size check stays as the hard invariant for rows stored before R5.5; such a row is rejected as `INVARIANT_FAILURE`, now with a durable record. The check runs in the write transaction on PostgreSQL's rendering, which is why it is byte-exact, and it stays the authority. Before the `INSERT`, the walk that enforces the 1,000-digit rule also sums a lower bound of the bytes every decimal number takes in the frozen body (`EventIngestionService.minimumBodyBytes`, computed from precision and scale, O(input), building no expanded string): PostgreSQL keeps the display scale `max(0, scale)` and prints plain notation, the mapper reads it back and writes `BigDecimal.toString()`, which is plain unless the adjusted exponent is below -6, where the bound takes the shorter of the plain and the exponent form. When that sum alone exceeds 270,336 bytes, the request is refused with the same `413` and detail before any statement runs (an idempotent repeat is first answered from the stored event, so a replay or a `409` is unchanged). Because the sum never exceeds the body the exact check measures, it refuses nothing that check would accept (`EventIngestionServiceTest`, and `EventIngestionIntegrationTest` against PostgreSQL's own rendering: 269 copies of `1e999` are accepted, 270 pass the bound and are refused by the exact check after the `INSERT`, 271 or more are refused before it). Reviewed for CodeRabbit PR #32: before this bound, a 262,144-byte `data` of `1e999` literals made each request read back and encode roughly 37 MB of digits, about 150 to 200 MB of transient heap, at most one per pooled connection (24 per instance with the defaults), several gigabytes per instance. A second cap closes the case the body bound cannot see (maintainer decision, 2026-12-02; a pre-beta client-visible contract change on the same footing as the 1,000-digit rule under ruling X-16): numbers of magnitude below 1e-6 are short in the body (`1E-999`) but PostgreSQL renders them in plain notation (`0.000...1`, 1,001 characters), and ingestion and fan-out read that rendering back. The same walk therefore also sums the length of PostgreSQL's `jsonb` text rendering of every number (`EventIngestionService.renderedBytes`: sign, integer digits including an exponent's zeros, and the decimal point with `max(0, scale)` fraction digits; zero is unsigned), from precision and scale only. When that sum exceeds 1,048,576 bytes (1 MiB, `MAX_RENDERED_NUMBER_BYTES`, a constant never below the body cap), the request is refused before any statement with `413` and `Event data numbers would expand beyond the 1048576-byte limit of their stored plain-notation rendering.` (same `PayloadTooLargeException` and problem type; idempotent repeats answered first, as above). `EventIngestionIntegrationTest` checks the computed length against PostgreSQL's own rendering for tiny, huge, negative, zero, fractional and integer literals; 1,047 copies of `1e-999` (1,048,047 characters) are accepted and 1,048 are refused with nothing stored. Worst case now (estimates from the sizes, not measurements): the rendered payload read back is at most 1 MiB of numbers plus the other data and `jsonb`'s separators, about 1.5 MB of text, and about 8 MB of transient heap per request (driver buffer, `String`, tree, encoded body); with at most one such request per pooled connection, about 200 MB per instance with the defaults (24 connections), and about 16 MB for the two fan-out consumers.
4. *Arbitrary-precision numbers.* `spring.jackson.deserialization.use-big-decimal-for-floats: true` makes the auto-configured mapper read floats as `BigDecimal`, including into `JsonNode` trees: MVC request parsing, ingestion canonicalisation, the broker parser and fan-out. In Jackson 3.1.7, `BaseNodeDeserializer._fromFloat` uses an explicitly set `JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS` and otherwise falls back to the `DeserializationFeature`; `CanonicalNumberFormTest` pins this. Trailing zeros are kept (`STRIP_TRAILING_BIGDECIMAL_ZEROES` is off by default and stays off), and `BigDecimal.toString()` writes exponent forms. The idempotency fingerprint therefore changes for some float literals (README [Numbers in event data](../README.md#numbers-in-event-data)). This is a one-time pre-beta change approved by ruling X-16: a retry straddling the deployment with such a literal returns `409` once.
5. *Rollback.* V22 only adds a table; a previous build ignores it, and its Flyway reports V22 as a future migration. That build pauses the container on contention again and writes no records. Reverting the Jackson setting flips the affected fingerprints back, which opens the same one-time `409` window again. The ingestion check has no switch by design, because it only refuses events that fan-out could not process.

**Approval (maintainer decisions, 2026-12-02; recorded by remediation step R5.4b).** The R5.5 defaults and contracts are approved as proposed: `contention-max-redeliveries` 10 (1 to 100, per instance); `hookrelay.retention.fanout-rejection-age` 30 days; a number whose plain notation has more than 1,000 digits is refused with `400` (a new client-visible, pre-beta contract); the one-time fingerprint change of some float literals (ruling X-16) stands. The README's manual re-publication procedure (set the PUBLISHED outbox row back to `PENDING` with `available_at = now()`), proven by `FanoutIntegrationTest`, is adopted as the runbook procedure; remediation step R8.6 moves it into the runbook unchanged.

Fan-out is disabled by default and uses its own validated `hookrelay.fanout` properties.
Activation requires both a reviewed-rollout flag and an explicit acceptance cutoff.
Unprocessed older events are quarantined, not silently suppressed with zero-recipient
markers. Broker byte/overflow policies, legacy-message review and backlog decisions
remain deployment gates. `findPublishedWithoutSnapshot(projectId,limit)` provides
bounded operator reconciliation (60-second grace, at most 100 IDs, five-second query
limit); there is no automatic republish or retention job. No new schema migration or
dependency was required; V8–V11 supply the persistence invariants. See
[Step 2 rollout and verification](PHASE_3_STEP_2_VERIFICATION.md).

## ADR-014: Test seams for outbound delivery verification

**Status:** accepted (remediation step R0.2, 2026-11-23). R7.4 consolidates the testing ADRs.

**Context.** No test could start the dispatcher or deliver to a real TLS endpoint (audit H-11).
There were three obstacles. Address validation was a static method that rejects loopback
unconditionally, with no bean to substitute. The transport trusted only `SSLContext.getDefault()`,
so a test CA required JVM-global mutation. Every class started its own containers and had no base
class that could enable the dispatcher.

**Decision.** Production code gains two additive seams. Each has a production implementation and
no test flag:

1. **`SsrfAddressPolicy`** (`security.ssrf`) has two methods, `validate(InetAddress)` and
   `isPortAllowed(int)`. The only production bean is `PublicInternetAddressPolicy`: its address
   rules are the former static `validateAddress` body, unchanged, and `isPortAllowed` returns
   `port == 443`. `DefaultSsrfUrlValidator` checks literal hosts, resolved answers and explicit
   ports through the policy. `SsrfSafeWebhookTransport` validates every DNS answer through the
   policy before it connects. The transport still connects to `uri.getPort()` when the URL has a
   port. Production URLs cannot carry a port other than 443, because the URL validator rejects them
   at registration and again at delivery time. The static `SsrfAddressValidator` was deleted.
2. **Optional SSL bundle.** `hookrelay.delivery.transport.ssl-bundle` (`WebhookTransportProperties.sslBundle`)
   names a Spring Boot SSL bundle (`spring.ssl.bundle.*`, from Boot's always-active
   `SslAutoConfiguration`). When it is set, the transport builds its `SSLContext` from that bundle.
   When it is unset or blank (the production default; no committed YAML sets it), the transport
   uses the JDK default trust store. An unknown bundle name fails context startup. Hostname
   verification does not change. A private-CA receiver pilot would use the same mechanism.

The test source set (`com.hookrelay.testsupport`) supplies `@Primary` replacements through an
imported `@TestConfiguration`. `StaticDnsResolver` maps `receiver.test` to `127.0.0.1`.
`LoopbackReceiverAddressPolicy` admits exactly `127.0.0.1` plus the ports of running in-process
`TlsReceiver` fixtures and delegates everything else to the production policy. The test bundle
`webhook-test` trusts only certificates that `keytool` generates per run. The receiver binds
`127.0.0.1` on an ephemeral port, so neither a privileged port nor `sysctl` is needed (ruling
X-01). Because `EndpointUrls.canonical` drops ports, end-to-end tests register the endpoint through
`EndpointService` and then store the ported receiver URL through SQL. This is a documented
test-only workaround.

The tests share one PostgreSQL and one RabbitMQ container per JVM. Each Spring context gets its
own database and virtual host. `AbstractHookRelayIntegrationTest` (contexts closed after each
class) and `AbstractDispatcherEnabledIntegrationTest` are the two context flavours. Static test
defaults live in `src/test/resources/application-test.yml`, which is never packaged. See
[`docs/testing.md`](testing.md).

**Consequences.** Production behaviour is unchanged: the SSRF rules, messages and port rule are
the same, and the SSRF unit tests pass unchanged. The production context has exactly one
`SsrfAddressPolicy` bean and no bundle configured. Step R8.1 adds a fail-closed startup assertion
that the primary policy in the `prod` profile is `PublicInternetAddressPolicy`. Until then, the
guarantee rests on `LoopbackReceiverAddressPolicy` existing only in the test source set, which the
boot jar does not contain.

**Alternatives rejected (recorded by R7.4 from the R0.2 specification).** `jdbc:tc:` URLs or
container reuse (no RabbitMQ equivalent; reuse leaks state between runs); `@ServiceConnection`
(needs the new `spring-boot-testcontainers` dependency and does not isolate contexts); a separate
`integrationTest` source set (the `e2e` JUnit tag splits the tasks instead, R0.3); a privileged
port 443 for the receiver, a Docker `socat` chain or a WireMock container (sysctl or extra
images, and TLS would not terminate in a fixture the test controls); `SSLContext.setDefault` or
JVM-wide trust-store properties (global mutable state across test classes); BouncyCastle for
certificates (`keytool` suffices).

**Evidence (cross-check by remediation step R7.4, 2026-12-03).** Seams: `PublicInternetAddressPolicyTest`,
`DefaultSsrfUrlValidatorTest`, `SsrfSafeWebhookTransportSslBundleTest`. Harness:
`SharedContainersTest`, `LoopbackReceiverAddressPolicyTest`, `TlsReceiverTest`,
`HarnessContextIntegrationTest`, `DispatcherEnabledContextIntegrationTest`, `PollTest`,
`MutableClockTest`, `RacesTest`. Every class exists under `backend/src/test/java` and runs in
`./gradlew check` (R7.4 completion report). No separate testing ADR was written: this record and
[`testing.md`](testing.md) are the testing decisions, and the README section
[Build and verification](../README.md#build-and-verification) links both.

## ADR-015: Webhook signing protocol — Standard Webhooks compatible

**Status:** accepted (remediation step R1.3, 2026-11-23; decision point 1 implemented by R1.3b,
2026-11-26). Addresses audit findings H-06, M-27, the documentation part of M-29 and the example
part of L-24. All four decision points are implemented.

**Context.** The signer already used the Standard Webhooks construction: the headers
`webhook-id`, `webhook-timestamp` and `webhook-signature`, and a `v1` HMAC-SHA256 over
`id.timestamp.body` with base64 output. Secrets, however, were issued as `whsec_` plus
*URL-safe base64 without padding*, and the signer decoded them only with the URL-safe alphabet.
Standard Webhooks libraries decode the secret with the *standard* alphabet, so about three out of
four secrets (those containing `-` or `_`) failed or produced a different key there. No
known-answer vector pinned the algorithm, and no receiver-side contract was documented. No
customer has stored a secret yet, so the format can still change.

**Decision.**

1. New secrets are `whsec_` followed by the standard base64 encoding, with padding, of 32
   `SecureRandom` bytes (44 characters after the prefix, matching `^[A-Za-z0-9+/]{43}=$`).
2. The signer decodes secrets with a dual-alphabet rule. After stripping `whsec_`, material that
   contains `-` or `_` is decoded with the URL-safe alphabet, and any other material with the
   standard alphabet. Material that contains characters of both alphabets is rejected with
   "Signing secret mixes base64 alphabets". The alphabets differ only in the characters for
   values 62 and 63, so the rule is unambiguous; unpadded material without `-`/`_` decodes
   identically under both. The key must still decode to exactly 32 bytes.
3. The wire format does not change: `webhook-id` (delivery UUID), `webhook-timestamp` (Unix
   seconds), `webhook-signature: v1,<base64>`. The header is documented as a space-separated list
   so dual signatures during a future rotation overlap need no format change.
4. [`receiving-webhooks.md`](receiving-webhooks.md) is the receiver contract: request,
   headers, envelope, secret, verification algorithm, 300-second timestamp tolerance, retries,
   vectors, examples and the compatibility statement.

**Rationale.** Receivers can use maintained Standard Webhooks libraries instead of writing a
HookRelay-specific verifier. Changing the format costs nothing before the first external beta.

**Consequences.**

- URL-safe secrets issued before this change keep working with HookRelay's own signer, but only
  through the dual decoder. Standard Webhooks libraries do not decode them correctly. Operators
  should rotate such secrets (`POST /v1/endpoints/{id}/rotate-secret`) before the external beta.
  No production customers exist, so only development and test endpoints are affected.
- Stored ciphertexts are unchanged and no migration is needed; only newly generated plaintext
  secrets change shape.
- Rollback: the old decoder rejects `+` and `/`. Rolling the signer back after new secrets were
  issued would break signing for those endpoints, so either keep the dual decoder when reverting
  the generator or rotate the affected secrets.
- The HMAC key cache, AES-GCM additional authenticated data and dual signing are out of scope
  (R2.3 and later).

**Alternatives rejected.**

- Keep URL-safe secrets and document a HookRelay-specific format with its own SDK: every receiver
  would need a custom verifier.
- Accept only the standard alphabet and rotate every existing secret: it breaks development and
  test fixtures for no customer benefit, while the dual decoder is unambiguous and costs two
  character scans.
- Emit dual signatures now: no rotation overlap exists yet, and the documented list format allows
  adding them later.

**Verification.** Known-answer vectors are computed with OpenSSL 3.6.2
(`openssl dgst -sha256 -mac HMAC -macopt hexkey:...`) and Python's `hmac`. They are asserted in
`HmacSha256WebhookSignerTest`: vector A, vector B (the documented envelope), and key K2 in its
standard, unpadded and legacy URL-safe spellings, all giving the same signature. They are also
published in `receiving-webhooks.md`, and `ReceivingWebhooksDocumentationTest` asserts their
presence. The Gradle test task declares the document as an input, so editing it re-runs the
test. `AesGcmSigningSecretServiceTest` asserts the generated format (44 characters, `=` padding,
standard decoding to 32 bytes) and checks generated secrets against an independent
`javax.crypto.Mac` keyed with `Base64.getDecoder()`, which is what Standard Webhooks libraries do.
`EndToEndDeliveryIntegrationTest` verifies real deliveries the same way.

**Evidence (cross-check by remediation step R7.4, 2026-12-03).** `HmacSha256WebhookSignerTest`
(known-answer vectors A, B and K2), `AesGcmSigningSecretServiceTest` (standard base64 with padding
for new secrets), `ReceivingWebhooksDocumentationTest` (the receiver contract's vectors and
examples), `EndToEndDeliveryIntegrationTest` (every delivered signature verified by independent JDK
HMAC code). The Compose end-to-end smoke (`scripts/verify-compose.py --e2e`, R7.3) verifies the
signatures of the packaged image in Python. All classes exist and run in `./gradlew check`.

## ADR-016: Default-deny admission without Spring Security

**Status:** accepted (remediation step R2.1, 2026-11-25). Addresses audit finding H-02 and the
first half of L-06 (decision D-07 of the remediation plan).

**Amendment (step A.2 of [AUTH_PLAN.md](AUTH_PLAN.md), 2026-12-05).** Amended by ADR-029:
`/v1/console/**` is admitted by the Spring Security resource-server chain; every other path is
unchanged. Spring Security's `StrictHttpFirewall` now also sees every request after these filters,
so a non-canonical path they resolve and admit (`/v1;x/events` with a valid key) is answered with
the same 400 problem instead of being served (decision D-A16).

**Context.** `ApiKeyAuthenticationFilter` and `RequestBodySizeLimitFilter` decided whether they
applied with `getRequestURI().startsWith("/v1/")` after removing the context path. The servlet
request URI is the raw request-target, while Spring MVC routes on the percent-decoded segments
with `;parameters` removed. `POST /v1;x/events` and `POST /%76%31/events` therefore reached the
event controller with authentication, rate limiting and the body cap skipped: the 1,025-byte test
body was parsed before `TenantContext.require()` answered 401. Unknown paths answered 404 to
anonymous clients, which disclosed routing, and 401 responses carried no challenge.

**Decision.**

1. **Default-deny.** Both filters run for every request dispatch; neither overrides
   `shouldNotFilter`. The only authentication exemption is `GET` or `HEAD` on exactly
   `/actuator/health`, `/actuator/health/liveness` or `/actuator/health/readiness`. The match is
   case-sensitive, without prefixes or a trailing slash. `/error`, `/` and unknown paths are not
   exempt.
2. **Decision path.** `AdmissionPath` parses the request with Spring's `RequestPath.parse(uri,
   contextPath)`, the parser `DispatcherServlet` uses for `PathPattern` matching. The allowlist is
   matched against the decoded, parameter-free path within the application, which is the path
   the router matches.
3. **400 when normalization would change the path.** A request-target that is not canonical is
   answered with a 400 problem ("Request path is not acceptable", `Cache-Control: no-store`)
   before authentication. Rejected shapes: malformed escapes or a context-path mismatch, two
   consecutive separators, a segment that holds only `;parameters`, a `.` or `..` segment (also
   when percent-encoded), and a decoded segment containing `/`, `\` or an ISO control character.
   The rules cover the context path portion too. Only a fixed reason code is logged, at DEBUG;
   the raw path is never logged. `UrlPathHelper` was rejected as the mechanism because it
   collapses `//` silently, so the "changed by normalization" rule could not be applied to it.
4. **Filter order.** Authentication (`HIGHEST_PRECEDENCE + 10`) runs before the body cap
   (`+ 20`), so an unauthenticated request is rejected before up to 264 KiB is buffered. The body
   cap has no exemption; for a probe without a body it costs one empty read.
5. **Dispatcher types.** Both registrations cover `REQUEST`, `ASYNC` and `ERROR`. As
   `OncePerRequestFilter`s they keep the defaults that pass `ASYNC` and `ERROR` dispatches through
   (`shouldNotFilterAsyncDispatch` and `shouldNotFilterErrorDispatch` are not overridden). The
   container's error dispatch to `/error` must never become a 401: that would hide every 500 and
   every Tomcat-level 4xx behind an authentication failure. The tenant context is already cleared
   when the error dispatch runs. A client's own `GET /error` is a `REQUEST` dispatch and is denied
   like any other path.
6. **One problem shape.** `ProblemResponseWriter` writes the filters' 400, 401, 413 and 429
   bodies with Spring Boot's mapper, in the same shape as the controller path (`type`
   `about:blank`, `title`, `status`, `detail`, `timestamp`). Every 401 carries
   `WWW-Authenticate: ApiKey realm="hookrelay"` and `Cache-Control: no-store`: the entry point's
   and the controller path's (`ApiExceptionHandler`, reached only if a controller runs without a
   tenant context).
7. **No Spring Security.** The existing filters solve the problem with no new dependency. The
   revisit trigger is the first dashboard or user authentication (sessions, roles, CSRF), at which
   point Spring Security replaces this mechanism.

**Consequences.**

- Contract change (ruling X-07): every unauthenticated request to a non-allowlisted path on the
  application port answers 401 where it used to answer 404, including `/actuator/metrics`,
  `/actuator/prometheus` and `/actuator/info`. With a valid key those still answer 404.
- Authenticated requests to any path, not only `/v1/`, consume the project's request allowance.
- Rollout: a load balancer or uptime probe that uses another path (for example
  `/actuator/health/` with a trailing slash) now receives 401. Check probe paths before deploying.
- Tomcat 11 itself rejects some shapes with its own 400 before the filters run (`%2F`, `%5C`, `%00`,
  invalid escapes, raw backslashes) and refuses `TRACE` with 405. These are the current defaults
  (`encodedSolidusHandling=reject`, `allowBackslash=false`, `allowTrace=false`); R8.1 pins them
  (ruling X-08). `AdmissionPath` rejects the same path shapes itself, so path admission does not
  depend on those defaults; the `TRACE` refusal does until R8.1 pins it.
- Unauthenticated traffic is not rate limited by the application. Per-IP limits and slow-client
  timeouts remain edge controls (R8.3).
- When R6.1 moves Actuator to the private management port, the allowlist entries for the
  application port are removed there.

**Alternatives rejected.** Spring Security now (a large change before user authentication
exists); a `HandlerInterceptor` (unknown routes and non-MVC paths would bypass it, so it is not
default-deny); 404 instead of 400 for non-canonical paths (400 is accurate and discloses nothing
about routing); the body cap before authentication (it buffers bodies of anonymous requests);
allowlisting `/actuator/**` (exact paths only).

**Verification.** `AdmissionPathTest` covers the rejection and normalization table and the
allowlist. `ProblemResponseWriterTest` and `ApiExceptionHandlerTest` cover the problem shape
and the 401 headers. `HttpSecurityIntegrationTest` sends the adversarial matrix byte-for-byte
through `RawHttpClient` to the embedded server under the context path `/relay`.
`scripts/verify-compose.py` asserts 401 and the challenge headers for `/actuator/metrics`
against the built image.

**Amendment (remediation step R6.1, 2026-12-02; ruling X-07).** Actuator moved to the private
management port (ADR-011 amendment, ADR-022), so the application port's allowlist is removed, as
the consequences above announced: `AdmissionPath` no longer has an unauthenticated probe set, and
the authentication filter has no exemption at all. Every request to the application port,
including `GET` and `HEAD` on the three former health probe paths, answers 401 without a valid
key; with a key, every `/actuator/...` path answers 404. Contract change: a load balancer or
uptime probe must use `/actuator/health/liveness` or `/actuator/health/readiness` on the
management port (R8.2 points the container `HEALTHCHECK` there). `AdmissionPathTest` lost its
allowlist test; `HttpSecurityIntegrationTest` now asserts 401 with the challenge headers for the
former probe paths and 404 with a key.

**Evidence (cross-check by remediation step R7.4, 2026-12-03).** `AdmissionPathTest` (the
normalization rules), `HttpSecurityIntegrationTest` (bypass attempts, 401 headers, body caps over
a real server; with `RawHttpClientTest` for byte-exact request targets), `ApiExceptionHandlerTest`,
`ProblemResponseWriterTest`, and `ApiStatusContractIntegrationTest` (401, 413 and 429 on all 19
operations, R7.2). Edge per-IP rate limiting stays a deployment requirement (ruling X-19; pending
step R8.3). All classes exist and run in `./gradlew check`.

## ADR-017: Delivery execution model and claiming

**Status:** accepted for the execution model (remediation step R3.1, 2026-11-25; audit findings
H-03, H-04, L-11 and L-25), for claiming (remediation step R3.2, 2026-11-26; audit findings
H-09, M-11, M-12 and M-30, and the lock-order part of H-07) and for set-based housekeeping and
the database-clock rule (remediation step R3.3, 2026-11-26; audit findings M-31, L-10, and the
store part of M-06 and M-10). The claiming sections follow the execution model below; the
housekeeping addendum closes the record.

**Context.** Every `@Scheduled` loop shared Spring Boot's single scheduler thread, and
`DeliveryDispatcher.pollAndDispatch` executed each webhook request inline on it. One slow
endpoint therefore stalled outbox publishing, lease recovery, horizon expiry and every other
tenant. `hookrelay.delivery.transport.total-timeout` was validated and never applied: per-read
timeouts cannot stop a receiver that answers one byte at a time, so an attempt could outlive its
60 s lease, be recovered as `LEASE_EXPIRED`, and be sent again while its real outcome was
discarded by the lease fence. The in-memory admission check was check-then-act, a release could
unbox a missing counter, and shutdown interrupted in-flight attempts.

**Decision (execution model).**

1. **Scheduler isolation.** `spring.task.scheduling.pool.size=4` with the thread name prefix
   `hookrelay-sched-`: one thread each for the outbox publisher, the dispatcher poll, lease
   recovery and horizon expiry. All loops use `fixedDelay`, so a loop never overlaps itself.
   `shutdown.await-termination=true` (15 s) lets a loop finish its statement at shutdown.
2. **Bounded worker pool.** Attempts run on `deliveryWorkerExecutor`, a `ThreadPoolExecutor` with
   `max-concurrent-claims` platform threads (`delivery-worker-N`). The poller is the only
   submitter. It reserves a worker before claiming a row and claims at most
   `min(max-concurrent-claims, workers - inFlight)` rows per poll; with no free worker it neither
   queries nor claims, so due work waits in PostgreSQL (no lease churn, no in-memory backlog). The
   hand-off queue holds as many tasks as the pool has threads. The specification asked for a
   `SynchronousQueue`, but a worker that has just finished a task is briefly neither running nor
   waiting for work, and a zero-capacity hand-off rejects the next submission in that window (a
   JDK-only reproduction recorded 70,686 rejections in 1.24 million submissions made strictly
   within the worker count). With a queue of the pool size, rejection is impossible and a queued
   task waits only for that window. `AbortPolicy` remains the guard: a rejected claim is handed
   back by `DeliveryStore.releaseClaim` (`WORKER_SATURATED`), a single fenced UPDATE (project,
   id, `IN_PROGRESS`, lease token, no `STARTED` attempt) that makes the delivery due at the
   database clock, capped at the cycle deadline, without an attempt. The bean is a non-default
   autowire candidate injected by its qualifier, so it neither displaces Spring Boot's
   `applicationTaskExecutor` nor becomes an `@Async` or MVC executor.
3. **Total deadline inside HttpClient 5.** `total-timeout` defaults to 10 s and must be positive.
   Immediately before `execute`, a single daemon watchdog thread (`webhook-deadline`) schedules
   `HttpPost.abort()`; the schedule is cancelled when the attempt ends (cancelled schedules are
   removed at once). `abort()` closes the connection, so a blocked connect, handshake, header wait
   or body read fails. If the request was aborted and no status line had arrived, the transport
   throws `TOTAL_DEADLINE_EXCEEDED` (retryable). If the status line had arrived, the
   status-derived outcome stands (2xx stays `SUCCEEDED`: the receiver acknowledged), the error
   code is `TOTAL_DEADLINE_EXCEEDED`, the body is dropped and `durationMs` covers the whole
   attempt. Interrupting the worker thread was rejected because blocking socket I/O is not
   interruptible; `Future.get(timeout)` around `send` was rejected because the blocked thread and
   its connection would leak.
4. **Deadline shorter than the lease by construction.** `DeliveryTimingInvariants` aborts startup
   unless the attempt budget plus a preparation margin fits into the lease (below),
   `response-timeout <= total-timeout`, `max-connections >= max-concurrent-claims` and
   `spring.task.scheduling.pool.size >= 4`. `max-connections-per-route` defaults to
   `max-connections`: connections are never reused, so the pool only limits concurrency, and a
   route (one pinned `IP:port`) can be shared by several endpoints that a lower cap would make
   wait for each other. The startup rule alone did not bound an attempt that started late in its
   lease: the lease starts at the claim, and the worker's preparation (body and secret reads,
   decryption, signing, the `startAttempt` transaction, each possibly waiting up to 2 s for a pooled
   connection) runs before the request (CodeRabbit PR #26 B8). `DeliveryStore.startAttempt`
   therefore also requires, against the database clock and under the delivery row lock, that at
   least the attempt budget (`DeliveryTimingInvariants.attemptBudget`, `connect-timeout +
   handshake-timeout + total-timeout + 5 s`, 21 s by default) of the lease remains; otherwise it
   hands the claim back in the same transaction (`RETRY_SCHEDULED`, `LEASE_BUDGET_EXHAUSTED`, no
   attempt row or counter) and the worker sends nothing. Renewing the lease was rejected: it would
   need a write per attempt and a fence of its own, while a fresh claim gets a full lease.

   **Amendment (PR #26 review, issue 1).** The first form of the startup rule accepted
   `lease-duration` equal to the attempt budget, and the run-time check then handed back every
   claim, because some of the lease is always spent before the check: on PostgreSQL 18.7 three
   claims with a 21 s lease had 20,951 to 20,986 ms left and no webhook was ever sent. The rule is
   now `attempt budget + preparation margin <= lease-duration`
   (`DeliveryTimingInvariants.minimumLease`). The margin is the larger of 5 s and 4 x
   `spring.datasource.hikari.connection-timeout`, read from the running Hikari pool, also behind a
   JDBC wrapper (the floor alone for another pool, logged at WARN at startup): the worker takes a
   pooled connection four times between the claim and the check (delivery read, body read,
   endpoint read, the `startAttempt` transaction), and each
   wait can last up to the timeout and still succeed; the 5 s floor covers decryption, signing,
   task hand-off and a JVM pause. The defaults need 21 s + 8 s = 29 s, and the default lease of
   60 s leaves 31 s. A hand-back is now due 5 s later (`DeliveryStore.LEASE_BUDGET_HAND_BACK_DELAY`,
   capped at the cycle deadline) instead of at once: it means preparation was slower than the
   margin, usually a slow database or pool, and an immediate re-claim at the next 250 ms poll
   would add load to it; 5 s is no longer than the shortest first retry the default schedule
   draws. Each hand-back increments `hookrelay.delivery.lease_budget_exhausted` (no tags) and is
   logged at WARN at most once per minute per instance (DEBUG otherwise, with the number not
   logged at WARN), so a recurring hand-back is visible without flooding the log. The loop stays
   bounded by the cycle deadline and spends no attempt; consuming an attempt for it was rejected,
   because the cause is the platform's, not the receiver's (the preflight-release rule).
   Verification: `DeliveryTimingInvariantsTest` (a lease equal to the budget and one second below
   budget + margin are rejected, budget + margin accepted, the margin formula, the pool wait read
   from Hikari), `DispatcherEnabledContextIntegrationTest` (startup fails with the pool wait in the
   message), `DeliveryWorkerIntegrationTest` (three claims at the smallest accepted lease all send
   their webhook; a hand-back is due 5 s later, capped at the deadline, and counted) and
   `DeliveryWorkerTest` (one WARN line for three hand-backs, each counted).
5. **Graceful drain.** `DeliveryDispatcher` is a `SmartLifecycle` in
   `WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE` (`Integer.MAX_VALUE - 1024`, the phase of
   the web server's graceful shutdown; the specification named
   `WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE`, which Spring Boot 4.0 deprecated for
   removal with the same value). `stop(callback)` clears the running flag under the lock that
   worker reservation takes, so a claim either starts before the stop and is waited for, or does
   not start. It then waits off the caller's thread for in-flight attempts, up to
   `spring.lifecycle.timeout-per-shutdown-phase` minus 1 s, so the web server drains in the same
   phase and budget. All three loops return at once while the dispatcher is not running, and a
   poll re-checks the flag before each further claim. Attempts still running when the drain
   times out are logged at WARN; bean destruction then interrupts the workers and closes the
   transport's sockets, and lease recovery reschedules those deliveries.
6. **Thread-safe admission.** `DispatchControlService` guards `tryAcquire` and `release` with one
   `ReentrantLock` (a few map operations; the counter maps stay concurrent for lock-free reads).
   `release` uses `computeIfPresent` and never goes below zero. An `InstantSource` constructor
   makes rate-window tests deterministic.
7. **Lease owner.** `lease_owner` is `hookrelay.delivery.dispatcher.instance-id`, by default
   `<hostname>-<pid>` sanitized to `[A-Za-z0-9._:-]{1,80}`, the alphabet `DeliveryStore.claim`
   enforces. Fencing still relies on the random lease token, not on the owner.

**Consequences.**

- Up to `max-concurrent-claims` attempts run at once per instance; one tenant holds at most
  `max-concurrent-per-project` of them. A worker and a scheduler thread are platform threads; the
  default footprint is 16 workers, 4 scheduler threads and one watchdog thread.
- New reason codes (ruling X-04): `TOTAL_DEADLINE_EXCEEDED` (attempt) and `WORKER_SATURATED`
  (claim hand-back, no attempt); the decision 4 amendment adds `LEASE_BUDGET_EXHAUSTED` (claim
  hand-back, no attempt; CodeRabbit PR #26 B8). `last_error_code` has no CHECK constraint, so all
  three are additive. The X-04 list in the remediation plan predates `LEASE_BUDGET_EXHAUSTED` and
  is a frozen record: R6.1's bounded `error_code` tag catalogue must include it (the full set is
  `DeliveryErrorCodes` plus the transport categories).
- Shutdown takes up to the receiver latency of in-flight attempts, at most the phase budget.
- At-least-once stays the contract: an attempt that outlives the drain is recovered and sent again.
- R3.1 itself needed no migration and left the claim SQL, lock order and housekeeping SQL
  unchanged; R3.2 replaced the claim and the lock order (below), and R3.3 owns housekeeping.

**Alternatives rejected.** A separate worker deployment (operational cost without benefit at beta
scale); a virtual thread per delivery without a bound (unbounded attempts and connections); a
Spring `ThreadPoolTaskExecutor` (equivalent, but a second lifecycle participant); a global
`synchronized` on the dispatcher instead of a lock in the admission service (workers release from
their own threads, so the admission object must own its invariant).

**Verification.** `SsrfSafeWebhookTransportDeadlineIntegrationTest` (slow-drip body and silent
receiver over real TLS, watchdog cancellation), `DeliveryExecutionIsolationIntegrationTest`
(another tenant delivered within 2 s while a slow tenant holds its slots, lease recovery keeps
ticking, client-side thread names, in-flight bound sampled from PostgreSQL),
`DeliveryDispatcherLifecycleIntegrationTest` (context close drains in-flight attempts and claims
nothing more), `DeliveryDispatcherTest`, `DeliveryTimingInvariantsTest`,
`DispatchControlServiceTest` (32 concurrent callers over 200 iterations) and the `releaseClaim`
cases of `DeliveryStoreIntegrationTest`. The outbox-progress-under-saturation scenario is R3.5's
scenario S10 (ruling X-12).

### Fair set-based claiming, per-endpoint fleet exclusion and canonical lock order (R3.2)

**Context.** Every delivery mutation called `DeliveryStore.lock()`, which took
`project_dispatch_controls FOR UPDATE`, the endpoint control row, the `endpoints` row and the
delivery row, about seven statements before the real work. All of a tenant's delivery
transactions were serialized across instances on one row (audit M-12), although admission was
in memory anyway and the control rows were never updated (M-30). The poller listed due rows
fleet-wide by `ORDER BY next_attempt_at LIMIT free` and skipped rows in memory, so one tenant's
old backlog starved every other tenant (H-09): on the R3.1 code, a fresh project's 3 due rows got
0 claims behind another project's 200-row backlog. The fleet-wide polling queries could not use
the project-leading V11 indexes (M-11).

**Decision (claiming).**

1. **One claim transaction, three statements, READ COMMITTED.**
   `DeliveryStore.claimBatch(owner, lease, free, perProjectBatch, saturatedProjects)`:
   - *Statement 1, candidates (no locks).* For every enabled, nondeleted endpoint of a project
     that is not saturated and that has no `IN_PROGRESS` delivery, take its head: the oldest
     delivery by `(next_attempt_at, created_at, id)` that is `PENDING` or `RETRY_SCHEDULED`, due
     (`next_attempt_at <= now()`), inside its cycle deadline and below its attempt budget. Keep
     at most `perProjectBatch` heads per project (`row_number()` per project) and the `free`
     oldest heads overall.
   - *Statement 2, exclusion.* `SELECT ... FROM endpoint_dispatch_controls c JOIN
     unnest(project_ids, endpoint_ids) ... ORDER BY c.endpoint_id FOR UPDATE OF c SKIP LOCKED`.
     A control row that another claim holds is skipped: that endpoint waits for the next poll.
     The locks last until commit.
   - *Statement 3, fenced claim.* `UPDATE deliveries ... FROM unnest(project_ids, ids)` for
     exactly the candidates whose control row statement 2 locked. It re-checks every statement-1
     predicate, including "no `IN_PROGRESS` delivery for this endpoint", and sets `IN_PROGRESS`,
     `lease_owner`, `lease_token = gen_random_uuid()` and `lease_expires_at = clock_timestamp() +
     lease`, `RETURNING d.*`.

   Statement 3 is separate from statement 2 on purpose. Under READ COMMITTED each statement takes
   a new snapshot, so statement 3 sees an `IN_PROGRESS` row that another instance committed after
   statement 1 ran, and then claims nothing for that endpoint. One CTE that locked and updated
   would evaluate that check against a snapshot taken before the lock was acquired. `now()` (the
   transaction start) is the due-time reference of all three statements. The arrays are bound as
   `uuid[]` with `Connection.createArrayOf("uuid", ...)` (Spring's `SqlArrayValue`); the
   saturated list is an empty array, never NULL.

   Statement 1 is written as a loose index scan, a `LATERAL ... LIMIT 1` head probe per active
   endpoint on `idx_deliveries_endpoint_due`, instead of the specified `DISTINCT ON (endpoint_id)`
   over the whole due set. Both return the same rows: every endpoint-level predicate (endpoint
   active, project not saturated, nothing in flight) holds for all rows of one endpoint or for
   none, so it can be applied before the head probe. The `DISTINCT ON` form failed the EXPLAIN
   gate: with 50,000 due rows on 1,000 endpoints PostgreSQL 18.7 chose a sequential scan and an
   external-merge sort of all 50,000 rows (32 ms). The lateral form reads one index entry per
   endpoint, its largest sort orders the 1,000 heads, and it ran in 3.6 to 4.9 ms with a generic
   and a custom plan. Its cost grows with the number of active endpoints, not with a backlog.

   `claim(projectId, id, owner, lease)` is the single-row variant: statement 1 restricted to one
   `(project_id, id)`, then the same statements 2 and 3. It does not require the row to be its
   endpoint's head, so only `claimBatch` guarantees per-endpoint order; the dispatcher uses
   `claimBatch` only.
2. **Exactly one attempt in flight per endpoint, fleet-wide, in due order.** Statement 1 offers
   only heads of endpoints with nothing in flight, statement 2 serializes claims of one endpoint
   across instances without waiting, and statement 3 re-checks on a fresh snapshot.
   `max-concurrent-per-endpoint` and `rate-per-endpoint-per-second` are removed: with one attempt
   in flight per endpoint the start rate is bounded by the attempt latency, and a fleet-wide
   per-endpoint pacing limit would need database-backed admission (deferred until a customer
   needs it). `DeliveryDispatcherProperties` binds with `ignoreUnknownFields = false`, so a
   removed key left in a deployment fails startup instead of being ignored.
3. **Per-project admission is per instance and approximate** (M-30, accepted and documented).
   Before a claim, `DispatchControlService.saturatedProjects(max-concurrent-per-project,
   rate-per-project-per-second)` lists the projects that are at their in-flight limit or start
   rate on this instance; the claim skips them and returns at most `max-concurrent-per-project`
   rows of one project. The dispatcher counts each claimed row with `acquire(projectId)` and
   releases it when its attempt ends. N instances can together run up to N times the limit for
   one project, a project just below its limit can exceed it on one instance by up to one claim's
   batch, and the counters reset on restart. Housekeeping still used `tryAcquire` until R3.3
   removed admission from it (addendum below). With the dispatcher's per-claim project batch equal
   to `max-concurrent-per-project`, that one-instance overshoot is at most `2 x
   max-concurrent-per-project - 1` attempts. `DispatchControlServiceTest` drives the real
   dispatcher's path (`saturatedProjects`, claim, `acquire`) to reach that bound exactly, and races
   it against 32 worker threads releasing admission without exceeding it. `tryAcquire`, which had no
   production caller after R3.3, was removed after the PR #26 review (CodeRabbit B14).
4. **Control rows exist for every endpoint.** Statement 2 can lock only rows that exist. V12
   backfills one row per endpoint. `FanoutStore.create` and `createSubscribed` insert the rows of
   their recipients in the fan-out statement: the same snapshot as recipient selection, the same
   transaction as the deliveries, `endpoint_id` order, and `ON CONFLICT DO NOTHING`, which locks
   no existing row and therefore never waits for a claim. `DeliveryStore.ensureControlRows()`
   inserts missing rows (anti-join over `endpoints`, at most 1,000 per call, `endpoint_id` order)
   at the start of every lease-recovery tick, so a delivery whose endpoint lost its row is
   claimable again within one recovery interval.
5. **Worker mutations lock only their delivery row.** `lock()` is deleted. `startAttempt`,
   `finishAttempt`, `recoverExpired`, `releasePreflightFailure`, `cancel` and `expireHorizon` run
   `SELECT * FROM deliveries WHERE project_id=? AND id=? FOR UPDATE`, check their fences in Java
   against `clock_timestamp()` read in the same transaction, and then write. Endpoint activity in
   `startAttempt` is a non-locking `EXISTS` read. The transition statement gained `AND
   (lease_token = ? OR ? IS NULL)`: worker paths pass their lease token, housekeeping and
   cancellation pass null. Under the row lock it always matches; if it ever did not, the
   transaction is rolled back instead of committing an attempt result without its delivery state.
6. **`project_dispatch_controls` is deprecated.** No code reads or writes it; V12 records the
   deprecation as a table comment, and remediation step R5.2 drops it after one release.

**Fencing predicates after R3.2** (every statement also carries `project_id`):

| Mutation | Row lock | Fence |
|---|---|---|
| `claimBatch`, `claim` | `endpoint_dispatch_controls` (`FOR UPDATE SKIP LOCKED`), then the delivery rows by the UPDATE | `status IN ('PENDING','RETRY_SCHEDULED') AND next_attempt_at <= now() AND cycle_deadline > now() AND cycle_attempt_count < max_attempts`, no `IN_PROGRESS` row for the endpoint, endpoint enabled and not deleted |
| `startAttempt` | the delivery row (`FOR UPDATE`) | Java: `IN_PROGRESS`, matching `lease_token`, lease not expired, inside the cycle deadline, below the attempt budget, endpoint active; no `STARTED` attempt (`uq_attempt_started` is the database guard); then `UPDATE ... WHERE status='IN_PROGRESS' AND lease_token=?` |
| `finishAttempt` | the delivery row (`FOR UPDATE`) | attempt: `id=? AND lease_token=? AND outcome='STARTED'`; delivery: expected status and `lease_token=?`; cycle: `terminal_status IS NULL` |
| `releasePreflightFailure` | the delivery row (`FOR UPDATE`) | Java: owns the live lease, no `STARTED` attempt; delivery: expected status and `lease_token=?` |
| `releaseClaim` (R3.1) | none beyond its single UPDATE | `status='IN_PROGRESS' AND lease_token=?` and no `STARTED` attempt |
| `recoverExpired` | the delivery row (`FOR UPDATE`) | Java: `IN_PROGRESS`, matching token, lease expired; attempts: `lease_token=? AND outcome='STARTED'`; delivery: expected status and `lease_token=?` |
| `expireHorizon` | the delivery row (`FOR UPDATE`) | Java: `PENDING` or `RETRY_SCHEDULED`, cycle deadline passed; delivery: expected status |
| `cancel` | the delivery row (`FOR UPDATE`) | Java: not terminal; attempts `STARTED` become `ABORTED`; delivery: expected status |

**Canonical lock order.** Every transaction that touches several of these tables acquires them in
the order `endpoint_dispatch_controls` (ascending `endpoint_id`) → `endpoints` → `deliveries` →
`delivery_attempts` → `delivery_cycles`, and none takes `project_dispatch_controls`.

| Transaction (owner) | Locks, in order | Notes |
|---|---|---|
| Claim (dispatcher, R3.2) | control rows by `endpoint_id` (`SKIP LOCKED`) → delivery rows (UPDATE) | never waits on a control row; never locks an `endpoints` row; may wait briefly on a delivery row held by a worker or housekeeping transaction, which never waits on a control row |
| Worker mutations (`startAttempt`, `finishAttempt`, `releasePreflightFailure`, `releaseClaim`, `recoverExpired`) and `expireHorizon`, `cancel` | one delivery row → its attempts → its cycle | one delivery subtree, so two such transactions cannot form a cycle |
| Housekeeping batches (R3.3) | delivery rows through a `FOR UPDATE SKIP LOCKED` subselect → attempts → cycles | skips rows that workers hold; never waits |
| Endpoint reconciliation (R4.2, amended after the PR #26 review) | in one statement: delivery rows `FOR UPDATE SKIP LOCKED` and their `endpoints` rows `FOR SHARE SKIP LOCKED` | never waits, so it cannot close a cycle; skips every row of an endpoint that an endpoint mutation holds; replay and fan-out's foreign-key checks share the endpoint row with it |
| Fan-out (`FanoutStore.create*`) | event row (`FOR UPDATE`) → inserts only: control rows (`ON CONFLICT DO NOTHING`, `endpoint_id` order), deliveries, cycles, `event_fanouts` | locks no existing delivery or control row |
| Control-row self-heal (`ensureControlRows`) | inserts only, `endpoint_id` order | same order as fan-out, so two first-time inserts of the same rows cannot deadlock |
| Replay (R4.3, ADR-020) | `endpoints` row (`FOR SHARE`) → delivery row (`FOR UPDATE`) → inserts: the new cycle, the audit row | never claims a delivery and never locks a control row; endpoint mutations that lock the `endpoints` row (`FOR NO KEY UPDATE` since the ADR-019 amendment of 2026-12-15; disable, URL change, R4.4 delete) wait for it, and it waits for them |
| Endpoint mutations that touch deliveries (R4.2 retarget, R4.4 delete and cancel) | control row (`FOR UPDATE`, waits) → `endpoints` row (`FOR NO KEY UPDATE` since the ADR-019 amendment of 2026-12-15, `FOR UPDATE` before) → delivery rows in bounded batches | specified here, implemented in Phase 4; replaces the reverse order of PR #19 (audit H-07) |
| Endpoint mutations that do not touch deliveries (enable, disable, rotate secret) | `endpoints` row | unchanged; claims never lock `endpoints` |
| Endpoint creation | `projects` row (`FOR NO KEY UPDATE` since the second ADR-019 amendment of 2026-12-15, `FOR UPDATE` before) → count → insert of the `endpoints` row | creations of a project serialize for the endpoint limit; foreign-key checks of the project's ingestion and fan-out (`FOR KEY SHARE`) do not wait for it |

The only transaction that waits on a control row is a Phase 4 endpoint mutation; claims skip
them. A claim updates only deliveries of endpoints whose control row it holds, so an endpoint
mutation for the same endpoint waits for the claim to commit and never holds those delivery rows
while the claim waits. Worker paths hold one delivery subtree and never wait on a control or an
endpoint row. No cycle is therefore possible; the R3.5 two-session test and the R4.4 deadlock
test prove it empirically.

**Amendment (remediation step R4.2, see ADR-019).** The endpoint URL update implements the row
"endpoint mutations that touch deliveries": the control row `FOR UPDATE` (inserted first with `ON
CONFLICT DO NOTHING` when the endpoint has none), the `endpoints` row `FOR UPDATE` (`FOR NO KEY
UPDATE` since the ADR-019 amendment of 2026-12-15), then delivery
rows in batches of at most 500 with `SKIP LOCKED`, so it waits only for a claim or another
endpoint mutation and never for a worker. `EndpointLifecycleIntegrationTest` races it against
claims without a deadlock. Endpoint reconciliation runs in the lease-recovery tick and locks
delivery rows with `SKIP LOCKED`. As first implemented it read `endpoints` without a lock, like the
other housekeeping batches, and could then commit a URL that a concurrent edit had superseded
(CodeRabbit PR #26 M1); it now also share-locks the endpoint rows it reads, with `SKIP LOCKED` (see
ADR-019, decision 5, and the table row above).

**Amendment (remediation step R4.4, see ADR-019).** Endpoint deletion implements the same row: the
control row, the `endpoints` row, the soft delete, then the queued delivery rows in batches of at
most 500 with `SKIP LOCKED`, at most 20 per request, under a 5 s `lock_timeout`. It never selects
or locks an `IN_PROGRESS` row. `finishAttempt` reads the endpoint's `deleted_at` without a lock, so
worker paths still lock only their delivery subtree, and the deleted-endpoint sweep, like the other
housekeeping batches, reads `endpoints` and locks delivery rows with `SKIP LOCKED` only. The
two-session deadlock test announced above is `EndpointDeletionLockOrderIntegrationTest`; the same
scenario against PR #19's order reproduced `40P01`.

**Indexes (V12).** `idx_deliveries_endpoint_due (endpoint_id, next_attempt_at, created_at, id)`
and `idx_deliveries_due_global (next_attempt_at, created_at, id)`, both `WHERE status IN
('PENDING','RETRY_SCHEDULED')`; `idx_deliveries_lease_expiry (lease_expires_at) WHERE
status='IN_PROGRESS'` and `idx_deliveries_cycle_deadline (cycle_deadline) WHERE status IN
('PENDING','RETRY_SCHEDULED')` for R3.3's housekeeping; `idx_deliveries_endpoint_inflight
(endpoint_id) WHERE status='IN_PROGRESS'` for statement 3's in-flight check. The V11
project-leading indexes stay for the API. The EXPLAIN gate (`DeliveryClaimPlanIntegrationTest`,
50,000 due rows) records that statement 1 uses `idx_deliveries_endpoint_due`;
`idx_deliveries_due_global` is used by no claim statement, and remediation step R5.2 drops the
unused one (ruling X-12) after confirming with production-like data. V12 builds the indexes with
plain `CREATE INDEX IF NOT EXISTS`, which holds a SHARE lock on `deliveries` until commit; that is
acceptable while V8 guarantees empty delivery tables at Phase 3 start. On a populated table the
operator builds them with `CREATE INDEX CONCURRENTLY` first (the V12 header gives the procedure;
the R8.6 runbook owns it). L-14 (blocking DDL of V6, V10 and V11 on populated non-delivery tables)
stays deferred and is recorded in the V12 header.

**Consequences (claiming).**

- A fresh tenant is served in the same poll as another tenant's older backlog, and one project
  gets at most `max-concurrent-per-project` rows per claim.
- A tenant's transactions no longer serialize on one row. A claim is three statements whatever
  its batch size; a worker mutation locks one row before its work.
- The poll cost grows with the number of active endpoints (one index probe each every polling
  interval), even when nothing is due. Revisit this with the throughput work of Phase 5 if the
  endpoint count grows by orders of magnitude.
- The dispatcher reserves all free workers before the claim and returns the reservations the
  claim did not use; a stop during the claim still drains the rows it returned.
- Under contention a claim can take less than it could. Statement 1 ranks a project's oldest heads
  before statement 2 skips control rows that another claim holds, so of two simultaneous claims
  the second may get none of the rows the first holds while the project has further idle
  endpoints. The first claim serves the project in that round and the next poll takes the rest;
  the R3.5 two-instance scenario measures it (1 to 5 of 238 to 269 polls per run locally).
- At-least-once delivery is unchanged.

**Alternatives rejected (claiming).** Keeping the project-wide lock and adding the worker pool
(throughput ceiling per tenant and the H-07 ordering hazard remain); a unique partial index on
`(endpoint_id) WHERE status='IN_PROGRESS'` as the only exclusion (concurrent batch claims would
abort on unique violations; it may come later as defence in depth); one select and one update per
delivery (N round trips, no fairness); locking and updating in one CTE (stale snapshot, see
above); locking the `endpoints` row with `SKIP LOCKED` (endpoint API mutations hold it and would
make claims skip endpoints during unrelated updates); the `DISTINCT ON` statement 1 (fails the
EXPLAIN gate, see above).

**Verification (claiming).** `DeliveryStoreIntegrationTest`: skewed-backlog fairness (fails on the
R3.1 poll path: 0 of 3 fresh rows claimed), no second claim for an endpoint with one in flight,
head-only per endpoint, a control row held by another session is skipped within 2 s and claimed
after release, the fresh-snapshot test through a package-private hook between statements 1 and 2,
two store instances racing over 400 rows on 16 endpoints (disjoint and complete claimed sets, never
two in flight per endpoint), disabled, deleted, expired, exhausted and saturated exclusions, the
control-row self-heal, `pg_locks` footprints of every worker mutation and of the claim, and the
transition token predicate. Mutation checks confirmed that the fresh-snapshot test fails with a
REPEATABLE READ claim or without statement 3's in-flight check, and that the skip test fails with
plain `FOR UPDATE`. `FanoutStoreIntegrationTest` (control rows per recipient, rolled back with the
fan-out, no wait on a locked row), `DeliveryClaimPlanIntegrationTest` (EXPLAIN gate),
`SchemaUpgradeIntegrationTest` (V11 to V12: indexes, backfill, deprecation comment),
`DispatchControlServiceTest`, `DeliveryDispatcherTest` and `DeliveryDispatcherPropertiesBindingTest`.

### Addendum: set-based housekeeping and the database-clock rule (R3.3)

**Context.** Lease recovery and horizon expiry listed rows with the JVM clock
(`listExpiredLeases(Instant.now(), 16)`, `listExpiredDeliveries(Instant.now(), 16)`) and asked
`DispatchControlService.tryAcquire` before each row, so housekeeping, which makes no network
call, was throttled by the outbound admission limiter: 16 rows per 5 s tick, about 28 hours for
100,000 deliveries whose deadline passed together (audit M-31). `finishAttempt` threw "Retry
time must not be in the past" whenever the worker's JVM clock lagged PostgreSQL by more than the
retry margin, failing every retryable result (L-10). Horizon expiry wrote `RETRY_HORIZON_EXPIRED`
also for disabled and deleted endpoints, so an operator could not tell exhaustion from a paused
or removed endpoint (store part of M-06 and M-10).

**Decision.**

1. **Set-based batches, no admission.** `DeliveryStore.recoverExpiredLeases(batch)` and
   `DeliveryStore.expireHorizons(batch)` process up to `housekeeping-batch-size` rows (default
   500, at most 1,000) per call. The dispatcher's recovery and expiry ticks repeat the call while
   a batch is full, at most `max-batches-per-tick` times (default 20, at most 100), and stop when
   the dispatcher stops; a failed batch is logged and ends that job's tick. Neither tick touches
   `DispatchControlService`; `tryAcquire` has no production caller any more (removed after the PR
   #26 review). The recovery tick
   still heals missing control rows once, before its batches.
2. **Lease recovery** is one READ COMMITTED transaction per batch:
   (A) `SELECT ... WHERE status='IN_PROGRESS' AND lease_expires_at <= statement_timestamp()
   ORDER BY lease_expires_at, id LIMIT ? FOR UPDATE SKIP LOCKED`; the database clock is read once
   and, per row in Java, `RetryScheduler.nextAttemptAt(cycle_attempt_count + 1, null, dbNow)`
   chooses `RETRY_SCHEDULED` or, when it returns null, the cycle budget is used or the time lies
   after `cycle_deadline`, `DEAD_LETTERED` (the backoff policy stays in one place, the scheduler);
   (B) `UPDATE delivery_attempts ... FROM unnest(project_ids, delivery_ids, lease_tokens)` sets
   the `STARTED` attempt of each lease to `UNKNOWN`/`LEASE_EXPIRED`;
   (C) `UPDATE deliveries ... FROM unnest(project_ids, ids, lease_tokens, targets, retry_ats)`,
   fenced per row on `status='IN_PROGRESS'`, the lease token and `lease_expires_at <=
   clock_timestamp()`, sets `next_attempt_at = LEAST(GREATEST(retry_at, clock_timestamp()),
   cycle_deadline)` or `terminal_at`, `last_error_code='LEASE_EXPIRED'`, clears the lease and
   `RETURNING` the rows; (D) closes the current cycle of each dead-lettered row with the
   delivery's own `terminal_at`. If (C) returns fewer rows than (A) locked, the batch rolls back.
3. **Horizon expiry** is one data-modifying statement per batch: `due` locks queued rows past
   `cycle_deadline` (earliest first, `FOR UPDATE OF d SKIP LOCKED`, joined to `endpoints` without
   a lock to derive the reason), `expired` dead-letters them re-checking status and deadline
   against `clock_timestamp()`, and `closed` closes their cycles with the delivery's
   `terminal_at`. The reason is `ENDPOINT_DELETED` when the endpoint is deleted, else
   `ENDPOINT_DISABLED_HORIZON_EXPIRED` when it is disabled, else `RETRY_HORIZON_EXPIRED` (ruling
   X-04: the first two are new codes, `RETRY_HORIZON_EXPIRED` and `LEASE_EXPIRED` are unchanged).
   The single-row `expireHorizon` derives the same reason. No attempt row is written.
4. **Database clock only.** No housekeeping or worker comparison of `lease_expires_at`,
   `cycle_deadline` or `next_attempt_at` uses the JVM clock. Selections use the statement's
   database timestamp, fences use `clock_timestamp()` (in SQL, or read in the same transaction for
   the Java fences). The specification put `clock_timestamp()` into the selections as well; that
   was measured and rejected: a volatile function is never an index condition, so on PostgreSQL
   18.7 the horizon selection read and filtered every queued row on each tick that found nothing
   (100,000 queued rows: 100,280 buffers, 35 ms, every 5 s), while `statement_timestamp()` is a
   scan bound on `idx_deliveries_cycle_deadline` (2 buffers, 0.04 ms). `statement_timestamp()` is
   never later than `clock_timestamp()`, so the selection is a subset of the specified one; a row
   that expires during the statement is taken by the next batch. `DeliveryHousekeepingPlanIntegrationTest`
   keeps the plan honest.
5. **Clamp, never refuse, a JVM retry time** (ruling X-12). `finishAttempt` and
   `releasePreflightFailure` still receive retry times computed by the worker's JVM clock. One
   that lies before the database clock is clamped to it (the delivery is due at once) and then
   to the cycle deadline; a skew of more than 5 s is logged at WARN as `delivery.clock_skew
   skewMs=<n> projectId=<id> deliveryId=<id>`, without payload or secrets. A retry time after the
   deadline still dead-letters.
6. **Array binding.** The `unnest` arrays are bound with `Connection.createArrayOf` through
   Spring's `SqlArrayValue`: `uuid[]`, `text[]`, `int4[]` and `timestamptz[]`. Timestamp elements
   are `OffsetDateTime` at UTC: the driver renders array elements as text, and a
   `java.sql.Timestamp` element loses its offset, so PostgreSQL reads it in the session time zone
   (a 9.5 h shift was reproduced with a JVM in America/New_York and a session in Asia/Kolkata).

**Amendment (remediation step R4.1, see ADR-018).** Lease recovery now calls
`RetryScheduler.nextAttemptAt(cycle_attempt_count + 1, null, dbNow, cycle_deadline)` (corrected to
`max(cycle_attempt_count, 1)` after the PR #26 review, ADR-018 decision 3), and
statement (C) takes a sixth array with each row's reason instead of the literal
`last_error_code='LEASE_EXPIRED'`: `LEASE_EXPIRED` for a retry, `RETRY_EXHAUSTED` when the cycle's
attempt budget is used, `RETRY_HORIZON_EXPIRED` when no retry fits before the deadline. The
attempt still becomes `UNKNOWN`/`LEASE_EXPIRED`; every fence is unchanged.

**Fencing predicates added by R3.3** (every statement carries `project_id`, pairs through
`unnest`):

| Mutation | Row lock | Fence |
|---|---|---|
| `recoverExpiredLeases` | delivery rows (`FOR UPDATE SKIP LOCKED`) | selection: `IN_PROGRESS`, lease expired; attempts: `lease_token` of the lease and `outcome='STARTED'`; delivery: `IN_PROGRESS`, same `lease_token`, `lease_expires_at <= clock_timestamp()`; cycle: `terminal_status IS NULL` |
| `expireHorizons` | delivery rows (`FOR UPDATE OF d SKIP LOCKED`) | selection and update: `PENDING` or `RETRY_SCHEDULED`, `cycle_deadline` passed; cycle: `terminal_status IS NULL` |

Both follow the canonical lock order (delivery rows, then attempts, then cycles), lock no control
row and no `endpoints` row, and never wait: the `pg_locks` footprint test covers them with the
worker mutations.

**Consequences.**

- With the defaults one tick handles up to 10,000 rows per job: 100,000 deliveries whose
  deadline passed together drain in about ten ticks (under a minute) instead of about 28 hours.
  A horizon-expiry batch of 500 took 10 to 15 ms on PostgreSQL 18.7 (scratch measurement with
  1,200 and with 100,000 expired rows).
- A row that a worker holds is skipped, never waited for; it is recovered by a later batch if its
  lease is still expired, so recovery and completion never both win (race test).
- A JVM clock behind PostgreSQL no longer fails retryable completions; the skew is visible in the
  logs instead. Operators must still keep hosts synchronized.
- Expiry reasons are additive strings (`last_error_code` has no CHECK), so no migration was
  needed; R6.1's error-code catalogue adds the two new codes.
- `listExpiredLeases` and `listExpiredDeliveries` are removed. The single-row `recoverExpired`
  and `expireHorizon` stay for tests and replay; `listDue(Instant, int)` stays a read-only
  diagnostic that compares against the instant its caller passes.

**Alternatives rejected.** Computing the backoff in SQL (a second copy of the retry policy that
R4.1 replaces); one statement per row through `batchUpdate` (one round trip per row; kept as the
fallback if array binding ever fails); keeping admission on housekeeping (it protects
destinations, not the database); throwing on clock skew (one skewed host would stall every
retryable completion); `clock_timestamp()` in the selections (full scan per idle tick, see
decision 4).

**Verification.** `DeliveryStoreIntegrationTest`: 1,000 expired leases on 50 endpoints of two
projects recovered by one real dispatcher tick in two 500-row transactions with no admission
recorded (fails on the R3.2 code: 984 rows left in flight); cycle-relative rescheduling of a
replayed delivery with an earlier completed attempt untouched; budget exhaustion dead-letters with
the cycle closed; a row held by another session is skipped within 2 s and recovered by the next
batch; an unexpired lease is untouched; 20 rounds of `finishAttempt` racing a recovery batch each
persist exactly one outcome (both outcomes occur); the three expiry reasons (parameterized,
batch and single-row) with closed cycles and no attempt rows; 1,200 expired rows in batches of
500, 500 and 200; `IN_PROGRESS` rows untouched by expiry; a retry time 8 s behind the database
clock clamped with one `delivery.clock_skew` WARN (fails on the R3.2 code with
`IllegalArgumentException`), a 1 s skew clamped without a warning, a retry time after the
deadline dead-letters; `pg_locks` footprints of both batches. `DeliveryHousekeepingPlanIntegrationTest`
(EXPLAIN gate; fails when the selection uses `clock_timestamp()`), `DeliveryDispatcherTest`
(bounded ticks, short batch, stop flag, failed batch, no `DispatchControlService` interaction)
and the properties tests.

### Addendum: execution-layer verification (R3.5)

The guarantees of this ADR are proven at runtime by the scenarios in
`backend/src/test/java/com/hookrelay/delivery/execution/` (listed in
`docs/PHASE_3_DELIVERY_ENGINE.md` sections 7 and 10). Two in-process engine instances, each with
its own pool, store, worker, admission, worker pool and `instance-id`, run against one PostgreSQL
schema and the loopback TLS receiver; ruling X-12 accepts this as Gate B evidence because every
cross-instance guarantee is enforced in PostgreSQL. Execution in two separate JVMs or containers
is not yet evidenced: the Compose end-to-end smoke of R7.3 runs one backend container, so that
evidence remains for the staging game day (R9.2), which ruling X-12 names as its other source. Interleavings are driven by receiver latches,
store-level steps with a 1 s lease and bounded polls on the database clock; an invariant sampler
checks per-endpoint exclusion, bounded in-flight work per instance, one started attempt per
delivery and attempt accounting every 20 ms. The scenarios cover slow-tenant isolation, the total
deadline, crashes before and after HTTP, lease expiry during a request (the stale result is
fenced), two-instance claim exclusivity and fairness over 400 deliveries, a contended control row,
the graceful drain and outbox progress while every worker is busy. Receiver duplicates are
exactly the deliveries with an `UNKNOWN` attempt. Two-JVM evidence is left to R9.2 (see above).

### Amendment: fifth scheduler loop and dropped claim artifacts (remediation step R5.2, 2026-12-01)

- **Scheduler pool.** `spring.task.scheduling.pool.size` is 5: the retention job (ADR-021
  addendum) is the fifth `@Scheduled` loop, next to the outbox publisher, the dispatch poll, lease
  recovery (which also runs endpoint reconciliation and the deleted-endpoint sweep) and horizon
  expiry (ruling X-16). The rule stays one thread per loop: with `hookrelay.retention.enabled=true`
  startup fails when the pool is smaller than the loops the instance runs
  (`RetentionConfiguration`); `DeliveryTimingInvariants` keeps requiring 4 with the dispatcher. The
  connection budget reserves one connection per scheduler thread, so its minimum with every
  component on is 5 + 2 + 8 + 4 = 19 (the test profile's Hikari maximum is 19).
- **`project_dispatch_controls` dropped** (V20, ruling X-12). It had no reader or writer since
  R3.2. The builds that used it are older than R5.1a, so no supported rollback target needs it
  (ADR-021, "Release B"). `DROP TABLE` takes ACCESS EXCLUSIVE on `projects` too (measured on
  PostgreSQL 18.7), so V20 stands alone and sets a 5 s `lock_timeout`: rather than queue every
  authenticated request behind a long transaction, the migration fails and the deploy is retried.
- **`idx_deliveries_due_global` dropped** (V21, ruling X-12). The claim EXPLAIN gate, tightened to
  require `idx_deliveries_endpoint_due` and to fail on any node that scans the global index, passed
  on V18 while both indexes existed (custom and generic plans, 50,000 due rows); no other
  statement used it except the read-only `listDue` diagnostic. V21 uses `DROP INDEX CONCURRENTLY`
  like V18.

### Amendment: completion-triggered claims and over-selected candidates (remediation step R5.4b, 2026-12-02)

**Context.** R5.4's benchmark B4 measured two limits that the fair claim of R3.2 left in place.
F2: the dispatcher claimed only on its fixed 250 ms delay, so one engine started fewer than
`max-concurrent-claims / polling-interval` = 64 attempts per second however fast receivers
answered (60.5/s with a 20 ms receiver; 60.0/s again on the commit before this step), and an
endpoint's next delivery, which becomes claimable only when the previous attempt ends, waited up
to a polling interval. F3: two engines whose claims ran at the same moment ranked the same oldest
`free` candidates in statement 1; the second claim skip-locked all of them in statement 2 and came
back empty although other projects had idle endpoints with due work, so a second engine added no
capacity (61.9/s with two engines; 245 of 496 claims empty and 1,284 `ClaimFairness` violations in
one 4,000-delivery run), and R3.5's fairness rule did not hold at 10 projects x 100 endpoints.

**Decision.**

1. **Completion-triggered claims (F2).** The scheduled loop is `DeliveryDispatcher.dispatchRound`,
   run with a fixed delay of `min-claim-interval` (registered from the bound properties by
   `DeliveryDispatcher.configureTasks`, so the scheduler uses exactly the record's value; the task
   is the same `ScheduledMethodRunnable` an `@Scheduled` method gets, with the registrar's
   observation registry, so it keeps Spring Boot's `tasks.scheduled.execution` observation and is
   named `DeliveryDispatcher.dispatchRound` in the `scheduledtasks` endpoint). When
   omitted, `min-claim-interval` defaults to 25 ms, or to `polling-interval` when that is shorter,
   so a polling interval below 25 ms that was valid before the setting existed still starts; an
   explicit value must be positive and at most `polling-interval`, otherwise startup fails
   (CodeRabbit PR #32 X1). Each round: wait until a worker has reported
   a finished attempt since the previous claim (`ClaimTrigger`), at most `polling-interval -
   min-claim-interval`, then claim exactly as one poll did (`pollAndDispatch`: reserve the free
   workers, `saturatedProjects`, `claimBatch`, `acquire`, submit). The first round after `start`
   does not wait. A finished attempt frees a worker, its endpoint (one in flight per endpoint) and
   an admission slot of its project, so the next claim starts as soon as an attempt finishes, at
   the earliest `min-claim-interval` after the previous claim ended; every completion of that time
   coalesces into the one next claim, which takes at most the workers free at that moment. A
   completion while a claim runs is not seen by that claim and ends the next wait at once. The
   wait also ends when a project that its start rate holds back may start again
   (`DispatchControlService.untilRateAdmission`: when enough of its starts have left the one-second
   window), because no finished attempt announces that: with every project at its rate the workers
   run dry, and the next claim would otherwise wait for the polling interval. Concurrency
   saturation needs no such wake-up; a finished attempt releases it.
   With nothing finishing (idle, or every worker held by slow endpoints) the cadence is
   `polling-interval`, as before, so the idle cost of the claim statement is unchanged. Only the
   dispatch scheduler thread claims: `saturatedProjects`, the claim and `acquire` still never race
   each other, the one-instance overshoot bound of decision 3 (claiming) is unchanged, and fencing
   is untouched. The wait is a condition wait (never a sleep), bounded by one polling interval so
   the scheduler's own lifecycle stop, which waits for running tasks, is never held longer, and it
   ends at once when the dispatcher stops. A busy instance claims at most about once per
   `min-claim-interval` plus the claim's duration (up to about 30 claims per second at the
   default), the price of throughput; `min-claim-interval = polling-interval` turns the trigger off
   (rollback lever). The scheduler pool, the connection budget and the timing invariants are
   unchanged: the round runs on the dispatch thread and holds one connection at a time.
2. **Over-selected candidates, first `free` lockable, a second round (F3).** Statement 1 returns
   `DeliveryStore.CANDIDATE_OVERSELECTION` (4) times the fleet's widest claim as candidates (the
   dispatcher passes its `max-concurrent-claims`, 16 by default, so 64), ranked as before (oldest
   first, at most `perProjectBatch` per project). Statement 2 walks them in that order and locks the
   control rows of the first `free` that it can (`ORDER BY candidate_rank LIMIT free FOR UPDATE OF
   c SKIP LOCKED`: a skipped row does not count towards the limit), and only of candidates whose
   endpoint has no `IN_PROGRESS` delivery and whose delivery is still queued on statement 2's fresh
   snapshot, so an endpoint that another instance claimed and committed after statement 1 does not
   waste a slot. Statement 3 still re-checks every predicate on its own snapshot. An endpoint whose
   claim by another instance commits after statement 2's snapshot was taken, but before statement
   2 reaches its control row, passes statement 2 (its row is unlocked by then) and is dropped by
   statement 3, so it spends a slot; when statement 3 drops rows of a statement 2 that locked every
   row it was asked for, statements 2 and 3 run again for the workers still free over the
   candidates not locked yet. Each round locks at least one more candidate, and another round needs
   a row that another instance committed in between, so the rounds end. A claim therefore never
   claims more than `free` rows, takes the oldest available candidates, and, racing up to three
   other instances' claims of at most the widest claim each, still fills its workers while due work
   remains, also with one worker free against a claim of a whole pool. (Both refinements came from
   the laptop measurements of this step: over-selecting four times the claim's own `free` leaves a
   claim with one free worker only four candidates, which a simultaneous whole-pool claim can hold
   entirely, shown by a deterministic store test; and statement 2 spent every slot of a claim on
   endpoints the other engine had just committed in flight, so that one B4 contention poll with 14
   free workers and 40 candidates claimed nothing, which `ClaimFairness` counted as 2 to 10
   violations in two of three runs.) Randomising the tie-break was not needed and was rejected: it
   gives up the oldest-first order without removing the in-phase collision.
3. **Lock order of a claim.** Statement 2 now takes control rows in candidate order instead of
   ascending `endpoint_id`. The canonical order of the table above stays for every transaction that
   waits on control rows (endpoint mutations lock one; fan-out and the self-heal insert in
   `endpoint_id` order); a claim never waits for one, and a `SKIP LOCKED` acquisition that never
   waits cannot close a wait cycle, whatever its order. The rest of the claim's footprint is
   unchanged.

**Consequences.**

- The "Consequences (claiming)" item on contention above is superseded: two claims that run at
  the same moment take disjoint oldest candidates instead of one coming back empty, and a second
  instance adds dispatch capacity, which the beta topology decision (ADR-024, remediation step
  R8.3) can rely on when it sets the trigger for a second instance.
- With 10 equally loaded projects the per-project start rate (20/s, per instance) caps one engine
  at about 200 attempt starts per second, exactly the approved B4 target; the limit is approximate
  (a project just below its limit can receive one more claim batch), and a second instance doubles
  the ceiling. The admission bounds themselves are unchanged. Measured on the laptop of the
  capacity document: one engine 188.3 deliveries per second (94 % of the ceiling; 60.0 on the
  parent commit), two engines 363.2 (61.9), other tenants' p99 claim-to-attempt latency with one
  endpoint sleeping 10 s 58.8 ms (279.8 ms). The maintainer stated the one-engine target against
  the ceiling (`>= 90 %`, 180/s for B4) and set `>= 200/s` for two engines (ADR-021 addendum of
  R5.4b, "Maintainer decisions on the R5.4b review"); both are met on the laptop.
- Busy instances issue more claim statements (bounded above); idle instances issue as many as
  before.

**Verification.** `CompletionTriggeredDispatchIntegrationTest` (e2e, PostgreSQL and the loopback
TLS receiver, the production loop through `EngineInstance.startDispatching`): ten serial deliveries
of one endpoint with a 2 s polling interval are delivered in 0.3 to 0.6 s (the parent commit's
polling cadence needed 18.2 s, red); two engines on 10 projects x 100 endpoints deliver 2,000 deliveries
exactly once with INV-1 to INV-5 sampled, every claim within its free workers, its project batch
and one row per endpoint, and zero `ClaimFairness` violations (parent: 284 violations and 104 empty
claims of 254, red). `DeliveryStoreIntegrationTest`: a claim whose four oldest candidates are
locked by another session claims the next four (parent: none, red); a claim after which another
instance claimed and committed the four oldest between statements 1 and 2 claims the next four
(parent: none, red); a claim with three free workers locks exactly three of eight lockable control
rows; an `IN_PROGRESS` row committed after statement 2 still makes statement 3 skip the endpoint;
when the four oldest locked candidates go in flight before statement 3, a second round claims the
next four (without the round: none, red); a claim with one free worker, whose sixteen oldest
candidates a whole-pool claim holds, claims the seventeenth when it over-selects against the
widest claim (four times its own `free`: none, red). `DispatchControlServiceTest`: the wait until
a project at its start rate may start again, from the injected clock (overshoot, several
projects, the window's edge).
`DeliveryClaimPlanIntegrationTest`: statement 1 with the over-selected limit keeps its plan (due
index, no sort over the due set, 40 candidates for 10 projects x 4), and statement 2 is a
`LockRows` under a `Limit` of 16 with index probes into `deliveries` only. `DeliveryDispatcherTest`
and `ClaimTriggerTest` (unit): the first round after `start` claims without waiting, a completion
since the previous claim ends the wait at once, completions coalesce into one claim of exactly the
free workers, a completion while a claim runs is never lost, a project at its start rate ends the
wait when its admission frees (without it: the one-hour polling wait, red), and the wait is
bounded and ends with `stop`, after which the round claims nothing. `DispatchThroughputBenchmark`
(B4 contention): zero `ClaimFairness` violations in every run (parent: 1,252 to 1,312 per run). The R3.5 suite (two-instance exclusivity, crash
and fencing windows, slow-tenant isolation, total deadline, graceful drain) stays green.

**Evidence (cross-check by remediation step R7.4, 2026-12-03).** Execution model:
`DeliveryExecutionIsolationIntegrationTest`, `SsrfSafeWebhookTransportDeadlineIntegrationTest`,
`DeliveryDispatcherLifecycleIntegrationTest`, `DeliveryTimingInvariantsTest`,
`DispatchControlServiceTest`. Claiming and lock order: `DeliveryClaimPlanIntegrationTest`,
`DeliveryStoreIntegrationTest`, `EndpointDeletionLockOrderIntegrationTest`. Housekeeping:
`DeliveryHousekeepingPlanIntegrationTest`. Execution suite (R3.5): `SlowTenantIsolationIntegrationTest`,
`TotalDeadlineIntegrationTest`, `CrashAndFencingWindowsIntegrationTest`,
`TwoInstanceClaimExclusivityIntegrationTest`, `DeliveryEngineLifecycleIntegrationTest`.
Completion-triggered claims: `CompletionTriggeredDispatchIntegrationTest`. Throughput:
`DispatchThroughputBenchmark` in the nightly bench run 46956926980 on `80496c8`
([`capacity/README.md`](capacity/README.md) section 4.0). All classes exist; the benchmark runs
only in `./gradlew bench`, the others in `./gradlew check`.

### Amendment: sixth scheduler loop (step A.7 of AUTH_PLAN.md, 2026-12-06)

- **Scheduler pool.** `spring.task.scheduling.pool.size` is 6: with `hookrelay.console.enabled=true`
  the account-deletion retry job (`UserOffboardingJob`, ADR-032) is the sixth `@Scheduled` loop,
  next to the outbox publisher, the dispatcher's three loops and the retention job. The rule stays
  one thread per loop: `config.SchedulerLoops` holds the loop list, and both the retention job's
  bean and the offboarding job's bean fail start-up when the pool is below the loops the instance
  runs (message `spring.task.scheduling.pool.size (5) is below 6, one thread per scheduled loop:
  retention, outbox, dispatch, lease recovery, horizon expiry, offboarding`). A console-disabled
  instance has no offboarding bean and runs one loop less.
- **Connection budget.** `ConnectionBudgetValidator` keeps reserving one connection per scheduler
  thread of the configured pool, so the minimum with every component on is 6 + 2 + 8 + 4 = 20
  (the test profile's Hikari maximum is 20; production's default 24 still covers it).
- **Evidence.** `SchedulerLoopsTest` (with the former `RetentionConfigurationTest` rows),
  `ConnectionBudgetValidatorTest` (six-thread rows) and `ConnectionBudgetIntegrationTest`
  (`givenConsoleEnabledAndPoolFive_whenStarted_thenStartupFails`, a real start-up).

### Amendment: the lane of one endpoint (staging game day 2, defect R9.2-GD2-ISOLATION, PR-4, 2026-12-15)

**Status.** Proposed with the change, for maintainer decision (2026-12-15).

**Context.** One attempt in flight per endpoint fleet-wide (D-02) makes an endpoint's attempts one
serial lane. In game day 2's GD-3 phase a, one endpoint answering `503` at once while it received
10 events per second needed 20, then 30, then 40 attempts per second (its first attempts plus the
retries of the 10 s, 1 min and 5 min steps) and got about 16 to 18; 4,771 retry gaps fell outside
D-04's tolerance and 1,377 within. The game day 2 analysis read this as a lane cycle of about 55
to 62 ms (claim, preflight, start, request, finish, the next claim) and proposed to shorten it.
Benchmark B4c (`HotEndpointLaneBenchmark`, [capacity/README.md](capacity/README.md) section 4.3)
reproduces phase a on a laptop with the production settings: 17.9 attempts per second, 1,414 gaps
within D-04 and 4,809 outside (18.1, 1,492 and 4,816 with this amendment's changes), although the
lane's own work (from the claim's commit to the worker's return) took 13 to 16 ms at the median.
The lane never started more than 21 attempts in one second. On the laptop the limit is the project's start rate, not the lane: a project starts at
most `rate-per-project-per-second` (20) attempts per second on one instance, so a project's only
endpoint gets at most 20 attempts per second however fast its lane is. Staging's game day 1 ran a
saturated lane at about 16.8 per second, a little below the laptop's 18.7, so staging's lane may be
slower as well; the attempts export of game day 2 settles it (capacity README section 4.3, staging
measurement 1). With the start rate lifted
the same lane ran at about 30 attempts per second, bounded by `min-claim-interval` (25 ms) plus
the claim, and at 65 to 73 per second with claims 10 ms apart. The analysis's lane model, extended
with a 20 per second cap and the current jitter, leaves about 5,100 gaps outside D-04 whatever
the cycle.

**Decision.**

1. **The claim commits asynchronously.** Once statement 1 has returned candidates, the claim
   transaction runs `SET LOCAL synchronous_commit = off` (`DeliveryStore.CLAIM_ASYNCHRONOUS_COMMIT`)
   when the claim runs in a transaction of its own (the dispatcher's always does; a claim that
   joined a caller's transaction leaves that commit synchronous), so its commit returns without
   waiting for its WAL flush, one flush less per claim on the single
   dispatch thread and so in every lane cycle. `SET LOCAL` ends with the transaction, committed or
   rolled back; the pooled connection and every other transaction keep `synchronous_commit = on`.
   Durability: a server crash within about three `wal_writer_delay` (600 ms by default) of the
   commit can lose the claim, never corrupt anything. A lost claim only loses a lease: crash
   recovery leaves the row queued as before the claim, without its lease token, and the worker
   that received the claim is fenced at `startAttempt`, which requires that token, so it sends
   nothing and consumes no attempt; the next claim takes the row. No attempt can follow a claim
   that is not durable: `startAttempt` commits synchronously before the request is sent, and
   PostgreSQL flushes its WAL in order, so that flush also makes the earlier claim's commit record
   durable. Every other transaction that depends on a claim (start, preflight release, hand-back,
   finish, lease recovery) commits synchronously. With a synchronous standby the same holds: the
   start's commit waits for the standby, which then has the claim too. What it saves is one
   data-disk flush per claim: on the laptop 0.4 ms (pgbench, one client, a one-row update: 0.447
   ms per synchronous commit, 0.06 to 0.075 ms asynchronous), about what the extra `SET LOCAL`
   round trip costs through Docker Desktop's VM network, so B4c shows no gain there (claim
   transaction p50 2.2 ms before, 2.3 to 3.7 ms after, within the load noise). The expected gain is staging's flush on its Standard SSD data
   disk, which has not been measured (capacity README section 4.3 lists it).
2. **An attempt never completes before it started, nor a cycle before it started.**
   `finishAttempt`, `cancel`, `recoverExpired` and the batch lease recovery write `completed_at =
   GREATEST(now, started_at)`, and every write of a cycle's `terminal_at` (the single-row
   transition, lease recovery's and horizon expiry's batch statements) takes the cycle's
   `started_at` as its lower bound, as the deleted-endpoint sweep already did. Both columns are read
   from `clock_timestamp()`, which follows the server's wall clock; when it stepped back while an
   attempt ran, `ck_attempt_completion` (or the cycle's `terminal_at >= started_at` check, for a
   cycle that had just started) rejected the result, the attempt stayed `STARTED` and lease
   recovery sent the webhook again a lease later. B4c hit this once in about 2,000 attempts
   on Docker Desktop, whose VM clock a 120 s probe saw step back twice by up to 0.4 ms (the cause
   of the larger step that run needed was not isolated). `duration_ms` comes from the JVM's
   monotonic clock and is unchanged.
3. **No admission or pacing default changes.** `rate-per-project-per-second` stays 20: the R5.4b
   review declined to raise it to pass a benchmark because that weakens tenant fairness (ADR-021
   addendum of R5.4b, "Maintainer decisions on the R5.4b review"; capacity README section 8), and
   with D-02 it is the binding limit of a one-endpoint project. `min-claim-interval` stays 25 ms (approved with R5.4b): at
   the default start rate a lane never needs more than about 1 / (25 ms + the claim), so a shorter
   interval changes nothing for it, while on the laptop it raised B4 isolation's p99 from 62 to
   73 ms (two of three runs) to about 240 ms; the reference runner already records 251 ms at 25 ms.
   Phase a at 10 events per second therefore cannot pass on one instance with the defaults,
   whatever the lane's speed. On the laptop it passes with `rate-per-project-per-second` 50 and
   `min-claim-interval` 10 ms: 13,532 and 13,544 gaps within D-04 and none outside, at 32.6
   attempts per second over the phase, with and without this amendment's changes. A start rate of
   exactly 40, the peak demand, is not enough (1,187 and 1,253 gaps outside in two earlier runs): the per-instance limit is approximate and a freed window is
   used a claim late. Whether game day 3 runs with those settings, or the defaults change, is left
   to the maintainer.
4. **Not done.** Fewer preflight reads (three autocommit reads, delivery, frozen body and the
   endpoint's secret, into one): two in-host round trips of a cycle of about 20 statements; on
   the laptop the lane's critical path at the GD-3 candidate settings is `min-claim-interval` plus
   the claim, and on staging two Docker-bridge round trips are a fraction of a millisecond, while
   the single read would move the endpoint's secret columns into the delivery store and merge the
   failure classification of the body read into the delivery read's. A chained
   claim of the endpoint's next head inside `finishAttempt` would bypass per-project admission and
   the fair claim and let chaining workers starve the dispatcher. TLS resumption or
   connection reuse to the pinned address needs its own ADR (ADR-026's SSRF argument).

**Consequences.**

- A claim committed in the last few hundred milliseconds before a database crash may be undone;
  its delivery is claimed again and its worker sends nothing (at-least-once and D-02 unchanged).
- The proposed R5.4 target for one endpoint's lane is not approved; B4c records the
  lane without a floor.
- What staging must measure before game day 3 is listed in [capacity/README.md](capacity/README.md)
  section 4.3.

**Verification.** `DeliveryStoreIntegrationTest`: the claim transaction runs with
`synchronous_commit = off` (red before); a claim inside its caller's transaction leaves it `on`
(red before the own-transaction rule); the connection keeps `synchronous_commit = on` after a
committed and after a rolled-back claim; for each of the four completions, an attempt whose start
lies one second after the database clock completes at its start (red before: `ck_attempt_completion`);
for a delivered, a cancelled, an exhausted and a horizon-expired cycle that started one second
after the database clock, the cycle ends at its start (red before: the cycle's check). `ClaimDurabilityIntegrationTest`
(e2e, the production worker, store and TLS transport): a claim lost in a crash, written as crash
recovery leaves it, makes the worker send nothing and record no attempt, and the next claim
delivers once under a new lease; a consistency check reads `pg_current_wal_flush_lsn()` past a WAL
position taken after the claim's commit while the request is at the receiver (the flush position
is the server's, so it cannot by itself prove that `startAttempt` flushed). B4c before and after:
capacity README section 4.3.

## ADR-018: Retry policy v2 — explicit schedule, cycle-relative backoff, clamped deadline

**Status.** Accepted (remediation step R4.1, 2026-11-27). Decision D-04 of the remediation plan;
ruling X-14 (clamp to `cycle_deadline - 60 s`, no per-error-code caps) and X-04 (`RETRY_EXHAUSTED`
is the only new code).

**Context.** The retry policy existed in three hard-coded places: `RetrySchedulerConfiguration`
built `RetryScheduler(10, 3600, 24 h)`, `EventFanoutService` persisted `DeliveryPolicy("v1", 8,
24 h)`, and the three `hookrelay.delivery.dispatcher` retry keys were validated but never read
(audit M-04). Seven exponential retries of `10 s x 2^k` summed to at most 1,270 s, so every
delivery was dead-lettered 11 to 21 minutes after its first attempt while the documentation
promised a 24 h window; a 30-minute receiver outage lost every delivery (M-05). The worker passed
the lifetime attempt number to the scheduler while recovery passed the cycle-relative one, so a
replayed delivery waited 30 to 60 minutes for its first retry (M-08). `finishAttempt` copied the
attempt's code to `last_error_code` for every dead letter, so retry exhaustion, an exceeded
horizon and a customer's 4xx looked alike (M-06, reasons part). The scheduler also held a
`ThreadLocalRandom` obtained on the thread that built the bean; drawn from other threads it uses
their uninitialised seed, so every instance computed the same delays (remediation step R1.4
finding).

**Decision.**

1. **Explicit schedule.** `RetryPolicyProperties` (`hookrelay.delivery.retry`, declared in
   `application.yml`) holds `schedule` (default `10s,1m,5m,30m,2h,5h,10h`), `cycle-horizon` (24 h),
   `max-retry-after` (1 h), `deadline-margin` (60 s) and `policy-version` (`v2`). It fails startup
   unless there are 1 to 99 steps of whole seconds from 1 s (2 s since the amendment of 2026-12-15
   below) to 24 h, their sum is at most the horizon, the horizon is whole seconds from 1 s to 24 h
   (the `DeliveryPolicy` limit, not raised here), `0 <= max-retry-after <= 24 h`, `0 <= deadline-margin < cycle-horizon` and the version
   matches `[A-Za-z0-9_-]{1,32}`. Unknown keys fail startup.
2. **Scheduler.** `nextAttemptAt(cycleAttemptNumber, retryAfterSeconds, now, cycleDeadline)`:
   `step = schedule[min(n, steps) - 1]` (the last step repeats when a persisted `max_attempts`
   exceeds the schedule); `delay` uniform in `[step/2, step + step/2]` whole seconds
   (`[ceil(step/2), step + floor(step/2) - margin]` since the amendments of 2026-12-15 and
   2026-12-29 below, `margin = min(ceil(step/4), 5)` seconds); a positive
   Retry-After raises it up to `max-retry-after`; the result is `min(now + delay, cycleDeadline -
   deadlineMargin)`, or `null` when `cycleDeadline - deadlineMargin` is not after `now`. Each
   computation draws from `ThreadLocalRandom.current()` of the calling thread; tests inject a
   fixed `Random`.
3. **Cycle-relative everywhere.** The index is always the number, within the cycle, of the attempt
   that just failed (the scheduler's contract). The worker passes `cycle_attempt_count + 1` from
   its preflight read (stable while it holds the lease), which is the number of the attempt it
   made, and the delivery's `cycle_deadline`. Lease recovery and the single-row `recoverExpired`
   read the row after `startAttempt` has counted the attempt, so they pass
   `max(cycle_attempt_count, 1)` (`DeliveryStore.recoveryRetryIndex`) and `cycle_deadline`: after a
   started attempt whose lease expired, that attempt's own number, so the first attempt of a cycle
   is retried after the first step (5 to 15 s by default); a claim that expired before its attempt
   started consumed no attempt and repeats the step of the cycle's last attempt, or the first step
   when the cycle has made none. Until the PR #26 review (CodeRabbit B2) recovery passed
   `cycle_attempt_count + 1`, one step ahead after every started attempt (30 to 90 s instead of 5 to
   15 s for the first retry); no persisted value depended on it, so the correction needs no
   migration. No caller passes the lifetime attempt number.
4. **One policy source.** `DeliveryPolicyProvider` (an unconditional bean, like the scheduler) turns
   the properties into `DeliveryPolicy(policyVersion, steps + 1, cycleHorizon)`. Fan-out persists
   it with cycle 0; replay (R4.3) reads the same provider. It is the only `new DeliveryPolicy(` in
   production code.
5. **Distinct reasons.** `DeliveryStore` decides the end of a cycle after a retryable or unknown
   result in one place, in this order: `cycle_attempt_count >= max_attempts` gives `DEAD_LETTERED`
   with `RETRY_EXHAUSTED`; no retry time, a deadline already passed or a retry time after the
   deadline gives `DEAD_LETTERED` with `RETRY_HORIZON_EXPIRED` (the existing code, also written by
   horizon expiry); otherwise `RETRY_SCHEDULED` with the result's own code. `finishAttempt` and
   lease recovery apply it; a permanent failure keeps its attempt code (`HTTP_4XX`, `TLS_FAILURE`,
   ...), which wins over exhaustion; a preflight release keeps its preflight code. Attempt rows
   always keep their real outcome and code. `DeliveryErrorCodes` lists the engine's codes as a
   bounded set for R6.1. `transition()`, the fences and every CHECK constraint are unchanged; no
   migration (`last_error_code` has no CHECK, and `policy_version` `v2` satisfies the existing one).
6. **Dead configuration removed.** `retry-base-seconds`, `retry-max-seconds` and `cycle-deadline`
   are gone from `DeliveryDispatcherProperties`.

**Why clamp instead of dropping the attempt.** With +/-50 % jitter the default schedule takes up
to 26.4 h, longer than the 24 h horizon. Returning `null` whenever the jittered time crosses the
deadline (the old behaviour) would cost about 1.6 % of cycles their 8th attempt at random (a
simulation of 400,000 default cycles; attempt durations ignored);
clamping to `deadline - 60 s` keeps "8 attempts within 24 h" true. The 60 s margin leaves the
dispatcher a claim window before `claim` refuses a row whose deadline has passed. "Never null"
(ruling X-14) applies to the jitter: the scheduler returns `null` only when less than the margin is
left, where no retry can be claimed in time; the delivery then records `RETRY_HORIZON_EXPIRED`.

**Alternatives rejected.** Keeping exponential backoff with a larger base or cap (D-04): coarse,
hard to explain to customers, and it still either overshoots or undershoots the deadline. Returning
`null` when the jittered step crosses the deadline: makes the attempt count nondeterministic (see
above). A `terminal_reason` column instead of distinct `last_error_code` values: a migration on
`deliveries` for no extra information, since the attempt row keeps the HTTP classification. Policy
fields on `DeliveryDispatcherProperties`: fan-out and replay run without the dispatcher, so the
policy must be an unconditional bean. Per-error-code attempt caps: ruled out for v2 (X-14).

**Consequences.**

- Default: 8 attempts, about 17.6 h (63,370 s) nominal to the last one, never after the 24 h
  deadline; a 30-minute outage is survived (attempt 5 is at about 36 minutes, attempt 6 no earlier
  than 1 h 18 min). A dead destination keeps its delivery in `RETRY_SCHEDULED` for that long before
  it is dead-lettered with `RETRY_EXHAUSTED`.
- Cycles persisted under `v1` keep their 8 attempts and deadline and are retried on the new
  schedule. Which settings reach running cycles (corrected after the PR #26 review, CodeRabbit B4
  and B7): `cycle-horizon`, `policy-version` and the attempt budget (`schedule` length + 1) are
  persisted per cycle when it starts (`cycle_deadline`, `policy_version`, `max_attempts`), so a
  change applies only to cycles started afterwards, by fan-out or replay. The `schedule` steps,
  `max-retry-after` and `deadline-margin` are read at every retry computation (by the worker and by
  both lease-recovery paths), so after a restart they also apply to cycles already running: retry
  `n` of such a cycle waits the new step `n`, and the persisted `max_attempts` always wins over the
  schedule length (the last step repeats when it is longer). The persisted deadline still bounds
  every retry.
- Near the end of a cycle a receiver's Retry-After can be shortened to `deadline - 60 s`.
- Retry instances no longer share one jitter sequence.

**Rollback.** No migration: reverting the change is enough, and rows written with `policy_version`
`v2` remain valid for the old code, which reads `max_attempts` and `cycle_deadline` from the row.
Operators can restore the old nominal window without a revert with
`hookrelay.delivery.retry.schedule=10s,20s,40s,80s,160s,320s,640s`.

**Verification.** `RetrySchedulerTest` (every default step's jitter range, last step repeating,
Retry-After bounds, the clamp, `null` without room, all 8 attempts fitting at maximum jitter),
`RetryPolicyPropertiesTest` (each validation rule), `RetryPolicyBindingTest` (the packaged
`application.yml` binds to the defaults; overrides; invalid and unknown keys abort context
startup), `DeliveryPolicyProviderTest`, `RetryJitterSourceTest` (two child JVMs must produce
different delays; on the pre-R4.1 code both printed the same 16 values in each of three runs),
`DeliveryWorkerTest` (the scheduler receives the cycle-relative number and the cycle deadline) and,
against PostgreSQL, `DeliveryWorkerIntegrationTest` (a replayed cycle's first retry is due in 5 to
15 s, not 30 to 60 min; no room before the deadline gives `RETRY_HORIZON_EXPIRED`; a one-hour
Retry-After lands at one hour), `DeliveryStoreIntegrationTest` (`RETRY_EXHAUSTED`,
`RETRY_HORIZON_EXPIRED`, a permanent code on the last attempt, recovery clamped to the row's
deadline and reasons in the recovery batch; the recovery retry index after a started or an
unstarted expired claim, with and without an earlier attempt, in both recovery paths) and
`FanoutIntegrationTest` (new cycles carry `v2` and 8 attempts through RabbitMQ).

**Evidence (cross-check by remediation step R7.4, 2026-12-03).** The classes named under
"Verification" above (`RetrySchedulerTest`, `RetryPolicyPropertiesTest`, `RetryPolicyBindingTest`,
`DeliveryPolicyProviderTest`, `RetryJitterSourceTest`, and the retry cases of
`DeliveryWorkerIntegrationTest`, `DeliveryStoreIntegrationTest` and `FanoutIntegrationTest`) exist
and run in `./gradlew check`. `DeliveryWorkerIntegrationTest` uses real PostgreSQL with a mocked
transport; the retry over real HTTP is the `503`-then-`200` case of
`EndToEndDeliveryIntegrationTest` and of the Compose end-to-end smoke (R7.3).

### Amendment: the jitter keeps start-to-start gaps within D-04 (staging game day 2, defect R9.2-GD2-ISOLATION, 2026-12-15)

**Status.** Proposed with the fix. Supersedes the jitter range of decision 2 and the step bounds of
decision 1.

**Context.** D-04's tolerance is measured from one attempt's `delivery_attempts.started_at` to the
next one's (master plan, GD-3 phase a, criterion C5): within `step +/- 50 %`. The scheduler counted
its delay from the failure and drew it from `[step/2, step + step/2]` inclusive, so a top draw (1 in
11 for the 10 s step, 1 in 61 for 60 s, 1 in 301 for 300 s) always put the next start beyond `1.5 x
step` by the failed attempt's duration plus the claim latency. In game day 2's phase a this
accounted for about 600 of the 4,771 gaps outside the tolerance on any host (the analysis's lane
model; the rest is the endpoint's serial lane falling behind, a capacity limit this amendment does
not change). For an odd step the bottom draw `floor(step/2)` was below `step/2` as well.

**Decision.** The delay is drawn from `[ceil(step/2), step + floor(step/2) - 1]` whole seconds: the
top second of the range is left out, as the margin for the attempt's duration and the claim latency,
and the bottom rounds up. Whenever the failed attempt and the claim of the retry take less than one
second together, the start-to-start gap lies within `[step/2, step + step/2]` for every draw (before
a longer Retry-After raises it and before the deadline clamp); a longer attempt still delays the
retry by its excess, because the delay keeps counting from the failure (counting from the attempt's
start instead would let a 10 s timeout eat most of a 10 s step). Steps are at least 2 s (startup
fails on a 1 s step): a 1 s step leaves no room for the margin. For the default schedule the ranges
are 5 to 14 s, 30 to 89 s, 150 to 449 s and so on, still "within +/-50 %"; the nominal schedule, its
17.6 h and the 24 h clamp are unchanged.

**Consequences.** The published retry claims (`retry-schedule`, `retry-intervals`) and
`docs/receiving-webhooks.md` section 7 stay true as written: the retries come about the step apart,
within +/-50 %. Section 7 now also says what the tolerance is measured against. For even steps (all
default steps) each delay is on average half a second shorter; for odd steps the mean is unchanged.
The margin also absorbs any offset between the backend's clock, from which the delay is counted, and
the database's, which stamps `started_at` and decides when a row is due. On a single host (Compose,
as on staging) the backend and PostgreSQL read the same clock; a deployment with a separate database
host must keep both synchronised (chrony or NTP). Retries of an endpoint whose single lane is
saturated still start later than due, by the lane's queueing delay. The marketing site's retry
simulator ports this rule from the contract pinned at v0.3.2 and needs a reviewed re-port when its
pin moves past this change. Test configurations with a 1 s step (the execution suite, a
failure-injection class, the worker's Retry-After tests) moved to 2 s.

**Verification.** `RetrySchedulerTest`: every default step's range is `[step/2, step + step/2 - 1]`
(before: `+ step/2`, red); the top draw leaves one second for each default step (red); for steps 2,
3, 10, 11, 60, 61, 300, 1,800 and 36,000 s and every draw, an attempt and claim of 0 or 999 ms give
a start-to-start gap within `[step/2, step + step/2]` (before: red at 999 ms for every step and at 0
ms for odd steps). `RetryPolicyPropertiesTest`: a 1 s step fails startup (before: accepted).

### Amendment: a larger start margin (staging game day 3, defect R9.2-GD3-C5A-GAPS, 2026-12-29)

**Status.** Accepted (maintainer, 2026-12-29). Supersedes the size of the margin (one second) of the amendment of
2026-12-15; everything else there stays.

**Context.** Game day 3's phase a (v0.4.1) had 27 retry gaps outside D-04 of C5a's class `other`:
lateness p99 3.448 s, maximum 4.203 s. The staging load trial of 2026-12-28 (v0.4.3, 20 events per
second) had one of 5,366: a first retry due 14.006 s after the failed attempt's start, inside its
band, that started 1.308 s late, at 15.314 s. Lateness there was 0.167 s at p50, 0.780 s at p99 and
1.841 s at most, with 26 retries more than one second late.

*Where the lateness comes from.* It is the queue of one endpoint's lane, not a wrong due time.

- An endpoint has one attempt in flight (D-02), so its due work is sent one after the other. In phase
  a the failing endpoint needs up to 16 attempts per second (4 first attempts and 12 retries). One
  attempt costs a claim, the preflight reads, the start's commit, the request (about 6 ms in the
  trial) and the finish's commit; the start and the finish each wait for the disk. In the 1.3 s in
  which the trial's late retry waited, the lane made 13 attempts per second, 77 ms each. Below 16 per
  second the queue grows by the difference, and every retry that comes due meanwhile waits behind it.
- Random bursts add to it: retries come due at random, so more than 20 can fall into one second.
  Then the start limit (`rate-per-project-per-second`) also holds the lane.
- The poll adds at most 250 ms, when due work finds the lane idle, and the minimum claim interval
  (25 ms) runs while the attempt does. Neither explains a second.

*Why it left the band.* The margin was one second. A top draw is one in 10 for the first step, so of
the trial's 26 retries later than a second about one was expected outside (26 x 0.44, the first
step's share, / 10 = 1.1), and one was. Any lane that is ever more than a second behind fails sooner
or later.

**Decision.** The margin left out at the top of the jitter range is a quarter of the step, rounded up
to whole seconds, and at most 5 s: `[ceil(step/2), step + floor(step/2) - min(ceil(step/4), 5)]`.

| Step | Delay drawn before | Delay drawn now | Margin | Mean delay before, now |
|---|---|---|---|---|
| 10 s | 5 to 14 s | 5 to 12 s | 3 s | 9.5 s, 8.5 s |
| 1 min | 30 to 89 s | 30 to 85 s | 5 s | 59.5 s, 57.5 s |
| 5 min | 150 to 449 s | 150 to 445 s | 5 s | 299.5 s, 297.5 s |
| 30 min and longer | up to `1.5 x step - 1 s` | up to `1.5 x step - 5 s` | 5 s | 2 s less |

Whenever the failed attempt's duration and the retry's lateness are together no longer than the
margin, the start-to-start gap lies within `step +/- 50 %` for every draw. The margin is bounded on
both sides: a quarter of a short step, so that a 2 to 4 s step keeps the former second and the range
is never empty, and 5 s for a long one, because lateness depends on the lane and not on the step. The
published tolerance, C5a's bounds, the lower bound of the range, Retry-After, the deadline clamp, the
whole-second draw, `policy-version` and the persisted data are unchanged. No migration.

**Alternatives.**

- *Two seconds for the 10 s step.* It covers the trial's largest lateness (1.841 s) by 0.15 s only.
  An exploratory queue model of the lane (not committed; 20 assumed lane speeds, 100 runs each, median
  lateness p99 0.6 to 1.7 s) still had a gap outside in 4 to 46 of 100 runs with it, in 0 to 19 with
  the chosen margin and in 49 to 94 with the former one. A model, not a measurement.
- *Five seconds for every step.* It covers game day 3's 4.203 s, but leaves 5 to 10 s for the first
  retry: a mean of 7.5 s and 6 values instead of 10, so retries of a failed burst come back closer
  together. An overloaded disk is a capacity fault to fix, not a reason to retry everyone earlier.
- *Take the lane's due work by the end of its band instead of by its due time.* A late top draw would
  overtake retries that have slack. It needs a persisted latest start, a new index on `deliveries` and
  a new claim order, and first attempts would need a rank among retries. Not proportionate.
- *Remove the poll's wait* by sleeping until the next due time: one more query per round and at most
  0.25 s less; in the model about a tenth fewer gaps outside.
- *Draw milliseconds instead of whole seconds.* It spreads retries of a burst better and in the model
  left about a third fewer gaps outside, but does not cover a late start by itself and changes the
  drawn unit of the policy and its ports. Possible later.
- *A faster lane* (fewer commits or statements per attempt): rejected for now in the ADR-017 amendment
  of 2026-12-15, point 4.

**Consequences.**

- Covered: lateness plus attempt duration up to 3 s for the first default step and up to 5 s for all
  others. Not covered: a first retry that starts more than 3 s late after a top draw, as game day 3 saw
  on an overloaded disk (p99 3.448 s). Such a gap still leaves the band and is still counted.
- Cost: the first retry comes on average 1 s earlier, every later one 2 s earlier. A receiver that is
  down gets the same number of attempts. The 10 s step has 8 possible delays instead of 10, so a
  burst that failed at once returns at up to a quarter more per second at that step. The nominal
  schedule and its 17.6 h are unchanged.
- `docs/receiving-webhooks.md` section 7 and the published claims stay true as written.
- The marketing site's simulator stays on its pinned release; the re-port already due when its pin
  moves now has this range.

**Verification.** `RetrySchedulerTest` (red before): every default step's range; the margin of 15 step
lengths from 2 s to 10 h; for 17 pairs of a step and an attempt duration plus lateness up to the
margin, every draw stays within `step +/- 50 %`, among them the trial's 1.314 s at 10 s and game day
3's 4.203 s at 60 s. `RetryGapLaneModelTest`: the real scheduler and start limit on a model lane in
virtual time that slows to 13 attempts per second for 5 s of every minute, ten seeds, about 5,400
retries each, lateness p50 about 0.15 s, p99 0.9 to 1.3 s (the trial: 0.78 s) and at most 1.2 to
2.1 s: no gap outside (before: 1 to 6 in nine of the ten). `RetrySchedulerParityTest`: the regenerated fixture. Benchmark
B4c has a scenario at C5a's rate (capacity README section 4.3); it has not been run for this change.
What only staging can show: that its lateness stays below 3 s.

## ADR-019: Endpoint lifecycle semantics

**Status.** Accepted for URL changes and disabling (remediation step R4.2, 2026-12-01) and for
deletion (remediation step R4.4, 2026-12-01, section "Deletion" below); the delivery destination
limit was aligned with the endpoint URL limit and reconciliation got its index in remediation step
R4.2b (2026-12-01), selected by the URL-change time since the PR #26 review (decision 5a,
2026-12-02); V15 widens the CHECK on `deliveries` and V16 changes `endpoints`, one table per
migration since PR #26 review 2 (2026-12-02). Decision D-05 of the
remediation plan, refined by ruling X-14 (in-flight rows are retargeted too, plus a reconciliation
sweep); ruling X-09 (no `endpoint` → `delivery` dependency) and X-16 (no new scheduled loop).

**Context.** Fan-out copies the endpoint's URL into `deliveries.destination_url`, and the worker
sends to that column. `PATCH /v1/endpoints/{id}` changed only the `endpoints` row, so correcting a
wrong URL, the most common reason for dead letters, never reached queued or retrying work, and
PR #19's replay re-sent to the stale URL (audit M-09). Disabled endpoints were excluded from
claims, but their expiry carried the generic `RETRY_HORIZON_EXPIRED` code and the semantics were
not written down (M-10, disabled half; R3.3 added `ENDPOINT_DISABLED_HORIZON_EXPIRED`). PR #19
also imported `delivery.repository` from `endpoint`, a package cycle (AGENTS.md section 6), and
locked rows in the reverse of the claim's order (H-07). Multi-statement store mutations did not
check that they ran inside a transaction (L-23).

**Decision.**

1. **Meaning of `destination_url`.** It is the URL the delivery's current cycle is sent to. Fan-out
   sets it from the endpoint; it follows the endpoint's URL while the delivery is `PENDING`,
   `RETRY_SCHEDULED` or `IN_PROGRESS`; a terminal delivery (`DELIVERED`, `DEAD_LETTERED`,
   `CANCELLED`) keeps the URL its last cycle used, which replay (R4.3, ADR-020) snapshots for a new
   cycle. Attempt rows record no URL; the read API (R7.1, ADR-023) shows the current cycle's
   `destinationUrl` only, so a per-attempt URL history remains a follow-up.
2. **Retarget in the update transaction.** When `EndpointService.updateEndpoint` receives a `url`
   whose canonical form differs from the stored one, the same transaction that updates the
   endpoint sets `destination_url` of the endpoint's non-terminal deliveries (project-scoped) to
   the new URL. `IN_PROGRESS` rows are included: the running attempt already holds the old URL in
   memory and its result never reads the column, while a row that then becomes `RETRY_SCHEDULED`
   must carry the new URL. Only `destination_url` and `updated_at` change; status, lease, attempt
   budget and cycle columns and the attempt and cycle rows are never written. An update of the
   description or the enabled flag alone, or the same URL in another spelling, writes no delivery
   row. DNS validation still runs before the transaction (ADR-008).
3. **Lock order (the ADR-017 table).** A URL update locks the endpoint's
   `endpoint_dispatch_controls` row `FOR UPDATE` first, waiting if a claim holds it (the row is
   created with `INSERT ... ON CONFLICT DO NOTHING` when the endpoint has never been fanned out);
   then the `endpoints` row `FOR UPDATE` (`FOR NO KEY UPDATE` since the amendment of 2026-12-15
   below); then delivery rows. While the control row is held, claims
   skip the endpoint, so a claim made after the update commits reads the new URL. An unknown
   endpoint takes no lock and returns 404. Description- and enabled-only updates lock the
   `endpoints` row alone, as before.
4. **Bounded and never waiting on a worker.** The retarget statement takes at most 500 rows
   (`FOR UPDATE SKIP LOCKED`, in id order on `idx_deliveries_endpoint_active`) and repeats while a
   statement is full, at most 20 times, so one request updates at most 10,000 deliveries. A row a
   worker holds at that moment is skipped, never waited for.
5. **Reconciliation.** `DeliveryStore.reconcileStaleDestinations` gives every non-terminal delivery
   of a nondeleted endpoint whose URL changed in the last 24 hours (`endpoints.url_changed_at`,
   decision 5a) its endpoint's current URL when the two differ, skipping locked rows. It covers a fan-out whose statement read
   the old URL before the update committed (its rows were invisible to the update), rows the
   update skipped, and rows beyond its bound. It never writes a URL that a concurrent edit has
   superseded (CodeRabbit PR #26 M1, reproduced on PostgreSQL 18.7 before the fix: a statement
   that had read URL B locked the delivery row, a URL change to C skipped that row and committed,
   and the statement then committed B). The statement therefore locks each selected delivery row
   `FOR UPDATE` and its `endpoints` row `FOR SHARE`, both `SKIP LOCKED`: while an endpoint mutation
   holds the endpoint row (`FOR NO KEY UPDATE` since the amendment of 2026-12-15 below, which
   conflicts with `FOR SHARE` as `FOR UPDATE` did), the endpoint's rows are skipped for this tick; a URL change
   that committed after the statement's snapshot is seen through PostgreSQL's re-check of the newest
   row version, so the newer URL is written; a URL change that arrives while the statement holds
   the share lock waits for it (milliseconds) and then retargets the row. Because the statement
   never waits it cannot be part of a deadlock, even though it locks `deliveries` and `endpoints`
   rows in one step. Replay (`FOR SHARE`) and fan-out's foreign-key check (`FOR KEY SHARE`) do not
   conflict with it; a description-only PATCH, a disable or a secret rotation makes it skip that
   endpoint for one tick. The non-scheduled
   `DeliveryDispatcher.reconcileEndpointChanges()` runs it at the end of every lease-recovery tick
   (every `recovery-interval`, 5 s) in the housekeeping batches (`housekeeping-batch-size` x
   `max-batches-per-tick`, 500 x 20 by default); no fifth scheduled loop is added and
   `spring.task.scheduling.pool.size` stays 4. It runs where the dispatcher runs, which is where
   deliveries are claimed. The lookback is far longer than the 5 s tick and keeps the cost
   proportional to recent URL changes rather than to the queue.

   **5a. Selected by the URL-change time, not by `updated_at` (PR #26 review, issue 9; V16).** Every
   endpoint write sets `updated_at`, including a secret rotation and the re-encryption job
   (`SigningSecretReencryptionService`). Selecting by it made a fleet re-encryption put every
   endpoint inside the lookback for a day, so the index gave no selectivity exactly when the
   fleet was large. A stale destination can only come from a URL change, so V16 adds
   `endpoints.url_changed_at` (`TIMESTAMPTZ NOT NULL DEFAULT now()`), set on insert by the default
   and by `WebhookEndpointRepository` to `now()` only when an update changes the stored canonical
   URL (`CASE WHEN url IS DISTINCT FROM ? ...`), and indexes it (`idx_endpoints_url_changed_at`,
   `endpoints (url_changed_at) WHERE deleted_at IS NULL`). `updated_at` keeps its meaning (last
   write of any kind). Existing rows get the time V16 runs, a constant default that rewrites no
   row: for the first 24 hours every endpoint is inside the lookback once, which also covers URL
   changes made before V16 and URL changes that an instance of the previous build (which does not
   set the column) makes during a rolling deployment. Alternatives rejected: leaving rotation and
   re-encryption without an `updated_at` write (changes the API's `updatedAt` meaning and keeps a
   column with two jobs); backfilling from `updated_at` (rewrites every endpoint row inside the
   migration, keeps the rotation noise, and loses the overlap coverage); a trigger (hidden
   behaviour; the application already owns `updated_at` the same way).
6. **Package boundary and transactions.** `endpoint.application.EndpointDeliveryHooks` declares
   what an endpoint mutation needs from the engine (`lockDispatchControl`,
   `retargetNonTerminalDeliveries`; R4.4 adds cancellation) and
   `delivery.application.DeliveryStoreEndpointDeliveryHooks` implements it over `DeliveryStore`.
   `endpoint` imports nothing from `delivery`. The hooks and the store methods behind them throw
   `IllegalStateException` unless a transaction is active, so the lock and the retargeted rows
   commit or roll back with the endpoint update.
7. **Disabled endpoints pause; the horizon keeps running.** Disabling (`POST .../disable` or
   `PATCH` with `enabled: false`) excludes the endpoint from claims and from new fan-out; events
   fanned out while it is disabled create no delivery for it. Queued deliveries stay `PENDING` or
   `RETRY_SCHEDULED` and consume no attempt. An attempt already in flight completes and records its
   result; a retry it schedules waits like the others. Horizon expiry (R3.3) dead-letters a queued
   delivery whose cycle deadline passes while its endpoint is disabled with
   `ENDPOINT_DISABLED_HORIZON_EXPIRED`, a reason read from the endpoint at expiry time. Enabling
   resumes claiming and resets nothing: `attempt_count`, `cycle_attempt_count`, `max_attempts`,
   `next_attempt_at` and the cycle deadline stay as they were, and deliveries dead-lettered while
   disabled stay dead-lettered. Disable and enable write no delivery row and lock only the
   `endpoints` row.

**Alternatives rejected.** Resolving the endpoint's current URL at send time: loses the per-cycle
target that replay and the audit trail rely on, and races with deletion. Retargeting only
`PENDING` and `RETRY_SCHEDULED` (D-05 read literally): an in-flight row that then becomes
`RETRY_SCHEDULED` would keep the old URL. Pausing the horizon while disabled: deliveries would
never terminalize, which breaks the dead-letter semantics and the 30-day retention bound. Waiting
for locked delivery rows instead of skipping them: a PATCH would wait for workers and could hold
the endpoint's control row for the length of a slow attempt's bookkeeping. A dedicated scheduled
loop for reconciliation: one more scheduler thread for a statement that usually finds nothing
(X-16). A direct `endpoint` → `delivery` import (PR #19): a package cycle.

**Consequences and limits.**

- A URL change is visible to the next claim after the update commits. Until reconciliation runs
  (at most one lease-recovery tick, 5 s by default, on an instance with the dispatcher enabled), a
  delivery that was locked during the update or created by a racing fan-out can still be claimed
  with the previous URL; that previous URL was validated when it was set, and the transport
  validates every destination again at send time. Reconciliation itself never writes a superseded
  URL (decision 5).
- Every URL an endpoint accepts fits `destination_url` (remediation step R4.2b, V15). Until V15,
  `ck_delivery_destination` (V10) admitted 2,000 bytes while the API accepts 2,048 canonical bytes
  (R2.4): a URL change or reconciliation to a 2,001 to 2,048-byte URL was skipped with a WARN, a
  replay to one was refused with `409`, and fan-out of an event type with such a subscriber failed
  for every subscriber of that event (one fan-out statement; the notification was dead-lettered and
  no delivery was created). V15 widens the CHECK to 9 to 2,048 bytes (`NOT VALID`, then `VALIDATE
  CONSTRAINT`; widening cannot fail for an existing row) and the guards are gone;
  `EndpointLifecycleIntegrationTest` reads the CHECK from the database and pins its bound to
  `EndpointUrls.MAX_URL_BYTES`, because `endpoint` may not import `delivery` (X-09).
- Reconciliation reads the endpoints whose URL changed recently through
  `idx_endpoints_url_changed_at` and looks up only their deliveries. With 10,000 endpoints, all
  re-encrypted a minute earlier, and 100,000 deliveries, PostgreSQL 18.7 returns exactly the 10
  endpoints whose URL changed (11 buffers for the index scan) and the statement runs in about 4 ms
  under both plan modes; selected by `updated_at`, the same fixture read all 10,000 endpoints with
  a sequential scan (custom plan) or probed `endpoints_pkey` 1,010 times from the deliveries side
  (generic plan). The EXPLAIN gate requires an index scan of `idx_endpoints_url_changed_at`
  returning exactly those 10 rows, with short (about 30-byte) and long URLs, and forbids any
  sequential scan of `endpoints` or `deliveries`. A very small `endpoints` table (a few hundred
  narrow rows, about 10 pages) may legitimately be read with a sequential scan, which is cheaper
  there than the index; the gate's fixture is far above that size (measured on PostgreSQL 18.7:
  sequential scans up to 500 endpoints, the index from 1,000).
- A delivery whose endpoint's URL changed more than 24 hours ago is not reconciled. That needs
  reconciliation to have been stopped for a day, for example every instance running without the
  dispatcher.
- One table per migration (PR #26 review 2, issue 1). V15 locks only `deliveries`, V16 only
  `endpoints`, and Flyway commits each on its own (`spring.flyway.group` is false). The previous
  build takes the two tables in both orders: a worker starting an attempt locks its delivery row
  and then reads `endpoints`, and a replay share-locks the `endpoints` row and then the delivery
  row. A single migration transaction that held one table while waiting for `ACCESS EXCLUSIVE` on
  the other therefore deadlocks with one of them during a rolling deployment, aborting either the
  worker's transaction or the migration. `SchemaUpgradeIntegrationTest` reproduced this on
  PostgreSQL 18.7 for both orders before the split. V15 runs first, so that V16's column default,
  which starts the 24-hour window covering the previous build's URL changes, is stamped as late as
  possible.
- Deploying V15 and V16 on a populated database follows the deploy runbook
  (`docs/runbooks/deploy-rollback-rollforward.md`, section C), which records the measured locks
  with 1,000,000 deliveries and 1,000 endpoints:
  - unaided, V15 holds `ACCESS EXCLUSIVE` on `deliveries` until it commits (about 80 ms, nearly
    all of it the `VALIDATE` scan);
  - unaided, V16 holds `ACCESS EXCLUSIVE` on `endpoints` (about 8 ms);
  - after the runbook's out-of-band procedure, neither takes a lock on either table.

**Rollback.** R4.2 itself needed no migration. Reverting restores frozen URLs; deliveries already
retargeted keep the customer's current URL, which is safe. Reconciliation is idempotent and can be
switched off by removing the `reconcileEndpointChanges()` call from the lease-recovery tick. V15
and V16 (R4.2b) are forward-only. The previous build runs against both: it re-applies its own
2,000-byte guards and ignores `url_changed_at` and the index. The CHECK must not be narrowed again
in place. The deploy runbook, section C, has the rollback and roll-forward rules.

**Verification.** `EndpointLifecycleIntegrationTest` (Spring `EndpointService` on PostgreSQL:
non-terminal rows retargeted and terminal rows, statuses, leases, budgets and attempts untouched;
the other tenant's rows and a foreign project's id untouched; canonical URL stored; same URL in
another spelling writes nothing; only a
URL change locks the control row, and while the PATCH waits for the endpoint row a claim skips the
endpoint; a worker-held row is skipped within 2 s and reconciled afterwards; a PATCH that commits
a newer URL while a reconciliation statement holds its locks ends with the newest URL, and an
endpoint row held by a mutation makes reconciliation skip it within 2 s; PATCH and claim racing
on four threads for 10 rounds without a deadlock; 1,200 rows in three statements of 200, 500 and
500 rows; disabled expiry through `disableEndpoint` and `PATCH enabled=false`; budgets unchanged
across re-enable; `listDue` excludes the disabled endpoint), `DeliveryStoreIntegrationTest`
(fan-out race, deleted endpoint, terminal row and lookback; at most 20 statements of at most 500
rows with the remainder reconciled; the transaction guard; control-row creation and locking;
tenant scoping; URLs of 2,000, 2,001 and 2,048 bytes in both statements and 2,049 refused by the
CHECK; reconciliation in a lease-recovery tick), `DeliveryHousekeepingPlanIntegrationTest` (EXPLAIN
gate of reconciliation under custom and generic plans, short and long URLs, after a fleet
re-encryption: an index scan of `idx_endpoints_url_changed_at` returning only the endpoints whose
URL changed, no sequential scan of `endpoints` or `deliveries`), `FanoutStoreIntegrationTest` (a
2,000, 2,001 or 2,048-byte subscriber and another subscriber both get a delivery),
`SchemaUpgradeIntegrationTest` (V14 to V16 with a queued delivery, the CHECK's exact definition and
the column added without a rewrite; V15 and V16 after the out-of-band procedure rebuild nothing; a
NOT VALID swap is only validated; a hand-made CHECK without the `https://` rule is replaced; a
column or index of V16's name with another shape stops V16 after V15 committed; a previous-build
transaction holding a delivery row, or an endpoint row, while the migrations run commits without a
deadlock, and so do the migrations), `HarnessContextIntegrationTest` (Flyway runs without a group
transaction), `EndpointLifecycleIntegrationTest`
(only a URL change moves `url_changed_at`; a same-URL respelling, a description or enabled change and
a secret rotation do not), `SigningSecretReencryptionServiceIntegrationTest` (re-encryption moves
`updated_at` but not `url_changed_at`), `DeliveryDispatcherTest` and
`DeliveryStoreEndpointDeliveryHooksTest`. `EndpointLifecycleIntegrationTest` also retargets to
2,000, 2,001 and 2,048-byte URLs, refuses 2,049 bytes before taking a lock and pins the two URL
limits.

### Deletion (remediation step R4.4)

**Context.** On `main`, `DELETE /v1/endpoints/{id}` only set `endpoints.deleted_at`; queued
deliveries were never claimed again and were dead-lettered at their deadline, up to 24 hours later
(R3.3 gave them the reason `ENDPOINT_DELETED`). PR #19 (`9630e1d`, not merged) cancelled them, but
locked the `endpoints` row before the dispatch control rows, the reverse of the store's lock order,
and deadlocked with concurrent delivery transactions (`40P01`, audit H-07); it marked the `STARTED`
attempt of an in-flight delivery `ABORTED` while leaving the delivery `IN_PROGRESS`, so the
worker's real result was refused and a delivered webhook ended dead-lettered (H-08); it cancelled
every row in three unbounded statements inside the request (M-24); a fan-out racing the deletion
left a `PENDING` row that was never cancelled (L-21); and its tests built `EndpointService` by hand,
so the transaction never applied, with no in-flight case (M-27).

**Decision.**

8. **One transaction, canonical lock order.** `EndpointService.deleteEndpoint` runs in
   `transactions.execute` (no `@Transactional`, so a hand-built instance behaves the same):
   `SET LOCAL lock_timeout = '5s'` and `statement_timeout = '10s'`; the endpoint's control row
   `FOR UPDATE` through `EndpointDeliveryHooks.lockDispatchControl` (created first when missing; an
   unknown endpoint takes no lock); the `endpoints` row `FOR UPDATE` (`FOR NO KEY UPDATE` since
   the amendment of 2026-12-15 below; `404` when missing or already deleted); the soft delete; then `EndpointDeliveryHooks.cancelQueuedDeliveries`. This is the
   ADR-017 row "endpoint mutations that touch deliveries", the same order as a URL change. A claim
   holding the control row finishes first; later claims skip the endpoint; a URL change and a
   deletion serialise on the control row; a replay's `endpoints FOR SHARE` lock either precedes the
   deletion, which then cancels the replayed cycle, or waits for it and answers `404`. No
   transaction takes `deliveries` before `endpoints` or `endpoints` before the control row.
9. **Queued deliveries are cancelled in bounded, skipping batches.**
   `DeliveryStore.cancelQueuedDeliveriesForEndpoint` locks up to 500 of the endpoint's `PENDING`
   and `RETRY_SCHEDULED` rows in id order on `idx_deliveries_endpoint_active` with `FOR UPDATE SKIP
   LOCKED` and, in the same statement, moves them to `CANCELLED` with `ENDPOINT_DELETED`
   (`next_attempt_at` and the lease columns cleared) and closes their current cycle `CANCELLED`.
   It repeats while a statement is full, at most 20 times, so one request cancels at most 10,000
   rows. `terminal_at` is the database's `statement_timestamp()`, or the cycle's start if a cycle
   that a racing fan-out committed started later (the cycle CHECK needs `terminal_at >=
   started_at`); no JVM time is written. The reason is fixed by the delivery side
   (`DeliveryStoreEndpointDeliveryHooks`), so `endpoint` still imports nothing from `delivery`.
10. **In-flight attempts keep their real result.** Deletion never selects, locks or writes an
    `IN_PROGRESS` row or a `STARTED` attempt. When the attempt reports, `finishAttempt` applies its
    fences as before, records the outcome, HTTP status and error code on the attempt row, and then
    reads `endpoints.deleted_at` without a lock: a success becomes `DELIVERED`; any other result of
    a deleted endpoint becomes `CANCELLED` with `ENDPOINT_DELETED` (`IN_PROGRESS → CANCELLED` is
    legal) instead of being rescheduled or dead-lettered. If the deletion commits after that read,
    the row is left `RETRY_SCHEDULED` and the sweep cancels it. Lease recovery and preflight
    release are unchanged; a row they reschedule for a deleted endpoint is cancelled by the sweep.
11. **The deleted-endpoint sweep.** `DeliveryStore.cancelQueuedDeliveriesOfDeletedEndpoints`
    cancels, with `ENDPOINT_DELETED`, the queued rows of endpoints deleted in the last seven days
    (`endpoints.deleted_at >= statement_timestamp() - 7 days`) that no other transaction holds,
    closing their cycles. `DeliveryDispatcher.reconcileEndpointChanges()` runs it after URL
    reconciliation on every lease-recovery tick, in the housekeeping batches (500 rows, at most 20
    per tick); no loop is added and `spring.task.scheduling.pool.size` stays 4. It covers rows the
    request skipped or did not reach, rows of a fan-out whose recipient snapshot predates the
    deletion (L-21), a retry scheduled by an attempt that read the endpoint just before the
    deletion committed, and claims released by preflight or lease recovery after it. The
    deliveries are probed per deleted endpoint in a `LATERAL` subquery with its own limit and row
    locks. The plain join ordered by `d.id` that the step specification proposed lets the planner
    walk `deliveries_pkey`: with 30% of 2,000 endpoints deleted in the window and nothing left to
    cancel, PostgreSQL 18.7 read all 500,000 deliveries on every tick (220 to 230 ms), while the
    `LATERAL` form probed the 610 deleted endpoints (7 to 11 ms) under both plan modes.
12. **Error mapping.** A lock wait longer than 5 s raises PostgreSQL's `lock_not_available`
    (SQLSTATE `55P03`). Spring Framework 7's default translation leaves class 55 uncategorized, so
    `config.LockNotAvailableExceptionTranslator`, the application's `SQLExceptionTranslator` bean
    (Spring Boot applies a unique one to the auto-configured `JdbcTemplate`), translates it to
    `CannotAcquireLockException` and delegates every other state to the default
    `SQLExceptionSubclassTranslator`. As a `TransientDataAccessException` it is answered by
    `ApiExceptionHandler` with `503`, `Retry-After: 2` and the fixed detail "Database is
    temporarily unavailable" (R3.4); the transaction has rolled back, nothing was deleted.

**Alternatives rejected (deletion).** Aborting the `STARTED` attempts of in-flight deliveries (PR
#19): discards the real HTTP result and records a delivered webhook as a dead letter (H-08).
Cancelling `IN_PROGRESS` rows during the deletion: the same loss, and a worker would have to treat
a cancelled row as a fenced no-op. Locking the `endpoints` row first (PR #19): the reverse of the
claim and URL-change order, a deadlock (H-07). Routing the deletion through the old per-row
`DeliveryStore.lock()`: N round trips, and that order no longer exists after R3.2. Cancelling
everything synchronously (PR #19): an unbounded request transaction (M-24). Plain `FOR UPDATE` in
the cancellation batch: the request would wait for housekeeping or a worker holding a row; `SKIP
LOCKED` plus the sweep never waits and still completes. Driving the sweep from all queued
deliveries: O(queue depth) every 5 s. Retrying deadlock losers inside the request: deadlocks are
designed out; a residual `40P01` is a defect to fix.

**Consequences and limits (deletion).**

- A deleted endpoint's queued delivery normally ends `CANCELLED` with `ENDPOINT_DELETED`, in the
  deletion's transaction or within one lease-recovery tick (5 s) on an instance that runs the
  dispatcher. It ends `DEAD_LETTERED` with the same reason only when its cycle deadline passes
  before the sweep sees it: an endpoint deleted more than seven days earlier (the sweep must have
  been stopped that long) or no instance running the dispatcher.
- Deletion cannot recall a webhook that is already being sent; its attempt is recorded as
  `DELIVERED` when the receiver accepts it.
- A deletion waits at most 5 s for a lock and is then answered `503`; the endpoint is unchanged and
  the client repeats the request.
- The sweep reads `endpoints` with a sequential scan (there is no index on `deleted_at`, and this
  step adds no migration), probing only recently deleted endpoints' deliveries. A partial index on
  `endpoints(deleted_at) WHERE deleted_at IS NOT NULL` is a follow-up if the endpoint count grows.
  Soft-deleted endpoints are not purged (R5.2).

**Rollback (deletion).** No migration. Reverting restores "deletion cancels nothing"; rows already
`CANCELLED` stay terminal, which is correct. The sweep is idempotent; removing it from
`reconcileEndpointChanges()` leaves deleted endpoints' queued rows to horizon expiry
(`DEAD_LETTERED`/`ENDPOINT_DELETED`).

**Verification (deletion).** `EndpointDeletionIntegrationTest` (Spring `EndpointService` on
PostgreSQL: queued rows cancelled with cycles closed, other endpoints and tenants untouched; `404`
for another project's or an already deleted endpoint; an in-flight attempt keeps its real outcome,
`CANCELLED` after a retryable result and `DELIVERED` after a success, its `STARTED` attempt and
lease untouched by the deletion; stale workers fenced; 1,250 rows with two statements, 1,000 in the
request and 250 by the sweep in `reconcileEndpointChanges()`; the L-21 row; the seven-day window;
the 5 s lock timeout as `CannotAcquireLockException` with SQLSTATE `55P03`; the hooks outside a
transaction), `EndpointDeletionLockOrderIntegrationTest` (two sessions: a claim holding the
control row makes the deletion wait before it touches the `endpoints` row, and both complete; a
deletion holding both rows makes claims return nothing within 1 s; an `endpoints` row held by
another session makes the deletion wait while it already holds the control row; a worker-held
queued row is skipped and swept later; the lock footprint probed from another session; replay
before and after deletion; 20-round races against PATCH, replay, and a worker with housekeeping,
none failing), `EndpointDeletionHttpIntegrationTest` (`204`; `503` with `Retry-After: 2` and no
internals), `DeliveryStoreIntegrationTest` (`finishAttempt` for every outcome on a deleted
endpoint; bounded statements; the sweep against rows in every state, an active endpoint, an
out-of-window deletion and another project; the transaction guard; argument checks; the sweep in a
lease-recovery tick; preflight and lease-recovery paths; the lock footprint),
`DeliveryHousekeepingPlanIntegrationTest` (EXPLAIN gate of the sweep under custom and generic
plans), `LockNotAvailableExceptionTranslatorTest`, `DeliveryDispatcherTest` and
`DeliveryStoreEndpointDeliveryHooksTest`. PR #19's own code, run with the same assertions in a
detached worktree, marks the in-flight attempt `ABORTED`, refuses the later `finishAttempt`, and
loses a two-session race with `40P01 deadlock detected`.

**Evidence (cross-check by remediation step R7.4, 2026-12-03).** The classes named under
"Verification" (URL changes and disabling) and "Verification (deletion)" above exist and run in
`./gradlew check`, among them `EndpointLifecycleIntegrationTest`, `EndpointDeletionIntegrationTest`,
`EndpointDeletionLockOrderIntegrationTest`, `EndpointDeletionHttpIntegrationTest`,
`DeliveryStoreEndpointDeliveryHooksTest`, `DeliveryHousekeepingPlanIntegrationTest` and
`SchemaUpgradeIntegrationTest` (V15, V16).

### Amendment: endpoint row locked `FOR NO KEY UPDATE` (staging game day 2, defect R9.2-GD2-ISOLATION, 2026-12-15)

**Status.** Proposed with the fix. Supersedes the lock mode, not the lock order, of decisions 3, 5
and 8, of the ADR-017 rows "Replay" and "Endpoint mutations that touch deliveries" and of ADR-021
decision 10 (subscription cap).

**Context.** In game day 2's GD-3 (game day of 2026-12-14; GD-3 ran from 00:04 UTC on 2026-12-15,
v0.3.2) tenant B's p99 end-to-end latency rose to 3,893 ms in phase c, against a bound of 2,467 ms,
while its own endpoint was healthy. The phase-c mode switch was a `PATCH` of tenant A's endpoint
URL. It held A's `endpoints` row `FOR UPDATE` while it retargeted about 9,000 queued deliveries in
the same transaction (decision 4, up to 10,000 rows). Every fan-out insert of an A event references
that row through `fk_deliveries_endpoint_project` and `fk_endpoint_control_project`, and
PostgreSQL's foreign-key check takes `FOR KEY SHARE` on it, which conflicts with `FOR UPDATE`. Each
A notification therefore held one of the two fan-out consumers that every tenant shares for the 2 s
`lock_timeout` and was requeued (contention), and B's notifications queued behind them. A `PATCH`
that holds the row longer than the contention budget (`contention-max-redeliveries`, 10) would even
dead-letter A's notifications. The mechanism is reproduced by the tests below; its share of the
measured p99 is not (the record has no `PATCH` durations or contention counts), so the staging
re-run measures it.

**Decision.** `WebhookEndpointRepository.findForUpdateAndProject`, the endpoint row lock of every
endpoint mutation (URL, description or enabled change, enable, disable, deletion, secret rotation,
subscription create and delete), takes `FOR NO KEY UPDATE` instead of `FOR UPDATE`; the signing
secret re-encryption job's batch lock becomes `FOR NO KEY UPDATE SKIP LOCKED` for the same reason.
This follows the rule `docs/AUTH_PLAN.md` section 5.6 already applies to `organizations`, `projects`
and `users` (rows referenced by foreign keys are not locked `FOR UPDATE`). It is safe because no
endpoint mutation changes a key of the row: `id` and `project_id` are never written, and the URL's
unique index `idx_endpoints_project_url_active` is partial (V5), which PostgreSQL does not count as
a key, so every `UPDATE` of an endpoint, the soft delete included, already takes only `FOR NO KEY
UPDATE` implicitly. What the lock still excludes is unchanged: another mutation of the same endpoint
(`FOR NO KEY UPDATE` conflicts with itself, so the second waits and then reads the first's committed
row: no lost update), a replay (`FOR SHARE` waits, decision 8 and ADR-020) and reconciliation (`FOR
SHARE SKIP LOCKED` skips the endpoint for a tick, decision 5). What it no longer excludes is the
`FOR KEY SHARE` of a foreign-key check: a fan-out of the endpoint's events commits while the
mutation is open. The tenant predicate of the lock is unchanged (`id` and `project_id`).

**Why the semantics do not change.** A fan-out that ran during a mutation already read the endpoint
from its statement snapshot, the state before the mutation committed, and inserted after its wait; a
fan-out whose wait reached the 2 s lock timeout was requeued and ran again after the commit, against
the new state. Now every racing fan-out commits from its snapshot at once. Its deliveries are either
seen by a later retarget or cancel statement of the same request, or left to reconciliation or the
sweep, the paths that already handled a fan-out whose snapshot predated the mutation; the number of
stale rows is the same or smaller. During a URL change it copies the old URL into the new delivery,
which reconciliation retargets within one lease-recovery tick (decision 5, the "racing fan-out"
case), and the transport validates that URL at send time. During a deletion its delivery is
cancelled by the deleted-endpoint sweep (decision 11, the L-21 case). During a disable it creates a
delivery that waits while the endpoint is disabled (decision 7). The control row lock of a URL
change or deletion (decision 3) is untouched, so claims still skip the endpoint until the change
commits.

**Limits.** A URL change or deletion of an endpoint that never had a delivery inserts its control
row before locking it (decision 3); until that transaction commits, the endpoint's first fan-out
waits for the uncommitted insert (`ON CONFLICT DO NOTHING` waits for a concurrent insert of the same
key). Such a transaction retargets or cancels nothing, so it is short; the long transactions of game
day 2 had thousands of deliveries and therefore an existing control row (fan-out inserts it with the
first delivery, V12 backfilled the rest). The fan-out consumers remain shared by all tenants (no
per-tenant bulkhead), and a URL change still writes up to 10,000 deliveries in its request; those
are separate follow-ups of the analysis (fan-out concurrency and prefetch, a bounded in-request
retarget with a stale-destination guard). Endpoint creation took the project row `FOR UPDATE`
for its count check, which blocked the foreign-key checks of the whole project's ingestion and
fan-out while it was held; the second amendment of 2026-12-15 below moves it to `FOR NO KEY UPDATE`.

**Verification.** `EndpointMutationFanoutConcurrencyIntegrationTest` (PostgreSQL and RabbitMQ; each
mutation runs through the real service in a transaction held open on another thread): for each of
the eight mutations, another session gets `FOR KEY SHARE` on the endpoint row at once but not `FOR
SHARE` or `FOR NO KEY UPDATE` (before: `FOR KEY SHARE` was refused too, red); a URL, description,
disable, secret, subscribe or unsubscribe change open while an event of the endpoint fans out with
production's 2 s `lock_timeout` lets the fan-out commit (before: `CannotAcquireLockException`, red);
the delivery of a fan-out racing a URL change is retargeted by reconciliation after the commit, and
one racing a deletion is cancelled by the sweep with `ENDPOINT_DELETED`; with tenant A's URL change
open, 4 A and 20 B notifications on the two shared consumers all fan out without a contention
requeue (before: the 4 A notifications cycled through lock timeouts, red); a description change
started while a URL change is open waits and then keeps both changes; a lock requested with another
tenant's project finds nothing and locks nothing. The tests that model an endpoint mutation from a
raw session (`EndpointLifecycleIntegrationTest`, `EndpointDeletionLockOrderIntegrationTest`,
`DeliveryReplayIntegrationTest`, `SigningSecretReencryptionServiceIntegrationTest`) now take the
same `FOR NO KEY UPDATE`.

### Amendment: project row locked `FOR NO KEY UPDATE` for endpoint creation (second amendment, follow-up of R9.2-GD2-ISOLATION, 2026-12-15)

Endpoint creation locked the project's row `FOR UPDATE` before it counts the project's nondeleted
endpoints against `MAX_ENDPOINTS_PER_PROJECT` (1,000) and inserts. `FOR UPDATE` also conflicts with
the `FOR KEY SHARE` that every foreign-key check of the project takes (`events`, `outbox_messages`,
`deliveries` and the other rows that reference `projects`), so while a creation was open the whole
project's ingestion and fan-out waited. Usually that is the count and one insert, but the insert
waits on the partial unique index `idx_endpoints_project_url_active` when another transaction is
moving an endpoint of the project to the same URL, a long URL change included (game day 2's
mode switch retargeted about 9,000 deliveries in one transaction), and the project's ingestion
then waited for that change too.

*Decision.* `EndpointService` locks the project row `FOR NO KEY UPDATE`, the `docs/AUTH_PLAN.md`
section 5.6 rule for rows that foreign keys reference. The count check keeps its mutual exclusion:
`FOR NO KEY UPDATE` conflicts with itself, so a second creation of the project waits for the first
to end and then, in a new statement under `READ COMMITTED`, counts the first's committed endpoint;
the project can never exceed the limit. The mode also still conflicts with every other explicit or
implicit lock on the row that `FOR UPDATE` conflicted with, except `FOR KEY SHARE`: the console's
`FOR NO KEY UPDATE` of the project (API-key creation), a rename's implicit `FOR UPDATE` (V1's
unique index on the name) and `FOR SHARE`. No path deletes a project row. The only change is that
foreign-key checks, and the console listener's `FOR KEY SHARE` pre-lock, no longer wait for a
creation, nor a creation for them.

*The console pre-lock.* `ConsoleAuditMutationListeners` takes the project row `FOR KEY SHARE`
before a console endpoint change locks its own rows, because a machine creation holding the row
`FOR UPDATE` and waiting for that change's endpoint row in the active-URL index deadlocked with the
change's audit insert (AUTH_PLAN step A.6). That cycle cannot form any more: the creation's lock no
longer conflicts with the audit row's foreign-key check, and the creation waits for the console
change on the URL index only. The pre-lock stays: it is still the order of AUTH_PLAN section 5.6
(the audit row's lock is taken before the service's rows), and a project rename, the one remaining
`FOR UPDATE` of the row, first waits for the organization row the console change holds. So the
pre-lock is now a safety margin, not needed for correctness: the deadlock regression test
(`givenConsoleDeletionPausedBeforeItsAuditRow_whenMachineCreatesTheSameUrl_thenNoDeadlockAndBothSucceed`)
is unchanged and passes, but it would pass without the pre-lock too, so it no longer guards it.

*Verification.* `EndpointMutationFanoutConcurrencyIntegrationTest`, section "endpoint creation"
(PostgreSQL and RabbitMQ, the creation running through the real service in a transaction held open
on another thread): another session gets the project row `FOR KEY SHARE` at once but not `FOR SHARE`
or `FOR NO KEY UPDATE` (before: `FOR KEY SHARE` was refused too, red); an event of the project is
ingested within 5 s (before: it waited for the creation, red); an event of the project fans out with
production's 2 s `lock_timeout` (before: `CannotAcquireLockException`, red); with a creation waiting
on the URL index behind a URL change to its URL, an event of the project is ingested and fans out
while the creation still waits, and the creation is refused as a duplicate after the change commits
(before: the ingestion waited, red); with 999 endpoints and the 1,000th creation open, a second
creation waits for the project row and is then refused with `EndpointCapacityException`, leaving
1,000 (passes before and after: the guard that the limit's mutual exclusion is kept).

## ADR-020: Replay semantics — per-delivery idempotency keys, reason fingerprint, quota, audit

**Status.** Accepted (remediation step R4.3, 2026-12-01). Decision D-06 of the remediation plan
(re-land PR #19's replay on the remediated store instead of merging it), refined by ruling X-14
(optional `reason` body, `409` for a disabled endpoint, a quota table of its own, `202`/`200`,
field `cycleNumber`). Audit findings M-22, M-23, L-13, L-20, L-23 and the replay parts of M-04,
M-09 and M-27.

**Context.** PR #19 (`9630e1d`, not merged) added `POST /v1/deliveries/{deliveryId}/replay`. Its
`Idempotency-Key` was checked only by the database `CHECK` (an invalid key was a 500); V9 made keys
unique per project although the API is per delivery; its unique-violation handler ran SQL in the
aborted transaction (`25P02`, a 500); it had no quota. Its fingerprint was `sha256(key)`, so "same
key, different request" could not happen. Its service checked the fingerprint and inserted the
audit row on state read before the store's lock, so concurrent requests wrote duplicate audit rows
(M-23). `replayed` was always `true` and `replayedAt` was the response time (L-20). The store method
ran outside `transactions.execute` with `SET CONSTRAINTS` and the lock order that ADR-017 replaced
(L-23, H-07), copied the old cycle's policy, URL and a hard-coded 24 h deadline without the 30-day
retention cap (M-04, M-09, L-13), and its audit table used single-column foreign keys (L-13). Its
tests constructed services by hand, so no transaction applied (M-27).

**Decision.**

1. **Request.** `Idempotency-Key` is required and validated by the controller against
   `[A-Za-z0-9._:-]{1,128}` (`400`, `InvalidRequestException`, before any database access). The
   optional JSON body `{"reason": "..."}` is read strictly: it must be an object whose only member
   is `reason`, a string or null. The effective reason is `manual-replay` when the body or the field
   is absent or null; otherwise the reason with surrounding whitespace stripped, non-empty and
   without control characters or unpaired surrogates. The reason as sent may have at most 160
   Unicode code points (`delivery_cycles.reason` is `VARCHAR(160)`, counted in characters); the
   bound applies before stripping, so that it is exactly the OpenAPI `maxLength`, which JSON Schema
   applies to the value as sent (corrected after the PR #26 review, CodeRabbit B23: a reason of 160
   characters plus surrounding spaces was accepted although the schema rejects it). The project and the acting API key come from the
   authenticated request (`ProjectIdentity.apiKeyId`, filled by `ApiKeyAuthService`).
2. **Key scope and fingerprint.** A key is unique per delivery: `uq_delivery_cycle_replay_key
   (project_id, delivery_id, replay_key)` (V14). The request fingerprint is the SHA-256 hex of
   `"replay\n" + projectId + "\n" + deliveryId + "\n" + effectiveReason`, stored in
   `delivery_cycles.replay_fingerprint`. The same key with the same fingerprint is an idempotent
   repeat: `200`, `replayed: false`, and the `cycleNumber` and `replayedAt` the first request
   returned. The same key with a different fingerprint (another reason) is `409`.
3. **One transaction, one lock order.** `DeliveryReplayService` first runs a read-only preflight
   outside the write transaction: the delivery exists in the project (`404`), its endpoint is not
   deleted (`404`) and enabled (`409`), and its signing secret decrypts (`503` when signing is not
   configured, `500` for an undecryptable secret), so the decryption never runs inside a database
   transaction. It then charges the quota (decision 7). `DeliveryStore.replay` then runs inside
   `transactions.execute`: it locks the delivery's `endpoints` row `FOR SHARE` (re-checking deleted
   and disabled, and reading the current URL), then the delivery row `FOR UPDATE`; under that lock it
   looks the key up for this delivery (repeat or conflict, with no write); it refuses a delivery that
   is not `DEAD_LETTERED` and a deadline that would not lie in the future (`409` each; since V15
   every endpoint URL fits `destination_url`, so the R4.3 `409` for a URL of 2,001 to 2,048 bytes is
   gone, ADR-019); it then inserts cycle `n + 1`, moves the
   delivery to `PENDING` (fenced on `status = 'DEAD_LETTERED'` and cycle `n`) and inserts exactly one
   audit row. No `SET CONSTRAINTS` is needed: `fk_delivery_current_cycle` is `INITIALLY DEFERRED`
   and the cycle row is inserted before the delivery points at it. Replay never takes a control row,
   so it never blocks claims of other endpoints; it follows the ADR-017 order (`endpoints` before
   `deliveries`), so an endpoint mutation that locks the `endpoints` row waits for a replay to
   commit, and a replay waits for it and then sees its result.
4. **Residual unique violation.** Concurrent replays of one delivery serialize on its row lock, and
   the key lookup runs after the lock, so the unique index cannot be violated on a normal path. A
   `DataIntegrityViolationException` is nevertheless caught in the service outside
   `transactions.execute`, after the rollback, and resolved with a fresh read: the same fingerprint
   is a repeat, another one a conflict, no cycle rethrows the original exception (a 500).
5. **The new cycle.** Policy version, attempt budget and horizon come from
   `DeliveryPolicyProvider.current()` (ADR-018); `cycle_attempt_count` is 0 and the delivery is due
   at once; the deadline is the database clock plus the horizon, capped at the event's `created_at`
   plus 30 days as fan-out caps cycle 0; `destination_url` is the endpoint's current URL (ADR-019,
   decision 1); `last_error_code` and `terminal_at` are cleared. The lifetime `attempt_count` and
   attempt numbers continue; earlier cycles and attempts are never written.
6. **Audit.** `delivery_replay_audit_events` (V14) holds one append-only row per replay: id,
   project, delivery, `previous_cycle_number`, `new_cycle_number` (`= previous + 1`), the acting API
   key, the request fingerprint, `action = 'REPLAYED'` and `created_at`, which equals the new cycle's
   start. Its foreign keys are composite and tenant-scoped: the delivery (`ON DELETE CASCADE`), the
   cycle it opened (`ON DELETE CASCADE`) and the API key, all of the row's project.
   `uq_replay_audit_cycle (project_id, delivery_id, new_cycle_number)` allows one row per cycle, so
   duplicate audit rows are impossible in the schema itself. The row holds no secret, header,
   payload, raw key or reason; the cycle row holds the key and the reason. The cascade stays (ruling
   X-14): remediation step R5.2's purge must keep deliveries whose audit rows are younger than the
   90-day audit retention.
7. **Quota.** `ReplayAdmissionLimiter` is a fixed window per project in `project_replay_limits`
   (V14, the V7 shape), shared by every instance: `hookrelay.replay.requests` (10) per
   `hookrelay.replay.window-seconds` (60). It counts every request that passed preflight, idempotent
   repeats included, before the replay transaction; requests refused in preflight are not counted.
   It applies in addition to the project request quota. The 11th request answers `429` with
   `Retry-After` and `Cache-Control: no-store`. The statement duplicates `ProjectRateLimiter`'s on
   purpose (remediation step R5.3 owns that class); a shared fixed-window helper is a follow-up.
   Both statements read `clock_timestamp()` once, in a materialized CTE, and take every expiry
   decision and the new window's end from that reading; with one call per comparison a window
   that ended between two calls could reset the count without opening a new window or open a new
   window with the old count (CodeRabbit PR #26 B1; `FixedWindowLimiterClockIntegrationTest`
   scripts the clock to prove it).
8. **Responses.** `202` with `replayed: true` for a new cycle, `200` with `replayed: false` for a
   repeat; the body is `ReplayResponse(deliveryId, cycleNumber, replayed, replayedAt)` with
   `replayedAt` the persisted `delivery_cycles.started_at`. Errors are `Problems.of` documents with
   fixed details: `404` for `DeliveryNotFoundException`; `409` for `InvalidDeliveryStateException`,
   `EndpointDisabledException` and `ReplayKeyConflictException`; `429` for
   `ReplayRateLimitedException`. `409` for a disabled endpoint is a pre-release change from PR #19's
   `400`, which remediation step R7.2 records in its status-code contract tests.

**Alternatives rejected.** Merging PR #19 and fixing forward (D-06). Keeping project-wide keys:
contradicts the per-delivery API and turns ordinary key reuse into errors. Catching the unique
violation inside the transaction (PR #19): PostgreSQL has aborted it, so every further statement
fails. No request body (PR #19's shape): the fingerprint would depend on the delivery alone, so the
conflict branch could not be reached or tested over HTTP. `400` for a disabled endpoint: the request
is valid, the endpoint's state is the obstacle. Replaying to the delivery's previous URL when the
endpoint's URL was too long for `destination_url` (before V15): the customer may have moved away
from that host. Parameterising `ProjectRateLimiter` with a table name: deferred to R5.3.

**Consequences and limits.**

- Eligibility is checked before the key: a repeat sent after the endpoint was disabled or deleted
  gets `409` or `404`, not the earlier result. A repeat sent after the delivery moved on (claimed,
  delivered, dead-lettered again) still returns the earlier cycle with `200`.
- A delivery dead-lettered again after a replay can be replayed again with a new key (cycle
  `n + 2`); a key already used for that delivery keeps returning its own cycle.
- The quota is charged before the transaction decides, so a request answered `409` by the store
  (not dead-lettered, conflict, retention) still counts.
- Within the last day of the 30-day retention window a replayed cycle is shorter than the horizon;
  a cycle shorter than the 60 s deadline margin dead-letters its first retryable failure with
  `RETRY_HORIZON_EXPIRED` (ADR-018).
- The preflight decrypts the signing secret only to prove it decrypts; the worker decrypts the
  then-current secret at send time, so a rotation between replay and send is signed with the new
  secret.
- Out of scope: read APIs for cycles and audit rows and the dead-letter listing (R7.1), batch
  replay, replay of `CANCELLED` deliveries, cancellation on endpoint deletion (R4.4).

**Rollback.** Remove the controller mapping. V14 stays (forward-only); its index and tables are
harmless to an older build, which has no replay operation, and replayed cycles stay valid. Never
recreate the project-wide key index in place.

**Migration locks (V14, corrected after the PR #26 review).** The V14 header understates the locks
its index statements take; the file itself stays unchanged, because applied migrations are
append-only. Measured on PostgreSQL 18.7: on the plain path, and whenever step 2 of the header's
procedure (`DROP INDEX CONCURRENTLY uq_delivery_cycle_replay`) is skipped, the in-migration `DROP
INDEX IF EXISTS` holds ACCESS EXCLUSIVE on `delivery_cycles` until the migration commits, so for
the whole transactional build of `uq_delivery_cycle_replay_key` reads of `delivery_cycles` block as
well as writes (the header says reads continue). With both out-of-band steps done, the remaining
`CREATE UNIQUE INDEX IF NOT EXISTS` is not lock-free either: it still takes a SHARE lock on
`delivery_cycles` until commit, so writes (fan-out inserting cycle 0, terminal transitions) wait
while reads continue. On a populated table step 2 is therefore required, not optional. The
procedure is `docs/runbooks/deploy-rollback-rollforward.md`, section B.

**Verification.** `DeliveryReplayIntegrationTest` (Spring beans on PostgreSQL: the new cycle's
policy, URL, deadline and reason with history untouched; the retention cap and expiry; the URL
limit; repeat versus conflict at service and store level; the same key on two deliveries; eight
concurrent same-key requests giving one cycle, one audit row and one `replayed: true` with no
exception; eight concurrent distinct keys giving one success and seven `409`s; every non-dead-letter
state, deleted and disabled endpoints and another tenant's delivery refused at service and store
level; the lock order, probed from a second session while a concurrent disable holds the endpoint
row and inside an open replay transaction; the claim of a replayed delivery at the new URL; the
audit row's content and composite constraints; the quota and its per-project independence),
`DeliveryReplaySigningUnavailableIntegrationTest`, `DeliveryReplayHttpIntegrationTest` (the real
filter chain on a random port: `202`/`200`, the optional body, every `400`, `401`, `404`, `409`,
`415` and `429` case as `application/problem+json` without class names or SQL),
`SchemaUpgradeIntegrationTest` (V13 with delivery history to V14), `OpenApiContractTest` and
`ApiKeyAuthServiceTest`. Regression evidence for the step: the per-delivery key test failed against
V9's index (`duplicate key value violates unique constraint "uq_delivery_cycle_replay"`), and the
eight-thread test failed against a scratch variant with PR #19's order (6, 8 and 7 audit rows in
three runs); with `uq_replay_audit_cycle` in place that same variant raised six unique violations
that the outside catch resolved to repeats.

**Evidence (cross-check by remediation step R7.4, 2026-12-03).** `DeliveryReplayIntegrationTest`,
`DeliveryReplayHttpIntegrationTest`, `DeliveryReplaySigningUnavailableIntegrationTest`,
`FixedWindowLimiterClockIntegrationTest`, `SchemaUpgradeIntegrationTest` (V14) and the replay
entries of `OpenApiContractTest` exist and run in `./gradlew check`. The Compose end-to-end smoke
replays a dead letter of the packaged image into a second cycle (R7.3).

## ADR-021: Outbox batching and envelope versioning

**Status.** Accepted. Release A (remediation step R5.1a, 2026-12-01) and Release B (remediation
step R5.1b, 2026-12-01), now two steps of one release (Phase 5; section "Release B", decisions 3
and 4). Decision D-10 of the remediation plan; ruling X-16 (two releases, as designed). Audit
findings H-12, L-07, L-08 and the producer part of M-14. Release B switches the producer to the
version 2 envelope and drops `idx_outbox_claimable`; its deployment gate and rollback rules are in
the section "Release B". The addendum "Retention, idempotency window and broker bounds"
(remediation step R5.2) records the PUBLISHED purge of D-10 and the queue bounds.

**Context.** The publisher claimed one row per statement, waited for one confirm per message and
then slept for the 1 s poll interval, so one instance published fewer than 25 messages per second.
The claim (`(PENDING and due) OR (IN_FLIGHT and expired) ORDER BY created_at LIMIT 1`) could not
be served in index order by `idx_outbox_claimable`, so PostgreSQL sorted the whole due set for every
claimed row: at 300,000 due rows a Seq Scan and an external merge sort of 11.7 MB, 43 ms per row
(audit Appendix B); at 50,000 rows a Sort over a Seq Scan of all 50,000 rows (red run of
`OutboxStoreIntegrationTest`). Nack, unroutable return and lease loss all ended as
`publisher_IllegalStateException` with the cause unlogged. The AMQP body had no version, and the
consumer rejects any other shape, so changing the body in a rolling deploy dead-letters messages.
The one-row claim itself had replaced an earlier batch publisher that waited for confirms message by
message, so the last rows of a batch could outlive their lease (code and stack audit of
2026-11-13); this design waits once per batch and validates that the wait ends within the lease.

**Decision.**

1. **Two statements, each one index-ordered scan.** Lease recovery
   (`OutboxStore.recoverExpiredLeases`) returns at most one batch of IN_FLIGHT rows with
   `locked_until <= now()` to PENDING, in `locked_until` order through `idx_outbox_inflight_expiry
   (locked_until) WHERE status = 'IN_FLIGHT'`, with `last_error = 'lease_expired'` and the old
   `available_at`, so the rows are claimable at once. The claim (`OutboxStore.claimBatch`) selects
   due PENDING rows `ORDER BY available_at, created_at LIMIT :batch FOR UPDATE SKIP LOCKED` through
   `idx_outbox_pending_due (available_at, created_at) WHERE status = 'PENDING'` (V17). Ordering by
   `available_at` first serves a retried row at its retry time. Both statements select inside a
   `MATERIALIZED` CTE, so the locking scan runs exactly once before the UPDATE, and the UPDATE finds
   the rows with `id = ANY (ARRAY(SELECT id FROM cte))` through the primary key. A join with the CTE
   would be estimated at 10 % of the table in a generic plan (a `LIMIT` parameter) and hash-joined
   over a sequential scan; the array form keeps the primary-key path in custom and generic plans
   alike. The claim runs in a `REQUIRES_NEW` transaction and commits before any message is sent.
2. **One channel, one deadline per batch.** The batch is sent inside
   `RabbitTemplate.invoke`, which binds one channel for the callback: every row goes out with its
   own `CorrelationData` (id = outbox id), then the publisher waits, still inside the callback, for
   each confirm until one deadline `confirm-timeout-seconds` after the last send. The broker
   confirms asynchronously, usually several messages per `basic.ack`, so a batch costs about one
   confirm round trip instead of one per message. With publisher confirms Spring AMQP 4.1.2 closes
   the dedicated channel physically and asynchronously after the callback (it waits up to the
   connection factory's close timeout for any outstanding confirm); waiting inside the callback
   keeps the channel open for the whole deadline. Channel churn is one channel per batch. Plain
   `RabbitTemplate.send` calls were rejected for this loop: a cached channel with outstanding
   confirms is held out of the cache until its acks arrive, so consecutive sends of one batch would
   spread over several channels and could each wait for a `channel.open` round trip.
3. **Classification and bounded reasons.** Each sent row is classified
   (`OutboxPublisher.classify`): a returned message is `unroutable_return` (it names the cause even
   if a confirm also arrived); no confirm by the deadline is `confirm_timeout`; a nack (or a channel
   closed with confirms outstanding, which Spring reports as a nack) is `negative_confirm`. A send
   that throws is `send_failed`, and the rows after it are not attempted (the broker is unreachable
   or the channel is gone). An exception while obtaining the channel makes the whole batch
   `send_failed`. These codes (`PublishFailure`) are stored in `last_error` (bounded, at most 100
   characters by construction) and are the `reason` tag of `hookrelay.outbox.publish_failures`.
   Each failed row logs one WARN line with the outbox id, the reason, the cause class and the
   broker's diagnostics only: the nack reason, or the reply code, reply text, exchange and routing
   key of a return, or the root cause class and message of a send failure. The message body,
   headers and `ReturnedMessage.toString()` (which contains the body) are never logged. Database
   exceptions are logged by class name only: a PostgreSQL error detail can contain the failing row,
   payload included. The `Confirm` accessors `ack()` and `reason()` are used: `isAck()` and
   `getReason()` are `@Deprecated(forRemoval = true, since = "4.0")` in spring-rabbit 4.1.2
   (verified with `javap -v`).
4. **Fenced batched mark.** `markPublished(ids, owner)` updates `WHERE id = ANY (?) AND status =
   'IN_FLIGHT' AND locked_by = ?` and returns the ids it marked; the fence is the one the per-row
   statement had. A confirmed id missing from the result lost its lease (lease recovery or another
   owner took it); it is logged and counted as `lease_lost`, not released, and will be published
   again. Failed rows are released one by one (`releaseForRetry`, fenced the same way) with the
   existing exponential backoff (1 s doubling to `max-publish-backoff-seconds`, 20 % jitter). If a
   release fails, the remaining rows are left to lease recovery. A release that updates no row lost
   its lease the same way: the row keeps its broker-failure count and is also counted and logged as
   `lease_lost`, and its failure line reports no retry delay (`retry=[none, lease lost]`). If the
   mark itself fails, the rows the broker failed are still released with their backoff and reason,
   then the mark exception ends the poll and the confirmed rows are published again after their
   lease expires (CodeRabbit PR #32 M8, M10).
5. **Poll loop.** A poll recovers expired leases once, then claims and publishes batches while the
   previous batch was full and published at least one row, at most `max-batches-per-poll` (20)
   batches, then samples the backlog when due. A send failure ends the poll after one batch, so an
   unreachable broker costs one connection attempt and one batch of claims per poll; a batch that
   published nothing (every row nacked, returned or timed out) ends it as well instead of cycling
   the backlog through failures. `poll-interval` (1 s) is the pause between polls; one poll drains
   up to 500 rows without pausing. The publisher refuses to run inside a database transaction.
6. **Configuration.** `OutboxProperties` (`hookrelay.outbox.*`, unknown keys rejected) replaces
   the `@Value` parameters and is bound and validated in every context by `OutboxConfiguration`,
   also when the publisher is disabled: `1 <= batch-size <= 500`, `1 <= max-batches-per-poll <=
   100`, `1 <= confirm-timeout-seconds <= 300`, `lease-seconds <= 3600` and `confirm-timeout-seconds
   + 5 < lease-seconds`, so a batch always ends within its lease. The exchange and routing key stay
   `hookrelay.rabbitmq.*` values shared with `RabbitMqConfiguration`.
7. **Meters (provisional names; remediation step R6.1 owns the catalogue).**
   `hookrelay.outbox.backlog{status=PENDING|IN_FLIGHT}` and
   `hookrelay.outbox.oldest_pending_age_seconds` (renamed and redefined by R5.4b, see its
   addendum) are gauges over the last sample (NaN before the
   first). The sample is one statement on the outbox thread at the end of a poll, at most every
   `metrics-sample-interval` (10 s): saturating counts (`LIMIT 100001` through the partial indexes,
   so 100,001 means "more than 100,000") and `clock_timestamp() - min(available_at)` over PENDING
   rows, floored at 0 (the first entry of `idx_outbox_pending_due`). `hookrelay.outbox.published`
   counts marked rows, `hookrelay.outbox.publish_failures{reason}` the five reasons (registered at
   startup), and the timer `hookrelay.outbox.batch` one send, confirm wait and mark. No tag carries
   a tenant, event or outbox id. No fifth scheduled loop is added; the scheduler pool stays at four.
8. **Envelope versioning, consumer first.** `EventNotificationParser` accepts three exact shapes:
   the legacy five-field body (`eventId, projectId, eventType, createdAt, data`, read as version 1),
   the same body with `"schemaVersion": 1`, and the thin version 2 body `{schemaVersion, eventId,
   projectId, outboxId}` whose `outboxId` must equal the AMQP message id (`MALFORMED` otherwise).
   The version is read first: any other integer is rejected as `UNSUPPORTED_SCHEMA_VERSION` whatever
   the body holds, so a future shape is never mistaken for a malformed old one; a non-integer
   version is `MALFORMED`. `EventNotification` carries `schemaVersion`; type and time are present
   exactly for version 1. `EventFanoutService` compares them with the stored event only when
   present; the scoped outbox-row match remains the identity check, and the frozen body is built
   from PostgreSQL in every case. **Rollout rule:** a consumer that understands a new version is
   deployed to every instance before any producer writes it. Release A shipped the tolerant
   consumer with the producer unchanged (legacy body). Release B writes version 2 into
   `outbox_messages.payload` and drops `idx_outbox_claimable`, and may be deployed only after
   Release A runs on every instance (section "Release B").

**Alternatives rejected.** Keeping the OR-ed statement with a pair of indexes: the union must still
be sorted to honour `ORDER BY ... LIMIT`. A larger default batch: deferred to the R5.4 benchmark.
Worker threads or several channels per batch: ordering and fencing complexity without a measured
need. A header-based version: D-10 fixes the body field, which stays self-describing in the DLQ.
Dropping `idx_outbox_claimable` in Release A: a rollback to the previous build would lose its index.
`COALESCE(last_error, 'lease_expired')` on recovery: during IN_FLIGHT `last_error` holds the
previous attempt's reason, so the expiry is recorded unconditionally as the latest failure.

**Consequences and limits.**

- Publication stays at least once. A confirm lost after the broker accepted a message, a mark that
  failed, or a lease recovered under a slow owner publishes a row twice; consumers deduplicate.
- Rows of one batch are sent in due order on one channel; HookRelay still promises no ordering.
- A broker that blocks publishers (resource alarm) can block a send beyond the lease; the owner
  fence keeps the mark correct and the row is published again.
- During an outage every poll claims, fails and releases one batch (at most `batch-size` WARN lines
  per poll), and those rows' `publish_attempts` grow; attempts are not capped.
- The backlog counts saturate at 100,001 and the gauges are at most one sample interval old.

**Rollback and rollout.** "Release A" and "Release B" are the historical names of remediation steps
R5.1a and R5.1b. Both ship inside one release (Phase 5, PR #32), and no Release A artifact was ever
deployed, so neither is a rollout or rollback target of its own (CodeRabbit PR #32 review). The
upgrade paths and the rollback rules of that release are in section "Release B", decisions 3 and
4.

**Verification.** `OutboxStoreIntegrationTest` (PostgreSQL): the claim and recovery plans at
50,000 rows have no Sort or Seq Scan in custom and generic plans (red on the previous statement:
`Sort [outbox_messages.created_at]` over `Seq Scan on outbox_messages (50000.0 rows)`), batch
semantics and due order, four concurrent owners with disjoint and complete batches, future rows,
the fenced mark with a stolen lease, recovery and the backlog gauges with their exact names and
tags. `OutboxIntegrationTest` (PostgreSQL and the RabbitMQ container): 200 rows published in one
poll in eight batches with queue depth 200, `unroutable_return` from a real return,
`negative_confirm` from a real nack (a `reject-publish` queue), `send_failed` with no second batch
within the bound when the broker refuses connections, the WARN lines without payload, and the
renamed store tests. `OutboxPublisherTest` (unit): the confirm deadline, classification, loop stop
rules, lease loss and the transaction guard. `OutboxPropertiesBindingTest`: startup fails for
every invalid value and for `confirm-timeout-seconds + 5 >= lease-seconds`.
`EventNotificationParserTest`, `FanoutIntegrationTest` (a version 2 notification through the
broker), `EventIngestionIntegrationTest` (Release A: no `schemaVersion` in the produced payload;
Release B inverted it) and `SchemaUpgradeIntegrationTest` (V4 to V17: both indexes exist,
`idx_outbox_claimable` retained; Release B checks the V17 state before V18).

### Release B: version 2 producer and index drop (remediation step R5.1b, 2026-12-01)

**Decision.**

1. **Producer.** `EventIngestionService.accept` generates the outbox id before the insert and
   writes `{"schemaVersion": 2, "eventId", "projectId", "outboxId"}` into
   `outbox_messages.payload` in the request transaction. The publisher sends the stored payload
   unchanged with the outbox id as the AMQP message id, so `outboxId` equals the message id the
   parser checks. The event data is stored once, in `events.payload` (the frozen delivery body in
   `event_fanouts` is a separate copy; retention is R5.2); the outbox row and the broker message
   carry identity only, which is the producer part of M-14. Fan-out reads type, time and data from
   PostgreSQL, as it always did (ADR-013).
2. **Index drop.** `V18__drop_outbox_claimable_index.sql` runs `DROP INDEX CONCURRENTLY IF EXISTS
   idx_outbox_claimable`. No statement of Release A or later uses the index: on scratch PostgreSQL
   18.7 with 100,000 rows the plans of the claim, the lease recovery and the backlog sample were
   identical with and without it, and every outbox write had to maintain it. The concurrent form
   takes SHARE UPDATE EXCLUSIVE on `outbox_messages`, waits for the transactions that hold a lock
   on it and blocks no new read or write; only the final catalog change locks the index itself.
   Measured on the same scratch database with an open writer transaction: a new ingestion insert
   completed in 1.8 ms while the concurrent drop waited, whereas a plain `DROP INDEX` queued an
   ACCESS EXCLUSIVE lock and the same insert hit its 2 s statement timeout. Flyway 12.4.0's
   PostgreSQL parser classifies `DROP INDEX CONCURRENTLY` as non-transactional, so this
   single-statement migration runs outside a transaction without the "mixed" setting (V12).
3. **Deployment gate (ruling X-16), as designed for two releases.** The procedure below was written
   for R5.1a and R5.1b as separate releases. They ship in one release, so it applies only with a
   reader-only build that does not exist (the "Reader first" follow-up below); the paths that apply
   to this release follow it, and step 4's checks apply to every upgrade. Release B may be deployed
   only when Release A or later runs
   on every instance, in particular on every instance that consumes
   `hookrelay.events.ingested.v1`. A consumer older than Release A rejects every version 2 message
   as `MALFORMED` to the broker DLQ without requeue, so that event never fans out. Procedure:
   1. Deploy Release A everywhere. Make sure no older image can start again: restart policies,
      scaling and rollback targets must all point at Release A or later.
   2. Confirm that every consumer on `hookrelay.events.ingested.v1` belongs to a Release A instance
      (RabbitMQ management UI or `rabbitmqctl list_consumers`, matched to the running instances)
      and that the DLQ receives no new rejections.
   3. Deploy Release B. Its first instance runs V18.
   4. Verify that rows written after the deploy carry version 2 (`SELECT payload->>'schemaVersion'
      AS version, count(*) FROM outbox_messages WHERE created_at > :deployed_at GROUP BY 1`), that
      `hookrelay.fanout.messages{outcome=rejected}` and the DLQ depth stay flat, and that
      `hookrelay.outbox.backlog` drains.

   Release A and Release B instances could run side by side during such a rollout: both
   publishers send the stored payload unchanged, both consumers accept both shapes, and outbox rows
   or queued messages of either shape drain in any order.

   *Upgrading a running pre-Phase-5 fleet (CodeRabbit PR #32 architecture finding).* Phase 5 (PR
   #32) ships the version 2 reader (R5.1a) and the version 2 writer (R5.1b) in one release, so a
   build of it is a Release B build: it writes version 2 rows as soon as it serves ingestion
   traffic. A running fleet older than R5.1a must therefore **not** be upgraded to it with a mixed
   rolling deployment: an old consumer that receives a version 2 message rejects it as `MALFORMED`
   without requeue, and so does an old instance brought back during a rollback. There is no
   feature flag for the writer. The supported paths are:
   - **Fresh install.** A new deployment has no older instance, row or message.
   - **Stop, then start (the path for an existing fleet).** Stop the fan-out consumer of every
     pre-Phase-5 instance (stop the instances, or set `hookrelay.fanout.enabled=false` and restart
     them) before the first Phase 5 instance serves ingestion traffic, and keep every rollback target
     at this release or later. The Phase 5 consumers accept the version 1 rows and queued messages
     the old producers left behind. Old producers may keep running until they are replaced: their
     version 1 rows are accepted, and only their consumers must be gone.
   - **Reader first (hypothetical, R8.6 follow-up).** Deploy a reader-only build to every instance
     first (steps 1 and 2 above), then this release. That would need a new build that carries
     exactly this release's V1 to V17 bytes:
     commit `e3e593d`, where R5.1a ended, has an earlier V17 (V17 was changed by remediation step
     R5.R and by the PR #32 fixes), so a database it migrated fails this release's Flyway
     validation. No such artifact exists today; building one is an R8.6 follow-up, needed only if a
     zero-downtime upgrade of a live pre-Phase-5 fleet is ever required. No fleet is deployed yet.
   - **Recovery.** If an old consumer rejected version 2 messages anyway, stop it, then return the
     affected rows to the publisher with the README's re-publication procedure: retention rule R1
     keeps every PUBLISHED outbox row whose event has no fan-out, and
     `FanoutStore.findPublishedWithoutSnapshot` lists them per project. The broker DLQ is bounded
     (10,000 messages, oldest dropped first), so the retained outbox rows, not the DLQ, are the
     recovery source.
4. **Rollback (rewritten after the CodeRabbit PR #32 review).**
   - *Supported targets:* this release or a later one. There is no Release A artifact to roll back
     to (decision 3), so no rollback stays inside Phase 5. Prefer fixing forward.
   - *Back to `main` before Phase 5 (`b12a3c3`): unsafe while version 2 rows or messages exist.*
     That build's binary runs on the V17 to V23 schema (its Flyway ignores the applied later
     migrations as future ones, and its claim only loses the `idx_outbox_claimable` plan V18
     dropped), but its consumer accepts only the five-field body: every version 2 row still in the
     outbox or the queue is dead-lettered as `MALFORMED` and its event never fans out.
   - *Emergency-only procedure, when fixing forward is impossible:* stop ingestion, so no new
     version 2 row is written; let the Phase 5 consumers drain the outbox and the queue
     (`hookrelay.outbox.backlog` at zero, queue depth zero, no new DLQ entries); only then switch to
     the old build. Leftovers that an old consumer rejected anyway are recovered after rolling
     forward again, by a Phase 5 consumer, from the retained rows: retention rule R1 keeps every
     PUBLISHED outbox row whose event has no fan-out, `FanoutStore.findPublishedWithoutSnapshot`
     lists them per project, and the README's re-publication procedure returns them to the
     publisher. The broker DLQ is bounded (10,000 messages, oldest dropped first) and is not the
     recovery source. The R8.6 runbook owns the exact procedure.

**Consequences.**

- Broker messages and DLQ entries no longer show the event type or data; an operator resolves them
  from `events` by `projectId` and `eventId`. Payload data no longer passes through the broker.
- An outbox payload is about 180 bytes whatever the event size, and outbox writes maintain one
  index fewer.
- The parser keeps accepting the five-field body (messages written by a pre-Phase-5 producer, for
  example during a stop-then-start upgrade). Removing it needs a later release, once neither the outbox, the queue nor
  the DLQ holds a version 1 message.

**Verification (Release B).** `EventIngestionIntegrationTest`: the stored payload has exactly the
four version 2 fields, `outboxId` is the row id and the event data is not copied.
`FanoutIntegrationTest`: a backlog of 40 rows alternating the legacy and the version 2 body drains
through the real publisher, RabbitMQ and the consumer into 40 fan-outs with no rejection and an
empty DLQ; the tests that tamper with type, time or data build an explicit legacy body, and every
other test consumes the producer's version 2 body, including the publisher-through-broker test.
`SchemaUpgradeIntegrationTest`: V17 to V18 drops only `idx_outbox_claimable` and keeps the backlog;
V4 to V18 has both batch indexes and no claim index; the Release A migration set (V1 to V17)
validates and migrates nothing against a V18 database and reports V18 as `FUTURE_SUCCESS`. The plan
tests in `OutboxStoreIntegrationTest` pass without the dropped index. Run against earlier builds,
the new mixed-backlog and version 2 tests pass on Release A and fail on the build before it (20 of
40 events fanned out, 21 `MALFORMED` rejections).

### Addendum: retention, idempotency window and broker bounds (remediation step R5.2, 2026-12-01)

**Status.** Accepted; the job ships disabled. Decision D-10 (purge PUBLISHED rows), rulings X-14
and X-16; audit findings M-14, M-15 and M-26. Every numeric default below was approved by the
maintainer as proposed on 2026-12-02 (section "Maintainer decisions" of the R5.4b addendum below).
A backup (R8.5) must still exist before the job runs anywhere with customer data, because a deletion
cannot be undone. ADR-013's amendment records what this changes for fan-out.

**Context.** Nothing was ever deleted: PUBLISHED outbox rows, events, fan-out bodies, deliveries,
cycles and attempts grew without bound, so did soft-deleted endpoints (with their signing-secret
ciphertext) and subscriptions; an endpoint could have any number of subscriptions; the classic
queue and its DLQ had no bound, while the default deployment publishes and does not consume. The
Phase 3 plan had decided a 30-day retention without implementing it.

**Decision.**

1. **One job, six rules, in this order** (`RetentionJob`, `RetentionStore`, package
   `com.hookrelay.retention`):

   | Rule | Deletes | Selection (all ages against `statement_timestamp()`) | Index (V19) |
   |---|---|---|---|
   | R1 | PUBLISHED outbox rows | `status = 'PUBLISHED' AND published_at < now - outbox-published-age (24 h) AND EXISTS event_fanouts(project_id, aggregate_id)` | `idx_outbox_published_purge (published_at) WHERE status = 'PUBLISHED'` |
   | R2 | events with replay-audit rows, attempts, cycles, deliveries, fan-out, outbox row | `created_at < now - event-retention (30 d)` and no block reason (below) | `idx_events_created_at (created_at)` |
   | R3 | soft-deleted subscriptions | `deleted_at < now - deleted-row-age (30 d)` | `idx_subscriptions_deleted (deleted_at) WHERE deleted_at IS NOT NULL` |
   | R4 | soft-deleted endpoints with their subscriptions and control row | `deleted_at < now - deleted-row-age` and no delivery and no `endpoint_audit_events` row references the endpoint | `idx_endpoints_deleted (deleted_at) WHERE deleted_at IS NOT NULL` |
   | R5 | `endpoint_audit_events` | `created_at < now - audit-age (90 d)` | none (small table) |
   | R6 | `delivery_replay_audit_events` | `created_at < now - audit-age` | none (small table) |

   An event is kept, and its reason counted, when a delivery is `PENDING`, `RETRY_SCHEDULED` or
   `IN_PROGRESS` (`active_deliveries`); when its outbox row is not PUBLISHED
   (`unpublished_outbox`); when it has an outbox row but no fan-out (`missing_fanout`; an event
   without an outbox row needs no proof); or when one of its deliveries has a replay-audit row
   younger than `audit-age` (`young_replay_audit`). The last rule follows ruling X-14: the audit
   foreign keys cascade from deliveries and cycles, so deleting such a delivery would delete audit
   rows the plan keeps for 90 days. R1's fan-out predicate (ruling X-16) keeps the outbox row that
   the consumer's identity check and `FanoutStore.findPublishedWithoutSnapshot` need until fan-out
   is proven. R4 also respects the deleted-endpoint sweep (ADR-019), which reads `deleted_at` for 7
   days: an endpoint with any delivery is kept, and `deleted-row-age` is at least 7 days.
2. **Bounded, multi-instance batches.** Every batch is its own `REQUIRES_NEW`, READ COMMITTED
   transaction with `SET LOCAL lock_timeout = '2s'` and `statement_timeout = '10s'` (and a 30 s
   transaction timeout as backstop). The selection is `ORDER BY <age column> LIMIT :batch FOR
   UPDATE SKIP LOCKED` through the rule's index, so two instances take disjoint batches and never
   wait for each other's selections. A rule repeats while a batch came back full, or while R2's
   delivery budget (below) left selected events for a later batch (CodeRabbit PR #32 M15), at most
   `max-batches-per-run` (100) batches per rule and run, and stops when the thread is interrupted
   (shutdown). R2 takes at most 50 events per transaction and only as many as keep the batch at
   about `batch-size` deliveries (one event at least; an event has at most 1,000 deliveries).
   Ages are compared with `statement_timestamp()`: like `clock_timestamp()` it is the database
   clock, but it is stable within a statement and so can be an index condition (the rule of the
   R3.3 addendum of ADR-017).
3. **Explicit deletes in foreign-key order; cascades are a backstop.** R2 locks the deliveries of
   the selected events in id order (`FOR UPDATE`, bounded by the lock timeout) before touching their
   attempts and cycles, the canonical order of ADR-017, and re-checks under the lock both their
   status and, in a new statement (so on a snapshot taken after the lock), whether any of them has
   a replay-audit row younger than `audit-age`: an event with either is kept and counted as
   race-blocked. The selection checked young audits on its own, earlier snapshot; a replay that
   committed after it, whose delivery horizon expiry then made terminal again before the lock,
   would otherwise pass the status re-check and lose its audit row with the event (ruling X-14,
   CodeRabbit PR #32 X4). A replay that commits later waits for the delivery lock and then finds the
   delivery gone. The re-check probes each locked delivery through an audit index (plan-tested);
   then it deletes `delivery_replay_audit_events`, `delivery_attempts`, `delivery_cycles`,
   `deliveries` (each restricted to terminal deliveries), `event_fanouts`, the PUBLISHED
   `outbox_messages` row and `events`, all keyed by the selected `(project_id, event_id)` pairs. If
   a delivery were still present, the events delete would fail on its foreign key and the whole
   batch would roll back: the guards can only make a batch fail, never delete part of an event that
   must stay. Concurrent writers cannot reopen such an event: fan-out needs the event row lock the
   batch holds, replay refuses an event past the 30-day retention (ADR-020), and housekeeping,
   cancellation and retargeting touch non-terminal deliveries only. R4 deletes the endpoint's
   subscriptions (soft-deleted or not; an endpoint's deletion does not soft-delete them), its
   control row and the row with its ciphertext. Each table's count goes to
   `hookrelay.retention.deleted{table}`.
4. **Planner fences, measured.** Written as plain `NOT EXISTS`, PostgreSQL 18.7 turned R2's tests
   into anti-joins or hashed subplans that read every active delivery, every unpublished outbox row
   or, with 40,000 replay-audit rows, every delivery (400,000 rows, 60 ms per batch, growing with
   the table): it assumes every old event is probed, not the 50 the `LIMIT` reaches. The tests are
   therefore one `CASE WHEN EXISTS (... OFFSET 0)` expression: `CASE` keeps them out of the join
   tree, `OFFSET 0` keeps them from being hashed, and each is an index probe per candidate. The
   same expression returns the block reason for the blocked sample. R4's two tests use the same
   form. `RetentionPlanIntegrationTest` checks the R1, R2 and R4 plans in custom and generic mode
   against 20,000 old events (5,000 blocked by young audits), a 5,000-row outbox backlog and
   5,000 active deliveries: retention index in order, index probes only, no sequential scan or
   hash over a large table.
5. **Two foreign-key indexes (V19), measured.** Deleting an endpoints row fires the referential
   checks of `deliveries.endpoint_id` (two foreign keys) and the cascade of
   `endpoint_subscriptions.endpoint_id`; no index covered either column for all rows, so each was a
   sequential scan. On scratch PostgreSQL 18.7 with 400,000 deliveries and 55,000 subscriptions,
   deleting 50 unreferenced endpoints took 1,117 to 1,189 ms without indexes and 5.5 to 6.6 ms with
   `idx_deliveries_endpoint` and `idx_subscriptions_endpoint (endpoint_id)`. They also serve R4's
   "no delivery references the endpoint" probe. Every delivery insert maintains one more index;
   the maintainer accepted that cost on 2026-12-02. `idx_deliveries_endpoint` is `(endpoint_id, status)`, not
   `(endpoint_id)` (remediation step R5.R): with `endpoint_id` alone the planner moved endpoint
   reconciliation (`RECONCILE_STALE_DESTINATIONS`, R4.2b) off `idx_deliveries_endpoint_active`
   onto this index, which read every delivery of each changed endpoint and filtered out the
   terminal ones, and `DeliveryHousekeepingPlanIntegrationTest` failed. With `status` as the second
   key column the planner keeps `idx_deliveries_endpoint_active`, and a lookup of an endpoint's
   non-terminal deliveries that does choose this index still reads only those rows through its
   index condition. The foreign-key checks read the first column and cost the same with both
   shapes (440,000 deliveries: 1.47 s without the index, 6.3 to 6.7 ms with either).
6. **Blocked rows are counted, never deleted.** After the rules, two bounded samples look at the
   oldest `batch-size` rows past their age: PUBLISHED outbox rows without a fan-out, and events
   with their block reason. After a complete purge those rows are exactly the ones kept. The
   counts go to `hookrelay.retention.blocked{reason}` once per run, so a persistent blocked row is
   counted every run; R6.3 alerts on any increase and R8.6's runbook resolves it (republish,
   reconcile, or drain the deliveries). A scan that must step over many blocked rows costs one
   index probe per test and row and is bounded by the statement timeout.
7. **Failures.** A rule that fails with a database error (`DataAccessException` or
   `TransactionException`) is logged at WARN with the exception class and SQLSTATE only, never the
   message (a PostgreSQL detail can contain row data), and the remaining rules and the samples
   still run. Nothing else is caught. One INFO line per run lists the counts per table, reason and
   rule and the failed rules; the timer `hookrelay.retention.run` measures the run. Meter names are
   provisional (R6.1 owns the catalogue); every tag value is a closed set registered at startup.
8. **Configuration and defaults.** `RetentionProperties` (`hookrelay.retention.*`, unknown keys
   rejected) is bound and validated in every context by `RetentionConfiguration`, also when the job
   is off; the job bean exists only with `enabled=true` (`RETENTION_ENABLED`, false in
   `application.yml`, true in the local Compose stack). Invariants: `event-retention >= 30 d` (never
   shorter than `DeliveryStore.EVENT_RETENTION`, the cap of every cycle deadline, so no event with
   a deadline still ahead is deleted), `outbox-published-age >= 1 h`, `deleted-row-age >= 7 d`,
   `audit-age > 0`, `1 <= batch-size <= 1000`, `1 <= max-batches-per-run <= 1000`, positive
   `interval`. The SQL cutoffs use whole seconds, rounded up: a fractional age such as `1500ms`
   keeps rows up to a second longer instead of deleting them, or treating an audit as old, before
   the configured age (CodeRabbit PR #32 M14). `spring.task.scheduling.pool.size` is 6 (ADR-017 amendments: 5 for retention, 6 for step A.7's offboarding loop); with the job enabled,
   startup fails when the pool is below the loops the instance runs.
9. **Idempotency window.** Deleting an event frees `uq_events_project_idempotency`. The published
   contract (README, OpenAPI `Idempotency-Key`): an ingestion key is honoured for at least 30 days
   after first acceptance, and becomes reusable only once the retention job has purged the event.
   The job is disabled by default, runs every `interval`, and keeps an event a block reason holds,
   so the event can outlive 30 days; until it is purged the same request still replays the
   original event (or returns `409` for different content). After the purge the same request is a
   new event (`202`, `Idempotent-Replayed: false`). (CodeRabbit PR #32 M4.) Protection beyond the retention period would need a tombstone ledger (not built).
10. **Subscription cap.** `hookrelay.endpoints.max-subscriptions-per-endpoint` (default 100,
    1 to 1000) is checked in `EndpointSubscriptionService.createOrUpdateSubscription` after the
    endpoint row lock (`FOR UPDATE`, `FOR NO KEY UPDATE` since the ADR-019 amendment of
    2026-12-15, which every subscription create and delete of the endpoint takes first) and after the idempotent-existing check; one more active subscription is
    `SubscriptionCapacityException`, a `409` problem whose detail names only the limit.
    Soft-deleted subscriptions do not count.
11. **Broker bounds through policies, not queue arguments.** Queue arguments are immutable: adding
    `x-max-length` to the declared `hookrelay.events.ingested.v1` would fail every existing broker's
    declaration with `PRECONDITION_FAILED`. `config/rabbitmq/definitions.json` holds two policies:
    `hookrelay-events` (`^hookrelay\.events\.ingested\.v1$`, `max-length` 100,000,
    `overflow=reject-publish`) and `hookrelay-dlq` (`^hookrelay\.events\.ingested\.dlq$`,
    `max-length` 10,000, `overflow=drop-head`, `message-ttl` 7 days). With publisher confirms the
    publisher receives `basic.nack` for a rejected publish, records `negative_confirm` and backs off
    (ADR-021 decision 3), so excess load stays in PostgreSQL, durable and visible in
    `hookrelay.outbox.backlog`. There is no TTL on the main queue: expiring an accepted event is
    data loss. The queue stays classic (D-13, one node; a quorum queue needs a new queue name and a
    migration path, a pre-production decision). Delivery of the policies: Docker Compose runs the
    one-shot `rabbitmq-definitions` service (the pinned RabbitMQ image's `rabbitmqadmin definitions
    import` over the management API) and starts the backend only after it succeeded;
    `scripts/verify-compose.py` applies the same policies with `rabbitmqctl set_policy`, asserts
    them with `rabbitmqctl list_policies` and checks that both queues carry them; the beta host
    applies the same file (R8.3); rollback is `rabbitmqctl clear_policy <name>`. Boot-time
    `load_definitions` (the planned `config/rabbitmq/10-load-definitions.conf`) was tried and
    rejected: with definitions configured RabbitMQ 4.4 logs "Will not seed default virtual host
    and user: have definitions to load" and then refuses to boot ("Please create virtual host "/"
    prior to importing definitions"); declaring the vhost would leave `RABBITMQ_DEFAULT_USER`
    uncreated, and the user's password hash cannot be committed.
12. **Publish-only instances are visible.** `PublishOnlyInstanceWarning` logs one WARN at startup
    when `hookrelay.outbox.enabled=true` and `hookrelay.fanout.enabled=false`: unless another
    instance consumes, the queue fills to its bound and accepted events wait in the outbox.
    Refusing such an instance in production is R8.1.

**Alternatives rejected.** Queue arguments (immutable, above). A quorum queue now (new queue and
migration path; no benefit on one node). A TTL on the main queue (data loss). The planning
document's 7-day outbox age instead of D-10's 24 hours: D-10 governs, the age is configurable, and
the fan-out predicate makes 24 hours safe for both consumers of PUBLISHED rows. Cascade-driven
deletion (`DELETE FROM events` alone): forbidden as authorization by the plan, and per-table
counts are needed. An external scheduler (pg_cron, a Kubernetes CronJob): new infrastructure for a
bounded in-process job. Cancelling active deliveries of old events: cycle deadlines are already
capped at 30 days, so an event still active then is an incident (housekeeping is not running), not
work for the purge.

**Consequences and limits.**

- With the job enabled, data past its age is gone for good, including from replay and the API;
  backups must not outlive the published window (R8.5).
- A deployment that publishes without any consumer never proves fan-out: R1 and R2 keep all its
  rows and count them as `missing_fanout`, and the scans step over them (index probes, bounded by
  the statement timeout). The WARN and the blocked counter make this visible.
- A redelivered broker message whose outbox row was purged (more than 24 hours after its fan-out
  committed) is acknowledged as a duplicate: before it rejects for an unknown identity, the
  consumer checks that no outbox row with that ID exists in any project, that the named event has
  a fan-out and that the event is older than the shortest `outbox-published-age` (1 h), so only an
  ID retention can have purged is treated as completed work (ADR-013 R5.2 amendment).
- `fanout_rejections` retention is rule R7 (added by R5.5: rows older than
  `fanout-rejection-age`, 30 days, through `idx_fanout_rejections_time`); metric exposure is R6.1,
  alerts R6.3, the "purge blocked" runbook R8.6.

**Rollback.** Disable with `RETENTION_ENABLED=false` (no redeploy needed where the variable is
mapped). V19 is additive; V20 and V21 drop artifacts no supported build uses. A previous build
(R5.1b) validates against this schema: its Flyway reports V19 to V21 as future migrations
(`SchemaUpgradeIntegrationTest`). Policies are removed with `rabbitmqctl clear_policy`; the
subscription cap is raised with its property.

**Rolling deployment (remediation step R5.R).** V19 builds its six indexes in one transaction and
keeps each table's SHARE lock until it commits, so it follows PR #26's rule that no migration
transaction may hold one table while it waits for another in an order the previous build reverses
(review 2, issue 1). Its statements take the tables in the previous build's write order: `events`
before `outbox_messages` (ingestion inserts the event, then its outbox row) and `endpoints` before
`deliveries` (a URL change or a deletion). With `outbox_messages` first, an ingestion transaction
that had inserted its event deadlocked with V19 (`40P01`, PostgreSQL 18.7);
`SchemaUpgradeIntegrationTest` holds an ingestion and a URL-change transaction open across V19 and
asserts that both sides commit. `CREATE INDEX IF NOT EXISTS` takes the table's SHARE lock even when
the index exists, so after the out-of-band `CREATE INDEX CONCURRENTLY` procedure V19 still waits
briefly for in-flight writes on each table, in that order. The other Phase 5 migrations lock at
most one table that the previous build uses: V17 `outbox_messages`; V18 and V21 run `DROP INDEX
CONCURRENTLY` on `outbox_messages` and `deliveries`; V20 takes `ACCESS EXCLUSIVE` on `projects`
(bounded by its 5 s `lock_timeout`) and on `project_dispatch_controls`, which no build reads or
writes; V22 creates a new table.

**Verification.** `RetentionStoreIntegrationTest` (PostgreSQL): each rule's deletes and the rows it
keeps, the four block reasons and their counters, PENDING and IN_FLIGHT outbox rows never deleted,
the young replay audit kept and later purged, unreferenced endpoints gone with their ciphertext,
2,800 eligible rows with batches of 100 stopping at 5 batches per rule (50 events per event batch),
two jobs racing over 3,400 outbox rows, 400 events and 600 subscriptions with no error and every
row deleted once, and a delivery row held
by another session failing the event rule within its lock timeout (SQLSTATE `55P03` logged) while
the later rules still run. `RetentionPlanIntegrationTest`: the plans above. `RetentionJobTest`
(unit): stop rules, failure isolation, meters, SQLSTATE extraction. `RetentionPropertiesBindingTest`:
every invariant, the packaged defaults (job off, scheduler pool 5 with the five loops listed) and
the scheduler-thread rule. `RetentionHttpIntegrationTest`: a key reused after its event was purged
is a new event over HTTP. `EndpointSubscriptionCapIntegrationTest`: the 409 problem with no row,
one winner among four concurrent creates at 99, soft-deleted subscriptions not counted.
`OutboxIntegrationTest`: without a policy three rows are all accepted (the red form of the test
failed with "expected: 1 but was: 3"); with `max-length` 1 and `reject-publish` applied through
`rabbitmqctl set_policy`, one row is PUBLISHED and two stay PENDING with `negative_confirm`; after
`clear_policy` all three publish. `PublishOnlyInstanceWarningIntegrationTest`: the WARN.
`SchemaUpgradeIntegrationTest`: V4 to V21 has the six indexes, V18 to V21 drops the table and the
index and keeps the queue, and the R5.1b migration set accepts the V21 schema.

### Addendum: adaptive cadence, unpublished age and failure log (remediation step R5.4b, 2026-12-02)

**Status.** Accepted. Findings F1, F4 and F5 of the R5.4 capacity benchmarks
([`docs/capacity/README.md`](capacity/README.md) section 8), implemented regression-first; the
maintainer decisions of 2026-12-02 are recorded at the end of this addendum.

**Context.** F1: decision 5 rested `poll-interval` (1 s) after every poll of at most
`batch-size x max-batches-per-poll` (500) rows, so one instance drained at most about 490 rows per
second (480.9 msg/s measured for 10,000 rows on the commit before this step) although the publisher
reaches about 10,000 per second back to back; steady ingest above that rate grew the backlog without
bound, and a 3-hour outage at 50 events/s took about 21.5 minutes to recover. F4:
`oldest_pending_age_seconds` was `clock_timestamp() - min(available_at)` over PENDING rows, and every
failed publish pushes `available_at` forward by its backoff, so during a broker outage the gauge fell
back to the backoff (120 s after a 180 s outage, 0 when every row waits for its retry). F5: during an
outage every poll released one batch with one WARN line per row (3,800 lines in the 3-minute drill,
about 21 per second).

**Decision.**

1. **Adaptive round (F1).** `OutboxPublisher.scheduledPublish` runs one round: a poll, and then, while
   the previous poll was saturated, the next poll at once instead of after `poll-interval`, at most
   `hookrelay.outbox.max-immediate-polls` (default 4, 0 to 100) times. A poll is saturated when all
   `max-batches-per-poll` batches came back full and every row was confirmed and marked: more due
   rows are then almost certainly waiting. A poll that is not saturated (a short or empty batch, any
   nack, return, confirm timeout, send failure or lost lease), that took `poll-interval` or longer
   (the database or the broker is slow: resting then costs at most half the rate and relieves them),
   that threw, or that was interrupted ends the round, and the scheduler's fixed delay applies. One
   round therefore publishes at most `batch-size x max-batches-per-poll x (1 + max-immediate-polls)`
   rows (2,500) and holds the outbox thread for at most about `1 + max-immediate-polls` polling
   intervals, then rests. An idle, failing or slow publisher polls exactly as before. Every poll is
   unchanged: its own claim transaction, sends and confirm waits outside any transaction, the fenced
   batched mark, the at-least-once rules. `max-immediate-polls: 0` restores the fixed cadence
   (rollback lever). Alternatives rejected: a dynamic `Trigger` (more machinery for the same
   behaviour), polling while saturated without a cap (one instance could hold the broker and the
   database at full duty cycle for the whole backlog), raising `batch-size` alone (the pause still
   dominates whenever a poll is shorter than it).
2. **Age of the oldest unpublished row (F4).** The backlog sample's age is now
   `clock_timestamp() - min(created_at)` over rows that are not PUBLISHED (PENDING and IN_FLIGHT);
   `created_at` never moves. V23 adds `idx_outbox_unpublished_created (created_at) WHERE status <>
   'PUBLISHED'`, whose first entry is that minimum (one index probe whatever the backlog; without it
   the minimum would read the whole unpublished set or the table with its PUBLISHED history). The
   gauge is renamed from `hookrelay.outbox.oldest_pending_age_seconds` to
   `hookrelay.outbox.oldest_unpublished_age_seconds` (maintainer decision of 2026-12-02: its
   meaning changed and nothing consumed it yet), matching `BacklogSample`'s field
   `oldestUnpublishedAgeSeconds`. V23 is a plain transactional `CREATE INDEX IF NOT EXISTS` like
   V17: a `CREATE INDEX CONCURRENTLY` migration deadlocked with Flyway's own open transaction (its
   PostgreSQL advisory lock), reproduced on PostgreSQL 18.7; the V23 header gives the out-of-band
   concurrent procedure for a populated table.
3. **Throttled failure log (F5).** Every row that is not published still increments
   `hookrelay.outbox.publish_failures{reason}`. Its log line is a WARN for the first row of each
   reason in a minute and DEBUG for the others, through `com.hookrelay.common.LogThrottle` (moved
   from the delivery package, where PR #26 introduced it for lease-budget hand-backs). Each line ends
   with `sameReasonNotLoggedAtWarn=<n>`: on a WARN line the exact number of rows of that reason
   logged at DEBUG since the previous WARN line (the throttle counts under one lock, so no row is
   counted twice or lost), 0 on a DEBUG line. A broker outage therefore logs at most one WARN line per
   reason per minute instead of one per row. The ERROR when a release fails and the INFO and WARN
   lines of lease recovery are unchanged.

**Consequences.**

- One instance drains about 2,400 rows per second on the laptop of the capacity document (10,000
  rows in 4.1 s, 100,000 in 52 s on the production cadence; channel churn about 80 to 100 channels
  per second during a drain), and steady ingest up to that rate keeps the backlog bounded. In the
  shortened B5 drill (50 events/s, broker stopped 180 s) the backlog of about 9,000 rows was back
  at its steady state within 10 s of the broker start, against 28 s on the parent commit, which
  bounds the recovery from a 3-hour outage by about 10 minutes (target 20; parent about 23).
- Decision 5's "one poll drains up to 500 rows" and the consequence "during an outage every poll
  claims, fails and releases one batch (at most `batch-size` WARN lines per poll)" are superseded:
  during an outage each poll still claims and releases one batch, but logs at most one WARN line per
  reason per minute.
- The age gauge keeps growing during an outage and is the signal R6.3 alerts on; it is 0 when every
  row is published. In the drill it read 180 s at the end of the 180 s outage, where the
  `available_at` age reached 120 s; the publisher logged 3 WARN lines instead of 4,500.

**Verification.** `OutboxPublisherTest` (unit, controlled clock): three saturated polls run in one
round and a fourth that finds nothing ends it (parent: one poll, red); the round ends at the cap, on a
short batch, on one nacked row and on a poll that took the poll interval; `max-immediate-polls: 0`
polls once; one WARN per reason per minute with the exact held-back count (75 failures: two WARN
lines, the second reporting 49; parent: 25 WARN lines for 25 rows, red), one WARN per reason when two
reasons fail in one batch. `OutboxIntegrationTest` (PostgreSQL and RabbitMQ): one scheduled round
publishes 1,200 rows in 48 batches (parent: 500, red); the shared RabbitMQ container is paused while
25 rows ten minutes old fail with `send_failed` (handshake timeout): the age gauge reads at least 600 s
(parent: 0, red), one WARN line for the 25 rows, every failure counted; after the broker resumes the
rows publish and the age is 0. `OutboxStoreIntegrationTest`: the age is that of the oldest unpublished
row by creation, excluding PUBLISHED rows (parent: 10 s, red), also when every row waits for its retry
(parent: 0, red), and the sample's age is one `Actual Rows: 1` probe of `idx_outbox_unpublished_created`
at 50,000 PENDING and 50,000 PUBLISHED rows in custom and generic plans. `SchemaUpgradeIntegrationTest`:
V22 to V23 with an open ingestion write of the previous build (both commit, index valid and partial).

**Maintainer decisions (2026-12-02), recorded here.**

- Every PROPOSED default and target of Phase 5 is approved as proposed: retention (events,
  deliveries and attempts 30 days; published outbox rows 24 hours; soft-deleted rows 30 days; audits 90
  days; batch 500, interval 10 minutes, at most 100 batches per run and rule, initial delay 2
  minutes), outbox `batch-size` 25, `max-batches-per-poll` 20, `metrics-sample-interval` 10 s, auth
  `last-used-sampling-seconds` 60, fan-out `contention-max-redeliveries` 10,
  `fanout-rejection-age` 30 days, numbers beyond 1,000 digits refused with `400`, the R3.4 connection
  budget (pool 24, Tomcat 48, connection timeout 2,000 ms, web floor 4, worker reserve
  `min(workers, 8)`), the queue and DLQ bounds, and the R5.4 capacity targets, which are measured on the
  reference environment: the GitHub-hosted ubuntu-24.04 runner of the nightly bench job. Laptop results
  stay non-reference. The defaults introduced by R5.4b itself (`max-immediate-polls` 4,
  `min-claim-interval` 25 ms) implement decisions F1 and F2 that the maintainer ordered; their values
  are recorded with their measurements in the capacity document.
- R5.1a: one channel per batch (measured 19.6 channels per second on the old production cadence, about
  80 to 100 during an R5.4b drain, about 380 back to back at batch 25) is accepted; `publish_attempts`
  stays uncapped during long broker outages.
- R5.1b: V18's `DROP INDEX CONCURRENTLY` is accepted, the Release A before Release B deployment gate
  stays procedural (R8.6 runbook), and the version 1 parser is kept until a later release proves that
  the outbox, the queue and the DLQ hold no version 1 message.
- R5.2: the two foreign-key indexes of V19, dropping `project_dispatch_controls` (V20) and
  `idx_deliveries_due_global` (V21) now, the one-shot `rabbitmq-definitions` Compose service, retention
  enabled in local Compose and disabled in tests, and `hookrelay.retention.blocked` as a counter are
  accepted.
- R5.3: the sampling rollback lever (`last-used-sampling-seconds: 1`, or the previous binary) is
  accepted as documented. R5.5: see the approval paragraph of ADR-013's R5.5 amendment.
- Benchmark results are committed as a compact summary per recording under `docs/capacity/results/`;
  the full per-benchmark JSON is the nightly job's 90-day artifact.

**Maintainer decisions on the R5.4b review (2026-12-02), recorded here.**

- B4 one-engine target: stated against the workload's admission ceiling, `>= 90 %` of `projects x
  rate-per-project-per-second` (180 deliveries/s for B4's 10 projects at 20/s); the two-engine target
  is `>= 200` deliveries/s. A target equal to the ceiling cannot be met by any dispatcher, and raising
  the per-project start rate to pass a benchmark would weaken tenant fairness.
- The R5.4b defaults are approved: `hookrelay.outbox.max-immediate-polls` 4 (0 restores the fixed
  cadence), `hookrelay.delivery.dispatcher.min-claim-interval` 25 ms (equal to `polling-interval`
  turns the completion trigger off) and the claim's candidate over-selection of four times the
  fleet's widest claim (64 by default). Fleets of more than four instances claiming at the same
  moment are revisited with the beta topology (ADR-024, remediation step R8.3).
- B5: the 180 s drill and its extrapolation (at most 10 minutes against the 20-minute target) are
  accepted as Phase 5 evidence. The full 3-hour outage drill belongs to the staging game day
  (remediation step R9.2), where bloat, memory and broker overflow at that backlog can be observed.
- R8.6 runbook follow-ups recorded by the PR #32 review fixes: (1) the pre-Phase-5 fleet upgrade
  (stop the old consumers before Phase 5 serves traffic, or a reader-only Release A build with this
  release's V1 to V17 bytes first; section "Release B", step 3); (2) V17, V19 and V23 start with
  `SET LOCAL lock_timeout = '5s'`: a migration that waits longer than that behind a writer fails
  with SQLSTATE `55P03`, rolls back completely (no index, no history row, every lock released) and
  startup stops; the runbook step is to find the blocking transaction (`pg_stat_activity`,
  `pg_blocking_pids`), let it end and retry the deployment. `SchemaUpgradeIntegrationTest` proves
  the timeout, the complete rollback and the retry for all three migrations.
- V23's plain transactional `CREATE INDEX` is accepted: retention keeps `outbox_messages` small, so
  the SHARE lock lasts milliseconds. For a populated table the R8.6 runbook builds the index out of
  band with `CREATE INDEX CONCURRENTLY` and an `indisvalid` check first. R8.6 also evaluates
  `spring.flyway.postgresql.transactional-lock: false` (session-level advisory lock, present in
  Spring Boot 4.1.2), which would let a non-transactional migration build an index concurrently; it
  changes the lock of every migration, so it is a separate decision.
- The age gauge is renamed now to `hookrelay.outbox.oldest_unpublished_age_seconds`: its meaning
  changed in R5.4b and nothing consumed it yet, so renaming later would break R6.3's alerts.
- `.env.example` is corrected in place (the retention ages are approved); append-only applies to
  applied Flyway migrations, not to configuration examples.

**Evidence (cross-check by remediation step R7.4, 2026-12-03).** Batching and envelope:
`OutboxStoreIntegrationTest`, `OutboxPublisherTest`, `OutboxIntegrationTest`,
`OutboxPropertiesBindingTest`, `EventNotificationParserTest`, `FanoutIntegrationTest`,
`EventIngestionIntegrationTest`, `SchemaUpgradeIntegrationTest` (V17, V18). Retention and broker
bounds: `RetentionStoreIntegrationTest`, `RetentionPlanIntegrationTest`, `RetentionJobTest`,
`RetentionPropertiesBindingTest`, `RetentionHttpIntegrationTest`,
`PublishOnlyInstanceWarningIntegrationTest`; `scripts/verify-compose.py` checks the queue policies
of the packaged image. Drain rate: `OutboxDrainBenchmark` in the nightly bench run 46956926980
([`capacity/README.md`](capacity/README.md) section 4.0). All classes exist; the benchmark runs
only in `./gradlew bench`, the others in `./gradlew check`.

### Addendum: rows that never reached the broker are retried at once (staging game day 2, defect R9.2-GD2-DRAIN, 2026-12-15)

**Status.** Proposed with the fix; supersedes the backoff sentence of decision 4 for rows that were
never sent.

**Context.** Game day 2 (2026-12-14, v0.3.2) stopped the broker for 900 s at 20 events/s; the
backlog took 120 s after the broker start to return to its steady level, against a bound of 101.2 s
(criterion C1). Throughput was not the limit (at least 431 rows/s net within 38 s of the start).
During the outage every poll claimed the oldest due rows, failed to obtain a channel and released
each row with the backoff of its `publish_attempts`. Ingest (20/s) was below the 25 rows a failed
poll tries, so the same rows were tried poll after poll and reached the 60 s cap within minutes. The
polls kept failing until the broker accepted connections, so the rows tried in the last minute
before that were due up to 60 s after it, not after the broker start as the capacity formula's 60 s
reserve assumed. R5.4's B5 drill ran at 50 events/s, above the try rate, so most rows were tried
once and the tail never formed.

**Decision.** A row that never reached the broker is released due at once (`available_at = now()`)
instead of after its backoff: every row of a batch for which no channel could be obtained, and the
rows after a send that threw ("not sent after an earlier send failed"). Its failure says nothing
about the row. The backoff stays for every row the broker answered (`negative_confirm`,
`unroutable_return`, `confirm_timeout`) and for the row whose own send threw, whose failure may be
specific to it (a row that fails deterministically keeps backing off instead of heading every
batch). Unchanged: the reason code (`send_failed`), `last_error`, the counter
`hookrelay.outbox.publish_failures{reason}` and the throttled WARN line (its retry field now reads
`retry=[0 s]`), the increment of `publish_attempts` at every claim, at-least-once publication and
the claim order `(available_at, created_at)`: a released row re-enters at the back of the due queue.

**Why this is no hot loop.** A send failure ends the poll after its one batch (decision 5), a poll
that published nothing is not saturated, so it also ends the round (R5.4b decision 1), and the
scheduler's fixed delay (`poll-interval`, 1 s) follows. During an outage the publisher therefore
tries the broker once and claims, releases and logs at most one batch per poll interval, as before.
The upper bound of the database load is unchanged. A small backlog (fewer due rows than a batch) is
now claimed, released and counted at every poll, where before its rows waited out their backoff, so
`hookrelay.outbox.publish_failures{reason=send_failed}` grows faster during such an outage; the
ratio `HookRelayOutboxPublishFailureRatio` evaluates is 1 either way, since nothing is published.

**Consequences.** After an outage the first poll that reaches the broker publishes every due row;
the drain after the broker accepts connections is bounded by throughput alone, no longer by up to
`max-publish-backoff-seconds`. The capacity document's "plus at most 60 s" (section 6) now applies
only to rows the broker answered with a failure and to a row whose own send failed. Broker boot time
and the observation pipeline (sample interval up to 10 s, scrape and query grid 15 s each) still add
to a measured drain; the staging re-run of GD-1 measures the result. `max-publish-backoff-seconds`
keeps its meaning for the rows that still back off and is not lowered (that would also shorten the
backoff of row-specific failures). `publish_attempts` now grows by about one per poll for each row
of a small backlog during an outage (hundreds after a 15-minute outage, where the backoff kept it
small), so a broker answer right after the outage puts such a row straight at the 60 s cap;
`publish_attempts` stays uncapped (R5.1a decision, "Maintainer decisions (2026-12-02)" above). A
broker that hangs while its TCP connection stays open (a frozen process, or a partition without a
reset) is not "unreachable" until the heartbeat closes the connection: until then sends succeed and
their rows end as `confirm_timeout`, which keeps the backoff. That case starts with low attempt
counts, so its tail is short.

**Verification.** `OutboxPublisherTest`: no channel obtainable, every row released with delay 0; a
send that throws mid-batch, the two rows after it released with delay 0 and the row itself with its
60 s backoff; nack, return and no confirm keep 1 s at the first attempt and 60 s at the seventh; an
unreachable broker claims one batch and tries the broker once per scheduled round over three rounds,
every failure counted (red before the fix except the backoff guard). `OutboxIntegrationTest`
(PostgreSQL and RabbitMQ): with the shared broker paused, ten rows at the backoff cap and five new
rows before each of the second and third polls, every row is tried at every poll and none is held
back after the third, and the first poll after the broker accepts connections again publishes all 20
(the recorded red run had 15 rows due up to 60 s ahead after the third poll); a scheduled round
against a refused address tries one batch of 25, due again at once, and leaves the other 35
unclaimed; the refused-address and paused-broker tests now expect `send_failed` rows due at once.

## ADR-022: Observability stack — metrics catalogue, bounded tags and a private management port

**Status:** accepted (remediation step R6.1, 2026-12-02). Addresses the metrics part of audit
finding M-01 and gives visibility to L-07 and M-18; decision D-11 of the remediation plan; number
pre-assigned by ruling X-15. Health groups and structured logging are R6.2; dashboards, alert
rules and runbooks are R6.3.

**Context.** Before this step the application had one counter of its own, no scrape path, and no
backlog, age, delivery outcome, retry, dead-letter, lease, worker-saturation or rate-limit metric.
Remediation steps R1.5 and R5.1 to R5.5 then added meters with provisional names. Operators need
one catalogue whose names stay stable once alerts depend on them, and whose series cannot grow
with tenants.

**Decision.**

1. **Private management listener.** Actuator serves `health`, `prometheus` and `info` on
   `management.server.port` 9090, bound to 127.0.0.1 by default and to 0.0.0.0 in the container;
   the public listener serves no Actuator path (ADR-011 and ADR-016 amendments). The port is never
   published; its access control is the network (R8.3).
2. **One catalogue.** `docs/observability.md` lists every `hookrelay.*` meter with its type, tags,
   emission site and use; `com.hookrelay.common.metrics.HookRelayMeters` holds the same names as
   constants (`METER_NAMES`). Names have the form `hookrelay.<area>.<thing>`; counters name what
   they count and timers what they time, without units; a gauge of a time declares base unit
   seconds or ends in `_seconds`. A new meter is added to both in the same change, with a test.
3. **Bounded tags by construction.** Tag keys: `outcome`, `status_class`, `error_code`, `reason`,
   `loop`, `status`, `operation`, `table`, plus the common `application`. Every value is an enum
   constant, a fixed code or a `HookRelayMeters` normaliser result (`statusClass`: `1xx` to `5xx`
   or `none`; `errorCode`: a vocabulary code, `other` or `none`). Never an identifier, URL, host,
   key, exception message or customer string. The error-code vocabulary is ruling X-04's union
   plus PR #26's `LEASE_BUDGET_EXHAUSTED` (27 codes), pinned by `HookRelayMetersTest` against the
   code constants and the transport's classification. `MetricsConfiguration` adds Micrometer
   `maximumAllowableTags` backstops (64 `error_code`, 32 `reason`, 8 `status_class` values) per
   catalogue meter name, because one such filter keeps one set of observed values and the
   catalogue's `reason` vocabularies together exceed 32.
4. **Emission rules.** Meters are updated in memory after the store call returns and outside its
   transaction: ingestion outcomes after the transaction completes (`TransactionSynchronization`),
   fan-out recipients after the commit, the worker's attempt counter and timer in a `finally`
   after the finish transaction (also when finishing failed), housekeeping dead letters and
   cancellations from the typed per-batch result `DeliveryStore.HousekeepingBatch` after each
   batch committed. No lease or fencing path runs a meter update that can throw, and no gauge runs
   SQL when scraped. An endpoint deletion's own cancellations (inside the request transaction) are
   not counted in `hookrelay.delivery.terminal`; the deleted-endpoint sweep's are.
5. **Queue gauges from a sampler.** `DeliveryQueueMetricsSampler` (dispatcher enabled and
   `hookrelay.metrics.sampler.enabled`) owns one daemon thread, `metrics-sampler`, so the
   scheduler pool of the loops is untouched, and runs one parameterless statement every
   `hookrelay.metrics.sampler.interval` (30 s, 1 s to 10 min) in a read-only transaction with
   `SET LOCAL statement_timeout = '2s'`. Counts saturate at 100,001 (`LIMIT`); ages use the
   database's `statement_timestamp()` (stable within the statement, so the due predicate stays an
   index condition, unlike `clock_timestamp()`). `due` and its age probe `idx_deliveries_endpoint_due`
   once per enabled, undeleted endpoint, the claim's access path; a disabled endpoint's queued rows
   count in `queued` only. Dead letters are read through the new partial index
   `idx_deliveries_dead_lettered` (V24): the count reads only dead letters, the oldest is the
   index's first entry. A failed sample is counted (`hookrelay.metrics.sampler.failures`), logged
   with class names only, and leaves the gauges at their last values;
   `hookrelay.metrics.sampler.last_success` shows their age. The sampler's connection is not a
   reservation of the connection budget (`ConnectionBudgetValidator`, remediation step R3.4,
   `docs/PHASE_3_DELIVERY_ENGINE.md` section 8): it holds one for at most two
   seconds per interval, and a pool timeout only fails that sample.
6. **Broker connectivity.** `BrokerConnectionMetrics`, a `ConnectionListener` on the
   `CachingConnectionFactory`, keeps `hookrelay.broker.connected` at 1 while the shared connection
   is open. With `rabbitmq.connections` and the outbox gauges it replaces the RabbitMQ health
   indicator for alerting (R6.2 removes the indicator from readiness).
7. **Runtime binders.** The delivery worker pool is bound with `ExecutorServiceMetrics` as a
   `MeterBinder` bean (`name=delivery-worker`); `ExecutorServiceMetrics.monitor` was rejected
   because it wraps the executor and would change the bean the dispatcher injects. The webhook
   client's connection pool gauges keep the names of Micrometer's
   `PoolingHttpClientConnectionManagerMetricsBinder` (`httpcomponents.httpclient.pool.*`,
   `httpclient=webhook`) but are registered by `SsrfSafeWebhookTransport` itself, because
   Micrometer 1.17 deprecated its Apache HttpClient 5 instrumentation. Tomcat meters need
   `server.tomcat.mbeanregistry.enabled: true`; HikariCP, JVM, process, Logback, RabbitMQ client
   and `http.server.requests` meters are Spring Boot's.
8. **No renames, no duplicate facts.** Meters that earlier steps already emit keep their names
   where they carry the planned fact (the reconciliation table in `docs/observability.md`):
   `hookrelay.outbox.published` and `hookrelay.outbox.publish_failures{reason}` are the planned
   `hookrelay.outbox.publish{outcome}`; `hookrelay.fanout.rejections{reason}` carries the reason
   the plan put on `hookrelay.fanout.messages`, which therefore gets no `reason` tag; the outbox
   age gauge stays `hookrelay.outbox.oldest_unpublished_age_seconds` (maintainer decision of
   2026-12-02). Additions to the plan: `hookrelay.auth.requests{outcome=unavailable}` (the 503 of
   database unavailability at admission) and `hookrelay.delivery.fenced{operation=release_preflight}`.
   The retention job is not a `hookrelay.scheduler.loop` member: its `hookrelay.retention.run`
   timer already measures each run.
9. **No tracing platform** (decision D-11). Prometheus pull from the private port is the only
   export.

**Consequences.**

- Contract change: the former health-probe exemption of the public listener is gone (ADR-016
  amendment). Probes, Compose verification and the Postman collections use the management port.
- Cost: one bounded statement per interval per dispatching instance; the values are fleet-wide,
  so dashboards aggregate them with `max`. V24 adds one index entry per dead letter.
- The due probe reads the `endpoints` rows of enabled, undeleted endpoints on every sample, as the
  claim does; with the endpoint cap of 1,000 per project this stays a small read.
- Histograms are enabled for `hookrelay.delivery.attempt.duration` (with SLO buckets 250 ms, 1 s,
  3 s, 5 s and 10 s) and `http.server.requests` only.

**Alternatives rejected.** Same-port exposure behind API keys (tenant credentials are not operator
credentials); Spring Security on the management port (deferred by D-07); OTLP push or an
OpenTelemetry collector (D-11); gauges that run SQL on scrape (database load would follow the
number of scrapers, and scrape latency would include query time); per-tenant or per-endpoint tags
(unbounded and a cross-tenant side channel); no dead-letter index (a perpetual scan of the
delivery history every 30 s).

**Rollback.** `management.endpoints.web.exposure.include=health` and
`management.prometheus.metrics.export.enabled=false` stop the exposure; `hookrelay.metrics.sampler.enabled=false`
stops the sampler. V24 is forward-only and harmless to an older build, which only maintains the
index on writes. Like V17, V19 and V23 it starts with `SET LOCAL lock_timeout = '5s'` (PR #32 X5):
behind a writer of `deliveries` that holds its lock longer, it fails with SQLSTATE `55P03`, rolls
back completely and stops startup instead of queueing every later writer of `deliveries` behind its
SHARE request; the deployment is retried once that transaction has ended
(`SchemaUpgradeIntegrationTest`).

**Verification.** `ManagementExposureIntegrationTest` (both listeners and the cardinality gate over
the application's registry), the e2e scrape in `EndToEndDeliveryIntegrationTest`,
`DeliveryQueueStatisticsIntegrationTest` (counts, saturation, statement timeout and the plan gate),
`DeliveryQueueMetricsSamplerIntegrationTest`, the emission-site tests in
`DeliveryWorkerIntegrationTest`, `FanoutIntegrationTest`, `OutboxIntegrationTest` and
`DeliveryDispatcherTest`, `HookRelayMetersTest`, `MetricsConfigurationTest`,
`SchemaUpgradeIntegrationTest` (V24 against an open previous-build write) and
`scripts/verify-compose.py` against the built image.

### Amendment: health semantics, structured logs and correlation identifiers (remediation step R6.2, 2026-12-02)

Addresses audit finding M-02 and the logs part of M-01 (decision D-11, ruling X-17).

**Health semantics.** Readiness is the group `readinessState,db` and liveness the group
`livenessState,ping` (`management.endpoint.health.group.*`, with
`validate-group-membership: true`, so a misspelt indicator fails startup). The RabbitMQ health
indicator is disabled (`management.health.rabbit.enabled: false`), so neither probe nor the
aggregate `/actuator/health` depends on the broker: before this step a broker outage turned the
aggregate `DOWN` (503) while the API still accepted events into the outbox, and readiness did not
consult the database at all. `readinessState` stays in readiness so that a graceful shutdown
(`server.shutdown: graceful`) answers 503 `OUT_OF_SERVICE` while in-flight work drains; liveness
never checks a dependency, so a dependency outage never restarts containers. Broker visibility is
`hookrelay.broker.connected`, `rabbitmq_connections` and the outbox gauges (decision 6 above). The
probes stay on the management port only (`probes.add-additional-paths: false`). A database that
accepts TCP but never answers can hold a readiness probe until the probe consumer's timeout, so
every consumer sets one and counts it as a failure.

**Structured logs.** The console uses Spring Boot's built-in ECS format
(`logging.structured.format.console: ${LOGGING_STRUCTURED_FORMAT_CONSOLE:ecs}`, with
`service.name`, `service.environment` from `HOOKRELAY_ENVIRONMENT` and `service.node.name` from
`HOSTNAME`, stack traces cut at 8,192 characters with the root cause last); no dependency and no
`logback-spring.xml`. The `local` profile sets the format empty for human-readable lines and shows
the MDC and key-value pairs through `logging.pattern.correlation`. That property is used purely as
a pattern slot for `%mdc` and `%kvp` under the `local` profile; it carries no trace or span
identifiers and enables no tracing. Logstash/GELF encoders, a JSON encoder dependency and
Micrometer Tracing correlation were rejected (no tracing platform, D-11).

**Correlation identifiers.** `RequestIdFilter` (order `HIGHEST_PRECEDENCE + 5`, before the
admission filters of ADR-016) accepts a client `X-Request-Id` matching `[A-Za-z0-9._:-]{1,64}`,
otherwise generates a UUID, puts it in the MDC as `requestId` and echoes it on every response,
including the 401, 413 and 429 problems. `ApiKeyAuthenticationFilter` adds `projectId` after
authentication and removes it with the tenant context. `LogContext` (`common.logging`) is the
scope type of the other keys: `DeliveryDispatcher` wraps each worker task in `projectId`,
`deliveryId`, `eventId` and `endpointId` and ends it with an unconditional `MDC.clear()` (the
worker pool's threads are pooled); `DeliveryWorker` adds `attempt` and `cycle` once the attempt
started; `FanoutConsumer` sets `outboxId`, `projectId` and `eventId` after parsing and clears the
MDC after each message; `OutboxPublisher` sets `outboxId` on each failure line; each scheduler loop
and the sampler set `loop`. A `TaskDecorator` was rejected: the worker pool is a plain
`ThreadPoolExecutor`, and an explicit wrapper that sets and clears per task is simpler and tested.
Only identifiers, integers, enum names and fixed loop names go into the MDC; destination URLs,
bodies, headers, API keys, secrets and exception messages that can embed them are never logged.
The new lines (`Event accepted`, `Delivery attempt finished`, the fencing and SSRF WARNs, the
housekeeping batch INFO) and the field list are in `docs/observability.md` ("Logs").

**Rollback.** Configuration only for health and format: reverting the `management.endpoint.health`
and `management.health.rabbit` keys restores the previous probes, and
`LOGGING_STRUCTURED_FORMAT_CONSOLE=` (empty) switches to plain text without a rebuild. The MDC code
is additive.

**Verification.** `HealthGroupsIntegrationTest` (RabbitMQ unreachable; PostgreSQL frozen with a
Docker pause; `REFUSING_TRAFFIC`), `RequestIdFilterIntegrationTest`, `RequestIdFilterTest`,
`StructuredLoggingIntegrationTest`, `DeliveryWorkerIntegrationTest` (MDC on the worker thread and
empty afterwards, the fencing WARN), `FanoutIntegrationTest` (the listener's MDC, cleared after
each message), `OutboxPublisherTest`, `SsrfSafeWebhookTransportTest`, `LogContextTest`, and
`scripts/verify-compose.py` (the `X-Request-Id` of the 202, the readiness components on 9090 and
plain-text lines under the local profile).

### Amendment: readiness asks PostgreSQL, not the pool (staging game day 3, defect R9.2-GD3-GD1-POOL, 2026-12-27)

*Status: Accepted (maintainer, 2026-12-27).* The group stays `readinessState,db` (D-11, X-17); what `db` checks
changes.

**Context.** Spring Boot's `db` indicator borrows a pooled connection. With all connections in use
for longer than `connection-timeout` (2 s) it reports `DOWN` although PostgreSQL answers. Caddy
routes only to a ready upstream and probes every 5 s (ADR-024), so one such probe makes the edge
answer 503 to every request of every tenant until the next probe succeeds. In game day 3's GD-3, 115
requests were answered 503. Four of them took 2 s, the pool's timeout, and the backend logged exactly
four. The other 111 came back in 1 to 10 ms, within 4 s, and the backend logged none of them: the edge
sent them. The failed probe itself was not recorded: the host's own samples, about 6 s apart, read
readiness 200 just before and just after those answers.

**Decision.** `config.DatabaseHealthIndicator` (bean `dbHealthIndicator`, which replaces Boot's)
opens one session per probe with the pool's URL, credentials and driver properties, and closes it.
A completed login is the check: the server has started a session and is ready for a query. The login
takes at most 2 s in total, below Caddy's 3 s probe timeout (timeouts in the JDBC URL would override
that, because pgjdbc lets the URL win). `db` is `DOWN` when PostgreSQL is stopped, starting,
unreachable or silent, or refuses the login, and no longer when this instance is busy. Then the
requests that find no connection get the backend's 503 and the others are served.

One refusal is `UP`: SQLSTATE `53300`, no free connection slot (`max_connections`, or the limit of
the role or the database). PostgreSQL answered, and the pool's connections keep working, so a probe
that needs a new slot must not take the instance out of rotation. Its detail is fixed text, because
the server's message can name the role. A password changed while the pool is still connected
(`28P01`) is `DOWN`, although the pool works until it has to replace a connection: the configured
credentials are wrong.

**Consequences.** One short session per probe outside the pool (`application_name`
`hookrelay-health`), counted against `max_connections` but not in the pool budget. A probe no longer
adds to the pool's waiters or timeouts. A pool that stays exhausted, for example by a connection
leak, no longer takes the instance out of rotation: `HookRelayDbPoolPending` and
`HookRelayDbPoolTimeouts` report it. With several instances, a load balancer does not move traffic
away from one whose pool is exhausted. A frozen database is reported after about 2 s instead of 14.

**Rejected.** Treating a pool timeout as `UP`: a frozen database exhausts the pool too. Several
failed probes before the edge gives up (`health_fails: 2`): two failures 5 s apart do not cover a
shortage of 6 s like game day 3's, and Caddy would keep routing to a stopping backend for one more
interval while its listener closes. Routing without the readiness check:
rejected in ADR-024 already. A second pool for the probe: a permanent connection and a second
configuration, to save one session every few seconds.

**Verification.** `HealthGroupsIntegrationTest`: readiness 200 with every pooled connection borrowed
(503 before), 503 with PostgreSQL frozen. `DatabaseHealthIndicatorIntegrationTest`: `UP` when the
role's connection limit is reached (`DOWN` before the exception for `53300`), `DOWN` after a password
change, each while the pool's own session works. `DatabaseHealthIndicatorTest`: `DOWN` for a refused
connection and for a server that never answers, without starting the pool.

### Amendment: dashboards, alert rules, the Compose observability profile and runbooks (remediation step R6.3, 2026-12-02)

Addresses the operational part of audit finding M-01 and the missing runbooks of audit section H
(decision D-11, ruling X-17).

**Decision.** An opt-in Compose profile `observability` runs Prometheus v3.16.0, Alertmanager
v0.35.1 and Grafana 13.3.2, each pinned by tag and digest, on the existing `hookrelay` network:
Prometheus scrapes `backend:9090` and `rabbitmq:15692`, and its ports (9091 for Prometheus, 9093,
3000) are published on loopback only, so the management port stays private. Alert rules live in
Git (`deploy/alerts/hookrelay.rules.yml`, 28 rules, each with a `severity` label and a
`runbook_url` annotation) and are unit-tested with `promtool test rules`; provisioning and the
three dashboards (`deploy/observability/`) carry no template variable bound to tenant data and
aggregate fleet-wide sampled gauges with `max`. Alertmanager ships with one placeholder receiver
and no inhibition, so R8.6 changes only `deploy/observability/alertmanager.yml` to add routing.
`docs/runbooks/README.md` declares the canonical set of 23 runbooks, the seven-section schema
(Trigger, Severity, Diagnosis, Actions, Verification, Rollback, Escalation) and the
alert-to-runbook mapping; R6.3 adds 20 stubs to the existing deployment runbook, R8.6 completes
them and R8.4 adds two. `scripts/verify-observability.py` runs the profile from the resolved
`docker-compose.yml` against the built image in CI and evaluates every rule, panel expression and
runbook PromQL line; `scripts/test_verify_observability.py` cross-checks rules, runbooks,
dashboards and configuration without Docker.

**Alternatives rejected.** A separate Compose file for the stack (it would duplicate the network
and drift from the backend definition); Grafana-managed alerting (state in Grafana's database,
not reviewable or testable in Git); receivers and routes in this step (deployment decisions of
R8.6); dashboards without a query check (a panel whose PromQL fails silently is worse than none);
`latest` tags (AGENTS.md 13).

**Consequences.** Alert expressions depend on the catalogue names: a rename of a catalogue meter
must update `deploy/alerts/`, the dashboards and the runbooks in the same change, and the smoke
fails when a rule reads a metric that is not emitted. Thresholds are beta defaults
(`docs/observability.md`, "Alerts and thresholds"). The three images are operator tooling, not
shipped artefacts, and are not scanned by `scripts/scan-containers.sh`; R8.2 decided that R8.3
scans them once they are deployed on a host ([release-process.md](release-process.md#scan-scope)).

**Rollback.** Leave out `--profile observability`; the application is unaffected and the three
volumes hold no product data.

### Amendment: network boundary of the management port, and probes on upgrade and rollback (CodeRabbit PR #34 review, 2026-12-03)

**Network boundary.** Decision 1 makes the network the only access control of port 9090. Without
any credential the port serves detailed health (database, disk space with its free and total
bytes, SSL), every meter of the instance (fleet-wide counts, queue depths and ages, outcome and
error-code rates, JVM, pool and HTTP route metrics) and the build version. Decision 3 keeps tenant
identifiers, URLs, payloads and secrets out of every series, and the listener runs no API
controller, so this is an operational disclosure boundary, not a tenant-data or API bypass: any
peer that can reach the port can read the whole fleet's telemetry. Before Phase 6 the public
listener exposed only the health status without details. Every deployment therefore keeps 9090 on
a private network: it is never published (`ports:`, a load-balancer listener, a port forward), and
a firewall or security group admits only the probe and scrape sources. In the checked-in Compose
topology every container on the `hookrelay` network can reach `backend:9090`; that network holds
only HookRelay's own services. R8.3 adds the network policy of shared hosts.

**Upgrade and rollback of probes.** A build of Phase 6 or later answers 401 for every
`/actuator/...` path on 8080, so a liveness or readiness probe left on 8080 fails after the
upgrade and can take a healthy instance out of rotation or restart it. Each instance's probe
configuration changes together with its image: on upgrade to port 9090
(`/actuator/health/liveness`, `/actuator/health/readiness`; the new scrape is
`/actuator/prometheus` there), on rollback to a build before Phase 6 back to 8080, where that build
serves the unauthenticated probes `/actuator/health/liveness` and `/actuator/health/readiness` and
nothing listens on 9090. That build has no Prometheus endpoint, so the scrape fails
(`HookRelayTargetDown`) until the instance runs a Phase 6 build again. The checked-in topology defines no backend probe, and its scraper
already targets `backend:9090`; `scripts/verify-compose.py` and the Postman collections use the
management port.

**Evidence (cross-check by remediation step R7.4, 2026-12-03).** Metrics and the management port:
`HookRelayMetersTest`, `MetricsConfigurationTest`, `ManagementExposureIntegrationTest`,
`DeliveryQueueMetricsSamplerIntegrationTest`, `DeliveryQueueStatisticsIntegrationTest`. Health and
logs (R6.2): `HealthGroupsIntegrationTest`, `StructuredLoggingIntegrationTest`,
`RequestIdFilterTest`, `RequestIdFilterIntegrationTest`, `LogContextTest`. Dashboards, rules and the
profile (R6.3): `scripts/verify-observability.py` with `scripts/test_verify_observability.py`, and
the CI steps "Validate alert rules, Prometheus and Alertmanager configuration" and "Verify the
observability profile against the packaged application" (green in Verify run 47075057747 on
`main` @ `588a8e6`). All classes exist and run in `./gradlew check`.

## ADR-023: Delivery read API — keyset pages, bound opaque cursors, tenant-scoped reads

**Status.** Accepted (remediation step R7.1, 2026-12-03). Decision D-12 of the remediation plan
(read APIs with keyset pagination; dead letters as a status filter), ruling X-18
(`destinationUrl` on deliveries, the third index, `GET /v1/events/{eventId}/deliveries`); number
pre-assigned by ruling X-15. Audit finding M-29, section C row "Delivery history / attempts / DLQ
APIs" and section J item 13.

**Context.** Phases 3 to 6 built delivery, retry, dead-lettering and replay, but a customer could
not read any of it: there was no route for deliveries, attempts, cycles or events, so a `deliveryId`
could only be learned from the `webhook-id` header of a request that had reached the receiver, and
the replay of a dead letter (ADR-020) was unusable for exactly the deliveries that never arrived.
The Compose smoke (R7.3) also needs an HTTP way to observe outcomes instead of `psql`.

**Decision.**

1. **Resources.** All `GET`, all behind `X-Api-Key`:

   | Route | Query parameters | Order |
   |---|---|---|
   | `/v1/deliveries` | `status`, `endpointId`, `eventId`, `createdAfter` (inclusive), `createdBefore` (exclusive), `limit` (1 to 100, default 20), `cursor` | `created_at DESC, id DESC` |
   | `/v1/deliveries/{deliveryId}` | none | |
   | `/v1/deliveries/{deliveryId}/attempts` | `limit` (default 50), `cursor` | `attempt_number` across all cycles |
   | `/v1/deliveries/{deliveryId}/cycles` | `limit` (default 50), `cursor` | `cycle_number` |
   | `/v1/events/{eventId}` | none | |
   | `/v1/events/{eventId}/deliveries` | `status`, `limit`, `cursor` | as `/v1/deliveries` |

   Dead letters are `status=DEAD_LETTERED`; there is no separate resource. `DeliveryController`
   (thin), `DeliveryQueryService` and `DeliveryFilter` (validation, cursors, 404 decisions),
   `DeliveryQueryRepository` (read-only SQL), `EventQueryService` and `EventController.getEvent`.
2. **Tenant isolation.** The project comes from `TenantContext` only. Every statement of
   `DeliveryQueryRepository` and `EventQueryService` starts with `WHERE project_id = ?` and binds
   the authenticated project first; no row is fetched by id and authorized afterwards. A delivery
   or event of another project is `404` with the same fixed detail as an unknown id (`Delivery not
   found`, `Event not found`), and attempts and cycles of such a delivery are `404`, never an
   empty list; a list filtered by another project's `endpointId` or `eventId` is an empty page.
   Every request value is validated before the first statement, so a `400` reveals nothing about
   what exists. The repository opens no transaction and takes no lock, so the public API never
   enters the lock order of `DeliveryStore` (ADR-017). The existence check (`eventExists`,
   `exists`) and the page read are two statements with two snapshots, so a retention commit
   between them could turn the `404` into an empty page; `DeliveryQueryService` therefore
   confirms every empty page of `/v1/events/{eventId}/deliveries`, `.../attempts` and
   `.../cycles` with a second existence check and answers `404` when the parent is gone. A page
   with rows needs no second check: the foreign keys from deliveries to events and from attempts
   and cycles to deliveries mean the parent existed in that statement's snapshot. The re-check
   opens no transaction either (CodeRabbit PR #35, M7).
3. **Keyset pages.** A delivery page continues after a position with `(created_at, id) < (?, ?)`
   and fetches `limit + 1` rows; the extra row only decides whether `nextCursor` is set. No list
   returns a total (a `COUNT` over 30 days of tenant history per request buys nothing a cursor
   does not). A row's position never changes, so one traversal returns each row at most once;
   pages are not a snapshot, so a row that enters a status filter behind the position, a newer
   delivery, or a delivery whose fan-out committed after the traversal passed its `created_at`
   (the column defaults to `now()`, the start of the inserting transaction) is not seen by that
   traversal. `createdAfter` filters on `created_at`, which never changes, so `createdAfter` finds
   only deliveries created at or after that bound: a short overlap does not guarantee discovery of
   every late fan-out commit because a transaction that started before `createdAfter` (within
   `EventFanoutService`'s 10 s transaction timeout) commits after the previous read, and an older
   delivery that changed status after that read, for example one that became `DEAD_LETTERED`, is
   outside the window too. No read path guarantees seeing every status change or discovering every
   late fan-out commit: polling can miss intermediate transitions between reads, and a full re-read
   from the first page (for example `status=DEAD_LETTERED` without `createdAfter`, or an unfiltered
   scan; with the retention job enabled, events become eligible for deletion after 30 days and can
   remain readable longer when blocking conditions such as unpublished outbox rows, missing fan-out
   or active deliveries keep them retained) or
   `GET /v1/events/{eventId}/deliveries` is still a traversal with the same limit for concurrent
   commits whose `created_at` precedes the scan cursor. Reading a known delivery with
   `GET /v1/deliveries/{deliveryId}` returns its current status, without discovering unknown
   deliveries. The API has no change feed and no `updatedAfter` filter.
   `GET /v1/events/{eventId}/deliveries` is the delivery list with the event as its filter: with
   the same `status` and no other filter, it and `GET /v1/deliveries?eventId=` build the same
   cursor scope (item 4), so their cursors are interchangeable (`DeliveryApiHttpIntegrationTest`
   continues one route's page on the other).
4. **Cursors: opaque, bound, strict, not signed.** A cursor is the base64url text (no padding) of
   `<epochSecond>.<nanos, 9 digits>|<uuid>|<binding>` for deliveries or `<number>|<binding>` for
   attempts and cycles. The binding is the first 16 hexadecimal digits of the SHA-256 of the
   scope: the kind of list, the authenticated project and every filter value (for attempts and
   cycles, the delivery). Decoding accepts only the exact text `KeysetCursor` writes for the
   expected scope (character set, length at most 128, pattern, binding, and a canonical
   re-encoding, which also rejects leading zeros and altered base64 padding bits); anything else
   is `400 Invalid cursor` (`InvalidCursorException`, an `InvalidRequestException`). The binding
   is a consistency check, not a secret: a client can build a cursor for its own scope, which only
   selects its own rows, because tenancy is the SQL predicate, not the cursor.
   `DeliveryQueryRepositoryIntegrationTest` applies another project's position directly to the
   repository and gets only the caller's rows.
5. **Responses.** `DeliveryResponse` has `id, projectId, eventId, endpointId, destinationUrl,
   status, attemptCount, cycleNumber, cycleAttemptCount, maxAttempts, policyVersion,
   cycleStartedAt, cycleDeadline, nextAttemptAt, lastErrorCode, terminalAt, createdAt, updatedAt`.
   `destinationUrl` is the URL the current cycle targets (ruling X-18; ADR-019 retargets it,
   ADR-020 snapshots the endpoint's URL on replay); the `Delivery` Javadoc now forbids only the
   lease fields. `DeliveryAttemptResponse` omits the lease token and the error category (no
   response body is ever stored, V10). `DeliveryCycleResponse` omits the replay key, its
   fingerprint, the acting API key and the reason. `EventResponse` (`id, projectId, eventType,
   idempotencyKey, data, createdAt`) is the only response with event data: `payload::text` read
   back with the application's mapper, exactly as `FanoutBodyCodec` builds the delivered `data`.
   Every delivery and event read response (the `200` of all six routes) is sent with
   `Cache-Control: no-store`, and so is every endpoint and subscription response that carries
   data (`GET /v1/endpoints`, `GET`, `PATCH` and `rotate-secret` of one endpoint, its creation,
   the subscription list and both `PUT` outcomes): each belongs to the project of the
   `X-Api-Key` while its URL does not (the list URLs are the same for every project), and
   RFC 9111 lets a shared cache reuse a response to a request without `Authorization`
   (CodeRabbit PR #35). Error responses keep their own headers. Absent values are omitted
   (`non_null`), so they are optional, not nullable, in `docs/openapi.yaml`.
6. **Validation.** `status` is one `DeliveryStatus` name, case-sensitive; `createdAfter` and
   `createdBefore` are ISO-8601 instants between the years 1 and 9999 (`Instant.parse`, so no
   epoch numbers), and `createdAfter` must be earlier; `limit` is 1 to 100
   (`DeliveryQueryService.MAX_LIMIT`, pinned against the contract); UUIDs are converted by Spring
   MVC (`400` naming the parameter). Every detail is a fixed sentence that does not echo the value.
7. **Indexes (V25).** `idx_deliveries_project_created (project_id, created_at DESC, id DESC)` for
   unfiltered and time-filtered pages, `idx_deliveries_endpoint_history (project_id, endpoint_id,
   created_at DESC, id DESC)` for an endpoint's pages, and `idx_deliveries_event (project_id,
   event_id, created_at DESC, id DESC)` for an event's pages; a status page already reads
   `idx_deliveries_history` (V11) in order. Each matches its page's order, so the cursor's row
   comparison is an index condition and a page reads `limit + 1` entries. The event index carries
   `created_at, id` although the plan proposed `(project_id, event_id)`: with the narrow index,
   PostgreSQL 18.7 planned an older event's custom-plan page as a walk of
   `idx_deliveries_project_created` that read and discarded every newer delivery of the project
   (7,500 in the plan gate; the cost grows with the event's age). The migration follows the V17 to V24 rules: one table, `SET LOCAL lock_timeout =
   '5s'`, plain transactional build with `IF NOT EXISTS`, and the out-of-band `CREATE INDEX
   CONCURRENTLY` procedure for a populated table in its header. `IF NOT EXISTS` compares only the
   name: after an interrupted concurrent build, an INVALID index of that name makes V25 record
   success without a usable index. The validity check of that procedure is therefore a gate, not
   advice: run V25 only when this query returns exactly the three names (otherwise drop the
   INVALID index with `DROP INDEX CONCURRENTLY` and build it again):

   ```sql
   SELECT c.relname FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid JOIN pg_class t ON t.oid = i.indrelid JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = current_schema() AND t.relname = 'deliveries' AND c.relname IN ('idx_deliveries_endpoint_history', 'idx_deliveries_event', 'idx_deliveries_project_created') AND i.indisvalid AND i.indisready;
   ```

   A failure inside V25's own transactional build rolls back and leaves no index. Collecting the
   gate in the deployment runbook is pending step R8.6 (rule 5 of ADR-027).
8. **Metrics.** No new `hookrelay.*` meter: the six routes are measured by `http.server.requests`
   under their templated `uri` values (`docs/observability.md`).
9. **Retention.** History lives as long as its event: when the retention job runs (disabled by
   default, ADR-021 retention addendum), it deletes an event with its deliveries, attempts and
   cycles after `event-retention` (30 days by default), and every route above then answers `404`.
   Deliveries of a deleted endpoint stay readable (ADR-019 keeps their history); replay refuses
   them (ADR-020).

**Alternatives rejected.** Offset pagination like `/v1/endpoints` (O(offset), and rows inserted
between pages shift it, D-12). A `/v1/dead-letters` resource (a second contract for the same
rows, D-12). Omitting `destinationUrl` (a customer correlating with what its receiver saw needs the
URL the cycle targeted, X-18). Totals (O(n) per request). Read queries in `DeliveryStore` (its lock
order and fencing change with the engine; a read-only repository isolates the public API and
shares only the row mappers, moved to `DeliveryRowMappers`). Spring Data (AGENTS.md section 2).
HMAC-signed cursors (a cursor carries no authority, so a key and its rotation would protect
nothing). Unbound position-only cursors as the plan first specified (a cursor reused with other
filters or by another project would silently return a page that belongs to no traversal; binding
turns that misuse into a `400`). The narrow `(project_id, event_id)` event index (measured planner
trap, decision 7).

**Consequences and limits.**

- A generic plan sees one estimated delivery per event and may read an event's page through V1's
  unique `(event_id, endpoint_id)` index and sort it; the sort takes in at most that event's
  deliveries (1,000 at most, the fan-out cap), which the plan gate asserts. Custom plans read the
  page from `idx_deliveries_event` in order.
- Plans depend on statistics, which autovacuum's `ANALYZE` keeps current. The plan gates run on
  15,000 deliveries with `enable_seqscan = off`, for custom and generic plans as
  `DeliveryClaimPlanIntegrationTest` does.
- Write cost: three more index entries per delivery insert and per non-HOT update (most updates
  are non-HOT already, because `idx_deliveries_history` indexes `status`). Not measured in this
  step; the R5.4 fan-out and dispatch benchmarks should be re-run (recorded as a follow-up).
- Not exposed: a per-attempt URL history (attempts record no URL), receiver response bodies (never
  stored), replay audit rows and replay reasons, an event collection listing, and fan-out
  rejections (`fanout_rejections` holds unverified ids for `UNKNOWN_IDENTITY`, so a tenant view
  needs its own design).
- Reads count against the project request quota (ADR-016); there is no separate read quota.
- Other readers of the new indexes: the retention job's per-event probe (rule R2's young-replay
  audit re-check) and its "no delivery references this endpoint" probe (rule R4) bind `project_id`
  as well, so PostgreSQL now answers them from `idx_deliveries_event` and
  `idx_deliveries_endpoint_history` with index-only scans instead of V1's `(event_id,
  endpoint_id)` and V19's `idx_deliveries_endpoint`. The plan shape is unchanged (one probe per
  row, nothing read whole). `RetentionPlanIntegrationTest` pinned the old index names; its two
  assertions now accept either index and require every `deliveries` node to be an index probe on
  the per-row equality, and the adapted gate passes on V24 and on V25.
  Because R7.1 changed a pre-existing test, the change needed the maintainer's sign-off: the
  maintainer approved the adaptation on 2026-12-03 (`assertNoWholeTableWork` is unchanged).

**Rollback.** Remove the controller mappings. V25 stays (forward-only); an older build only
maintains the three indexes on writes. Should they ever have to go, add a migration with `DROP
INDEX CONCURRENTLY IF EXISTS` for each; never edit V25.

**Verification.** `DeliveryQueryRepositoryIntegrationTest` (PostgreSQL: 300 rows paged by 20 in
exact `ORDER BY created_at DESC, id DESC` order; 50 rows sharing one `created_at`; every filter,
`createdAfter` inclusive and `createdBefore` exclusive; another project's position and cursor;
13 malformed or foreign cursors; attempts across two cycles; another project's delivery is not
found; EXPLAIN gates for the endpoint, unfiltered, status and event pages, the attempt and cycle
pages and the by-id lookups, with and without a cursor, custom and generic plans),
`DeliveryApiHttpIntegrationTest` (the real filter chain on a
random port: all six routes, dead-letter filter, paging, no excluded field or value in any
body, `destinationUrl` equal to the endpoint URL, canonical event data, `Cache-Control:
no-store` on every route, `404` for another project's ids on every route, cursor reuse across projects, filters
and resources refused with `400`, every `400` and `401` case), `KeysetCursorTest`,
`DeliveryFilterTest`, `DeliveryQueryServiceTest`, `ApiExceptionHandlerTest`, `OpenApiContractTest`
(the new controller and seven schemas, enum lists against `DeliveryStatus` and `AttemptOutcome`,
`limit.maximum` against `DeliveryQueryService.MAX_LIMIT`, statuses per operation, no excluded
property), `SchemaUpgradeIntegrationTest` (the V25 indexes on a fresh database, V24 to V25
behind an open previous-build write, and V25 behind a write held beyond its lock timeout) and
`RetentionPlanIntegrationTest` (the retention probes, see Consequences). Regression evidence for
the step: before the controller existed, 39 of the 45 HTTP tests failed with `404 The requested
resource does not exist` (the six `401` cases passed: the admission filter answers before
routing); on V24, the eight endpoint and unfiltered plan gates and the two custom-plan event gates
failed with a `Sort` over a bitmap heap scan; with the narrow event index the two custom-plan event
gates failed with 7,500 rows read and discarded from `idx_deliveries_project_created`.

**Evidence (cross-check by remediation step R7.4, 2026-12-03).** `DeliveryQueryRepositoryIntegrationTest`,
`DeliveryApiHttpIntegrationTest`, `DeliveryQueryServiceTest`, `KeysetCursorTest`,
`DeliveryFilterTest`, `DeliveryClaimPlanIntegrationTest` (EXPLAIN gates of the read statements),
`RetentionPlanIntegrationTest`, `SchemaUpgradeIntegrationTest` (V25) and the read-API entries of
`OpenApiContractTest` exist and run in `./gradlew check` on `remediation/phase7`; they have not yet
run in GitHub Actions, because the branch is not pushed. The Compose end-to-end smoke and both
Postman collections read deliveries, attempts, cycles and events through this API (R7.3).

**Amendment (step A.3 of [AUTH_PLAN.md](AUTH_PLAN.md), 2026-12-05).** `KeysetCursor` and
`InvalidCursorException` moved, unchanged in behaviour, from `delivery.application` to the
feature-neutral `com.hookrelay.common.pagination`, so the console's member list and organization
audit log reuse the same strict, scope-bound cursors; the time-and-ID position record is now
`KeysetCursor.TimeIdPosition` (formerly `DeliveryPosition`) and its decoder `decodeTimeId`. Cursor
texts, bindings and the `400 Invalid cursor` answer are unchanged, so cursors issued before the move
stay valid.

## ADR-024: Beta deployment topology — hardened single-host Compose, Kubernetes deferred

**Status.** Accepted (plan decision D-13, rulings X-07, X-19 and X-20). Implemented by remediation
step R8.3 (2026-12-04) in `deploy/`; recorded first by R7.4 as pending, completed here in place.
Number pre-assigned by ruling X-15.

**Context.** The private beta needs a deployment unit. `docker-compose.yml` is local only: it
publishes every port on loopback, uses development credentials and the `local` profile. The audit
(sections F and H) lists the missing deployment controls: TLS termination, private networks, an
egress policy that blocks private and metadata destinations from the application, edge rate
limiting and a private management listener. Port 9090 has no authentication of its own, so its
network boundary is a hard prerequisite of any shared deployment (ruling X-07, ADR-022).

**Decision.**

1. *One hardened host with Docker Compose* (`deploy/compose.prod.yml`, procedure in
   `deploy/README.md`): Caddy, the backend, PostgreSQL and RabbitMQ. The beta host is one Ubuntu
   24.04 VM (Azure, maintainer decision 2026-12-03; the provider-specific setup is step R8.3a, the
   deployment unit stays provider-neutral). No Kubernetes, Helm or infrastructure-as-code tool.
2. *Networks with fixed addressing.* `ingress` (bridge, Caddy only, the only published ports
   80/tcp, 443/tcp, 443/udp, on IPv4 only), `edge` (internal: Caddy to the API on 8080 and the
   readiness probe on 9090, see Deviations), `data` (internal: PostgreSQL, RabbitMQ, backend),
   `egress` (bridge, IPv6 off, backend only: outbound webhooks) and `backup` (bridge, IPv6 off,
   PostgreSQL only: outbound Azure Blob Storage backups over TCP 443). Fixed subnets, addresses and bridge
   names let the host policy key on them. The management port, the database and the broker are
   never published.
3. *Host nftables policy* (`deploy/egress/hookrelay-egress.nft`, loaded by a systemd unit before the
   network and before Docker; a Docker drop-in refuses to start Docker without it). From the egress
   bridge only TCP 443 to public addresses leaves; from the backup bridge only PostgreSQL may open
   TCP 443 to public addresses (or `HOOKRELAY_BACKUP_EGRESS_V4` when pinned), with new inbound
   connections to `hr-backup` dropped; special-purpose IPv4 ranges (including
   169.254.169.254), the Azure platform address and all IPv6 are dropped and counted. On `data` the
   backend may open PostgreSQL and AMQP only; on `edge` Caddy may open the backend's 8080 and 9090,
   and since step A.1 Caddy, the backend and the frontend may open Keycloak's 8080 (ADR-028); Caddy's
   own egress is TCP 80/443 to public addresses; host input admits SSH from an operator allowlist
   and 80/443 after the edge admission (item 8). SSRF is thereby enforced at two independent
   layers (ADR-026's connection-time checks and the host), guarantee G13, for every destination
   but one: the backend-to-Keycloak edge rule (below). Docker's embedded
   resolver queries the host's resolvers from the host's namespace, so no DNS is forwarded from the
   containers (verified with Docker Engine 29.10.1); a Docker `dns` override must be named in the
   loader configuration.

   *G13 and the backend-to-Keycloak edge rule (step A.1; PR #48 review).* `from_edge` lets the
   backend open `172.30.0.30:8080` for the console's JWKS fetch and the Admin REST API of account
   deletion. The backend is also the process that sends webhooks, so for this one flow the host
   cannot tell a console call from a delivery: only ADR-026's connection-time check stands between a
   customer's endpoint URL and Keycloak's whole port 8080 (`/realms/master` and the Admin REST API
   included). The check refuses it on two independent counts, verified in the code on 2026-12-07:
   `PublicInternetAddressPolicy` rejects every site-local IPv4 address, and `172.30.0.0/24` lies in
   `172.16.0.0/12` (`DefaultSsrfUrlValidatorTest` pins the range's ends `172.16.0.1` and
   `172.31.255.255`; `PublicInternetAddressPolicyTest` pins `172.16.0.1`); and it permits port 443
   only, while Keycloak listens on 8080. `SsrfSafeWebhookTransport` validates every DNS answer
   before it connects to the pinned address, so a public name that resolves to an edge address,
   or the alias `keycloak-edge`, is refused the same way. A webhook request is a POST of the event's
   JSON with HookRelay's signature headers and carries no Keycloak credential. Accepted as the
   beta's residual risk; a separate network for the console's Keycloak traffic is the alternative
   if the backend's roles are ever split.

   The backend addresses Keycloak as `keycloak-edge`, a network alias that exists on `edge` only.
   For a container on `edge` and `data`, Docker's embedded DNS answers the service name `keycloak`
   with Keycloak's `data` address `172.29.0.12` (observed with Docker Engine 29.9.3 on every query
   and after a recreate), and `from_data` lets the backend open only PostgreSQL and AMQP there, so
   calls by service name would time out on the host. `scripts/verify-compose-prod.py` requires the
   alias and the backend URLs; its live smoke resolves both configured host names inside the backend
   to `172.30.0.30` alone, and `deploy/egress/verify-egress.sh` probes them by name with the policy
   loaded.
4. *Least-privilege containers.* Every service: read-only root filesystem, no Linux capability,
   `no-new-privileges`, memory and process limits, bounded `json-file` logs, a non-root user (Caddy
   binds 80/443 through `net.ipv4.ip_unprivileged_port_start`; PostgreSQL and RabbitMQ start as their
   images' users, so their entrypoints need no capability). Backend `stop_grace_period` 30 s.
5. *Least-privilege credentials* (AGENTS.md section 13). The application connects to PostgreSQL as
   a non-superuser that owns its database and runs the migrations
   (`deploy/postgres/initdb/10-application-role.sh`); the superuser is for operators. RabbitMQ seeds
   only the application user, without a management tag and with permissions on `^hookrelay\.`;
   operators use `rabbitmqctl` in the container. A separate migration role is deferred (it needs
   Flyway credentials and grants, a later step).
6. *Secrets as files* (ruling X-19): Compose file secrets bound by the `prod` profile's configuration
   tree (`/run/secrets/<property name>`), from a root-owned 0700 directory with 0444 files (Compose
   ignores `uid`, `gid` and `mode` of file secrets, and the readers are different non-root users).
   Sourcing and rotation are ADR-025 (step R8.4: `deploy/bin/render-secrets.sh`, the key-ring
   directory `hookrelay.signing.decryption-keys/`, and the rotation and compromise runbooks).
7. *Caddy at the edge* (2.11.9, digest-pinned): ACME certificate, HSTS, `nosniff`, `no-referrer`,
   no `Server`/`Via`, 1 MB body cap (above the application's 270,336-byte cap, so its 413 stays
   authoritative), slow-client timeouts and a 16 KB header cap (ADR-011), 404 for `/actuator/*`,
   `X-Forwarded-For/-Proto/-Host` replaced and every other forwarded header removed (the `prod`
   profile trusts them), routing only to a ready instance, an access log without credentials, and no
   admin API. The CI smoke uses the same site snippet with Caddy's internal CA. The access logs do
   not cover Caddy's error entry of a failed proxy request (logger `http.log.error.logN`), which the
   default logger of the global `log` option writes with the full request URI and headers whenever
   an upstream such as Keycloak is down (PR #53 review, DEPLOY 1): that logger of both Caddyfiles
   deletes the credential, cookie and `Referer` headers and replaces `edge-log`'s query values and
   the sign-in flow's (`state`, `nonce`, `client_data`, `session_state`, `iss`). Rule `caddy-edge`
   of `scripts/verify-compose-prod.py` requires them, and `live-error-log-redaction` asserts it
   with Keycloak stopped.
8. *Edge per-IP rate limiting* (decision D-07): a WAF/CDN in front of the host is the default
   (ruling X-19), the Caddy rate-limit module with an admission record the alternative. The
   provider is an open maintainer decision; the beta takes no customer traffic before it is made.
   With the default, `HOOKRELAY_EDGE_SOURCES_V4` names the provider's IPv4 ranges and only they may
   open a connection to Caddy, on every path into it: the chain `edge_admission` is jumped to from
   the forward chain (IPv4 clients that Docker's DNAT sends to Caddy) and from the input chain
   (clients that Docker's host listener `docker-proxy` relays), and admits no IPv6 client. Caddy's
   ports are also published on IPv4 only (`host_ip: 0.0.0.0`), so Docker opens no `[::]` listener.
   `deploy/egress/verify-egress.sh` proves the admission with a client outside the ranges.
9. *Staging receiver* (ruling X-20): `deploy/staging-receiver/`, a separate Compose project on its
   own host running `scripts/smoke-receiver.py` behind Caddy with a Let's Encrypt certificate for
   `receiver.staging.<domain>`. It is the standing public-DNS destination of the game day; the
   application reaches it through its unchanged SSRF and TLS rules and the JDK default trust store.
10. *Verification.* `scripts/verify-compose-prod.py` checks the policy statically (14 rules) and
    runs the topology live in CI (12 assertions); CI parses the host policy with `nft -c`;
    `deploy/egress/verify-egress.sh` proves the host policy on the host at provisioning and in R9.2;
    `scripts/scan-deploy-images.sh` scans every deployed third-party image with the backend's Trivy
    threshold, with the reviewed exceptions of `deploy/trivyignore.yaml` only (below). `deploy.sh`
    deploys only what it checked: a strict environment-file format, a scrubbed environment for
    Compose and a comparison of Compose's interpolation environment with the checked values.

**Deviations from the plan (for maintainer sign-off).**

- *Caddy's readiness probe reaches the management port over `edge`.* The plan has `edge` carry
  Caddy to `backend:8080` only, and its criterion 6 reads "liveness 200 only inside the
  container". Caddy routes only to a ready instance and stops routing when a graceful shutdown
  turns readiness to 503 (D-11), and the health endpoints exist only on port 9090 (ADR-022), so
  Caddy (172.30.0.10) may also open 172.30.0.20:9090. What holds: 9090 has no host binding (live
  smoke `live-liveness-unpublished`), the public listener answers 404 for `/actuator` and
  `/actuator/*`, Caddy proxies requests to 8080 only, and on `edge` the host policy drops every
  other source to 9090 and 8080 (`verify-egress.sh` probes from 172.30.0.99). Accepted risk: a
  compromised Caddy could read health, Prometheus metrics and info, which hold no secret and only
  bounded labels; it can already call the API. If this is not approved, Caddy drops `health_uri`
  and `health_port` for passive health checks on 8080, and loses draining on readiness.
- *Edge admission on both paths into Caddy, not on host input only.* The plan says the host input
  chain accepts 443 only from the edge provider's ranges. IPv4 clients of a published port reach
  Caddy through Docker's DNAT and the forward chain, never the input chain, while `docker-proxy`
  relays others through the input chain. The first R8.3 version filtered the forward path only, and
  the review reproduced an IPv6 client reaching the API through Docker's `[::]` listener; the
  admission chain now guards both paths and Caddy publishes on IPv4 only (item 8).

**Open maintainer decision: image scan exceptions (proposed 2026-12-04).** The latest digests of
Caddy, PostgreSQL and the receiver's Python carry HIGH and CRITICAL findings that no upstream image
fixes yet: Alpine 3.24.4's BusyBox and OpenSSL, Caddy's go-jose v3 and golang.org/x/net, PostgreSQL's
libxml2 and the Go 1.24.6 runtime of its entrypoint helper gosu, and pip's vendored packages
(RabbitMQ has none). `deploy/trivyignore.yaml` proposes one exception per advisory, scoped to the
exact package version (and binary) of the pinned digests, with the reason it is not reachable here
and an expiry; `docs/dependency-review.md` holds the record. Only the deploy-image scans load it;
the application image is never scanned with exceptions. If an exception is rejected, the fallback
is derivative images with the Alpine fixes applied and gosu removed, built, scanned and pinned by
the release workflow (they would not fix Caddy's Go dependencies).

**Alternatives rejected.**

- *Kubernetes now*: operational cost and attack surface far above a one-host beta for one operator
  (D-13); nothing in the application model blocks a later move.
- *nginx or Traefik instead of Caddy*: D-13 fixes Caddy (automatic ACME, small configuration); its
  only gap, built-in rate limiting, is closed at the edge provider or by the module.
- *Egress control in the application only*: one validator bug would expose the metadata service;
  the host policy does not depend on the JVM.
- *Secrets in environment variables*: visible in `docker inspect` and process listings; files plus
  the configuration tree need no code.
- *The iptables `DOCKER-USER` chain*: equivalent; nftables matches Ubuntu 24.04's backend and keeps
  the whole policy in one atomic file.
- *Running the official entrypoints as root with capabilities added back* (the original R8.3 draft
  for PostgreSQL and Caddy): starting as the images' own users needs no capability at all.

**Consequences.**

- One host is a single point of failure; backups and restore (step R8.5) and the runbooks (step
  R8.6) carry the recovery.
- IPv6-only webhook destinations are unreachable in the beta and fail as connection errors; the
  policy must be extended before IPv6 is enabled on the egress network.
- The API is reachable over IPv4 only in the beta: Caddy publishes on `0.0.0.0` and the public name
  has no AAAA record. Serving IPv6 later needs an IPv6 publish address and edge-admission ranges
  for IPv6 together.
- PostgreSQL and RabbitMQ traffic is plaintext on the internal network (accepted risk,
  `docs/configuration.md`); paid production uses managed services with `verify-full` and AMQPS.
- A new service on `data` or `edge` (observability, the R8.5 backup sidecar) needs its own rule in
  the host policy; the default is deny.
- Fixed subnets and bridge names mean the smoke and the real stack cannot run on the same host.
- Until upstream rebuilds them, the deployed third-party images run with known, excepted findings;
  every digest update must prune the exceptions it makes obsolete, and an expired exception fails
  the scan again.

**Revisit triggers and migration path.** Move to managed Kubernetes when a second application
instance is needed for capacity (a second engine adds dispatch capacity: 327.6 deliveries/s for two
against 195.9/s for one on the nightly reference runner, with fair claiming from R3.2 and R5.4b),
when an availability or SLA commitment needs more than one host, or when a managed cluster
with network policies is available at acceptable cost. The path: the digest-pinned OCI image and its
probes on 9090 carry over unchanged; configuration-tree secrets become Kubernetes Secrets (or a CSI
secret store) mounted at `/run/secrets`; the nftables rules become NetworkPolicies plus an egress
gateway or firewall for the metadata and private ranges; Caddy becomes an ingress controller with
cert-manager; PostgreSQL and RabbitMQ move to managed services. KMS envelope encryption of the
signing master key is deferred with ADR-025.

**Evidence.** `scripts/verify-compose-prod.py` (static and `--live`) with
`scripts/test_verify_compose_prod.py`; the CI steps "Check the beta deployment topology statically",
"Parse the host egress policy with nftables", "Verify the beta deployment topology live" and "Scan the
third-party images of the beta deployment" (since 2026-12-16 the static checks run once, as the first
part of the live step of `image-topology`). Locally on 2026-12-04: the static and live checks passed,
`nft -c` parsed the policy with Ubuntu 24.04's nftables 1.0.9, and `verify-egress.sh` met every
expectation with the policy loaded in Docker Engine 29.10.1 running in Docker (the full topology
running, edge admission on and off). On the same host, attached to a dual-stack network with the
production port publishing, a client outside `HOOKRELAY_EDGE_SOURCES_V4` got no answer on 80 or 443
over IPv4 or IPv6, an admitted IPv4 client got the API's 401, and without admission an IPv6 client
was refused (no listener). Before the fix the same IPv6 client got the API's 401. In the same
host, `deploy.sh --check` refused every environment file that Compose reads differently from the
checked values (and, with the format check disabled, the comparison with Compose's interpolation
environment refused each of them on its own). The deploy-image scans (Trivy 0.76.2, database of
2026-12-03, fetched on the host and checked against its OCI digest) reported the findings above and
pass with the proposed exceptions. Not yet run: `verify-egress.sh` on the beta host and the staging
receiver with public DNS (both mandatory before the first beta deployment and in R9.2).

**Amendment (remediation step R8.3a, 2026-12-04): the host on Azure, set up without an
infrastructure-as-code tool.** Maintainer decisions of 2026-12-03; procedure in
[`deploy/azure/README.md`](../deploy/azure/README.md).

- *Provider and shape.* Microsoft Azure, an Azure for Students subscription. One Ubuntu 24.04 LTS VM
  per environment, each in its own resource group: `staging` for the R9.2 game day (ruling X-20: a
  separate staging VM) and `beta`, plus a small VM for the staging webhook receiver. Decision D-13 is
  unchanged: the hardened Compose unit of `deploy/` with Caddy TLS and the host nftables policy;
  PostgreSQL and RabbitMQ run as its containers, with their volumes on a managed data disk.
  Kubernetes, Helm, managed databases and brokers, and KMS stay deferred (ADR-025).
- *No infrastructure-as-code tool.* No Terraform, OpenTofu, Bicep or ARM template: an ordered
  checklist whose every portal step has the equivalent Azure CLI command and a check, and one
  cloud-init file (`deploy/azure/cloud-init.yaml`). For about a dozen resources per environment,
  created rarely by one operator, a reviewed checklist is shorter than a tool with state and provider
  versions, and admits no new dependency. Accepted cost: environments are only as alike as the steps
  were followed. Revisit when a second operator or more than two environments must stay identical,
  when hosts are recreated often, or at paid production; choose the tool then after a licence
  review (OpenTofu MPL-2.0, Terraform BSL 1.1, Bicep Azure-only).
- *Network boundary.* The network security group allows inbound exactly 22/tcp from the
  operator's `/32`, 80/tcp (ACME HTTP-01, redirect), 443/tcp and 443/udp (HTTP/3, which Caddy
  publishes) from the Internet, and ends with an explicit deny-all that also overrides Azure's
  `AllowVnetInBound`. 8080, 9090, 5432, 5672 and 15672 are never opened (ADR-022). Outbound stays at
  Azure's defaults: egress is enforced per container network by the host policy, which an NSG
  cannot do (it sees only the VM's address), and Azure does not apply NSG rules to the platform
  addresses 168.63.129.16 and 169.254.169.254, which the host policy denies to containers.
  `scripts/check-azure-host.py` proves the rule set and the absence of private ports in CI.
- *Address and name.* A static Standard public IPv4 address with an Azure DNS label,
  `<label>.<region>.cloudapp.azure.com`, is Caddy's site address, with a Let's Encrypt certificate
  and no purchased domain. `cloudapp.azure.com` is not on the Public Suffix List, so a first
  certificate shares Let's Encrypt's per-domain limit with every Azure customer (renewals are
  exempt; Caddy falls back to ZeroSSL). *Superseded on 2026-12-06 by decision D-A14 of
  [AUTH_PLAN.md](AUTH_PLAN.md):* the site addresses are `api.`, `auth.` and `app.` of the registered
  domain `hook-relay.dev`, with A records to this address; the Azure label remains the SSH name
  ([deploy/azure/README.md](../deploy/azure/README.md#5-static-public-address-with-a-dns-name)).
- *Host.* Trusted Launch, SSH keys only (`ssh_pwauth: false`, an sshd drop-in with password,
  keyboard-interactive and root login off), one operator user `deploy` in the `docker` group (root
  equivalent, documented), package upgrade at first boot and unattended security upgrades
  afterwards. The data disk at LUN 0 is formatted only when it carries no signature at all, mounted
  by UUID with `nofail`, and holds Docker's data root, so `deploy/compose.prod.yml` is unchanged;
  a systemd drop-in makes Docker refuse to start without it. Docker Engine, CLI, containerd and the
  Compose plugin come from Docker's apt repository at exact versions (`docs/stack-versions.md`),
  after a check of the signing key's fingerprint, and are held. Ubuntu's `nftables.service` is
  masked (its `flush ruleset` would remove the HookRelay table). The host firewall itself is
  installed from the release checkout by `deploy/README.md`'s provisioning order, never copied into
  cloud-init.
- *Costs.* A daily auto-shutdown per VM, one monthly budget with mail alerts at 20, 50 and 100
  percent; deallocate between uses. Quotas, regions and credit are read from the subscription,
  never assumed.
- *Off-host backups (for R8.5).* A StorageV2 account (HTTPS only, TLS 1.2, no anonymous access,
  firewall: the VM's subnet through a service endpoint and the operator's address, soft delete 7
  days) with one private container. The credential R8.4 renders is a container SAS bound to a
  stored access policy: read, write, delete and list, at most 90 days, revocable by deleting the
  policy, rotated before expiry. Account keys stay enabled because they sign that SAS; a managed
  identity (`repo1-azure-key-type=auto`) would need the metadata service, which the host policy
  denies to containers, and is left to R8.5.

Deviations from the step specification, for sign-off: (1) the default size is `Standard_B2s_v2`
(and `Standard_B4s_v2` for measurement windows), because Microsoft lists the specified
`Standard_B2ms`/`Standard_B4ms` family as End of Life with an announced retirement; the v1 sizes
remain the documented fallback. (2) 443/udp is open besides 443/tcp, as `deploy/compose.prod.yml`
publishes it. (3) cloud-init installs nftables but does not enable the HookRelay unit, which needs the
release checkout and the operator's addresses; the hand-off step enables it from the checkout.

Evidence (2026-12-04, local; no Azure resource was created): `scripts/check-azure-host.py` and its
unit tests; `cloud-init schema` (cloud-init 26.2 of noble-updates) valid, PyYAML's parse equal to
the checker's, `bash -n` and ShellCheck clean; the host script's sshd check run against the real
OpenSSH of Ubuntu 24.04 (`scripts/check-azure-host-access.sh`, also in CI) and the whole script run
twice in a container with apt's locks held at the start; the data-disk logic against loop devices
(an empty disk formatted, an ext4 disk kept byte for byte, partition tables and other signatures
refused);
the pinned packages installed for linux/amd64 from a hash-checked copy of Docker's signed
repository, held, a tampered `InRelease` rejected; named volumes under the moved data root with
Docker Engine 29.10.1. The live checks of `deploy/azure/README.md` need the maintainer's
subscription.

**Amendment (remediation steps R8.5 and R8.6, 2026-12-12): the external PostgreSQL volume and the
restore network. Accepted (maintainer, 2026-12-12), both the external volume with its mandatory upgrade
and the subnet `172.35.0.0/24` of the restore network.**

1. *External data volume.* PostgreSQL's data directory is the external volume that
   `HOOKRELAY_PG_VOLUME` of `deploy/.env.prod` names; Compose neither creates nor deletes it. The
   real restore (`scripts/backup/restore-host.sh`) fills a new volume, verifies it, and only then
   rewrites that one setting atomically (temporary file, `fsync`, `rename(2)`), so the replaced
   database stays untouched in the previous volume until the maintainer confirms the restore, and
   going back is the reverse switch. Hosts deployed earlier set
   `HOOKRELAY_PG_VOLUME=hookrelay-prod_postgres_data`, the volume Compose created
   (`deploy/README.md`, Mandatory upgrade); `deploy.sh` refuses without the setting and without the
   volume. Rejected: swapping data directories by renaming them under Docker's data root (it edits
   Docker's state behind the daemon; the first design of the restore did this), and copying the
   data directory (twice the time and the space, and no atomic switch).
2. *Restore network.* A restore's containers hold the backup secrets and read WAL from the
   repository with `archive-get`, so their network cannot be internal. They run on
   `hookrelay-restore` (bridge `hr-restore`, `172.35.0.0/24`), which
   `scripts/backup/restore-network.sh` creates for one restore or drill and removes afterwards; the
   host policy's chain `from_restore` treats it like the backup network (TCP 443 to public addresses
   or the pinned backup targets, name resolution, the same special-purpose and platform drops) and
   admits traffic between the restore's own containers; IPv6, other sources and every new inbound
   connection are dropped (counter `restore_denied`). The subnet stays clear of the stack's
   `172.27.0.0/24` to `172.32.0.0/24` and of `172.33` and `172.34`, which an open observability
   change uses. `172.32.0.0/24` (`hr-kc-egress`) and `172.35.0.0/24` lie outside RFC 1918's
   `172.16.0.0/12`, so the bogon drops of the other chains do not keep their bridges out, while
   `from_egress`, `from_backup` and `from_restore` accept TCP 443 to public addresses: the inbound
   drops of both bridges therefore come first in the forward chain (the drop of `hr-kc-egress` used
   to follow the chains of the backend, backup and restore bridges, which could open TCP 443 to
   Keycloak's address; Caddy's and the edge chains already came after it). The host routes the
   subnet of an existing network into it, so it cannot reach public addresses in that range while
   the network exists (`hr-restore` only during a restore or drill).
   `scripts/verify-compose-prod.py` checks the chain against the helper's constants and the order of
   the drops, and `deploy/egress/verify-egress.sh` probes the chain on the host.
3. *Timelines.* The restored server promotes with archiving off, so PostgreSQL never queues the new
   timeline's history file; the script archives it and reads it back, and then requires PostgreSQL's
   own archiver to have archived a segment of the new timeline before the full backup. Without the
   history file a later restore picks the same timeline number again and its WAL collides with the
   first restore's in the repository, where `pgbackrest check` alone is satisfied by the other
   history's segments of the same name. Before the switch the script also lists the repository's
   WAL archive (`pgbackrest repo-ls`) and fails, with the environment file untouched, when WAL or a
   history file of the timeline it was promoted to is already there.

Evidence (2026-12-12, local): `scripts/test_restore_host.py`, `scripts/test_restore_point.py`,
`scripts/test_deploy_script.py` and `scripts/test_verify_compose_prod.py`; `scripts/backup/drill-ci.sh`
with Keycloak, whose two real restores of the project's external volume promoted to timelines 2
and 3 and matched the restore point exactly; with the history push removed the second restore
reused timeline 2 and failed at the archiver check. The `from_restore` chain was loaded with
nftables 1.0.9 in a privileged container with veth-backed bridges: TCP 443 to a public address
passed; port 80, the metadata service, the platform address and a private address were dropped;
the backend's bridge could not open TCP 443 into `hr-restore`, which it could with the two rules
after the other bridges' chains. In the same setup the backend, backup and restore bridges could
open TCP 443 to Keycloak's address on `hr-kc-egress` with that drop behind their chains and could
not with it first, Caddy's bridge could not in either order, and Keycloak still reached a public
address on TCP 465. After the review fixes `drill-ci.sh` passed again, with and without Keycloak,
and found the repository free of the new timeline each time. Not yet on a host (R9.2, GD-4).

**Amendment (2026-12-15): Caddy's own 503 (defect R9.2-D2, maintainer decision 2026-12-15).** With no
ready upstream (readiness `DOWN`, for example during a database outage, a shutdown or a start),
the API site's `reverse_proxy` fails with 503 before forwarding anything, and Caddy used to answer
it body-less, without `Retry-After`. `hookrelay-site.caddy` now has one `handle_errors 503` route
that answers the API's database problem (`type`, `title`, `status`, `detail` of
`common/DatabaseUnavailability.java`, without `timestamp` and `instance`) with `Retry-After: 2`,
`Cache-Control: no-store` and the edge headers, which Caddy's error routes start without. A 503 of
the backend is its response, not an error, and passes through unchanged; Caddy's own 502 and 504
(the request may have been processed) and other statuses are not matched and keep Caddy's
answer. Consequence: a server with error routes logs every error at DEBUG (Caddy 2.11.9, checked
against the pinned image on all three sites), so the global loggers of both Caddyfiles change: a
logger `edge-errors` takes the `http.log.error` namespace at DEBUG with the redaction that the
default logger had (the earlier paragraphs' "default logger" for those entries is this logger
now), and the default logger excludes it. Rule `caddy-edge` requires the route and the loggers,
rule `caddy-validate` checks the `caddy adapt` output of both Caddyfiles, and the live smoke's
`live-edge-own-503` stops the backend and checks the answer. Alternatives rejected: no change (C3
is judged at the backend listener, so this is not a criterion fix, but clients of the edge got a
503 without the contract's body); a fallback upstream that answers the problem (no Caddy error, but
an internal listener and its health check only to avoid an error route); routing without the
readiness check on a single instance (changes D-11). Caddy's own 413, 502 and 504 still carry none
of the edge headers and carry `Server: Caddy` (measured the same day); a follow-up gives them the
edge headers.

**Amendment (2026-12-15, follow-up of R9.2-D2): edge headers on Caddy's other own errors.** The API
site gets a second, header-only error route, `handle_errors 413 502 504`: it imports `edge-headers`
and sets `Referrer-Policy: no-referrer`, and writes no response, so Caddy keeps its status code and
its empty body (measured with the pinned image: 413 for a body above the cap, 502 for a refused
dial, 504 for a missing response header; each now with HSTS, nosniff and `Referrer-Policy`, without
`Server`). 502 and 504 keep no problem body on purpose, because the request may have been processed.
Rule `caddy-edge` requires exactly the two error routes and a route of header directives only for
these statuses, rule `caddy-validate` checks the adapted handlers, and the live smoke's
`live-edge-own-413` checks the 413 (announced with `Expect: 100-continue`, so no megabyte is sent).
502 and 504 are not exercised live, since they need an upstream that fails while its health check
passes. Not covered: the sign-in and dashboard sites' own errors, and the 400 and 431 that Go's HTTP
server answers before any route; neither is part of the API contract. Alternative rejected: one
catch-all header-only route for every other status (it would also give edge headers to any future
error status of the site, but the matched set would no longer be the reviewed list).

**Amendment (2026-12-15, follow-up of R9.2-D2): `deploy.sh` applies Caddy's configuration files.** Caddy
reads its configuration only when it starts (`admin off`), and every file of `deploy/caddy/` is a
single-file bind mount. A checkout replaces a changed file with a new one, while the running
container keeps the file it was created with (on Linux; Docker Desktop shows the path as missing),
and `docker compose up` sees no change of the `caddy` service, so a release that changes only
`deploy/caddy/` used to leave the edge on the previous configuration until a manual restart.
`deploy.sh` now runs `apply_caddy_configuration` after the stack has started, in every mode: it
reads the `caddy` service's bind mounts from `docker compose config`, compares the SHA-256 of each
checkout file with the SHA-256 of the file the running container has mounted (`sha256sum` inside the
container), and on a difference, or when the mounted files cannot be read, recreates Caddy
(`up --no-deps --force-recreate caddy`). A recreated container mounts the current files and Caddy
reads them as it starts; the comparison must then hold, and the smoke that follows proves the edge
answers. Unchanged files cause no restart. The staging runner's `--upgrade` compares again after its
deployment, under the host's deployment lock: for a candidate whose `deploy.sh` has this step a
difference fails the upgrade, and only for an earlier candidate does the runner recreate Caddy itself
(a compatibility path until no candidate of its release table predates v0.4.1). Limit: a file edited in place on the
host (the same inode) is visible in the container with the same hash although Caddy has not read it,
so it is not detected; deployments use a clean checkout. Alternatives rejected: enabling Caddy's
admin API for `caddy reload` (a local control endpoint the edge does not otherwise need); mounting
the directory instead of single files (a directory mount shows new files at once, but Caddy still
reads them only at start, so a restart is needed either way, and the mounted set would no longer be
the reviewed list of files); always recreating Caddy (a few seconds of edge downtime on every
deployment).

**Amendment (2026-12-27, v0.4.3): PostgreSQL's memory and checkpoint settings. Accepted by the
maintainer on 2026-12-27 (decision 530).** `deploy/compose.prod.yml` starts PostgreSQL with
`shared_buffers=256MB`, `checkpoint_timeout=15min` and `max_wal_size=4GB`. Before, it set none, so
PostgreSQL 18's values applied: 128 MB, 5 minutes and 1 GB.

- *Why.* In staging game day 3 (GD-1) the data disk was at 100 % of its 500 IOPS for four minutes, and
  the disk and VM sizes are fixed. Most of those writes are estimated to be data pages, not commits. A
  longer checkpoint interval writes a page that changes all the time once instead of three times, needs
  fewer full-page images in the WAL, and more shared buffers keep more changed pages in memory until
  then. **The saving is an estimate** until a trial on staging at a fixed load has measured it.
- *Why 256 MB, the lower end of the approved 256 to 384 MB.* The container's limit is 1,280 MiB. Shared
  memory as measured: 286 MB with 256 MB of buffers, 422 MB with 384 MB. Private memory in the worst
  case assumed: 40 sessions (24 of the backend's pool and one for its health check, 10 of Keycloak, 5 of
  operators) of 10 MB each, 34 of them with a hash of 8 MB (`work_mem` 4 MB times
  `hash_mem_multiplier` 2), and three autovacuum workers with `maintenance_work_mem` 64 MB:
  400 + 272 + 192 = 864 MB. That is about 1,150 MB with 256 MB, which leaves 130 MB for pgBackRest,
  parallel queries and the tmpfs mounts, and 1,286 MB with 384 MB, which does not fit. Observed on
  staging with 128 MB: 365 MiB at the peak. The 40 sessions are an assumed worst case, not a limit:
  `max_connections` stays at PostgreSQL's default of 100, so more than 40 sessions, or larger ones, are
  possible and could reach the container's limit. The host's 8 GiB are unaffected, because no limit changes.
- *`shm_size` stays 256 MB.* It bounds `/dev/shm`, which holds the segments of parallel queries only;
  the shared buffers are `mmap` memory.
- *Durability and the RPO do not change.* A commit still waits for its WAL. Archiving is bounded by
  `archive_timeout=60s` of the image, which switches the segment whatever the checkpoints do.
- *Crash recovery takes longer.* It replays the WAL since the last checkpoint, up to 4 GB instead of
  1 GB: at least 40 s of reading at the disk's 100 MB/s plus the page writes, so minutes in the worst
  case (not measured). The health check gets a start period of 300 s, `deploy.sh`'s own waiting time;
  the deployment can be run again when recovery takes longer still.
- *A clean stop takes longer.* The last checkpoint writes up to 32,768 pages, 66 s at 500 IOPS, more
  than the old `stop_grace_period` of 60 s, after which Docker kills the server. It is 120 s now. When
  the host shuts down, dockerd waits for the longest of these periods plus 5 s, but its unit sets no stop
  timeout, so systemd's default (normally 90 s) would end it first: the Docker drop-in
  `deploy/egress/docker-requires-egress.conf` sets `TimeoutStopSec=150`. A host that has not installed it,
  or a platform that cuts the power earlier, only turns the next start into a crash recovery.
- *Disk.* Up to 3 GB more WAL on the 64 GiB data disk, which was 5 % full on staging. `restore-host.sh`
  asks for 5 GiB of room instead of 1 GiB, because recovery keeps replayed WAL until a restartpoint.
- *Restores.* The recovery server of `restore-host.sh` and `restore-drill.sh` keeps PostgreSQL's
  values: none of the three is among the settings that must be at least the primary's.
- *Rejected.* 384 MB (above). A larger pool or faster disk: other decisions. `wal_compression` and a
  different `checkpoint_completion_target`: not needed for this, and each needs its own measurement.
- *Verification.* Rule `postgres-settings` and `live-postgres-settings` of
  `scripts/verify-compose-prod.py`; `scripts/test_postgres_settings.py` (nightly) starts the image with
  the Compose file's command and limits, reads the settings back, kills the server and checks that
  recovery restores exactly the committed rows.

## ADR-025: Secrets handling — file secrets, rotation procedure, KMS deferred

**Status.** Accepted (plan decision D-13, rulings X-10 and X-19). Written by remediation step R8.4
(2026-12-04) under the number ruling X-15 pre-assigned; remediation step R7.4 had recorded the
decision with its implementation pending. Audit findings M-21 and L-19. Inventory, store and
binding facts: [secrets.md](secrets.md); procedures:
[runbooks/signing-master-key-rotation.md](runbooks/signing-master-key-rotation.md) and
[runbooks/secret-compromise.md](runbooks/secret-compromise.md).

**Context.** ADR-010 encrypts every endpoint signing secret with AES-256-GCM under a master key
that the application reads from configuration, keeps retired keys in a key ring, binds each
ciphertext to its row (R2.3) and provides the re-encryption and verification jobs (R2.3, R2.3b).
It left open where the master key and the other credentials come from in a deployment, how they
reach the containers, how the key ring is injected (audit M-21: undocumented and untested through
Spring binding), and whether a KMS holds the key. The beta runs on one host with Docker Compose
(ADR-024) and one operator.

**Decision.**

1. *Files, not environment variables.* Every production secret reaches a container as a Compose
   file secret, bind-mounted read-only at `/run/secrets/<name>`; the backend binds them through the
   `prod` profile's `optional:configtree:/run/secrets/` import (R8.1). The retired keys are one
   directory, `hookrelay.signing.decryption-keys/<version>`, mounted as a single secret, so a new
   version needs no change to `deploy/compose.prod.yml`. `SIGNING_KEY_VERSION` stays a variable: it
   is not secret, and a configuration-tree file would override it. This refines D-13's
   "env-injected": variables are visible in `docker inspect`, `/proc/<pid>/environ` and crash dumps.
2. *Store.* SOPS with age (ruling X-19): the encrypted store lives in a private operations
   repository, encrypted to the beta host's age identity and to the maintainer's; an escrow store,
   encrypted to the maintainer only, holds retired master keys until the backups that need them
   have expired. `deploy/bin/render-secrets.sh` is the only path from a store to the files; its
   `file` provider is the hand-off point for a vendor secret manager.
3. *Binding contract.* `SigningPropertiesBindingTest` proves the configuration-tree names, the key
   ring directory, the environment-variable spelling `HOOKRELAY_SIGNING_DECRYPTIONKEYS_<VERSION>`
   with its limit (lower-case letters and digits only), the one change a file name undergoes (a
   leading dash is dropped) and the precedence (relaxed environment variable, then
   configuration-tree file, then `application.yml` with its placeholder variables). Because a
   relaxed variable outranks the rendered file, rule `secret-in-environment` of
   `scripts/verify-compose-prod.py` refuses every `HOOKRELAY_SIGNING_*` variable (and every
   secret-like name) in `deploy/compose.prod.yml` and, in the `--live` smoke, in the running
   backend; the signing group is set by the files and the `SIGNING_*` placeholder variables only.
4. *Rotation and compromise* are runbooks, drilled once in this step (local Compose stack and beta
   topology) and again in R9.2.
5. *KMS deferred.* Envelope encryption with a KMS is deferred to paid production. The beta accepts
   the risk below.

**Consequences.** Rotating the master key and re-encrypting the secrets (ADR-010) replaces only
the stored ciphertext: a ciphertext copied before the rotation stays decryptable with the old key,
and a plaintext signing secret already read stays valid until that endpoint's secret is rotated.
After a master-key compromise, every endpoint signing secret whose ciphertext was readable (on the
beta's single host, every endpoint) must therefore be rotated as well
([runbooks/secret-compromise.md](runbooks/secret-compromise.md)).

**ACCEPT RISK (private beta).** The master key is a plaintext file on the beta host (in tmpfs
only since R8.4b). This is accepted because:

- the host is single-tenant and runs nothing but HookRelay; the key file is readable only by root
  on the host (0444 inside a root-owned 0700 directory) and mounted only into the backend
  container, where only the application user runs, with a read-only root filesystem, no
  capabilities and no privilege escalation (ADR-024);
- row binding (R2.3, audit M-20) stops a database writer from transplanting a ciphertext to
  another endpoint, and a rotation that removes the old key from the key ring stops planted old
  ciphertexts (ADR-010);
- backups are encrypted and stored off the host, away from the key (R8.5); the key is not in the
  database, so a stolen backup alone reveals no endpoint secret;
- a rotation procedure exists, needs no downtime beyond a few seconds per backend restart, and was
  drilled (R8.4; again in R9.2);
- the beta carries invited customers only, no payment data, and no contractual availability.

**Decided 2026-12-05 (maintainer): rendered secrets live in memory only (tmpfs), not on the OS
disk.** The maintainer rejected the OS-disk variant that R8.4 had proposed (rendered files in
`/etc/hookrelay/secrets`, persisting in every snapshot and image of the OS disk) and chose the
tmpfs alternative of step R8.4 D.2. A tmpfs target alone would not keep the key out of the
snapshots while the host's age identity sits on the same disk as the encrypted store, so the
decision has two parts:

1. *Rendered files in tmpfs.* `HOOKRELAY_SECRETS_DIR` is `/run/hookrelay/secrets`, on the
   systemd-managed tmpfs `/run`; no rendered secret is written to the OS disk or the data disk.
   The host must have no unencrypted swap, which could page tmpfs contents to disk (Azure's
   Ubuntu images configure none; the deployment check must assert it).
2. *No host identity at rest.* The host's age identity is not stored on any disk of the VM. The
   operator keeps it (password manager or workstation) and supplies it over SSH at each unlock;
   on the host it exists only in a private tmpfs file for the duration of the render and is then
   deleted. The encrypted store stays on the disk: it is ciphertext, also encrypted to the
   maintainer's own age key, so losing the host identity is recoverable (create a new identity and
   run `sops updatekeys`).

Consequences, accepted by the maintainer: the stack no longer restarts unattended. After every
boot (a reboot, a VM start, Azure maintenance or a host failure) the API stays down until the
operator unlocks the host (render, then `deploy.sh`), and scheduled backups and exports fail
until then; an alert must page for that state. Containers must fail closed while the secrets are
missing; they must not start with empty or default values. Auto-shutdown of the beta VM (R8.3a)
turns every evening into an outage until the next unlock. Restore drills, rotations and the
compromise runbooks use the same unlock path.

**Implemented by remediation step R8.4b** (2026-12-07, after Phase A of [AUTH_PLAN.md](AUTH_PLAN.md),
whose step A.1 changed the same deployment files; [secrets.md](secrets.md#where-the-files-live-tmpfs-and-the-unlock)):

- `deploy/bin/unlock.sh` reads the identity from standard input into a private 0600 file in tmpfs,
  renders with `render-secrets.sh` (which no longer has a default identity), deletes the file on
  every exit path, runs `deploy.sh` and then every overdue scheduled job
  ([runbooks/host-unlock.md](runbooks/host-unlock.md));
- `deploy/bin/check-secret-storage.py`, run by `unlock.sh` before it reads the identity and by
  `deploy.sh` before any container changes, refuses a `HOOKRELAY_SECRETS_DIR` that is not on tmpfs,
  active swap that is not dm-crypt (an encrypting mode) or zram without a writeback device, and an
  age identity on disk;
- fail-closed start, observed per service: Docker refuses every container whose secret file is
  missing (its bind source), and the second layers of the backend (production configuration guard),
  PostgreSQL and Keycloak refuse as well; RabbitMQ has none, so the static rules now pin its
  password-file mount;
- the backup and export schedule is code (`deploy/systemd`): every job refuses to run while the host
  is locked, and the unlock starts the overdue ones through their units, because `Persistent=true` loses a catch-up that is
  refused at boot ([operations/backup-restore.md](operations/backup-restore.md#schedules-private-beta-host));
- the locked state is published by `deploy/bin/host-state.py` (`hookrelay_host_unlocked`) and alerted
  by `HookRelayHostLocked`, 15 minutes after a boot (APPROVED 2026-12-08); the beta runs no Prometheus yet, so
  until it does the scheduled workflow `.github/workflows/beta-host-check.yml` pages for a locked
  host from outside Azure ([observability.md](observability.md#host-lock-state)).

A VM deployed with the R8.4 procedure, the beta VM included, takes no customer data until it is
migrated ([secrets.md, Migrating a host](secrets.md#migrating-a-host-deployed-with-the-r84-procedure));
the snapshots and images of its OS disk taken before are secret material until they are deleted.

**Maintainer decisions (2026-12-08), recorded here.** The five PROPOSED defaults of step R8.4b are
approved: `HookRelayHostLocked` fires 15 minutes after a boot; the beta VM keeps its daily 19:00 UTC
auto-shutdown and each day's first unlock runs the overdue backups (the RPO is stated in
[backup-restore.md](operations/backup-restore.md#schedules-private-beta-host)); the migration rotates
every secret that sat on the OS disk ([secrets.md](secrets.md#migrating-a-host-deployed-with-the-r84-procedure),
step 5); the snapshots, images and restore points of the OS disk taken since the R8.4 deployment are
listed and then deleted (step 3 there); and until Prometheus runs for the beta, a scheduled GitHub
Actions check of the public API is the paging path ([observability.md](observability.md#host-lock-state)).

Residual risks of
the decision: while the host is unlocked, whoever controls it reads the secrets in memory, as below;
a memory image (hibernation, a crash dump) would contain them, so hibernation and crash dumps stay
off; SIGKILL or a power loss during an unlock leaves the identity in tmpfs until the next boot; every
boot is an outage until the unlock. A vTPM-sealed identity (the VM has Trusted Launch) or one in Key
Vault would remove the manual unlock, and with it the protection against whoever can boot the VM;
both remain rejected for the beta. The file modes (0444 files in a root-owned 0700 directory,
instead of D.2's `chown 10001` and 0400) follow from how Compose mounts file secrets;
[secrets.md](secrets.md#injection-contract-private-beta) explains them.

**Residual risk.** Whoever controls the host (root, the `docker` group, a container escape)
obtains the master key and the database together, can decrypt every endpoint signing secret and
can forge webhooks to every customer. Recovery then requires every customer to rotate every
endpoint secret ([runbooks/secret-compromise.md](runbooks/secret-compromise.md), case 2), with
customer impact; a master-key rotation alone does not help. A KMS would not prevent use of the key
while the attacker controls the host, but it would end that use at revocation, make bulk
decryption visible in the KMS audit log, and keep the key out of backups and disk snapshots.

**Revisit triggers.** The first paying customer; a customer or compliance requirement for KMS or
HSM key custody; more than one host or backend instance (secrets would then need distribution);
a host compromise or a suspected one.

**Target design (paid production).**

- Envelope encryption: each endpoint secret is encrypted with its own data key, and the data key is
  stored wrapped by a KMS key (on Azure: Key Vault, or Managed HSM for business-critical). The
  wrapping key never leaves the KMS.
- KMS calls (unwrap on delivery, wrap on creation and rotation) happen outside database
  transactions, as `docs/PHASE_3_WEBHOOK_DELIVERY_ENGINE.md` already requires for network I/O:
  read the row, commit, then unwrap.
- `signing_secret_key_version` becomes the identifier of the wrapping key version; the
  re-encryption job re-wraps data keys instead of re-encrypting secrets, so a rotation of the
  wrapping key does not touch the secrets.
- Unwrapped data keys are cached in memory only, bounded in size and lifetime and never keyed by
  plaintext (R2.3 removed the plaintext-keyed HMAC key cache, audit L-02); a KMS outage then
  degrades to `SIGNING_UNAVAILABLE` preflight failures, which consume no attempt.
- `render-secrets.sh` gains a provider for the vendor's secret manager for the remaining
  credentials, and the database and broker become managed services with their own credential
  rotation.

**Alternatives rejected.** Environment-variable injection (exposure through `docker inspect` and
process listings; rule `secret-in-environment` of `scripts/verify-compose-prod.py` now refuses
secret-like names and every relaxed `HOOKRELAY_SIGNING_*` binding in `deploy/compose.prod.yml`,
and its `--live` smoke refuses them in the running backend). HashiCorp Vault or a cloud secret manager for the beta (new infrastructure to run and secure
for one host; the render script keeps the path open). KMS envelope encryption now (a vendor SDK
dependency, a network dependency in the signing path, and operating cost for one operator,
D-13). Storing the age identity in CI so that CI could deploy (production decryption in a shared
system; deployments stay operator-initiated in the beta).

**Consequences.** Rendering and rotation are operator procedures with checks at both ends
(`render-secrets.sh` before writing, `deploy.sh` before any container changes). After a store
change the backend must be recreated (`deploy.sh --recreate-backend`), because a container reads
its secret files when it starts. Retired keys must be escrowed outside the host for the backup
retention, and destroyed only afterwards.

**Evidence.** `SigningPropertiesBindingTest` (24 invocations), `scripts/test_render_secrets.py`, the
real SOPS 3.13.3 and age 1.1.1 render as root in `ubuntu:24.04`, `scripts/verify-compose-prod.py
--live` with files rendered by the script and one retired key, and the rotation drill recorded in
the rotation runbook's Verification section. R8.4b: `scripts/test_unlock.py`,
`scripts/test_check_secret_storage.py`, `scripts/test_host_state.py`, the promtool tests of
`HookRelayHostLocked`, and the local runs recorded in [secrets.md](secrets.md#verification-record-2026-12-04)
(the unlock with the real SOPS 3.13.3 into a tmpfs, the beta topology rebooted with its secrets gone,
the units under systemd 255).

## ADR-026: Outbound webhook transport — connection-time SSRF checks, pinned connections, original-hostname TLS

**Status.** Accepted. Written by remediation step R7.4 (2026-12-03) from the code merged by R0.2
(address-policy and SSL-bundle seams, ADR-014), R1.2 (TLS verification, raw request target,
handshake timeout, timing and HTTP codes), R2.2 (failure classification) and R3.1 (total
deadline, ADR-017). Decision D-08 of the remediation plan; number assigned by ruling X-15 after
the reserved block. Audit findings C-01, H-04, H-05, H-10, M-06, M-07 and L-09. ADR-008 states
the registration-time policy; this record is its connection-time counterpart.

**Context.** ADR-008 left three requirements to the delivery client: pin every connection to a
validated address, keep TLS hostname verification, and disable redirects. The Phase 3 Step 3
transport pinned addresses but passed `HttpsURLConnection.getDefaultHostnameVerifier()`, the JDK's
deny-all fallback, to HttpClient, so every real HTTPS delivery failed as a permanent
`TLS_FAILURE` (C-01). It rebuilt the request target from the decoded path and query, which
rewrote or refused percent-encoded URLs (H-05); it had no handshake or total deadline, so a
slow-drip receiver could hold a worker past its lease (H-04); it recorded no error code and a
duration of about 0 for HTTP responses (M-06, M-07); it classified every DNS failure as permanent
(H-10); and an oversized `Retry-After` threw and was misclassified (L-09).

**Decision.**

1. **Connection-time SSRF checks.** Before a socket opens, the URL is validated again
   (`SsrfUrlValidator`: HTTPS, no credentials or fragment, a port the `SsrfAddressPolicy` allows,
   which is 443 only in production), the host is resolved through `DnsResolver`, and every answer
   must pass `SsrfAddressPolicy.validate` (`PublicInternetAddressPolicy` in production, ADR-014). A
   rejected answer, including one of a mixed public and private set, is the permanent
   `SSRF_REJECTED`; nothing is sent.
2. **Pinned connection.** The route target is the IP literal of a validated answer (IPv4
   preferred), so HttpClient performs no DNS lookup of its own and a rebinding answer cannot
   redirect the connection between check and connect.
3. **TLS against the original hostname.** `DefaultClientTlsStrategy` with HttpClient's
   `HttpsSupport.getDefaultHostnameVerifier()`; SNI is the original hostname, and the
   certificate is verified for it twice (`HostnameVerificationPolicy.BOTH`: JSSE endpoint
   identification during the handshake and the `DefaultHostnameVerifier` afterwards). Trust is
   the JDK default trust store unless `hookrelay.delivery.transport.ssl-bundle` names a Spring Boot
   SSL bundle. A certificate, hostname or handshake-alert failure is the permanent `TLS_FAILURE`.
   The library's maintained verifier is used instead of a custom one (D-08).
4. **Raw request target.** The path and query are sent exactly as registered (`HttpPost.setPath`,
   so percent-encoding and a leading `//` survive); an empty path is `/`. `Host` carries the
   original hostname.
5. **Deadlines.** Connect 3 s, TLS handshake 3 s (`handshake-timeout`), 5 s per read
   (`response-timeout`), and a total deadline of 10 s (`total-timeout`) enforced by a watchdog that
   aborts the request (`TOTAL_DEADLINE_EXCEEDED`, retryable). The total deadline must end before
   the lease (startup check, ADR-017).
6. **No implicit behaviour.** No redirects (a `3xx` is the permanent `HTTP_3XX`), no cookies, no
   automatic retries, no authentication caching, no connection reuse, no content compression
   (`disableContentCompression()`: no `Accept-Encoding` header, and a response body is never
   decoded, so its `Content-Encoding` cannot fail an attempt). Only the three signing headers are
   added; a reserved or unknown header is refused before connecting. Besides them the request
   carries only `Host`, `Content-Type`, `Content-Length`, `Connection: close` (the client never
   reuses a connection, so it says so, RFC 9112 section 9.6, instead of HttpClient's default
   `keep-alive`) and the fixed `User-Agent: HookRelay-Webhooks/1`
   (`SsrfSafeWebhookTransport.USER_AGENT`, built from `Brand.PRODUCT_NAME`, the backend's one brand
   value, maintainer decision 72), which names neither the HTTP library nor the JDK; its `1` is the
   major version of the request format. The response head is bounded explicitly (httpcore5
   `Http1Config` on the connection factory, not the library's defaults): at most 100 header
   fields and 8192 bytes per status or header line before its CRLF (an obsolete folded field is
   limited as a whole, to 8194 characters once unfolded). A head beyond them fails before
   `execute` returns with httpcore5's `MessageConstraintException`, an `IOException`, so it is the
   retryable `TRANSPORT_FAILURE` of any response that is not valid HTTP (decision 8), whatever its
   status. The same limits apply to the chunk-size lines and trailer fields of a chunked body,
   which are read after `execute` returned: there they fail the body read
   (`RESPONSE_READ_FAILED`), and the status decides.
7. **Results.** `sentAt` is the instant the request is handed to the client and `durationMs` comes
   from a monotonic clock. `HTTP_408`, `HTTP_429` and `HTTP_5XX` are retryable, `HTTP_3XX` and
   `HTTP_4XX` permanent. `Retry-After` (delta-seconds counted from the response's receipt, or an
   RFC 1123 date) is honoured on retryable responses, bounded to 24 h here and to
   `max-retry-after` (1 h) by the retry policy (ADR-018); parsing never throws. The hint comes
   from the headers, so it is kept when the body read then fails (`RESPONSE_READ_FAILED`) or
   outlasts the total deadline (`TOTAL_DEADLINE_EXCEEDED`). At most
   `max-response-body-bytes` (8 KiB) of a response body are read and held, counted as received.
   Once a body exceeds them the transport aborts the exchange (`HttpPost.abort()`, which closes
   the connection at once and releases it to the pool as not reusable) instead of reading the rest,
   and every response is closed with `CloseMode.IMMEDIATE`, which reads nothing more; the status
   line and headers already received decide the result. The total deadline is recognised by the
   watchdog's own flag, not by the request's aborted state. No body is stored (V10
   `ck_attempt_response`).
8. **One classification table.** `TransportException.classify` maps the cause chain to a code:
   SSRF and TLS rules first, then DNS (`DNS_FAILURE`, `DNS_TIMEOUT`, `DNS_INTERRUPTED`,
   `DNS_CAPACITY_UNAVAILABLE`, all retryable), then `TIMEOUT` and `TRANSPORT_FAILURE` (R2.2).

**Alternatives rejected.** A custom hostname verifier (D-08: use the library's maintained
verifier, which implements the RFC 2818 and RFC 6125 matching rules); following redirects with
re-validation of every target (AGENTS.md section 7.3 disables redirects by default, and no product
need exists); per-read timeouts alone (they cannot stop a receiver that answers slowly but
steadily, H-04).

**Consequences.** A receiver behind a certificate for another name, a private address or a
redirect is never delivered to; the delivery dead-letters with the code above. A name that no
longer resolves spends the whole retry budget before it dead-letters, because the JDK cannot tell
NXDOMAIN from a resolver failure (R2.2). Socket-level checks do not replace the host egress policy
of ADR-024 (pending step R8.3). Two HttpClient calls the transport uses are deprecated in
HttpClient 5.6 (`RequestConfig.Builder.setConnectTimeout`,
`CloseableHttpClient.execute(HttpHost, ClassicHttpRequest, HttpContext)`; `-Xlint` warnings), left
for a later migration.

**Evidence.** `SsrfSafeWebhookTransportTlsIntegrationTest` (real TLS to a loopback receiver:
valid certificate through a pinned IP, a certificate for another host refused before any request
line, an untrusted issuer refused, verbatim percent-encoded and `//` targets, status codes,
redirects not followed, `Retry-After` forms, a `Retry-After` kept when the body breaks off,
oversized bodies and the cap's boundary, encoded bodies left undecoded, the exact request header
set with its `User-Agent` and `Connection: close`, both edges of the header-field and line-length
limits, a chunked body beyond them, reserved headers, the handshake timeout),
`SsrfSafeWebhookTransportDeadlineIntegrationTest` (slow-drip body, a `Retry-After` kept when the
deadline passes during the body, headers never sent, watchdog cancelled, a slowly streamed 16 MiB
body, with a `Content-Length` or chunked, aborted at the cap for every status class),
`DnsPinningIntegrationTest` (pinning, mixed answers, unresolvable hosts),
`SsrfSafeWebhookTransportTest`, `TransportExceptionTest`, `RetryAfterParserTest`,
`WebhookTransportPropertiesTest`, `SsrfSafeWebhookTransportSslBundleTest`, and
`EndToEndDeliveryIntegrationTest` (the transport inside the whole pipeline; dead-letters with
`TLS_FAILURE` on the code before R1.2). The Compose end-to-end smoke delivers from the packaged
image to an HTTPS receiver container and dead-letters `wrong.smoke.test`, a name absent from its
certificate, with `TLS_FAILURE` (R7.3). All classes exist and run in `./gradlew check`.

**Amendment (maintainer decision 77, 2026-12-14).** Until this amendment the client kept
HttpClient's default content compression: every request also sent `Accept-Encoding` (`gzip,
deflate, x-gzip` with the production classpath), a compressed body was decoded before the cap
counted it, and a `Content-Encoding` the client could not decode turned a received status into the
retryable `TRANSPORT_FAILURE`. Closing a body longer than the cap also read the rest of it to its
end, bounded only by the total deadline, so a long body still arriving when the deadline passed
recorded `TOTAL_DEADLINE_EXCEEDED` instead of the status's code and ignored a `Retry-After`.
Decisions 6 and 7 above now hold instead, as the Phase 3 plan required (no automatic
decompression, no unbounded drain).

**Amendment (maintainer decisions 83 and 90, 2026-12-15).** Until this amendment every request
sent HttpClient's default `User-Agent: Apache-HttpClient/<version> (Java/<version>)`, which told
every receiver the library and JDK versions, and `Connection: keep-alive`, although no connection
is ever reused; the response-head limits were httpcore5's implicit defaults, which accepted at
most 99 header fields and 8190 bytes per line before its CRLF, below the bounds their values
(100 and 8192) suggest. When a retried response's body read
failed or outlasted the total deadline, the `Retry-After` already read from its headers was
dropped, so the jittered schedule alone decided and the next attempt could come earlier than the
receiver asked. Decisions 6 and 7 above now hold instead. The contract version stays 0.2.0: the
contract documented neither the `User-Agent` nor `Connection` before, and documenting them, the
head limits and the kept hint adds description text only.

## ADR-027: Schema migration policy — forward-only Flyway with stated lock behaviour

**Status.** Accepted. Written by remediation step R7.4 (2026-12-03) from the migrations V1 to V25
and the rules the remediation steps applied. Decision D-14 of the remediation plan, ruling X-13;
number assigned by ruling X-15. AGENTS.md section 9. Audit finding L-14 is recorded, not fixed.

**Context.** Flyway owns the schema (AGENTS.md section 9). The remediation added fourteen
migrations (V12 to V25) to tables that may already hold rows in a deployment, while several
steps ran in parallel and the plan could only name provisional version numbers. An index build or
constraint change on a populated table can block every writer of that table, and Flyway 12.4.0
cannot mix `CONCURRENTLY` statements with transactional ones in one migration.

**Decision.**

1. **Forward-only and append-only.** An applied migration is never edited; a correction is a new
   migration. There are no undo migrations; rollback means deploying a build that tolerates the
   newer schema (Flyway's `*:future` ignore pattern, kept by `spring.flyway`) or rolling forward.
   Destructive `flyway clean` never runs against a shared or production database.
2. **Provisional numbering.** A plan's version numbers (V12 and later) are placeholders: the
   implementer takes the next free version, bumps the pins of the migration tests
   (`SchemaUpgradeIntegrationTest.LATEST_VERSION`, `AbstractDeliveryIntegrationTest.migrate`) and
   names the version in the commit (ruling X-13). The next free version is V26.
3. **Stated lock behaviour.** Every migration header states the locks it takes, why they are
   acceptable on the tables as deployed, and the populated-table procedure. Migrations that build
   indexes under SHARE locks (V17, V19, V23, V24, V25) and V20 start with
   `SET LOCAL lock_timeout = '5s'`: behind a long-running writer they fail with SQLSTATE `55P03`,
   roll back completely and stop startup, instead of queueing every later writer behind them.
4. **Empty-table guards.** A migration whose data change cannot be correct on existing rows
   refuses to run on them with an operator-facing error (V8 stops on any pre-Phase-3 delivery
   history; V16 refuses an existing column or index of its name with another definition and names
   the runbook).
5. **Concurrent builds for populated tables.** The migrations build indexes transactionally with
   `IF NOT EXISTS`; on a populated table the operator first builds the same index out of band with
   `CREATE INDEX CONCURRENTLY`, checks `pg_index.indisvalid`, and then runs the migration, which
   becomes a no-op for that index. The procedure is in each migration header; collecting it in the
   deployment runbook is pending step R8.6. A migration that only drops an index uses
   `DROP INDEX CONCURRENTLY` on its own (V18, V21), which Flyway runs outside a transaction.
6. **One table per migration where two builds can overlap.** A migration does not lock two tables
   that the previous build writes in the opposite order (V15 and V16 were split for this).

**Alternatives rejected.** Undo migrations (not part of the Flyway community edition used here,
and a schema rollback cannot restore deleted or rewritten data); editing an applied migration to fix it (checksum failure on every
deployed database); per-script `executeInTransaction=false` configuration files (an extra file per
migration that reviewers miss; no inline directive is relied on, see V12's header); Hibernate or
manual DDL (AGENTS.md section 9).

**Consequences.** Every schema change is reviewable as a production data change, and a deploy
behind a long-running transaction fails fast instead of stalling the fleet. Operators of populated
databases must follow the per-migration procedures until the R8.6 runbook collects them. L-14
remains: V6, V10 and V11 run blocking constraint and index builds on tables that may hold rows;
being applied migrations, they stay as they are, and an operator upgrading a populated database
from before V6 must plan for their locks.

**Evidence.** `SchemaUpgradeIntegrationTest` (empty and upgraded databases with live rows, the
V16 guards naming the runbook, out-of-band builds that make the migration a no-op, a write held
beyond the 5 s `lock_timeout` failing fast with `55P03` and the retry succeeding, an open write of
the previous build during V15 and V16, V19, V23, V24 and V25 committing without deadlock, Release
A ignoring V18 as a future migration), and `DeliveryStoreIntegrationTest.upgradesV7ButRefusesUnexpectedLegacyDeliveryHistory`
(the V8 guard). Both classes exist and run in `./gradlew check`.

## ADR-028: Dashboard identity — Keycloak authenticates, HookRelay authorizes

**Status.** Accepted. Written by step A.1 of [AUTH_PLAN.md](AUTH_PLAN.md) (2026-12-05), with the
approved defaults of questions Q-A10 and Q-A13 / decision D-A15 (client authentication
`client_secret_basic` with PKCE S256 under the custom client profile `hookrelay-dashboard-profile`;
Keycloak's OAuth 2.1 confidential-client profile not applied). Procedures:
[runbooks/keycloak-operations.md](runbooks/keycloak-operations.md) and
[runbooks/keycloak-outage.md](runbooks/keycloak-outage.md); deployment:
[deploy/README.md](../deploy/README.md#keycloak-dashboard-identity-step-a1).

*Context.* HookRelay had only machine credentials (project API keys, ADR-005, ADR-011). A dashboard needs human sign-up, sign-in, email verification, password reset and brute-force protection. Building these in the backend would add password storage and recovery flows to a codebase whose security effort is concentrated on delivery; a hosted identity service would add a vendor dependency and data residency questions. The beta runs on one Azure VM with Docker Compose (ADR-024).

*Decision.* Run Keycloak (Apache-2.0, release 26.8.2 at adoption, image pinned by digest, built with the optimized two-stage procedure) as a Compose service on the same VM, with one realm `hookrelay`, its own PostgreSQL database and least-privilege role in the existing cluster, and its realm configuration in `deploy/keycloak/realm/` applied once by import and changed afterwards only by reviewed idempotent `kcadm.sh` scripts. Keycloak provides authentication only (OIDC Authorization Code with PKCE S256 for the confidential client `hookrelay-dashboard`; a service-account client `hookrelay-backend-admin` limited to user management). Organizations, memberships and roles live in HookRelay's database (ADR-030); Keycloak's Organizations feature and realm roles are not used for authorization. Caddy exposes only `/realms/hookrelay/*` and `/resources/*` on a dedicated sign-in host; the admin console is reachable only through an SSH tunnel to the container's private address. Keycloak has no published port, no Internet egress except SMTP, and no start-up dependency in either direction with the machine API.

*Consequences.* One more JVM on the VM (about 1 GiB; Q-A05) and one more component to patch (Keycloak release notes are reviewed on every bump; the image is Trivy-scanned in the release workflow). Keycloak's database is covered by the existing pgBackRest and logical backups. A Keycloak outage blocks sign-in and console use but not ingestion or delivery. Realm drift is possible through the admin console; the change-script rule and `scripts/check-keycloak-realm.py` on the committed file are the controls, and an export-and-diff check is a follow-up. Moving to a managed identity provider later changes only the issuer, JWKS and client settings of the backend and BFF, because authorization data stays in HookRelay.

**Implementation notes (step A.1, verified against Keycloak 26.8.2).**

1. **Image.** `deploy/keycloak/Dockerfile` pins `quay.io/keycloak/keycloak:26.8.2` by its
   multi-platform index digest in both stages. `db`, `health-enabled`, `metrics-enabled` and
   `http-relative-path` are build options of the builder stage; `cache` is a run-time option in
   26.8.2 (`kc.sh build` ignores it), so `KC_CACHE=local` is set in the runtime stage. The release
   workflow builds, Trivy-scans, pushes and signs `hookrelay-keycloak` and publishes
   `keycloak-image-digest.txt`; `deploy.sh` refuses a `KEYCLOAK_IMAGE` that differs from it.
2. **Container.** Read-only root file system with three tmpfs mounts (`/tmp`,
   `/opt/keycloak/data/tmp`, and `/opt/keycloak/data/transaction-logs`, without which the
   transaction manager's recovery modules fail at start with ARJUNA048006), no capability, `no-new-privileges`,
   1,024 MiB and 512 processes. The database password reaches Keycloak only in the file secret
   `keycloak.conf` (`--config-file` before the subcommand; `kc.sh` refuses it after `start`), derived
   by `render-secrets.sh` from `keycloak-db-password`. Hostname v2: `KC_HOSTNAME` is the public
   `https://` sign-in origin, `KC_HOSTNAME_ADMIN` `http://localhost:8081` (the SSH tunnel),
   backchannel dynamic, forwarded headers only from Caddy, which overwrites them.
   **Amended 2026-12-27 (Keycloak 26.8.4, game day 3, R9.2-GD3-GA2-ADMIN-URL):** `KC_HOSTNAME_ADMIN`
   moves only the admin console's files and API calls. The console signs in at the frontend URL of
   realm `master`, so `configure-realm.sh` sets that realm's own frontend URL (realm attribute
   `frontendUrl`) to `http://localhost:8081` as well, and its issuer becomes
   `http://localhost:8081/realms/master`. No client outside the host uses that realm, and Caddy still
   answers 404 for it. Realm `hookrelay` has no such attribute and keeps the public issuer.
   **Amended 2026-12-29 (load trial of 2026-12-28):** the two mounts under `/opt/keycloak/data` name
   Keycloak's user (`uid=1000`, `mode=0700`). The image has no such directories, so up to v0.4.3 Docker
   mounted both owned by root with mode 0755 after a stop and start of the same container. Keycloak then
   still signed users in, but three recovery modules failed to start (ARJUNA048006), its start took about
   30 seconds longer (measured locally: 32 s instead of 2 s), and it kept no gzip cache of its theme files.
   No transaction was at risk, because without an XA datasource nothing is recovered from that directory.
3. **Realm.** The import file carries the settings that the representation honours; three
   corrections the import does not keep are applied by `deploy/keycloak/bin/configure-realm.sh`
   (with the client secrets and the service-account roles): `offline_access` is removed from
   `default-roles-hookrelay` (the import adds it back while it creates the built-in client scope),
   direct-access grants on realm `hookrelay`'s `admin-cli`, and the SMTP settings. Each executor of
   `hookrelay-dashboard-profile` carries `"auto-configure": "false"` (an empty configuration makes
   `reject-ropc-grant` throw a NullPointerException on every client update), and the policy's
   `client-attributes` condition uses the key `is-negative-logic`. `hookrelay-backend-admin` has
   `fullScopeAllowed: false`, client-scope mappings of only `realm-management/manage-users` and
   `view-users`, and the client scope `kc-admin-api` (audience `realm-management`, which the Admin
   REST API requires). The realm file is rendered with the sign-in and dashboard origins by
   `deploy/keycloak/bin/render-realm.py`; Keycloak skips the import once the realm exists.
4. **Database.** Role `keycloak` (no superuser, CREATEDB, CREATEROLE, REPLICATION or BYPASSRLS; 20
   connections) owns database `keycloak` only; PUBLIC's privileges on both databases are revoked,
   so neither role can connect to the other's database. The SQL turns statement, error-statement
   and slow-statement logging off for its session before the password literal.
5. **Network and firewall.** Keycloak is `172.30.0.30` on `edge` and `172.29.0.12` on `data`; the
   backend (and the frontend, F.3) call it `keycloak-edge`, an alias on `edge` only (the service
   name resolves to the `data` address, which `from_data` drops for the backend; Deployment item 3).
   `from_edge` admits Caddy, the backend and the frontend address to port 8080 only (9000 stays
   closed); `from_data` admits Keycloak to PostgreSQL 5432 only. SMTP goes to Resend's relay
   (question Q-A03, AUTH_PLAN D-A19 to D-A26, 2026-12-12: `smtp.resend.com:465`, implicit TLS, on
   the beta and staging, never production; staging in verification windows only): the overlay `deploy/compose.smtp.yml`
   adds network `kc-egress` (`172.32.0.0/24`, `hr-kc-egress`, Keycloak `172.32.0.30`;
   `172.31.0.0/24` is the backup network of R8.5) and the vault file of the relay's key only when
   `KEYCLOAK_SMTP_ENABLED=true`, and `from_kc_egress` allows TCP 465 only to public addresses.
   Keycloak's image trusts no eMudhra root and blocks the cross-certified eMudhra intermediates
   (D-A21), and `deploy.sh` refuses SMTP on production and until the maintainer approves
   the re-reviewed Trivy exception (approved on 2026-12-12). Without SMTP (the beta until it is enabled) email
   verification and password reset cannot complete, "Forgot password" is off, and the runbook's
   procedure for marking a known user's email as verified is Accepted (maintainer, 2026-12-12).
6. **Local stack.** `docker-compose.yml` runs the same image with the local realm file
   (`config/keycloak/hookrelay-realm.local.json`, `verifyEmail` false, `http://localhost:3001`)
   on `127.0.0.1:8180`, issuer `http://localhost:8180/realms/hookrelay`.

**Evidence.** `KeycloakRealmImportE2ETest` (discovery and S256, no code without a code challenge,
unregistered redirect refused, import skipped on a second start, `client_secret_basic` + PKCE code
exchange with `sub`, `aud` `hookrelay-api` and `azp`, `client_secret_post` without PKCE refused,
only `hookrelay-dashboard-profile` applied); the live smoke of `scripts/verify-compose-prod.py`
(discovery through Caddy, 404 for the admin console, the master realm and metrics, forwarded-header
injection without effect, no credential in the access log, no password in a container log with
`log_statement=all`, the two cross-database `psql` refusals, `configure-realm.sh` twice, the
machine API with Keycloak stopped); `scripts/check-keycloak-realm.py` and its tests; the restore
drill with `--keycloak-image`; 1,000 scripted logins (Authorization Code + PKCE + client secret)
against the local stack under a 1,024 MiB limit: about 480 MiB before and 600 MiB after, no failure.

**Cross-links (step A.9, 2026-12-06).** The tokens of this realm are validated by [ADR-029](#adr-029-console-api-authentication--spring-security-resource-server-beside-default-deny-api-key-admission); its Admin REST API serves account deletion ([ADR-032](#adr-032-account-deletion-and-organization-deactivation)); authorization stays in HookRelay ([ADR-030](#adr-030-organizations-memberships-roles-and-the-console-permission-model)). Step A.9 proved the realm end to end against the pinned image (Authorization Code with PKCE, `iss` stays the public URL on the backchannel host, refresh-token rotation, RP-initiated logout, brute-force lockout, key rotation, a restart keeping keys and sessions): [verification/phase-a-identity.md](verification/phase-a-identity.md).

## ADR-029: Console API authentication — Spring Security resource server beside default-deny API-key admission

**Status.** Accepted. Written by step A.2 of [AUTH_PLAN.md](AUTH_PLAN.md) (2026-12-05), with
decision D-A16 (question Q-A14, approved 2026-12-05: `StrictHttpFirewall` stays at its defaults)
and the beta-only transport decision D-A18. Configuration: [configuration.md](configuration.md#console-api);
meters: [observability.md](observability.md#console-authentication).

*Context.* ADR-016 chose servlet filters without Spring Security for the machine API and planned Spring Security for dashboard users (decision D-07). The dashboard's BFF calls the backend with Keycloak access tokens (ADR-028). Bearer-token validation (JWKS retrieval and caching, signature algorithms, issuer, audience, time checks) is security-critical code that the Spring Security project maintains and tests.

*Decision.* Add `spring-boot-starter-security-oauth2-resource-server` (Spring Boot 4 name; Spring Security 7.1.2 managed by the Boot 4.1.2 BOM). Two filter chains: `/v1/console/**` requires a JWT that is RS256-signed by the realm's JWKS, has issuer `hookrelay.console.oidc.issuer`, audience `hookrelay-api`, `azp` `hookrelay-dashboard`, `typ` `Bearer`, a non-null `iat`, a valid lifetime within 30 s skew, and a subject; every other path is passed through with Spring Security's headers, sessions and CSRF disabled, and keeps the `X-Api-Key` admission filter of ADR-016, which no longer authenticates console paths and accepts a console path only in canonical form (no `;`, `%` or dot segment in the raw URI). Spring Security's `StrictHttpFirewall` stays at its defaults for every request; a deliberate machine-API contract change follows: a non-canonical path that the admission filters let through (for example `/v1;x/events` with a valid key) is now answered 400 "Request path is not acceptable" with the existing problem body (written by a `RequestRejectedHandler`), where it used to be resolved and served; the project request allowance has already been charged for such a request. CSRF protection is disabled on the console chain because it accepts no cookie. JWKS keys come from a Nimbus `JWKSourceBuilder` source with a 5-minute cache, rate limiting at most two fetches per 30-second interval (Nimbus semantics: one spare fetch for key rotation), refresh-ahead caching disabled (no background executor), and a 1-hour outage tolerance, fetched with the JDK HTTP client (no `RestTemplate`). Console thread-locals (`ConsoleContext`, `TenantContext`, MDC `userId`) are cleared by a servlet filter's `finally` block, because `HandlerInterceptor.afterCompletion` does not run for an interceptor whose `preHandle` threw. Every console bean is conditional on `hookrelay.console.enabled`. Console responses carry exactly `Cache-Control: no-store` (Spring Security's cache-control writer is disabled on the console chain). Users are provisioned monotonically by `iat` on first and subsequent use from the token (subject, email, verification flag, name, `email_claims_iat`) so newer matching tokens still advance `email_claims_iat`, older tokens cannot restore an earlier email or verified flag, and rare same-second `iat` claim conflicts break ties against live Keycloak (failing closed on `email_verified` if unreachable). New console errors use typed problem URIs `urn:hookrelay:problem:<slug>` (decision D-A13); existing responses keep `about:blank`. The console is off unless `hookrelay.console.enabled=true`, and Caddy answers 404 for `/v1/console/*` on the public API host, so only the BFF on the internal network reaches it. Internal console and Keycloak transport follows the beta-only risk decision D-A18.

*Consequences.* Spring Security joins the runtime classpath (admission record in `docs/dependency-review.md`); its default headers apply to console responses only, and its firewall to every request (the `;`-path contract change above, documented in `docs/openapi.yaml`). Console request bodies are buffered up to the 264 KiB cap by `RequestBodySizeLimitFilter` before the token is checked, the reverse of D-07's order for machine routes; this is accepted because only the BFF on the internal network reaches the console. Two credentials coexist without exchange: an API key never opens a console route and a token never opens a machine route (tested). JWKS retrieval is a network call outside any database transaction; an unreachable Keycloak fails console requests closed (401) once a token's key is not cached. A future public user API (for a CLI) would need its own client and audience and a review of the Caddy block.

**Implementation notes (step A.2, verified against the resolved Spring Security 7.1.2, nimbus-jose-jwt 10.9.1 and Caddy 2.11.9 sources or images).**

1. **Chains.** `ConsoleConfiguration` (conditional on `hookrelay.console.enabled`) declares the
   `@Order(1)` chain for `/v1/console` and `/v1/console/**`: OAuth 2.0 resource server with the
   console `JwtDecoder` and `ConsolePrincipalConverter`, stateless, CSRF, request cache, anonymous,
   form login, HTTP Basic and logout off; headers with Spring's cache-control writer and the
   `X-XSS-Protection: 0` writer off and one `Cache-Control: no-store` static writer, so console
   answers carry exactly `Cache-Control: no-store`, `X-Content-Type-Options: nosniff` and
   `X-Frame-Options: DENY`. The default chain (`SecurityConfiguration`, `@Order(2)`, every request)
   is a `DefaultSecurityFilterChain` without filters: no header, session, CSRF or exception
   handling, so machine answers are byte-for-byte as before apart from D-A16. Spring Boot registers
   the same `springSecurityFilterChain` in the management child context; the management port's
   readiness, liveness and Prometheus answers are unchanged (`ManagementPortSecurityIntegrationTest`).
   `UserDetailsServiceAutoConfiguration` backs off (no generated password is logged).
2. **Filter order.** `RequestIdFilter`, `RequestContextCleanupFilter` (`HIGHEST_PRECEDENCE + 6`),
   `ApiKeyAuthenticationFilter` (`+ 10`), `RequestBodySizeLimitFilter` (`+ 20`), then
   `springSecurityFilterChain` (−100, after every `HIGHEST_PRECEDENCE`-relative filter). With the
   console enabled the admission filter passes a canonical console path on uncounted and rejects a
   raw console URI containing `;` or `%` (or one that differs from the resolved path) with its 400.
3. **Failures.** `BearerTokenAuthenticationFilter`'s default failure handler rethrows
   `AuthenticationServiceException` (a JWKS outage would be a 500); an object post-processor sets
   `AuthenticationEntryPointFailureHandler.setRethrowAuthenticationServiceException(false)`, so every
   token failure reaches `ConsoleAuthenticationEntryPoint` (401, `Bearer realm="hookrelay-console"`,
   with `error="invalid_token"` when a token was presented). The firewall's
   `RequestRejectedException`, including the lazy header and parameter checks of
   `StrictFirewalledRequest` inside the console chain, reaches `PathRejectedRequestHandler` (400,
   problem body, `Cache-Control: no-store`); a lazy header rejection on a machine route surfaces in
   Spring MVC and is mapped by `ApiExceptionHandler` to 400 "Request header or parameter is not
   acceptable" without a cache header, as the machine 400 is documented.
4. **Tokens.** `MappedJwtClaimSetConverter` fills a missing `iat` with `exp` minus one second, so a
   Nimbus claims-set verifier refuses a token without a raw `iat` before conversion.
   `JwtTimestampValidator` allows a missing `exp` by default; the console validator sets
   `setAllowEmptyExpiryClaim(false)`. Claim predicates take raw values, so an unexpected JSON type is
   a rejection, not a `ClassCastException`.
5. **Keys.** `JWKSourceBuilder.create(url, retriever).cache(ttl, readTimeout).refreshAheadCache(false)
   .rateLimited(interval).outageTolerant(tolerance).retrying(false)`; all values in milliseconds;
   `build()` throws when the TTL is not greater than the interval, which the binding refuses first.
   The retriever (`DefaultResourceRetriever`: connect and read timeouts, 64 KiB, no proxy, no
   redirect) also accepts `file:` URLs, so the binding allows only `http` and `https`. Since
   2026-12-11 (finding R9.1-D3) `BoundedUnknownKidJwkSource` replaces the builder's outer
   `JWKSetBasedJWKSource` around that chain: the refetch for an unknown `kid` runs as one shared
   task on a virtual thread, and the request waits for it at most `jwks-unknown-kid-wait` (100 ms)
   before the console's 401; the first fetch and the post-TTL refresh stay on the request thread.
6. **Caddy.** Caddy 2.11.9 matches `path_regexp` against the unescaped, cleaned path: with the
   pinned image `/v1;x/console/me`, `/v1/console;x/me`, `/v1/%63onsole/me`, `/v1%3Bx/console/me`,
   `/v1/./console/me` and doubled slashes all answered 404, so the expression needs no
   percent-encoded variant.
7. **Deviations from the plan's text.** The issuer and JWKS URI bind as text and are validated as
   URIs (Boot leaves an empty `URI` unbound, which `ignoreUnknownFields = false` refuses);
   `AuthoritativeUserClaimsLookup.lookup` also receives the access token (the userinfo request needs
   it); the userinfo endpoint is the JWKS URI's `userinfo` sibling (Keycloak's layout); the problem
   components `ConsoleForbidden` and `EmailNotVerified` enter `docs/openapi.yaml` with the first
   operation that answers them (A.3), because the contract test requires every component to be
   used and proven; the A.8 thread-local case is not added as a disabled test (the build fails on
   skipped tests) and is listed for A.8 instead.

**Amendment (step A.8 of [AUTH_PLAN.md](AUTH_PLAN.md), 2026-12-06).** Step A.8: every console
operation documents 429 `urn:hookrelay:problem:console-rate-limited`; the console-scheme
every-operation 429 proof covers it; console requests are never charged by the project request
allowance. The proof is
`ConsoleRateLimitHttpIntegrationTest#givenEveryConsoleOperation_whenQuotaExhausted_then429Documented`
(all 40 console operations, against the `ConsoleRateLimited` component with `Retry-After` and
`Cache-Control: no-store`), registered only for the `consoleBearer` scheme; the API-key scheme's
429 proof (`givenExhaustedProjectQuota_whenCallingEveryOperation_then429Documented`) calls only the
machine operations. The console replay mirror answers the replay quota's 429 (`RateLimited`) as a
problem alternative of the same status.

**Cross-links (step A.9, 2026-12-06).** Authorization after this authentication: [ADR-030](#adr-030-organizations-memberships-roles-and-the-console-permission-model); the identity provider: [ADR-028](#adr-028-dashboard-identity--keycloak-authenticates-hookrelay-authorizes). Step A.9 verified the decision's claim checks with real Keycloak tokens (`typ` `Bearer`, `aud` `hookrelay-api`, `azp`, `sub` equal to the Admin REST API user ID), the unknown-`kid` refresh after a realm key rotation, and both live claim lookups (userinfo and the Admin REST API) answering from Keycloak's current state: [verification/phase-a-identity.md](verification/phase-a-identity.md). Alert `HookRelayConsoleJwksFetchFailing` watches the JWKS source.

## ADR-030: Organizations, memberships, roles and the console permission model

**Status.** Accepted. Written by step A.3 of [AUTH_PLAN.md](AUTH_PLAN.md) (2026-12-05), with the
approved defaults of 2026-12-05 (at most 5 owned organizations and 100 memberships per user).
Operator procedures: [identity-operations.md](identity-operations.md); configuration:
[configuration.md](configuration.md#console-api); meters:
[observability.md](observability.md#console-authentication).

*Context.* Dashboard users need shared access to an organization's projects with different levels of authority. Keycloak authenticates them (ADR-028); authorization data must sit next to the tenant data it protects so every query can join it, and so it is backed up, restored and audited with it.

*Decision.* Four fixed roles per membership (owner, admin, developer, viewer) map to a fixed set of permissions in code (`Role.permissions()`), restated in `docs/AUTH_PLAN.md` Section 6 and in a parameterized test. Membership changes follow a rank rule: owners may change anyone; admins may manage only developers and viewers and grant only those roles. Members may lower their own role and leave; raising one's own role is refused. An organization that has an owner keeps at least one: the service checks it under the organization row lock and a deferred constraint trigger on `organization_memberships` enforces it at commit; the trigger itself first locks the organization row, so two concurrent demotions cannot both pass (no write skew), and the lock is consistent with the lock order below. Every console mutation's first organization lock is the organization row with `deactivated_at IS NULL`, re-checked inside the transaction, so a deactivation between authorization and mutation turns the mutation into a 404. Every console route declares `@ConsolePermission` with an organization or project scope; a route without it stops start-up. The interceptor resolves the path's organization or project ID only through a membership of the token's user (one SQL statement) and binds the IDs it returns; anything else is 404. Project-scoped console requests set the existing `TenantContext`, so existing services run unchanged. Roles are never cached across requests. Lock order: action-limit row (A.8), user row, SHA-256 normalized-email advisory lock during invite creation and verified-account deletion (A.4/A.7), organization rows by ascending ID, membership rows, project rows (and `billing_accounts` in Phase B); `organizations`, `projects` and `users` rows are locked `FOR NO KEY UPDATE`, so foreign-key checks on the ingestion path (`FOR KEY SHARE`) never wait for a console mutation. Invitations (A.4) are email-bound single-use links that grant at most the inviter's manageable roles. An owner move checks both OLD and NEW organization IDs at commit, with the affected organization locks acquired in ascending ID order.

*Consequences.* One extra indexed query per console request. Custom roles, per-project roles and resource-level ACLs are out of scope; adding them means changing the enum, the matrix test and the plan together. Legacy organizations without members are reachable only through API keys until an operator assigns an owner (`docs/identity-operations.md`).

**Implementation notes (step A.3, verified against the resolved Spring Framework 7.0.10 and
Spring Boot 4.1.2 classes and PostgreSQL 18.7).**

1. **Schema.** `V27__projects_organization_unique.sql` adds `uq_projects_organization_id UNIQUE
   (organization_id, id)`, the target of ADR-031's composite foreign key.
   `V28__organizations_memberships_audit.sql` adds the creator and deactivation columns to
   `organizations`, the table `organization_memberships` (primary key `(organization_id, user_id)`,
   lower-case role CHECK, indexes `(user_id, organization_id)` and `(organization_id, created_at,
   user_id)` for the member pages), the last-owner trigger and the audit table of ADR-031. The
   migration header states the locks taken (ADR-027).
2. **Last-owner trigger.** `trg_organization_has_owner` is a `DEFERRABLE INITIALLY DEFERRED`
   constraint trigger `AFTER UPDATE OF role, organization_id OR DELETE`, `FOR EACH ROW WHEN
   (OLD.role = 'owner')`. Its function locks the OLD and (for an update) NEW organization rows `FOR
   NO KEY UPDATE` in ascending ID order and then raises `check_violation` (SQLSTATE 23514) with
   `CONSTRAINT = 'ck_organization_has_owner'` when an affected active organization has no owner; a
   deactivated organization may lose its owners (A.7). Under READ COMMITTED the second of two
   concurrent demotions waits for the first one's lock, and its next query takes a new snapshot that
   sees the first demotion, so it raises. Red-first evidence: with the `PERFORM ... FOR NO KEY
   UPDATE` line removed, both concurrent demotions committed in the first round; with a check of the
   role only, moving the sole owner to another organization committed.
3. **Commit-time failure.** Spring Boot 4.1.2 auto-configures a `JdbcTransactionManager`, which
   translates an exception thrown by `COMMIT` with the data source's exception translator, so the
   deferred violation arrives as a `DataIntegrityViolationException` with SQLSTATE 23514
   (`MembershipRepositoryIntegrationTest`). The PostgreSQL driver is a runtime-only dependency, so
   the application cannot read the constraint name from the driver's server message without a new
   compile dependency; the trigger's message therefore names the constraint too, and
   `ApiExceptionHandler` answers 409 `last-owner` only for SQLSTATE 23514 with that name in the
   message. Every other integrity violation stays a 500.
4. **Permission model.** The leaf package `com.hookrelay.console` holds `Permission` (the 19
   permissions of Section 6.1), `Role` (`rank()`, `permissions()` as a fresh `EnumSet`,
   `databaseValue()` lower case, `fromDatabase` failing closed without echoing the stored value),
   `@ConsolePermission` (`value()` defaults to `ORG_READ`, which the `AUTHENTICATED` scope ignores),
   and the interfaces `ConsoleMutationGuard` and `ConsoleMembershipQuery`, implemented in
   `organization`, so `auth` (`GET /v1/console/me`) and the feature packages of A.5 and A.6 need no
   import of `organization`. `ConsoleCaller` carries the authorized organization, project, role and
   the route's permission.
5. **Interceptor.** `ConsolePermissionInterceptor` runs after `ConsoleUserInterceptor` on
   `/v1/console/**`. A selector that is not a canonical UUID is a 400 with the existing
   type-mismatch detail. The organization statement is `SELECT m.role FROM organization_memberships m
   JOIN organizations o ON o.id = m.organization_id AND o.deactivated_at IS NULL WHERE
   m.organization_id = ? AND m.user_id = ?`; the project statement joins `projects` the same way
   (Section 5.6). No row is a 404 with a fixed detail ("Organization not found", "Project not
   found"), a role without the permission a 403 `urn:hookrelay:problem:insufficient-role`; both are
   counted (`forbidden`, `not_found`). `ConsolePermissionCoverageValidator` (a
   `SmartInitializingSingleton`) inspects every `RequestMappingHandlerMapping` handler with a
   `/v1/console` pattern: the annotation must be present, every pattern of an `ORGANIZATION` or
   `PROJECT` route must contain its path variable, an `AUTHENTICATED` route must not contain either,
   and `@AllowUnverifiedEmail` is allowed only on `GET` and `DELETE /v1/console/me`.
6. **Mutations.** `OrganizationMutationGuard.lockForCaller` requires an active transaction and the
   organization the interceptor authorized, runs `SELECT 1 FROM organizations WHERE id = ? AND
   deactivated_at IS NULL FOR NO KEY UPDATE` (no row: 404), re-reads the caller's membership (none:
   404) and applies the route's permission again (lacking: 403). Creating an organization first locks
   the acting user's ACTIVE row `FOR NO KEY UPDATE`, then counts the active organizations the user
   owns and the user's memberships of active organizations (409
   `urn:hookrelay:problem:organization-limit-reached` with the details "Organization limit reached"
   and "Membership limit reached"). Role changes and removals lock the target membership `FOR
   UPDATE` after the organization, apply `RoleChangePolicy` (another member additionally needs
   `MEMBER_MANAGE`), check the owner count, write, and record exactly one audit row; the same role
   again is a 200 without a write. The member routes carry `MEMBER_READ`, so self-leave needs only
   the membership.
7. **Build rule.** `verifyImportHygiene` encodes the "must not depend on" column of Section 5.11
   for production sources: `console` imports only `common` and `console`; `auth` imports neither
   `organization`, `endpoint` nor `delivery`; `project`, `endpoint`, `delivery` and `event` do not
   import `organization`. Three deliberate violations were each rejected before they were removed.
8. **Deviations from the plan's text.** The trigger message names the constraint (note 3).
   `ConsoleCaller` also carries the route's permission, so the guard can re-apply it under the
   lock. A `ProjectNotFoundException` (404 "Project not found") exists for the project scope, which
   no route of this step uses yet. The routes whose 403 is a role refusal document one
   `ConsoleForbidden` response whose description also covers the unverified-email case (OpenAPI
   lists one response per status). Membership counts consider active organizations only. The
   operator lookup of `docs/identity-operations.md` also requires a verified email address. Cleanup
   in the A.2 console tests uses `TRUNCATE users CASCADE`, because the new foreign keys reference
   `users`. The retention rule is R8, not R6 (note 4 of ADR-031).

**Evidence.** `RoleTest` (Section 6.2 restated row by row), `RoleChangePolicyTest` (64 changes and
16 removals derived from the rank rule's text, the 16 self cells restated), the coverage validator
and interceptor unit tests, `OrganizationMutationGuardTest`, `MembershipServiceTest`,
`OrganizationServiceTest`, `MembershipRepositoryIntegrationTest` (trigger, owner move, the
two-transaction race 20 times without an explicit lock, ownership transfer, the translated commit
failure), the HTTP tests `OrganizationConsoleHttpIntegrationTest`,
`MemberConsoleHttpIntegrationTest` and `ConsolePermissionMatrixHttpIntegrationTest` (Section 6.3 as
44 route-and-role cases, and every organization-scoped route with another organization's IDs
answering 404 with unchanged row counts), and the deactivation race through a spy on
`ConsoleAccessService`.

**Amendment (step A.4, 2026-12-06).** Invitations (step A.4): single-use, 256-bit tokens stored as
SHA-256, valid for 7 days (APPROVED 2026-12-05), bound to the invited email and accepted only by a
user whose Keycloak-verified email is equal; delivered as a URL fragment shown once to the inviter
(no email in Phase A); every invalid state answers the same 404; creation serializes on a SHA-256
normalized-address advisory lock and rejects addresses with a verified `DELETION_PENDING` account
(cleared again once deletion is finalized). Replacing an open invitation of the same address and
revoking one apply the same rank rule to the existing invitation's current role (an admin may
neither replace nor revoke an owner or admin invitation, and the old invitation stays unchanged),
and acceptance re-checks the user's `ACTIVE` status under the user row lock, also for a repeat by
the user who accepted. The invitation flows are drawn in
[diagrams 7.7 to 7.10](diagrams/07-identity-and-console.md#77-inviting-a-person).

**Implementation notes (step A.4, PostgreSQL 18.7).**

1. **Schema.** `V29__organization_invitations.sql` creates `organization_invitations` exactly as
   the plan's E: the token's lower-case hex SHA-256 (`uq_invitation_token`), at most one open
   (neither accepted nor revoked) invitation per organization and normalized address
   (`uq_invitation_open_email`), expiry after creation, at most one outcome, and each outcome with
   its user; `idx_invitations_org_created` serves the list, `idx_invitations_closed` (on
   `coalesce(accepted_at, revoked_at, expires_at)`) retention rule R9, `idx_invitations_open_address`
   the address lookup of step A.7. Nothing references its rows, so they are locked `FOR UPDATE`.
2. **Tokens.** `InvitationTokens.generate` draws 32 bytes from `SecureRandom` and returns `hri_`
   and their unpadded base64url form (47 characters); only `hash` (hex SHA-256 of the whole token)
   is stored. The token travels only in the accept link
   `<hookrelay.console.dashboard-base-url>/invitations/accept#token=…`, which since step E3 is
   emailed to the invited address and no longer returned (see the amendment below); the request,
   response and service records redact it from `toString()`, and the acceptance looks it up by an
   equality on the unique hash.
3. **Creation** (one transaction): `pg_advisory_xact_lock` on the address key
   (`InvitationAddressLock`: the first eight bytes, big-endian, of SHA-256 over the normalized
   address's UTF-8 bytes, as a signed 64-bit value), then `OrganizationMutationGuard.lockForCaller`
   (organization row `FOR NO KEY UPDATE`, role re-read), `RoleChangePolicy.mayChange(actor,
   VIEWER, role, false)`, a fresh statement for a verified, deletion-confirmed `DELETION_PENDING`
   user with the address (409 `invitation-address-unavailable`), an `ACTIVE` member with the address
   (409 `already-member`), the open invitation of the address `FOR UPDATE`
   (`RoleChangePolicy.mayRemove(actor, its role, false)`, else 403 with it unchanged; otherwise
   revoked with an `INVITATION_REVOKED` row whose details are its role and the reason `replaced`),
   the count of open invitations with `expires_at > now()` (409 `about:blank` "Too many pending
   invitations" at `max-pending-per-organization`, which rolls the revocation back), the insert with
   `expires_at = now() + ttl` and `INVITATION_CREATED` with the role only. Creation never locks a
   user row, so it cannot deadlock with step A.7's deletion, which locks the user row before the
   address.
4. **Acceptance** (one transaction): the user row `FOR NO KEY UPDATE` (not `ACTIVE`: 401
   `console-authentication-required` through `ConsoleUserInactiveException`; address not verified
   under the lock: 403 `email-not-verified`), the token's organization without a lock, the active
   organization row `FOR NO KEY UPDATE`, the invitation `FOR UPDATE`; the same 200 for the user who
   accepted it while that user is still a member; one `InvitationInvalidException` (404
   `invitation-invalid`, fixed detail) for an unknown token, a deactivated organization, someone
   else's acceptance, a repeat by a user who has left since, a revocation, `expires_at <= now()`
   and an inviter who, read under the organization lock, is no longer a member or no longer holds
   a role that may grant the invitation's role (`RoleChangePolicy.mayInvite`); then the address
   comparison with the locked row (403
   `invitation-email-mismatch`, the invitation stays open), an existing membership (409
   `already-member`) and `memberships.max-per-user` (409 `organization-limit-reached`, "Membership
   limit reached"). The membership's `created_by_user_id` is the inviter;
   `INVITATION_ACCEPTED` and `MEMBERSHIP_ADDED` name the accepting user and the role.
5. **Revocation and list.** `DELETE` locks the organization, then the open invitation of the
   organization `FOR UPDATE` (absent: 404 "Invitation not found"), applies `mayRemove` to its role
   and updates it with the open-row predicate. `GET` pages the open invitations newest first by
   `(created_at, id)` with a `KeysetCursor` bound to `("invitations", organizationId)`; the status
   is `PENDING` or `EXPIRED` by the database clock at the read and is never stored.
   **The creator's authority** (PR #48 review): an invitation grants its role with its creator's
   authority. Under the organization lock already held, removing or leaving a membership revokes
   every open invitation the member created in that organization (`INVITATION_REVOKED`, actor the
   caller, reason `creator-removed`), lowering a role revokes the ones the new role may not grant
   (reason `creator-role-lowered`), and account deletion revokes the deleting user's invitations in
   every organization it leaves (actor SYSTEM, reason `creator-deleted`); acceptance repeats the
   check (item 4), so an invitation sent before a removal or demotion cannot restore the role.
6. **Address syntax.** The address is trimmed, 3 to 320 characters of printable ASCII without
   white space, with exactly one `@` that is neither first nor last and none of the header
   characters `,;<>"()[]\:` (since the invitation email, the shape `EmailAddresses` mails to;
   such an address answers 400 `invalid-request`), and lower-cased with `Locale.ROOT` (the plan's
   subset of an RFC 5322 addr-spec). Non-ASCII addresses are refused:
   Java's and PostgreSQL's lower-casing agree on ASCII only, and the column's CHECK compares with
   `lower()`.
7. **Configuration.** `hookrelay.console.invitations.ttl` (7 days, 1 h to 30 d),
   `.max-pending-per-organization` (50, 1 to 1,000) and `hookrelay.console.dashboard-base-url`
   (`HOOKRELAY_DASHBOARD_BASE_URL`, local default `http://localhost:3001`; an absolute `http` or
   `https` URI without user information, query or fragment, stored without a trailing slash).
   Under `prod`, rule CFG-15 (the plan's CFG-AUTH-DASHBOARD-URL) requires `https://` with a host
   when the console is enabled; `deploy/compose.prod.yml` sets
   `https://${HOOKRELAY_DASHBOARD_HOST}`, which `scripts/verify-compose-prod.py` checks.
8. **Retention.** Rule R9 (`RetentionRule.CLOSED_INVITATIONS`, after R8) deletes, in batches
   through `idx_invitations_closed`, invitations accepted, revoked or expired more than 30 days ago
   (`RetentionStore.CLOSED_INVITATION_AGE`, fixed by the plan, not a setting); a pending
   invitation's expiry lies ahead, so it is never selected.
9. **Contract.** One status of an operation can carry more than one problem type (for example 409
   `already-member`, `invitation-address-unavailable` and "Too many pending invitations"): the
   response references the first component and the operation's `x-problem-alternatives`
   extension lists the others; `OpenApiContract` checks a body of another type against the listed
   component with that example's type, and `OpenApiContractTest` requires a proving test per
   alternative.

**Evidence (step A.4).** `InvitationTokensTest`, `InvitationAddressLockTest`,
`InvitationServiceTest` (lock order, rank rule on the new and the replaced role, every refusal
without a write), `InvitationConsoleHttpIntegrationTest` (the plan's J list, including the
address-lock wait observed in `pg_stat_activity`, the acceptance waiting on the user row while a
deletion commits, six concurrent acceptances, the identical 404 bodies and the token absent from
every other response and from the captured log), `ConsolePermissionMatrixHttpIntegrationTest` (the
four invitation routes as 24 route-and-role cases; cross-tenant 404 with the foreign invitation
unchanged), `RetentionStoreIntegrationTest` and `RetentionPlanIntegrationTest` (R9),
`ProductionConfigurationGuardTest` (CFG-15) and the OpenAPI proofs.

**Implementation notes (step A.6, 2026-12-06; no amendment, the decision is unchanged).** The
console mirrors of the machine project routes apply this ADR's permission model to the existing
endpoint, subscription, event and delivery operations.

1. **Mirrors.** `ConsoleEndpointController`, `ConsoleEndpointSubscriptionController`,
   `ConsoleEventController`, `ConsoleDeliveryController` and `ConsoleDeliveryReplayController`
   (in `endpoint.api`, `event.api` and `delivery.api`, conditional on the console) declare their
   machine twin's parameters and then run the twin's handler method, so binding, validation,
   services, SQL, bodies and problems are the twin's and cannot drift. The project is the one
   `ConsolePermissionInterceptor` set in `TenantContext`; the `projectId` path variable is the
   interceptor's only. 18 operations: every machine operation except `POST /v1/events`.
2. **Lock and audit through listeners.** `endpoint.application.EndpointMutationListener` and
   `delivery.application.DeliveryMutationListener` (the dependency-inversion pattern of ruling
   X-09) are called by `EndpointService`, `EndpointSubscriptionService` and `DeliveryStore.replay`
   inside their existing transactions: `before...` as the first statement (an endpoint deletion
   calls it after its two `SET LOCAL` timeouts, which then bound the organization lock too), `on...`
   after the row change, only when a row changed. `organization.application.ConsoleAuditMutationListeners`
   implements both; for a console caller it takes `ConsoleMutationGuard.lockActiveOrganizationOfProject`
   (the first organization lock, re-checking membership and permission), then the project row
   `FOR KEY SHARE`, and writes one `organization_audit_events` row; for a machine request it does
   nothing. The key-share lock is the one the audit row's composite foreign key
   `fk_org_audit_project` takes at the insert; taken first, it closes a deadlock that a machine
   `POST /v1/endpoints` (project row `FOR UPDATE`, then waiting for the console change's endpoint
   row in the active-URL unique index) formed with a console deletion or URL change of the same URL
   (reproduced: the machine request was the victim, 503). Since the second ADR-019 amendment of
   2026-12-15 the creation locks the project row `FOR NO KEY UPDATE`, which the
   audit row's key-share lock does not conflict with, so that cycle cannot form any more; the
   pre-lock stays as the lock order of AUTH_PLAN section 5.6. With the console
   disabled, `config.MutationListenerDefaults` declares no-op listeners instead (keyed on
   `hookrelay.console.enabled`, not on `@ConditionalOnMissingBean`, whose outcome depends on the
   processing order of non-auto-configuration classes). `verifyImportHygiene` allows
   `organization` to import only these two interfaces from `endpoint` and `delivery`.
3. **Audit details.** `ENDPOINT_*` carry none (a URL can hold secrets); `SUBSCRIPTION_ADDED` and
   `SUBSCRIPTION_REMOVED` target the endpoint with `{"eventType": ...}` in the form of
   `common.EventTypes` (up to 128 characters); `DELIVERY_REPLAYED` targets the delivery with
   `{"cycleNumber": "<n>"}`. Idempotent no-ops (enable an enabled endpoint, disable a disabled
   one, subscribe an existing subscription, a replay repeat) write none.
4. **Quotas.** Console requests never pass the API-key filter, so the project request quota
   (`ProjectRateLimiter`) is not charged; a console replay is charged by the project's replay quota
   (ADR-020), shared with the machine client. The secret-rotation action quota joins in step A.8,
   charged in `beforeMutation` before the organization lock.
5. **Contract.** Each mirror documents the twin's parameters, request body, success schemas and
   statuses, plus 403 and, where the twin has none, 404 (the project selector), and without the
   project quota's 429 (the replay mirror keeps its replay-quota 429). Its problems are the console
   counterparts of the twin's components (`ConsoleBadRequest`, `ConsoleNotFound`, the new
   `ConsoleConflict` and `ConsoleUnsupportedMediaType`, `ConsoleInternalError`), because every
   console response carries `Cache-Control: no-store`, which the machine components do not
   declare. `OpenApiContractTest.givenMirroredOperations_whenComparedWithTwins_thenSameStatusesDocumentedPlus403`
   enforces it. A path value that needs percent-encoding is refused by step A.2's canonical check
   with the 400 "Request path is not acceptable" before a mirror runs.

**Amendment (step A.8, 2026-12-06).** Console rate limits (step A.8): every console request is
charged once to its user's fixed window (`hookrelay.console.rate-limit.requests` per
`window-seconds`, default 600 per 60 s) after the user is resolved and before the permission check,
and seven actions have a quota of their own per authenticated subject: `organization-create` (user,
5 per 24 h), `invitation-create` (organization, 30 per hour), `invitation-accept` (user, 20 per
hour), `api-key-create` (project, 30 per hour), `endpoint-secret-rotate` (project, 30 console
rotations per hour; machine rotations are not charged), `account-delete` (user, 3 per 24 h) and
`organization-deactivate` (organization, 3 per 24 h); `checkout-start` (organization, 10 per hour)
is defined now for Phase B's checkout creation (`docs/BILLING_PLAN.md` B.5), which charges it, and
the other billing actions (`spend-cap-change`, `trial-start`, `subscription-cancel`,
`plan-change`) are added by the billing steps that charge them. All values are APPROVED
2026-12-05 (question Q-A10) and configuration-only. `invitation-accept`, `account-delete` and
`checkout-start` are charged on attempt, in their own statement committed before the operation's
transaction (failed token guesses count, a sole owner's refused deletions count before the
Keycloak lookup they would repeat, and no request holds two pool connections); every other action is charged as
the first statement inside the operation's transaction, before the user and organization locks,
and only counts when the operation commits. A request or action beyond its limit is 429
`console-rate-limited` with `Retry-After`; a limiter that cannot reach the database is a 503, never
an admission.

**Implementation notes (step A.8, PostgreSQL 18.7).**

1. **Schema.** `V35__console_rate_limits.sql` creates `console_request_limits` (one row per user,
   foreign key to `users`) and `console_action_limits` (one row per action and subject, no foreign
   key because the subject is a user, an organization or a project; the action name is checked
   against `^[a-z][a-z-]{2,31}$`), exactly as the plan's E. Retention rule R10 deletes rows whose
   window ended more than one day ago (`RetentionStore.EXPIRED_CONSOLE_LIMIT_AGE`, fixed).
2. **Statement.** `auth.console.ConsoleRateLimiter` and `ConsoleActionLimiter` run the shape of
   `ProjectRateLimiter.acquire`: `WITH clock AS MATERIALIZED (SELECT clock_timestamp())` and one
   `INSERT … ON CONFLICT … DO UPDATE … WHERE window_end <= now OR count < limit RETURNING`; no
   returned row means refused, and the `Retry-After` is read from the row's `window_end`. Because
   `ON CONFLICT DO UPDATE` locks the conflicting row also when its `WHERE` is false, concurrent
   charges of one subject serialize on that row: 32 racing requests against a limit of three admit
   exactly three. Inside an operation's transaction the row lock is held until it ends, so one
   subject's limited operations run one at a time; the limiter's row is in its own table and is
   always the first lock of the operation (Section 5.6, "Combined order").
3. **Charging rule enforced.** `ConsoleAction` (in the leaf `console` package) records whether an
   action is charged on attempt; `ConsoleActionLimiter.acquire` throws `IllegalStateException` for a
   charge-on-attempt action inside a transaction and for a charge-on-success action outside one, so
   a misplaced charge fails instead of counting wrongly. `InvitationService.accept` charges, then
   runs the acceptance through a `TransactionTemplate` (sequential, not a nested `REQUIRES_NEW`).
   The secret-rotation charge runs in `ConsoleAuditMutationListeners.beforeMutation` for
   `ROTATE_SECRET` and a console caller only, inside `EndpointService`'s transaction before the
   organization lock.
4. **Request window.** `ConsoleUserInterceptor` charges after the user is resolved (an inactive
   user is 401 first) and before the verified-email rule, the permission interceptor and any
   context, so a 429 leaves nothing on the thread
   (`ConsoleContextLeakHttpIntegrationTest#givenRateLimitedConsoleRequest_whenNextRequestOnSameThread_thenConsoleContextEmpty`).
   `hookrelay.console.requests{outcome="rate_limited"}` counts each refusal of the request window
   (instead of `authenticated`) and of an action quota (after `authenticated`).
5. **Configuration.** The limits bind as `ConsoleProperties.rateLimit()`
   (`console.ConsoleRateLimitProperties`, not a separate `@ConfigurationProperties` class in
   `auth.console` as the plan's D names it: `hookrelay.console` refuses unknown keys, so a second
   binding of `hookrelay.console.rate-limit` would fail start-up). An unknown action key, a
   non-positive limit or window, or a value out of range fails start-up naming the property.
6. **Interplay with the existing limits.** With the defaults, `organization-create` (5 per 24 h)
   equals the owned-organization limit (5), so a user who owns five organizations created in the
   last day gets 429 before the 409 `organization-limit-reached`; the 409 still answers once the
   window ended, or for organizations created over more than a day.

**Amendment (step E3, 2026-12-12).** Invitations are delivered by email
(`docs/EMAIL_PLAN.md` E3, decisions D-E05, D-E12, D-E20, D-E39, D-E40, D-E51, D-E64). The 201 of
`POST …/invitations` no longer carries `acceptUrl`; the accept link exists only inside the two
encrypted messages that the creation queues in its own transaction through
`organization.application.InvitationMail`: the `INVITATION` email, due at once, and an
`INVITATION_REMINDER` due `hookrelay.notification.email.invitations.reminder-after` (72 h) later
when at least `reminder-min-remaining` (24 h) of the invitation would remain then. Both carry the
token's SHA-256 as `subject_fingerprint` and expire with the invitation at the latest; a create
that rolls back queues nothing, and a failure to queue rolls the invitation back. Every list item
gains `delivery`, the state of its newest `INVITATION` message read with the authorized
organization in the predicate. Creation is also charged to the inviter's
`invitation-email-user` quota (50 per 24 h, charge-on-success, right after `invitation-create`)
and, under the address's advisory lock after the pending limit, to the address's recipient caps
(invitation-kind emails sent or still due: 3 per organization and 10 across organizations per
24 h; the replaced invitation's cancelled messages do not count, its sent ones do); a cap answers
429 before a token is drawn. Every path that closes an invitation cancels its waiting messages in
the same transaction and wipes their content and fingerprint: revocation (`INVITATION_CLOSED`),
replacement (`TOKEN_REPLACED`), acceptance (the reminder), the creator-authority revocations of
removal, lowering and leaving, deactivation (`ORGANIZATION_DEACTIVATED`) and both offboarding
sweeps (`INVITATION_CLOSED` for the creator's, `RECIPIENT_DELETED` for the deleted invitee's).
`OrganizationEmailSendPolicy`, the send-time check of every claimed message, repeats the rule as a
backstop that also catches operator SQL: an invitation message is sent only while its invitation
is open, unexpired, of an active organization and still holds the fingerprinted token, and a
reminder only within the caps counting itself. With email enabled the context refuses to start
without this policy bean, and under `prod` the guard rule CFG-21 refuses
`hookrelay.console.enabled=true` with email explicitly disabled (D-E51). The dashboard resends
an invitation by repeating the create (no new route).

**Cross-links (step A.9, 2026-12-06).** Authentication: [ADR-029](#adr-029-console-api-authentication--spring-security-resource-server-beside-default-deny-api-key-admission); audit rows of every mutation: [ADR-031](#adr-031-human-actors-and-the-organization-audit-log); offboarding and the last-owner rule at deletion: [ADR-032](#adr-032-account-deletion-and-organization-deactivation). Coverage evidence for the permission matrix (all 40 console operations for all four roles, the running application's console mappings equal to the documented operations) and the cross-tenant tests (every console route): [verification/phase-a-identity.md](verification/phase-a-identity.md).

## ADR-031: Human actors and the organization audit log

**Status.** Accepted. Written by step A.3 of [AUTH_PLAN.md](AUTH_PLAN.md) (2026-12-05), with the
approved 400-day retention (2026-12-05). Reading the log by SQL:
[identity-operations.md](identity-operations.md#reading-the-organization-audit-log).

*Context.* Guarantee G17 requires auditable customer-facing mutations. Machine mutations are audited per feature with the acting API key (`endpoint_audit_events`, `delivery_replay_audit_events`, ADR-020). Console mutations have a user as actor, span several features and must be readable by the customer's owners and admins.

*Decision.* One append-only table `organization_audit_events` records every console mutation in the mutation's transaction: organization, optional project, actor type (USER, OPERATOR, SYSTEM) and user, action and target from Java enums, a bounded allowlisted `details` object (≤ 2,048 bytes, never secrets, tokens, raw keys, payloads or free text from requests), request ID and time. A trigger rejects UPDATE and DELETE except inside the retention job's transaction, which sets `hookrelay.audit_purge = 'on'`; rows are kept 400 days (APPROVED 2026-12-05). Existing machine audit tables stay; console actions on shared resources (replay through the console, A.6) record a user actor in those tables too (A.5 makes their actor columns accept a user).

*Consequences.* Audit writes add one insert per console mutation. Users are never hard-deleted while audit rows reference them; deleted users are anonymised (A.7) and appear as "deleted user". The trigger is a guard against application bugs, not against a database superuser.

**Implementation notes (step A.3).**

1. **Table.** `actor_type` USER requires `actor_user_id` and the other types forbid it
   (`ck_audit_actor`); `action` and `target_type` are upper-case identifiers by CHECK, their values
   come from `AuditAction` and `AuditTargetType`; `details` must be a JSON object of at most 2,048
   bytes. `(organization_id, project_id)` references `projects (organization_id, id)`, so a row can
   name only a project of its own organization (MATCH SIMPLE: no check when `project_id` is NULL).
   Indexes: `(organization_id, created_at DESC, id DESC)` for the console read and `(created_at)`
   for the purge.
2. **Writing.** `OrganizationAuditService.record` refuses to write outside an active transaction,
   takes the actor from `ConsoleContext` (USER) or an explicit OPERATOR or SYSTEM actor, the request
   ID from the MDC (dropped when longer than the column), and accepts only the keys of the action's
   allowlist (`AuditAction.detailKeys()`: `role` and `reason` for `MEMBERSHIP_ADDED`, `from` and
   `to` for `MEMBERSHIP_ROLE_CHANGED`, `role` for `MEMBERSHIP_REMOVED` and `MEMBERSHIP_LEFT`; no
   other action of this step has details) with lower-case token values of at most 64 characters, so
   no name, email address or other free text reaches the log. Keys are written in sorted order.
   `ORGANIZATION_CREATED` and `ORGANIZATION_RENAMED` store `{}` (names can be personal data).
3. **Reading.** `GET /v1/console/organizations/{organizationId}/audit-events` (`AUDIT_READ`: owners
   and admins) pages newest first by `(created_at, id)` with `common.pagination.KeysetCursor`
   bound to `("audit", organizationId, projectId or empty)`; the statement binds `organization_id`
   first and joins `users` for the actor's email (null once the user is gone).
4. **Retention.** Rule R8 of the retention job (R5.2; rules R1 to R7 existed) deletes rows older
   than `hookrelay.retention.organization-audit-age` (400 days, at least 90) in batches through
   `idx_org_audit_created`, each batch in its own transaction that first runs `SET LOCAL
   hookrelay.audit_purge = 'on'`; `hookrelay.retention.deleted{table=organization_audit_events}`
   counts the rows. The plan's text called the rule R6; R6 was already taken.
5. **Append-only.** `trg_org_audit_append_only` raises `insufficient_privilege` on every UPDATE and
   on a DELETE outside the purge setting (tests for both, and for the purge's DELETE).

**Evidence.** `OrganizationAuditServiceTest`, `MembershipRepositoryIntegrationTest` (append-only
and composite-key tests), `OrganizationAuditConsoleHttpIntegrationTest`, the per-test audit-row
assertions of the HTTP tests, `RetentionStoreIntegrationTest` (R8 in batches, younger rows kept),
`RetentionPlanIntegrationTest` (the purge's plan uses the index) and `RetentionJobTest`.

**Amendment (step A.5, 2026-12-06).** Step A.5: `ProjectIdentity` carries an explicit `Actor` (API
key or user). `delivery_cycles` and `delivery_replay_audit_events` accept exactly one of
`actor_api_key_id` and `actor_user_id` (CHECK `num_nonnulls(...) = 1`). API keys record the
creating and revoking user. Members create and rename projects and create, list and revoke project
API keys through the console; each of these mutations writes one row of this log. A key created
through the console lives in the same `api_keys` table with the same SHA-256 hash as an
operator-created one, so the machine API authenticates it unchanged (ADR-011), and its secret is
shown once, in the creating response only. The flows are drawn in
[diagrams 7.11 to 7.13](diagrams/07-identity-and-console.md#711-creating-and-renaming-a-project).

**Implementation notes (step A.5, PostgreSQL 18.7).**

1. **Actor.** `auth.Actor` is a sealed interface with the records `ApiKeyActor(apiKeyId)` and
   `UserActor(userId)`; `ProjectIdentity(organizationId, projectId, actor)` requires all three.
   `ApiKeyAuthService` builds the `ApiKeyActor`; `ConsolePermissionInterceptor` sets a project
   route's tenant with the caller's `UserActor`. `DeliveryStore.replay`, which owns the replay
   transaction, binds exactly one of the two columns in its cycle and audit inserts from an
   exhaustive `switch`. Replay keys stay scoped to project and delivery (ADR-020): an idempotent
   repeat returns the original cycle, whose actor is whoever opened it. Console replay itself is
   step A.6.
2. **Schema, one existing table per migration (ADR-027 rule 6).** V30 `projects`
   (`created_by_user_id`, `updated_at`), V31 `api_keys` (`created_by_user_id`,
   `revoked_by_user_id`, `ck_api_keys_revoker`, `idx_api_keys_project_active`), V32
   `delivery_cycles` (`actor_user_id`; V9's unnamed replay-fields CHECK, found by its definition
   with `SELECT ... INTO STRICT` so that zero or two matches stop the migration, becomes the named
   `ck_cycle_replay_fields`), V33 `delivery_replay_audit_events` (`actor_user_id`,
   `actor_api_key_id` nullable, `ck_replay_audit_one_actor`), V34 validates the eight NOT VALID
   constraints under SHARE UPDATE EXCLUSIVE. Measured: an open replay transaction of the previous
   build (cycle inserted, audit row not yet) makes a deployment from V29 wait in V31 for
   `api_keys`, on which `fk_cycle_actor`'s key-share check took ROW SHARE (the plan expected the
   first wait in V32), and a deployment from V31 wait in V32 for `delivery_cycles`; in both cases
   the waiting migration holds no other application table and both sides commit. Behind an open
   API-key lookup, V31 gives up after its 5 s `lock_timeout` (55P03) and rolls back completely. The
   SHARE ROW EXCLUSIVE lock on `users` for the new foreign keys can wait only for the console's
   single-statement user upsert, which locks no other table.
3. **Projects.** `ProjectService.create` locks the organization row first
   (`ConsoleMutationGuard.lockActiveOrganization`, with the caller's `PROJECT_MANAGE` re-read),
   counts against `hookrelay.console.projects.max-per-organization` (20, 409 "Project limit
   reached"), inserts `ON CONFLICT (organization_id, name, environment) DO NOTHING` (no row: 409
   "A project with this name and environment already exists") and records `PROJECT_CREATED`.
   `rename` locks through `lockActiveOrganizationOfProject` and runs one `UPDATE ... AND name <>
   ?`, which takes the implicit row `FOR UPDATE` of a uniquely indexed column (Section 5.6 of the
   plan); the unique index is the arbiter (a `DuplicateKeyException` is the same 409), and the same
   name again writes and records nothing. The list is ordered by name, environment and ID and
   bounded by the limit.
4. **Keys.** `ApiKeyGenerator` (one `new SecureRandom()`, never `getInstanceStrong()`) draws a
   12-character prefix from `[A-Za-z0-9]` by rejection sampling (bytes 248 to 255 are discarded,
   so each character has four of the 248 accepted byte values) and 32 random bytes as the unpadded
   base64url secret, and checks the result against `ApiKeyFormat.KEY_PATTERN`, the pattern
   `ApiKeyAuthService` and `LocalDevDataInitializer` now share. `ApiKeyManagementService.create`
   locks the project's organization while active (`lockActiveOrganizationOfProject`, because
   `ApiKeyAuthService` does not read `organizations`), then the project row `FOR NO KEY UPDATE`,
   counts active keys against `hookrelay.console.api-keys.max-active-per-project` (20, 409
   `api-key-limit-reached`), and tries at most three fresh keys with `ON CONFLICT (key_prefix) DO
   NOTHING` (three misses: `IllegalStateException`, 500). `revoke` sets `revoked_at` and
   `revoked_by_user_id` on the project's active key; a key of the project that is revoked already
   answers 204 without a write or an audit row, any other ID 404 "API key not found". The secret
   travels only in the 201 body (`Cache-Control: no-store`); the service and response records
   redact it from `toString()`, no read of `auth.apikey` selects `key_hash`, and the list returns
   metadata with the creating and revoking users.
5. **Audit.** The leaf interface `console.ConsoleAuditLog`, implemented by
   `organization.application.ConsoleAuditLogAdapter`, lets `project` and `auth.apikey` write this
   log without depending on `organization`: `PROJECT_CREATED` and `PROJECT_RENAMED` (details
   empty), `API_KEY_CREATED` with `{"keyPrefix": "<prefix>"}` and `API_KEY_REVOKED`. The key
   prefix is the only details value that is not a lower-case token; the audit service accepts it
   only in the form `ApiKeyFormat.PREFIX`.
6. **Packages.** `project` and `auth.apikey` depend on `console`, `auth` and `common` only
   (`verifyImportHygiene`); `ProjectNotFoundException` moved to `project.application`, and the
   console's `Page` and `PageLimits` to `common.pagination`.
7. **Local seed.** `LocalDevDataInitializer` still seeds by SQL and re-activates the development
   key on start; it now also clears `revoked_by_user_id`, which `ck_api_keys_revoker` allows only on
   a revoked key.

**Evidence (step A.5).** `ActorTest`, `ApiKeyGeneratorTest`, `ApiKeyManagementServiceTest`,
`ProjectServiceTest`, `ConsoleAuditLogAdapterTest`, `ApiKeyConsoleHttpIntegrationTest` (a console
key authenticating `POST /v1/events` and refused after its revocation, the secret only in the 201
response and never in the log, the limit under concurrency, a deactivation between the permission
check and the creation, another project's key 404 and still active),
`ProjectConsoleHttpIntegrationTest`, `ConsolePermissionMatrixHttpIntegrationTest` (the seven routes
as 28 route-and-role cases; every project route with another organization's project and key 404
with unchanged rows), `DeliveryReplayIntegrationTest` and `DeliveryReplayHttpIntegrationTest` (actor
columns), `SchemaUpgradeIntegrationTest` (upgrade with live replay rows, the CHECKs, V32's lookup,
the rule-6 waits, V31's lock timeout) and `LocalDevDataInitializerIntegrationTest`.

**Cross-links (step A.9, 2026-12-06).** The organizations and roles whose changes are audited: [ADR-030](#adr-030-organizations-memberships-roles-and-the-console-permission-model); the user actor comes from [ADR-029](#adr-029-console-api-authentication--spring-security-resource-server-beside-default-deny-api-key-admission)'s token subject; deletion anonymises the user but keeps its audit rows ([ADR-032](#adr-032-account-deletion-and-organization-deactivation)). Evidence: [verification/phase-a-identity.md](verification/phase-a-identity.md).

## ADR-032: Account deletion and organization deactivation

**Status.** Accepted. Written by step A.7 of [AUTH_PLAN.md](AUTH_PLAN.md) (2026-12-06). The refusal
of an ownerless reactivation is the plan's default for question Q-A16, approved by the maintainer
on 2026-12-05 with every other PROPOSED Phase A default. Operator procedures:
[identity-operations.md](identity-operations.md#deleting-the-account-of-a-data-subject-who-cannot-sign-in)
and [runbooks/keycloak-operations.md](runbooks/keycloak-operations.md#stuck-offboarding). Flows:
[diagrams 7.16 to 7.18](diagrams/07-identity-and-console.md#716-deleting-an-account).

*Context.* Users must be able to leave and delete their account; owners must be able to stop all use of an organization at once. HookRelay must never drop accepted work (G1) and must keep audit history (G17). Account data spans HookRelay and Keycloak, and a network call must not run inside a database transaction.

*Decision.* Account deletion is refused while the user is the only owner of an active organization (409 naming the organizations). Otherwise, after reading live address state from the Keycloak admin API outside any transaction, the user's memberships are removed in one transaction, audit rows are written and the user becomes `DELETION_PENDING` (refused by the console from the next request); the Keycloak user is then deleted through the admin API with a least-privilege service account; a final transaction anonymises the row (`DELETED`, email, claims timestamp, confirmation/conflict flags and name cleared). Keycloak failures are retried by a scheduled job that persists live Keycloak email confirmation and revokes cross-organization invitations in a transaction **before** calling `deleteUser`, so any later `404` retry or crash retains confirmed ownership until finalization completes; a `404` with `deletion_email_confirmed = false` leaves other organizations' invitations untouched. Organization deactivation is owner-only, needs the exact name, and in one transaction marks the organization deactivated, revokes every API key and open invitation of its projects and writes an audit row; deliveries of accepted events continue to their terminal states and data ages out through the retention job. There is no hard deletion and no self-service reactivation in Phase A. While an account confirmed as verified in Keycloak (`deletion_email_confirmed = true`) is in `DELETION_PENDING`, offboarding and invite creation serialize on a SHA-256 normalized-address advisory lock; offboarding revokes open invitations matching the address across organizations **only when live Keycloak state confirms `email_verified` is true** under the user-row lock (unverified or unconfirmed deletion touches only the user's own data, preventing stale tokens from revoking another holder's invitations), hides revoked invitations from all invitation reads, and checks ACTIVE under the user lock at acceptance (accepting as a bounded residual risk the sub-millisecond window between pre-check `getUser` and Phase 1 locking if the user completes a Keycloak email change in that exact interval). Once finalization commits (`DELETED`), new invitations to the address are allowed again (there is no permanent address suppression). Reactivation requires an ACTIVE owner under the organization lock (Q-A16).

*Consequences.* Deleted users remain as anonymous rows so audit references stay valid, with no permanent email suppression blocking future legitimate invitations to an address once deletion completes. A deactivated organization's data stays readable to the operator until retention removes it; data-subject requests for faster erasure are handled by the operator (Q-A08). One more scheduler loop (pool size 6) and its reserved connection.

**Implementation notes (step A.7, PostgreSQL 18.7, Keycloak Admin REST API).**

1. **Keycloak admin client.** `auth.keycloak.KeycloakAdminClient` is the backend's first
   `RestClient`, over Apache HttpClient 5 (`HttpComponentsClientHttpRequestFactory`; Spring
   Framework 7's factory has no connect-timeout setter, so the pooling connection manager's
   `ConnectionConfig` sets the 2 s connect and 5 s socket timeouts and the request config the 5 s
   response timeout). No redirect, no automatic retry, no cookies, at most four connections, bodies
   of at most 64 KiB. The client-credentials token (HTTP Basic, RFC 6749 section 2.3.1) is kept
   until 30 s before `expires_in`; a `401` drops it and repeats the request once. A `200` user
   document must carry the requested ID. Every call refuses to run while the thread has an active
   transaction (`IllegalStateException`), so AGENTS.md rule 9 is enforced, not only followed. Logs
   carry status codes and exception class names; the secret and tokens are never logged.
2. **Configuration.** The keys are the nested record `ConsoleProperties.KeycloakAdmin`
   (`hookrelay.console.keycloak-admin.base-url`, `realm` default `hookrelay`, `client-id` default
   `hookrelay-backend-admin`, `client-secret`) and `ConsoleProperties.Offboarding`
   (`hookrelay.console.offboarding.retry-interval`, 5 minutes, 1 minute to 1 hour), not a separate
   `KeycloakAdminProperties` class: `hookrelay.console` binds with unknown keys refused, and the
   leaf package `console` keeps `auth` free of a configuration dependency. The secret is a file
   secret only (`/run/secrets`); `toString()` redacts it. Production start-up requires the secret
   and an `http(s)` base URL when the console is enabled (CFG-16). Without them (a local or test
   instance), the client logs one WARN at start-up and every call fails closed: deletions stay
   `DELETION_PENDING`, and the live claim lookup of provisioning's equal-`iat` conflicts stays the
   OIDC `userinfo` endpoint. With them, `KeycloakAdminClaimsLookup` (the admin API's `getUser`)
   replaces `userinfo` as that lookup.
3. **Deletion phases.** `auth.user.UserOffboardingService` runs H.1 with a `TransactionTemplate`:
   the live `getUser` (`200`, `404` or unreachable), transaction 1, the Keycloak deletion, and
   transaction 2. The organizations' half is the port `auth.user.OrganizationOffboardingPort`,
   implemented by `organization.application.OrganizationOffboardingAdapter` (`auth` does not
   depend on `organization`); it takes the confirmed address explicitly
   (`lockAndRemoveMemberships(userId, confirmedAddress)`, null when unconfirmed or unverified) and
   has a second method, `revokeOpenInvitations`, for the job's pre-delete confirmation and
   transaction 2's sweep. Lock order: the user row (`UserOffboardingRepository.lock`), the address
   advisory lock (`InvitationAddressLock`, as invitation creation), the organizations
   `WHERE id = ANY(?) ORDER BY id FOR NO KEY UPDATE`, then the membership and invitation rows; a
   membership outside the locked set (SQL outside the locked paths) rolls the transaction back
   rather than locking out of order. Audit rows: `USER_DELETED` per organization left (actor and
   target the user, details its role) and `INVITATION_REVOKED` per revoked invitation (actor
   SYSTEM, details the role and the reason `account-deleted`, or `creator-deleted` for an
   invitation the deleting user created in an organization it leaves). The sole-owner check excludes
   deactivated organizations; the deferred last-owner trigger (V28) already allowed them to lose
   their last owner.
4. **Retry job.** `UserOffboardingJob` reads at most 50 pending deletions per run with one
   unlocked keyset statement over `(deletion_requested_at, id)`, continuing after the previous
   run's last row and starting from the oldest again at the end, so a deletion that keeps failing
   never starves the others. The first Keycloak outage ends the run (the next run continues after
   that user); any other failure is logged by class and the run goes on. A deletion pending seven
   days or more (database clock) whose retry fails again is logged at ERROR and counted in
   `hookrelay.console.offboarding_stuck`, at most once per day per user. Its first run is one
   interval after start-up. `users` has no index for the job's statement or for invitation
   creation's `DELETION_PENDING` address check (A.4): the table holds one row per dashboard user,
   and no plan measured at the expected size shows the need yet; a partial index on
   `(deletion_requested_at, id) WHERE status = 'DELETION_PENDING'` is the follow-up when it does.
5. **Masking.** Once a user is no longer `ACTIVE`, its email is masked in every console response
   that names it (member lists, invitation creators, audit actors, API-key creators and revokers),
   not only after anonymisation: a `DELETION_PENDING` row still holds the address until
   transaction 2.
6. **Deactivation.** `OrganizationDeactivationService` locks the organization with the caller's
   role re-read (`OrganizationMutationGuard`, `ORG_DEACTIVATE`: owners), compares the trimmed
   `confirmName` exactly (400 `about:blank` "The confirmation does not match the organization
   name"), sets `deactivated_at` and `deactivated_by_user_id`, revokes every active key of the
   organization's projects (H.3's `UPDATE api_keys ... FROM projects`) and every open invitation,
   and writes `ORGANIZATION_DEACTIVATED` with `revokedApiKeys` and `revokedInvitations` (decimal
   counts, the only numeric details values). Endpoints, subscriptions, events and deliveries are
   untouched. The route documents `415` like the other console bodies' routes.
7. **API.** `DELETE /v1/console/me` (AUTHENTICATED, also for an unverified email) requires the
   header `X-Confirm-Delete: delete-my-account` exactly (otherwise 400) and answers 204, 202
   `{"status": "DELETION_PENDING"}`, or 409 `last-owner` with the extension `organizationIds`.
   `POST /v1/console/organizations/{organizationId}/deactivate` answers 200
   `{deactivatedAt, revokedApiKeys, revokedInvitations}`.
8. **Deployment.** `deploy/compose.prod.yml` gives the backend `HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL:
   http://keycloak-edge:8080` (the edge-only alias, ADR-028 item 5) and mounts `hookrelay.console.keycloak-admin.client-secret` (which A.1
   already rendered for `configure-realm.sh`); `scripts/verify-compose-prod.py` requires both. The
   local Compose file leaves the admin client unconfigured (no secret is committed).

**Evidence.** `KeycloakAdminClientTest` (a `com.sun.net.httpserver` stub of the token endpoint and
the Admin REST API), `UserOffboardingServiceTest`, `UserOffboardingJobTest`,
`OrganizationOffboardingAdapterTest`, `OrganizationDeactivationServiceTest`,
`AccountDeletionHttpIntegrationTest` (every phase over real HTTP with a Mockito spy proving that no
Keycloak call runs inside a transaction, the races on the address lock and on acceptance, the
crash between the Keycloak deletion and transaction 2, and the operator procedure as documented),
`OrganizationDeactivationHttpIntegrationTest` (keys 401 on the next request, a queued delivery
delivered after the deactivation, every organization and project route 404, the documented
reactivation refused until an ACTIVE owner is assigned), `ConsolePermissionMatrixHttpIntegrationTest`
(the two routes for every role), `ProductionConfigurationGuardTest` (CFG-16) and the ADR-017
amendment's tests.

**Cross-links (step A.9, 2026-12-06).** The Keycloak side: [ADR-028](#adr-028-dashboard-identity--keycloak-authenticates-hookrelay-authorizes) (service account `hookrelay-backend-admin`); the last-owner invariant that refuses a sole owner's deletion: [ADR-030](#adr-030-organizations-memberships-roles-and-the-console-permission-model); the audit rows deletion and deactivation write: [ADR-031](#adr-031-human-actors-and-the-organization-audit-log). Step A.9 ran the deletion against a real Keycloak (204, the old token 401, the next sign-in refused, no token or secret in the log) and added the alert `HookRelayConsoleOffboardingStuck`: [verification/phase-a-identity.md](verification/phase-a-identity.md).

## ADR-037: Dashboard backend-for-frontend — server-side sessions, CSRF and CSP

**Status.** Accepted. Written by step F.2 of [FRONTEND_PLAN.md](FRONTEND_PLAN.md) (2026-12-07);
`client_secret_basic` with PKCE is D-F10 / D-A15 (approved 2026-12-05 and 2026-12-07), the internal
cleartext hops are the maintainer-accepted beta exception D-A18 (Q-A15). Step F.8 amends it for the
billing routes. Flows: [diagrams 7.21, 7.22, 7.24 and 7.25](diagrams/07-identity-and-console.md#724-a-dashboard-request-the-proxy-the-session-and-the-loop-breaker);
commands and local run: [frontend/README.md](../frontend/README.md#sign-in-and-sessions).

*Context.* The dashboard must call a backend that accepts Keycloak access tokens (ADR-029). Tokens
stored in the browser are exposed to any script that runs in the page. AGENTS.md section 15 forbids
privileged tokens in bundles and `NEXT_PUBLIC_*` variables and requires CSRF and XSS protection.
The dashboard, API and sign-in hosts are one site, so `SameSite=Lax` alone does not stop same-site
request forgery. The beta runs one dashboard instance (ADR-024).

*Decision.* The Next.js server is a confidential OIDC client (`hookrelay-dashboard`, Authorization
Code with PKCE S256, `state` and `nonce`, `client_secret_basic` token-endpoint authentication;
Keycloak's OAuth 2.1 confidential-client profile is not applied; `openid-client` with explicit
metadata: public browser-facing endpoints, internal token and JWKS endpoints). Tokens live only in
a bounded in-memory session store; the browser receives an opaque 256-bit `__Host-hr_session`
cookie (HttpOnly, Secure, SameSite=Lax), re-issued at every sign-in. Refreshes are single-flight per
session because refresh tokens rotate. `proxy.ts` rejects every unsafe-method request whose `Origin`
is missing, `null` or not exactly the dashboard origin (and whose `Sec-Fetch-Site`, when sent, is
not `same-origin`), which covers Server Actions and route handlers without relying on Next.js
internals. GET requests are not Origin-checked: the only GET handlers that change server state
(`/auth/login`, `/auth/callback`, `/auth/session-ended`) do so in the bounded ways of
implementation note 5. The proxy serves a fixed list of public paths and redirects
every other path without a session cookie to sign-in. A per-request nonce CSP (set on the request
for Next.js and on the response) without `unsafe-inline`, `frame-ancestors 'none'`,
`Referrer-Policy: same-origin` and related headers are set by `proxy.ts`; every route is rendered
dynamically and never cached. A backend 401 ends the session through a route handler that clears
the cookie and stops redirect loops. All data access goes through server-only modules that validate
backend responses with zod and return explicit DTOs; Next.js's experimental `taint` flag is not
used because it enables React's experimental channel and is not recommended for production.

*Consequences.* One dashboard instance: a restart ends BFF sessions (users are signed in again
through Keycloak's SSO session without a password prompt). Scaling to two instances requires a
shared session store (PostgreSQL table with encrypted tokens or Redis),
`NEXT_SERVER_ACTIONS_ENCRYPTION_KEY`, and a review of this ADR. Static rendering and CDN caching
are not possible with nonces; the dashboard does not need them. Moving to `private_key_jwt` is a
reviewed change once Keycloak's assertion-audience handling with the internal token endpoint is
verified (Q-F13).

**Implementation notes (step F.2, 2026-12-07; openid-client 6.9.1, Next.js 16.5.0, Keycloak 26.8.2).**

1. **OIDC client.** `src/server/oidc/client.ts` builds `new Configuration(metadata, clientId,
   { id_token_signed_response_alg: 'RS256' }, ClientSecretBasic(secret))` from explicit metadata:
   `authorization_endpoint` and `end_session_endpoint` under `HOOKRELAY_OIDC_ISSUER`,
   `token_endpoint` and `jwks_uri` under `HOOKRELAY_OIDC_INTERNAL_BASE_URL` with the same path, and
   `authorization_response_iss_parameter_supported: true`, so an authorization response without
   Keycloak's `iss` parameter is refused (RFC 9207 mix-up defence; Keycloak 26.8.2 sends it).
   Verified in the installed package: `ClientSecretBasic` form-encodes the client ID and secret
   before the Basic encoding (RFC 6749 section 2.3.1), `authorizationCodeGrant` takes
   `expectedState`, `expectedNonce` and `pkceCodeVerifier`, and `buildEndSessionUrl` adds
   `client_id`. openid-client trusts a token-endpoint ID token without checking its signature,
   relying on TLS; the internal hop is HTTP, so `enableNonRepudiationChecks` makes it verify the
   RS256 signature against the JWKS (a test with an ID token signed by an unpublished key fails
   when that call is removed). openid-client's HTTPS-only rule is per `Configuration`, not per
   endpoint: `allowInsecureRequests` is applied only when the internal base URL is `http://`, and
   the configuration admits `http://` for the public endpoints only on `localhost`, so in a
   deployment the lifted rule covers exactly the internal token and JWKS requests (D-A18).
2. **Keycloak (verified on the pinned image with the local realm).** The effective client policies
   (`GET .../client-policies/policies?include-global-policies=true`) are exactly
   `hookrelay-dashboard-policy` (no global policy), whose profile `hookrelay-dashboard-profile` has
   only `pkce-enforcer`, `reject-implicit-grant` and `reject-ropc-grant`; the built-in profiles that
   contain `secure-client-authenticator` or `holder-of-key-enforcer` are referenced by no policy. An
   authorization request without `code_challenge` is answered with
   `error=invalid_request` ("Missing parameter: code_challenge_method") and no code, and the BFF's
   `client_secret_basic` + PKCE exchange succeeds (frontend/README.md, "Sign-in and sessions").
3. **Process-wide state and module instances.** Next.js evaluates a server module once per
   bundle: the build has separate copies of `src/server/**` for `instrumentation.ts`, for the
   `/auth/*` route handlers and for each page. The session store, the login transactions and the
   clients are therefore one object on `globalThis` (`Symbol.for('hookrelay.dashboard.bff')`,
   `src/server/bff.ts`); the proxy reads only the configuration and never the store.
   `register()` in `src/instrumentation.ts` validates the configuration when the server starts;
   with an invalid configuration the standalone server logs `bff_config_invalid` with the variable
   names only and exits with status 1 (verified with `node server.js` of the standalone output).
   Because `register()` builds that object from the instrumentation copy, a route handler or page
   that catches one of its errors holds a different copy of the error's class, and `instanceof` is
   false. Every error class of the BFF (`SessionEndedError`, `BackendError`, `OidcGrantError`,
   `ConfigError`; `RefreshUnavailableError` until 2026-12-15, note 6) carries its kind under
   `Symbol.for('hookrelay.dashboard.error-kind')`, and code tests errors only with the guard that
   the class's module exports (`src/server/errors.ts`); an ESLint rule forbids `instanceof` with
   these classes. The independent review of F.2 found this on the built server (2026-12-07): with
   `instanceof`, a backend 401 rendered a 500 page instead of ending the session, and an
   unreachable token endpoint gave 400 "Sign-in expired" instead of 502 "Sign-in is unavailable".
   `test/cross-bundle.test.ts` loads a second instance of `src/server` through Node module hooks,
   and `npm run test:standalone` runs the built standalone server in CI.
4. **Route handlers on Web types.** `/auth/login`, `/auth/callback`, `/auth/logout`,
   `/auth/session-ended` and `/auth/sign-in-unavailable` (2026-12-15) bind handlers of `src/server/oidc/handlers.ts` that use only `Request`,
   `Response` and `Set-Cookie` strings (`src/server/session/cookies.ts`), so they are unit-tested
   without Next.js against a fake realm (`frontend/test/support/fake-oidc.ts`). `proxy.ts` imports
   `next/server.js` with its file extension, which Node's ESM loader needs because the `next` package
   has no `exports` map; Turbopack resolves the same file.
5. **State-changing requests.** POST `/auth/logout` (Origin-checked by the proxy and again by the
   handler) is the only unsafe-method endpoint of step F.2; step F.2 has no Server Action. Two GET
   handlers change server state in bounded ways: `/auth/callback` (bound to the single-use login
   transaction and its `__Host-hr_login` cookie, `state` compared in constant time) and
   `/auth/session-ended` (never touches a live session). `/auth/login` creates a bounded login
   transaction and is limited to 30 starts per minute per client address (the last
   `X-Forwarded-For` entry, which Caddy writes) by an in-process token bucket. HEAD is not a sign-in
   start: Next.js 16.5.0 answers HEAD with a route's GET handler unless the route exports HEAD
   (`autoImplementMethods` in `next/dist/server/route-modules/app-route/helpers/`), so the login
   route exports HEAD (405, `Allow: GET, OPTIONS`, no transaction, no cookie) and OPTIONS (that
   `Allow`, instead of the automatic one that lists HEAD); the standalone check proves it on the
   built server.
6. **Refresh outcomes.** `invalid_grant`, any other refusal or invalid answer, or an expired refresh
   token ends the session; an unreachable Keycloak keeps it and the current access token is used
   while it is still valid, after which the request gets a defined answer rather than a sign-out.
   *Amended 2026-12-15* (game day of 2026-12-14, scenario S-A1, defect R9.2-GD2-CONSOLE-REFRESH):
   the render failed with an error (`RefreshUnavailableError`), which Next.js answered with the
   500 page, about 5 s after each console request, while S-A1 forbids console 5xx. Now the
   verifier returns the result `unavailable` instead of throwing, so every caller must handle it:
   a render (307) or Server Action (303) redirects to `/auth/sign-in-unavailable?returnTo=`, a route
   handler that answers 503 with `Retry-After: 10` and "Try again" and changes no session or cookie;
   the event-data route answers 503 with `Retry-After`; "Stay signed in" keeps extending the BFF
   session; the invitation page's `peekSession` treats it as no session (its sign-in step), because
   a redirect would carry the invitation token of the URL fragment to the target page. The refresh grant has its own 4-second deadline, Keycloak's 5xx answers (an OAuth error
   body included: Keycloak without its database, S-A2) count as unavailable rather than as a
   refusal, and after an unavailable answer no refresh is attempted for 10 seconds, so a console
   page answers at once instead of waiting again. The kept session refreshes once Keycloak answers
   (its sessions survive a restart). A grant that succeeds
   after the session was deleted (a sign-out in another tab while it ran) also ends the session:
   its tokens are dropped and the render does not continue as signed in (PR #53 review, BFF
   finding 4). An unreachable token
   endpoint during the callback gives the 502 page "Sign-in is unavailable".
7. **Loop breaker.** A render that gets a backend 401 deletes the store entry and redirects to
   `/auth/session-ended` with `fresh=1` when the session is younger than 60 seconds; that handler
   shows the error page instead of redirecting when `fresh=1` or its 60-second marker cookie is
   present. Every automatic chain therefore reaches `/auth/login` at most once before the error
   page; a reload by the user starts a new chain. The DAL's decisions (verify, console call, the
   session end after a 401) live in `src/server/dal/render.ts` without Next.js, and
   `src/server/dal/session.ts` only turns them into `redirect()`, so the loop tests drive the real
   mapping with the real backend client against a fake console API; on the built server, the
   render answers 307 to `/auth/session-ended?returnTo=…&fresh=1` and then the error page
   (`test/standalone/standalone-server.check.ts`).
8. **Cache and compression.** The proxy's `Cache-Control: no-store` reaches page responses (Next.js
   does not replace it); RSC requests are first redirected by Next.js to add its `_rsc`
   cache-busting parameter, then answered with the same headers.
9. **Store bounds (PR #53 review, 2026-12-09).** The global caps alone let one actor evict
   everyone else. With self-registration on and an SSO cookie, one account that scripts
   `/auth/login` and the callback from many addresses filled the 10,000 session slots and evicted
   every other user idle for more than about three minutes. The session store therefore holds at
   most 10 sessions per Keycloak subject (`MAX_SESSIONS_PER_SUBJECT`, a documented constant): at
   the cap a new sign-in evicts that subject's own least recently used session, and the global
   `HOOKRELAY_SESSION_MAX_ENTRIES` stays the backstop. The residual: many accounts can still fill
   the store, at 10 sessions per account. That backstop must fit the heap: the image limits it to
   384 MiB (`--max-old-space-size=384`), and the review saw the process run out of heap near 80,000
   sessions while the setting allowed 100,000. Measured on Node 26.13.0 under that limit, a
   session with tokens of 1,400, 750 and 1,300 characters takes about 4.1 KB of heap (25,000: about
   105 MiB; 50,000: about 203 MiB; 100,000: out of heap) and the warmed-up standalone server about
   41 MiB, so the setting now accepts at most 25,000 (`SESSION_MAX_ENTRIES_LIMIT`), which leaves
   room for tokens twice that size and for request garbage. A larger store needs a larger heap and
   a new measurement. Pending sign-ins had the same shape: one FIFO of 10,000 login transactions,
   one per sign-in start, so about 170 addresses at the rate limit could evict a sign-in that takes
   longer than two minutes (registration with email verification). Each client address (the rate
   limit's key) now holds at most 10 (`LOGIN_TRANSACTIONS_PER_ADDRESS`); a start beyond that
   evicts the address's own oldest, and the 10,000 stay the backstop. The residual is the key
   itself: one IPv6 host can use many addresses of its prefix, which the rate limit shares.

**Evidence.** `frontend/test/`: `oidc-flow.test.ts` (sign-in, the authorization response's `iss`
missing or foreign, ID-token validation, fixation, refresh single flight, idle and absolute
timeouts through the BFF), `session-ended.test.ts` (the handler and the loop breaker),
`logout.test.ts`, `proxy.test.ts`, `origin.test.ts`, `public-paths.test.ts` (with
`unstable_doesMiddlewareMatch`), `return-to.test.ts`, `csp.test.ts`, `session-store.test.ts`,
`backend-client.test.ts`, `log.test.ts` (stdout of a complete flow in a child process),
`config.test.ts`, `rendered-output.test.ts`, `login-guards.test.ts`, `render.test.ts` (the DAL's
decisions), `cross-bundle.test.ts` (a Bff from a second module instance, and the error guards),
`standalone/standalone-server.check.ts` (the built standalone server); the Phase A gate record's
addendum for criterion M.8 ([verification/phase-a-identity.md](verification/phase-a-identity.md#13-addendum-step-f2-2026-12-07-criterion-m8)).

**Amendment (dark-first themes, maintainer decisions #70 and #71, 2026-12-14).** The dashboard
renders a colour theme chosen per browser (FRONTEND_PLAN §1.3, D-F16), within this ADR's rules:
- *A preference cookie, not a credential.* `__Host-hr_theme` holds `dark`, `light` or `system`
  (HttpOnly, Secure, SameSite=Lax, Path=/, `Max-Age` 31,536,000 seconds). HttpOnly because only
  the server reads it; the `__Host-` prefix, as for the session cookies, keeps a sibling host of the
  same site from setting or shadowing it. Every reader allowlists the value (`src/lib/theme.ts`):
  a missing, invalid or lookalike (`hr_theme`) cookie is dark, the default. It is independent of
  the session: the theme route reads and writes no other cookie, and sign-in, sign-out and account
  deletion leave the theme alone (it identifies no one: one of three values).
- *First paint without a script; the CSP unchanged.* The root layout already renders per request; it
  reads the cookie and renders `<html data-theme>`, and `tokens.css` selects the colours from that
  attribute, with System following `prefers-color-scheme` in a CSS media query. No inline script
  reads or applies the theme, so the nonce policy of this ADR needs nothing new: no hash, no
  `'unsafe-inline'`, no new source. The route handlers' own pages (the sign-in errors, the loop
  breaker) carry no stylesheet and stay in the browser's default light rendering: with a
  `color-scheme` meta element, Chromium's dark defaults failed axe's link contrast there.
- *Setting it.* `POST /account/theme` is an unsafe-method route handler: the proxy's exact Origin
  check applies (and its session-cookie redirect, since the path is not public), and the handler
  checks the Origin again, as `/auth/logout` does. It accepts only an
  `application/x-www-form-urlencoded` body of at most 256 bytes, bounded while it is read, with
  exactly one allowlisted `theme` field (else 400 and no cookie), and answers 303 to
  `/account#appearance`, so a plain HTML form works without JavaScript. Its log line has the
  route label `/account/theme` and the outcome `theme_saved`.
- *Evidence.* `frontend/test/theme.test.ts` (allowlist and default, the route's Origin, body and
  cookie rules), `frontend/test/tokens.test.ts` (both themes'
  contrast from the token file), the theme checks of `test/standalone/standalone-server.check.ts`
  (the built server: `data-theme` on first byte for every cookie value, the same nonce-carrying
  scripts and policy in every theme, the post and its refusals) and `e2e/theme.spec.ts` (keyboard,
  reload, JavaScript disabled, emulated `prefers-color-scheme`, in Chromium and Firefox).

## ADR-038: Frontend toolchain, supply chain and release

**Status.** Accepted. Written by step F.1 of [FRONTEND_PLAN.md](FRONTEND_PLAN.md) (2026-12-07), with
the maintainer decisions of 2026-12-07 (D-F03 changed to Next.js 16.5.0; Q-F09 accepts the MPL-2.0
test tool `@axe-core/playwright`). Step F.3 amends it for the image and the release. Admission
records: [dependency-review.md](dependency-review.md#dashboard-toolchain---2026-12-07-step-f1-of-frontend_planmd);
commands: [frontend/README.md](../frontend/README.md).

*Context.* AGENTS.md section 15 requires pinned Node and package-manager versions, one lock file,
audit, SBOM and secret scanning, minimal reviewed dependencies and no secrets in bundles; section
4.5 requires static analysis. The npm ecosystem's main risks are install scripts, typosquatting,
floating versions, peer-dependency workarounds that hide an inconsistent tree, and unreviewed
transitive packages.

*Decision.* `frontend/` uses Node 26.13.0 and its bundled npm 11.20.0 (pinned in `.nvmrc`, `engines`
and `packageManager`; `engine-strict` makes npm refuse any other version), Next.js 16.5.0 with exact
versions everywhere, TypeScript 5.9.3 and ESLint 9.39.5 (the newest versions the pinned plugins' peer
ranges accept), one `package-lock.json` (v3) resolved only from the public registry with SHA-512
integrity, `npm ci --ignore-scripts` in CI and images, `npm audit signatures` and `npm ls --all`
clean (no `legacy-peer-deps`, `force` or `overrides`), an audit gate on HIGH/CRITICAL with owned,
expiring exceptions, a licence allowlist with separate runtime and development lists, CycloneDX
SBOMs from the repository's pinned Trivy image (no SBOM package in the npm tree, because
`@cyclonedx/cyclonedx-npm`'s optional `ajv` peer breaks `npm ls --all`): the image SBOM of the
released image is attested, the lock-file inventory is a non-attested artefact, CodeQL
`javascript-typescript` security queries, a repository check of the lock file and of forbidden
patterns (`NEXT_PUBLIC_`, `dangerouslySetInnerHTML`, `X-Api-Key`), generated OpenAPI types checked
for freshness, and Dependabot proposals reviewed by a human. Runtime dependencies are limited to
Next.js, React, `openid-client`, `zod` and `server-only`. No experimental Next.js flag is enabled.
The image (F.3) is built from digest-pinned bases, runs as non-root with a read-only file system,
and is released, signed, scanned and deployed by digest with the backend image.

*Consequences.* Packages needing install scripts cannot be used without a documented review; image
optimisation is off. Version bumps of Next.js, React, TypeScript or ESLint are separate reviewed
PRs, and TypeScript 6+ or ESLint 10 wait until the plugins' peer ranges accept them. The SBOM,
licence summary and audit results become release artefacts.

**Implementation notes (step F.1, 2026-12-07).**

1. **CI.** `verify.yml` job `frontend` (setup-node from `frontend/.nvmrc` without an npm cache,
   `npm ci --ignore-scripts`, `npm audit signatures`, `npm ls --all`, lint, type check, `node --test`,
   `next build`, `scripts/audit-gate.mjs`, `scripts/frontend-sbom.sh`, `scripts/check-frontend.py
   --summary`, generated-types freshness, artefact `frontend-reports`) and job
   `static-analysis-typescript` (CodeQL `javascript-typescript`, `build-mode: none`,
   `security-extended`, the same pinned actions as `static-analysis`). CodeQL's `build-mode` applies
   to one language per job and a matrix would rename the required `static-analysis` check, so the
   TypeScript analysis is a job of its own; the required `build` job needs both new jobs, which makes
   them required without a branch-protection change. Like the Java analysis, findings are reported
   to code scanning; neither analyze step fails on an alert by itself.
2. **Boundaries.** Every module under `src/server/` imports `server-only`; ESLint's project rule
   `hookrelay/no-server-import-in-client` refuses a `#server/...` import or a relative import into
   `src/server/` from a `'use client'` module; the testable directories of FRONTEND_PLAN section 5.2
   may not import `next/*`; `no-restricted-syntax` refuses `NEXT_PUBLIC_` reads and `react/no-danger`
   `dangerouslySetInnerHTML`. `test/lint-rules.test.ts` lints source text through ESLint's API with
   the committed configuration and fails when any of these rules is switched off.
3. **Generated types.** `src/server/backend/types.gen.ts` repeats the descriptions of
   `docs/openapi.yaml`, two of which name the machine API's `X-Api-Key` header. `check-frontend.py`
   exempts only the comment lines of that one generated file from the `X-Api-Key` ban; CI regenerates
   it and fails on any difference. A second, narrow exemption (maintainer decision, 2026-12-09; D-F11
   amended): the exact line of the API key panel's sentence "Send it in the X-Api-Key header of the
   machine API." (`API_KEY_HEADER_SENTENCE` in `src/components/CreateApiKeyForm/copy.ts`, design
   E.12), once; the same text anywhere else, and every other line of that file, still fail.
4. **Standalone output.** Next.js 16.5.0 still traces `sharp` and its `@img/*` binaries into
   `.next/standalone` with `images.unoptimized`; `outputFileTracingExcludes` removes them (and the
   new optional `@next/safe-image-optimization` packages, which 16.5.0 does not trace). The traced
   server contains `next`, `react`, `react-dom`, `styled-jsx`, `client-only`, `@next/env` and
   `@swc/helpers`, with no native binary.
5. **Known residuals.** ESLint 9.39.5 is marked unsupported upstream (development only; ESLint 10
   fails `npm ls --all`); Node.js 26.13.1 is a security release, and moving the baseline before F.3
   ships an image is pending the maintainer's decision (dependency-review.md, "Node.js 26.13.0 and
   npm 11.20.0").

**Amendment (step F.3, 2026-12-07).** Step F.3 of [FRONTEND_PLAN.md](FRONTEND_PLAN.md) ships the
dashboard as a container of the beta topology and releases it with the backend image.

1. **Attested SBOM.** The SBOM attested to the released `hookrelay-frontend` image is the image SBOM
   that `scripts/scan-containers.sh` writes for that exact image
   (`HOOKRELAY_SCAN_REPORT_NAME=frontend`: `backend/build/reports/trivy-frontend-sbom.cdx.json`,
   next to `trivy-frontend.json`, so the backend's `trivy-image.json` is never overwritten) (D-F14).
   `scripts/check-frontend-sbom.py` passes it before `cosign attest`: it fails on any component
   named, grouped or `pkg:npm` purl-matched as `sharp`, `@img/sharp-*`, `@next/swc-*`, `playwright`,
   `playwright-core` or `@playwright/*`, and on an SBOM without a `next` component or without an
   operating-system component (the lock-file inventory passed by mistake). The lock-file inventory
   of `scripts/frontend-sbom.sh` (all platforms, optional and dev-optional entries included) is a
   release asset labelled as such and is never attested: it does not describe the image.
2. **Image.** `frontend/Dockerfile` builds in two stages on the same base,
   `node:26.13.0-alpine3.24` pinned by its multi-platform index digest (the base of
   `postman/newman/Dockerfile`; Dependabot's docker group `node-base` proposes both in one pull
   request, and the build-context test reads the base from the Dockerfile, PR #53 review). The build stage runs
   `npm ci --ignore-scripts` from the lock file and `next build`, and fails if `sharp` or `@img` was
   traced into `.next/standalone`. The runtime stage raises `busybox`, `ssl_client`, `libcrypto3` and
   `libssl3` to minimum fixed versions (the build fails rather than ship an unfixed package), removes
   the npm CLI, and holds only the standalone server, `.next/static` and `public/`, owned by root.
   It runs as `node` (uid 1000) with `NODE_OPTIONS=--max-old-space-size=384` under the 512 MiB
   container limit, and its `HEALTHCHECK` fetches `/healthz`, which depends on no other service.
   The image's OCI labels carry the release version and commit. Distroless was not evaluated
   (question Q-F03): the Alpine base keeps one Node.js base for the repository.
3. **Build context.** The context is `frontend/`, and `frontend/.dockerignore` denies everything and
   admits exactly the copied files (`package.json`, `package-lock.json`, `.npmrc`, `next.config.ts`,
   `tsconfig.json`, `src/`, `public/`), so a local `.env*` file, which `next build` would read and
   copy into the standalone output, never enters the build. `scripts/test_frontend_build_context.sh`
   plants `.env.local` and `node_modules/.probe` and builds a probe image from the same context.
4. **Runtime.** Compose service `frontend` (`deploy/compose.prod.yml`): `edge` only at
   `172.30.0.40`, user `1000:1000`, read-only root file system with a 32 MiB `/tmp` (the standalone
   server writes nothing else, verified on the running image), no capability, `no-new-privileges`,
   512 MiB and 256 processes, the client secret as the file secret `keycloak-dashboard-client-secret`.
   No service depends on it, so the API and the sign-in host never wait for the dashboard.
   `scripts/verify-compose-prod.py` checks its environment, the issuer and origin against the
   backend's and Keycloak's settings, and every host variable's `${NAME:?message}` guard. The host
   firewall admits Caddy to `.40:3000` and the dashboard to the backend's `8080` only (Keycloak's
   8080 by A.1's rule).
5. **Edge.** The dashboard's Caddy site (`deploy/caddy/dashboard-site.caddy`) imports the shared
   `edge-headers` snippet and sets its own `Referrer-Policy: same-origin` in a deferred header block
   (the API site's `no-referrer` makes browsers send `Origin: null` on form POSTs, which the
   dashboard's Origin check refuses). It imports `edge-proxy-headers` for the forwarded-header
   hygiene, routes only to a healthy dashboard, and has its own access log that deletes cookies,
   `Set-Cookie`, `Location` and `Referer` and the callback's `code`, `state`, `session_state` and
   `iss`. The browser test of the access log found that the shared `edge-log` of the sign-in site
   still recorded the code and state: Keycloak's 302 `Location` after the sign-in form carries
   them, the authorization request carries `state` and `nonce`, and Keycloak's `client_data`
   parameter encodes the redirect URI and state. `edge-log` now deletes `Location` and replaces
   `client_data`, `state` and `nonce` with `REDACTED`, and the live check
   `live-auth-log-redaction` asserts it. The access logs do not cover Caddy's error entry of a
   failed proxy request (logger `http.log.error.logN`), which the default logger of the global
   `log` option writes with the full request URI and headers on every restart or crash of the
   dashboard or Keycloak (PR #53 review, DEPLOY 1): that logger of both Caddyfiles therefore deletes
   the `Referer` as well and replaces every query value either site redacts (`code`, `state`,
   `session_state`, `iss`, `key`, `session_code`, `client_data`, `nonce`, `id_token_hint`,
   `login_hint`). Rule `caddy-edge` of `scripts/verify-compose-prod.py` requires the union, and
   `live-error-log-redaction` stops the dashboard (Keycloak is already stopped) and asserts the
   error entries of both hosts carry none of the synthetic values.
6. **CI and release.** On every pull request the `images` job of `verify.yml` builds
   `hookrelay-frontend:local` once, asserts its user, health check, heap limit and revision label,
   runs the build-context test and hands the image on with the stack's other images; the
   `image-scans` job runs the Trivy gate (HIGH/CRITICAL, no ignore file) under the report name
   `frontend` and `check-frontend-sbom.py` on that image, `image-topology` runs the live topology
   with it, and the `frontend-e2e` jobs (one per browser and shard of `frontend/e2e-shards.txt`) run the Playwright suite
   (`scripts/verify-dashboard-e2e.py --project <browser> --shard <n>`) against it; every one of them loads it
   from the same artifact with `scripts/ci-images.py load` and checks its image ID. `release.yml` builds, scans and smoke-runs
   the image before any push, pushes it, writes its digest reference to the release asset
   `frontend-image-digest.txt` (`image-digest.txt` keeps naming only the backend), checks the pin,
   signs it keyless by digest, attests the checked image SBOM and verifies both with the workflow's
   certificate identity. `deploy/bin/deploy.sh` refuses a `HOOKRELAY_FRONTEND_IMAGE` that differs
   from the installed `frontend-image-digest.txt` and, with `HOOKRELAY_REQUIRE_SIGNATURE=true`,
   verifies the signature and attestation of both HookRelay images before anything starts.
7. **End-to-end harness.** Playwright 1.65.2 runs from the official image pinned by digest (its
   version equals the locked `@playwright/test`, checked by `scripts/check-stack-versions.py` and
   the harness), in Caddy's network namespace, so `*.localhost` reaches Caddy's internal-CA sites;
   `ignoreHTTPSErrors` is set only for that CA. The suite creates its users through Keycloak's admin
   API with a temporary bootstrap administrator and runs a second phase with the backend's audience
   mismatched for the loop-breaker test.
8. **Residual risk: the dashboard reaches all of Keycloak's port 8080** (PR #53 review, DEPLOY 3;
   accepted for the beta, pending the maintainer's decision). The host policy's `from_edge` rule
   lets the dashboard (`172.30.0.40`) open `172.30.0.30:8080` like Caddy and the backend, and that
   listener serves every Keycloak path, including `/admin/*` (the admin console and the Admin REST
   API) and `/realms/master/*`, which Caddy answers with 404 at the sign-in host. The dashboard
   calls only realm `hookrelay`'s token and JWKS endpoints there (explicit server metadata, no
   discovery: `src/server/oidc/client.ts`). The backend already has the same reach (ADR-024 item 3,
   "G13 and the backend-to-Keycloak edge rule"). A
   compromised dashboard process could therefore address the Admin REST API and the master realm
   directly. Mitigations in place: the Admin REST API needs a bearer token, and the dashboard holds
   only the secret of `hookrelay-dashboard`, a confidential client with the authorization-code flow
   only (no service account, direct access grants disabled in the realm file); realm `hookrelay`'s
   `admin-cli` has direct access grants disabled by `configure-realm.sh`; the master realm has no
   standing administrator: a temporary one is created for a procedure and deleted at its end
   ([keycloak-operations.md](runbooks/keycloak-operations.md#bootstrap-administrator)), so outside
   that window there is no master-realm credential to obtain or guess. Inside that window, master's
   own `admin-cli` (which `configure-realm.sh` does not change) accepts a password grant from any
   edge peer, so the temporary administrator's password must be strong and the window short.
   Follow-up: route the dashboard's Keycloak calls through an internal reverse proxy that admits
   only `/realms/hookrelay/protocol/openid-connect/token` and `/certs` (the paths the dashboard
   uses), and restrict the dashboard's host rule to that proxy; no proxy is added in the beta.

**Evidence (step F.3).** The Playwright suite (14 tests, Chromium and Firefox) against the real
Keycloak; `scripts/test_check_frontend_sbom.py`, `scripts/test_verify_compose_prod.py`
(`FrontendPolicyTest`), `scripts/test_deploy_script.py`, `scripts/test_verify_dashboard_e2e.py` and
`scripts/test_frontend_build_context.sh`; the Phase A gate record's addendum for criterion M.7
([verification/phase-a-identity.md](verification/phase-a-identity.md#14-addendum-step-f3-2026-12-07-criterion-m7)).

**Amendment (step F.4, 2026-12-09).** Decision Q-D1 of [design/dashboard.md](design/dashboard.md)
(maintainer, 2026-12-08) adds one runtime dependency: the dashboard's runtime dependencies are
Next.js, React, `openid-client`, `zod`, `server-only` and **`lucide-react` 1.89.0** (ISC; MIT for the
icons derived from Feather), the icon set of decision D-UI4. It was admitted under AGENTS.md
section 4.1 on 2026-12-09 ([dependency-review.md](dependency-review.md#admission-review---lucide-react-1890)):
pinned exactly, no dependencies and no install script, a SLSA provenance attestation and a verified
registry signature, no advisory, React 19 within its peer range. Icons are imported one by one
from the package root and only those reach the bundles; they render `aria-hidden` unless given an
accessible name and set no `style` attribute, so the nonce CSP is unaffected. The same step ships
the first non-npm runtime asset, the unmodified `InterVariable.woff2` of Inter 4.1 (SIL OFL 1.1):
its checksum is committed with the release tag and tested on every run, because no lock file or
image SBOM records it. The minified bundles carry no licence notices, so (F.4 review, 2026-12-09)
the image's build stage writes `THIRD-PARTY-NOTICES.txt` (every runtime package's licence text,
lucide-react's Feather MIT part included, and Inter's OFL) with
`frontend/scripts/third-party-notices.mjs`, the image serves it at the public route
`/third-party-notices`, linked from every shell, and `scripts/check-frontend.py` rule 11 fails when
a runtime lock entry is missing from it ([dependency-review.md](dependency-review.md#third-party-notices-f4-review-finding-u1-2026-12-09)).
Open for the maintainer's licence review: `client-only` and `server-only` ship no licence file and
take the MIT text of facebook/react.

**Amendment (shared brand tokens, 2026-12-16).** Maintainer decision MW-Q24 replaces the dashboard's
Inter 4.1 with the brand registry's typefaces, Atkinson Hyperlegible Next 2.001 and JetBrains Mono
2.304 (SIL OFL 1.1), self-hosted variable Latin and Latin Extended subsets that
`scripts/build-brand.py` copies from `brand/assets/fonts/` into the image's build context, with
their checksums tested on every run and both licences in `THIRD-PARTY-NOTICES.txt`
([dependency-review.md](dependency-review.md#shared-typefaces---2026-12-16-maintainer-decision-mw-q24)).
No runtime dependency changes; the faces are loaded by `@font-face` rules in the bundled CSS instead
of `next/font/local`.

**Evidence (step F.4).** The Playwright suite (28 tests per browser in the main phase and one in
the backend-401 phase, Chromium and Firefox) against the real Keycloak and backend, with axe scans
(no serious or critical violation) of these states in both browsers: onboarding, the overview, the
organizations list, the settings page before any typing, the members page and an invalid members
page link, the empty invitations page, the revoke dialog, not found, the navigation drawer at
375 px, the invitation accept page with an incomplete link, signed in at "Join this
organization?", after an email mismatch and after the link was used, the verify-email page, and
signed out. Two states are scanned in Chromium only: the settings page with its error summary and
the invitations page with the one-time link. In both, Playwright 1.65.2's Firefox crashed its
content process whenever an axe-core scan followed typing in the same document (every run on
2026-12-09); their behaviour is still asserted in Firefox, without the scan. Also
`test/font-checksum.test.ts`, `test/tokens.test.ts` and `test/lint-rules.test.ts` (the
inline-style rules).

**Evidence (step F.5).** The Playwright suite (36 tests per browser in the main phase and one in the backend-401 phase, Chromium and Firefox) against the real
Keycloak and backend: a console-created API key shown once and accepted by `POST /v1/events`, its
secret in exactly one HTTP response body of the browser's network log (the Server Action's,
`no-store`) and in no response or request header and no request URL or body, a revoked key refused with 401, a viewer's crafted key creation refused by the
backend, and axe scans (no serious or critical violation) of these states in both browsers: the
overview without and with a project, the new project form, the project overview and settings, the
API keys page empty, with one key and with a revoked key, the revoke dialog, and the drawer at 375 px
on a project page. Three states are scanned in Chromium only: the new project form with its error
summary, the API keys page with the key form open, and with the one-time secret; Playwright 1.65.2's
Firefox crashed its content process when a scan followed typing into, or focusing, a form field in
the same document (2026-12-09), and Firefox still runs those steps without the scan.
`scripts/verify-dashboard-e2e.py` adds every key secret
the tests create to its container-log scan. Run on 2026-12-09 on commit 5271280 (the F.5 review
fixes), with images built from that tree locally (the backend's runtime stage around a host-built
jar; the dashboard's Dockerfile with `npm ci` offline from the host's npm cache and without the
runtime stage's `apk` upgrade; CI builds the committed Dockerfiles): the main phase passed 36 tests
in each browser (72) and the backend-401 phase one in each (2), with no failure, error or skip, and
none of the 16 API key secrets the tests created was in any container log. No ADR changes: the step
adds no dependency and no BFF endpoint.

**Evidence (step F.6).** The Playwright suite (50 tests per browser in the main phase and one in
the backend-401 phase, Chromium and Firefox) against the real Keycloak, backend, dispatcher and the
R7.3 receiver, which `scripts/verify-dashboard-e2e.py` adds to the stack with a Compose override per
run (the receiver over HTTPS on 443 as `receiver.smoke.test` on an internal network of a free /24 of
the globally routable `11.111.0.0/16`, the run's ephemeral CA trusted by the backend through the
JVM's standard trust-store properties; the backend's address policy, TLS and hostname checks
unchanged): an endpoint's signing secret shown once, in exactly one HTTP response body and in no
header, request or live region (as written, percent-encoded or form-encoded); offset and keyset
paging; event data and endpoint descriptions with script, markup and `javascript:` payloads
rendered inert; numbers shown digit for digit, the whole indented text compared (the BFF parses the
event with `JSON.parse` source text access and `JSON.rawJSON`, Node.js 26.13.0); a large payload
whose tail is in neither the page's HTML nor its RSC payload, shown in full and downloaded from the
event data route (`no-store`, `nosniff`); replay (202, the same form twice, a disabled endpoint's
409 with the reason kept, a reason over 160 characters refused with a focused error summary, no
control for a delivered delivery or a viewer); axe on every F.6 page and dialog; reflow at 320,
768, 1024 and 1280 CSS px. Four states are scanned in Chromium only: the endpoint form with a typed
URL, the one-time signing secret after it, the rotated signing secret and the delivery after a
replay, because Playwright 1.65.2's Firefox crashed its content process when axe met typing or the
re-render of a Server Action in the same document (also with the rotation started in a fresh
document, in the first run after the F.6 review). One region is scanned in Chromium only: on the
page of an event above 64 KiB, Firefox's scan excludes the data region (`pre[role="region"]`
"Event data"), because Firefox crashed in that scan of a freshly loaded page in CI run 48387584654;
the rest of that page, its note and its "Show all" and "Download JSON" controls stay scanned in
Firefox, and the small event's data region is scanned in both browsers. Run on 2026-12-10 on commit cff1476, with images
built from that tree locally as in F.5: the main phase passed 50 tests in each browser (100) and the
backend-401 phase one in each (2), with no failure, error or skip, and none of the 118 secrets the
tests recorded (API keys and endpoint signing secrets) was in any of the 15 log captures (every
service and the receiver before the backend recreate and at the end, and the receiver's request
log), as written or encoded. Before the review the red-first journey failed in both browsers
against the dashboard image of the parent commit dc6655c (no endpoints page). No ADR changes: the
step adds no dependency, and its one BFF route (`GET /projects/{projectId}/events/{eventId}/data`)
reads the event through the existing DAL with the session's token.

**Evidence (step F.7).** The Playwright suite (61 tests per browser in the main phase and one in the
backend-401 phase, Chromium and Firefox) against the real Keycloak and backend: a member deletes the
account (204), lands on `/signed-out` without the session cookie, and Keycloak refuses the
credentials; a deletion whose Keycloak admin lookup fails once is pending (202), and the end-session
redirect leaves the user in Keycloak without any session, the ID token in no response body and in no
request but the end-session one (and the Server Action's `X-Action-Redirect`), and a later visit at
Keycloak's sign-in form; a sole owner gets the organizations that need another owner and stays
signed in; a mistyped phrase and a request without the field change nothing; an unverified user
reaches `/account` from `/verify-email`; a wrong organization name changes nothing, the exact one
revokes the organization's API key at once (401) and its pages answer 404; an admin's crafted
deactivation gets the backend's 403; an admin reads the audit log newest first and by project, and a
developer gets the permission page. The 202 comes from `scripts/keycloak-admin-fault-proxy.py`,
which `scripts/verify-dashboard-e2e.py` puts between the backend's Keycloak admin client and
Keycloak for the run (503 for the first lookup of each deletion-pending test user, every other
request forwarded; the offboarding job's interval an hour, so it does not complete that deletion
during the run). axe found no violation at all on the account page, the unverified account page, the
settings page with the danger zone, the audit log, the filtered audit log and the audit log's
permission page in both browsers, and on the sole owner's refusal and the deactivated organization
in Chromium only (both after typing in the document, F.4's Firefox crash). The first run found the
ID token in Caddy's dashboard access log: a fetch Server Action answers a redirect with 200 and
`X-Action-Redirect`, which the site's log filter did not delete; `deploy/caddy/dashboard-site.caddy`
deletes it now, rule `caddy-dashboard-site` requires it, and `scripts/verify-compose-prod.py --live`
passed with the changed site (27 static rules and 29 runtime assertions). Run on 2026-12-10 on
commit 2cc64db, with images built from that tree locally as in F.5: the main phase passed 61 tests
in each browser (122) and the backend-401 phase one in each (2), with no failure, error or skip, and
none of the 120 secrets the tests recorded was in any of the 17 log captures (the fault proxy's
included), as written or encoded. The red-first journey failed in both browsers against the
dashboard image of the parent commit eaeb5dc (no Account link in the account menu). No ADR changes:
the step adds no dependency and no BFF endpoint; ADR-037's session rules apply to the deletion (the
session and the stash entry removed, the cookies cleared, RP-initiated logout as `/auth/logout` does
it).

**Evidence (F.7 review fixes).** After the three independent F.7 reviews (security, tests and docs,
UI and accessibility; no Blocker or High), the branch was rebased onto F.6's final commit 51ab85b and
the fixes were added as new commits. The Playwright suite (64 tests per browser in the main phase and one in the backend-401 phase, Chromium and Firefox) adds these journeys: the harness's seeded audit paging organization
(60 events with a system and an operator actor and a row at the contract's maxima) pages by 50 and
12, and with the project filter by 50 and 5, the filter and `limit=50` kept by both links and every
next-page request; the widest row stays within the table's width at 1280 and 320 px; an unlisted
project stays selected; a broken page link offers "First page"; an owner's crafted deactivation
without the field, or replayed after a rename, is refused; both deletions clear the three
signed-in cookies; the member's deletion shows "Deleted user". axe found no violation on any F.7
page or state; the invalid filter, the filtered empty list and the broken link in both browsers, the
mistyped phrase and the wrong organization name in Chromium only (after typing, F.4's Firefox crash).
Assertions on tokens, secrets and logs no longer quote the value when they fail, and the harness
redacts the run's output and JUnit report. Run on 2026-12-10 on commit 2005b4b, with images built
from that tree locally as in F.5: the main phase passed 64 tests in each browser (128) and the
backend-401 phase one in each (2), with no failure, error or skip; none of the 120 secrets the tests
recorded was in any of the 17 log captures, and the run's log and JUnit reports hold no JWS.
`scripts/verify-compose-prod.py --live` passed with the same images (27 static rules and 29 runtime
assertions).

**Evidence (F.7, CodeRabbit on #71).** The fixes of the six review comments add one journey: Keycloak
returns an unconfirmed deletion's end-session `state` to `/signed-out`, which says the deletion may
still be completing. The other fixes are a linear-time typed-confirmation strip after the length
check, the deletion's own 30 s deadline with an unconfirmed outcome that ends the session, the audit
filter's project-ID fallback when the project list cannot be loaded, "First page" for an exhausted
cursor, a stricter zero-count leak check, and the harness's run identifier kept out of its seeding
loop. The Playwright suite (65 tests per browser in the main phase and one in the backend-401 phase, Chromium and Firefox)
passed on 2026-12-10 on commit eff3831, rebased on main 1e1a87d, with images built from that tree
locally as in F.5: 130 tests in the main phase and 2 in the backend-401 phase, with no failure, error
or skip; none of the 120 secrets the tests recorded was in any of the 17 log captures, and the run's
log and JUnit reports hold no JWS. `scripts/verify-compose-prod.py --live` passed with the same
images (27 static rules and 29 runtime assertions). A follow-up regression adds the combined slow
Keycloak lookup (`2.8 s`) followed by a delayed Keycloak `DELETE` `503` (`2.8 s`, exceeding the BFF's
default `5 s` timeout after committing `DELETION_PENDING`) against the real stack (`deletionDelayed`),
bringing the Playwright suite to (66 tests per browser in the main phase and one in the backend-401
phase, Chromium and Firefox) for CI (`Verify/frontend-e2e`) verification on PR #71.


**Evidence (step F.9).** The Playwright suite (101 tests per browser in the main phase and one in the backend-401 phase, Chromium and Firefox) against the real Keycloak and backend adds
every route of FRONTEND_PLAN section 6 that exists before F.8, scanned with axe in a freshly loaded
document in both browsers, with no page-level horizontal scroll at 320 and 640 CSS px; one h1 and no
skipped heading level on every scan of the suite; the colour contrast inside every open dialog,
measured in a copy of the dialog alone; the 13 states F.4 to F.7 scanned in Chromium only, now also
scanned in Firefox as a copy of the same DOM in a fresh document; the open switcher and account
menu, a time's tooltip at 320 px inside the viewport, the in-page problem of a broken page link on
four pages, the members role-change and leave dialogs and two permission pages; reduced motion and
emulated forced colours (the focus ring, the current sidebar item's bar, the drawer's edge); twelve
keyboard-only journeys covering F.4 to F.7, with the focus ring checked at every Tab stop and on
every control the page focuses itself; the security headers of every page, route handler, error
response, a Server Action's answer, the invitation stash and sign-out, a fresh nonce on each, and no
request outside the dashboard's origin while the non-billing and public pages load; and thirteen idle
warning journeys driven by Playwright's clock, the warning's five forms scanned. The first pass's
keyboard journeys found two gaps and the three independent reviews (no Blocker or High) seven more,
each fixed in its own commit: Escape on a focus-opened tooltip, a date field's focus ring, a second
h1 on two problem states, forced colours' nav bar and dialog edges, the time tooltip cut off at
320 px, list timestamps as Tab stops (decision Q-D8 refined: one "Show exact times" button per list),
the loading states' titles, and, in the idle warning, automatic retries after a failed check (WCAG
2.2.1) and focus kept in the dialog while a request runs. The external review of the pull request
(#73) and two defects reported after it were handled the same way: retries of a failed
warning-time or wake read, an `online` check and a backoff that leaves 20 seconds, truncated values'
tooltips placed inside the viewport and measured again after the font swap, the exact-times switch
announced, the warning's focus straight to its choice, and a confirmation dialog's late close event
that cancelled a reopened dialog in Chromium were fixed; Firefox's content-process crash during a
live route scan in CI, which also failed a live scan on main, is mitigated by scanning every Firefox
document as a copy (the suite's one scan helper decides it for every spec), which CI runs have yet
to confirm. An independent review of those fixes added more, each in its own commit: the aged
session's standalone check isolates the extension's touch, a hidden tooltip is not placed from an
empty box, ConfirmDialog's wiring and the idle warning's browser events are tested, the idle
warning treats the browser's own close of its dialog as closing it (judged by the dialog the
component showed), the focus recorder keeps element text out of failure messages, and every
Firefox scan of every spec runs on a copy. Run on 2026-12-10 on the tree after those fixes (the
F.9 commits on the head of F.7's pull request #71, which contains main; commits are named by
content because they are applied again onto the pull request), with images built from that tree
locally as in F.5: the main phase passed 101 tests in each browser (202) and the backend-401 phase
one in each (2), with no failure, error or skip; the 118 axe scans in each browser (all of
Firefox's on copies) reported no violation of any impact, and the 30 dialog-contrast measurements
none and nothing incomplete; none of the 210 secrets the tests recorded was in any of the 17 log
captures, and the run's log and JUnit reports hold no JWS. `scripts/verify-compose-prod.py --live`
passed (27 static rules and 29 runtime assertions) with the images of the tree before that review,
and was not run again. The Python suite and the repository checks ran on the same tree; their
results, the checklist, the accepted gaps, the WCAG 2.2.1 exception of the absolute session limit
and the pending manual screen-reader pass and second-person review are in
[`docs/verification/dashboard-accessibility.md`](verification/dashboard-accessibility.md). No ADR
changes: the step adds no dependency, and its two Server Actions read and touch the existing BFF
session (ADR-037).


That suite includes the F.7 base's last end-to-end regression (a delayed Keycloak lookup followed by a Keycloak `DELETE` 503, answered within the deletion's own deadline) and the three tests that the F.9 pull request's review added (a truncated value on a real list, and Escape on the idle warning's two dialogs).
Follow-up regressions of 2026-12-11 add the skip link followed by Tab with the page held behind
its loading skeleton (the wait, a second Tab, a header before the skeleton and the 1 s limit) and
on ten fresh loads of an organization's overview (`keyboard.spec.ts`; the dashboard now holds a Tab
from `main` while the page is behind its loading skeleton, design D.1). The shared brand tokens
(MW-Q24, 2026-12-16) add a check that both typefaces are served from the dashboard's origin and
load. That brings the Playwright suite to its current size (110 tests per browser in the main phase
and one in the backend-401 phase, Chromium and Firefox). E3 of `docs/EMAIL_PLAN.md` added the invitation Resend journey.

**Amendment (Node.js baseline, 2026-12-10).** The maintainer moved the dashboard's toolchain from
Node.js 26.13.0 and npm 11.20.0 to **Node.js 26.15.0 'Lithium' (LTS) and its bundled npm 11.21.3**:
the security release of 2026-12-09 (4 High, 12 Medium and 1 Low CVE in http2, tls, crypto, fs, net,
http and https; OpenSSL 3.5.10), which contains 26.13.1 and 26.14.0. This closes the Node.js residual
of the F.1 implementation notes (item 5) and the 26.13.0 statements of the Decision and of the F.3
amendment (item 2), which stay as the record of what those steps shipped. Everything else in the
decision holds: `.nvmrc`, `engines` and `packageManager` name the new versions and `engine-strict`
still refuses any other; both stages of `frontend/Dockerfile` and of `postman/newman/Dockerfile` use
`node:26.15.0-alpine3.24` pinned by its multi-platform index digest (Alpine 3.24 unchanged, so the
runtime stages keep their minimum-version `apk` upgrade and still drop the npm CLI); the lock file
changes only in the root entry's `engines`, and npm 11.21.3 regenerates it unchanged. The upstream V8 is
the same 14.6.202.34 as in 26.13.0, at Node's patch level `-node.58` instead of `-node.40`; the heap measurement behind `HOOKRELAY_SESSION_MAX_ENTRIES` was not
repeated, and the JSON source-text behaviour of `src/lib/json-source.ts` is asserted again by
`test/json-source.test.ts` on 26.15.0. Dependabot PR #60 (26.14.0, Dockerfiles only) is superseded.
Evidence and release facts: [dependency-review.md](dependency-review.md#nodejs-26150-and-npm-11213---2026-12-10).

## ADR-039: Public developer documentation

**Status.** Accepted for DD.1. Written by step DD.1 of
[DEVELOPER_DOCS_PLAN.md](DEVELOPER_DOCS_PLAN.md) (2026-12-11) from the plan's draft (Section 13),
with the maintainer decisions D-DD01 to D-DD30 (D-DD18, the D-DD15 amendment and D-DD30 of
2026-12-12) and D-DD31 to D-DD36 of step DD.2, which the maintainer confirmed on 2026-12-14 (D-DD32
as an AGENTS.md section 2.1 exception); step DD.5 amends it for hosting
and the CSP as deployed (the amendment below). Admission records:
[dependency-review.md](dependency-review.md#developer-documentation-site---2026-12-11-step-dd1-of-developer_docs_planmd)
(DD.1) and
[dependency-review.md](dependency-review.md#developer-documentation-site-eslint-and-lighthouse---2026-12-13-step-dd2-of-developer_docs_planmd)
(DD.2) and
[dependency-review.md](dependency-review.md#developer-documentation-deploy-wrangler---2026-12-15-step-dd5-of-developer_docs_planmd)
(DD.5, Wrangler);
commands: [docs-site/README.md](../docs-site/README.md).

*Context.* Customers need documentation that is correct for the release they use, that never
promises more than the product does (at-least-once delivery, never exactly once), and that does not
expose engineering material, secrets or internal hosts. The repository already holds the
authoritative contract (`docs/openapi.yaml`) and receiver contract (`docs/receiving-webhooks.md`),
and the dashboard's supply-chain controls (ADR-038). A rebrand is being considered, so the product's
name must not be spread through the site (D-DD29).

*Decision.* A static Astro Starlight site in `docs-site/` with its own pinned toolchain and the
controls of ADR-038: Node.js 26.15.0 and npm 11.21.3, exact versions, one lock file resolved only
from the public registry, `npm ci --ignore-scripts`, `npm audit signatures`, `npm ls --all`, the
audit gate, a licence allowlist (shared rules in `scripts/npm_lock_policy.py`), a lock-file inventory
from the pinned Trivy image, and third-party notices of exactly the JavaScript and CSS that ships,
derived from the build's module graph. Pages derive from the contract sources of the documented
release tag through a public OpenAPI projection, a reliability-claims register with cited evidence,
executed samples against the known-answer vectors (five toolchains, offline, in images gated by
Trivy with reviewed, expiring exceptions only, D-DD30), and allowlist,
completeness, forbidden-claims, internal-link and publication checks; every check has red-first
fixtures. Every brand-bearing value of the site comes from `docs-site/src/brand.ts`, the docs' only
brand module, which is generated from the cross-surface brand registry `brand/brand.json` (the
single source, amendment below) with its export shape unchanged; a lint-step check fails on the
product's name anywhere else in `docs-site/`, text taken from the contract sources passes through
one substitution step that keeps the wire contracts (`hr_live_`, `urn:hookrelay:problem:*`,
`whsec_`, `webhook-*`, the `WWW-Authenticate` realms) verbatim, and a rebrand test builds the site
with a sentinel brand and finds no old-brand spelling in the output. One documentation build per release tag, latest at the root; every
other build is an unreleased preview with a banner and `noindex`. Static hosting on Cloudflare at
`docs.hook-relay.dev`, deployed from CI with a single-permission token in a protected environment,
immutable deployments and rollback without rebuild (DD.5). Strict security headers generated into
`_headers`: `script-src 'self' 'wasm-unsafe-eval'` plus the SHA-256 hashes of the inline scripts
Starlight emits (a reviewed set, `csp-inline.json`), and `worker-src 'self'`, which is narrower than
the fallback it replaces (without it workers fall back to `child-src` and then to `script-src`, with
its `'wasm-unsafe-eval'` and hashes); no third-party script, font, analytics or search service. The gates run in a reusable workflow that pull requests and pushes to `main` call and that
Release never calls (D-DD25).

*Style exception (Section 9).* Starlight and Expressive Code emit style attributes (syntax colours,
icon sizes) that `build.inlineStylesheets: 'never'` cannot remove. They are allowed by
`style-src 'self' 'unsafe-hashes'` with the hash of each measured value (17 on 2026-12-11; 18 with
DD.2's API reference on 2026-12-13, whose nested sidebar groups add one; the policy line is 1,889 of
Cloudflare's 2,000 characters). Scripts get no exception. When the measured
set no longer fits on the line, the plan's fallback is
`style-src 'unsafe-inline'`, limited to styles; `docs-site/scripts/csp.ts` fails instead of switching,
so that change is a reviewed amendment of this ADR.

*Threat model.* (1) A compromised dependency or plugin of the site runs only in the build job, which
holds no secret; it could still try to ship server code, which the allowlist refuses (`_worker.js`
and every unlisted output fail the build) and which the build and deploy jobs of DD.5 refuse again,
with the Wrangler step in an empty working directory. (2) The Cloudflare token (account-wide Pages
Edit) can deploy Pages Functions and `_worker.js`, change project settings and custom domains and
delete the project; deleting it frees the project's `pages.dev` name while the `docs` record still
points at it, so someone else could take the name. Mitigations: a dedicated account (Q-DD02), the
token only in `docs-prod` behind the deployment-branch rule and a required reviewer (D-DD26),
rotation, the runbook rule that the `docs` record is removed before the project is deleted and at
once on a suspected token compromise, and a nightly check that `docs.hook-relay.dev` serves a
`release.json` of a known tag. (3) `docs.hook-relay.dev` is same-site with `app.`, `auth.` and `api.`:
script running on the docs origin could set cookies for `hook-relay.dev` (cookie tossing) and send
same-site requests that `SameSite` cookies do not stop. The dashboard's cookies use the `__Host-`
prefix and its mutations an exact Origin check, and the API authenticates with `X-Api-Key`, not
cookies; Keycloak's cookies on `auth.` are not prefixed. Mitigations: no third-party script, hashed
inline scripts only, no Functions, a strict CSP and the publication gates; the residual risk, that
script running on the docs origin despite these controls could toss cookies onto `auth.` or send
same-site requests to it, is accepted by the maintainer (D-DD28) and reviewed again if the
documentation ever runs server code.

*Consequences.* A change to the contract can fail the documentation build, which is intended;
Starlight minor upgrades (0.x) and Astro upgrades are individually reviewed, and usually change the
reviewed inline-script hashes; the documentation is unavailable when Cloudflare is, with the release
artefact on GitHub as the fallback. There is no API-reference renderer (D-DD18, 2026-12-12): the
DD.1 evaluation found no candidate that passes every criterion of Section 7.3, so DD.2 renders the
reference from the public projection with Starlight's own components. Since DD.2 the lint step also
runs ESLint with Astro support, and `docs-site-e2e` runs Lighthouse on every page with the scores and
byte budget of the plan's Section 10, through Lighthouse's Node API without Lighthouse CI (D-DD15
amendment; the admissions and decisions D-DD31 and D-DD32, which the maintainer confirmed on
2026-12-14, the latter as an AGENTS.md section 2.1 exception, are in
[dependency-review.md](dependency-review.md) and the plan).

*Amendment (step DD.5, 2026-12-15): hosting and headers as deployed.* Only the maintainer deploys,
by dispatching `.github/workflows/docs-deploy.yml` on `main` (D-DD25: `release.yml` does not start
it). Its jobs: `guard` (inputs read only through `env`; the tag and an optional erratum commit
resolved and proven on `main`; an erratum may change only `docs-site/src/content/`,
`docs-site/samples/` and the unused `docs-site/deploy/`, and is reviewed as code, because MDX pages
import components and run at build time; the build date is the docs commit's committer date, so a redeploy builds the
same bytes), `quickstart-evidence` (`actions: read`: a successful Verify run of the docs commit's push
whose `docs-site-quickstart` and `build` jobs passed), `gates` (the reusable gates with the docs commit
and the release's contract, no secrets), `build` (which builds the upload from repository code, with
`contents: read` and no secret, as the gates and the check jobs also run repository code without one: `scripts/build-release.sh`, the kept older versions downloaded from
their releases and checked against the served `versions.json`, Trivy's secret scan of the combined
tree, the upload and the release artefact as this run's artifacts), `deploy-preview` and
`deploy-production` (`docs-prod`, each behind the required reviewer: a sparse checkout of the
workflow's own `docs-site/deploy/`, Wrangler 4.177.0 from its own lock file installed with
`npm ci --ignore-scripts`, this run's upload checked against `build`'s SHA-256 and unpacked by the
shell, and `wrangler pages deploy` from an empty working directory to the branch `release-check`,
then to `main`), `check-preview` and `check-production` (the post-deploy check,
`docs-site/scripts/check-deployment.ts`: every file of the upload at its served path, its bytes, its
headers by host and path, and, whatever the upload says, Section 9's headers and a policy with
exactly its directives and static sources, `noindex`, the served `release.json` and `versions.json`), and
`attach-artefact` (the only `contents: write` job, without a checkout: the release artefact and its
`.sha256` attached to the release, replaced only by an erratum). `scripts/test_docs_deploy_isolation.py`
holds the triggers, permissions, environments, the deploy jobs' six-step allowlist (step 5 and the
Wrangler command exactly), the secret uses, the input handling, the checkouts and the pins, after
refusing any YAML form outside the subset its reader reads correctly (fail closed), and runs in
Verify's `checks` job; the gates' `docs-site-deploy-tools` job audits the Wrangler tree. There is no
automatic rollback: Wrangler has no Pages rollback command, so the runbook
(`docs/runbooks/docs-site-deploy-rollback.md`) rolls back in the dashboard, and an automatic job
waits until Cloudflare's rollback API has been verified. The policy itself is unchanged; the
generated `_headers` adds, after the root rules, `X-Robots-Tag: noindex` for the project's
`pages.dev` host and its per-deployment and branch-alias hosts (detaching the root's value first),
so they stay `noindex` after the launch, and until the launch (#75, DD.6: `docs-site/src/launch.ts`)
every release build sends `noindex` on every host, with Lighthouse skipping only its `is-crawlable`
audit for such a build. Additions to the threat model: (4) the build job reads the served
`versions.json` from the project's `pages.dev` host, accepting a redirect only to the docs host, and
an older artefact is used only when its SHA-256 equals both its `.sha256` file and that manifest, so
a tampered release asset is refused, though whoever controls the deployment controls the manifest
too; (5) the only job that can write to the repository's releases checks out nothing and runs only
`gh` on this run's artifact. The nightly check of `release.json` named in (2) is not implemented
yet; it needs the custom domain and is PROPOSED for after DD.5's acceptance criterion 2.

*Amendment (marketing step MW.1, 2026-12-16): the brand source.* The maintainer decided on
2026-12-15 (MW-Q04, reading #73 together with #75) that `brand/brand.json` is the single source of
every brand-bearing value for every surface, and that `docs-site/src/brand.ts` stays the docs'
only brand module, generated from it with the same exports. "All brand values stay in
`docs-site/src/brand.ts`" (#75) now reads "the docs read every brand value from one module, which
the registry generates". `scripts/build-brand.py` writes the module from `brand/brand.json` (names,
domain, hosts, repository, Pages project, site title and description, contract-source spelling)
and `brand/frozen-identifiers.json` (the `wireContract` values); the Verify workflow's `checks` job
fails when the committed module differs from a fresh build. The site's D-DD29 check still reads the
module and is unchanged apart from a stronger matcher: it now decodes Java and JavaScript source
escapes and joins a name split by tags, comments or Unicode hyphens. Its rebrand test is unchanged,
and its unit tests also run the shared cases of `brand/test-fixtures/brand-matcher.json`. The
repository-wide brand check (`scripts/check-brand.py`) runs the same matcher, on the same shared
cases, over every customer-visible tree, `docs-site/` included. A rebrand now
edits `brand/brand.json` instead of the module; everything else in this ADR stands
([`brand/README.md`](../brand/README.md)).

## ADR-040: On-host monitoring in every environment, with email alerting

**Status:** accepted (maintainer decisions of 2026-12-12; it supersedes the staging-only overlay that
R9.2 decision P1 had asked for the same day). A second set of maintainer decisions the same day
replaced the daily heartbeat mail with a Healthchecks.io dead man's switch (decision 9), gave the
beta host its own sender subdomain (decision 4) and accepted the open decisions listed at the end.
Maintainer decision 47 (2026-12-13) added the alert-email failure signal (decision 10 below), in
release v0.3.1.
The four Trivy exceptions it needs were approved by the
maintainer on 2026-12-12 ([dependency-review.md](dependency-review.md#monitoring-images-on-the-deployment-hosts-2026-12-12-adr-040)).
Numbering: ADR-033 to ADR-036 are reserved for the billing steps and ADR-039 for the developer
documentation ([DEVELOPER_DOCS_PLAN.md](DEVELOPER_DOCS_PLAN.md)), so this is ADR-040.

**Context.** Until now Prometheus, Alertmanager and Grafana ran only in the local Compose profile
`observability` (ADR-022, R6.3 amendment). The beta host evaluated none of the 34 rules of
`deploy/alerts/hookrelay.rules.yml`; the only page was the external beta host check
(`.github/workflows/beta-host-check.yml`, step R8.4b), which sees nothing but the API's answer. The
R9.2 game day cannot measure time-to-alert, and Gate C asks for every rule "fired and routed through
Alertmanager". The host firewall dropped every scrape: only Caddy may open the backend's 9090 on
`edge`, and nothing may open RabbitMQ's 15692 on `data`.

**Decision.**

1. *Three standard services of `deploy/compose.prod.yml`*, in every environment (beta, staging,
   production), not a profile or an overlay: Prometheus v3.16.0, Alertmanager v0.35.1 and Grafana
   13.3.3, the digests of the local profile (Grafana moved to the 13.3.3 security patch for both).
   Micrometer stays the instrumentation: Prometheus scrapes the backend's existing
   `/actuator/prometheus` on the private management listener and RabbitMQ's `rabbitmq_prometheus`
   endpoint, and loads the rule file unchanged.
2. *Topology.* A new internal network `obs` (172.33.0.0/24, bridge `hr-obs`): Prometheus `.10`,
   Alertmanager `.20`, Grafana `.30`. Prometheus also joins `edge` (`.50`) and `data` (`.50`) and
   scrapes fixed addresses (`prometheus.prod.yml`), because Docker's resolver may answer a name with the
   address of another shared network, which the policy drops. Alertmanager's only gateway network is
   `alert-egress` (172.34.0.0/24, bridge `hr-alert-egress`). The backend and RabbitMQ are unchanged.
3. *Host policy.* Exactly these new flows: Prometheus to `172.30.0.20:9090` and
   `172.29.0.11:15692`; Prometheus to Alertmanager's 9093 and Grafana to Prometheus's 9090 on `obs`;
   Alertmanager to its SMTP relay on one port, and Alertmanager to TCP 443 for the dead man's switch
   (decision 9). Prometheus also scrapes Alertmanager's own metrics over its flow to 9093 (decision
   10), so that needs no new rule. Alertmanager's egress follows Keycloak's `kc-egress`
   model: a dedicated gateway network whose only member is the one sender (so `obs` stays internal,
   and Prometheus and Grafana have no route out), and public addresses only, after the
   special-purpose and platform drops. Its port is configured, not fixed: only the one port of
   `HOOKRELAY_ALERT_SMTP_PORT` (465 or 587) in `/etc/hookrelay/egress.conf`, which the loader writes
   into chain `alert_smtp_targets` (Keycloak's chain admitted both SMTP ports when this was decided,
   and admits TCP 465 alone since AUTH_PLAN D-A25). The optional `HOOKRELAY_ALERT_SMTP_V4` restricts that port to a
   relay's published static addresses (set `alert_smtp_v4`). `deploy.sh` checks that the loaded rule
   admits the environment file's port. It resolves no name and compares no address. The dead man's
   switch's pings need HTTPS: with `HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true` in `egress.conf` the
   loader adds `tcp dport 443 accept` to its own chain `alert_heartbeat_targets`, which
   `from_alert_egress` jumps to after the same IPv6, source, special-purpose and platform drops, so
   it too admits public addresses only. Without the setting the chain stays empty and Alertmanager has
   no HTTPS at all. `deploy.sh` requires the loaded rule in email mode, and
   `deploy/egress/verify-egress.sh` probes a public address's 443 (no ping is sent) and the drops on
   special-purpose addresses. Nothing may open a connection to a monitoring service, and the rules
   live in their own chains (`from_alert_egress`, `alert_smtp_targets`, `alert_heartbeat_targets`),
   so they do not touch Keycloak's.

   The first version of this decision pinned the relay's resolved addresses and compared them at every
   deployment. The independent review (M1) found three problems with that. The comparison also ran
   for `--rollback` and `--check`, so a change of Resend's load-balancer addresses would have blocked
   an emergency rollback. Between deployments, mail to new addresses would have been dropped
   silently. And the pinning added no authenticity: Alertmanager verifies the relay's certificate
   against `HOOKRELAY_ALERT_SMTP_HOST`. The relay's addresses are therefore not part of the policy by
   default; a test alert after each change of the email settings proves that path.
4. *Alert email.* Alertmanager cannot read the environment, so `deploy.sh` renders its configuration
   (`deploy/observability/bin/render-alertmanager.py`) into `HOOKRELAY_RUNTIME_DIR`. Routing and
   inhibition are copied byte for byte from `deploy/observability/alertmanager.yml`: first the
   heartbeat to `heartbeat` (decision 9), then `HookRelayAlertEmailFailing` to `heartbeat-fail`
   (decision 10), then `critical` to `page` (repeat 4 h), `warning` and `info` to `ticket` (24 h),
   and the inhibition rules (five here; ADR-041 adds the two email holds). With
   `HOOKRELAY_ALERT_RECEIVER=email` `page` and `ticket` mail `HOOKRELAY_ALERT_SMTP_TO` through
   `HOOKRELAY_ALERT_SMTP_HOST`. TLS is always required; the subject names the receiver; the login is
   `HOOKRELAY_ALERT_SMTP_USERNAME`, and the password is the rendered secret file
   `alertmanager-smtp-password` (`smtp_auth_password_file`, ADR-025), never a configuration value.
   The TLS mode is explicit: port 465 renders `smtp_force_implicit_tls: true` (TLS from the first
   byte) and 587 renders `false` with `smtp_require_tls: true` (STARTTLS or no delivery). Alertmanager
   v0.35.1 would guess implicit TLS from port 465 anyway and skips the STARTTLS check then
   (`notify/email/email.go`); the explicit setting keeps it independent of that guess. Either way it
   verifies the relay's certificate against `HOOKRELAY_ALERT_SMTP_HOST`.
   The settings are provider-agnostic. The chosen provider is **Resend** (maintainer decision
   2026-12-12): `smtp.resend.com`, port 465, user name `resend`, and as the password a Resend API key
   used by Alertmanager only, so it can be revoked without touching Keycloak's or the backend's key.
   The sender is an address on the environment's notify domain, verified in Resend: on the beta host
   `alerts@notify.beta.hook-relay.dev`, in production `alerts@notify.hook-relay.dev` (maintainer
   decision 2026-12-12; a beta subdomain keeps the beta's sending reputation and its API key's
   domain restriction apart from production's). The code is domain-agnostic: the address is a
   setting. `deploy.sh` enforces the domain shape (maintainer, 2026-12-12) with the helper that checks
   the Keycloak SMTP sender too (`check_notify_sender`, one implementation for every sender, decision
   52): the beta host's sender must be on `notify.beta.<domain>`, production's on `notify.<domain>`
   and never on `notify.beta.` or `notify.staging.`, where `<domain>` has at least two labels of
   `[a-z0-9-]`, compared in lower case, and placeholder domains are refused; so a beta environment
   file copied to production, or the reverse, cannot send as the other host. The staging host sends no
   mail.
   The secret keeps the repository's `<component>-smtp-password` naming (as `keycloak-smtp-password`).
5. *Fail closed.* Email is required on the beta host and in production. `deploy.sh` and the renderer
   refuse any other mode, placeholders (the example file itself), a missing secret (the SMTP password
   or the heartbeat's ping URL) or a relay port or heartbeat HTTPS the loaded firewall does not admit.
   `HOOKRELAY_ALERT_RECEIVER=private` is accepted only with
   `HOOKRELAY_ENVIRONMENT=staging`. It adds `compose.alert-private.yml`, which removes the secrets
   (the SMTP password, the ping URL and its derived `/fail` URL) and the `alert-egress` network. The
   receivers `page`, `ticket`, `heartbeat` and `heartbeat-fail` then have no integration:
   every alert is routed, grouped and inhibited exactly as on the beta host and is visible with its
   receiver in Alertmanager's API, which is the game day's routing evidence, but nothing is sent.
   We chose a null receiver over a webhook sink on the private network: a sink would add one more
   image and service, and the API already shows the routing. The staging host is proved by two facts
   of its environment file, both checked by `deploy.sh` itself, not only by the renderer:
   `HOOKRELAY_ENVIRONMENT=staging`, and a `HOOKRELAY_PUBLIC_HOST` that is exactly one label under
   the project's staging zone `staging.hook-relay.dev` (`api.staging.hook-relay.dev`; one constant,
   `staging_domain`, in `deploy.sh`; anchored at the end, so `api.hook-relay.dev.staging.example.org`
   and `api.staging.hook-relay.dev.example.org` are refused, re-review L-a). The host name is the
   name Caddy's certificate and the DNS record are issued for, so a staging file copied to the beta host stays refused even after its
   `HOOKRELAY_ENVIRONMENT` line is edited (review L1). `HOOKRELAY_ENVIRONMENT` itself must be exactly
   `beta`, `staging` or `production`.
6. *Grafana* provisions the Prometheus datasource and the three dashboards of
   `deploy/observability/grafana` read-only. It has one administrator, whose password is the rendered
   secret `grafana-admin-password` (`GF_SECURITY_ADMIN_PASSWORD__FILE`, read on the first start).
   Anonymous access, sign-up, plugin installation, update checks, external snapshots and Grafana's
   own alerting are off, and every data-source plugin except Prometheus is disabled.
7. *Access.* Nothing is published (Docker publishes no port of a container that joins only internal
   networks), nothing is routed through Caddy, and there is no DNS name. Operators use
   `docker compose exec` or an SSH tunnel to the `obs` address: Grafana `172.33.0.30:3000`,
   Prometheus `172.33.0.10:9090`, Alertmanager `172.33.0.20:9093` (deploy/README.md, Monitoring).
8. *Hardening and limits.* Each image runs as its own non-root user, with a read-only root
   filesystem, no capability, `no-new-privileges`, read-only configuration directories, no Docker
   socket and named data volumes. The limits are Prometheus 384 MiB / 0.5 CPU, Alertmanager 128 MiB /
   0.25 CPU and Grafana 384 MiB / 0.5 CPU. Prometheus keeps 15 days or 2 GB (binary units), whichever
   comes first, and Alertmanager keeps five days. After every deployment, `--recreate-*` modes
   included, Prometheus and Alertmanager get SIGHUP, so a changed rule or configuration file is
   loaded (their lifecycle APIs stay off). The smoke check then requires each one's
   `*_config_last_reload_successful` to be 1, with a success timestamp after the signal. A broken
   file therefore fails the deployment instead of leaving the old configuration running unnoticed
   (review L2).
9. *Dead man's switch (Healthchecks.io).* `HookRelayAlertingHeartbeat` (`vector(1)`, severity
   `info`) always fires, and no inhibition rule targets it except decision 10's. Its own first route sends it only to the
   receiver `heartbeat`, so no severity route ever mails it (maintainer decision 2026-12-12, which
   replaced the daily `ticket` mail of the first version). The route's timing is `group_wait` 10 s,
   `group_interval` 1 m and `repeat_interval` 4 m: a ping 10 seconds after the alert first arrives,
   then one every 4 to 5 minutes (a repeat is sent at the first group tick after `repeat_interval`).
   On the beta host and in production the receiver is one `webhook_configs` entry:
   `url_file: /run/secrets/alertmanager-heartbeat-url`, `send_resolved: false`, `max_alerts: 1`,
   `timeout: 10s`, and no `payload`, so Alertmanager sends its default webhook message (maintainer
   decision 2026-12-12; the first version sent a constant body). Each field exists in Alertmanager
   v0.35.1 (`notify/webhook/config.go`, `WebhookConfig`: `URLFile`, `MaxAlerts`, `Timeout`), whose
   notifier reads the URL file at every send, trims it, and passes POST errors through
   `notify.RedactURL` (`notify/webhook/webhook.go`). A capture of what the pinned Prometheus and
   Alertmanager send for the heartbeat (2026-12-12, a local receiver in place of Healthchecks.io) is
   one POST of about 1.9 kB with `User-Agent: Alertmanager/0.35.1` and `Content-Type:
   application/json`. Its body has `receiver`, `status`, `alerts` (one: labels `alertname`,
   `environment` and `severity`, the annotations `summary`, `description` and `runbook_url`,
   `startsAt`, `endsAt`, `generatorURL` and `fingerprint`), `groupLabels`, `commonLabels`,
   `commonAnnotations`, `routeLabels`, `externalURL`, `notification_reason`, `version`, `groupKey`
   and `truncatedAlerts`. Every value is fixed text of the rule file or of the deployment's
   environment name, except two: `generatorURL` and `externalURL` name Prometheus's and
   Alertmanager's external URLs, `http://localhost:9091` (with the rule's expression) and
   `http://localhost:9093`, the operator's ends of the SSH tunnel (decision 11); before that decision
   they carried Docker's short container IDs. Neither is secret. No tenant data, credential or ping
   URL is in it. The ping URL holds the check's secret
   UUID, so it is the secret `alertmanager-heartbeat-url`, rendered to tmpfs (ADR-025), never part of
   the rendered configuration, and never in a log, a test or a pull request; `render-secrets.sh` and
   `deploy.sh` accept only one `https://` line on port 443 without credentials or query (no
   template braces either: Alertmanager templates the URL). Each host has its own check (maintainer
   decision 2026-12-12). Production's is a simple check with a period of 5 minutes and a grace time
   of 10 minutes, which notifies the maintainer when no ping has arrived for 15 minutes. The beta
   host's is a cron check, `*/5 4-18 * * *` in UTC with a grace time of 10 minutes, because the beta
   host shuts down every day at 19:00 UTC and is started by hand. The schedule is configured in
   Healthchecks.io only; nothing in the repository changes with it. That covers what the host cannot report about
   itself: off, locked, cut off, Prometheus or Alertmanager down, or the path between them broken
   (docs/runbooks/incident-response.md, Dead man's switch). Each deployment's smoke check requires the
   heartbeat active in Alertmanager for `heartbeat` alone; it never contacts Healthchecks.io, so a
   provider outage cannot fail a deployment. On the staging host (private mode) there is no egress
   and no ping, and the heartbeat active for the null receiver `heartbeat` is the positive check of
   the routing.
10. *Alert email failure signal (maintainer decision 47, 2026-12-13; release v0.3.1).* The heartbeat
   proves that Alertmanager is alive and routing, not that its mail arrives. So a sustained failure
   of alert email now turns the host's Healthchecks.io check down, and Healthchecks.io notifies the
   maintainer through its own mail:
   - *Input.* Prometheus scrapes Alertmanager's `/metrics` (job `alertmanager`, target
     `172.33.0.20:9093`, instance label `alertmanager:9093`; locally `alertmanager:9093`). Alertmanager
     v0.35.1 exports `alertmanager_notifications_failed_total{integration, reason}` with value 0 for
     every integration and each of its 13 failure reasons from its start (`notify/metrics.go`,
     `InitializeFor`; the per-receiver label is behind a feature flag that is off), so the first
     failure counts. Its retry stage (`notify/retry_stage.go`) retries a notification with
     exponential backoff until the flush's deadline, which is the route's group interval
     (`app/app.go`: at least 10 s; 5 minutes for `page` and `ticket`), and counts it as failed once,
     after the last attempt. The email notifier treats connection, TLS, login and SMTP command
     errors as retryable (`notify/email/email.go`). A pending group is tried again at every group
     interval, because a failed notification writes no notification-log entry. So a relay error that
     a retry overcomes never counts, and a broken path adds one failure per pending group about every
     5 minutes. `alertmanager_notification_requests_failed_total` counts every attempt instead and
     was not chosen: one short outage adds many.
   - *Rule.* `HookRelayAlertEmailFailing` (critical):
     `sum(increase(alertmanager_notifications_failed_total{job="alertmanager", integration="email"}[10m])) > 0`
     for 10 minutes. One failure keeps the 10-minute increase above 0 for less than 10 minutes (the
     window holds the samples before and after the step for 10 minutes minus a scrape interval), so
     it can never satisfy the `for` clause, nor can several failures of one moment; failures every
     5 minutes keep it true. It fires 10 minutes after the first failed notification, about 15
     minutes after the first failed attempt. Measured on the pinned images (2026-12-13, an
     unresolvable relay, a local receiver in place of Healthchecks.io, a page alert posted at 0:00):
     the first attempt at 0:30, 15 attempts per 5-minute flush, failures counted at 5:30, 10:30,
     15:30 and 20:30, the first `/fail` POST (about 2.3 kB, `User-Agent: Alertmanager/0.35.1`) at
     15:51, repeated every 4 minutes, and no success ping while it fired. The test alert ended at
     17:03 (nothing left to mail); the alert resolved 9:58 after the last failure, and the next
     success ping came 23 s later. Neither the ping URL nor its UUID was in Alertmanager's log;
     Prometheus held 655 series of job `alertmanager`. Mail that is never attempted cannot fail:
     while no alert needs mailing, a broken path stays unseen.
   - *Route and receiver.* Its own route, second after the heartbeat's and before every severity
     route, sends it only to `heartbeat-fail` (`group_wait` 10 s, `group_interval` 1 m,
     `repeat_interval` 4 m), never to `page` or `ticket`. In email mode that receiver is the
     heartbeat's webhook with `url_file: /run/secrets/alertmanager-heartbeat-fail-url`,
     `send_resolved: false` (a resolved alert must not signal again), `max_alerts: 1`, `timeout: 10s`
     and Alertmanager's default message of this alert, which Healthchecks.io stores like the
     heartbeat's (fixed text of the rule file and the environment name). Healthchecks.io's pinging
     API documents `<ping URL>/fail` as the failure signal of both the UUID and the slug URL forms, for
     HEAD, GET and POST. Its open-source code (`hc/api/models.py`, `Check.ping`, version 5.0.3) sets
     the check down on a failure signal whatever its schedule, creates a status flip (and so a
     notification) only when the status changes, keeps a down check down until a success ping, and
     notifies on that up flip; a paused check leaves the paused state on any signal unless its
     "Pinging a Paused Check" option says otherwise. So the repeat every 4 to 5 minutes notifies
     nothing new, and it turns the check down again if a success ping that was still in flight
     arrived after the first signal. On the beta host's cron check a failure signal outside 04:00 to
     18:59 UTC marks it down at once as well. That the hosted service behaves as its code does is
     not verified here: the procedure in deploy/README.md proves it once on the beta host.
   - *Inhibition.* A fifth rule, the one exception to the heartbeat's exemption: while
     `HookRelayAlertEmailFailing` fires it inhibits `HookRelayAlertingHeartbeat` (target exactly that
     alert, no `equal`), so no success ping turns the check up while email fails. It silences nothing
     else, and the two catch-all rules (`HookRelayHostLocked`, `HookRelayTargetDown`) now exclude
     `HookRelayAlertEmailFailing` as they exclude the heartbeat: otherwise a backend outage whose page
     cannot be mailed would silence the very alert that reports it. When email works again the alert
     resolves, the heartbeat's next ping (within a minute of the end of the inhibition, as its
     repeat interval has passed) turns the check up, and Healthchecks.io notifies.
   - *The `/fail` URL without a new secret.* `deploy/bin/render-secrets.sh` derives the file
     `alertmanager-heartbeat-fail-url` from `alertmanager-heartbeat-url` (the URL with `/fail`
     appended) like `keycloak.conf`, refuses it in the store, and now refuses a ping URL that is
     already a signal URL (a trailing `/`, `/fail`, `/start`, `/log` or an exit status), for which
     `/fail` appended would not be the check's failure signal. Compose mounts it into Alertmanager
     only. `deploy.sh` requires it in email mode, compares it with the ping URL plus `/fail` in
     Python without printing either, refuses it on the staging host, compares the mounted file at
     every deployment like the other two (a difference recreates Alertmanager), and its smoke
     requires the `alertmanager` target up. While the alert fires, the smoke accepts the heartbeat
     inhibited by it (instead of active) and says "ALERT EMAIL IS FAILING", so a relay outage fails
     neither a deployment nor a rollback. A host rendered by v0.3.0's script has no such file, so
     v0.3.1 is deployed through `unlock.sh`, which renders first (docs/release-notes/v0.3.1.md).
   Alternatives rejected: Healthchecks.io's keyword filtering of the request body (one URL, the
   failure keyed on the alert name in the body) needs a setting of each check in Healthchecks.io
   that nothing in the repository checks, and it would make a heartbeat message that ever carried
   that name a failure; a second Healthchecks.io check for email alone would be one more URL and
   check per host to keep; deriving the URL in `deploy.sh` would make it a writer of secret files;
   a count of failures (at least two in 15 minutes, no `for`) fires on one outage that fails two
   groups at once.

**Consequences.**

- *Memory.* The container limits now add up to 6,528 MiB of the 8,192 MiB of `Standard_B2s_v2` (the
  beta and the staging host), leaving 1,664 MiB outside the limits, above the 1,536 MiB that
  `scripts/verify-compose-prod.py` (rule `memory-budget`) keeps free for the kernel, page cache, Docker
  and the JVMs' memory outside their limits' accounting (AUTH_PLAN.md 5.10). Limits are ceilings: G-A4
  of the game day measures the real headroom (at least 512 MiB available under load).
- *Two third-party dependencies.* Alert delivery depends on an SMTP relay provider: its
  availability, its rate limits, and its handling of alert content, which carries alert names,
  labels and annotations but never tenant data (ADR-022 decision 3). The dead man's switch depends
  on Healthchecks.io, which receives the heartbeat alert's default webhook message, and while alert
  email fails `HookRelayAlertEmailFailing`'s (decision 10; the same shape, decision 9: its
  labels and annotations, timestamps, fingerprint, the two tunnel URLs in `generatorURL` and
  `externalURL`, and the `User-Agent`), Alertmanager's source address and the time
  (dependency-review.md, "Healthchecks.io"). Healthchecks.io stores the body, so whatever is added to
  the heartbeat rule's labels or annotations, or to Prometheus's external labels, later reaches it. An outage there raises false alarms or misses
  one; it never blocks a deployment.
- *Accepted risk: alert email depends on Resend.* Alert email depends on Resend being available and
  on the shared Resend team's quota (decision 18 of the maintainer's list, 2026-12-12). In v0.3.0
  only Alertmanager sends through Resend (Keycloak's SMTP and the backend's email come later, and
  will share the team's quota). Decision 47 (accepted by the maintainer, 2026-12-13; decision 10,
  release v0.3.1) is in place before either is enabled on the beta host: a sustained failure of alert
  email turns the host's Healthchecks.io check down and Healthchecks.io notifies the maintainer by
  its own mail. What remains: Healthchecks.io's mail is then the only notification path (an outage
  of Healthchecks.io, or of the mailbox it writes to, during a Resend outage leaves the maintainer
  uninformed); the signal comes about 15 minutes after the first failed attempt; and only mail that
  Alertmanager tries to send can fail, so while no alert needs mailing a broken path stays unseen
  until the next alert or test alert. The beta host's procedure in deploy/README.md ("Prove the
  failure signal") proves the path once on the host, step 0 of E7 of the transactional email plan.
- *SMTP egress to any public address on one port.* Alertmanager, and only Alertmanager, could send
  mail on port 465 to any public SMTP server, not only Resend's. It is a pinned upstream image with
  a rendered configuration and no input from tenants. Pinning remains available as an option
  (`HOOKRELAY_ALERT_SMTP_V4`) for a provider with published static addresses.
  `smtp.resend.com` is a CNAME to an AWS network load balancer in `us-east-1` (two IPv4 addresses on
  2026-12-12), which Resend does not promise to keep, so it is not pinned.
- *HTTPS egress to any public address.* With the dead man's switch, a compromised Alertmanager could
  reach any public address on TCP 443, not only Healthchecks.io: it could send what it holds (alert
  content, its configuration, the SMTP password and the ping URL) to a server of the attacker's
  choice. Healthchecks.io's ping API documentation names no stable address list for `hc-ping.com`
  (four IPv4 addresses on 2026-12-12), so pinning them would break the switch at any change; the source is still only `172.34.0.20`, and the
  special-purpose, platform and IPv6 drops apply first. The same container could already send mail
  to any public SMTP server, so the added exposure is a second port, not a new class of path.
  Self-hosting the check endpoint, or an egress proxy with a host allowlist, would narrow it; both
  are later options.
- *A silent host is reported within about 15 minutes, from outside.* The dead man's switch
  (decision 9) notifies the maintainer when the pings stop, whatever the cause on the host.
  On the beta host only within its schedule: from 19:00 to 04:00 UTC Healthchecks.io expects no
  ping, so an outage in that window is reported at 04:10 UTC at the earliest. A beta host started
  outside the window keeps the check green. If the beta host is usually started later than 04:00 UTC,
  the cron's start hour must move with it, or every morning brings a false alarm. Accepted
  trade-offs: nothing watches the beta host from 19:00 to 04:00 UTC, and a beta host started at night
  whose unlock fails is still caught by the external beta host check (the locked host's API answers
  502, 503 or 504, which fails the run). Healthchecks.io's notification emails are sent by Healthchecks.io
  itself, not by Resend, so the notification address should not be a mailbox that depends on
  anything HookRelay operates. The pings do
  not cover the email path: a revoked API key, a relay outage or a blocked SMTP port stops alert
  email while the pings go on. Decision 10 reports such a failure through the same check once email
  has failed for 10 minutes; a test alert after every change of the email settings is still the
  check of the path itself (deploy/README.md, Monitoring). On the beta host that report has a
  late-evening gap: the alert fires about 15 minutes after the first failed attempt, so a failure
  that starts after about 18:45 UTC is not signalled before the 19:00 UTC shutdown. Prometheus
  restores a pending alert's `for` state only after an outage of at most 1 hour
  (`--rules.alert.for-outage-tolerance`, default 1h, not changed), so after the night the rule starts
  from nothing, and the signal comes only once Alertmanager fails to mail something again for 10
  minutes. Accepted with the unwatched hours from 19:00 to 04:00 UTC above, as a consequence of the
  daily shutdown; a test alert after the start covers an evening in doubt
  (docs/runbooks/incident-response.md, "Alert email failing").
- *Host resources unmonitored.* No node exporter or cAdvisor runs, so the host's memory, disk and
  CPU have no alert, and `HookRelayHostLocked` and `HookRelayHostStateMissing` cannot fire (review L4).
  This is a follow-up of the R9.2 game day (G-A4), which measures the headroom by hand.
- *Scrape path through the application networks.* Prometheus joins `edge` and `data` with fixed
  addresses, and the firewall pins each of its two scrape flows. A dedicated internal scrape network
  (Prometheus, the backend and RabbitMQ) would be cleaner. It would change both application services'
  networks and the firewall, so it is a follow-up (review L3), not part of this change; the deferral
  was accepted by the maintainer on 2026-12-12.
- *Rolling back across this release.* `deploy.sh --rollback` changes the backend image only. A
  checkout of an older release needs the host's Healthchecks.io check paused, the three new secrets
  removed from the store and the
  `HOOKRELAY_ALERT_*` lines removed from `deploy/.env.prod` first: the old `render-secrets.sh` refuses
  unknown names (the next unlock after a reboot would fail), and the old `deploy.sh` refuses unknown
  settings (deploy/README.md, Upgrades).
- *Three more images to patch.* Scans start with four exceptions, approved by the maintainer on
  2026-12-12: x/net's HTML parser is not linked into the Prometheus and Alertmanager binaries;
  Grafana's OpenFGA serves only the Zanzana authorization, which is off; and Grafana's Tempo plugin
  is disabled. Prometheus v3.17.x carries the fix of that HTML parser (not of the later x/net advisory
  CVE-2026-97044), so its bump is a follow-up. Grafana 13.3.4 no longer reports OpenFGA; the other three
  exceptions, and the monitoring images' later ones, run until 2027-01-25, renewed by the maintainer on
  2026-12-27 (docs/dependency-review.md, "Image exceptions renewed on 2026-12-27").
- *Mandatory upgrade steps for the beta host.* Before its first deployment of a release with this
  change, the operator must do four things: add the three secrets to the SOPS store, set the relay's
  port and `HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true` in `egress.conf` and reload the firewall, set the
  new settings in `.env.prod`, then render and deploy (deploy/README.md, Upgrades). `deploy.sh`
  refuses until all four are done. The release notes are docs/release-notes/v0.3.0.md, which the
  release workflow puts in front of the generated notes (docs/release-process.md, Release notes).
- *Monitoring that dies with its host.* A host that is off, locked (its secrets are tmpfs, ADR-025)
  or out of disk cannot report itself. While a host is locked, Alertmanager (email mode) and Grafana
  cannot start because their secret files are missing, while Prometheus can. The dead man's switch
  reports all of these from outside, per host. The external beta host check stays as well: it sees
  the API itself, from GitHub's runners, and does not depend on Alertmanager.
  `HookRelayHostLocked` and `HookRelayHostStateMissing` still need a node exporter, which this
  decision does not add, so they remain `promtool`-tested only.

**Alternatives rejected.**

- *A staging-only overlay* (the first plan of R9.2 P1): beta and production would still have no
  alerting.
- *Prometheus in the backend's network namespace:* it loses its network whenever the backend is
  recreated, and it still cannot reach 15692.
- *Pinning the relay's resolved addresses by default* (the first version of decision 3): it blocks
  emergency rollbacks, drops mail silently between deployments when the provider's addresses change,
  and adds no authenticity over Alertmanager's certificate check.
- *Both SMTP ports, like Keycloak's rule of the time (465 alone since AUTH_PLAN D-A25):* one
  configured port is enough, and narrower.
- *A marker file `/etc/hookrelay/staging` as the second staging fact:* it would be one more piece of
  host state to provision and to keep off the other hosts. The public host name already exists, is
  validated, and is what the host's certificate and DNS record are issued for.
- *Off-host Prometheus and Alertmanager:* this is a hosted service with its own credentials and
  data-processing terms. It is the right answer to "monitoring dies with its host", but it is a
  later decision.
- *Grafana through Caddy:* that is a public login surface for an operator tool.
- *Grafana-managed alerting:* rules stay in Git (ADR-022).
- *A daily heartbeat mail to `ticket`* (the first version of decision 9): a broken path is noticed
  after a day at best, and only if someone notices a mail that did not arrive. Replaced by the dead
  man's switch on 2026-12-12.
- *Pinning Healthchecks.io's addresses:* no stable list is published; every address change would
  stop the pings and raise a false alarm until the list is updated.
- *A self-hosted Healthchecks instance:* it would have to run off the monitored host to be useful,
  which is the off-host decision below in another form. Healthchecks is BSD-licensed and
  self-hostable, so moving later changes only the ping URL.

**Rollback.** Remove the three services, the networks `obs` and `alert-egress` and the three secrets
from `compose.prod.yml`, then deploy with `--remove-orphans` (`deploy.sh` does this). The volumes
`prometheus_data`, `alertmanager_data` and `grafana_data` hold no product data. The firewall rules
for addresses without containers admit nothing.

**Verification.** `scripts/verify-compose-prod.py` checks this statically: its rules
`monitoring-services`, `monitoring-config`, `monitoring-validate` (promtool and amtool in the pinned
images), `alert-receivers`, `memory-budget`, `egress-policy` and `secret-files`, also with
`compose.smtp.yml` and `compose.alert-private.yml`. With `--live` it checks `live-monitoring`,
`live-grafana` and `live-alert-routed`. In the last, the stopped backend's `HookRelayTargetDown` is
active in Alertmanager for `page`, and Alertmanager's log shows a failed attempt to mail it (the
smoke's relay never resolves) before the log scan reads that log, while `HookRelayAlertingHeartbeat`
stays active, not inhibited, for `heartbeat` alone; `live-monitoring` also checks that the heartbeat's webhook reads its URL from
the secret file and that the URL (a host that never resolves, so nothing is contacted) is in neither
Alertmanager's configuration nor its log. Every generic live rule now covers the three services as
well. `promtool test rules` covers the heartbeat, and amtool's route tests send it to `heartbeat`
(also with `severity=critical`), never to `ticket`. For decision 10: `promtool test rules` proves one
failure and two failures at once silent, a failure every 5 minutes firing after 10 minutes, the
recovery resolving and webhook failures ignored; amtool sends `HookRelayAlertEmailFailing` with
`severity=critical` to `heartbeat-fail`; the static rule `alert-receivers` checks its route, the
fifth inhibition rule (it mutes the heartbeat and no other alert of the rule file; nothing else mutes
the heartbeat; nothing mutes it) and the `heartbeat-fail` webhook in email mode, and
`monitoring-config` the scrape job; `live-monitoring` checks the `alertmanager` target up, the email
counter in Prometheus and the mounted `/fail` URL equal to the ping URL with `/fail`, and
`live-email-failure-signal` posts the alert: active for `heartbeat-fail` alone, the heartbeat
inhibited by it and `HookRelayTargetDown` still active for `page`, a failed attempt of the `/fail`
signal in the log, and neither URL in Alertmanager's configuration or log. The unit tests are
`scripts/test_verify_compose_prod.py`, `test_render_alertmanager.py`, `test_load_egress_policy.py`,
`test_deploy_script.py` (with the receiver gate tested against a renderer that accepts everything),
`test_render_secrets.py` and `test_verify_observability.py`. On a host the firewall is proved by
`deploy/egress/verify-egress.sh` (monitoring probes from each service's own namespace, a
connection to the relay, and with the dead man's switch a public address's 443), which has not run
on a host yet.

**Accepted (maintainer, 2026-12-12).** The lead's earlier recommendations:

1. *Relay egress:* public addresses on the one configured port, with optional pinning
   (`HOOKRELAY_ALERT_SMTP_V4`; decision 3). Alternative: pinning by default, rejected above.
2. *Second staging fact:* `HOOKRELAY_PUBLIC_HOST` exactly one label under `staging.hook-relay.dev`
   (decision 5). Alternatives: the domain-agnostic pattern
   `^[a-z0-9]([a-z0-9-]*[a-z0-9])?\.staging\.[a-z0-9-]+\.[a-z]{2,}$`, which admits any domain's
   staging zone, or a marker file, rejected above.
3. *Scrape path deferral:* Prometheus keeps its fixed addresses on `edge` and `data`; a dedicated
   internal scrape network is a follow-up (review L3; Consequences).
4. *The Alpine entries' extension to Grafana* (`deploy/trivyignore.yaml`): the BusyBox and OpenSSL
   entries approved on 2026-12-05 also match Grafana's Alpine 3.24.4 base, with the same package
   versions as Caddy's, and their statements cover Grafana (BusyBox without httpd, no OpenSSL QUIC
   user). Approved by the maintainer on 2026-12-12.

**Decided otherwise by the maintainer (2026-12-12).** Two recommendations were replaced:

5. *Heartbeat:* not one `ticket` mail a day but the Healthchecks.io dead man's switch of
   decision 9, with TCP 443 to public addresses from Alertmanager only (decision 3).
6. *Sender on the beta host:* not the production notify domain but its own subdomain,
   `alerts@notify.beta.hook-relay.dev` (decision 4).

**Answered by the maintainer (2026-12-12)**, the lead's proposals of the same day:

7. *Check timing:* Accepted (maintainer, 2026-12-12) for production: a simple check, period 5
   minutes, grace 10 minutes, against pings every 4 to 5 minutes. Changed for the beta host: a cron
   check, `*/5 4-18 * * *` in UTC, grace 10 minutes (Consequences). Healthchecks.io rate-limits a
   check pinged more than 5 times a minute, far above this.
8. *A separate switch for the HTTPS egress:* Accepted (maintainer, 2026-12-12).
   `HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true` in `egress.conf`, not derived from
   `HOOKRELAY_ALERT_SMTP_PORT`; `deploy.sh` requires it with email.
9. *Ping URL shape:* Accepted (maintainer, 2026-12-12). One `https://` line on port 443, without
   credentials, query or template braces, checked by `render-secrets.sh` and `deploy.sh` without
   printing it.
10. *Ping body:* Changed (maintainer, 2026-12-12): Alertmanager's default webhook message, not the
    constant `payload` of the proposal. `send_resolved: false` and `max_alerts: 1` stay (only the
    heartbeat is in its group). What it sends is in decision 9.
11. *External URLs:* Accepted (maintainer, 2026-12-12), in this change rather than as a follow-up;
    the proposal had been to leave the container host names. Prometheus runs with
    `--web.external-url=http://localhost:9091` and Alertmanager with
    `--web.external-url=http://localhost:9093`, the local ports of the documented SSH tunnel
    (deploy/README.md, Monitoring), fixed in `compose.prod.yml` like Grafana's
    `GF_SERVER_ROOT_URL=http://localhost:3000/`. The links of every alert email (`generatorURL`, the
    Alertmanager link) open through the tunnel, and the ping's `generatorURL` and `externalURL` no
    longer carry Docker's short container IDs. Without a path the route prefix stays `/`: checked
    on the pinned v3.16.0 and v0.35.1 (2026-12-12), `/-/ready`, `/-/healthy`, `/api/v1/alerts`,
    `/api/v1/alertmanagers`, `/api/v2/alerts` and `/api/v2/status` answer 200, Prometheus still
    sends to `http://<alertmanager>:9093/api/v2/alerts`, and the captured webhook carries
    `externalURL` `http://localhost:9093` and `generatorURL`
    `http://localhost:9091/graph?g0.expr=...`. `scripts/verify-compose-prod.py` checks both flags
    (rule `monitoring-services`) and, with `--live`, Prometheus's flag and the alerts' source links.
    Rejected: the `obs` addresses, which no operator's browser reaches.

## ADR-041: Transactional email: PostgreSQL email outbox, provider port, Resend HTTPS adapter, encrypted content at rest

**Status.** Proposed (decision D-E26 of [EMAIL_PLAN.md](EMAIL_PLAN.md)), implemented by
milestones E1 to E6 (2026-12-12) with the maintainer's answers to Q-E01 to Q-E06 and requirements
R1 to R11; the decisions it rests on are D-E01 to D-E72 of that plan, which the maintainer has
approved or confirmed (the last, D-E72, on 2026-12-14). By the maintainer's decision of 2026-12-13
this ADR stays Proposed until the email pull request merges and becomes Accepted in that pull
request.

*Context.* HookRelay must send invitation links and security notifications by email. Sending from
a request thread or inside a business transaction would tie the action to the provider's
availability and break AGENTS.md rule 9 (no network call in a transaction); a broker queue would
add a second source of truth for something PostgreSQL already holds; invitation links are
secrets; and one Resend team (account) with shared quotas serves every environment (D-E58).

*Decision.*

1. **Outbox.** Every email is a row of `email_messages` (V36), one per recipient, inserted in the
   triggering transaction; a rolled-back action sends nothing. The dispatch loop (`EmailDispatchJob`,
   scheduler loop 7) claims due rows with `FOR UPDATE SKIP LOCKED` under a lease, sends outside any
   transaction, and records the outcome with writes fenced on the lease. Delivery is at least once
   with provider idempotency keys (D-E08, R5): every request carries the message ID as Resend's
   idempotency key and a byte-identical body, and every retry falls within the key's 24-hour window,
   so Resend answers a retry after a crash or a lost outcome with the first send's ID instead of
   sending again; a second copy remains possible (a key the provider did not keep, a database
   restored from before a send; EMAIL_PLAN Section 7.4). Every timestamp of the table
   comes from the application clock (D-E30), so the hosts' clocks are assumed NTP-synchronized to
   within seconds; retention alone uses the database clock.
2. **Fixed deadline.** A message expires at `min(first due + retry.max-age (23 h), kind deadline)`,
   written once (R4); retries back off exponentially with jitter (counted failures only, D-E66);
   rate limits, quota and authentication holds release rows unchanged and pause the instance in
   memory; nothing ever moves the deadline.
3. **Budget.** A per-environment daily (UTC calendar day) and rolling 31-day budget is counted
   durably from the table under an advisory lock at claim time (D-E45); over it, rows wait, never
   fail, until their deadline.
4. **Content at rest.** The rendered envelope is frozen and encrypted at enqueue under the master
   key (ADR-010 amendment); every terminal transition wipes content and the invitation token's hash;
   terminal rows keep metadata for 30 days (retention rule R11, `SENT` rows at least 32 days for the
   budget) and the address of a deleted user is erased (Section 14.2).
5. **Provider port.** `EmailSender` with two adapters: Resend's HTTPS API through `RestClient` on
   Apache HttpClient 5 with strict timeouts and a bounded response, and a local capture adapter
   refused under `prod`. The base URL is pinned to `https://api.resend.com` in production (CFG-20);
   the API key is a file secret only.
6. **Policy.** Recipients are derived server-side (D-E14); a send-time check
   (`OrganizationEmailSendPolicy`) re-reads eligibility and the invitation's token before each
   send, backstopping the transactional cancellation of Section 8.4. Security notifications never
   fail or roll back their action (savepoints, D-E29, R10); invitation emails are atomic with the
   invitation. Per-address, per-inviter and per-organization caps bound abuse (Section 15).
7. **Templates.** A JDK-only renderer with typed, sanitized, escaped parameters and an allowlist of
   dashboard links; the invitation link is the only secret any mail carries.
8. **Production rules.** Email enabled requires the organization's policy bean (D-E64); under
   `prod`, the console requires email (CFG-21, D-E51), the provider must be Resend, and the loop must
   be scheduled.

*Consequences.* Email survives provider outages up to 23 hours without operator action and never
blocks an API request; the queue adds one table, one loop and eleven kinds to observe
(`hookrelay.email.*`, the alerts of `deploy/alerts/hookrelay.rules.yml`, the runbook
[`runbooks/email-delivery.md`](runbooks/email-delivery.md)). Metadata (address, kind, organization)
is readable by a database reader for up to 30 days. HookRelay sees only the provider's acceptance,
not inbox delivery (no bounce feed yet). Alert mail shares the Resend team (D-E58): when the team's
quota is used up or Resend is down, the email alerts that report it cannot be delivered by email
either. The heartbeat alone would not detect that, because it proves that alerting runs, not that a
notification arrived; since v0.3.1, decision 47 of ADR-040 routes a sustained failure of alert email
(`HookRelayAlertEmailFailing`) to Healthchecks.io's `/fail` and holds the heartbeat back. Proving that
path on the beta host before Keycloak SMTP or the backend's email is enabled there is D-E70 (accepted
by the maintainer on 2026-12-13, step 0 of E7; review M6). The dashboard and the backend must be
deployed together for the invitation API change of E3 (D-E20). The provider, as the maintainer
confirmed on 2026-12-13 (D-E31, Q-E03): Resend's Terms of Service were accepted when the account was
created (the acceptance was confirmed on 2026-12-13; the original signup time was not retrieved),
its data-processing agreement is accepted through those terms (DPA sections 1 and 12) and was
reviewed, and its published subprocessors were reviewed and accepted. Resend processes the mail of
all three notify domains in the Asia Pacific (Tokyo) region, `ap-northeast-1`, and stores account
data in the United States, per its documentation; these are the data locations, not a claim of
compliance with any residency rule. The account is on the Free transactional plan (100 emails a
day, 3,000 a month, 3 of 3 domains, 10 requests per second) and no paid or pay-as-you-go upgrade is
authorized; R11 keeps an upgrade a configuration change should one be approved. Evidence:
`EmailOutboxIntegrationTest`, `EmailFailureInjectionIntegrationTest`, `InvitationEmailHttpIntegrationTest`,
`SecurityNotificationHttpIntegrationTest`, and the fake provider of the e2e and live stacks
(`scripts/fake-resend.py`).

## ADR-042: Marketing site and private-beta waitlist

**Status.** Accepted (maintainer, 2026-12-16), including the two security exceptions of this ADR
and the restore and re-join behaviour of decisions 6, 9 and 10. Drafted by step MW.0b of the
marketing programme: the maintainer set the architecture defaults on 2026-12-15, accepted the
architecture in principle on 2026-12-16 and accepted this reviewed text on the same day, which
unblocks step MW.4 (the waitlist Worker); steps MW.1 to MW.3 (brand registry, static site, interactive figures) do not wait for
it. Accepting it approves no spend, legal text, domain registration, name or launch: each keeps its
own approval (MW-Q20 the name, MW-Q22 the mail provider's spend, MW-Q26 the legal text, MW-Q27 the
public launch). It is also the AGENTS.md section 16 record of a new datastore and runtime
(Cloudflare D1 and Workers) that sit outside the product; the product's persistence stays
PostgreSQL (ADR-002). Numbering: ADR-033 to ADR-036 stay reserved for the billing steps; ADR-042
and ADR-043 were unused on `main` and on every open pull request on 2026-12-16.

*Context.* The private beta needs a public site that explains the product truthfully and lets
prospective customers register interest. The site must not become a second SaaS platform, and it
must not weaken the product's isolation: ADR-039 accepts the same-site exposure of `docs.` beside
`auth.` only for static content with no server code and no third-party script (D-DD28), while a
waitlist needs both. Waitlist mail cannot use the product's Resend team, whose allowance serves
product mail (ADR-041). A waitlist collects personal data (an address and its consent), so
consent, retention, erasure and restoration need the same care as product data, and every
delivery of mail is at least once, never exactly once (ADR-004). The product name is provisional
(decision #72), so nothing here may bind the name into a persisted or wire value (ADR-043).

*Decision.* The architecture accepted in principle:

1. **Static site.** Astro and TypeScript in `marketing-site/` of this repository, with its own
   pinned toolchain and the supply-chain controls of ADR-038 and ADR-039 (one lock file from the
   public registry, `npm ci --ignore-scripts`, `npm audit signatures`, the audit gate, a licence
   allowlist, an SBOM, CodeQL); plain CSS from the token source of ADR-043; vanilla TypeScript
   custom elements; no island framework, no client-side analytics, and no third-party request
   except Turnstile (exception A). Every reliability sentence renders from the shared claims
   register (`docs-site/claims.json`) read at the newest release tag; access, beta-status and
   pricing-status sentences render from a separate register of maintainer-approved programme
   statements. Every response carries `noindex` until the name is final, with crawling allowed so
   that crawlers see it.
2. **One Worker, one origin, a separate registrable domain.** One Cloudflare Worker serves the
   static assets and a same-origin `/api/*` on a registrable domain separate from the product's
   (`<final-domain>`, chosen with the name; `www` redirects to the apex). Mail is sent from
   `updates.<final-domain>`, never from the product's `notify.*` domains. No marketing code,
   script, Worker route or DNS record ever exists under `hook-relay.dev`, and after a rebrand the
   product's hosts and the marketing site stay on different registrable domains (MW-Q21). The site
   is independent of the beta and staging hosts, the backend, RabbitMQ, Keycloak and Resend.
   Workers with static assets, not Pages Functions, because the waitlist needs cron, rate-limit
   and mail bindings.
3. **Dedicated account and deploy credentials.** A dedicated Cloudflare account holds only the
   marketing site: one member with phishing-resistant MFA, its audit log reviewed monthly. One
   GitHub environment, `marketing-prod`, with a required reviewer, guards both deploy jobs (preview
   and production); the deploy workflow runs on `workflow_dispatch` only, with `permissions: {}`
   at the top and an exact step allowlist. Its token has Workers Scripts Edit only (no D1, DNS,
   zone, registrar or email permission), an expiry and a 90-day rotation. A table-driven isolation
   test, shared with the documentation deploy, fails when a marketing secret appears outside its
   workflow. D1 migrations are applied by the maintainer from a workstation, preview first, always
   expand-and-contract (AGENTS.md section 9). The production Worker is created no earlier than
   MW.6, with `workers_dev: false` and `preview_urls: false`. The code checks a `schema_version`
   row: below its minimum, `/api/v1/health` and every mutating route answer 503. A failed
   post-deploy check rolls the production Worker back automatically.
4. **A separate preview.** The Worker `marketing-preview` on a brand-neutral `workers.dev`
   subdomain has its own D1 database and key rings (key versions prefixed `prev-`, production's
   `prod-`, asserted after each deploy), `noindex`, a "working name" banner, the capture mail
   transport only (no real mail binding), accepts only addresses on reserved test domains
   (`.example`, `.test`, `.invalid`) and is purged daily. Version URLs of the production Worker
   are not used, because a version binds its own resources and could reach production D1.
5. **Data in D1.** `STRICT` tables; instants are UTC epoch milliseconds (SQLite has no
   `timestamptz`; AGENTS.md section 9's intent); migrations are append-only. The address is stored
   encrypted (AES-256-GCM, versioned keys, a purpose-bound AAD) beside a keyed HMAC for lookup; no
   raw address, IP address, user agent, token or free text is stored in clear (an outbox row's
   encrypted parameters hold the recipient and the raw confirmation token only while the row can
   still be sent), and no free-text answer is collected. Funnel metrics are daily aggregates with no
   per-entry source. Encryption protects exports, Time Travel snapshots and a leaked D1 credential;
   it does not protect against malicious deployed code, which reads both D1 and the key rings
   (threat 2).
6. **Tokens.** Confirmation and follow-up tokens are 256-bit random values stored as SHA-256,
   single use, one live per entry (48 hours and 1 hour). The manage token
   (`m1.<keyVersion>.<entryId>.<epoch>.<mac>`, `HMAC-SHA256` over `"manage|"`, the entry id and
   an epoch) can unsubscribe and erase; the one-click token (`u1.…`, over `"unsubscribe|"`) can
   only unsubscribe (exception B). MACs are verified in constant time (WebCrypto `verify`,
   AGENTS.md section 7.1); links are regenerated per mail. Neither token has a time expiry: each
   stays valid until the entry no longer accepts its epoch or its key version retires. A *pending
   re-join* is a PENDING entry whose `unsubscribed_at` is set, that is, a submission after an
   unsubscribe. Its mail carries links at `manage_epoch + 1`, the epoch its confirmation will set;
   every other entry's mail carries `manage_epoch`. An entry accepts a token at its `manage_epoch`
   and, only while it is a pending re-join, also at `manage_epoch + 1`; any other epoch answers
   invalid-link. `manage_epoch` changes in exactly three places in normal operation, each
   authenticated, and is only ever raised, never lowered, by the restore procedure of decision 10:
   - *The confirmation of a pending re-join* sets it to `manage_epoch + 1`, and the same atomic
     batch deletes the address's `unsubscribed` ledger row if its retention has not already ended
     (decision 10); while the row is held, the pre-send re-check lets only the re-join's own
     `confirm` mail past it (decision 9).
     After the confirmation, links sent before the unsubscribe, which may have leaked, can no
     longer unsubscribe or erase the re-joined entry, while the links in the re-join's own
     confirmation mail keep working.
   - *An unsubscribe that ends a pending re-join*, by a token at either accepted epoch, sets it to
     `manage_epoch + 1`, returns the entry to UNSUBSCRIBED, cancels its queued confirmation mail
     and supersedes its confirmation token. The cancelled mail's links keep answering, and a path
     leaked from mail sent before the re-join can cancel it only once.
   - *The maintainer's revocation tool*, on the recipient's request, moves it past every epoch the
     entry's links have carried (by 2 for a pending re-join, otherwise by 1); a pending
     confirmation token stays valid.

   A submission never changes it, because submitting is unauthenticated and would let anyone
   revoke another person's links. An ordinary unsubscribe, of a CONFIRMED entry or of a PENDING
   entry that is not a re-join, leaves it unchanged, so RFC 8058 retries of the same `POST` and a
   later erasure through the same mail's manage link still work. A restore never lowers it
   (decision 10). Confirmation and manage tokens travel in the URL fragment, which the page
   removes from the address bar before it sends the token in a `POST` body. A forwarded mail
   carries the manage link, and whoever holds it can unsubscribe or erase that entry; the mail
   copy says not to forward it, and the recipient can join again.
7. **Lifecycle.** Mandatory double opt-in: a submission creates a PENDING entry; the confirmation
   page confirms by a `POST` from a button, never on a `GET`, because link scanners prefetch;
   UNSUBSCRIBED by the manage link or the RFC 8058 one-click route; erasure from any state; a hard
   bounce or complaint suppresses the address in any state. A submission's answer is byte-identical
   for new, pending, confirmed and unsubscribed addresses. An optional, unticked design-partner
   checkbox is on the form, where the latest form that queued a confirmation mail decides and
   takes effect at the confirmation, and again on the confirmation page, where it can only add
   the choice: left empty, it keeps the form's. Three enumerated follow-up answers are accepted
   only after confirmation. A confirmation needs a PENDING entry and its live token, and every
   unsubscribe of a PENDING entry supersedes that token, in normal operation and in the restore
   procedure (decision 10). The submission that turns an UNSUBSCRIBED entry into a pending
   re-join deletes the entry's earlier answers, design-partner choice and consent events, so a
   re-joined entry holds only what a new submission would.
8. **Submission.** `POST` only on an exact route table; JSON only; a reader that aborts past 4 KiB
   whatever `Content-Length` says; unknown fields, duplicate keys and depth over 3 rejected; a
   honeypot; `Origin` equal to the site origin and `Sec-Fetch-Site: same-origin` when present; the
   per-IP rate-limit binding; an idempotency fast path; Turnstile `siteverify`, failing closed;
   then **one atomic D1 batch** that takes the submission caps, claims the `Idempotency-Key`,
   applies the mail caps and writes the entry, token, outbox row, consent event and funnel count,
   every statement guarded on this request's claim. Reading the claim back decides 202, the stored
   202, 409, 429 or 503. Errors are RFC 9457 problems with `type: about:blank` and a stable `code`
   member, so the API adds no brand-bearing identifier. The contract is
   `marketing-site/worker/openapi.yaml`, kept equal to the handlers by a contract test (MW.4).
9. **Mail.** A fenced outbox in D1: after the 202, the Worker leases the row with a random lease
   token, re-checks the entry and the withdrawal ledger, takes the send budget, renders the mail
   with links minted at the entry's current epoch (decision 6), and calls the provider through a
   `MailTransport` port with no transaction open (AGENTS.md rule 9), the outbox id together with the
   rendered epoch as the provider's idempotency key where it has one, and a timeout shorter than the
   lease; the outcome write is fenced on the lease token. A retry after a revocation is therefore a
   new send, a duplicate that at-least-once delivery allows, rather than one the provider drops or
   rejects. The pre-send re-check cancels a mail whose entry is gone, a `confirm` mail whose entry
   is no longer PENDING or whose confirmation token is no longer the entry's live one, and a
   `beta_update` whose entry is not CONFIRMED. A ledger row that applies to the entry (decision 10)
   cancels every mail, except that an `unsubscribed` row lets through the `confirm` mail of a
   pending re-join, which the re-join needs while the row is held (decision 6); the entry check
   still cancels that mail once the re-join is cancelled, because the entry is then UNSUBSCRIBED and
   its token superseded. The maintainer's revocation leaves the re-join pending and its token valid,
   so its mail is sent with links at the new epoch. The per-address budget bounds how many
   confirmation mails re-joins can bring to an unsubscribed address. A cron re-dispatches due rows
   and expired leases with exponential backoff and jitter until a 23-hour give-up. Delivery is at
   least once: a duplicate mail stays possible after a crash, and the links of both copies work
   unless a revocation between the attempts retired the first copy's. Budgets per address, network
   prefix, IP and in total, and a send budget over a rolling 24 hours and a rolling 31 days, counted
   at send time, with a share reserved for confirmation mail. Two mail kinds: `confirm` and
   `beta_update` (queued by hand by the maintainer through the outbox, never sent from a personal
   mailbox, never automated). Every mail carries `List-Unsubscribe`, `List-Unsubscribe-Post` and a
   manage link; plain text plus minimal HTML, with no remote image, tracking pixel or click
   tracking. Only the chosen provider's adapter and a capture transport exist, and the capture
   transport refuses to run on the production origin.
10. **Withdrawal ledger and restore.** A mandatory hash-only ledger (`erased`, `unsubscribed`,
    `suppressed`; the address hash, its version and the row's time only) outlives the entries it
    withdraws. An `erased` or `unsubscribed` row applies only to an entry created before the row was
    written, so a new sign-up after an erasure or after an unsubscribed entry's purge is an ordinary
    new entry; a `suppressed` row applies to every entry of its address. Every unsubscribe in normal
    operation that starts an UNSUBSCRIBED period, one that ends a pending re-join included, writes
    its address's `unsubscribed` row afresh with its own time; a repeated unsubscribe of an
    UNSUBSCRIBED entry only extends the row's expiry and changes neither the row's time nor the
    entry's `purge_after`, so a leaked path cannot prolong the entry's retention. The row is thus
    kept for the D1 Time Travel window plus one day after the latest unsubscribe (MW-Q15), its time
    is the start of the current UNSUBSCRIBED period, and the export holds every unsubscribe made
    after any restore point that the window still allows. A configuration check refuses a ledger
    period shorter than the window plus one day; when the window grows (Workers Free to Paid), the
    expiry of every existing row is extended to the new window first; and the restore tool refuses a
    restore point earlier than the latest change of the address-hash version. Every Time Travel
    restore runs a procedure under maintenance mode (a Worker secret, never a D1 row, because the
    restore rewinds D1):
    1. export the ledger and, for every entry whose epoch is above 1 or that is a pending re-join,
       its id, its `manage_epoch` and whether it is a pending re-join;
    2. restore, and replace the restored ledger with the exported one;
    3. raise each exported entry that still exists to the larger of its restored and exported
       `manage_epoch` (its *raised epoch*);
    4. re-apply the ledger, each row to the entries it applies to (delete the entries of `erased`
       rows, suppress those of `suppressed` rows, unsubscribe those of `unsubscribed` rows), and end
       every other pending re-join that the restore brought back as an unsubscribe ends one
       (decision 6), cancelling their mail;
    5. run the retention cleanup, which deletes every entry whose period has ended, including one
       that retention deleted after the restore point;
    6. cancel every outbox row created before the restore point that is still pending or sending,
       then re-open.

    Every entry that is UNSUBSCRIBED after step 4 moves to one past its raised epoch when the export
    lists it as a pending re-join (the epoch of the links in its latest mail), and otherwise keeps
    its raised epoch; this replaces decision 6's increment, which would count from the restored
    epoch. Step 4 keeps the exported rows as they are and writes a row only where an entry it leaves
    UNSUBSCRIBED has none: for a re-join it ends, at the restore's time taken from D1 in the same
    statement, and for any other such entry, at its `unsubscribed_at`, each expiring as any
    `unsubscribed` row does from its time, so a later restore cannot bring it back subscribed and
    the row's time stays the start of its UNSUBSCRIBED period. No step extends retention: an entry
    that step 4 unsubscribes keeps its restored `purge_after` when that is earlier than the
    UNSUBSCRIBED period counted from the exported row it re-applies, or from the restore for a
    re-join ended without such a row. Step 4 ends every restored pending re-join, even one whose
    re-join was confirmed after the restore point, because the export cannot tell that confirmation
    from one of a later re-join, and the restored confirmation token may be one that a cancellation
    after the restore point superseded. A restore therefore loses every submission, confirmation and
    follow-up answer made after the restore point, and every re-join pending at it, except where the
    restored state already matches their result, and the people affected confirm or join again. It
    never undoes an erasure, an unsubscribe or a suppression, never resends mail, never revives a
    link that a re-join, a cancelled re-join or a revocation retired, or a confirmation token that a
    cancellation superseded (decision 6), and never keeps an entry past its retention. Bumping every
    entry's epoch instead would break the unsubscribe links of every mail already delivered. The
    epoch export is handled as an export (decision 12, PRIV-7).
11. **Secrets and logs.** Versioned JSON key rings as Worker secrets, set by the maintainer, never in
    GitHub, distinct for the preview and production Workers; the Turnstile widget is restricted to
    the site's hostnames. One structured log line per request (`route`, `outcome`, `code`,
    `durationMs`, `requestId`); never an address, token, IP address, user agent, challenge token,
    answer or full URL.
12. **Tools instead of an admin interface.** Export, erasure, `beta_update` queueing, status counts,
    link revocation (an epoch bump, decision 6) and the restore procedure are scripts that the
    maintainer runs with a token scoped to the marketing account and D1; exports are written only
    outside the git work tree, and the tools print counts, never addresses or tokens.

*Maintainer decisions recorded here (2026-12-16; not reopened).*

- **Retention (MW-Q15).** Accepted with confirmed entries kept 12 months instead of the proposed
  18; the other proposed defaults stand:

  | Data | Retention |
  |---|---|
  | PENDING entry and its token | 7 days after the last token was issued |
  | CONFIRMED entry, answers and consent events | 12 months after the last confirmation or follow-up answer |
  | UNSUBSCRIBED entry | 1 day (30 days until the maintainer's decision of 2026-12-27; the amendment of step MW.8 says what follows) |
  | Outbox parameters | wiped at the terminal state; metadata 30 days |
  | Idempotency records and rate counters | 24 hours, at most 48 |
  | Ledger rows `erased` and `unsubscribed` | the D1 Time Travel window plus one day after the latest withdrawal of the address |
  | Ledger rows `suppressed` | 12 months |
  | Funnel aggregates | 24 months |
  | Worker logs | at most 7 days; no personal data written by the Worker |
  | D1 Time Travel | 7 days (Workers Free) or 30 days (Workers Paid); erased data survives in Cloudflare's history for this window, disclosed in the privacy notice (PRIV-8); a restore follows decision 10 |
  | Exports | deleted after use; never committed or mailed (PRIV-7) |

  Requirements: every period is configurable; a scheduled cleanup enforces it; sending or opening
  a mail never extends it; an unsubscribe stops further mail at once, whatever the cleanup
  schedule (the ledger row, the cancelled outbox rows and the dispatcher's pre-send re-check),
  and after it only a confirmation mail that a new submission requests can reach the address
  until the address is confirmed again (decision 9);
  suppression and erasure records are minimised (hash only, no event, no proof); the restore
  safeguards of decision 10 keep deleted or unsubscribed entries from returning; expiry
  boundaries, cleanup idempotency and backup restoration are tested; the final privacy notice
  states the policy as implemented. The maintainer accepts the final policy in MW.8 before the public
  launch; that review does not block MW.4.
- **Consent proof (MW-Q16).** The hash-only ledger only: no pseudonymised proof of consent or
  withdrawal outlives the entry (an erasure removes it at once; an UNSUBSCRIBED entry's goes with
  the entry after its period, or at a re-join, decision 7); only the hash-only ledger remains,
  until the maintainer decides otherwise. A consent record holds the notice version and the hash of the
  exact consent sentence, the form version, the purposes (the design-partner purpose only when its
  checkbox was ticked, at that step or an earlier one), and the times of `submitted`,
  `confirmation_sent` (with the mail template version and the provider's message id) and
  `confirmed`; no raw IP address and no user agent. The build fails when the consent text or a mail
  template no longer hashes to its registered version.
- **D1 location (MW-Q19).** The production database uses the `apac` location hint, disclosed in the
  privacy notice without any residency claim. The location cannot change without migrating the
  data.
- **Mail provider (MW-Q22).** *Superseded on 2026-12-27: the provider is Resend; see the amendment at
  the end of this ADR.* Cloudflare Email Service on the Workers Paid plan, its monthly send
  budget capped at the plan's included 3,000 mails, if MW.6's checks pass (consent mail permitted at
  the service's release status, a data-processing agreement, `beta_update` mail permitted, bounce
  and complaint notifications); otherwise Amazon SES in `ap-south-1`. Never Resend, and never a
  `notify.*` domain. The recurring cost starts only at MW.6, with the maintainer's own account
  action.
- **Legal text (MW-Q26, changed on 2026-12-27).** The privacy notice, terms and consent text are prepared for
  the maintainer from public sources; the maintainer reads and accepts the final texts and carries the
  remaining risk. No text or page may suggest another review.
- **Public waitlist (MW-Q27).** No precondition beyond the waitlist's own launch criteria, an
  independent APPROVE on the launch record and the maintainer's explicit approval; no real sign-up
  is accepted before then.

*Exception A: Turnstile, an unpinned third-party script (AGENTS.md section 4).*

- **What is excepted.** Cloudflare Turnstile's `api.js` is loaded at run time from
  `challenges.cloudflare.com`. It cannot be pinned to a version, locked, hashed or covered by
  subresource integrity, and it executes in the page's origin, which AGENTS.md sections 2.1, 4.2
  and 15 otherwise forbid for a dependency. It is the only control against distributed bots that
  would spend the mail budget on victims' addresses.
- **Scope.** The routes `/` and `/early-access` only, and only after the visitor focuses the form;
  no other page, including `/confirm` and `/manage` (whose expired-link states link to
  `/early-access` instead of embedding a form). On those two routes only, `script-src` adds
  `https://challenges.cloudflare.com` and `frame-src` becomes that origin; every other directive
  stays as on the rest of the site (no `'unsafe-inline'`, `'unsafe-eval'` or `'unsafe-hashes'`).
  The server-side `siteverify` call is made by the Worker with `TURNSTILE_SECRET`.
- **Threat model.** (a) A compromised or malicious `api.js`, through a Cloudflare compromise, runs
  as the page: it can read the address being typed, change the form or submit on the visitor's
  behalf, and send what it reads to its own frame. (b) Challenge-solving farms or replayed tokens
  bypass the challenge. (c) Turnstile is unavailable or blocked by the browser. (d) Cloudflare
  processes the visitor's IP address and browser signals for the challenge. (e) The allowance
  weakens the site's CSP.
- **Mitigations.** The same vendor already hosts the static site, the Worker, D1 and the domain's
  DNS, so Turnstile adds no new party to the trust boundary, only a new code path into the page.
  The pages it loads on hold no token, secret or cookie (the Worker sets no cookie; confirmation
  and manage tokens are used only on pages that never load it). `connect-src 'self'` everywhere.
  The token is verified server-side, valid 300 seconds and single use; the `siteverify`
  `idempotency_key` is an HMAC over the `Idempotency-Key` and the request fingerprint, so a solved
  token cannot carry another body; the widget is restricted to the site's hostnames; any failure is
  a refusal (403, or 503 with nothing stored). Turnstile is not relied on alone: double opt-in and
  the per-address, per-prefix, per-IP and global budgets stop human list-bombing and quota
  exhaustion. The service is recorded through AGENTS.md section 4.1 admission in
  `docs/dependency-review.md` in MW.4 (identity, terms, data role, CSP allowance).
- **Residual risks.** A Cloudflare compromise can read and alter what visitors type on the two form
  routes while it lasts. Cloudflare can change the script without notice and break the form;
  submissions then fail closed until the change is handled. Visitors who block
  `challenges.cloudflare.com` cannot join. Cloudflare's own role for challenge data, and any storage
  the widget uses, are disclosed in the privacy notice (MW-Q26). The widget's
  accessibility is Cloudflare's.
- **Verification.** SEC-1 (`csp.ts` against the reviewed inline-hash list), SEC-2
  (`givenAnyPage_whenLoaded_thenNoCspViolation`, with the Turnstile stub in MW.4 and with
  Cloudflare's test sitekey on the preview in MW.5), SEC-3
  (`givenFormRoute_whenFocused_thenOnlyTurnstileOriginRequested`,
  `givenAnyPage_whenLoaded_thenNoThirdPartyRequest`), SEC-11 (no `TURNSTILE_SECRET` in the tree,
  CI or `dist/`), and the failure tests `givenTurnstileScriptBlocked_whenSubmitting_thenNoRequestAndRetryMessage`,
  `givenSiteverifyUnreachable_whenSubmitting_thenServiceUnavailableAndNothingStored`,
  `givenDuplicateChallengeToken_whenSubmitting_thenForbidden` and
  `givenIdempotencyKeyWithDifferentBody_whenSubmitting_thenConflict`. To be verified in MW.4 and MW.5
  before they are relied on: the `idempotency_key` semantics, the hostname restriction, the real
  script size (ceiling 80 KB), whether Turnstile needs a different `Referrer-Policy` or
  `Permissions-Policy`, its behaviour under COOP and a hashed CSP, and whether it uses storage. The
  launch criteria require zero CSP violations with the real Turnstile on the production origin.
- **Owner, review and removal.** Owner: the maintainer. Review: at MW.4's security review, at
  MW.9's launch review, on any Cloudflare security advisory about Turnstile or any CSP violation it
  causes, and in any case by 2027-03-16. Removal: when the waitlist form is retired; when a
  first-party challenge or another approved control replaces it; or when Cloudflare offers a
  versioned script that can be pinned by integrity, which then replaces the exception with an
  ordinary admission.

*Exception B: the one-click unsubscribe token in a URL path (AGENTS.md section 11).*

- **What is excepted.** AGENTS.md section 11 forbids secrets in query strings, and a bearer token
  in a URL path has the same exposure. RFC 8058 requires the `List-Unsubscribe` header to carry an
  HTTPS URL that a mailbox provider `POST`s to without any other credential, and large mailbox
  providers' sender requirements ask for it, so the token that authorises the unsubscribe must be
  in the URL. It is in the path, never in a query string.
- **Scope.** The route `POST /api/v1/waitlist/unsubscribe/{oneClickToken}` only, with the token
  format `u1.<keyVersion>.<entryId>.<epoch>.<mac>`. The route accepts only the body
  `List-Unsubscribe=One-Click` (`application/x-www-form-urlencoded` or `multipart/form-data`) and is
  exempt from the `Origin` check, because a mailbox provider's server sends it; the only other
  exempt route is MW.6's provider-events route, which a provider signature authenticates instead.
  Every other route keeps the check. The token grants exactly one action, unsubscribing its
  entry; the erasure route refuses it. Every other token stays in fragments and request bodies.
- **Threat model.** The path can be recorded by Cloudflare's invocation logs, the mail provider's
  logs, the recipient's mailbox provider and mail-security scanners, and in forwarded mail. Whoever
  obtains it can unsubscribe that one entry. A forged or altered token, a token for another entry, or
  a link prefetch by a scanner must achieve nothing.
- **Mitigations.** The token is a purpose-bound MAC over the entry id and its epoch, separated from
  the manage token by its label, verified in constant time; it cannot erase, confirm, read or change
  anything else, and its response reveals nothing about the entry. Only a `POST` with the exact body
  acts, so `GET` prefetches change nothing. The token is revoked when its key version retires or the
  entry's epoch moves past it (decision 6): at the confirmation of a pending re-join (a PENDING
  entry whose `unsubscribed_at` is set), at an unsubscribe that ends a pending re-join, and on the
  maintainer's revocation at the recipient's request, never on a submission; a restore only raises
  the epoch (decision 10). A path leaked from mail sent before an unsubscribe therefore cannot
  unsubscribe a recipient who has joined again, and the re-join's confirmation mail, minted at the
  epoch its confirmation sets, keeps a working unsubscribe for as long as the entry stays at that
  epoch. The route is rate-limited (30 per 60 seconds per IP). The Worker never logs a path or
  token; MW.5 verifies what Cloudflare's invocation logs capture and configures observability to
  minimise it. An unsubscribe takes effect at once (ledger row, queued mail cancelled, pre-send
  re-check).
- **Residual risks.** The token has no time expiry. Anyone who sees a recipient's mail headers or a
  log that holds the path can unsubscribe that recipient; the recipient can join again through a
  fresh double opt-in, whose confirmation retires the leaked path while the confirmation mail's own
  links keep working. Until that confirmation a path leaked from mail sent before the re-join can
  cancel the re-join, once, because the cancellation retires that path's epoch. An observer who
  keeps reading new mail headers or logs can keep unsubscribing the recipient, and the maintainer's
  revocation does not stop that. After a Time Travel restore, every re-join that was pending at, or
  submitted after, the restore point is lost, unless the restored state already matches its result,
  and the recipient joins again; the links of a lost re-join's earlier mail may then answer
  invalid-link while its address stays unsubscribed, and no retired link comes back (decision 10).
  Logs outside the Worker's control (the provider's and Cloudflare's) may keep the path for their
  own retention, disclosed in the privacy notice. Access to Cloudflare's logs already implies access
  to the account, which grants more than an unsubscribe.
- **Verification.** SEC-8 (`givenMissingOrigin_whenPostingJson_thenForbidden`; the exception on its
  route only), SEC-10 (`givenOneClickToken_whenErasing_thenInvalidLink`), SEC-5
  (`givenSentinelValues_whenFlowRuns_thenNoLogLineOrColumnContainsThem`), PRIV-3
  (`givenOneClickPost_whenListUnsubscribeBody_thenUnsubscribedWithoutOriginHeader`),
  `givenManageLinkWithOldEpoch_whenUnsubscribing_thenInvalidLink`, and, added by this ADR for MW.4,
  `givenUnsubscribeDuringLease_whenDispatcherRechecks_thenMailCancelled`,
  `givenPendingRejoin_whenConfirmMailDispatched_thenSentDespiteUnsubscribedLedgerRow`,
  `givenCancelledRejoin_whenItsConfirmMailDispatched_thenCancelled`,
  `givenUnsubscribedLedgerRow_whenBetaUpdateDispatched_thenCancelled`,
  `givenRevokedPendingRejoin_whenConfirmMailDispatched_thenSentWithLinksAtNewEpoch`,
  `givenRejoinedAfterUnsubscribe_whenOldOneClickTokenPosted_thenInvalidLinkAndEntryStaysConfirmed`,
  `givenRejoinedAfterUnsubscribe_whenOldManageTokenErases_thenInvalidLinkAndEntryKept`,
  `givenRejoinConfirmed_whenOneClickTokenFromItsConfirmationMailPosted_thenUnsubscribed`,
  `givenPendingRejoin_whenNextEpochOneClickTokenPosted_thenRejoinCancelled` (the confirmation
  mail cancelled and the confirmation token superseded),
  `givenCancelledRejoin_whenOldEpochOneClickTokenPosted_thenInvalidLink`,
  `givenRejoinConfirmed_whenLedgerRead_thenNoUnsubscribedRowForAddress`,
  `givenSubmissionForAnyState_whenProcessed_thenEpochUnchanged`,
  `givenMaintainerRevocation_whenOldOneClickTokenPosted_thenInvalidLink`,
  `givenPendingRejoinRevoked_whenEitherEarlierEpochTokenPosted_thenInvalidLink` (parameterised over
  both epochs; the confirmation token still confirms),
  `givenRestoreBeforeRejoinConfirmation_whenRestoreCompletes_thenOldEpochLinksStayInvalid` and
  `givenRejoinConfirmedAfterRestorePoint_whenRestoreCompletes_thenUnsubscribedAndLatestMailLinksAnswer`
  (decision 10); in MW.6,
  `givenSentConfirmation_whenHeadersInspected_thenListUnsubscribeAndPostPresent`, DKIM coverage of
  both unsubscribe headers in a captured received header, and a working one-click unsubscribe at
  Gmail. MW.5 records what the invocation logs capture.
- **Owner, review and removal.** Owner: the maintainer. Review: at MW.4's security review, at MW.6
  when real mail starts, at MW.9's launch review, and in any case by 2027-03-16. Removal: when the
  waitlist stops sending mail, or when a successor to RFC 8058 that mailbox providers accept no
  longer needs a bearer secret in the URL.

*Threat model.*

| # | Threat | Mitigations | Residual risk | Criteria |
|---|---|---|---|---|
| 1 | A compromised build dependency | Lock file from the public registry, `npm ci --ignore-scripts`, signature and audit gates, licence allowlist, SBOM; refused outputs; deploy from an empty directory of reviewed build output; zero runtime npm dependencies in the Worker | A malicious package that passes every gate ships until detected | SEC-12, SEC-13 |
| 2 | A Workers Scripts Edit token deploys code that reads D1 and the key rings through the bindings, including the preview job's token reaching the production Worker if tokens cannot be scoped per script | One protected environment with a required reviewer, `workflow_dispatch` only, step allowlist, isolation test, token expiry and rotation; encryption does not help here (deployed code reads both) and protects exports, Time Travel snapshots and leaked D1 credentials instead | A reviewer who approves a malicious change; per-script scoping is verified in MW.5 | SEC-11, SEC-14, SEC-17 |
| 3 | Turnstile or Cloudflare compromise on the form routes | Exception A | Exception A | SEC-1 to SEC-3, SEC-16 |
| 4 | List-bombing and mail-quota exhaustion | Double opt-in; per-address, per-prefix, per-IP and global caps; rolling send budgets counted at send time with a reserved share for confirmation mail; the monthly cap; the Workers spending limit | A determined attacker can delay legitimate confirmation mail until the budget window frees | MW.4's budget tests (`givenFourthConfirmationForSameAddressToday_whenSubmitting_thenAcceptedWithoutMail`, `givenGlobalSendBudgetReached_whenSubmitting_thenStoredAndMailDeferred`, `givenMonthlyCapReached_whenDispatching_thenNoSendBeyondCap`) and MW.6's breaker rehearsal |
| 5 | Token leakage through request logs, mail headers or forwarded mail | Exception B; the epoch rules of decision 6 (a confirmed or cancelled re-join and the maintainer's revocation retire older links, and a re-join's confirmation mail is minted at the epoch its confirmation sets) | Exception B; a forwarded mail's manage link lets its holder unsubscribe or erase that entry (decision 6) | SEC-5, SEC-8, SEC-10, SEC-16 |
| 6 | Personal data on the public preview | Test-domain addresses only, daily purge, capture transport only, no real mail binding, own D1 and key rings | None known while the checks pass | SEC-18 |
| 7 | Same-site exposure after the rebrand | Separate registrable domains for the marketing site and the product (MW-Q21); no marketing record under the product's domain | A future decision to share a domain needs a new same-site analysis (ADR-039) | SEC-15, SEC-19 |
| 8 | A restore undoing withdrawals, resending mail or reviving retired links | The withdrawal ledger, the maintenance-mode restore procedure with its max-epoch re-application and its retention cleanup before re-opening (decision 10), rehearsed on the preview by someone other than its author | Mail already in flight at an erasure can still be delivered once (disclosed); every submission, confirmation and follow-up answer after the restore point, and every re-join pending at it, is lost unless the restored state already matches its result, and the people affected confirm or join again (decision 10) | PRIV-9, SEC-10 |

*Acceptance criteria.* The identifiers are those of the marketing programme's security, privacy,
accessibility and performance requirements; the security and privacy ones this ADR relies on are:
SEC-1 no unsafe CSP keyword, inline scripts by reviewed hash only; SEC-2 zero CSP violations on
every page; SEC-3 no third-party request except Turnstile, on the form routes after focus; SEC-4 the
Worker sets no cookie; SEC-5 no personal data in logs; SEC-6 no raw address, IP address, user agent,
token or free text in D1; SEC-7 4 KiB body limit while streaming, unknown fields rejected, exact
routes; SEC-8 `Origin` and `Sec-Fetch-Site` checks, the one-click exception on its route only and
the signature-authenticated provider-events route (SEC-20) the only other exemption; SEC-9
byte-identical answers whatever the address's state; SEC-10 token strength, single use,
constant-time MACs, fragments removed, one-click cannot erase; SEC-11 secrets only as Worker
secrets; SEC-12 no runtime npm module in the Worker, bundle at most 50 KB; SEC-13 the docs-site
supply-chain gates and the Wrangler and workerd admission; SEC-14 deploy-credential isolation;
SEC-15 nothing under the product's registrable domain; SEC-16 both exceptions recorded here with
owner, review date and removal condition; SEC-17 account hardening and token rotation; SEC-18 no
real data or mail on the preview; SEC-19 production reachable only on its domain; SEC-20 provider
events accepted only with a valid signature; SEC-21 mutating routes refuse service under maintenance
mode or a stale schema; PRIV-1 versioned notice, terms and consent text before any real sign-up;
PRIV-2 retention jobs; PRIV-3 unsubscribe by link and one-click, erasure of every store; PRIV-4
complete consent events; PRIV-5 no answers before confirmation; PRIV-6 no remote image, pixel or
click tracking in mail; PRIV-7 exports refuse the work tree and never print addresses; PRIV-8 the
notice discloses processors, locations, provider retention, the Time Travel window, the
in-flight-mail caveat and the ledger's retention; PRIV-9 a restore never undoes a withdrawal or
resends mail. This ADR extends SEC-10 with the epoch revocation of decision 6, and PRIV-9 with
keeping retired links retired (decision 10).

| Design element or exception | Criteria | Verified in |
|---|---|---|
| Static site, CSP and headers (1) | SEC-1, SEC-2, SEC-3 | MW.2 (content pages), MW.4 (form routes), MW.5 (preview), MW.9 (production) |
| Supply chain of the site and the Worker (1, 2) | SEC-12, SEC-13 | MW.2, MW.4 |
| Same-origin Worker, guards and error contract (2, 8) | SEC-4, SEC-7, SEC-8, SEC-9 | MW.4; SEC-4 again after each deploy (MW.5) |
| Separate registrable domain (2) | SEC-15, SEC-19 | MW.5, MW.6 |
| Dedicated account and deploy credentials (3) | SEC-14, SEC-17 | MW.5 |
| Schema check, maintenance mode and rollback (3, 10) | SEC-21 | MW.4, MW.5 |
| Separate preview (4) | SEC-18 | MW.4 (the refusal), MW.5 |
| Encrypted data in D1, no raw identifiers (5) | SEC-5, SEC-6, SEC-11 | MW.4, MW.5 |
| Purpose-bound tokens and epoch revocation (6) | SEC-10 | MW.4 (including exception B's re-join, cancellation, ledger, no-change-on-submission and revocation tests) |
| Double opt-in and consent records (7, MW-Q16) | PRIV-1 (mechanism), PRIV-4, PRIV-5 | MW.4; PRIV-1 text in MW.8 |
| Mail outbox, pre-send re-check, budgets and templates (9) | PRIV-3, PRIV-6, SEC-20 | MW.4 (outbox, budgets), MW.6 (provider, templates, bounce path) |
| Retention (MW-Q15) | PRIV-2, PRIV-8 | MW.4 (mechanism, configurable values, the decided defaults), MW.8 (the maintainer accepts the final policy, production `vars` equal to the decided values, the notice) |
| Unsubscribe and erasure (7) | PRIV-3 | MW.4; one-click at Gmail in MW.6 |
| Withdrawal ledger and restore (10) | PRIV-9, SEC-10 | MW.4 (tests, including the epoch re-application and the restored re-joins), MW.5 (drill on the preview) |
| Secrets and logs (11) | SEC-5, SEC-11 | MW.4, MW.5 |
| Export and tools (12) | PRIV-7 | MW.4 |
| D1 location (MW-Q19) and mail provider (MW-Q22) | PRIV-8, SEC-20 | MW.6, MW.8 |
| Exception A, Turnstile | SEC-16, SEC-1, SEC-2, SEC-3, SEC-11 | MW.4 (review), MW.5 (real Turnstile on the preview), MW.9 |
| Exception B, one-click path token | SEC-16, SEC-5, SEC-8, SEC-10, PRIV-3 | MW.4 (including the epoch-revocation tests), MW.5 (invocation logs), MW.6 (headers, DKIM, Gmail) |

The MW-Q15 retention requirements add these MW.4 tests, beside the clock-injected test per table of
PRIV-2: `givenEntryAtRetentionBoundary_whenCronRuns_thenDeletedOnlyFromBoundary` (parameterised
per table), `givenRetentionCronRunTwice_whenSecondRunCompletes_thenNothingFurtherChanges`,
`givenBetaUpdateSentToConfirmedEntry_whenRetentionComputed_thenPurgeAfterUnchanged` and
`givenRetentionPeriodsConfigured_whenCronRuns_thenConfiguredPeriodsApplied`; backup restoration is
covered by `givenRestoreBeforeUnsubscribe_whenLedgerReapplied_thenEntryUnsubscribedAndNoMailQueued`,
`givenRestoreBeforeErasure_whenLedgerReapplied_thenEntryGone`,
`givenRestoredOutboxRows_whenRestoreCompletes_thenCancelled`,
`givenRestoreBeforeRejoinConfirmation_whenRestoreCompletes_thenOldEpochLinksStayInvalid`,
`givenRejoinConfirmedAfterRestorePoint_whenRestoreCompletes_thenUnsubscribedAndLatestMailLinksAnswer`,
`givenRejoinCancelledThenRejoinConfirmedAfterRestorePoint_whenRestoreCompletes_thenRestoredTokenSuperseded`,
`givenPendingRejoinAtRestorePoint_whenRestoreCompletes_thenRejoinEndedAndLatestMailLinksAnswer`,
`givenLedgerRowDeletedAfterRestorePoint_whenRestoreCompletes_thenRestoredLedgerEqualsExport`,
`givenEntryPurgedByRetentionAfterRestorePoint_whenRestoreCompletes_thenDeletedBeforeReopen`,
`givenEntryUnsubscribedByRestore_whenPurgeAfterComputed_thenNotLaterThanRestoredValue`,
`givenRestoreBeforeRevocation_whenRestoreCompletes_thenRevokedLinksStayInvalid`,
`givenRejoinConfirmedBeforeRestorePoint_whenLedgerReapplied_thenEntryStaysConfirmed` and
`givenRestorePointBeforeHashVersionChange_whenRestoreRequested_thenRefused`. Decisions 7, 9 and 10
also add `givenErasedAddressResubmitted_whenConfirmMailDispatched_thenSent`,
`givenUnsubscribedEntryPurgedWhileLedgerRowHeld_whenResubmitted_thenConfirmMailSent`,
`givenRepeatedUnsubscribe_whenProcessed_thenOnlyLedgerRowExpiryExtended`,
`givenRepeatedUnsubscribe_whenRestoreReappliesRow_thenPurgeAfterCountedFromFirstUnsubscribe`,
`givenRestoreLeavesUnsubscribedEntryWithoutRow_whenStepFourRuns_thenRowWrittenAtUnsubscribedAt`,
`givenLedgerPeriodShorterThanTimeTravelWindow_whenConfigChecked_thenRejected`,
`givenUnsubscribedPendingEntry_whenEarlierConfirmationTokenPosted_thenExpiredLink`,
`givenRejoinSubmitted_whenProcessed_thenEarlierAnswersAndConsentEventsDeleted` and
`givenRevocationBetweenAttempts_whenRetried_thenIdempotencyKeyIncludesRenderedEpoch`.

*Deferred unless demonstrably required* (the maintainer's list of 2026-12-15, each a separate
reviewed step if ever needed): an admin dashboard; advanced attribution; newsletter automation;
automated beta invitations; lead scoring; product analytics; automated re-permission campaigns;
dogfooding; generic site-kit extraction; additional email provider implementations. Also left out
of the launch scope, with no loss of security, privacy, consent or integrity: a second provider
adapter, an "already on the list" notice mail, re-permission and digest mails, free-text answers,
per-entry source attribution, a re-keying tool before a rotation needs one, and a timing-regression
test (the byte-identical response test is the control).

*Consequences.* Marketing adds one Worker, two D1 databases and one mail provider in an account
that holds nothing of the product; a Cloudflare outage takes the site and the waitlist down
together, with nothing accepted and nothing lost, and no failover. The waitlist proves locally and
on the preview (MW.4, MW.5) before any real sign-up is accepted, and the public waitlist opens
only after its own launch criteria, an independent APPROVE and the maintainer's explicit approval;
joining it grants no access to the beta. The Worker's tests run with `node --test` over a D1
adapter on `node:sqlite`, whose stability in Node 26 is "Release candidate", plus one integration
suite on `wrangler dev --local`. The two exceptions stay open until their removal conditions are
met and are reviewed on their dates. Facts about Cloudflare, D1, Turnstile and the mail providers
that this design depends on are verified by the step that relies on them (MW.4 to MW.6), not
assumed from this ADR.

**Amendment (step MW.6, 2026-12-27): Resend is the waitlist's mail provider.** The maintainer decided
the provider, and that Cloudflare stays on the Workers Free plan. This replaces MW-Q22 above, the words
"and Resend" in decision 2, and the plan-dependent words of decision 9. The other choices of this
amendment are proposed and are confirmed with the pull request that adds it. The code is built and tested
locally only: no account exists for it, no mail was sent, and production stays closed (item 6).

1. *One adapter.* `worker/src/resend.ts` implements the `MailTransport` port over
   `POST https://api.resend.com/emails`; there is no mail binding. The address is fixed in the code. A
   request carries the outbox's idempotency key, which Resend keeps for 24 hours. A confirmation
   mail may wait 36 hours for its first call (its link lives 48) and an update 14 days. After that call the
   outbox tries for 23 hours at most, and never past the waiting time. This replaces the 23 hours from queueing in decision 9. One request is one attempt: a 10-second limit (Cloudflare gives work after a
   response 30 seconds), no redirect, at most 16 KiB of the answer read, and nothing of it logged,
   because an error text can quote the recipient.
2. *Outcomes.* *Accepted* (2xx, and 409 for a key whose first mail Resend already took with another
   body). *Permanent* (400, 413, 422): the mail fails. *Unknown* (no answer, a timeout, 5xx, a redirect, 409 for a request still running): the outbox tries
   again with its backoff or the provider's `Retry-After`, whichever is later. *Held* (429 for the rate
   or a quota; 401, 403 and a malformed key): Resend would refuse every mail, so the refused row waits
   for `Retry-After`, no other row is sent while it waits, and the cron's line in the log names the
   reason. A refusal costs one call, not one per queued mail; if the waiting row is withdrawn or ends
   first, the next row makes one more call.
3. *Bounces and complaints* come as a signed push, `POST /api/v1/provider-events` (SEC-20), not a poll:
   a push needs no key that can read mail and costs a request only when something happened, and Resend
   repeats an event for about 27 hours. The Worker checks the HMAC-SHA256 over the message id, the
   timestamp and the raw body in constant time before it reads the body, refuses a timestamp more than
   five minutes away and a body over 64 KiB, and ignores mail of another sender. A permanent bounce, a
   complaint or a send that Resend suppressed writes the address's `suppressed` ledger row, marks its
   entry and cancels its queued mail. A repeated event changes nothing but the end of that ledger row (12
   months from the latest notice), so no event id is stored. The
   route is exempt from the `Origin` check (exception B already names it) and does not exist without a
   provider.
4. *Send budget.* 20 mails in 24 hours and 500 in 31 days, rolling; a quarter of each stays reserved for
   confirmation mail. The free plan gives a whole Resend account 100 mails a UTC day and 3,000 a month,
   received mail included. The product's mail may share it: its backends may use 60 and 1,500 (ADR-041),
   and Keycloak and the alerts need the rest. The Worker refuses more than 20 and 1,000. One network (an
   IPv4 /24 or an IPv6 /48) gets at most a quarter of the daily budget on production, 5 mails, so one
   visitor cannot use up everybody's. The budget now counts mails that may have left, not calls: a refused
   attempt gives its count back, and a retry with the same key is not counted again. Otherwise an outage of
   the provider would use up a day's budget without one mail. The price is a known bound: a mail that leaves
   on a late retry is counted at its first attempt, so in the day after an outage up to 40 mails can leave,
   which still fits the plan beside the backends' 60. On a day with more than 20 sign-ups the later
   confirmations arrive the next day. The send tool refuses a mailing that has no room in 14 days of the
   budget; new sign-ups use the same budget first, so a mailing near that size can lose some of its mails.
5. *Sender identity.* Every current template names the responsible sender and a postal address in both
   parts, and each mail has a reply address that somebody reads. The three values are Worker secrets, so
   nothing personal is in this public repository, in the deploy artefact or in a log.
6. *Closed until complete.* None of these has a default, and production refuses to serve while one is
   missing or a known test value: the site's own domain (`brand/brand.json` still holds a reserved name),
   the final consent text and templates, accepted by the maintainer (MW.8), `RESEND_API_KEY`, `PROVIDER_EVENTS_KEY`,
   `MAIL_SENDER_NAME`, `MAIL_POSTAL_ADDRESS` and `MAIL_REPLY_TO`. The preview refuses the provider and
   each of these names, so it still cannot send a mail. A local Worker may use the transport only with a
   fake provider on loopback and a test key.
7. *Tracking.* Resend has no per-mail switch: open and click tracking are settings of the sending domain,
   off by default. `tools/waitlist-mail-dns.ts` checks them, the DKIM and return-path records, a DMARC
   policy of `reject` with reports, and that no other name sends or takes mail.

*Limits of Cloudflare's free plan that this relies on* (documentation read 2026-12-27): 10 ms of CPU per
request and per cron run, 50 requests to other services and 1,000 D1 queries per run, 5 cron triggers per
account (the preview and production use 4), 64 variables and secrets per Worker, and 7 days of Time
Travel, for which the ledger's 8 days are right. A cron pass therefore sends at most 5 mails. The CPU time
on Cloudflare itself is not measured yet.

*Consequences.* Resend sees each recipient's address and the mail with its links, keeps them for 30 days,
and stores account data in the United States whatever sending region is chosen; the privacy notice must
say so (MW.8, PRIV-8). An erasure here does not reach Resend's copies or its suppression list. Gmail sends
Resend no complaints, so a complaint there stays unseen. Resend's policy asks for less than 4 % bounces
and 0.08 % complaints: at 500 mails a month one complaint is already 0.2 %, and Resend may then stop the
account, together with any other mail that shares it. Open with the maintainer: a separate Resend team for
this mail or a place in the product's (whose three domains are in use), and what Resend's policy on
several accounts allows. The remaining checks of real mail (DKIM over both unsubscribe headers, one-click
at Gmail, the bounce path with Resend's own test addresses) need the real domain and stay criteria of MW.6.

**Amendment (step MW.6, 2026-12-27; proposed): the maintainer's tools on production.** It is confirmed with
the pull request that adds it. MW.5 limited every tool to the preview's database until a reviewed step. This
is that step, for decision 12's tools; without it production could not get its keys, and nobody could answer
a person's request about their data. It opens nothing today: production does not exist, and a production
configuration is refused while the site's domain, texts or Turnstile widget are placeholders.

1. *Named, and exact.* Production needs `--environment production --remote`. The configuration must name
   exactly the database `waitlist`, with the id in `MARKETING_PRODUCTION_D1_DATABASE_ID`, and pass every rule
   of the deployed configuration. `--remote` alone still means the preview, and each environment refuses the
   other's configuration, database id and keys. Names and ids on the maintainer's machine can be wrong
   together, so before any SQL a tool asks Cloudflare (`d1 info`) for the id's real name.
2. *Its own keys.* `waitlist-keygen.ts --environment production` writes only the rings production needs. With
   wrong keys an erasure would find nobody and report success. So the tools open every stored entry and
   compare its hash; an erasure or revocation with an unreadable entry left never counts as done. A restore
   skips this: it needs no address, and a damaged entry may be its reason.
3. *A dry run, then a typed phrase.* Erasure, revocation, the two exports, a mailing, the D1 verification and
   the restore change nothing without `--execute`. With it the tool asks for a phrase that holds the dry run's
   count and reads it from the terminal, so a plain pipe, a CI job or a repeated command line cannot
   approve; a program that opens a pseudo-terminal can. A status prints counts and needs no approval.
   After an erasure the address is looked up again, because the person may have joined again meanwhile.
4. *Files.* Keys and exports of production lie outside every git work tree, 0600, never over another file or
   on the terminal. An export ends with a reminder to delete it.
5. *Fewer secrets.* The tools no longer need the Turnstile secret, and production's do not need the mail's:
   the key file holds the rings and the rate-limit key only.

6. *No change during a restore.* A withdrawal between a restore's export and its end would be undone.
   Erasure, revocation and mailing therefore refuse while the restore lock exists or the Worker reports
   maintenance, and check again after the approval. Without the Worker's answer they refuse as well. A
   person can ask for an erasure while the Worker is closed or gone for another reason: for erasure and
   revocation a flag skips the Worker's answer, not the lock, and the typed phrase then says that no restore
   is running. The lock exists only from `apply` on, so between the export and `apply` only that statement
   protects.
7. *One mail per entry and template.* Somebody who left and joined again is a new entry without a record, a
   day after an unsubscribe already, and gets the same template again. A mailing queues only for entries without a mail of that version, so one
   that stopped half way can be run again. The record is the outbox, kept 30 days (MW-Q15): the tool refuses
   a template whose first mail is 15 days old, and can only warn once no record is left.
8. *No logs of answers.* Wrangler writes every answer to a log file unless `WRANGLER_WRITE_LOGS=false`; the
   tools set it.

The restore drill and the round trip stay on the preview. *Residual risks:* whoever has the maintainer's
Cloudflare login and key file can read every address without these tools; the guards stop mistakes, not an
attacker. Raw `wrangler d1` commands (migrations, Time Travel) have no such guard, only the rendered
configuration and the runbook's check. A key rotation has no tool yet.

**Amendment (step MW.8, 2026-12-27): who may sign up, taking back one choice, and one day for an
unsubscribed entry.** The maintainer decided the country list and the one day; the other choices are proposed
and are confirmed with the pull request that adds them. No migration.

1. *The country list.* `marketing-site/src/config/waitlist-countries.json` (ISO 3166-1 alpha-2) is the one
   source: the form's page shows the names, the build and the Worker's configuration check refuse a broken or
   empty list, and a test proves that a country comes or goes with a change of that file alone.
2. *The check.* Only the first submission is checked. The Worker reads `request.cf.country` once, after the
   maintenance and `Origin` checks and before the rate limiter, the body and the database. So a refusal reads no
   address, writes nothing, gives no keyed hash of the client address to the limiter, and is the same for every
   address. It answers 403 with `country-not-open`, or `country-unknown` when Cloudflare reports nothing, `XX` or
   `T1` (Tor); `unknownCountry` in the file can accept those. Not 451: that status is for a demand of the law
   (RFC 7725). The country is never stored, logged or counted; the log line holds the code only. Confirming,
   answering, unsubscribing, taking back a choice and erasing work from every country.
3. *What it does not do.* The country is a guess from the client's address. A VPN gets around the check, and
   a person from a listed country who travels, or whose address Cloudflare places wrongly, is refused. A
   territory with its own code (Puerto Rico, for example) is not part of its country's entry.
4. *The form* (version f2) also has a required box for the age and the country. The Worker refuses a
   submission without it and stores the form version, which stands for the box; the box's statement is versioned
   and hashed like the consent text (`legal/notices.json`).
5. *The preview.* The post-deploy check runs on machines in unknown countries. With `COUNTRY_TEST_HEADER=on` a
   request may name its country in `X-Waitlist-Test-Country`, so the preview's check covers a listed, another
   and an unknown country. The configuration check refuses the setting on production whatever its value, and without
   it the header is ignored. One empty request without the header shows, on both deployments, that the Worker
   gets a country from Cloudflare.
6. *Taking back the design-partner choice.* `POST /api/v1/waitlist/design-partner-withdrawal` with the manage
   token removes the choice and the optional answers, in any state of the entry, and nothing else: the status, the
   epoch and `purge_after` stay. It is idempotent, and its answer does not say whether there was a choice. An
   empty box in the follow-up still withdraws nothing. The withdrawal is a consent event with the purpose
   `waitlist` and the channel `email_link`, of the kind of the step whose choice it changes: `submitted` before the
   confirmation, `follow_up_saved` after it. So a confirmation reads it as it reads any form, also after a
   rollback to earlier code, and the schema stays. A kind of its own would read better and needs a rebuild of
   `consent_event`; it can come with the next migration that needs one.
7. *The choice after a restore.* It needs no ledger row, because it ends with its entry. Step 1 of decision 10
   also exports which entries have a standing choice or answers (ids and yes or no, never an answer); after step 4 every
   restored choice or answer that is not in the export goes, with an event of its own on the channel `system`.
   Naming what stands, not what was withdrawn, also covers a choice that a re-join dropped, and an incomplete
   export errs towards withdrawal. The export's format is version 2; version 1 is refused.
8. *One day for an unsubscribed entry.* The daily cleanup (03:17 UTC) deletes it at its first run after that day,
   so after less than two days while the cleanup runs. The hash-only ledger row stays 8 days from the latest
   unsubscribe and goes with the next cleanup, and Time Travel keeps a deleted row for 7 more days: at most about 16
   days in total. The proof of consent goes with the entry (MW-Q16). The links in the mails outlive it: a genuine
   link whose entry is gone gets 200 with `already-deleted`, never "unsubscribed", because its person may have
   joined again under a new entry. That entry stays: a mail client's one-click unsubscribe on an old mail gets the
   200 it needs and does not end the new sign-up. The page tells the reader to use the newest mail; a mail client
   shows nothing. The Worker cannot do better, because the link holds only the old entry's id. Time Travel keeps
   the deleted entry, its address encrypted, for 7 more days; the page says so. The ledger row
   outlives every restore point that still holds the entry, so a restore ends it again and the cleanup in step 5 deletes it.

**Amendment (step MW.8, 2026-12-27): the end of the waitlist.** The maintainer decided the two days: the last
sign-up on 5 April 2027, everything deleted by 26 April 2027. The rest is proposed and is confirmed with the pull
request that adds it. No migration.

1. *The dates.* `marketing-site/src/config/waitlist-end.json` holds two midnights with their offset. The offset is
   UTC+14, where a day ends first on Earth: sign-ups end on 5 April at 10:00 UTC (15:30 in India), and the deletion is
   promised for 26 April, 10:00 UTC. With UTC or India's time a person in Australia could still sign up on
   their 6 April. The page shows both days and the hour. The build and the Worker refuse broken dates, dates less
   than five days apart and, on production, missing ones. A deletion before 26 April 2027 is refused too: it cannot
   be undone, so moving it forward takes a second change (`EARLIEST_DELETION`). The clock decides, so the end needs no
   deploy.
2. *After the last sign-up* a submission gets 410 `waitlist-closed`, before its country, the limiter and the body
   are looked at, and nothing is stored. No mail of any kind leaves: waiting mail is cancelled. A
   confirmation link that was sent before lives its 48 hours, so confirming ends on 7 April, 10:00 UTC. A sign-up whose
   confirmation mail had to wait for the budget over the end can no longer be confirmed. The page hides the form
   by the visitor's clock and says that the waitlist is closed; the Worker's answer decides.
3. *The deletion* starts two days before the promised moment, so that two daily cleanups fit (25 and
   26 April, 03:17 UTC) and one may fail. Each of them, and every later one, empties the entries with their
   children, the ledger, the idempotency records and all counters, whatever a row's own period says. The
   funnel's totals name nobody and stay until the database is deleted. Two guards fail safe. An entry created at or after
   the end of the sign-ups means that the dates are wrong: then only the ordinary cleanup runs, and the log line is an
   error with `deletion_refused`, from the first cleanup after the end of the sign-ups on, so 19 days before the
   deletion. And the Worker's clock and the scheduler's time must both have come so far: one clock that runs ahead
   deletes nothing, and the log line is an error with `deletion_waits`. A line without an error proves the deletion only
   together with an empty status. *Not guarded:* wrong dates that pass the floor when no entry is newer
   than their end, both clocks ahead together (they are both Cloudflare's), and, in a restore, D1's clock alone.
4. *The ledger goes with the entries*, earlier than its own period. It only keeps a restore from bringing somebody
   back, and from then on every restore ends with the same deletion, as does the next daily cleanup without the
   procedure. The last trace is Time Travel's: 3 May 2027, 03:17 UTC, or the day the maintainer deletes the
   database.
5. *Withdrawing keeps working.* After 25 April, 10:00 UTC, the withdrawal routes check a link's signature and look
   whether its entry is still there. Normally it is not: they answer 200 and store nothing. An entry that a failed
   cleanup left is really ended, as before. A database that does not answer gives 503 until the promised moment and
   counts as deleted after it. A late bounce or complaint is acknowledged and not stored. So nothing new is
   collected, and the database can be deleted before the links' 30 days are over (5 May 2027, 10:00 UTC, counted
   from the last mail). Deleting a database that the Worker still binds was never tried: the runbook has a rehearsal on the
   preview, not done. The Worker, its secrets and the domain have to stay until then. The days do not conflict.
6. *The preview and the tests* do not depend on the day. With `END_TEST_HEADER=on` the end comes only for a request
   that names a time in `X-Waitlist-Test-Time`; production refuses the setting and ignores the header. The
   preview's page never closes by itself.

*By hand:* exports, mailboxes, the database, the secrets, the copies of the keys and the mail provider's
copies, in the order of `docs/runbooks/marketing-waitlist-shutdown.md` (not done).

## ADR-043: Brand registry and brand-bearing wire identifiers

**Status.** Proposed (2026-12-16), drafted by step MW.0b of the marketing programme; step MW.1
implements the registry, and the brand-neutral wire-identifier steps WI.1 to WI.3 and the rebrand
release implement the migrations. The registry's single source (MW-Q04), the frozen API key prefix
(MW-Q03.5), the migrations and their sequencing (MW-Q03.1 to MW-Q03.4 and MW-Q03.8) were decided by
the maintainer on 2026-12-15, and the shared visual identity on the dashboard (MW-Q24) on
2026-12-16; this ADR records those decisions and does not reopen them. It becomes Accepted when the
maintainer accepts it; the open questions below stay open until the maintainer answers them.

*Context.* The product name is provisional (decision #72) and the maintainer asked for one
cross-surface brand registry consumed by the marketing site, the documentation site, the dashboard,
the backend's email templates and the Keycloak theme (decision #73), so that a rebrand is one
change. Today the name is spread across those surfaces, and some brand-bearing values are not copy:
they are wire contracts, issuer identifiers, or labels bound into stored ciphertext and database
objects. No external customer holds a key, token, session or receiver integration yet, so a
contract change is cheapest now; a binding that is not customer-visible gains nothing from a rename
and can break stored data.

*Decision.*

1. **One registry.** `brand/brand.json` is the single source of brand values (MW-Q04, decided
   2026-12-15), validated by a schema. Every surface reads generated or asserted outputs:
   `docs-site/src/brand.ts` is generated from it with the same exports, `frontend/src/lib/brand.ts`
   replaces the dashboard's literal name, `deploy/keycloak/bin/render-realm.py` substitutes the
   realm and client display names and the SMTP sender display name, the backend's
   `common/Brand.java` is generated from or asserted equal to it, and the email `product-name` and
   `from-name` defaults come from it. ADR-039's sentence that every brand value is in
   `docs-site/src/brand.ts`, and D-DD29, are reworded in MW.1 to name the registry as the source.
2. **One token source.** The registry's directory also holds the design-token source that builds the
   CSS custom properties of the marketing site, the documentation site and the dashboard, with one
   internal prefix, `--hr-`, on all three (an internal identifier, kept). The token build is
   deterministic, a committed output that differs from a fresh build fails CI, and every contrast
   pair is checked in both themes. The dashboard adopts the shared colour tokens and typefaces in a
   separate, independently reviewed dashboard pull request before the marketing screenshots are
   captured (MW-Q24, decided 2026-12-16). Its source is the MW.1 registry; it adopts the marketing
   site's carbon-and-paper palette with its cyanotype accent and the typefaces Atkinson
   Hyperlegible Next and JetBrains Mono, after verifying their coverage, licence, loading and
   bundle-size impact. It preserves dark-first, light and system themes, the semantic colours of
   delivery success, failure, retries and warnings, information density, readability and
   usability, accessibility and contrast, responsive behaviour and the performance budgets, and
   leaves navigation, workflows and functionality unchanged. The existing dashboard regression,
   accessibility and end-to-end tests pass; no brand value is hard-coded in new components, so the
   change stays compatible with the rebrand; the DD.3 deterministic screenshots are recaptured
   after the pull request is approved. It blocks neither MW.3 nor MW.4 and does not disrupt
   Phase 9 qualification. The documentation site adopts the colours first and the typefaces only
   after a measured budget check.
3. **Five categories of brand-bearing identifiers**, each with its own rule:
   - *Internal implementation identifiers* (the `com.hookrelay` package, the `hookrelay.*`
     configuration tree and `HOOKRELAY_*` variables, meter and alert names, systemd units and host
     paths, image names, dashboard internals): kept; a rename has no customer-visible benefit and
     breaks deployments, dashboards and alert routing. Image names and the signature-verification
     identity follow a repository rename, not the brand, and verifiers then accept both identities.
   - *Public API contracts*: the problem-type URN and the machine API challenge realm become
     brand-neutral (decision 5); the API key prefix `hr_live_` is frozen (MW-Q03.5); the invitation
     prefix `hri_` is open question 1; the Standard
     Webhooks identifiers (`whsec_`, `webhook-id`, `webhook-timestamp`, `webhook-signature`, the
     `v1,` scheme, the envelope fields) carry no brand and stay; the OpenAPI title and the public
     hosts follow the registry and the rebrand release.
   - *Authentication and issuer identifiers*: the console challenge realm becomes neutral with the
     machine one; the Keycloak realm id and client ids are renamed at the auth-host move (decision
     5); the opaque `__Host-hr_*` cookies are open question 1.
   - *Persisted data and cryptographic bindings*: never renamed blindly (decision 4).
   - *Customer-visible branding only* (dashboard copy, email names, Keycloak display names, the
     documentation's prose, the OpenAPI title): moved behind the registry in MW.1. The licence's
     title and SPDX reference are a legal decision of the copyright holder, not a string swap.
4. **Frozen identifiers.** `brand/frozen-identifiers.json` lists each frozen value with its defining
   path, its reason and the migration plan if a rename is ever forced: the API key prefix
   `hr_live_` (its stored hash covers the whole key, prefix included, so a rename can only add an
   accepted prefix); the AES-GCM AAD labels `hookrelay.endpoint.signing-secret` and
   `hookrelay.notification.email-content` (a rename fails every stored secret's or message's tag
   check; only a dual-read re-encryption job could move them); the advisory-lock label
   `hookrelay.notification.email.budget` (mixed labels in a rolling deploy would let two locks guard
   one budget); the audit GUC `hookrelay.audit_purge` and its trigger functions (append-only
   migrations; a mismatch fails the purge closed); the hash binding of token prefixes; the backup
   stanza and dump names (the archive chain and restores of existing backups); and the database,
   broker and Compose names (persisted topology, grants and volumes). Until open question 1 is
   answered, `hri_` and the `__Host-hr_*` cookies are provisional entries.
5. **Decided migrations and their sequence** (MW-Q03.1 to MW-Q03.4 and MW-Q03.8, 2026-12-15):
   - *WI.1, any release, no contract change*: the hard-coded realm path leaves the dashboard's BFF
     and the Caddy matchers and comes from configuration; `scripts/check-keycloak-realm.py` asserts
     that the realm id agrees in the realm file, the issuer and Caddy (MW-Q03.3).
   - *WI.2, release N, additive*: console problems gain a stable `code` member (today's slug), and
     the BFF matches `code` first, falling back to the URN (MW-Q03.1).
   - *WI.3, release N+1*: problem `type` becomes `about:blank`, the BFF drops the URN fallback, and
     the challenges become `ApiKey realm="api"` and `Bearer realm="console"` (MW-Q03.2); the OpenAPI
     contract moves from 0.2.0 to 0.3.0, documented as a pre-onboarding change, and billing B.3's
     429 problems are born neutral.
   - WI.1 to WI.3 land before external beta onboarding and before billing B.3, each red-first with
     BDD tests and its own independent review. They do not block marketing steps MW.1 to MW.5.
   - *The rebrand release*, driven by the registry and allowed to follow external onboarding: the
     domains (with a dual-host API for a period, since a `POST` cannot be redirected safely, and
     permanent redirects for the documentation, dashboard and marketing hosts), the issuer host
     together with the realm and client ids (values chosen then; one cut-over with a forced
     re-login, re-sent links and passkey re-enrolment), new sending domains (whose DNS and
     reputation restart), the webhook `User-Agent` (which stays `HookRelay-Webhooks/1` in v0.4.0
     and changes with advance notice to customers, since one header value cannot be dual-accepted,
     MW-Q03.4), and the copy. Mail queued before the release goes out under the old name until it
     expires (at most 23 hours).
6. **Checks.** A repository-wide brand check (`scripts/check-brand.py`, sharing its matcher fixtures
   with the TypeScript check) fails on the product's name outside the registry and its generated
   outputs, including names split by invisible characters; it allows frozen values by exact token,
   and allows the values that a decided migration will remove as "migrating" with the step that
   removes them. A rebrand rehearsal (nightly and on every change under `brand/`) builds every
   surface with a sentinel brand and finds no old spelling in the built documentation, dashboard,
   marketing site, rendered realm, email templates and backend constant. The change classifier
   gains a `brand` class.

*Open questions* (for the maintainer; none is decided by this ADR):

1. **MW-Q03.6: the invitation prefix `hri_` and the `__Host-hr_*` cookies** (including
   `__Host-hr_theme`). Recommended: freeze them, because they are opaque, cheap to change at any
   time, and a host move resets the cookies anyway. Consequence: low.
2. **The final name and its domains (MW-Q20, MW-Q21).** The registry is built for a name that is
   not chosen yet; the rebrand release, the marketing domain and the neutral realm and client values
   wait for it.
3. **The neutral realm and client id values** are chosen at the auth-host move, not now.
4. **Repository rename.** Whether the repository is renamed with the brand is not decided; if it
   is, image names and the signature-verification identity change with it, and verifiers accept
   both identities for a period.

*Consequences.* A rebrand becomes one change to the registry plus the rebrand release's compatibility
work; frozen identifiers never change, so stored secrets, queued mail, locks, triggers, backups and
broker state survive it. Customers see two contract changes before onboarding (the problem `code`
and `type`, and the challenge realms) and, later, the `User-Agent` with notice and the host move
with a dual-host period. Every surface gains a generated brand module that must stay in step with
the registry, which the brand check and the rehearsal enforce.
