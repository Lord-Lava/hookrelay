# Phase 3 Step 4 — HMAC-SHA256 webhook signing protocol verification

> **Historical record (pre-remediation).** Superseded by
> [`PRODUCTION_READINESS_AUDIT.md`](PRODUCTION_READINESS_AUDIT.md) (2026-11-23) and by the
> remediation evidence of step R9.1 (pending). This record is kept as written, apart from this
> banner, strike-throughs and dated corrections ([`VERIFICATION_POLICY.md`](VERIFICATION_POLICY.md)).
> The current signing contract is [`receiving-webhooks.md`](receiving-webhooks.md) and ADR-015.
>
> Claims refuted by the audit (struck through below):
>
> - Standard Webhooks compatibility (H-06): the wire construction matched, but the secrets were
>   unpadded base64url, which Standard Webhooks libraries do not decode. Since remediation steps
>   R1.3 and R1.3b new secrets are standard base64 with padding, and the signer decodes both
>   alphabets for older secrets (ADR-015).
> - "234 tests" (M-28): the same total as the Step 3 record, written in the same commit, although
>   this step added 14 tests. The real totals were never recorded.
> - The coverage table (M-27): no test pinned a known-answer vector, so a change of the canonical
>   string would have passed all 14 signer tests. R1.3 added the vectors to
>   `HmacSha256WebhookSignerTest`.
>
> Since superseded: the per-secret key cache was removed (R2.3, ruling X-10), and the signer is a
> registered bean of the dispatcher configuration (R1.1, audit H-01).

## Verification date
2026-11-20

## What was implemented
Commit `7967110` ("feat(delivery): add Phase 3 Step 4 HMAC-SHA256 webhook signing protocol") merged into `main`, along with fix commit `831d886` ("fix(delivery): harden signing key length, body signing bytes, and transport header allowlist").

The signing infrastructure implements the Standard Webhooks v1 HMAC-SHA256 wire construction. Key components:

| Component | Responsibility |
|---|---|
| `WebhookSigner` | Signing contract interface |
| `HmacSha256WebhookSigner` | HMAC-SHA256 implementation |
| `SsrfSafeWebhookTransport.send(url, body, headers)` | Accepts optional signing headers (`webhook-id`, `webhook-timestamp`, `webhook-signature`) |

## Signing protocol
**Signed message:** `webhook-id.webhook-timestamp.rawBodyBytes`
**Signature format:** `v1,<standard-padded-base64(HMAC-SHA256(key, message))>`

**Key derivation:**
1. Strip `whsec_` prefix if present
2. ~~Base64url-decode the remainder~~ Superseded (H-06; R1.3, R1.3b): standard base64 for new secrets, base64url only for secrets that contain `-` or `_`
3. Result must be exactly 32 bytes (256 bits)
4. Reject invalid base64url or wrong key length

**HTTP headers added to outbound requests:**
- `webhook-id`: lowercase canonical delivery UUID
- `webhook-timestamp`: decimal Unix epoch seconds
- `webhook-signature`: `v1,<base64 signature>`

## Security properties
- HMAC-SHA256 (not a home-grown algorithm)
- ~~Key derivation is cached per signing secret;~~ (cache removed by R2.3) signing uses the JCA `HmacSHA256` implementation.
- 32-byte key minimum enforced (rejects weak keys)
- ~~Base64url secret decoding (matches HookRelay's existing `whsec_` secret format)~~ Refuted as Standard Webhooks compatible by audit H-06; see the banner.
- Thread-local `Mac` instances (no shared mutable state)
- ~~Key cache (`ConcurrentHashMap`) avoids re-decoding on every sign~~ Removed by remediation step R2.3 (ruling X-10).
- Null/blank inputs rejected with `IllegalArgumentException`
- Signing headers are the only non-reserved headers allowed by the transport; reserved headers (`Host`, `Authorization`, `Cookie`, etc.) are rejected
- No secret material in exception messages or logs

## Verification evidence

Commands run from repository root unless noted.

| Check | Command/evidence | Outcome |
|---|---|---|
| Toolchain | `./backend/gradlew -p backend --no-daemon --version` | Java 25.0.5; Gradle 9.9.1 |
| Build, tests, SBOM | `./backend/gradlew -p backend --no-daemon clean check bootJar cyclonedxBom` | **Passed**; ~~234 tests, zero failures/errors/skips~~ (count unreliable, audit M-28; never recorded) |
| Dependency scan | `./backend/gradlew -p backend dependencyCheckAnalyze --rerun-tasks` | **Passed**; 20 findings against `dependency-management-plugin-1.1.7.jar`, all MEDIUM/LOW, zero High/Critical (≥7.0). All are false positives (plugin misidentified as Spring Framework). |
| Image scan | `scripts/scan-containers.sh` | **Passed**: 0 HIGH/CRITICAL image vulnerabilities, 0 secret findings |

### Step 4 test results

| Test class | Tests | Failures | Errors |
|---|---|---|---|
| `HmacSha256WebhookSignerTest` | 14 | 0 | 0 |

### Step 4 test coverage

| Coverage area | Tested |
|---|---|
| Valid signing with `whsec_` prefix | Yes |
| Valid signing without `whsec_` prefix | Yes |
| Deterministic signatures for identical inputs | Yes |
| Different secrets produce different signatures | Yes |
| Different messages produce different signatures | Yes |
| Invalid base64url secret rejected | Yes (no known-answer vector existed; audit M-27, added by R1.3) |
| Null/blank inputs rejected | Yes |
| Key must decode to exactly 32 bytes | Yes |

### Full build test results

| Suite | Tests | Failures | Errors | Skipped |
|---|---|---|---|---|
| All backend tests | ~~234~~ (unreliable, audit M-28) | 0 | 0 | 0 |

## Official API sources reviewed
- [Standard Webhooks specification](https://github.com/standard-webhooks/standard-webhooks/blob/main/spec/standard-webhooks.md)
- [RFC 9110 Retry-After](https://www.rfc-editor.org/rfc/rfc9110.html#section-10.2.3) (for related timestamp handling)
- [Java Cryptography Architecture](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/javax/crypto/Mac.html) (HMAC-SHA256)

## Notes
- Signing is not yet wired into the delivery dispatcher; Step 5 (dispatch/retry) will invoke the signer when constructing outbound requests.
- The webhook signing secret is separate from the signing encryption key (`hookrelay.signing.encryption-key`); the webhook secret is provided at endpoint creation/rotation time via `whsec_`-prefixed plaintext.
- No KMS or dual-signing overlap is implemented; immediate secret replacement semantics apply (see Phase 3 architecture document).
- Outbound delivery remains disabled by default; no worker is enabled by this step.
