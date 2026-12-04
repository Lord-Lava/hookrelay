# Phase 3 Step 3 — SSRF-safe outbound HTTP transport verification

> **Historical record (pre-remediation).** Superseded by
> [`PRODUCTION_READINESS_AUDIT.md`](PRODUCTION_READINESS_AUDIT.md) (2026-11-23) and by the
> remediation evidence of step R9.1 (pending). This record is kept as written, apart from this
> banner, strike-throughs and dated corrections ([`VERIFICATION_POLICY.md`](VERIFICATION_POLICY.md)).
>
> Claims refuted by the audit (struck through below):
>
> - TLS SNI and certificate verification "against the connection target", and "TLS
>   hostname/certificate verification failures treated as permanent security failures" as
>   evidence of working verification (C-01): the transport used the JDK's deny-all fallback
>   verifier, so every real HTTPS delivery failed. Fixed by remediation step R1.2; see the
>   correction below and ADR-026.
> - "234 tests" (M-28): the Step 3 and Step 4 records were written in one commit after both
>   merges and report the same total, although Step 4 added 14 tests. The real totals were never
>   recorded.
> - Apache HttpClient 5 "managed by the Spring Boot BOM" (L-22, corrected by R8.7): the Boot 4.1.2
>   BOM does manage `httpclient5` (5.6.5, `dependencyInsight` on 2026-12-04), so the explicit pin in
>   `backend/build.gradle.kts` equals the managed version and is a redundant override. The
>   admission record is "Admission review - httpclient5 5.6.5" in
>   [`dependency-review.md`](dependency-review.md).
> - The transport tests listed below mocked `CloseableHttpClient` and opened no connection
>   (H-11); executed TLS coverage starts with `SsrfSafeWebhookTransportTlsIntegrationTest` (R1.2).
>
> Since superseded: `SsrfAddressValidator` was replaced by the injected `SsrfAddressPolicy`
> (R0.2, ADR-014); DNS failures are retryable and timeouts are `TIMEOUT` (R2.2); the transport
> enforces a total deadline (R3.1, ADR-017).

## Verification date
2026-11-20

## What was implemented
Commit `df27dfb` ("feat(delivery): add Phase 3 Step 3 SSRF-safe outbound HTTP transport (#11)") merged into `main`.

The transport validates DNS at connection time and pins connections to validated addresses only. Key components:

| Component | Responsibility |
|---|---|
| `WebhookTransport` | Testable transport abstraction interface |
| `SsrfSafeWebhookTransport` | Apache HttpClient 5 implementation with SSRF-safe connection handling |
| `SsrfAddressValidator` | Validates individual resolved IP addresses against public-address policy |
| `WebhookTransportProperties` | Configurable timeouts, body limits, concurrency |
| `TransportResult` / `TransportException` | Result and error types (no payload data leaked) |

## Security properties
- HTTPS only, port 443 only, no credentials, no fragments
- DNS resolved and validated at **connection time** (not registration time)
- Every DNS answer checked; mixed public/private answers rejected (defends against DNS rebinding)
- Connection pinned to first validated IPv4 address (fallback to first address)
- ~~DNS resolves the hostname to IP addresses at connection time; the connection is pinned to the first validated IP. The original hostname is sent in the HTTP `Host` header. TLS SNI and certificate verification are performed against the connection target during the TLS handshake, before the `Host` header is transmitted — the `Host` header does not control SNI.~~ Refuted by audit C-01; corrected by R1.2 (see "Correction" below).
- No redirects (`disableRedirectHandling`)
- No cookies (`disableCookieManagement`)
- No automatic retries (`disableAutomaticRetries`)
- No auth caching (`disableAuthCaching`)
- No connection reuse (`setConnectionReuseStrategy` returns `false`)
- Bounded connect/response timeouts
- Bounded response-body consumption (default 8 KiB, max 1 MiB)
- Reserved/transport headers rejected; only `webhook-id`, `webhook-timestamp`, `webhook-signature` allowed
- ~~TLS hostname/certificate verification failures treated as permanent security failures~~ Refuted as a verification claim by audit C-01: every handshake failed. Since R1.2 a real verification failure is the permanent `TLS_FAILURE`.

## Correction (2026-11-23)

