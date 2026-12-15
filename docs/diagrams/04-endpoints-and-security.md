# 4. Endpoints, signing secrets and security boundaries

An endpoint is a customer's HTTPS destination with its own signing secret; subscriptions say which
event types it receives. Every endpoint, subscription and delivery query carries the authenticated
project as a SQL predicate, so another project's resource is a `404` like an unknown ID
([ADR-005](../architecture.md#adr-005-tenant-identity-comes-from-credentials)). Outbound requests
cross an SSRF boundary that is checked at registration, again at connection time, and a third
time by the host firewall. Shaded `rect` blocks are PostgreSQL transactions; see the
[legend](README.md#legend).

## 4.1 Endpoint registration and the signing secret

DNS validation of the URL runs before the transaction, so no database lock is held during a lookup
([ADR-008](../architecture.md#adr-008-registration-dns-policy-and-transaction-boundaries)). The
transaction serialises creations of one project on its `projects` row, enforces the cap of 1,000
nondeleted endpoints, chooses the endpoint ID first (the ciphertext is bound to it) and inserts the
canonical URL; the partial unique index `idx_endpoints_project_url_active` turns a duplicate into
`409`. The plaintext secret is returned once in the `201` response and never stored or shown again.

```mermaid
sequenceDiagram
    autonumber
    participant C as Customer application
    participant EC as EndpointController
    participant ES as EndpointService
    participant V as DefaultSsrfUrlValidator
    participant DNS as SystemDnsResolver
    participant SS as AesGcmSigningSecretService
    participant PG as PostgreSQL

    C->>EC: POST /v1/endpoints with url, optional description
    EC->>ES: createEndpoint(projectId, url, description)
    ES->>V: validate(url), no transaction open
    V->>V: https only, no user info or fragment, port 443 only, no zone ID, no IPv4-mapped IPv6 literal,<br/>no localhost, .localhost, .local, .internal or metadata.google.internal
    V->>DNS: resolve the host (an IP literal is checked without DNS), 2 s timeout, 4 threads
    V->>V: every resolved address must pass PublicInternetAddressPolicy
    break rejected or unresolvable
        EC-->>C: 400 problem
    end
    rect rgb(225, 238, 255)
        Note over ES,PG: tx: TransactionTemplate
        ES->>SS: isConfigured, no master key: 503 problem with Retry-After 5
        ES->>PG: SELECT id FROM projects WHERE id = ? FOR NO KEY UPDATE
        ES->>PG: count nondeleted endpoints of the project, 1000 or more: 409
        ES->>SS: generateSecret: whsec_ plus standard base64 of 32 SecureRandom bytes
        ES->>SS: encrypt(secret, SecretBinding project ID and new endpoint ID)
        SS-->>ES: ciphertext, 12-byte nonce, key_version, format 2
        ES->>PG: INSERT INTO endpoints, canonical URL, enabled, a duplicate URL is 409
    end
    EC-->>C: 201 endpoint and signingSecret, shown once, Cache-Control no-store
```

The canonical URL is `https://` plus the lowercased host without a trailing dot, the raw path
(`/` when empty) and the raw query; it omits the port (only 443 is accepted) and keeps path and
query bytes and case; it is at most 2,048 UTF-8 bytes. Sources:
[`EndpointController`](../../backend/src/main/java/com/hookrelay/endpoint/api/EndpointController.java),
[`EndpointService`](../../backend/src/main/java/com/hookrelay/endpoint/application/EndpointService.java),
[`EndpointUrls`](../../backend/src/main/java/com/hookrelay/endpoint/application/EndpointUrls.java),
[`DefaultSsrfUrlValidator`](../../backend/src/main/java/com/hookrelay/security/ssrf/DefaultSsrfUrlValidator.java),
[`SystemDnsResolver`](../../backend/src/main/java/com/hookrelay/security/ssrf/SystemDnsResolver.java).
Decision: [ADR-009](../architecture.md#adr-009-endpoint-mutation-serialization-and-url-identity).

## 4.2 Changing, disabling, deleting endpoints and their subscriptions

Operations that can touch deliveries take the canonical lock order of
[ADR-017](../architecture.md#adr-017-delivery-execution-model-and-claiming): the endpoint's
`endpoint_dispatch_controls` row, then the `endpoints` row, then delivery rows with `SKIP LOCKED`.
The dispatcher's claim skips a held control row instead of waiting and never locks `endpoints`, so
these operations cannot deadlock with it, and a running attempt is never interrupted
([ADR-019](../architecture.md#adr-019-endpoint-lifecycle-semantics)).

```mermaid
flowchart LR
    control["1 endpoint_dispatch_controls row<br/>FOR UPDATE"] --> endpointRow["2 endpoints row<br/>FOR NO KEY UPDATE"] --> deliveryRows["3 deliveries rows<br/>FOR UPDATE SKIP LOCKED"] --> attempts["4 delivery_attempts"] --> cycles["5 delivery_cycles"]
    urlChange["PATCH with a new URL"] --> control
    deletion["DELETE endpoint<br/>lock_timeout 5s, statement_timeout 10s"] --> control
    otherEdits["PATCH description or enabled,<br/>enable, disable, rotate-secret,<br/>subscription PUT and DELETE"] --> endpointRow
    replay["replay"] -->|"endpoints FOR SHARE, then its delivery"| endpointRow
    claim["dispatcher claim"] -.->|"SKIP LOCKED, never waits"| control
    worker["worker start and finish"] -.->|"its own delivery row only"| deliveryRows
```

| Request | Answer | Effect |
|---|---|---|
| `PATCH /v1/endpoints/{endpointId}` | `200` | new URL validated before the transaction; the URL change retargets up to 10,000 of the endpoint's `PENDING`, `RETRY_SCHEDULED` and `IN_PROGRESS` deliveries in the same transaction (20 statements of 500), skipping rows another transaction holds; endpoint reconciliation ([3.6](03-delivery.md#36-housekeeping-lease-recovery-endpoint-reconciliation-and-horizon-expiry)) retargets the rest. Until then, a row not yet retargeted, and an attempt whose worker read its row before the change committed, still send to the old URL; enabling requires a signing secret |
| `POST /v1/endpoints/{endpointId}/disable` | `200` | no new fan-out and no claims; the cycle deadline keeps running, so queued work can end `ENDPOINT_DISABLED_HORIZON_EXPIRED` |
| `POST /v1/endpoints/{endpointId}/enable` | `200` | claims resume; budgets, deadlines and due times are unchanged |
| `DELETE /v1/endpoints/{endpointId}` | `204` | soft delete (`deleted_at`) and up to 10,000 queued deliveries `CANCELLED` with `ENDPOINT_DELETED`; an in-flight attempt records its real result; the sweep of [3.6](03-delivery.md#36-housekeeping-lease-recovery-endpoint-reconciliation-and-horizon-expiry) cancels the rest |
| `POST /v1/endpoints/{endpointId}/rotate-secret` | `200` | new secret encrypted in format 2 and an `endpoint_audit_events` row `SECRET_ROTATED` in one transaction; the new secret is returned once; a worker that reads the secret after the commit gets the new one. An attempt that read the old secret before the commit can still be signed and sent after it. If a receiver that accepts only the new secret rejects it with 401 or 403, the delivery is dead-lettered |
| `PUT /v1/endpoints/{endpointId}/subscriptions/{eventType}` | `201` new, `200` existing | endpoint row locked first; at most `hookrelay.endpoints.max-subscriptions-per-endpoint` (100) active subscriptions, one more is `409` |
| `DELETE /v1/endpoints/{endpointId}/subscriptions/{eventType}` | `204`, `404` when none | soft delete; future fan-outs skip the endpoint for that type |
| `GET /v1/endpoints`, `/{endpointId}`, `/{endpointId}/subscriptions` | `200` | page-based lists, at most 100 per page; `Cache-Control: no-store` |

Sources: [`EndpointService`](../../backend/src/main/java/com/hookrelay/endpoint/application/EndpointService.java),
[`EndpointSubscriptionService`](../../backend/src/main/java/com/hookrelay/endpoint/application/EndpointSubscriptionService.java),
[`EndpointDeliveryHooks`](../../backend/src/main/java/com/hookrelay/endpoint/application/EndpointDeliveryHooks.java),
[`DeliveryStoreEndpointDeliveryHooks`](../../backend/src/main/java/com/hookrelay/delivery/application/DeliveryStoreEndpointDeliveryHooks.java).
Runbook: [signing secret rotation](../runbooks/signing-secret-rotation.md).

## 4.3 Encryption at rest, the key ring and the startup jobs

Signing secrets are stored only as AES-256-GCM ciphertexts. The master key and its version come
from configuration (a file secret in production); retired keys stay readable through
`hookrelay.signing.decryption-keys.<version>`. Format 2 binds a ciphertext to its row through the
GCM additional authenticated data, so a ciphertext copied to another endpoint does not decrypt.
Two optional one-shot jobs run on the startup thread after a master-key rotation; neither stops
startup when it fails
([ADR-010](../architecture.md#adr-010-signing-configuration-and-security-audits)).

```mermaid
flowchart TB
    masterKey["hookrelay.signing.encryption-key<br/>base64 of 32 bytes, file secret"] --> ring["key ring<br/>version to AES key"]
    keyVersion["hookrelay.signing.key-version<br/>SIGNING_KEY_VERSION"] --> ring
    retired["hookrelay.signing.decryption-keys.version<br/>retired keys, decrypt only"] --> ring
    ring --> encrypt["encrypt: current key, random 12-byte nonce, 128-bit tag,<br/>AAD = hookrelay.endpoint.signing-secret, 0x02,<br/>project ID, endpoint ID (66 bytes)"]
    encrypt --> columns[("endpoints: signing_secret_ciphertext, signing_secret_nonce,<br/>signing_secret_key_version, signing_secret_format 2")]
    columns --> decrypt["decrypt: key chosen by key_version,<br/>format 1 without AAD, format 2 with AAD"]
    ring --> decrypt
    decrypt --> users["delivery worker signing,<br/>replay preflight"]
    reencrypt["SIGNING_REENCRYPT_ON_STARTUP<br/>SigningSecretReencryptionRunner"] -->|"batches of 100 by id, FOR NO KEY UPDATE SKIP LOCKED,<br/>format 1 or retired key to current key and format 2,<br/>UPDATE fenced on the exact old ciphertext"| columns
    verify["SIGNING_VERIFY_ON_STARTUP<br/>SigningSecretVerificationRunner"] -.->|"read only: decrypt every active endpoint, log failures"| columns

    classDef store fill:#f5d76e,stroke:#b8a046,color:#000000
    class columns store
```

V6 disabled every endpoint without a stored secret, and the CHECK `enabled_endpoint_has_secret`
keeps it so. The CHECK tests presence and shape only (a non-empty ciphertext, a 12-byte nonce, a
key version); it cannot tell whether the secret decrypts, which the verification job and every
preflight find out. Sources:
[`AesGcmSigningSecretService`](../../backend/src/main/java/com/hookrelay/security/AesGcmSigningSecretService.java),
[`SigningProperties`](../../backend/src/main/java/com/hookrelay/security/SigningProperties.java),
[`SigningSecretReencryptionService`](../../backend/src/main/java/com/hookrelay/endpoint/application/SigningSecretReencryptionService.java),
migrations [`V4`](../../backend/src/main/resources/db/migration/V4__add_signing_secret_nonce_and_key_version.sql),
[`V6`](../../backend/src/main/resources/db/migration/V6__separate_security_audit.sql),
[`V13`](../../backend/src/main/resources/db/migration/V13__add_signing_secret_format.sql).
Runbook: [signing master key rotation](../runbooks/signing-master-key-rotation.md). Decision:
[ADR-025](../architecture.md#adr-025-secrets-handling--file-secrets-rotation-procedure-kms-deferred).

## 4.4 The signature a receiver verifies

HookRelay signs in the Standard Webhooks format
([ADR-015](../architecture.md#adr-015-webhook-signing-protocol--standard-webhooks-compatible)).
The body is frozen at fan-out, so every attempt and every replay of a delivery sends the same bytes;
only the timestamp and therefore the signature change between attempts. Receivers must verify over
the raw body bytes before parsing JSON, and deduplicate by `webhook-id`. The full receiver contract
with test vectors is [receiving-webhooks.md](../receiving-webhooks.md).

```mermaid
flowchart LR
    subgraph sender["HookRelay: HmacSha256WebhookSigner"]
        secret["signing secret whsec_ + base64"] --> key["HMAC key = base64-decode after whsec_<br/>exactly 32 bytes"]
        id["webhook-id = delivery ID"] --> content
        ts["webhook-timestamp = unix seconds at signing"] --> content
        body["raw body: eventId, eventType,<br/>createdAt, data, frozen at fan-out"] --> content
        content["signed content = id + '.' + timestamp + '.' + body bytes"] --> mac["HMAC-SHA256"]
        key --> mac
        mac --> header["webhook-signature = 'v1,' followed by<br/>the standard base64 of the MAC"]
    end
    subgraph receiverSide["Receiver"]
        check1["reject if the timestamp is more than 300 s off"] --> check2["recompute over the raw bytes,<br/>constant-time compare with every v1 item"] --> check3["ignore a webhook-id already processed"]
    end
    header --> check1
```

Sources: [`HmacSha256WebhookSigner`](../../backend/src/main/java/com/hookrelay/delivery/signing/HmacSha256WebhookSigner.java),
[`WebhookHeaders`](../../backend/src/main/java/com/hookrelay/delivery/domain/WebhookHeaders.java),
[`FanoutBodyCodec`](../../backend/src/main/java/com/hookrelay/common/FanoutBodyCodec.java).

## 4.5 SSRF protection in three layers

A customer-supplied URL must never reach an internal address. The validator decides at registration
and again at the start of every attempt; the transport then resolves DNS itself, checks every
answer, and connects to one validated IP literal, so a DNS rebinding between check and connect
cannot redirect the socket. Redirects are never followed (a `3xx` is a permanent `HTTP_3XX`). The
host's nftables policy is the network-level backstop for anything the application missed
([ADR-024](../architecture.md#adr-024-beta-deployment-topology--hardened-single-host-compose-kubernetes-deferred)).

```mermaid
flowchart TB
    url["endpoint URL"] --> reg
    subgraph reg["Layer 1, registration and update: DefaultSsrfUrlValidator"]
        r1["scheme https, no user info or fragment, port 443"] --> r2["host not localhost, .localhost, .local,<br/>.internal, metadata.google.internal"] --> r3["IP literal or every DNS answer passes<br/>PublicInternetAddressPolicy"]
    end
    reg -->|"stored canonical URL, copied to deliveries.destination_url"| connect
    subgraph connect["Layer 2, every attempt: SsrfSafeWebhookTransport"]
        c1["validate the URL again"] --> c2["resolve DNS once, every address must pass the policy"] --> c3["connect to the selected IP literal only,<br/>TLS SNI and hostname check for the original host"] --> c4["no redirects, cookies, auth caching, retries or reuse,<br/>only the three webhook headers, 10 s total deadline"]
    end
    connect -->|"packets from hr-egress 172.28.0.0/24"| net
    subgraph net["Layer 3, host: nftables table inet hookrelay_egress"]
        n1["IPv6 dropped"] --> n2["bogon and Azure platform addresses dropped"] --> n3["only TCP 443 and DNS to the configured resolvers"]
    end
    policy["PublicInternetAddressPolicy rejects: unspecified, loopback,<br/>link-local (incl. 169.254.169.254), multicast, private,<br/>special-use IPv4 ranges, IPv6 outside global unicast 2000::/3"]
    policy -.-> r3
    policy -.-> c2
```

A rejection at attempt time is the permanent error `SSRF_REJECTED` and is logged with the address
class only, never the URL or IP. Sources:
[`PublicInternetAddressPolicy`](../../backend/src/main/java/com/hookrelay/security/ssrf/PublicInternetAddressPolicy.java),
[`SsrfAddressClass`](../../backend/src/main/java/com/hookrelay/security/ssrf/SsrfAddressClass.java),
[`SsrfSafeWebhookTransport`](../../backend/src/main/java/com/hookrelay/delivery/transport/SsrfSafeWebhookTransport.java),
[`hookrelay-egress.nft`](../../deploy/egress/hookrelay-egress.nft). Decision:
[ADR-026](../architecture.md#adr-026-outbound-webhook-transport--connection-time-ssrf-checks-pinned-connections-original-hostname-tls).

## 4.6 API-key authentication and tenant scoping

The project is never taken from the request body or path: it comes from the API key, and every
controller reads it from `TenantContext`. Only the SHA-256 of a key is stored. Revocation is
checked on every request by the lookup's `revoked_at IS NULL` predicate; `last_used_at` is only
sampled telemetry. Projects and keys are created and revoked with SQL by the operator
([runbook](../runbooks/api-key-compromise.md)); a `local`-profile run creates one development key
(`LocalDevDataInitializer`).

```mermaid
flowchart LR
    header["X-Api-Key: hr_live_PREFIX_SECRET<br/>prefix 4 to 16, secret 16 to 200 characters"] --> lookup["SELECT k.id, k.key_hash, p.id, p.organization_id<br/>FROM api_keys k JOIN projects p<br/>WHERE key_prefix = ? AND revoked_at IS NULL"]
    lookup --> compare["SHA-256 hex of the whole key,<br/>MessageDigest.isEqual with key_hash"]
    compare -->|"match"| identity["ProjectIdentity:<br/>organizationId, projectId, apiKeyId"]
    compare -->|"no match"| unauthorized["401, WWW-Authenticate ApiKey"]
    identity --> context["TenantContext, cleared when the request ends"]
    context --> queries["every tenant-owned query:<br/>WHERE project_id = ? AND id = ?"]
    queries -->|"row of another project"| notFound["404, same answer as an unknown ID"]
    identity --> actor["apiKeyId recorded as actor<br/>of a replay cycle and its audit row"]
```

Sources: [`ApiKeyAuthService`](../../backend/src/main/java/com/hookrelay/auth/ApiKeyAuthService.java),
[`TenantContext`](../../backend/src/main/java/com/hookrelay/auth/TenantContext.java),
[`ProjectIdentity`](../../backend/src/main/java/com/hookrelay/auth/ProjectIdentity.java),
[`ApiKeyAuthenticationEntryPoint`](../../backend/src/main/java/com/hookrelay/auth/ApiKeyAuthenticationEntryPoint.java).
Decisions: [ADR-005](../architecture.md#adr-005-tenant-identity-comes-from-credentials),
[ADR-016](../architecture.md#adr-016-default-deny-admission-without-spring-security).

## 4.7 Error answers (RFC 9457 problem details)

Every error is a `ProblemDetail` with `type` `about:blank`, `title` the reason phrase, `status`,
`detail` and a `timestamp`. Filters write it through `ProblemResponseWriter`, controllers through
`ApiExceptionHandler`; exception class names, SQL, stack traces and secrets are logged at most,
never sent.

| Status | Raised by | Extra headers |
|---|---|---|
| 400 | non-canonical path (filter), bean validation (with `errors`), unreadable JSON, type mismatch, `InvalidRequestException`, `SsrfValidationException` | `Cache-Control: no-store` for the path rejection |
| 401 | missing or invalid `X-Api-Key` (filter, `AuthenticationRequiredException`) | `WWW-Authenticate: ApiKey realm="hookrelay"`, `Cache-Control: no-store` |
| 404 | `EndpointNotFoundException`, `SubscriptionNotFoundException`, `DeliveryNotFoundException`, `EventNotFoundException`, unknown path | |
| 405, 415 | unsupported method or content type | `Allow` or `Accept` kept |
| 409 | `IdempotencyConflictException`; `EndpointAlreadyExistsException`, `EndpointCapacityException`, `SubscriptionCapacityException`; `InvalidDeliveryStateException`, `EndpointDisabledException`, `ReplayKeyConflictException` | |
| 413 | body above `hookrelay.http.max-request-bytes` (default 270,336 bytes; filter), `PayloadTooLargeException` (event data limits) | |
| 429 | project request window (filter), `ReplayRateLimitedException` | `Retry-After`, `Cache-Control: no-store` |
| 503 | database unavailable: pool timeout, unreachable, transient failure, lock timeout (`Retry-After: 2`); signing key not configured (`Retry-After: 5`) | `Retry-After`, `Cache-Control: no-store` |
| 500 | anything else, detail `An unexpected error occurred` | |

Sources: [`ApiExceptionHandler`](../../backend/src/main/java/com/hookrelay/api/ApiExceptionHandler.java),
[`Problems`](../../backend/src/main/java/com/hookrelay/common/Problems.java),
[`ProblemResponseWriter`](../../backend/src/main/java/com/hookrelay/common/ProblemResponseWriter.java),
[`DatabaseUnavailability`](../../backend/src/main/java/com/hookrelay/common/DatabaseUnavailability.java),
[`docs/openapi.yaml`](../openapi.yaml).
