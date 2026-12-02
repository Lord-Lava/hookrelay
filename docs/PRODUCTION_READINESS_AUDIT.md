# HookRelay — Production Readiness, Architecture and Security Audit

**Audit date:** 2026-11-23 · **Target:** https://github.com/Lord-Lava/hookrelay · **Default branch:** `main` @ `6c31087` ("Phase 3 Step 6 retry engine and persistent DLQ", merged 2026-11-22) · **Open PR reviewed separately:** #19 `feat/step7-replay-cancellation-lifecycle` @ `9630e1d` (CI green, not merged) · **Auditor role:** independent principal-engineer pre-production due diligence.

This report distinguishes four kinds of evidence: **[RUN]** executed and observed in this audit; **[CODE]** traced in source with file:line references; **[AGENT-VERIFIED]** found by one of 16 dimension auditors and upheld by independent refute/reproduce/severity verifiers; **[DOC]** a repository claim that was *not* treated as proof. Nothing below is inferred from passing CI alone.

---

## A. Executive verdict

**Overall Production Readiness: 4.8 / 10** (weighted, see K)
**Engineering Quality: 6 / 10**
**Production Verdict: NOT READY**

| Dimension | Score |
|---|---|
| Engineering implementation quality | 6 / 10 |
| Security posture | 5 / 10 |
| Reliability / correctness | 4 / 10 |
| Production readiness today | 2 / 10 |

**Direct answers**

1. **Private beta?** No. The outbound delivery engine cannot be switched on ([RUN] startup aborts: no `WebhookSigner` bean) and, once that is fixed, every HTTPS delivery fails TLS hostname verification and is dead-lettered on the first attempt ([RUN] against `example.com` and `www.cloudflare.com`). HookRelay has never delivered a webhook through its production code path. A beta would receive events and deliver nothing.
2. **Paying customers' production traffic?** No. In addition to the above: an unauthenticated client can bypass authentication, per-project rate limiting and the request-body cap on every `/v1` route by sending `/v1;x/…` or `/%76%31/…` ([RUN]); one slow destination stalls all tenants' deliveries *and* event publishing because all background work runs synchronously on one scheduler thread with no total request deadline ([CODE], Boot default verified [RUN]); percent-encoded destination URLs are mis-delivered or undeliverable ([RUN]).
3. **Business-critical traffic?** No, and not after the P0 fixes either: the retry policy actually exhausts in 11–21 minutes (not the documented 24 h), the outbox publisher tops out below 25 events/s per instance and slows further as its backlog grows ([RUN] query plan), there is no customer-visible delivery/DLQ API, no delivery metrics, no alerting, no backup/restore or runbooks, and signing secrets are not interoperable with the Standard Webhooks SDKs the docs point receivers to.
4. **Single biggest technical risk:** the delivery engine (Phase 3 Steps 3–6) has been built, documented as "verified", and merged without ever being executed end-to-end. The two blocking defects (C-01, H-01) are each one line, but the condition that allowed them (every transport test mocks the HTTP client; no test or smoke run enables the dispatcher) means the whole outbound stack's runtime behaviour, including SSRF pinning and TLS verification, is currently *asserted*, not *proven*.
5. **Top three changes before launch:** (1) make the engine real: register the signer bean, replace the deny-all hostname verifier with HttpClient's `DefaultHostnameVerifier`, fix the raw-path construction, and add a Testcontainers test that boots the context with the dispatcher enabled and delivers to a real TLS server; (2) make admission default-deny: authenticate everything except an explicit health allowlist using the servlet-decoded path (or adopt Spring Security), and add bypass regression tests for `;params` and percent-encoding; (3) make dispatch bounded and isolated: a dedicated bounded worker pool, an enforced total attempt deadline shorter than the lease, a scheduler thread per loop, and per-tenant fair ordering, with a load test that proves one slow tenant cannot delay another.

What is genuinely good (and it is substantial): the PostgreSQL schema and tenant-isolation discipline (composite project FKs, state-machine CHECK constraints, lease fencing with DB time), the transactional-outbox semantics (claim, confirm, fencing) and the fan-out design, the SSRF address policy, the cryptographic primitives, and the supply-chain/CI posture are above average for a project at this stage. The problem is not the design of the persistent core; it is that the execution layer above it is an unexercised prototype wrapped in verification documents that overstate what was checked.

---

## B. Architecture assessment

### B.1 Actual architecture (reconstructed from code, not docs)

```
POST /v1/events ─► ApiKeyAuthenticationFilter (X-Api-Key; SHA-256 lookup by prefix; constant-time compare;
                 │  UPDATE api_keys.last_used_at per request)            [filters apply only when raw URI starts with "/v1/"]
                 ├► ProjectRateLimiter (DB fixed window 1000/60s, V7)
                 ├► RequestBodySizeLimitFilter (buffers ≤270,336 B)
                 └► EventIngestionService.accept @Transactional: canonical JSON → fingerprint →
                    INSERT events ON CONFLICT(project_id, idempotency_key) DO NOTHING → INSERT outbox_messages(full payload) → 202

OutboxPublisher @Scheduled(1 s)   ─┐  all four @Scheduled loops share Boot's DEFAULT scheduler: ONE thread
  ≤25× claimNext (1 row, FOR UPDATE SKIP LOCKED, 30 s lease) → send persistent AMQP msg → wait correlated confirm ≤5 s → markPublished (fenced)
RabbitMQ: durable topic exchange → durable classic queue (+DLX/DLQ); no quorum, TTL or length bounds
FanoutConsumer (OFF by default; needs 3 flags): MANUAL ack after commit; 2 consumers × prefetch 10; reject→broker DLQ; transient DB failure → pause/restart
  EventFanoutService REQUIRES_NEW: verify outbox identity → lock event → dedupe via event_fanouts PK → single CTE INSERT of ≤1000 deliveries+cycles
  (destination_url snapshot; policy v1 = 8 attempts / 24 h hard-coded)
DeliveryDispatcher (OFF by default) @Scheduled(250 ms) ─┘
  listDue(≤16, fleet-wide) → in-memory DispatchControlService → DeliveryStore.claim
     lock(): project_dispatch_controls FOR UPDATE → endpoint_dispatch_controls FOR UPDATE → endpoints FOR UPDATE → deliveries FOR UPDATE
  → DeliveryWorker.process SYNCHRONOUSLY on the scheduler thread:
     preflight (frozen body, decrypt secret, HMAC sign) → startAttempt tx → SsrfSafeWebhookTransport.send → finishAttempt tx (fenced by lease_token)
  recoverExpiredLeases @Scheduled(5 s) → UNKNOWN + reschedule ; expireHorizon @Scheduled(5 s) → DEAD_LETTERED
SsrfSafeWebhookTransport: validate URL → resolve ALL answers → validate ALL → pin first IPv4 → TLS with SNI = original host →
  hostname verifier = HttpsURLConnection.getDefaultHostnameVerifier() (DENY-ALL) → every handshake fails
  no redirects/reuse/cookies; connect 3 s; per-read 5 s; totalTimeout 15 s defined but never applied; body ≤8 KiB
Retry: 2xx ok; 408/429/5xx retry; other 4xx & 3xx permanent; SSRF/TLS/DNS permanent; IO retry.
  RetryScheduler 10 s·2^(n−1), cap 3600 s, equal jitter, n = LIFETIME attempt number
DLQ = deliveries.status = DEAD_LETTERED (+ cycles, attempts). No read API. Replay only in PR #19.
```

### B.2 Strengths (with evidence)

- **PostgreSQL as the source of truth, enforced by the schema.** Composite `(project_id, id)` uniques and FKs make cross-tenant references impossible (V10:3-6, 17-19, 40-41); the delivery state machine is mirrored by CHECK constraints on lease, due-time and terminal columns (V10:20-37) and a partial unique index guaranteeing one STARTED attempt per delivery (V11:13-14). The idempotency arbiter is a partial unique index plus `ON CONFLICT DO NOTHING RETURNING` with a constant-time fingerprint compare (V1:62-64; EventIngestionService.java:24-30, 74-80).
- **Transactional outbox done properly.** Claim in a short transaction with `FOR UPDATE SKIP LOCKED` and a DB-time lease; publish outside the transaction; correlated publisher confirms and mandatory returns checked before the row is marked published; fenced `markPublished` (OutboxStore.java:11-30, 58-73; OutboxPublisher.java:82-100).
- **Fan-out is atomic and idempotent.** One materialized CTE inserts deliveries and cycle 0 for ≤1000 enabled, non-deleted, exactly-subscribed endpoints under an event-row lock; the `event_fanouts` marker makes redelivery a no-op; MANUAL ack happens only after commit; transient DB failures pause the container instead of requeue-looping (FanoutStore.java:154-172; FanoutConsumer.java:84-114, 146-181). Proven with a real broker, including crash-before-ack and 4-way concurrency (FanoutIntegrationTest).
- **SSRF address policy is better than a typical denylist.** HTTPS/443 only; userinfo, fragments and zone IDs rejected; literal parsing via `InetAddress.ofLiteral` with IPv4-mapped spellings rejected; IPv6 is an allowlist of 2000::/3 minus special ranges; every DNS answer is validated; the connection is pinned to the validated IP with SNI/verification against the original hostname; redirects disabled; bounded resolver (DefaultSsrfUrlValidator.java:27-111; SsrfSafeWebhookTransport.java:196-247; SystemDnsResolver.java:19-58).
- **Cryptographic primitives are correct.** AES-256-GCM with fresh 96-bit nonces and 128-bit tags, strict key validation, multi-version decryption keyring, 256-bit SecureRandom secrets revealed once, redacted `toString` on secret-bearing records (AesGcmSigningSecretService.java:54-138; EndpointService.java:275-288).
- **Supply chain and CI.** Dependency locking on all configurations, SHA-256 verification metadata (545 components), pinned plugin and action versions, fail-closed OWASP Dependency-Check with narrow time-boxed suppressions, CycloneDX SBOM, Trivy image/secret scan, CodeQL, non-root container (build.gradle.kts; verify.yml; Dockerfile).
- **Test harness quality where it exists.** Real PostgreSQL/RabbitMQ Testcontainers, 4-thread race helpers for claims/completions/idempotency/subscriptions/capacity, migration upgrade test from V4, exact-quota HTTP test (DeliveryStoreIntegrationTest.java:752-767; HttpSecurityIntegrationTest.java:212-223).

### B.3 Weaknesses and architectural risks