The TLS statements above did not hold until remediation step R1.2 (audit finding C-01 in
`docs/PRODUCTION_READINESS_AUDIT.md`). The transport passed
`HttpsURLConnection.getDefaultHostnameVerifier()` to HttpClient. That JDK fallback verifier
rejects every host name, so every real HTTPS delivery failed as a permanent `TLS_FAILURE`. The
tests listed below mocked `CloseableHttpClient` and never opened a TLS connection, so they did not
catch it. The same step fixed the request target, which was rebuilt from the decoded path and
query and therefore rewrote or rejected percent-encoded URLs (H-05).

Since R1.2 the transport uses HttpClient's `DefaultHostnameVerifier` through
`DefaultClientTlsStrategy`. SNI and certificate verification use the original hostname while the
TCP connection stays pinned to the validated address. The TLS handshake has its own timeout
(`handshake-timeout`, default 3 s). `SsrfSafeWebhookTransportTlsIntegrationTest` proves this over
real TLS against a loopback receiver. A full documentation pass follows in step R7.4.

## Verification evidence

Commands run from repository root unless noted.

| Check | Command/evidence | Outcome |
|---|---|---|
| Toolchain | `./backend/gradlew -p backend --no-daemon --version` | Java 25.0.5; Gradle 9.9.1 |
| Build, tests, SBOM | `./backend/gradlew -p backend --no-daemon clean check bootJar cyclonedxBom` | **Passed**; ~~234 tests, zero failures/errors/skips~~ (count unreliable, audit M-28; never recorded) |
| Dependency scan | `./backend/gradlew -p backend dependencyCheckAnalyze --rerun-tasks` | **Passed**; 20 findings against `dependency-management-plugin-1.1.7.jar`, all MEDIUM/LOW (CVSS 2.6–6.8), zero High/Critical (≥7.0). All are false positives: the Gradle build plugin is misidentified as `spring_framework:1.1.7`; none of the CVEs apply to a Gradle plugin. `failBuildOnCVSS = 7.0` correctly allows the build. |
| Scan without NVD key | `env -u NVD_API_KEY ./backend/gradlew -p backend dependencyCheckAnalyze --rerun-tasks` | **Passed**: same 20 findings; no credential-dependent bypass |
| Image scan | `scripts/scan-containers.sh` | **Passed**: 0 HIGH/CRITICAL image vulnerabilities, 0 secret findings |
| Secret scan | Included in `scripts/scan-containers.sh` | **Passed**: 0 secret findings |

### Transport-specific test results (Step 3)

| Test class | Tests | Failures | Errors |
|---|---|---|---|
| `SsrfSafeWebhookTransportTest` | 5 | 0 | 0 |
| `SsrfAddressValidatorTest` | 12 | 0 | 0 |
| `DnsPinningIntegrationTest` | 3 | 0 | 0 |
| **Step 3 subtotal** | **20** | **0** | **0** |

### Related SSRF security tests (pre-existing, re-validated)

| Test class | Tests | Failures | Errors |
|---|---|---|---|
| `DefaultSsrfUrlValidatorTest` | 23 | 0 | 0 |
| `DnsPolicyTest` | 3 | 0 | 0 |

### Full build test results

| Suite | Tests | Failures | Errors | Skipped |
|---|---|---|---|---|
| All backend tests | ~~234~~ (unreliable, audit M-28) | 0 | 0 | 0 |

## Official API sources reviewed
- [Apache HttpClient 5 DNS resolver](https://hc.apache.org/httpcomponents-client-5.6.x/current/httpclient5/apidocs/org/apache/hc/client5/http/DnsResolver.html)
- [Spring Framework HttpComponents request factory](https://docs.spring.io/spring-framework/docs/7.0.10/javadoc-api/org/springframework/http/client/HttpComponentsClientHttpRequestFactory.html)
- [PostgreSQL 18 error codes](https://www.postgresql.org/docs/18/errcodes-appendix.html) (SQLSTATE classification for transient vs permanent failures)
- [RabbitMQ queue limits and overflow policies](https://www.rabbitmq.com/docs/maxlength)

## Notes
- No new application runtime dependency version was introduced beyond Apache HttpClient 5. Corrected by R8.7: Spring Boot 4.1.2's BOM manages `httpclient5` at 5.6.5 and the build also pins 5.6.5 explicitly (a redundant override, recorded in `dependency-review.md`).
- `WebhookTransportProperties` uses `@ConfigurationProperties("hookrelay.delivery.transport")` with sensible defaults; no environment variable overrides are required for operation.
- The transport is not yet wired into the delivery dispatcher; it is available for Step 5 (dispatch/retry) to use.
- Outbound delivery remains disabled by default; no worker is enabled by this step.