1. **The execution layer is a prototype.** There is no worker pool: outbound HTTP runs inline inside `@Scheduled pollAndDispatch` on Boot's single default scheduler thread, which also runs outbox publishing, lease recovery and horizon expiry (DeliveryDispatcher.java:40-82, 71; OutboxPublisher.java:64; Boot `TaskSchedulingProperties$Pool.size = 1` [RUN]). Per-instance delivery concurrency is exactly one; the 4/project and 1/endpoint limits in `DispatchControlService` are vacuous; `maxConcurrentClaims=16` is only a batch size.
2. **Every delivery mutation serializes on a per-project row lock** (`project_dispatch_controls FOR UPDATE`, DeliveryStore.java:429-435) even though admission is in-memory. This is both a throughput ceiling and a lock-ordering hazard that PR #19 has already tripped over.
3. **Configuration drift.** `totalTimeout`, `retryBaseSeconds`, `retryMaxSeconds`, `cycleDeadline` are validated at startup and ignored; the retry scheduler and the fan-out policy are hard-coded (RetrySchedulerConfiguration.java:12; EventFanoutService.java:93; WebhookTransportProperties.java:24).
4. **Payload stored three times** (events.payload, outbox_messages.payload, event_fanouts.body) with no retention or purge anywhere.
5. **Fleet-wide polling against tenant-leading indexes** (DeliveryStore.java:68-132 vs V11:3-7) will degrade exactly during destination outages.
6. **The outbox publisher is a serial confirm-per-message loop.** Single-row claims, a synchronous confirm wait per message and a fixed 1 s poll cap publishing below 25 messages/s per instance, and the claim's `ORDER BY created_at` cannot be served by `idx_outbox_claimable`, so every claim sorts the whole due backlog (OutboxPublisher.java:64-93; OutboxStore.java:11-30; V1:85-86; [RUN] plan in Appendix B).
7. **Over-engineering in the wrong place:** control-row locks on every mutation, a redundant `SET CONSTRAINTS ALL DEFERRED`, duplicated bean definitions, two independently maintained 1000-caps; **under-engineering where it matters:** no bounded executor, no total deadline, no metrics, no fail-fast on missing signing key, no graceful shutdown of in-flight deliveries.

### B.4 Decisions that will be hard to change after customers onboard

- Signing-secret encoding (base64url, incompatible with Standard Webhooks SDKs) and the HMAC canonical string — customers store secrets and write verifiers against them.
- `webhook-id = deliveryId` as the receiver-side correlation key; body envelope v1 byte layout (it is what gets signed).
- Project-wide uniqueness of replay `Idempotency-Key` (schema index) versus the per-delivery semantics the API implies.
- Frozen `destination_url` per delivery (replay cannot follow a corrected URL).
- Lifetime-vs-cycle attempt-number semantics baked into persisted cycles; the hard-coded 8/24 h policy on every cycle row.
- Classic (not quorum) queue type; cannot be changed in place.

---

## C. Plan vs implementation matrix

| Component | Planned | Actual (main @ 6c31087) | Evidence | Gap |
|---|---|---|---|---|
| Event ingestion + idempotency | Phase 1 | Implemented | EventIngestionService; V1 uq_events_project_idempotency; 8-thread race test | 400 vs documented 413 on oversize data; NUL in object keys → 500 |
| Transactional outbox + confirms | Phase 1 | Implemented | OutboxPublisher/OutboxStore; OutboxIntegrationTest with real broker | unbounded retries, no backlog metric, shares the single scheduler thread |
| API-key auth, tenant context | Phase 1 | Implemented (no key-management API) | ApiKeyAuthService; HttpSecurityIntegrationTest | raw-URI filter bypass (H-02); per-request hot-row write |
| Project rate limiting | Phase 2 | Implemented | ProjectRateLimiter; V7 | bypassable via H-02; fixed window |
| Endpoints, subscriptions, soft delete, URL identity, capacity | Phase 2 | Implemented | endpoint/**; V2–V5; 37-test controller IT | subscriptions unbounded; no retention |
| Signing secrets AES-GCM + keyring + rotation + audit | Phase 2 | Implemented | AesGcmSigningSecretService; V4/V6 | no KMS (deployment); no AAD; no re-encryption path |
| SSRF registration policy | Phase 2 | Implemented | DefaultSsrfUrlValidator; 23 tests | — |
| Delivery persistence / state machine (Step 1) | Phase 3 | Implemented | V8–V11; DeliveryStore; 23 ITs | per-project lock serialization |
| Fan-out consumer (Step 2) | Phase 3 | Implemented, OFF by default | FanoutConsumer/EventFanoutService/FanoutStore; 14 ITs | operator must set 3 undocumented-in-compose flags |
| SSRF-safe transport (Step 3) | Phase 3 | Implemented but **non-functional** | SsrfSafeWebhookTransport | deny-all hostname verifier (C-01); decoded path (H-05); no total deadline (H-04) |
| HMAC signing (Step 4) | Phase 3 | Implemented, **not wired** | HmacSha256WebhookSigner has no bean | H-01; secret encoding incompatible with Standard Webhooks SDKs (H-06) |
| Dispatcher / worker / leases (Step 5) | Phase 3 | Implemented, OFF by default, **cannot start** | DeliveryDispatcher/Worker | H-01, H-03 |
| Retry engine + DLQ state (Step 6) | Phase 3 | Implemented | RetryScheduler; DeliveryStore | effective window 11–21 min; config ignored; error codes NULL |
| Replay, cancellation, lifecycle (Step 7) | Phase 3 | PR #19 open | DeliveryReplayService; V12 | deadlock (H-07); IN_PROGRESS result loss (H-08); key handling 500s (M-22) |
| Delivery history / attempts / DLQ APIs (Step 8) | Phase 3 | Not implemented | — | customers cannot see or discover deliveries; replay unusable from the public API |
| Backpressure, fairness, observability (Step 9) | Phase 3 | Not implemented | one counter metric exists | — |
| E2E tests, Postman, docs (Step 10) | Phase 3 | Partial | Postman covers Phase 1–2 routes; CI lints but does not run them | no delivery E2E anywhere |
| Dashboard, billing, organizations/users, API-key management | Phase 4+ | Not implemented | placeholder packages | tenants are provisioned by SQL |
| Retention, backup/restore, DR, runbooks, alerting | Pre-launch | Not implemented / not documented | — | — |
| API-key lifecycle (create/rotate/revoke/expire), tenant suspend, per-project quotas | Phase 4+ | Not implemented | keys and projects are inserted by SQL/`LocalDevDataInitializer` | no way to revoke a leaked key without DB access |
| Signing-secret rotation overlap (dual signatures in `webhook-signature`) | AGENTS.md §7.4 | Not implemented | rotation is an atomic replacement (EndpointService.rotateSecret) | receivers must switch secrets instantaneously |
| Security response headers (HSTS, `X-Content-Type-Options`, `Cache-Control: no-store` on all API responses) | — | Not implemented | no Spring Security / header filter | deployment edge must add them |
| Idempotency-key TTL / expiry contract | OVERVIEW §7.1 open question | Not defined | keys are permanent (partial unique index, no cleanup) | storage and semantics undefined |
| Repository governance (SECURITY.md, LICENSE, CODEOWNERS; branch protection claimed in CONTRIBUTING.md) | — | Not present / not inspectable | repo root | no disclosure policy, no licence |
| CI: build/tests/SBOM/Trivy/CodeQL/SCA | — | Implemented | .github/workflows/verify.yml | SCA cannot run without NVD key (forks/local); Newman smoke not executed in CI |

---

## D. Findings by severity

Severity definitions follow the brief. "Confirmed" = traced fully in code and, where marked [RUN], reproduced in this audit. Line numbers refer to `backend/src/main/java/com/hookrelay/…` unless prefixed `PR19:`.

### CRITICAL

**C-01 — Outbound TLS hostname verifier is the JDK deny-all fallback; every real HTTPS delivery fails and is dead-lettered** · Confirmed [RUN] · main and PR19
- *Files:* delivery/transport/SsrfSafeWebhookTransport.java:101-103, 103-123, 307-317; delivery/transport/TransportException.java:68-78.
- *Evidence:* `new SSLConnectionSocketFactory(sslContext, HttpsURLConnection.getDefaultHostnameVerifier())`. The JDK's `HttpsURLConnection$DefaultHostnameVerifier.verify()` returns `false` unconditionally (it is a fallback for HttpsURLConnection's own built-in check, which Apache HttpClient does not perform). HttpClient calls the verifier after the handshake and throws `SSLPeerUnverifiedException` when it returns false. **Reproduced:** on a live, valid TLS session to `example.com` the configured verifier returned `false` while `org.apache.hc.client5.http.ssl.DefaultHostnameVerifier` returned `true`; the real `SsrfSafeWebhookTransport.send("https://example.com/")` threw `Transport failure: TLS upgrade failed: Certificate for <example.com> doesn't match any of the subject alternative names: [example.com, *.example.com]`, classified `TLS_FAILURE`, `permanent=true` (identical result for `www.cloudflare.com`).
- *Root cause:* wrong verifier class chosen; the transport's only tests inject a mocked `CloseableHttpClient`, so the TLS path has never executed under test.
- *Scenario:* dispatcher enabled; event fans out to a correctly configured customer endpoint with a valid certificate → attempt 1 fails with `TLS_FAILURE` → `PERMANENT_FAILURE` → `DEAD_LETTERED`. 100% of HTTPS deliveries.
- *Impact:* the product's core function does not work. Also contaminates the audit trail with misleading "TLS failure" reasons for every customer.
- *Fix:* use HttpClient's own verifier (`HttpsSupport.getDefaultHostnameVerifier()` / `new DefaultHostnameVerifier()`); keep the original-hostname SNI strategy.
- *Regression test:* `givenValidCertificateForOriginalHost_whenSendToPinnedIp_thenReturns2xx` against a local TLS server with a SAN cert (and `givenCertificateForOtherHost_…_thenTlsFailure`). No mocks of the HTTP client.

### HIGH

**H-01 — The delivery engine cannot be enabled: no `WebhookSigner` bean exists** · Confirmed [RUN] · main and PR19
- *Files:* delivery/signing/HmacSha256WebhookSigner.java:22 (no stereotype); delivery/application/DeliveryDispatcherConfiguration.java:46-63; delivery/application/DeliveryWorker.java:43-50.
- *Evidence:* **Reproduced:** `java -jar … --hookrelay.delivery.dispatcher.enabled=true` against a real PostgreSQL → `APPLICATION FAILED TO START … Parameter 3 of method deliveryWorker in DeliveryDispatcherConfiguration required a bean of type 'com.hookrelay.delivery.signing.WebhookSigner' that could not be found.` The control run with the flag absent starts normally.
- *Root cause:* no `@Component`/`@Bean` for the signer; nothing in tests, compose or CI ever boots the context with the dispatcher enabled (the compose smoke test stops at a PENDING delivery).
- *Impact:* Steps 5–6 are unreachable in any deployment without a code change; combined with C-01 the engine has never run.
- *Fix:* register the signer; add a `@SpringBootTest` that starts with the dispatcher enabled. (Note: the duplicate `@Repository/@Service/@Component` + `@Bean` definitions in `DeliveryDispatcherConfiguration` do **not** abort startup on Spring 6.1+/Boot 4.1 [RUN], but should be removed.)

**H-02 — Admission filters are bypassed by path parameters or percent-encoding; auth, rate limit and body cap are all skippable** · Confirmed [RUN] · main and PR19
- *Files:* auth/ApiKeyAuthenticationFilter.java:36-39; common/RequestBodySizeLimitFilter.java:42-45; config/FilterConfiguration.java:14-34.
- *Evidence:* both filters return `!request.getRequestURI()…startsWith("/v1/")` on the **raw** URI, while Spring MVC matches the decoded, `;param`-stripped path. **Reproduced** on the packaged app: `POST /v1/events` without a key → 401 `"A valid X-Api-Key header is required."` (filter); `POST /v1;x/events` and `POST /%76%31/events` without a key → 401 `"Tenant context is not available for this request"` (controller reached; filters skipped); a 600,040-byte body to `/v1;x/events` was fully parsed by Jackson before the 401 (the canonical path caps bodies at 270,336 bytes); `GET /v1;x/endpoints` likewise reached the controller.
- *Impact:* `TenantContext.require()` still prevents data access, but an unauthenticated client can (a) evade per-project rate limiting, (b) push arbitrarily large JSON into Jackson tree parsing on every `/v1` route — with `-XX:+ExitOnOutOfMemoryError` (Dockerfile) a large enough body terminates the process — and (c) hit controller argument resolution/validation for free. Any future controller that touches a repository before `require()` would become a tenant-isolation hole.
- *Fix:* default-deny: apply authentication to every request except an explicit allowlist (`/actuator/health/**`) using the servlet's decoded path, or move authentication into Spring Security / a `HandlerInterceptor` that sees the same path MVC matches. Keep the body cap for all methods and paths.
- *Regression tests:* `givenPathParameterInPrefix_whenPostWithoutKey_thenFilterRejects401`, `givenPercentEncodedPrefix_…`, `givenOversizedBodyOnPathParameterPath_when…_then413`.

**H-03 — All background loops share one scheduler thread and the dispatcher performs HTTP synchronously; one slow destination stalls every tenant's deliveries, outbox publishing and lease recovery** · Confirmed [CODE]+[RUN default] · main and PR19 · *Severity note:* eight dimension auditors rated this HIGH; the performance auditor and all three of its verifiers rated it CRITICAL. It is kept HIGH only because it is unreachable until C-01/H-01 are fixed; it is a P0 architectural blocker either way.
- *Files:* delivery/application/DeliveryDispatcher.java:40-82 (HTTP inline at :71), :85, :116; outbox/OutboxPublisher.java:64-80, 92-93; HookRelayApplication.java:8; no `TaskScheduler`/`spring.task.scheduling.*` anywhere; Boot 4.1.2 `TaskSchedulingProperties$Pool.size` default = 1 [RUN javap].
- *Scenario:* 16 due deliveries to an endpoint that accepts TCP but answers slowly: one poll takes minutes; during it `scheduledPublish` does not run (accepted events are not published — 202 was already returned), expired leases are not recovered, horizons are not expired, and no other tenant is served. Conversely a RabbitMQ outage makes each outbox poll take up to 25 × 5 s, starving dispatch. With multiple instances, the same delivery is re-claimed after its 60 s lease and freezes the next instance.
- *Impact:* cross-tenant denial of service of the core function, triggerable by any customer's endpoint behaviour; also invalidates the documented "16 concurrent claims" and the `DispatchControlService` limits.
- *Fix:* dedicated bounded executor for attempts (claim on the scheduler, execute on the pool, release capacity on completion); separate scheduler threads (or `spring.task.scheduling.pool.size`) for outbox, dispatch and recovery; enforce a total deadline (H-04) shorter than the lease; make `DispatchControlService` thread-safe (it is check-then-act today, DispatchControlService.java:54-66).
- *Regression test:* two tenants, one endpoint that sleeps 10 s; assert tenant B's p99 is unaffected and the outbox still publishes within 2 s.

**H-04 — No total request deadline: `totalTimeout` is validated but never applied; a slow-drip destination can hold the dispatcher for hours and outlive the 60 s lease** · Confirmed [CODE] (runtime reproduction declined by operator) · main and PR19
- *Files:* delivery/transport/WebhookTransportProperties.java:16, 24, 31 (only use); delivery/transport/SsrfSafeWebhookTransport.java:131-137 (connect/connection-request/response timeouts only), 344-365 (`readBounded` loops until 8,193 bytes).
- *Scenario:* endpoint returns `200` headers and then one body byte every 4.9 s (per-read timeout is 5 s): ~8,193 reads ≈ 11 hours inside `send()`. The lease expires at 60 s; `recoverExpired` marks the attempt UNKNOWN and reschedules; a second instance re-sends (duplicate), and when the first instance finally returns, `finishAttempt` is rejected by `owns()` and the real outcome is lost. The documented at-least-once window ("crash after success") is thus widened to "any slow endpoint".
- *Fix:* enforce `totalTimeout` with a request-level watchdog (`HttpUriRequestBase.abort()` from a scheduled task or `RequestConfig` + `ConnectionConfig` + an overall `Timeout` on the executor future); cap total attempt time well below `leaseDuration`.
- *Regression test:* slow-drip server; assert `send()` returns `RETRYABLE_FAILURE/TIMEOUT` within `totalTimeout + 1 s`.

**H-05 — Request target is rebuilt from percent-DECODED path and query; encoded destination URLs are mis-delivered or permanently undeliverable** · Confirmed [RUN] · main and PR19
- *Files:* delivery/transport/SsrfSafeWebhookTransport.java:206 (`uri.getPath() + "?" + uri.getQuery()`), 229-230; endpoint/application/EndpointUrls.java:17-22 (stores raw bytes, so registration accepts these URLs).
- *Evidence:* **Reproduced** with the bundled httpclient5-5.6.5: `/tenants/acme%2Fprod/hook` → request-URI `/tenants/acme/prod/hook` (different resource, silent mis-delivery); `?token=a%26b%3Dc` → `?token=a&b=c` (query semantics changed); `/path%20with%20space/hook` → `IllegalArgumentException: Illegal character in path`; `?q=100%25` → `Malformed escape pair`. The exceptions are caught by the generic `catch (Exception e)` (:315) and classified `TRANSPORT_FAILURE` (retryable), so the delivery burns all 8 attempts and dead-letters with a misleading cause.
- *Fix:* use `uri.getRawPath()`/`uri.getRawQuery()`; add tests with encoded reserved characters.

**H-06 — Signing-secret encoding (unpadded base64url) is incompatible with the Standard Webhooks specification and reference SDKs that the code and docs claim to follow** · [AGENT-VERIFIED 3/3] · main and PR19
- *Files:* security/AesGcmSigningSecretService.java:87-91 (`Base64.getUrlEncoder().withoutPadding()`); delivery/signing/HmacSha256WebhookSigner.java:76-91 (`Base64.getUrlDecoder()`); delivery/signing/WebhookSigner.java:5-14 ("per the Standard Webhooks v1 specification").
- *Evidence:* the Standard Webhooks spec and reference libraries decode the `whsec_` secret with **standard** base64 (Go `StdEncoding`, Java `Base64.getDecoder()`, Python `b64decode` which silently drops non-alphabet characters). About 74% of generated secrets contain `-` or `_`; receivers using those SDKs will either reject the secret or derive a different key and fail every verification.
- *Impact:* customers cannot verify signatures with the ecosystem tooling they are pointed to; once secrets are stored by customers, changing the encoding is a breaking migration. No receiver-side verification documentation exists in README/OpenAPI (see M-29).
- *Fix:* decide the protocol now (standard base64 with padding to match Standard Webhooks, or document a HookRelay-specific format with an official verification snippet), add a known-answer test vector shared with the docs.

**H-07 — PR #19 `deleteEndpoint` acquires locks in the reverse order of `DeliveryStore.lock()`; deadlock with concurrent delivery transactions** · Confirmed [RUN] · PR19
- *Files:* PR19:endpoint/application/EndpointService.java:200-239 (`findForUpdateAndProject` → endpoints row FOR UPDATE first, then project/endpoint control rows); delivery/repository/DeliveryStore.java:425-465 (control rows first, endpoint row third); PR19 docs/PHASE_3_DELIVERY_ENGINE.md §10 claims the same order "to avoid deadlocks" — false.
- *Evidence:* **Reproduced** on PostgreSQL 18.7 with V1–V12 applied using the exact SQL sequences: `ERROR: 40P01: deadlock detected … while locking tuple (0,1) in relation "endpoints"`.
- *Impact:* PostgreSQL aborts one side after `deadlock_timeout`: either the DELETE returns 500, or a worker `claim/startAttempt/finishAttempt/recoverExpired` transaction is rolled back — a lost `finishAttempt` means the real HTTP result is discarded and the webhook is re-sent after lease expiry.
- *Fix:* take the control-row locks before the endpoint row (or route the deletion through `DeliveryStore` so the order is owned in one place) and add a two-session deadlock test.

**H-08 — PR #19 endpoint deletion aborts the STARTED attempt of IN_PROGRESS deliveries but leaves the delivery IN_PROGRESS; the real HTTP outcome is discarded and the delivery ends DEAD_LETTERED up to 24 h later** · Confirmed [CODE] · PR19
- *Files:* PR19:delivery/repository/DeliveryStore.java `cancelQueuedDeliveriesForEndpoint` (UPDATE delivery_attempts … status IN ('PENDING','RETRY_SCHEDULED','IN_PROGRESS') AND outcome='STARTED' → ABORTED; UPDATE deliveries only for PENDING/RETRY_SCHEDULED); delivery/repository/DeliveryStore.java:294-309 (`finishAttempt` requires `outcome='STARTED'` → 0 rows → `false`), 319-348 (`recoverExpired`), 372-383 (`expireHorizon`).
- *Scenario:* worker mid-HTTP; customer deletes the endpoint; receiver returns 200; `finishAttempt` → false; delivery stays IN_PROGRESS until lease expiry → RETRY_SCHEDULED (never claimable: endpoint deleted) → after ≤24 h `DEAD_LETTERED/RETRY_HORIZON_EXPIRED`. A delivered webhook is recorded as a dead letter; the PR description ("IN_PROGRESS completes normally") is wrong; no test covers this path.
- *Fix:* either leave IN_PROGRESS attempts untouched (let `finishAttempt` complete and then cancel/terminalize), or cancel the delivery atomically with the attempt and make `finishAttempt` treat ABORTED as a fenced no-op; add `givenEndpointDeletion_whenDeliveryIsInProgress_then…`.

**H-09 — Fleet-wide due ordering plus in-memory rate-limit skipping lets one tenant's backlog starve others** · [AGENT-VERIFIED, pending final vote] · main
- *Files:* delivery/repository/DeliveryStore.java:68-92 (`ORDER BY next_attempt_at, created_at, id LIMIT ?`, no tenant interleaving); delivery/application/DeliveryDispatcher.java:46-57 (skips rate-limited rows but the batch is already consumed by one tenant).
- *Scenario:* tenant A recovers from a 30-minute outage with 50k RETRY_SCHEDULED rows older than any new work; every poll returns 16 of A's rows, of which ≤5/s pass the endpoint rate limit; tenant B's fresh deliveries are never in the batch. Dominated today by H-03 but will remain once a worker pool exists.
- *Fix:* per-tenant (or per-endpoint) round-robin claiming (e.g., `DISTINCT ON (project_id)` candidates or a two-level query), DB-backed admission.

**H-10 — Transient DNS resolver failures are classified permanent (`DNS_FAILURE`) and dead-letter deliveries after one attempt** · [AGENT-VERIFIED, pending final vote] · main
- *Files:* delivery/transport/TransportException.java:79-90 (only timeout/interrupt/rejection causes are retryable); security/ssrf/SystemDnsResolver.java:38-58; SsrfSafeWebhookTransport.java:196, 209-213.
- *Evidence:* the JDK surfaces SERVFAIL/EAI_AGAIN as a plain `UnknownHostException` indistinguishable from NXDOMAIN; a 5-minute recursive-resolver incident therefore permanently dead-letters every delivery attempted in the window, with no DLQ API (main) to recover them.
- *Fix:* treat resolution failure as retryable with a bounded number of attempts (or distinguish NXDOMAIN via a resolver that exposes RCODEs), and/or apply a shorter dedicated retry budget.

**H-11 — The delivery engine has zero executed coverage: no test boots the dispatcher, and every transport test mocks the HTTP client** · Confirmed [CODE] · main and PR19 (test-quality)
- *Files:* delivery/transport/DnsPinningIntegrationTest.java:39, 54-64 (mock `CloseableHttpClient`; asserts only `HttpHost.getHostName()=="8.8.8.8"`); SsrfSafeWebhookTransportTest.java:39; no `hookrelay.delivery.dispatcher.enabled=true` in any test, compose or CI file (grep); DeliveryWorkerIntegrationTest mocks transport/signer/endpointService; `scripts/verify-compose.py` asserts only `status='PENDING'`.
- *Impact:* C-01, H-01, H-04 and H-05 are all invisible to CI; the Phase 3 Step 3/5 "verification" documents describe behaviour that was never executed. "DnsPinningIntegrationTest 3/3 passed" is false confidence about socket-level SSRF safety and TLS verification.
- *Fix:* a Testcontainers end-to-end test (Postgres + RabbitMQ + local TLS receiver) with fan-out and dispatcher enabled that asserts a 2xx delivery, the three signing headers, a verified HMAC, and the DEAD_LETTERED path for a 4xx; a mock-free transport test against a TLS server with a SAN certificate; a hostile-receiver test (slow-drip, redirect, oversized body).

**H-12 — Outbox publishing is capped at roughly 25 messages per second per instance, and the claim query sorts the entire due backlog for every single-row claim** · Confirmed [RUN] · main and PR19
- *Files:* outbox/OutboxPublisher.java:64-80 (fixedDelay 1000 ms, batch 25, one claim and one synchronous confirm per message), 92-93; outbox/OutboxStore.java:11-30 (`ORDER BY created_at LIMIT 1 FOR UPDATE SKIP LOCKED` across two OR-ed status branches); V1__initial_schema.sql:85-86 (`idx_outbox_claimable (status, available_at, created_at)`).
- *Evidence:* **Reproduced:** `EXPLAIN (ANALYZE, BUFFERS)` of the exact claim statement on PostgreSQL 18.7 (V1 schema) with 300,000 due PENDING rows, roughly a one-hour backlog at 83 events/s: `Seq Scan … rows=300000` → `Sort … Sort Method: external merge Disk: 11768kB` → `LockRows` → `Limit`, 43 ms per single-row claim. With 2,000 due rows the plan still carries a Sort node above an index scan of the whole non-published set. Arithmetic from the loop: at most 25 claims per (1 s delay + work), i.e. under 25 messages/s per instance irrespective of broker capacity.
- *Scenario:* steady ingest of 50 events/s on one instance: the outbox backlog grows by at least 25 rows/s indefinitely, so the time between `202 Accepted` and publication grows without bound. After a three-hour broker outage the backlog cannot drain while new events arrive, and each claim gets slower as the backlog grows (O(backlog) per message). No backlog metric exists to reveal this (M-01).
- *Impact:* the documented 202 contract (durable publish intent) holds, but end-to-end delivery latency is unbounded above a very low ingest rate; adding instances multiplies the sort cost rather than the throughput.
- *Fix:* claim a batch (`LIMIT :n … FOR UPDATE SKIP LOCKED` returning N rows) and publish with asynchronous correlated confirms, marking published in one batched UPDATE; loop while work remains instead of a fixed 1 s delay; make the index match the query (`(created_at) WHERE status = 'PENDING'` plus `(locked_until) WHERE status = 'IN_FLIGHT'`, or order by `available_at`); expose backlog depth and age gauges.
- *Regression test:* `givenTenThousandPendingOutboxRows_whenPublishingForTenSeconds_thenAtLeastNinetyPercentPublished` (Testcontainers RabbitMQ); `givenLargeBacklog_whenExplainClaimNext_thenPlanHasNoSortNode`.

### MEDIUM

**M-01 — Observability is effectively absent.** One counter (`hookrelay.fanout.messages`, FanoutConsumer.java:143) is the only metric; `/actuator/prometheus` is not exposed (by ADR-011) and no private scrape path exists; no outbox backlog/age, delivery outcome, retry, DLQ size/age, lease-expiry, worker-saturation or rate-limit metrics; 16 log statements in total, none in worker/retry/transport/ingestion; no MDC/correlation IDs. HOOKRELAY_OVERVIEW §18 lists exactly what is missing. *(build-supplychain-ops #3; orchestrator HR-13)*

**M-02 — Health semantics unconfigured.** Aggregate `/actuator/health` includes the RabbitMQ indicator, so a broker outage marks the API DOWN ([RUN]: 503 observed while the API answered requests), while the readiness group ignores the database. A load balancer following the README URL would remove instances during the exact outage the outbox is designed to absorb. *(build #4)*

**M-03 — Signing-key problems are not fail-closed and loop silently.** A missing `SIGNING_ENCRYPTION_KEY` yields a healthy process that returns 503 on endpoint operations; an undecryptable secret (key rotated without `decryption-keys.<v>`) makes every claimed delivery throw in preflight, hold its 60 s lease, be recovered as `LEASE_EXPIRED` with no attempt row and no escalating backoff, and dead-letter after 24 h with an unrelated reason. (AesGcmSigningSecretService.java:57; DeliveryWorker.java:70-97; DeliveryStore.java:319-348.) *(build #5, crypto #2, dispatcher #2, retry #14)*

**M-04 — Retry/transport/policy configuration is validated but ignored.** `retryBaseSeconds`, `retryMaxSeconds`, `cycleDeadline` (DeliveryDispatcherProperties.java:17-19) and `totalTimeout` are never read; `RetrySchedulerConfiguration.java:12` hard-codes `10/3600/24h`; `EventFanoutService.java:93` hard-codes `v1/8/24h`; PR19 `DeliveryStore.replay` hard-codes 24 h. Operators tuning these keys get no effect and no warning. *(HR-09; consumer #6; retry #9; build #6; dispatcher #9)*

**M-05 — The effective retry window is 11–21 minutes, not 24 hours.** Seven retries with delays 10·2^k capped at 3600 s sum to ≤1,270 s; the 24 h cycle deadline is never reached under the default policy. A 30-minute customer outage dead-letters everything, and on main there is no API to see or replay it. (RetryScheduler.java:66-75; EventFanoutService.java:93.) *(retry #6)*

**M-06 — Dead-letter reasons are not recorded for HTTP-status failures.** The real transport sets `errorCode=null` for every HTTP response (SsrfSafeWebhookTransport.java:303-305), so `delivery_attempts.error_code` and `deliveries.last_error_code` are NULL for 4xx and for retry exhaustion; tests pass only because they hand-craft `HTTP_4XX`. Operators cannot distinguish "customer returned 404", "retries exhausted" and "deadline exceeded" from the delivery row. *(retry #7; dispatcher #3)*

**M-07 — Attempt duration is ~0 for every HTTP response.** `sentAt` is taken after the body is read (SsrfSafeWebhookTransport.java:268) and `durationMs = now − sentAt` (:303). Latency alerting and customer-facing attempt views built on this column are wrong. *(retry #8; ssrf #5)*

**M-08 — Backoff after replay uses the lifetime attempt number.** `DeliveryWorker.java:114/116` passes `attempt.attemptNumber()` (= `attempt_count+1`, DeliveryStore.java:240) while `recoverExpired` uses `cycleAttemptCount+1` (:338). In PR19's cycle 1 the first retry waits 1,280–2,560 s and later ones 1,800–3,600 s instead of 5–10 s; the two code paths disagree. *(HR-08; retry #5; dispatcher #12; replay #4)*

**M-09 — Frozen `destination_url` makes URL correction and replay ineffective.** PATCH `url` does not retarget queued deliveries (FanoutStore.java:157-165 snapshot; DeliveryWorker.java:103); PR19 replay re-sends to the stored URL, so the most common dead-letter cause (wrong URL → DNS/TLS/4xx permanent) cannot be recovered by replay. Deliberate per V8 comment, but undocumented in the API and customer-surprising. *(HR-06; endpoint #2)*

**M-10 — Disabled endpoints silently lose queued work at the horizon; on main, deleted endpoints leave deliveries to rot.** `listDue` excludes disabled/deleted endpoints (DeliveryStore.java:79-84) but `expireHorizon` still dead-letters them at `cycle_deadline` (:372-383) with `RETRY_HORIZON_EXPIRED`, the same code used for genuine exhaustion; main's `deleteEndpoint` cancels nothing. *(HR-10; endpoint #1)*

**M-11 — Fleet-wide polling queries cannot use the project-leading V11 indexes; nothing indexes `cycle_deadline`.** `listDue`/`listExpiredLeases`/`listExpiredDeliveries` (DeliveryStore.java:68-132) have no project predicate while V11 indexes lead with `project_id`; each 250 ms / 5 s poll scans the whole non-terminal set and top-N sorts — worst exactly during destination outages. Needs `EXPLAIN` on a loaded dataset. *(retry #10; dispatcher #8; db #4)*

**M-12 — Per-project control-row lock on every delivery mutation.** `lock()` takes `project_dispatch_controls FOR UPDATE` for claim/start/finish/recover/expire/cancel/replay (DeliveryStore.java:429-435), serializing all delivery transactions of a tenant across instances although admission is in-memory. About 35 statements per attempt across three transactions. Throughput ceiling and the root of H-07's lock-ordering hazard. *(HR-03; dispatcher/db/performance assessments)*

**M-13 — Two unconditional hot-row writes per authenticated request.** `UPDATE api_keys SET last_used_at` (ApiKeyAuthService.java:79-87) and the rate-limit UPSERT (ProjectRateLimiter.java:21-47) serialize all requests of a key/project on single rows and couple authentication to database writability; unauthenticated requests still cost an indexed SELECT with no cache or IP limit (ADR-011 defers that to the edge). *(HR-12; auth #2; db #7)*

**M-14 — Payload stored three times; PUBLISHED outbox rows and all history grow without bound.** Outbox rows carry the full payload the consumer never uses (EventIngestionService.java:83-94; EventFanoutService.java:60-87 re-reads from `events`); no DELETE exists anywhere; the documented 30-day/7-day retention is unimplemented. *(outbox #1; db assessment)*

**M-15 — Unbounded classic queue and DLQ; the default deployment publishes but never consumes.** No `x-queue-type`, TTL, max-length or overflow policy (RabbitMqConfiguration.java:26-41); fan-out is off by default, so events accumulate in the broker until a memory/disk alarm blocks the publishing connection and the outbox stalls. *(consumer #2)*

**M-16 — Fan-out recovery is container-wide and uncapped.** Any transient-classified failure (including a 2 s lock wait on a duplicate publish) stops the whole listener container for all tenants and restarts after 1–60 s; a persistently failing message degrades throughput indefinitely (FanoutConsumer.java:95-99, 146-181). *(consumer #3)*

**M-17 — Frozen-body re-serialization can quarantine valid events.** `payload::text` from jsonb expands numerics (e.g., `1e300` → 301 digits) and the body cap has only 8 KiB headroom over the ingestion cap; the resulting `IllegalArgumentException("Invalid fan-out body")` is non-retryable → broker DLQ, no customer-visible trace. *(consumer #0, LIKELY)*

**M-18 — Permanently rejected notifications leave no durable or observable trace.** HISTORICAL_EVENT (events ingested before `accept-events-from`), >1000 recipients, malformed envelopes → `basicReject` to the broker DLQ with only a counter that is not exposed; `findPublishedWithoutSnapshot` has no caller. *(consumer #1)*

**M-19 — Floating-point values in `data` are re-serialized through double nodes.** Canonicalization deep-copies `JsonNode`s; numbers beyond double precision change representation in the stored and delivered payload. *(outbox #2, verifier CONFIRMED)*

**M-20 — AES-GCM without associated data.** Ciphertext/nonce tuples can be transplanted between endpoint rows by a database-write attacker, enabling signature forgery without the master key (AesGcmSigningSecretService.java:104-106). Prerequisite is DB write access; still, AAD binding to `(project_id, endpoint_id)` is free. *(crypto #3)*

**M-21 — No re-encryption path for master-key rotation.** Retiring a key requires rotating every endpoint secret with every customer; the keyring binding (`hookrelay.signing.decryption-keys.<v>`) is undocumented for deployment and untested through Spring binding. *(crypto #4)*

**M-22 — PR #19 replay `Idempotency-Key` handling returns 500 on documented 400/409 paths.** The header is unvalidated (format enforced only by the DB CHECK `replay_key ~ '^[A-Za-z0-9._:-]{1,128}$'`, V9:32); uniqueness is **project-wide** (`uq_delivery_cycle_replay (project_id, replay_key)`, V9:36-37) although the API implies per-delivery; the `DataIntegrityViolationException` handler issues SQL inside the aborted PostgreSQL transaction (DeliveryReplayService.java:128-145) and then rethrows → 500. The architecture reference (PHASE_3_WEBHOOK_DELIVERY_ENGINE.md:1499) also specifies a separate replay quota of 10/min/project; none exists, so a script can replay at the generic 1000 req/min limit against a recovering receiver. *(HR-07; api #0 rated HIGH; replay #2; auth #1; db #2; test #4; docs #13)*

**M-23 — PR #19 concurrent same-key replays write duplicate audit rows**, because the fingerprint check and audit insert in the service run on state read before the store's lock (DeliveryReplayService.java:94-115, 153-167); the concurrency test asserts only `>= 1` (see M-27). *(replay #3; api #1; db #3; test #3)*

**M-24 — PR #19 deletion performs an unbounded synchronous bulk cancellation inside the request transaction while holding the project-wide dispatch lock** (three multi-row UPDATEs over all of the endpoint's deliveries), stalling every worker transaction of that tenant and risking the 10 s worker transaction timeout. *(replay #5)*

**M-25 — withdrawn.** The dimension auditor's claim that in-flight deliveries are interrupted and re-sent on every deploy was refuted in verification: Spring Framework 7's `ThreadPoolTaskScheduler` is a `SmartLifecycle` that stops accepting runs on `ContextClosedEvent` and defers its stop callback until executing tasks finish, bounded by `spring.lifecycle.timeout-per-shutdown-phase: 20s`, which applies to all phases, not only the web server. The residual exposure is recorded as L-25. Retained here so the correction is traceable.

**M-26 — Unbounded growth vectors.** No cap on subscriptions per endpoint or distinct event types; soft-deleted endpoint/subscription rows (carrying ciphertext) are never purged; create/delete loops at the 1000 cap grow tables indefinitely. *(endpoint #3)*

**M-27 — Test-suite false confidence beyond H-11.** No HMAC known-answer vector (a canonical-string regression passes all 14 signer tests); worker-level fencing outcomes (`startAttempt` empty → null, `finishAttempt` false → null) untested; `DispatchControlServiceTest` rate-limit test asserts no rejection; RabbitMQ nack/return/confirm-timeout/lease-lost paths untested; PR19 integration tests construct `EndpointService` by hand so `@Transactional` never applies, and `givenConcurrentReplayWithSameKey_thenOnlyOneSucceeds` cannot fail (`>= 1` assertions; swallowed exceptions; cycle 0 pre-exists). 64% of main-branch tests ignore the mandated `givenX_whenY_thenZ` naming. *(test-quality #3,#5-#9; crypto #5; retry #11; dispatcher #7; HR-25)*

**M-28 — Documentation contradicts the implementation in operationally relevant ways.** README still says Steps 1–2 only, "no dispatcher or outbound HTTP yet", lists `/actuator/metrics` (404), omits the `delivery/` package and the dispatcher flags; PHASE_3_DELIVERY_ENGINE.md claims `FOR UPDATE SKIP LOCKED` claims and "16 concurrent claims" (claims use blocking `FOR UPDATE`, processing is sequential), "diagnostic capture is opt-in" (a CHECK forbids it); PR19 docs assert a lock order and IN_PROGRESS behaviour that the code contradicts and list the controller under a wrong path; STEP_3/STEP_5 verification docs assert TLS verification works. The verification records themselves are unreliable: PHASE_3_STEP_2_VERIFICATION.md:111 is the unfilled template token `VERIFICATION_RESULTS` (plus a developer workstation path) although README:38 and ADR-013 name it as the fan-out rollout gate; no Step 6 verification record exists while PHASE_3_WEBHOOK_DELIVERY_ENGINE.md says both "Steps 6–10 remain implementation work" (:10) and "Status: COMPLETE … verified" (:536); PHASE_3_DELIVERY_ENGINE.md:185-186 advertises "HTTP 500→200 … integration tests" for a test whose transport is a Mockito mock; the Step 3 and Step 4 reports, written in one commit after both merges, both report "234 tests" although Step 4 added 14; several sections carry `coderabbit-ai-generated` markers. *(HR-15; docs #7, #8, #9, #10, #13; many agents)*

**M-29 — Product gap that blocks the primary use case.** No delivery/attempt/DLQ read API exists on main; PR #19's replay needs a `deliveryId` that a tenant can only learn from the `webhook-id` header of a request that *reached* them — exactly the deliveries that did not fail; the receiver-side contract (headers, canonical string, body envelope, timestamp tolerance) is absent from OpenAPI/README. "Expose failure history and permit recovery" is not achievable through the public API today. *(api #10,#11; HR-21)*

**M-30 — Dispatch admission is per-JVM memory while the Step 5 report and the architecture reference describe database-backed, tenant-predicated fleet limits; the V9 control rows are never updated yet still lock every mutation.** DispatchControlService.java:14-25 (ConcurrentHashMap counters described as "approximate and eventually consistent across application instances"); V9:39 "Reserved for future fleet-wide dispatch admission"; DeliveryStore.java:429-447 only `INSERT … ON CONFLICT DO NOTHING` and `SELECT … FOR UPDATE` on those rows; PHASE_3_STEP_5_VERIFICATION.md:32 claims "project-scoped and endpoint-scoped with explicit tenant predicates"; PHASE_3_WEBHOOK_DELIVERY_ENGINE.md:1286-1290 requires DB-backed limits. With three instances the documented 1-per-endpoint concurrency becomes 3 and 5 starts/s becomes 15; all counters reset on restart. Either implement the documented design on the existing rows or document per-instance limits as an accepted limitation. *(docs #2)*

**M-31 — Lease recovery and horizon expiry are throttled by the outbound-HTTP admission limiter although they make no network call.** DeliveryDispatcher.java:85-114 and 116-149 call `dispatchControl.tryAcquire(…, ratePerEndpointPerSecond)` before `recoverExpired`/`expireHorizon`, with 16 rows per 5 s tick and 5 starts/s per endpoint (DispatchControlService.java:95-104). 100,000 deliveries for one disabled endpoint that reach their 24 h deadline together drain at about one per second (≈28 h), remaining non-terminal past their deadline while occupying the single scheduler thread; crash recovery is slowed the same way. Fix: drop admission from housekeeping and expire/recover in set-based batches under the lock order; index `cycle_deadline`. *(code-quality #10)*

**M-32 — A 15-connection pool sits behind 200 Tomcat threads plus the outbox, consumer and dispatcher threads; exhaustion surfaces as 5 s waits and unmapped 500s.** application.yml:9-11 (`maximum-pool-size: 15`, `connection-timeout: 5000`), no `server.tomcat.threads.max` or virtual-thread setting; `ApiExceptionHandler` maps no `DataAccessException`, so `SQLTransientConnectionException` becomes a generic 500 without `Retry-After`, and background pipelines compete for the same pool during bursts. *(performance #10, LIKELY)*

### LOW

- **L-01** `RESERVED_HEADERS` check is dead code (mixed-case set vs lower-cased names, SsrfSafeWebhookTransport.java:152-171, 234-236); the allowlist still protects. *(crypto #7; ssrf #4)*
- **L-02** HMAC `keyCache` is unbounded and keyed by plaintext secrets held in heap for the process lifetime (HmacSha256WebhookSigner.java:30, 53). *(HR-16; crypto #6)*
- **L-03** `ApiExceptionHandler` maps every `IllegalArgumentException` to 400 echoing `getMessage()` (ApiExceptionHandler.java:78-82) — safe today, latent leak path. *(HR-17)*
- **L-04** Oversized `data` returns 400 while OpenAPI/README document 413; five operations emit undocumented 400s; `OpenApiContractTest` cannot detect status-code drift. *(outbox #3; api #4,#5)*
- **L-05** NUL byte inside a JSON object key bypasses `requireNoNullBytes` and surfaces as a PostgreSQL jsonb 500. *(outbox #4; api #6)*
- **L-06** 401 responses omit `WWW-Authenticate` and `Cache-Control: no-store`; unhandled exceptions produce Boot's JSON error body rather than `application/problem+json`. *(auth #3,#4)*
- **L-07** Publisher failure diagnostics collapse nack/return/lease-lost into `publisher_IllegalStateException` with the cause unlogged. *(outbox #5)*
- **L-08** AMQP envelope has no schema version; the consumer dead-letters any shape deviation (rolling-deploy hazard). *(outbox #7)*
- **L-09** Oversized integer `Retry-After` makes `Instant.plusSeconds` throw and the response is misclassified as `TRANSPORT_FAILURE` with status 0. *(retry #12)*
- **L-10** Mixed JVM/DB clocks: a JVM clock behind PostgreSQL by >5 s makes `finishAttempt` throw "Retry time must not be in the past" for every retryable result (DeliveryStore.java:390-391). *(retry #13; dispatcher #13)*
- **L-11** `DispatchControlService` is not thread-safe (check-then-act; null-unboxing in `release`) — latent until the scheduler is given more threads. *(dispatcher #11)*
- **L-12** Verification metadata is trust-on-first-use (sha256 only, `verify-signatures=false`); `dependencyCheckAnalyze` cannot run without `NVD_API_KEY` ([RUN] "Invalid API Key, length of 0"), so forks/local builds cannot execute the SCA gate. *(HR-18/19; build #7)*
- **L-13** V12 abandons V10's composite tenant-FK discipline (single-column actor FK, no delivery FK); replay deadline ignores the 30-day retention cap. *(db #8,#9)*
- **L-14** V6/V10/V11 run blocking constraint/index builds on populated non-delivery tables (e.g., `UNIQUE(project_id,id)` on `events`); the empty-table guard covers only delivery tables. *(db #6)*
- **L-15** Duplicate bean registrations (`@Repository/@Service/@Component` + `@Bean` in `DeliveryDispatcherConfiguration`) rely on Spring 6.1 silent-override semantics ([RUN] does not abort startup). Redundant `SET CONSTRAINTS ALL DEFERRED` in PR19. `objectMapper` injected but unused in `EndpointService`; several unused repository methods and `TransportResult` factories. *(HR-20; endpoint/db assessments)*
- **L-16** Inline fully-qualified class names (DeliveryWorker.java:90; PR19 controller/service) contrary to AGENTS.md §3.4; `JsonNode.isTextual()` deprecated in Jackson 3.
- **L-17** URL length contract mismatch: bean validation/OpenAPI allow 2048 chars but canonicalization rejects >2000 UTF-8 bytes via a different error path; the 1000 endpoint cap and the 1000 fan-out cap are independent literals. *(endpoint #4,#5)*
- **L-18** Every attempt resolves DNS twice (validator, then transport) through one 4-thread executor shared with the registration API. *(ssrf #6)*
- **L-19** Process hygiene: intermediate commits `aa3947e`/`30873a7` (inside PR #16's history) logged the raw `X-Api-Key` at WARN on failed auth and masked DB errors as 401; both were reverted before merge. If those builds ever ran in a shared environment, keys used there should be rotated. *(auth assessment)*
- **L-20** PR #19 `ReplayResponse.replayed` is always `true` and `replayedAt` is the response time, so idempotent repeats are indistinguishable from fresh replays. *(replay #8; api #9)*
- **L-21** PR #19 fan-out/deletion race: a fan-out CTE that started before the delete commits can insert a PENDING delivery for a now-deleted endpoint that is never CANCELLED (rots to the horizon). *(consumer #4)*

- **L-22** `httpclient5` 5.6.5 is a pinned non-BOM runtime dependency (build.gradle.kts:68-73) with no admission record in docs/dependency-review.md as AGENTS.md §4.1 requires, while PHASE_3_STEP_3_VERIFICATION.md:77 says it is "managed by the Spring Boot BOM"; docs/stack-versions.md and AGENTS.md §2 list CycloneDX 3.5.1 (catalog: 3.6.1) and Testcontainers 1.20.6 (now Boot-managed 2.0.5) and omit Lombok and the amqp-client override. *(docs #11)*
- **L-23** PR #19 `DeliveryStore.replay` and `cancelQueuedDeliveriesForEndpoint` run multi-statement `FOR UPDATE` sequences without `transactions.execute` or an active-transaction assertion, unlike every other mutation in the class; atomic today only because both callers happen to be transactional. *(code-quality #14)*
- **L-25** A `pollAndDispatch` batch (up to 16 sequential sends, no total deadline, no stop flag) can outlast the 20 s shutdown phase; only then does `shutdownNow` interrupt the in-flight attempt, which consumes an attempt as retryable `DNS_INTERRUPTED` or ends in a lease-expiry re-send. Hardening item: check a stop flag between claims and bound the batch by the remaining phase time. *(dispatcher #6 after verification)*
- **L-26** Eleven Netty 4.2.19 jars sit on the production runtime classpath although nothing in HookRelay uses Netty: [RUN] `dependencyInsight` shows they arrive through the explicit `com.rabbitmq:amqp-client:5.34.0` override (the Boot BOM would select 5.30.0). Unused attack surface that the SCA gate must now track; either exclude it after confirming the client never loads it, or record the reason in dependency-review.md. *(build #unknown resolved in this audit)*
- **L-24** OpenAPI examples show `whsec_live_…` secrets that the service never produces (`whsec_` + 43 base64url chars); `url.maxLength: 2048` versus the 2,000-byte canonical cap (see L-17). *(docs #12)*


---

## E. Distributed-system failure analysis

| Failure | Handling today | Verdict |
|---|---|---|
| Crash before outbox publish | Row stays PENDING/IN_FLIGHT; lease (30 s) expires; any instance re-claims via `SKIP LOCKED` | Correct (at-least-once) |
| Crash after broker accept, before `markPublished` | Duplicate publish; consumer dedupes via event-row lock + `event_fanouts` PK | Correct, documented (ADR-003) |
| Confirm timeout / nack / unroutable return | Treated as failure → `releaseForRetry` with backoff ≤60 s; unbounded attempts; no metric; cause not logged | Safe but blind (L-07, M-01) |
| Broker outage (hours) | Outbox backlog grows; drain ceiling <25 msg/s per instance with O(backlog) claim cost (H-12); each poll burns up to 125 s on the single thread → dispatch starves (H-03); no backlog metric | Degraded, invisible, may never catch up |
| Duplicate RabbitMQ delivery | `event_fanouts` PK + `deliveries UNIQUE(event_id, endpoint_id)` → DUPLICATE, ack | Correct, tested |
| Consumer crash mid-fan-out | Single transaction; marker inserted last; redelivery re-runs idempotently | Correct, tested |
| Crash between commit and ack | Redelivery → DUPLICATE | Correct, tested |
| DB outage during fan-out | Transient → container pause/restart with backoff; all tenants paused | Safe, coarse (M-16) |
| Malformed/foreign message | reject-no-requeue → broker DLQ; counter only | Safe, invisible (M-18) |
| >1000 recipients / body overflow | Non-retryable → broker DLQ; event silently undelivered | Gap (M-17/M-18) |
| Worker crash before HTTP | Lease expiry → UNKNOWN → reschedule; claim consumes no attempt | Correct, tested at store level |
| Worker crash after HTTP, before persist | Lease expiry → UNKNOWN → duplicate send | Documented at-least-once |
| Lease expiry during slow request | Real outcome rejected by `owns()`; duplicate send; with no total deadline this is routine, not rare (H-04) | Defect in practice |
| Stale worker completion | Fenced by `lease_token` + `outcome='STARTED'` + status predicates | Correct, tested |
| Concurrent claims of one delivery | Serialized by per-project/endpoint/delivery `FOR UPDATE`; loser sees IN_PROGRESS | Correct but serializing (M-12) |
| Multi-instance fairness | Fleet-wide `ORDER BY next_attempt_at` → tenant starvation (H-09) | Defect |
| Retry exhaustion | Exactly `max_attempts` attempts; DEAD_LETTERED; reason NULL for HTTP failures (M-06) | Correct count, poor diagnostics |
| Horizon expiry | `expireHorizon` dead-letters queued work, including disabled endpoints (M-10) | Works; semantics questionable |
| Restart during backoff | `next_attempt_at` persisted; re-claimed when due | Correct, tested |
| Replay (PR19) concurrency | Same key: one cycle, duplicate audit rows (M-23); different keys: second gets 409 | Mostly correct; audit bug |
| Endpoint delete vs in-flight delivery (PR19) | Deadlock (H-07); result loss (H-08) | Defect |
| Endpoint delete vs fan-out (PR19) | Race leaves un-cancelled PENDING delivery (L-21) | Minor gap |
| Clock skew JVM vs DB | `finishAttempt` throws if JVM lags >5 s (L-10) | Latent defect |
| Signing key missing/undecryptable | Preflight exception → lease churn for 24 h (M-03) | Defect |

---

## F. Security analysis

**Confirmed vulnerabilities (code defects):** H-02 (admission bypass: unauthenticated resource exhaustion and rate-limit evasion), M-20 (no AAD; requires DB write access), L-03 (latent message echo). No cross-tenant data access path was found: every tenant-owned statement carries a project predicate and the schema enforces composite tenant FKs (auth-tenant auditor reviewed every SQL statement; HttpSecurityIntegrationTest exercises every endpoint operation cross-tenant).

**Security-relevant functional defects:** C-01 fails *closed* (no insecure connection is made), so it is a reliability disaster rather than an SSRF hole; H-06 undermines receivers' ability to verify signatures, which is a security regression at the customer.

**SSRF:** registration-time and connection-time policies are strong and consistent (same `validateAddress`); pinning uses the validated IP with SNI/verification against the original host; redirects are disabled; response bodies bounded. Gaps: no runtime test proves the socket-level behaviour (H-11); network-layer egress controls (deny RFC1918/link-local/metadata from worker subnets) are a required deployment control not described anywhere; the DNS executor is shared with the registration API (L-18).

**Authentication:** SHA-256 of a ≥96-bit machine-generated key compared in constant time, revocation re-checked per request — fine for machine keys; no key-management API exists (keys are provisioned by SQL); no IP/unauthenticated limits (ADR-011 defers to the edge, but H-02 means even authenticated limits are bypassable today); 401 lacks `WWW-Authenticate` (L-06).

**Cryptography:** sound primitives (see B.2); gaps M-20, M-21, H-06; KMS/envelope encryption remains a deployment requirement per the project's own ADR-010.

**Secrets and logging:** no secret material in logs or exception messages on HEAD; secret-bearing records redact `toString`; `.env.example` is placeholder-only; compose binds to loopback with explicit local-only defaults. Note L-19 (history).

**Supply chain:** locked, checksum-verified, SHA-pinned, scanned; sha256-only TOFU (L-12). The `httpclient5` 5.6.5 override is fixed for the CVEs cited in the suppressions file (OSV: fixed in 5.6.3/5.6.4). Dependency-check could not be executed locally (no NVD key) — **not verified** in this audit; CI job green.

**Missing deployment controls (not code defects):** egress network policy, KMS, edge rate limiting/WAF, TLS termination, private management listener for metrics, secret manager, backups.

---

## G. Test quality analysis

**Real confidence:** PostgreSQL store semantics (fencing, races, constraints, cross-tenant denial, migration refusal), fan-out/broker invariants (ack-after-commit on an independent connection, crash-before-ack, redelivery, lock-timeout pause, DLQ routing), ingestion idempotency race, endpoint CRUD/tenant isolation over real HTTP, retry arithmetic (deterministic jitter), SSRF address policy (23 + 12 + 3 tests), AES-GCM behaviour (tamper, wrong key, key version).

**False confidence:** everything from the dispatcher outward (H-11): the dispatcher is never booted; the transport never opens a socket; the signer is mocked in worker tests; `DnsPinningIntegrationTest` is a Mockito test; `DeliveryWorkerTest` status assertions are tautologies fed by stubbed `find()`; HMAC tests have no known-answer vector; PR19's concurrency test cannot fail; PR19 lifecycle tests bypass `@Transactional`; the compose smoke test ends at PENDING; Postman collections are linted but never executed.

**Most important missing tests:** (1) end-to-end delivery with dispatcher enabled against a real TLS receiver; (2) mock-free transport tests: SAN-matching cert → 2xx, mismatching cert → `TLS_FAILURE`, slow-drip → bounded by total deadline, redirect → not followed, oversized body → truncated, percent-encoded path preserved, Retry-After seconds/date/garbage; (3) filter-bypass regressions for `;param` and percent-encoding; (4) context-boot test with the dispatcher enabled; (5) two-session deadlock test for delete-vs-claim; (6) IN_PROGRESS deletion; (7) HMAC known-answer vector shared with docs; (8) RabbitMQ nack/return/confirm-timeout/broker-down for the publisher; (9) multi-tenant fairness and single-slow-tenant isolation under a worker pool; (10) migration from a populated V9 database; (11) an outbox drain-rate test with a 10k-row backlog and an EXPLAIN assertion on the claim plan.

Failure-injection coverage matrix (20 scenarios): see Appendix A.

---

## H. Production operations assessment

Today an operator has: Docker logs without identifiers (16 log statements in total), `/actuator/health` whose aggregate status goes DOWN when the broker is down (M-02), one unexposed counter, no backlog/age/DLQ/latency metrics, no alerts, no dashboards, no runbooks (broker outage, outbox backlog, stuck leases, retry storms, DLQ growth, secret rotation, incident response), no backup/restore or PITR procedure, no deployment manifests (compose is local-only), and no rollback procedure beyond Flyway's forward-only contract. The mitigating factor is that PostgreSQL is the source of truth and can be queried directly. **A solo founder could not operate this safely during an incident**; the first production incident would be diagnosed by SQL.

---

## I. Technical debt and maintainability

**Refactor before customers:** the dispatcher execution model (worker pool + per-loop schedulers + total deadline) and `DeliveryStore.lock()`'s control-row serialization (move admission to the DB or drop the locks and use `SKIP LOCKED` claims) — both change fencing semantics and must be re-proven by the store tests; the filter allowlist → default-deny; configuration drift (delete or wire the unused properties); signing-secret encoding decision; error-code population.

**Can wait:** payload triplication/retention jobs, keyset pagination, splitting `DeliveryStore` (541 + 200 lines), removing dead code (unused repository methods, `TransportResult` factories, `extractHost`, reserved-header set), FQCN cleanups, test naming compliance, V12 FK discipline.

**Code that will be painful to inherit:** the dispatcher/worker/store trio (control-row locks, three transactions per attempt, lifetime-vs-cycle attempt numbers, JVM-vs-DB clocks), and the Phase-3 verification documents, which a maintainer must now treat as unreliable.

---

## J. Prioritized remediation roadmap

### P0 — must fix before any external beta
1. **C-01** replace the hostname verifier; **H-05** raw path/query; **H-01** register the signer; delete duplicate bean definitions. *Acceptance:* a Testcontainers E2E test delivers a signed event to a local TLS receiver and a receiver-side verifier (using the documented algorithm) accepts it; a mismatching certificate dead-letters as `TLS_FAILURE`. *Blocks beta.*
2. **H-02** default-deny admission on the decoded path (or Spring Security) with bypass regression tests; keep body cap on all paths. *Blocks beta.*
3. **H-03/H-04** bounded worker pool + separate scheduler threads + enforced total deadline < lease; thread-safe `DispatchControlService`. *Acceptance:* slow-tenant isolation test; outbox publishes within 2 s while a 10 s endpoint is being delivered. *Blocks beta.*
4. **H-11** the E2E and mock-free transport tests above; a context-boot test with the dispatcher enabled; CI smoke runs with fan-out **and** dispatcher enabled and asserts a 2xx delivery. *Blocks beta.*
5. **H-06** decide and document the signing protocol (encoding, headers, canonical string, tolerance); known-answer vector; receiver verification snippet in README/OpenAPI. *Blocks beta* (customers will store secrets).
6. **PR #19:** fix H-07 lock order (add a deadlock test), H-08 IN_PROGRESS handling (add the test), M-22 key validation and per-delivery scoping (or document project-wide semantics) with 400/409 mapping, M-23 audit under lock, M-24 bounded cancellation. *Blocks merging PR #19.*
7. **M-03** fail fast when the signing key is absent and the dispatcher is enabled; classify preflight failures.

### P1 — must fix before paid production launch
8. **H-12** batch outbox claims and asynchronous confirms, an index that matches the claim query, backlog depth/age gauges. *Acceptance:* a 10,000-row backlog drains in under 60 s on one instance against Testcontainers RabbitMQ; `EXPLAIN` of the claim shows no Sort node.
9. **M-05/M-04/M-08** make the retry policy configurable, actually applied, cycle-relative, and honest in docs (today 11–21 min).
10. **M-06/M-07** populate error codes for HTTP failures and record true durations; **M-01** metrics (outbox backlog/age, publish confirm failures, delivery outcomes, retry rate, DLQ size/age, expired leases, worker saturation, rate-limit rejections) on a private listener; structured logs with event/delivery/attempt IDs; **M-02** health groups.
11. **H-09/M-11/M-12/M-30/M-31** fair claiming, indexes matching the fleet-wide queries (or make the queries tenant-partitioned), removal of the control-row serialization, a decision on fleet-wide admission (implement on the V9 rows or document per-instance limits), and set-based housekeeping without the HTTP rate limiter.
12. **H-10** retryable DNS failures with a bounded budget.
13. **M-29** Step 8 delivery/attempt/DLQ read APIs (the replay endpoint is unusable without them); publish the receiver contract.
14. **M-10/M-09** explicit semantics (and docs) for disabled endpoints and URL changes; consider re-snapshotting the URL on replay.
15. **M-14/M-15/M-26** retention jobs, thin outbox envelope or purge, queue policies (quorum/length/TTL), subscription caps.
16. **M-13/M-32** cache key lookups briefly and sample `last_used_at`; size the pool and Tomcat threads together and map connection exhaustion to 503 with `Retry-After`; edge rate limiting.
17. Operations: runbooks, backups/restore test, alerting on the new metrics, deployment manifests with egress policy and KMS.

### P2 — after launch
18. M-16 finer-grained fan-out recovery; M-17/M-18 durable rejection records; M-19 BigDecimal numbers; M-20 AAD; M-21 re-encryption job; L-25 in-batch stop flag; all LOWs; M-28 documentation overhaul with a docs lint for unresolved template tokens and a stack-version check; BDD naming.

**Recommended order:** 1 → 2 → 4 → 3 → 5 → 6 → 7 (P0), then 8–10 (outbox capacity, honest retry policy, observability) before any paid traffic, then 11–18.

---

## K. Final scoring

| Category | Weight | Score | Rationale |
|---|---:|---:|---|
| Architecture and design | 15% | 5 | Sound persistent core (outbox semantics, snapshot fan-out, schema invariants); execution layer is a single-threaded prototype with config drift, a serializing lock, a serial outbox loop and in-memory admission that contradicts the documented design |
| Distributed-systems correctness | 20% | 5 | Ingestion/outbox/fan-out correct and tested; dispatcher duplicates under slow endpoints (H-04), starvation (H-09), DNS classification (H-10), PR19 deadlock/result loss |
| Security and tenant isolation | 20% | 5 | Tenant predicates and SSRF policy excellent; admission bypass (H-02), broken signing interop (H-06), no AAD; verifier fails closed |
| Code quality and maintainability | 10% | 6 | Readable, consistent, well-commented; dead config, duplicate definitions, misleading names/docs, long store class |
| Database integrity and migration safety | 10% | 7 | Strong constraints and upgrade test; fleet-wide queries vs indexes, no retention, blocking builds on populated tables, V12 regression |
| Testing and verification quality | 10% | 4 | 282/308 real tests with genuine races, but the delivery engine has never been booted or sent a request; false-confidence tests |
| Observability and operational reliability | 10% | 2 | One metric, no scrape path, wrong health semantics, no runbooks/backups/alerts |
| API completeness and product readiness | 5% | 3 | Publisher-side API complete; no delivery/DLQ API; replay unusable; receiver contract undocumented |
| **Weighted total** | | **4.80** | 0.75 + 1.00 + 1.00 + 0.60 + 0.70 + 0.40 + 0.20 + 0.15 |

Per the brief's rule, the unresolved CRITICAL (C-01) and the security HIGH (H-02) independently preclude a production-ready verdict regardless of the weighted score.

**Confidence in this assessment: high for the backend source, migrations, build/CI and tests (all read in full by the orchestrator and by overlapping auditors; 170 agent findings adversarially verified by 323 independent refute/reproduce/severity passes: 303 CONFIRMED, 19 LIKELY, 1 REFUTED, the refuted item being M-25 above; the planned completeness-critic pass over all 16 dimension outputs did not complete: its first run failed on a network error and the re-run was stopped at the operator's request to limit token spend, so cross-dimension completeness relies on the orchestrator's own full read of the codebase and on the overlapping coverage of the 16 auditors); high for the five [RUN] reproductions; medium for performance claims (no load test exists and none was run); low for dependency-vulnerability status (SCA not executed locally).** Not reviewed at runtime: Postman collections, compose smoke test, Trivy/CodeQL output, PR #19 over HTTP.

---

## L. Principal Engineer's final opinion

1. **Well-engineered or sophisticated-looking?** Both, in different layers. The schema, outbox, fan-out and store are well-engineered by someone who understands invariants, fencing and tenant isolation. The dispatcher, transport wiring and the Phase-3 verification documents are sophisticated-looking: they describe a system that was never run.
2. **Reliability guarantees credible?** At-least-once from ingestion to a committed delivery row: yes. At-least-once *delivery*: not today (nothing is delivered), and after the two one-line fixes still "at-least-once with routine duplicates under slow endpoints" until a total deadline exists.
3. **Security guarantees credible?** Tenant isolation: yes. SSRF policy: yes on paper, unproven at the socket. Admission controls: no, until H-02 is fixed. Signing: not interoperable as documented.
4. **Architecture appropriate for a commercial webhook SaaS?** The modular monolith with PostgreSQL as truth and RabbitMQ as transport is appropriate. The in-process single-thread dispatcher is not; it must become a bounded, fair worker tier before any customer traffic.
5. **Unnecessarily complex?** In places: control-row locks without admission, `SET CONSTRAINTS` that does nothing, duplicated bean wiring, a 1,600-line planning document whose "verification" sections are not verification. Elsewhere it is appropriately simple.
6. **Fundamental design flaws requiring architectural change?** One: the execution/admission model (H-03/M-12/H-09). Everything else is fixable within the current architecture.
7. **What would concern me most inheriting this?** That the repository's own evidence (verification docs, "308 tests pass", CodeRabbit summaries) was produced by agents that never executed the paths they certified. I would re-verify every Phase-3 claim before trusting any of it, starting with the ones in this report.
8. **What would I refuse to ship?** The current `main` with the dispatcher enabled (it cannot start); any build in which the transport uses `HttpsURLConnection.getDefaultHostnameVerifier()`; any build in which `/v1;x/…` reaches a controller; PR #19 as written.
9. **Done exceptionally well?** The V10/V11 constraint set and composite tenant FKs; the fan-out CTE with its frozen snapshot and ack-after-commit proof; the outbox claim/confirm/fencing loop; the IPv6-allowlist SSRF policy with bounded DNS; the supply-chain and CI hygiene; the honesty of the at-least-once documentation.
10. **What should the founder do next?** Stop adding steps. Fix C-01/H-01/H-05, add the end-to-end delivery test, and make it the gate for every future change. Then fix H-02 and the dispatcher execution model. Only then continue to Step 8 (delivery/DLQ API), which is what makes the DLQ and replay features real for customers.

---

## Appendix A — Failure-injection coverage (20 scenarios)

| # | Scenario | Status | Evidence |
|---|---|---|---|
| 1 | Crash before outbox publication | Partially | OutboxIntegrationTest.expiredZeroSecondLeaseBecomesClaimableAgain (sequential, zero lease); no crash simulation |
| 2 | Crash after broker accept, before outbox ack | Partially | publisher window untested; downstream dedupe tested (FanoutIntegrationTest.publisherAndConcurrentConsumersMaterializeOnlyOneInitialDelivery) |
| 3 | Duplicate RabbitMQ delivery | Explicitly | zeroRecipientCommitRemainsFinalOnBrokerRedelivery; committedFanoutSurvivesChannelCrashBeforeAcknowledgement |
| 4 | Consumer crash during fan-out | Partially | failedMaterializationRollsBackDeliveriesCyclesAndMarker; crash between commit and ack covered |
| 5 | DB outage during fan-out | Partially | databaseLockFailurePausesAndRedeliversInsteadOfPoisoningMessage (lock failure only) |
| 6 | Worker crash before HTTP | Partially | expiredWorkerCannotStartOrCompleteAndRecoveryFencesItsToken; abandonedClaimBeforeStartConsumesNoAttempt (store level) |
| 7 | Worker crash after HTTP, before persistence | Partially | recovery marks UNKNOWN (store level); duplicate-send consequence untested |
| 8 | Lease expiry during slow request | Partially | store fencing tested; no slow-transport test; dispatcher blocking untested |
| 9 | HTTP 429 | Explicitly (worker, mocked transport) / Not tested (transport Retry-After parsing) | givenHttp429ThenHttp200_whenProcess_thenRetriesAndDelivers |
| 10 | HTTP 500 | Explicitly (mocked transport) | givenHttp500ThenHttp200…; DeliveryWorkerTest.givenHttp500… |
| 11 | Permanent HTTP 400 | Explicitly (mocked transport) | givenHttp400_whenProcess_thenDeadLettered |
| 12 | DNS rebinding | Partially | DnsPinningIntegrationTest asserts a pinned HttpHost with a mocked client; no socket-level test |
| 13 | TLS hostname mismatch | Partially (and the real path is broken, C-01) | synthetic SSLPeerUnverifiedException classification only |
| 14 | Signing-secret rotation | Explicitly (service level) | rotateSecretOldSecretNoLongerDecrypts; PR19 givenReplayAfterSigningSecretRotation (does not assert the secret used) |
| 15 | Endpoint deletion during active delivery | Partially | PR19 covers PENDING/RETRY_SCHEDULED only; IN_PROGRESS (defective) untested; main cancellationWinsOverLateCompletion… |
| 16 | Duplicate concurrent replay | Weak | PR19 test exists but cannot fail (`>= 1`, swallowed exceptions) |
| 17 | Retry horizon expiration | Explicitly | retryHorizonExceededDeadLettersWithoutAttempt; expiresDisabledPendingWorkWithoutInventingAttempts |
| 18 | Restart during retry backoff | Partially | retryableFailureReschedulesAndRestartRecoveryResumes (new store instance) |
| 19 | DB connection exhaustion | Not tested | — |
| 20 | RabbitMQ unavailability and recovery | Not tested | no broker-outage test for publisher or consumer |

## Appendix B — Verification record (this audit)

| Check | Command / method | Result |
|---|---|---|
| Formatting | `./gradlew --no-daemon spotlessCheck` | BUILD SUCCESSFUL |
| Build, unit + Testcontainers tests, SBOM (main) | `./gradlew --no-daemon clean check bootJar cyclonedxBom` | BUILD SUCCESSFUL (3m02s); 31 suites, 282 tests, 0 failures/errors/skipped; CycloneDX 1.6 SBOM (152 components) |
| PR #19 suite | `./gradlew --no-daemon clean check` in a detached worktree | BUILD SUCCESSFUL; 33 suites, 308 tests, 0 failures (matches PR claim) |
| SCA | `./gradlew dependencyCheckAnalyze` | Did not run: plugin rejects empty NVD API key → **not verified locally** (CI job green) |
| Image build | `docker build backend` | Failed inside the builder at Gradle download (PKIX, corporate proxy) → **not verified locally** (CI green) |
| Wrapper JAR checksum | official sha256 fetch | Blocked by corporate proxy → **not verified locally** (CI step passed) |
| Dispatcher-enabled startup | `java -jar … --hookrelay.delivery.dispatcher.enabled=true` + real PostgreSQL | APPLICATION FAILED TO START (missing `WebhookSigner` bean) — H-01 |
| Control startup | same without the flag | Started; HTTP probes executed |
| Filter bypass | curl `--path-as-is` against the running jar | `/v1;x/events`, `/%76%31/events` reach controllers unauthenticated; 600 KB body parsed — H-02 |
| TLS verifier | live TLS sessions + real transport to example.com / www.cloudflare.com | deny-all verifier; `SSLPeerUnverifiedException`; `TLS_FAILURE permanent` — C-01 |
| Percent-encoding | javac/java with bundled httpclient5-5.6.5 | path/query rewritten or unbuildable — H-05 |
| Deadlock (PR #19) | two psql sessions on postgres:18.7 with V1–V12 | `40P01 deadlock detected` — H-07 |
| Scheduler default | javap `TaskSchedulingProperties$Pool` (Boot 4.1.2) | `size = 1` — H-03 |
| Outbox claim plan | `EXPLAIN (ANALYZE, BUFFERS)` on postgres:18.7 with the V1 schema, 300k due rows | Seq Scan + external merge sort (11.7 MB temp) per single-row claim, 43 ms — H-12 |
| Slow-drip runtime | Docker-network experiment | Declined by operator; H-04 rests on code analysis |

Toolchain: Homebrew OpenJDK 25.0.2 (baseline doc: Temurin 25.0.5+8), Gradle 9.9.1 wrapper (distribution fetched out-of-band and verified against the pinned SHA-256), Docker Engine 29.9.2 (client 28.1.1), postgres:18.7 image for the deadlock and query-plan probes. No repository files were modified by the audit other than this report.

## Appendix D — Items that could not be verified (status: Unable to verify)

The dimension auditors listed what they could not establish; the orchestrator resolved the ones marked ✔ by direct experiment. The rest remain open and are not counted as findings.

| Item | Status |
|---|---|
| Context start with the dispatcher enabled (missing `WebhookSigner` bean vs. duplicate-definition failure) | ✔ resolved [RUN]: `UnsatisfiedDependencyException` for `WebhookSigner`; duplicate definitions do not fail on Spring 7 |
| Boot 4.1.2 default scheduler pool size | ✔ resolved [RUN]: 1 |
| Filter bypass at runtime | ✔ resolved [RUN] |
| PR #19 deadlock at runtime | ✔ resolved [RUN]: `40P01` |
| Query plan of the outbox claim under backlog | ✔ resolved [RUN]: seq scan + external sort |
| Query plans of `listDue`/`listExpiredLeases`/`listExpiredDeliveries` against the V11 indexes under backlog | Not measured; M-11 rests on index definitions versus predicates |
| Which dependency pulls Netty 4.2.19 onto the production runtime classpath | ✔ resolved [RUN]: `amqp-client` 5.34.0 override (L-26) |
| Spring AMQP guarantee that `CorrelationData.getReturned()` is populated before the confirm future completes (relied on by `OutboxPublisher` without a `ReturnsCallback`) | Documented Spring AMQP behaviour; no test in the repository exercises a returned message |
| HttpClient 5.6.5 `responseTimeout` acting as a per-read socket timeout and the absence of a TLS-handshake timeout | Taken from library semantics and bytecode inspection; the slow-drip runtime experiment was declined |
| Hikari saturation behaviour and the exact client-facing status under a 10× spike | Not executed (M-32 marked LIKELY) |
| Trivy image scan result against `eclipse-temurin:25.0.5_8-jre-noble` on the audited commit; CodeQL results; OWASP Dependency-Check output | Not run locally; CI green on the audited commits |
| Existence of the `NVD_API_KEY` secret and behaviour of the `dependencies` job on fork PRs | Not inspectable from the checkout |
| Branch protection / required reviews claimed in CONTRIBUTING.md | Not inspectable from the checkout |
| Whether the 1,283 verification-metadata entries were re-reviewed after the 1,104-entry review recorded on 2026-11-20 | No record found |
| Postman collections (53 + 24 requests) | Read, not executed; CI lints but does not run Newman |
| Whether the two reverted commits that logged raw API keys (L-19) ever ran in a shared environment | Git history only |
| IPv6-only or dual-stack destinations in the deployment network; JVM DNS cache TTL in the runtime image | Deployment-dependent, not described in the repository |
| JDK mapping of SERVFAIL/EAI_AGAIN to `UnknownHostException` (H-10) | Standard JDK semantics; not executed here |
| Jackson 3.1.7 defaults for floating-point node type and stream-read constraints (M-17, M-19) | From documentation; a round-trip test would settle both |
