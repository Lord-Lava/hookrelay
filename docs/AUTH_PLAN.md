# HookRelay — Dashboard Identity Plan (Phase A: Keycloak, organizations, memberships, roles)

**Plan date:** 2026-12-04 · **Baseline:** `main` @ `db52615` (Phase 7 merged; Phase 8 in progress on `remediation/phase8`, read but not merged) · **Status:** DRAFT for maintainer review · **Nature:** engineering execution plan. It changes no code. Each step below is implemented later, one step per pull request, by a coding agent that reads this document, `AGENTS.md` and the files the step names.

**Companion plans.** `docs/BILLING_PLAN.md` (Phase B: metering, plans, caps, Razorpay) and `docs/FRONTEND_PLAN.md` (Phase F: Next.js dashboard and its backend-for-frontend). This document owns the overall architecture (Section 5), the trust boundaries, the permission matrix and every identity and authorization decision. The other two plans reference it by section and step ID instead of repeating it.

**How to use this document.** An implementing agent picks one step (for example A.3), checks its preconditions, reads the files listed under "Existing implementation", and implements exactly the files, migrations, endpoints, properties and tests the step specifies. Where an external fact could not be confirmed from official documentation while this plan was written, the text says **VERIFY AT IMPLEMENTATION**, names the exact thing to check and the official URL; the implementer checks it before writing code and records the result in the PR description. Numbers marked **PROPOSED** are defaults the maintainer approves or changes in the step's PR; the implementer uses them unchanged unless the maintainer has decided otherwise.

---

## Contents

0. Document conventions
1. Purpose, scope and non-goals
2. Relationship to the remediation master plan
3. Decision log
4. Glossary
5. Architecture (all three plans)
6. Roles, permissions and the endpoint permission matrix
7. Identity data model
8. Configuration summary
9. Steps A.1 to A.9
10. Implementation order and parallelism
11. ADR list (ADR-028 to ADR-038, all three plans)
12. Dependency admission notes
13. Risks and open questions
14. Step summary table
15. External facts: verified and to verify

Appendix: Review disposition

---

## 0. Document conventions

- **Step IDs.** `A.n` (this plan), `B.n` (`docs/BILLING_PLAN.md`), `F.n` (`docs/FRONTEND_PLAN.md`), `R<phase>.<n>` (`docs/PRODUCTION_REMEDIATION_MASTER_PLAN.md`).
- **Migration names.** `V<next>__<name>.sql`: the implementer takes the next free Flyway version at implementation time (ruling X-13 of the master plan). Phase 8 work may add versions after V25, so no number is fixed here. When a step has two migrations they are `V<next>` and `V<next+1>`, applied in that order, each in its own transaction (Flyway's default).
- **Lock pattern.** Every migration that touches an existing table starts with `SET LOCAL lock_timeout = '5s';` (the pattern of V17, V19, V20, V23, V24, V25) and carries a header comment with the sections "Locks taken", "Populated-table safety" and "Rollback", as the existing migrations do (ADR-027). ADR-027 rule 6 applies: a migration never locks two tables that the previous build writes in the opposite order; such changes are split into one migration per table (A.5).
- **Configuration-guard rules.** New `ProductionConfigurationGuard` rules take **the next free CFG numbers at implementation** (CFG-14 onward at the time of writing; `remediation/phase8`'s `ProductionConfigurationGuard` uses CFG-01 to CFG-13). This plan's rules are numbered before `docs/BILLING_PLAN.md`'s. Each rule has a distinct symbolic label in this plan (`CFG-AUTH-…` here; `docs/BILLING_PLAN.md` uses `CFG-BILL-…`); the implementer writes the assigned number next to the label in `docs/configuration.md` and in the guard's violation message (`CFG-nn <property> <rule>`, the existing format), and test names use the label, never a number (`…thenFailsWithCfgAuthOidc`).
- **ADR numbers.** ADR-028 to ADR-038 are fixed (Section 11). An ADR not yet written is a gap that its owning step fills; ADRs are appended to `docs/architecture.md` in implementation order and may therefore appear out of numeric order. No step renumbers an ADR.
- **Branches.** `product/A.<n>-<slug>`, one PR per step, merge commit (maintainer decision for Phase 7, reused).
- **Risk levels.** LOW, MEDIUM, HIGH. A HIGH step needs an independent review (a human or a fresh agent session without the implementation transcript) before merge, as ruling X-05 requires for the remediation steps.
- **Tests.** Every test method is named `givenX_whenY_thenZ` (AGENTS.md section 12.2). Unit tests use `@ExtendWith(MockitoExtension.class)`; integration tests extend `com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest` (shared containers from `SharedContainers`, one database per context); HTTP tests run the application on a random port and call it with the JDK `HttpClient` or `testsupport.http.RawHttpClient`; contract proofs are registered in `com.hookrelay.contract.OpenApiContractTest` (`PROOFS` map, `"<method> <path> <status>"` → test method names).
- **"Red evidence".** A test marked *red first* must be run and seen failing on the parent commit before the change; the PR description quotes the failing assertion.
- **Wording.** Plain statements of what is enforced and tested. No claim that anything is "secure", "production-ready" or "exactly once" (AGENTS.md section 16).

---

## 1. Purpose, scope and non-goals

### 1.1 Purpose

HookRelay today serves machines only: every `/v1` request carries a project API key (`X-Api-Key`), the key's project is the tenant (ADR-005), and an operator creates organizations, projects and keys with SQL (`LocalDevDataInitializer` does it for the `local` profile). Phase A adds human users who sign in to a dashboard, belong to organizations with a role, and manage projects, API keys, endpoints and deliveries through a session, without weakening the machine API.

### 1.2 Scope (Phase A)

1. A self-hosted Keycloak (one realm, `hookrelay`) in the existing Docker Compose stack on the single Azure VM (ADR-024, R8.3a), used for **authentication only**: sign-up, email verification, sign-in, password reset, brute-force protection, OIDC Authorization Code flow with PKCE.
2. **Authorization in HookRelay's PostgreSQL**: users (linked to the Keycloak subject), organizations, memberships with one of four roles (owner, admin, developer, viewer), invitations, a last-owner invariant enforced by the database, and an append-only organization audit log.
3. A **console API** under `/v1/console/**` that only the dashboard's backend-for-frontend (BFF, `docs/FRONTEND_PLAN.md` F.2) calls, authenticated with Keycloak access tokens (Spring Security resource server), authorized per request by membership and role.
4. **API-key management for users**: create (secret shown once), list, revoke, under an organization's projects.
5. Console routes over the existing project resources (endpoints, subscriptions, events, deliveries, attempts, cycles, replay) that reuse the existing application services.
6. Account deletion, member removal, organization deactivation, console rate limits, and the security test suite (cross-organization access, role escalation, token issuer/audience/party checks).
7. Keycloak operations: pinned image, its own database and least-privilege role, realm configuration as code, admin console not public, backups and restore, runbooks.

### 1.3 Non-goals (Phase A)

- Billing, plans, usage, quotas: `docs/BILLING_PLAN.md`.
- The dashboard UI and its session handling: `docs/FRONTEND_PLAN.md` (this plan defines the backend contract the BFF uses).
- Any change to the machine API's authentication (`X-Api-Key`, ADR-011, ADR-016) or its responses. The existing `/v1/events`, `/v1/endpoints`, `/v1/deliveries` routes keep their contract byte for byte, with one deliberate, documented exception (D-A16, ADR-029): request paths that Spring Security's `StrictHttpFirewall` rejects but `AdmissionPath` accepts today — a `;` path parameter such as `/v1;x/events`, and an encoded percent sign (`%25`) — become a 400 "Request path is not acceptable" problem with the existing body shape instead of being resolved and served. Encoded slashes and backslashes, control characters, dot and empty segments are already rejected with that 400 by `AdmissionPath` (`ENCODED_SEPARATOR_OR_CONTROL`, `DOT_SEGMENT`, `EMPTY_SEGMENT`) and do not change. **VERIFY AT IMPLEMENTATION** the firewall's default rejection list in 7.1.2 (https://docs.spring.io/spring-security/reference/7.1/servlet/exploits/firewall.html) and extend the new test's cases to every form that changes. OpenAPI changes for the machine routes are limited to that note in `info.description`.
- Social login, SAML, enterprise SSO, SCIM provisioning, multi-factor authentication policy beyond Keycloak's optional TOTP (open question Q-A07), custom roles, per-project roles, Keycloak's own "Organizations" feature (deliberately unused: organizations live in HookRelay's database, decision D-A02).
- Hard deletion of organizations, projects or their data (deactivation only; data ages out through the retention job of ADR-021's addendum).
- Sending invitation emails from the backend (Phase A shows a single-use link to the inviter; email delivery is a follow-up, open question Q-A03).
- A public "personal access token" for users. Users act through the dashboard; machines use project API keys.
- Kubernetes, multiple backend instances, a second VM (D-13, ADR-024 unchanged).

---

## 2. Relationship to the remediation master plan

| Item | Rule |
|---|---|
| Phase 8 (R8.1 to R8.7, R8.3a) | Must be merged before A.1. A.1 extends `deploy/compose.prod.yml`, `deploy/caddy/*`, `deploy/egress/hookrelay-egress.nft`, `deploy/bin/deploy.sh`, `deploy/bin/render-secrets.sh` (R8.4), the R8.5 backup scripts and the R8.6 runbooks; it cannot be written against files that do not exist on `main`. |
| X-09 follow-up | The maintainer decided (2026-12-03, `docs/testing.md` "Import hygiene") that `common.ApiExceptionHandler` moves to a feature-neutral `api` package in a small step after Phase 8, followed by a package-direction rule. **That step must be merged before A.2**, because Phase A adds about fifteen exception types and their handlers; adding them to `common` would extend the tracked X-09 dependency that the maintainer refused to extend. Phase A code maps its exceptions in the handler at its new location (`com.hookrelay.api.ApiExceptionHandler`, name as that step leaves it). If the step renames the class, use its name. |
| Phase 9 (R9.1 to R9.3) | **Phase A completes before R9.1** (maintainer decision D-A09). R9.1's failure-injection suite, R9.2's game day and R9.3's re-audit then cover identity: Keycloak outage, token expiry, cross-tenant console access, Keycloak restore. A.9 lists the scenarios R9.1 and R9.2 must add; this plan does not edit the master plan (it is frozen), so the scenarios are recorded in `docs/verification/phase-a-identity.md` (created by A.9). Because the R9.x implementers follow the frozen master plan's prompts, A.9 also adds a dated hand-off pointer in the two places they read first: a line in `docs/testing.md` ("Phase 9 must also run S-A1 to S-A5 and G-A1 to G-A4, see `docs/verification/phase-a-identity.md`", dated) and the same sentence in the `README.md` "Status by capability" row for dashboard identity. A.9 criterion 6 checks both pointers. |
| Phase B (billing) | Starts after R9.3's release decision; the beta is free (D-B04 in `docs/BILLING_PLAN.md`). |
| Phase F (frontend) | Runs alongside Phase A; each F step is gated on the A steps whose API it calls (`docs/FRONTEND_PLAN.md` Section 10). F.1 can start immediately. |
| Guarantees G1 to G17 | Phase A touches G5 (tenant isolation: every console statement carries the organization or project predicate derived from the membership lookup), G11 (Keycloak client secrets and the session store never logged or returned), G12 (API-key hashing and per-request revocation, unchanged; user-created keys use the same table and hash), G17 (auditable customer-facing mutations: every console mutation writes an `organization_audit_events` row in its transaction). |
| ADR numbering | ADR-001 to ADR-027 exist on `main` (`docs/architecture.md`); ruling X-15 reserved ADR-014 to ADR-027 for the remediation programme, all used. The three product plans use **ADR-028 to ADR-038** (Section 11). ADRs are appended to `docs/architecture.md` (no `docs/adr/` directory, X-15) by the step that implements them. The numbers are fixed (X-15's rule): an ADR not yet written is a gap that its owning step fills, and ADRs may appear in `docs/architecture.md` out of numeric order (for example ADR-038 from F.1 before ADR-028 from A.1). A later step that amends an ADR appends a dated "Amendment (step X.n)" paragraph to that ADR; Section 11 lists every planned amendment. |

---

## 3. Decision log

Decisions are binding for this plan. "Maintainer" decisions are the maintainer's product decisions of 2026-12-03 and 2026-12-04; "plan" decisions are made here and become binding when the maintainer approves this plan.

| ID | Date | Source | Decision |
|---|---|---|---|
| D-A01 | 2026-12-03 | maintainer | The dashboard lives in the same repository under `frontend/`, Next.js with TypeScript strict mode (AGENTS.md section 15; planned baseline Node.js 26.13.0, Next.js 16.4.6). "Accepted implicitly; confirm in plan review": confirmation requested in Q-A01. |
| D-A02 | 2026-12-03 | maintainer | Keycloak (self-hosted, Apache-2.0), one realm. Keycloak authenticates; HookRelay's PostgreSQL holds organizations, memberships and roles (authorization). |
| D-A03 | 2026-12-03 | maintainer | Roles: owner, admin, developer, viewer. |
| D-A04 | 2026-12-03 | maintainer | Machine API keys (`X-Api-Key`) stay unchanged for the ingestion and read API. |
| D-A05 | 2026-12-03 | maintainer (Phase 8) | Beta and staging host: Azure for Students, one Ubuntu 24.04 VM, Docker Compose, PostgreSQL and RabbitMQ as containers, Azure Blob backups, no IaC (maintainer decision for Phase 8, step R8.3a). Keycloak joins this Compose stack. |
| D-A06 | 2026-12-04 | maintainer | Phase A (identity) before Phase 9; Phase B (billing) after Phase 9; the beta is free. |
| D-A07 | 2026-12-04 | plan | Console API authentication uses the Spring Boot 4 starter `spring-boot-starter-security-oauth2-resource-server` (verified: Boot 4.0 migration guide renames `spring-boot-starter-oauth2-resource-server` to this name; the Boot 4.1.2 BOM in the local Gradle cache manages it with Spring Security 7.1.2) on `/v1/console/**` only. The `X-Api-Key` admission filter of ADR-016 keeps every other path. Amends ADR-016 (ADR-029). |
| D-A08 | 2026-12-04 | plan | The BFF holds all tokens server-side; the browser holds only an opaque, HttpOnly session cookie (ADR-037, `docs/FRONTEND_PLAN.md` F.2). The backend never reads cookies. |
| D-A09 | 2026-12-04 | plan | The organization and project a console request acts on are taken from the path as a **selector** and honoured only after a membership lookup keyed by the token's subject; every subsequent statement binds the organization or project ID returned by that lookup, never a value read from a body or query parameter (AGENTS.md section 7.1). A selector the user has no membership for returns 404 (existence not disclosed). |
| D-A10 | 2026-12-04 | plan | The last-owner invariant (an organization that has had an owner keeps at least one) is enforced by the service under the organization row lock **and** by a deferred constraint trigger (master plan principle 4: the database is the arbiter). |
| D-A11 | 2026-12-04 | plan | Invitations are single-use links bound to an email address; Phase A shows the link to the inviter once and does not send email (Q-A03). Acceptance requires a verified email equal to the invited one. Email delivery of invitations is decided (D-A19, 2026-12-12: the backend over Resend's HTTPS API) and comes in its own step; until then this decision stands unchanged. |
| D-A12 | 2026-12-04 | plan | Organization deletion is a deactivation: it revokes every API key of the organization's projects in one transaction, blocks console access, and lets accepted work finish (deliveries continue; nothing accepted is dropped). Data ages out through the retention job. |
| D-A13 | 2026-12-04 | plan | New error responses introduced by the product plans use typed problem `type` URIs of the form `urn:hookrelay:problem:<slug>` (RFC 9457 allows any URI; a URN needs no domain HookRelay does not yet own). Existing responses keep `type: about:blank` unchanged (no contract change). |
| D-A14 | 2026-12-04 | plan (**domain chosen 2026-12-06**) | Separate public host names for the API, the dashboard and Keycloak (`api.`, `app.`, `auth.` of one domain) with Caddy routing per site. Fallback if the maintainer keeps only the Azure DNS label: Q-A02. The maintainer registered **`hook-relay.dev`**: `api.hook-relay.dev`, `auth.hook-relay.dev` and `app.hook-relay.dev` have A records to the beta host's static address (no AAAA; IPv6 is off); the root name is unused. The repository keeps `example.com` placeholders; the real names live only in the host's `deploy/.env.prod`. |
| D-A15 | 2026-12-04 | plan (**APPROVED 2026-12-05**, Q-A13) | The BFF's Keycloak client `hookrelay-dashboard` authenticates at the token endpoint with **`client_secret_basic`** (HTTP Basic with the client secret), together with PKCE S256, `state` and `nonce` on every authorization request. PKCE is enforced on the Keycloak side by the client attribute `pkce.code.challenge.method: S256` plus a custom client profile `hookrelay-dashboard-profile` containing only the `pkce-enforcer` executor (S256), `reject-implicit-grant` and `reject-ropc-grant`; Keycloak's built-in `oauth-2-1-for-confidential-client` profile is **not** applied, because its `secure-client-authenticator` executor allows only `client-jwt`/`client-x509` and its `holder-of-key-enforcer` requires mTLS-bound tokens, which would break the code exchange and every refresh. Why not `private_key_jwt` (the alternative; openid-client 6 supports it as `PrivateKeyJwt`): it needs a key pair, its rotation and registration (JWKS URL or certificate) in Keycloak, and Keycloak's audience check on the client assertion (issuer URL or token-endpoint URL) has not been verified for this deployment's split between the public issuer `https://<auth host>/realms/hookrelay` and the internal token endpoint `http://keycloak:8080/...` under `hostname-backchannel-dynamic`. The client secret is a Compose file secret, rotated with overlap (A.1 runbook). Applies identically in `docs/FRONTEND_PLAN.md` F.2. See D-A18 for the accepted internal-transport risk. |
| D-A16 | 2026-12-04 | plan (**APPROVED 2026-12-05**, Q-A14) | Spring Security's default `StrictHttpFirewall` stays in force for every request (both chains). Consequence, a deliberate machine-API contract change recorded in ADR-029 and in `docs/openapi.yaml` `info.description`: a path that the admission filters let through but the firewall rejects — a `;` path parameter (for example `/v1;x/events`) or an encoded percent sign (`%25`) — is answered 400 with the existing "Request path is not acceptable" problem (a `RequestRejectedHandler` bean writes it), where it was resolved and accepted before; forms `AdmissionPath` already rejects (encoded slashes and backslashes, control characters, dot and empty segments) are unchanged. Console reachability from the public host is additionally closed by a raw-URI canonical check in the backend and a Caddy regular-expression matcher (A.2 D/H.1); a dedicated internal console connector is the recorded alternative (Q-A14). |
| D-A17 | 2026-12-04 | plan | Request-scoped thread-locals of the console (`ConsoleContext`, `TenantContext` on console paths, MDC `userId`) are cleared in a servlet filter's `finally` that wraps the whole request, never only in `HandlerInterceptor.afterCompletion` (which Spring MVC skips for an interceptor whose `preHandle` threw). Interceptors finish all their checks before they set any context. |
| D-A18 | 2026-12-04 | maintainer, accepted 2026-12-04 | Public traffic is TLS-terminated at Caddy. For the single-host beta only, the BFF → Keycloak token endpoint, BFF → backend console API and backend → Keycloak admin/token endpoints use plain HTTP on internal Docker bridge networks. Root or `docker`-group users on the beta host, or a compromised container on the same bridge, can observe client secrets, authorization codes, access and refresh tokens, and Keycloak admin-client credentials. The compensating controls are a single-tenant host, internal networks with fixed subnets, nftables egress and host-input policy, no published internal ports and short token lifetimes; they do not provide transport confidentiality against these observers. Require TLS (or mTLS) on these hops before paid production, before adding a second host or backend instance, or after any host compromise. |
| D-A19 | 2026-12-12 | maintainer (Q-A03) | **Resend** sends all of HookRelay's email. Keycloak keeps the identity emails (email verification, password reset) and sends them through Resend's SMTP relay: `smtp.resend.com`, port 465 with implicit TLS, user `resend`, password Keycloak's own Resend API key (the existing secret `keycloak-smtp-password`, handed to Keycloak through the file vault, D-A22). Product emails (invitations, security notifications) will go from the backend over Resend's HTTPS API in a separate step. Every component that sends (Keycloak, the backend, Alertmanager) has its own Resend API key, so each can be revoked alone. **One Resend team** serves staging, the beta and production (Accepted (maintainer, 2026-12-12)): its rate limit (10 requests per second) and its daily and monthly quota are shared by every environment and key, so staging's verification windows stay small. Sending domains: `notify.staging.hook-relay.dev` for staging, `notify.beta.hook-relay.dev` for the beta, `notify.hook-relay.dev` for production. Resend is a data processor of recipients' addresses and message content; its DPA and terms awaited the maintainer's review (`docs/dependency-review.md`, "Keycloak SMTP through Resend"), which the maintainer completed on 2026-12-13: the Terms of Service were accepted with the account, the DPA is accepted through them, the published subprocessors were reviewed and accepted, and all three notify domains send from `ap-northeast-1`; how long Resend keeps message content, and Q-A08, stay open. **Abuse (independent review, 2026-12-12).** With SMTP on, anyone who reaches the sign-in host can make Keycloak send email to an address of their choice along four paths: (1) **registration**, open (`registrationAllowed: true`), one verification email per new account and not limited; (2) **password reset**, "Forgot password" for any existing account, not throttled by Keycloak; (3) **verification resend**, limited by Keycloak 26.8.2's per-user cooldown (`emailResendCooldownSeconds` of the `VERIFY_EMAIL` required action, read from `EmailCooldownManager` in `keycloak-services-26.8.2.jar`; 30 s by default, **120 s** in the realm, D-A26); (4) **email change**, `UPDATE_EMAIL` is enabled and the account console is public through Caddy (`/realms/hookrelay/*`), with the same cooldown. Brute-force protection covers sign-in only, and Keycloak's built-in reCAPTCHA is not proposed: it would need egress to Google and a new data processor, against the egress model. Every path spends the shared Resend rate limit and the domain's reputation. **Accepted (maintainer, 2026-12-12): the abuse risk on the beta and on staging**, with the four paths above, until the edge controls exist; `deploy.sh` enforces it (D-A24). **Go-live precondition for production** (linked to D-07): edge controls on the sign-in host before SMTP is enabled there, either rate limits on `/realms/hookrelay/protocol/openid-connect/registrations`, `/realms/hookrelay/login-actions/*` and the account console in Caddy (a rate-limit module is not in the standard Caddy build: a reviewed dependency), or D-07's edge allowlist; and the production host's `HOOKRELAY_ENVIRONMENT` is `production` (the label is now the only thing that tells `deploy.sh` it runs production, and the beta runs on `api.hook-relay.dev` too), while `deploy.sh` requires the sender's domain to be the environment's own `notify.<environment>.` domain (Accepted (maintainer, 2026-12-12); production: `notify.hook-relay.dev`), so a staging or beta file cannot send as another environment. |
| D-A20 | 2026-12-12 | Accepted (maintainer, 2026-12-12) | "Forgot password" (`resetPasswordAllowed`) follows SMTP: `configure-realm.sh` turns it on with `KEYCLOAK_SMTP_ENABLED=true` and off with `false`, because without SMTP the reset email cannot be sent and the link only leads to an error. The realm file keeps `resetPasswordAllowed: true` (the first import precedes `configure-realm.sh`, and no email can be sent before it runs). `verifyEmail` stays `true` everywhere but the local realm. Verification and reset links last 300 s (Keycloak's default user-initiated action lifespan, kept). **Beta consequence** (recorded in `docs/operations/deployment-log.md`, Scheduled Follow-Ups): the next `configure-realm.sh` run on the beta, while its SMTP is off, removes the "Forgot password" link, and with it the self-service reset of a lost password or authenticator (the reset-credentials flow also resets OTP); until SMTP reaches the beta, a locked-out user is helped by the operator procedure of `docs/identity-operations.md` ("Resetting a user's password or authenticator", accepted with this decision). |
| D-A21 | 2026-12-12 | Accepted (maintainer, 2026-12-12), on the condition of the CCADB check below | Keycloak's image ships without eMudhra trust: the final stage of `deploy/keycloak/Dockerfile` deletes the one eMudhra root from the Java trust store and adds to the JDK's `blocked.certs` the seven eMudhra-branded intermediates that Sectigo's USERTrust RSA and ECC roots certify (CCADB, read 2026-12-12: not revoked, valid to 2029-05-13), because the JDK's distrust of eMudhra intermediates is missing (CVE-2026-91403, Red Hat: will_not_fix) and SMTP gives Keycloak its first Internet TLS connection. Removing the root alone left those seven valid (a PKIX check in the image accepted them; after the change it answers "Untrusted certificate"). **CCADB condition (2026-12-12, public report `AllCertificateRecordsCSVFormatv4` against the built image's trust-store listing):** no eMudhra intermediate is certified by a root the image still trusts, other than those seven (every eMudhra record walked upwards through CCADB parent links and key identifiers, cross-certificates included, revocation and expiry ignored; `docs/dependency-review.md`). The other 32 that have a non-eMudhra parent chain to Sectigo's AAA Certificate Services, all revoked, a root this image's store does not hold; the build and `scripts/check-keycloak-trust.py` fail if a base image trusts it again. The build fails unless exactly one root is removed and every fingerprint is blocked; both stages use the same base (`scripts/check-image-pins.py`, `keycloak-same-base`); `scripts/check-keycloak-trust.py` checks the built image in CI (`verify.yml`) and the running one in the live smoke; `configure-realm.sh` refuses SMTP on an image that still trusts eMudhra. The Trivy exception's statement carries "APPROVED by the maintainer on 2026-12-12", which opens the gate of `deploy.sh` (`deploy/keycloak/trivyignore.yaml`). Rejected: **pinning** the trust for SMTP to Resend's issuer. It is possible (Keycloak includes the store named by `-Djavax.net.ssl.trustStore` in place of the JDK's `cacerts`, read from `TruststoreBuilder.includeDefaultTruststore` in `keycloak-services-26.8.2.jar`; `truststore-paths` only adds certificates), but it would break email whenever Resend changes CA, and `scripts/verify-compose-prod.py` keeps refusing that property; **accepting** the finding unchanged (the exposure is the interception of verification and reset links). |
| D-A22 | 2026-12-12 | Accepted (maintainer, 2026-12-12) | The relay's API key never enters Keycloak's database: the image is built with the file vault (`vault=file`, https://www.keycloak.org/server/vault, "Obtain the SMTP Mail server Password"), `deploy/compose.smtp.yml` mounts the secret `keycloak-smtp-password` as `/run/secrets/keycloak-vault/hookrelay_smtp-password` with `KC_VAULT_DIR=/run/secrets/keycloak-vault`, and `configure-realm.sh` writes the realm's SMTP password as the reference `${vault.smtp-password}`. Verified locally on 2026-12-12 with the built image, PostgreSQL 18.7 and a fake SMTP server: the server received the vault file's value, table `realm_smtp_config` holds only the reference, and a `pg_dump` of database `keycloak` holds no copy of the key. Without the overlay (SMTP off) Keycloak starts normally with the vault built in. **Beta order, Accepted (maintainer, 2026-12-12):** the beta enables SMTP only after this change is merged, and after a staging verification window that serves as its evidence; that window runs after the R9.2 game day (P7; extended to all of R9.2 by the maintainer on 2026-12-13) (`docs/runbooks/keycloak-operations.md`, SMTP settings). |
| D-A23 | 2026-12-12 | Accepted (maintainer, 2026-12-12) | The relay is pinned to `smtp.resend.com` on port 465: `deploy.sh` and `configure-realm.sh` each hold the named constants `readonly smtp_relay_host=smtp.resend.com` and `readonly smtp_relay_port=465` and refuse any other `KEYCLOAK_SMTP_HOST` or `KEYCLOAK_SMTP_PORT`; `scripts/verify-compose-prod.py` requires both pins, `deploy/.env.prod.example` and the host policy (exactly that port) to agree. A change of provider is a reviewed edit of both pins (and of the nft rule for another port), with the trust re-review of D-A21. |
| D-A24 | 2026-12-12 | Accepted (maintainer, 2026-12-12) | `deploy.sh` accepts `KEYCLOAK_SMTP_ENABLED=true` when `HOOKRELAY_ENVIRONMENT` is `staging` or `beta` (the environment names beta, staging and production are the only ones accepted, as in the monitoring stack's rule) and refuses it for `production` until the edge abuse controls of D-A19 exist (Caddy rate limits on the sign-in host, or D-07). The abuse risk on the beta and staging is accepted (D-A19). Staging enables SMTP only for a bounded verification window: enable, test sign-up and reset, set `KEYCLOAK_SMTP_ENABLED=false` again, delete the test account (`docs/runbooks/keycloak-operations.md`, SMTP settings); never during the R9.2 game day (P7); the windows stay small because the Resend team is shared (D-A19). |
| D-A25 | 2026-12-12 | Accepted (maintainer, 2026-12-12) | Keycloak's egress is TCP 465 only: the chain `from_kc_egress` of `deploy/egress/hookrelay-egress.nft` no longer accepts 587, since D-A19 fixes implicit TLS on 465. The relay's addresses are not pinned (an AWS load balancer whose addresses change; TLS trust and the host-name check authenticate the relay). A host that upgrades loads the new policy with `systemctl reload hookrelay-egress` (deploy/README.md, Upgrades). |
| D-A26 | 2026-12-12 | Accepted (maintainer, 2026-12-12) | The per-user cooldown between two emails of the Verify Email and Update Email required actions is **120 s** (Keycloak 26.8.2's `emailResendCooldownSeconds`, default 30 s; a config of each required action, shown by `GET /admin/realms/hookrelay/authentication/required-actions/{alias}/config-description`). It is set in the realm file (a new realm), by `configure-realm.sh` (an existing one, on every run) and checked by `scripts/check-keycloak-realm.py` and the live smoke. It does not limit registration or password reset (D-A19). |

---

## 4. Glossary

| Term | Meaning in this plan |
|---|---|
| Access token | A short-lived JWT issued by Keycloak to the dashboard client, carrying `iss`, `sub`, `aud`, `azp`, `exp`, `iat`, `email`, `email_verified`. The backend accepts it only on `/v1/console/**`. |
| Actor | Who performed a mutation: an API key (machine), a user (human), the operator (SQL runbook) or the system (scheduled job). Recorded in audit rows. |
| Admission | The decision, before any controller runs, whether a request may proceed (ADR-016). |
| BFF | Backend-for-frontend: the Next.js server process of `frontend/`. It runs the OIDC flow, holds tokens, calls the console API. The browser never calls the backend directly. |
| Console API | The `/v1/console/**` routes, for the BFF only, authenticated by access tokens. Blocked at the public API host by Caddy. |
| Deactivated organization | `organizations.deactivated_at IS NOT NULL`: no console access, all API keys revoked, accepted work still delivered. |
| Invitation | A pending, single-use, expiring offer of a role in an organization to one email address. |
| JWKS | The JSON Web Key Set Keycloak publishes; the backend verifies token signatures with it. |
| Keycloak subject | The `sub` claim: Keycloak's stable user ID; HookRelay's `users.subject`. |
| Membership | `(organization, user, role)`: the only source of a user's authority. |
| OIDC | OpenID Connect. Authorization Code flow with PKCE (S256) is the only flow the dashboard client may use. |
| Permission | A named capability (`ENDPOINT_WRITE`, …) the code checks; roles map to sets of permissions (Section 6). |
| Realm | Keycloak's tenant: one realm `hookrelay` for all dashboard users. The `master` realm is for Keycloak administration only and is never exposed publicly. |
| Selector | An organization or project ID in a console path, honoured only after the membership lookup (D-A09). |
| Tenant context | `com.hookrelay.auth.TenantContext`: the `ProjectIdentity` the existing services read. Console project routes set it from the membership lookup. |

---

## 5. Architecture (all three plans)

### 5.1 Component diagram

```
                         Internet (customers' browsers, customers' servers, Razorpay)
                                     |                    |                     |
                  browser (HTTPS)    |   machine clients  |  Razorpay webhooks  |
                                     v   (X-Api-Key)      v  (HMAC, Phase B)    v
 +--------------------------------------------------------------------------------------------+
 | Azure VM (Ubuntu 24.04, Standard_B2ms, ADR-024)          host nftables (R8.3, extended A.1) |
 |                                                                                            |
 |  +-------------------- caddy (only container with published ports 80/443) -------------+   |
 |  | site app.<domain>  -> frontend:3000 (all paths)                                       |   |
 |  | site api.<domain>  -> backend:8080 (all paths except /v1/console/* -> 404)            |   |
 |  | site auth.<domain> -> keycloak:8080 (/realms/hookrelay/*, /resources/* only; else 404)|   |
 |  +-----------+-----------------------------+------------------------------+-------------+   |
 |              | edge network (internal)     |                              |                 |
 |              v                             v                              v                 |
 |  +-----------------------+   Bearer   +----------------------+  JWKS  +------------------+  |
 |  | frontend (Next.js BFF)|----------->| backend (Spring Boot)|<------>| keycloak         |  |
 |  | session store in RAM  |  /v1/      | API-key admission    | admin  | realm hookrelay  |  |
 |  | tokens server-side    |  console   | + resource server    |  API   | (authentication) |  |
 |  +-----------+-----------+            +----+-----------+-----+  (A.7) +--------+---------+  |
 |              | token endpoint (internal)   | data      | egress (443)          | data       |
 |              +-------------------------------------------------------->        |            |
 |                                            v           v                       v            |
 |                                  +-----------------+  outbound webhooks  +------------+     |
 |                                  | postgres        |  + api.razorpay.com | postgres   |     |
 |                                  | db hookrelay    |  (Phase B)          | db keycloak|     |
 |                                  | db keycloak     |<--------------------+ (same      |     |
 |                                  +-----------------+                       cluster)   |     |
 |                                  | rabbitmq        |                                        |
 |                                  +-----------------+                                        |
 +--------------------------------------------------------------------------------------------+
   Keycloak SMTP egress (kc-egress network, TCP 465 only, D-A25) -> Resend smtp.resend.com:465 (Q-A03, D-A19)
   Browser -> checkout.razorpay.com (Phase B, F.8): card and UPI data never reach HookRelay
```

### 5.2 Trust boundaries

| # | Boundary | What crosses it | Control |
|---|---|---|---|
| TB-1 | Internet → Caddy | all public traffic | TLS (ACME), HSTS, header and body limits, per-site path allowlists, edge rate limiting (ruling X-19), host nftables input policy (R8.3) |
| TB-2 | Browser → BFF | session cookie, form posts, Server Actions | opaque `__Host-` cookie (HttpOnly, Secure, SameSite=Lax), Origin check on every unsafe method, CSP with nonces, no tokens in browser storage, no `NEXT_PUBLIC_*` secrets (F.2) |
| TB-3 | BFF → backend console API | access token (`Authorization: Bearer`) over the internal `edge` network | resource-server validation of signature (RS256 only), `iss`, `aud`, `azp`, `exp`/`nbf`; membership and role per request; three independent controls keep the console off the public API host: Caddy's regular-expression block at `api.<domain>`, Spring Security's `StrictHttpFirewall`, and the backend's raw-URI canonical check for console paths (A.2); beta-only internal cleartext risk D-A18 |
| TB-4 | BFF → Keycloak token endpoint | authorization code, PKCE verifier, client secret, refresh token | confidential client authenticated with `client_secret_basic` (D-A15), PKCE S256 required, `state` and `nonce`, internal network, client secret as a file secret; beta-only internal cleartext risk D-A18 |
| TB-5 | Machine client → backend `/v1` | `X-Api-Key` | unchanged (ADR-011, ADR-016, ADR-022); console paths reject API keys |
| TB-6 | Backend → Keycloak admin API | service-account token | client `hookrelay-backend-admin` with only `manage-users` and `view-users` in realm `hookrelay`; internal network; used only for account deletion (A.7); beta-only internal cleartext risk D-A18 |
| TB-7 | Keycloak and backend → PostgreSQL | SQL | separate databases and roles: `hookrelay` role cannot connect to database `keycloak` and vice versa (A.1) |
| TB-8 | Razorpay → backend webhook (Phase B) | signed JSON | HMAC-SHA256 over the raw body, constant-time comparison, event-ID deduplication, maximum event age (`docs/BILLING_PLAN.md` B.5) |
| TB-9 | Operator → Keycloak admin console | admin credentials | never public: SSH local port forward to the container's `edge` address (A.1); master-realm admin with TOTP |

### 5.3 Host names and routing

D-A14: three site blocks in `deploy/caddy/Caddyfile`, all sharing the existing global options (timeouts, header size, admin off):

| Site | Upstream | Paths served | Paths refused |
|---|---|---|---|
| `{$HOOKRELAY_PUBLIC_HOST}` (existing, API) | `backend:8080` | everything as today | any path matching `^/v1(;[^/]*)?/console(;[^/]*)?(/|$)` → 404 (added by A.2; also catches `;` variants), `/actuator/*` → 404 (existing) |
| `{$HOOKRELAY_AUTH_HOST}` (A.1) | `keycloak:8080` | `/realms/hookrelay/*`, `/resources/*` | everything else → 404, notably `/admin/*`, `/realms/master/*`, `/metrics`, `/health` (Keycloak's reverse-proxy guide: only `/realms/`, `/resources/`, `/.well-known/` and `/lb-check` are meant to be exposed, admin paths internally only; verified 2026-12-04 at https://www.keycloak.org/server/reverseproxy) |
| `{$HOOKRELAY_DASHBOARD_HOST}` (F.3) | `frontend:3000` | everything | — (the Next.js server answers 404 itself) |

One snippets file `deploy/caddy/snippets/edge-hardening.caddy` (created by A.1 from the existing API site's block in `hookrelay-site.caddy`) is imported **once, at the top level** of `Caddyfile` and `Caddyfile.smoke` (`import /etc/caddy/snippets/edge-hardening.caddy`, after the global options block; Caddyfile snippets `(name) { … }` are only valid at the top level, https://caddyserver.com/docs/caddyfile/concepts#snippets). It defines three snippets:
- `(edge-headers)`: `Strict-Transport-Security "max-age=31536000; includeSubDomains"`, `X-Content-Type-Options nosniff`, removal of `Server` and `Via`; it must **not** set `Referrer-Policy`;
- `(edge-proxy-headers)`, used inside each `reverse_proxy`: `header_up` removal of `X-Forwarded-Prefix`, `X-Forwarded-Port`, `X-Forwarded-Ssl`, `X-Real-IP` and `Forwarded` (`X-Forwarded-For`/`X-Forwarded-Proto` stay Caddy's defaults);
- `(edge-log)`: the access log whose filter deletes `X-Api-Key`, `Authorization`, `Proxy-Authorization`, `Cookie`, `Set-Cookie` and `Location`, and replaces the query values `key` (Keycloak's action tokens of password-reset and verification links), `session_code`, `client_data`, `state`, `nonce`, `id_token_hint`, `login_hint` and `code` with `REDACTED` (added after the review of pull request #48; `Location`, `client_data`, `state` and `nonce` after the review of pull request #53, because Keycloak's redirect after the sign-in form carries the authorization code and state). Caddy's error log redacts the same values in the global `log` filter of `deploy/caddy/Caddyfile`.

Which site imports what: the API site and the sign-in (Keycloak) site import all three; the dashboard site (F.3) imports `edge-headers` and `edge-proxy-headers` only and defines its own single `log` block (the same header deletions plus deletion of the `code` and `state` query parameters of `/auth/callback`). `Referrer-Policy` is **per site**, set in each site's own `header` block, never in a snippet:
- API site and sign-in site: `Referrer-Policy: no-referrer` (unchanged for the API).
- Dashboard site: `Referrer-Policy: same-origin`, set by both Caddy and the Next.js server (F.2, F.3). `no-referrer` would make browsers send `Origin: null` on same-origin form POSTs (the Fetch standard serialises the request origin as `null` under that policy for non-CORS requests), so the BFF's strict Origin check would reject its own sign-out form; `same-origin` sends no referrer to Keycloak, Razorpay or any other origin and keeps the real `Origin` on same-origin requests. The dashboard site therefore does not copy the API site's header block.

The dashboard site's own log block (F.3) is the only place that redacts the callback's `code` and `state` query parameters. The dashboard's CSP is set by the Next.js server (nonce per request, F.2), not by Caddy.

### 5.4 Token flow and why the BFF holds the tokens

1. The browser requests `https://app.<domain>/` without a session; the BFF redirects to `/auth/login`.
2. `/auth/login` (BFF route handler) creates a login transaction (random `state`, `nonce`, PKCE `code_verifier`; stored server-side, keyed by a random ID in a short-lived `__Host-hr_login` cookie) and redirects to Keycloak's authorization endpoint at `https://auth.<domain>/realms/hookrelay/protocol/openid-connect/auth` with `response_type=code`, `code_challenge_method=S256`, `scope=openid email profile`.
3. The user signs in at Keycloak (Keycloak's own pages and cookies on `auth.<domain>`; HookRelay never sees the password).
4. Keycloak redirects to `https://app.<domain>/auth/callback?code&state`. The BFF checks `state` against the login transaction, deletes the transaction (single use), exchanges the code at the token endpoint over the internal network (`http://keycloak:8080/realms/hookrelay/protocol/openid-connect/token`) authenticated with `client_secret_basic` (D-A15) and sending the `code_verifier`, validates the ID token (`iss`, `aud`, `nonce`, signature), creates a **new** session ID (prevents session fixation), stores `{access token, refresh token, ID token, expiries, sub}` in the server-side session store and sets the opaque `__Host-hr_session` cookie.
5. Every page render and Server Action of the BFF calls the console API with `Authorization: Bearer <access token>` over the `edge` network (`http://backend:8080/v1/console/...`), refreshing the access token with the refresh token when it has less than 30 seconds left. The credential-bearing internal hops are subject to D-A18; the public TLS boundary remains Caddy.
6. Logout: the BFF deletes the session, then redirects to Keycloak's end-session endpoint with `id_token_hint` and `post_logout_redirect_uri=https://app.<domain>/signed-out`, which is exactly the URI registered in the realm (A.1 H.2; Keycloak compares it exactly, no wildcard).

Why tokens stay on the server: an access token in `localStorage`, `sessionStorage` or a JavaScript-readable cookie is readable by any script that runs in the page (an XSS bug, a compromised dependency); a bearer token is usable from anywhere until it expires. With the BFF, the browser holds only an opaque session ID in an HttpOnly cookie that scripts cannot read and that is useless outside the dashboard origin; the BFF can revoke a session instantly; the backend's console API is not reachable from the Internet (Caddy 404, `StrictHttpFirewall` and the backend's raw-URI canonical check, TB-3). AGENTS.md section 15 additionally forbids privileged tokens in browser bundles and `NEXT_PUBLIC_*` variables. The cost is a stateful BFF; ADR-037 records the single-instance in-memory store and its migration path.

### 5.5 Sessions and CSRF (summary; specification in `docs/FRONTEND_PLAN.md` F.2)

- Session cookie `__Host-hr_session`: 256-bit random value, HttpOnly, Secure, SameSite=Lax, Path=/, no Domain attribute; the store keys sessions by SHA-256 of the value. Idle timeout 30 minutes, absolute lifetime 12 hours (PROPOSED). A new value is issued after every login (fixation).
- CSRF: every state-changing request to the BFF is a POST/PATCH/DELETE Server Action or route handler. Next.js Server Actions accept only POST and compare `Origin` with `Host` (verified 2026-12-04, https://nextjs.org/docs/app/guides/data-security "Allowed origins"), but a missing or `null` Origin is not rejected by that check, so the BFF does not rely on it: `proxy.ts` applies an exact Origin check to every unsafe method (Server Actions and route handlers alike) and rejects with 403 unless `Origin` is present, is not `null` and equals the configured dashboard origin exactly, and `Sec-Fetch-Site`, when present, is `same-origin`; `null` is never allowlisted. This works for plain HTML form posts only because the dashboard sends `Referrer-Policy: same-origin` (Section 5.3). SameSite=Lax keeps the cookie off cross-site subrequests and cross-site POSTs. Specification: `docs/FRONTEND_PLAN.md` F.2.
- The backend is not exposed to CSRF on the console API: it authenticates only the `Authorization` header, never a cookie.

### 5.6 Authorization model

```
access token (sub) --> users (subject) --> organization_memberships (role) --> organizations (not deactivated)
                                                                              --> projects (organization_id)
```

- **Authentication** (who): Keycloak; the backend trusts a token only after the checks of A.2.
- **Authorization** (what): `organization_memberships.role` → permission set (Section 6). Checked on every console request, with no role cached across requests, so a removed member or a lowered role takes effect on the next request (the access token may live for 5 minutes but carries no role).
- **Tenant derivation** (D-A09): `ConsoleAccessService.authorizeOrganization(userId, organizationId, permission)` and `authorizeProject(userId, projectId, permission)` run one tenant-scoped SQL statement each, for example

  ```sql
  SELECT p.organization_id, p.id AS project_id, m.role
  FROM projects p
  JOIN organizations o ON o.id = p.organization_id AND o.deactivated_at IS NULL
  JOIN organization_memberships m ON m.organization_id = p.organization_id AND m.user_id = ?
  WHERE p.id = ?
  ```

  No row → 404 (`about:blank`, detail "Project not found"); a row without the permission → 403 (`urn:hookrelay:problem:insufficient-role`). The returned IDs, not the path value, are what later statements bind; for project routes the interceptor sets `TenantContext` to `ProjectIdentity(organizationId, projectId, null)` (since A.5 `ProjectIdentity(organizationId, projectId, new UserActor(userId))`: the actor is explicit, never null) plus a `ConsoleContext` with the user and role, so the existing services (which read `TenantContext.require().projectId()`) run unchanged.
- **Coexistence with API keys**: a path under `/v1/console/` never consults `X-Api-Key` (the admission filter passes it to the Spring Security chain); every other path never consults `Authorization` (the console chain does not match it). An API key keeps full access to its one project, as today. A user's console access to the same project is limited by the user's role. There is no way to exchange one credential for the other except the console's API-key creation (A.5), which requires `API_KEY_MANAGE`.
- **Default deny**: a controller method mapped under `/v1/console/**` without a `@ConsolePermission` annotation fails application startup (A.3, `ConsolePermissionCoverageValidator`), so a new route cannot be added without an explicit permission.
- **Re-check under the lock** (ADR-030 general rule): the interceptor's membership check runs before the mutation's transaction, so a deactivation (A.7) can commit in between. Every console mutation's **first organization lock** therefore is `SELECT 1 FROM organizations WHERE id = ? AND deactivated_at IS NULL FOR NO KEY UPDATE`; no row → 404 (`about:blank`, "Organization not found"), and the actor's membership and role are re-read inside the same transaction. This applies to every mutation in A.3 to A.7 and to the mirrored mutations of A.6 (through `ConsoleMutationGuard.lockActiveOrganization(organizationId)`, called first inside the service transaction or, for the reused machine services of A.6, inside the listener call that precedes the row change — see A.6 D). Per-user operations (organization creation, invitation acceptance, account deletion) lock the user row first and then the organization row with the same predicate (lock order of A.3 E).
- **Row-lock mode.** Explicit locks on `organizations`, `projects` and `users` rows are taken `FOR NO KEY UPDATE`, never `FOR UPDATE`: those rows are referenced by foreign keys on the ingestion and console paths (`events`, `endpoints`, `api_keys`, `deliveries` and the outbox reference `projects`; `projects`, memberships, invitations and audit rows reference `organizations`; audit and limiter rows reference `users`), and PostgreSQL's foreign-key check takes `FOR KEY SHARE` on the referenced row, which conflicts with `FOR UPDATE` but not with `FOR NO KEY UPDATE` (row-level lock conflict table, https://www.postgresql.org/docs/current/explicit-locking.html#LOCKING-ROWS). `FOR NO KEY UPDATE` still conflicts with itself, so console mutations remain serialized per organization; no step deletes these rows. One statement takes `FOR UPDATE` **implicitly**: PostgreSQL takes it for an `UPDATE` that changes a column covered by a non-partial, non-expression unique index (same documentation), and `projects.name` is part of V1's `UNIQUE (organization_id, name, environment)`, so A.5's project rename briefly blocks that project's foreign-key checks (event ingestion and fan-out) until it commits; accepted, because renames are rare and A.5 keeps the rename transaction to the guard lock, the single `UPDATE` and the audit insert. No other planned `UPDATE` changes a uniquely indexed column (`organizations.deactivated_at`, `organizations.name` and the `users` profile columns are not in a unique index; the `users` upsert never changes `subject`). Phase B keeps the same mode: organization row, then `billing_accounts … FOR NO KEY UPDATE` (`docs/BILLING_PLAN.md`). Rows that a mutation deletes or that nothing references (membership rows, invitation rows) keep `FOR UPDATE`.
- **Combined order, including quotas** (A.8): (1) the action-limit row, charged in its own statement committed **before** the transaction only for the two charge-on-attempt actions (`invitation-accept`, `checkout-start`), and as the first statement **inside** the transaction for every other action (charge-on-success: charged only when the operation commits), which includes Phase B's `spend-cap-change`, `trial-start`, `subscription-cancel` and `plan-change` (A.8 is the reference for this rule; `docs/BILLING_PLAN.md` follows it); (2) the user row, for per-user operations; (3) normalized-address SHA-256 advisory lock for invite creation and verified-email account deletion (A.4/A.7); (4) the organization row (`deactivated_at IS NULL FOR NO KEY UPDATE`), the first lock on tenant data; (5) membership, project and, from Phase B, `billing_accounts` rows. The limiter's row belongs to its own table (`console_action_limits`) and is never locked together with tenant rows in the opposite order.
- **Request-scoped context** (D-A17): `ConsoleContext`, the console's `TenantContext` and MDC `userId` live only for one request and are cleared by `RequestContextCleanupFilter` in a `finally` block (A.2 H.1).

### 5.7 Audit log

`organization_audit_events` (A.3) records every console mutation in the mutation's own transaction: organization created/renamed/deactivated, membership added/role changed/removed, invitation created/revoked/accepted, project created/renamed, API key created/revoked, endpoint and subscription changes made through the console, replays started through the console, user deleted, and (Phase B) billing account and subscription changes. Columns: organization, optional project, actor type and user, action, target type and ID, a bounded `details` JSON object (at most 2,048 bytes; never secrets, tokens, raw keys, payloads or email bodies), request ID, time. Rows are append-only (a trigger rejects UPDATE and DELETE except the retention purge, which sets `hookrelay.audit_purge = 'on'` for its transaction). Owners and admins read the log through the console API (keyset pages). Machine (API-key) mutations keep their existing audit tables (`endpoint_audit_events`, `delivery_replay_audit_events`) unchanged.

### 5.8 API-key management under organizations and projects

Today an operator inserts `api_keys` rows by SQL. After A.5, a user with `API_KEY_MANAGE` on a project creates a key through the console: the backend generates `hr_live_<prefix>_<secret>` (12-character alphanumeric prefix, 43-character base64url secret from 32 bytes of `SecureRandom`), stores only `SHA-256(raw key)` in `api_keys.key_hash` (the existing hash, ADR-011), returns the raw key once in the 201 response, and records `created_by_user_id`. Listing returns metadata only (name, prefix, created, last used, revoked). Revocation sets `revoked_at` and `revoked_by_user_id`; the existing per-request `revoked_at IS NULL` predicate makes it effective on the next request. The operator SQL path remains for break-glass (runbook `api-key-compromise.md`). A per-project limit of active keys applies (PROPOSED 20).

### 5.9 Problem types introduced by the product plans

| `type` | Status | Used by | Meaning |
|---|---|---|---|
| `urn:hookrelay:problem:console-authentication-required` | 401 | A.2 | missing, malformed, expired or rejected bearer token on `/v1/console/**` |
| `urn:hookrelay:problem:email-not-verified` | 403 | A.2 | the resolved user's `email_verified` is not `true` (all console routes except `GET /v1/console/me` and `DELETE /v1/console/me`) |
| `urn:hookrelay:problem:insufficient-role` | 403 | A.3 | member without the permission |
| `urn:hookrelay:problem:last-owner` | 409 | A.3, A.7 | the change would leave an organization without an owner |
| `urn:hookrelay:problem:organization-limit-reached` | 409 | A.3 | user owns the maximum number of organizations |
| `urn:hookrelay:problem:invitation-invalid` | 404 | A.4 | token unknown, expired, revoked or already used (one answer for all four, no oracle) |
| `urn:hookrelay:problem:invitation-email-mismatch` | 403 | A.4 | the accepting user's verified email differs from the invited email |
| `urn:hookrelay:problem:already-member` | 409 | A.4 | invitee is already a member |
| `urn:hookrelay:problem:invitation-address-unavailable` | 409 | A.4 | a user with that verified email is currently in `DELETION_PENDING` |
| `urn:hookrelay:problem:api-key-limit-reached` | 409 | A.5 | project has the maximum number of active keys |
| `urn:hookrelay:problem:console-rate-limited` | 429 | A.8 | user or action quota exceeded (with `Retry-After`) |
| `urn:hookrelay:problem:usage-cap-reached` | 429 | B.3 | free-tier or trial cap reached for the period (`docs/BILLING_PLAN.md`) |
| `urn:hookrelay:problem:spend-cap-reached` | 429 | B.3 | paid organization's spend cap reached |
| `urn:hookrelay:problem:billing-state-conflict` | 409 | B.3, B.5, B.6 (and A.7's deactivation through B.6) | billing operation not legal in the current billing state |
| `urn:hookrelay:problem:webhook-signature-invalid` | 401 | B.5 | Razorpay webhook signature missing or wrong |

Every problem keeps the existing shape (`type`, `title`, `status`, `detail`, `timestamp`; `docs/openapi.yaml` header) and is built by the existing `Problems`/`ProblemResponseWriter` helpers extended with a `type` parameter (A.2). Details are fixed sentences; they never echo request content.

### 5.10 Containers, networks and the memory budget on Standard_B2s_v2 (8 GiB)

Updated 2026-12-12 for ADR-040 (monitoring on every host). The beta and the staging host are both
`Standard_B2s_v2` (2 vCPU, 8 GiB = 8,192 MiB; R8.3a replaced the end-of-life `Standard_B2ms` of the
first version of this table), and both run the same `deploy/compose.prod.yml`, so the two columns
differ only in the staging host's Alertmanager mode (`compose.alert-private.yml`: no email network,
no SMTP secret, the same limit). `scripts/verify-compose-prod.py` (rule `memory-budget`) fails when
the limits exceed 8,192 minus 1,536 MiB.

| Service | Networks (fixed IPv4) | Memory limit, beta | Memory limit, staging | CPU limit | Source |
|---|---|---|---|---|---|
| caddy | ingress .10 (172.27.0.0/24), edge .10 (172.30.0.0/24) | 256 MiB | 256 MiB | 0.50 (since 2026-12-16, CVE-2026-97044) | R8.3 |
| backend | edge .20, data .20 (172.29.0.0/24), egress .20 (172.28.0.0/24) | 1,536 MiB | 1,536 MiB | none | R8.3 |
| postgres | data .10, backup .10 (172.31.0.0/24) | 1,280 MiB (raised for the keycloak database in A.1) | 1,280 MiB | none | R8.3, A.1 |
| rabbitmq | data .11 | 1,024 MiB | 1,024 MiB | none | R8.3 |
| keycloak | edge .30, data .12, kc-egress .30 (172.32.0.0/24, only with SMTP; off) | 1,024 MiB (PROPOSED; see Q-A05) | 1,024 MiB | none | A.1 |
| frontend | edge .40 | 512 MiB | 512 MiB | none | F.3 |
| prometheus | edge .50, data .50, obs .10 (172.33.0.0/24) | 384 MiB | 384 MiB | 0.50 | ADR-040 |
| alertmanager | obs .20; alert-egress .20 (172.34.0.0/24) on the beta host only | 128 MiB | 128 MiB | 0.25 | ADR-040 |
| grafana | obs .30 | 384 MiB | 384 MiB | 0.50 | ADR-040 |
| **Sum of limits** | | **6,528 MiB** | **6,528 MiB** | 1.75 of 2 vCPU (monitoring and Caddy) | |
| **Left outside the limits** | | **1,664 MiB** for the kernel, page cache, Docker, containerd shims, sshd and the JVMs' memory outside their limits' accounting (at least 1,536 MiB is required) | **1,664 MiB** | | |

Arithmetic: 256 + 1,536 + 1,280 + 1,024 + 1,024 + 512 = 5,632 MiB before ADR-040, plus 384 + 128 +
384 = 896 MiB of monitoring, gives 6,528 MiB; 8,192 - 6,528 = 1,664 MiB. The limits are ceilings,
not measured use. Samples on 2026-12-12 (local Docker Engine 29.9.3, two live smoke runs, one
`docker stats` sample each, which the smoke prints together with the limits the engine applied):
Prometheus 49 to 118 MiB, Alertmanager 19 to 31 MiB, Grafana 156 to 284 MiB (every data source but
Prometheus disabled), so Grafana's 384 MiB has the least room. G-A4 of the R9.2 game day measures the real headroom under load (at least 512 MiB
`available`). The CPU limits apply to the monitoring services and Caddy: on a burstable host
with a 40 % base, they keep Prometheus's compaction, Grafana's queries and Alertmanager's
notifications from spending the credits the application needs, and Caddy's half CPU (2026-12-16)
confines a CPU-exhaustion attack on the TLS handshake (CVE-2026-97044, `docs/dependency-review.md`,
"Image advisories of 2026-12-16") to the edge. If G-A4 finds less than 512 MiB of
headroom, reduce in this order: follow Q-A05 for Keycloak (1,024 MiB is above its measured use);
Prometheus to 256 MiB, keeping 15 days but measuring its head memory first; Grafana only after
measuring it under use (284 MiB was sampled during the smoke's queries). Moving the monitoring off the host, or to `Standard_B4s_v2`,
is the step after that (quota: deploy/azure/README.md).

Keycloak's own sizing guide (verified 2026-12-04, https://www.keycloak.org/high-availability/single-cluster/concepts-memory-and-cpu-sizing) states a base of 1,250 MB with realm caches and 10,000 cached sessions, a recommended limit of 1,360 MB, 70 % of the container limit as heap and about 300 MB non-heap. A beta with far fewer sessions should fit 1,024 MiB; A.1 measures resident memory after a 1,000-login soak and A.9 records it. Q-A05 asks the maintainer to accept the budget or move to Standard_B4ms (R8.3a already names B4ms for measurement windows) or to run the observability profile elsewhere.

### 5.11 Package map and allowed dependency direction

The console spans several feature packages. To keep the package-direction rule of the X-09 follow-up (maintainer decision 2026-12-03, `docs/testing.md` "Import hygiene") satisfiable, the plan fixes these edges:

| Package | Contents | May depend on | Must not depend on |
|---|---|---|---|
| `com.hookrelay.console` (new leaf, A.2/A.3) | `ConsolePermission` (annotation), `Permission`, `Role`, `ConsoleCaller`, `ConsoleContext`, `ConsoleProperties`, `ConsoleMutationGuard`, `ConsoleMembershipQuery` and (A.5) `ConsoleAuditLog` (interfaces), `ConsoleAction` | `common`, JDK, Spring | any feature package |
| `auth` (incl. `auth.console`, `auth.user`, `auth.apikey`, `auth.keycloak`) | token validation, users, API-key management, Keycloak admin client, `OrganizationOffboardingPort` (interface declared in `auth.user`) | `console`, `common`, `api` (exception handler location) | `organization`, `endpoint`, `delivery` |
| `organization` | organizations, memberships, invitations, audit, `ConsolePermissionInterceptor`, `ConsoleAccessService`, implementations of `OrganizationOffboardingPort`, `ConsoleMutationGuard`, `ConsoleMembershipQuery`, `EndpointMutationListener` and `DeliveryMutationListener` | `console`, `auth`, `project`, `endpoint.application` (listener interfaces only), `delivery.application` (listener interfaces only), `common` | — |
| `project` | projects | `console`, `auth` (for `TenantContext`/`Actor`), `common` | `organization` |
| `endpoint`, `delivery`, `event` (existing) | existing services; console controllers; `EndpointMutationListener` / `DeliveryMutationListener` interfaces with no-op defaults | `console`, `auth`, `common` (as today) | `organization` |

Consequences: `ConsoleContext` stores `Role` from `console`, not from `organization`; `auth.user.UserOffboardingService` calls `OrganizationOffboardingPort` (implemented in `organization.application.OrganizationOffboardingAdapter`) to lock organizations and apply the last-owner rule (the X-09/R4.2 hooks pattern); `endpoint`/`delivery`/`event` console controllers import only `console.ConsolePermission`. The package-direction rule (or, until it exists, an ArchUnit-free test in `verifyImportHygiene` style that greps imports) encodes exactly the "must not depend on" column; A.2 and A.3 add the rows they create.

---

## 6. Roles, permissions and the endpoint permission matrix

### 6.1 Permissions (`com.hookrelay.console.Permission`, Section 5.11)

`ORG_READ`, `ORG_UPDATE`, `ORG_DEACTIVATE`, `MEMBER_READ`, `MEMBER_MANAGE`, `INVITATION_MANAGE`, `AUDIT_READ`, `PROJECT_READ`, `PROJECT_MANAGE`, `API_KEY_READ`, `API_KEY_MANAGE`, `ENDPOINT_READ`, `ENDPOINT_WRITE`, `EVENT_READ`, `DELIVERY_READ`, `DELIVERY_REPLAY`, `USAGE_READ` (Phase B), `BILLING_READ` (Phase B), `BILLING_MANAGE` (Phase B).

### 6.2 Role → permission matrix (`com.hookrelay.console.Role`, Section 5.11)

| Permission | owner | admin | developer | viewer |
|---|---|---|---|---|
| ORG_READ | yes | yes | yes | yes |
| ORG_UPDATE (rename) | yes | yes | no | no |
| ORG_DEACTIVATE | yes | no | no | no |
| MEMBER_READ | yes | yes | yes | yes |
| MEMBER_MANAGE (change role, remove) | yes (any member, any role) | yes, only members whose role is developer or viewer, and only to developer or viewer | no | no |
| INVITATION_MANAGE (create, list, revoke) | yes (any role) | yes (developer, viewer only) | no | no |
| AUDIT_READ | yes | yes | no | no |
| PROJECT_READ | yes | yes | yes | yes |
| PROJECT_MANAGE (create, rename) | yes | yes | no | no |
| API_KEY_READ (metadata only) | yes | yes | yes | yes |
| API_KEY_MANAGE (create, revoke) | yes | yes | yes | no |
| ENDPOINT_READ (incl. subscriptions) | yes | yes | yes | yes |
| ENDPOINT_WRITE (create, update, enable, disable, delete, rotate secret, subscribe, unsubscribe) | yes | yes | yes | no |
| EVENT_READ | yes | yes | yes | yes |
| DELIVERY_READ (deliveries, attempts, cycles) | yes | yes | yes | yes |
| DELIVERY_REPLAY | yes | yes | yes | no |
| USAGE_READ (B.2) | yes | yes | yes | yes |
| BILLING_READ (B.1) | yes | yes | no | no |
| BILLING_MANAGE (B.5, B.6: subscribe, change plan, cancel, spend cap, trial) | yes | no | no | no |

**Rank rule for membership changes** (`Role.rank()`: owner 4, admin 3, developer 2, viewer 1). An actor may change or remove a target membership, or create an invitation, only when: the actor is an owner; or the actor is an admin, the target's current role rank is below 3 and the new role rank is below 3. Every change is additionally subject to the last-owner invariant. Granting `owner` is an owner-only action (ownership transfer = owner promotes another member to owner, then optionally lowers their own role).

**Self rule** (actor = target; replaces the rank rule for self-changes): any member may **lower** their own role to any lower role and may **remove** their own membership (leave); **raising** one's own role is always 403; an unchanged role is a 200 no-op; the last-owner invariant applies (a sole owner can neither lower their role nor leave: 409). Self-changes need only membership (`MEMBER_READ`), not `MEMBER_MANAGE`. The complete self table that `RoleChangePolicyTest` restates:

| Actor's current role | → owner | → admin | → developer | → viewer | leave |
|---|---|---|---|---|---|
| owner | 200 no-op | allowed (409 if sole owner) | allowed (409 if sole owner) | allowed (409 if sole owner) | allowed (409 if sole owner) |
| admin | 403 | 200 no-op | allowed | allowed | allowed |
| developer | 403 | 403 | 200 no-op | allowed | allowed |
| viewer | 403 | 403 | 403 | 200 no-op | allowed |

For actor ≠ target the rank rule above applies; `RoleChangePolicyTest` enumerates all 4 (actor) × 4 (target current) × 4 (target new) other-combinations from the rank rule and the 4 × 5 self-combinations from this table.

### 6.3 Endpoint inventory and required permission

Existing machine routes (unchanged; authorization = "the API key's project", no role):

| Method and path | Credential | Authorization |
|---|---|---|
| `POST /v1/events`, `GET /v1/events/{eventId}`, `GET /v1/events/{eventId}/deliveries` | `X-Api-Key` | key's project (ADR-005) |
| `GET/POST /v1/endpoints`, `GET/PATCH/DELETE /v1/endpoints/{endpointId}`, `POST .../enable`, `POST .../disable`, `POST .../rotate-secret`, `PUT/DELETE .../subscriptions/{eventType}`, `GET .../subscriptions` | `X-Api-Key` | key's project |
| `GET /v1/deliveries`, `GET /v1/deliveries/{deliveryId}`, `GET .../attempts`, `GET .../cycles`, `POST .../replay` | `X-Api-Key` | key's project |
| `POST /v1/billing/razorpay/webhooks` (B.5) | Razorpay HMAC | signature (no tenant until the payload is matched to a billing account) |

Console routes (all: `Authorization: Bearer`, `Cache-Control: no-store` on every response, blocked at the public API host):

| Method and path | Step | Permission | Scope selector |
|---|---|---|---|
| `GET /v1/console/me` | A.2 | authenticated (email verification not required) | user |
| `DELETE /v1/console/me` | A.7 | authenticated (`@AllowUnverifiedEmail`: a user who never verified can still delete the account) | user |
| `GET /v1/console/organizations` | A.3 | authenticated, verified email | user's memberships |
| `POST /v1/console/organizations` | A.3 | authenticated, verified email (creator becomes owner) | — |
| `GET /v1/console/organizations/{organizationId}` | A.3 | ORG_READ | organization |
| `PATCH /v1/console/organizations/{organizationId}` | A.3 | ORG_UPDATE | organization |
| `POST /v1/console/organizations/{organizationId}/deactivate` | A.7 | ORG_DEACTIVATE | organization |
| `GET /v1/console/organizations/{organizationId}/members` | A.3 | MEMBER_READ | organization |
| `PATCH /v1/console/organizations/{organizationId}/members/{userId}` | A.3 | annotated `MEMBER_READ`; `MembershipService.changeRole` requires `MEMBER_MANAGE` + rank rule when `userId` ≠ caller, the self rule otherwise | organization |
| `DELETE /v1/console/organizations/{organizationId}/members/{userId}` | A.3 | annotated `MEMBER_READ` (any member passes the interceptor); `MembershipService.remove` then requires `MEMBER_MANAGE` + rank rule when `userId` ≠ caller (self-leave needs only membership) | organization |
| `GET /v1/console/organizations/{organizationId}/audit-events` | A.3 | AUDIT_READ | organization |
| `GET/POST /v1/console/organizations/{organizationId}/invitations` | A.4 | INVITATION_MANAGE (+ rank rule on POST) | organization |
| `DELETE /v1/console/organizations/{organizationId}/invitations/{invitationId}` | A.4 | INVITATION_MANAGE | organization |
| `POST /v1/console/invitations/accept` | A.4 | authenticated, verified email matching | invitation token |
| `GET/POST /v1/console/organizations/{organizationId}/projects` | A.5 | PROJECT_READ / PROJECT_MANAGE | organization |
| `GET/PATCH /v1/console/projects/{projectId}` | A.5 | PROJECT_READ / PROJECT_MANAGE | project |
| `GET/POST /v1/console/projects/{projectId}/api-keys` | A.5 | API_KEY_READ / API_KEY_MANAGE | project |
| `DELETE /v1/console/projects/{projectId}/api-keys/{apiKeyId}` | A.5 | API_KEY_MANAGE | project |
| `GET/POST /v1/console/projects/{projectId}/endpoints` | A.6 | ENDPOINT_READ / ENDPOINT_WRITE | project |
| `GET/PATCH/DELETE /v1/console/projects/{projectId}/endpoints/{endpointId}` | A.6 | ENDPOINT_READ / ENDPOINT_WRITE | project |
| `POST /v1/console/projects/{projectId}/endpoints/{endpointId}/{enable,disable,rotate-secret}` | A.6 | ENDPOINT_WRITE | project |
| `GET /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions` | A.6 | ENDPOINT_READ | project |
| `PUT/DELETE /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions/{eventType}` | A.6 | ENDPOINT_WRITE | project |
| `GET /v1/console/projects/{projectId}/events/{eventId}` | A.6 | EVENT_READ | project |
| `GET /v1/console/projects/{projectId}/events/{eventId}/deliveries` | A.6 | DELIVERY_READ | project |
| `GET /v1/console/projects/{projectId}/deliveries` (+ `/{deliveryId}`, `/attempts`, `/cycles`) | A.6 | DELIVERY_READ | project |
| `POST /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay` | A.6 | DELIVERY_REPLAY | project |
| `GET /v1/console/organizations/{organizationId}/usage` | B.2 | USAGE_READ | organization |
| `GET /v1/console/organizations/{organizationId}/billing`, `…/billing/plans` | B.1 | BILLING_READ (the `BillingAccount` response carries `pendingSubscription {status, startAt} \| null`, which F.8 polls) | organization |
| `GET /v1/console/organizations/{organizationId}/billing/notifications` | B.4 | BILLING_READ | organization |
| `GET /v1/console/organizations/{organizationId}/billing/statements` (+ `/{statementId}`) | B.7 | BILLING_READ | organization |
| `PUT /v1/console/organizations/{organizationId}/billing/spend-cap` | B.3 | BILLING_MANAGE | organization |
| `POST /v1/console/organizations/{organizationId}/billing/checkouts`, `GET …/checkouts/{checkoutId}`, `POST …/checkouts/{checkoutId}/verify` | B.5 | BILLING_MANAGE (checkout creation charges the A.8 action quota `checkout-start`) | organization |
| `POST /v1/console/organizations/{organizationId}/billing/trial`, `…/billing/subscription/cancel`, `…/billing/subscription/plan-change` | B.6 | BILLING_MANAGE | organization |

---

## 7. Identity data model

```
users 1---* organization_memberships *---1 organizations 1---* projects 1---* api_keys
  |                                          |                                  (created_by_user_id, revoked_by_user_id -> users)
  |                                          +---* organization_invitations (created_by, accepted_by, revoked_by -> users)
  |                                          +---* organization_audit_events (actor_user_id -> users)
  +-- console_request_limits (A.8), console_action_limits (A.8)
delivery_cycles.actor_user_id, delivery_replay_audit_events.actor_user_id -> users (A.5)
```

All new tables use `UUID` keys generated by the application (`UUID.randomUUID()`, as the existing code does), `TIMESTAMPTZ` for instants (database clock `now()` for created/updated times, `clock_timestamp()` where a statement compares against "now" more than once, as `ProjectRateLimiter` does), explicit `CHECK` constraints for every enumerated column, and foreign keys to every referenced row. Emails are stored as given (`email`, at most 320 characters) and lower-cased (`email_normalized`); no `citext` extension (the application role cannot create extensions).

---

## 8. Configuration summary (Phase A)

Every key below is added to `application.yml` (base, with the default shown) and to `docs/configuration.md` (R8.1's environment matrix). "Secret" keys are read from Compose file secrets through the `prod` profile's configtree import (`/run/secrets/<property name>`, R8.1/R8.3/R8.4) and never from environment variables in `deploy/**`.

Rule labels in the `prod` column are symbolic (Section 0, "Configuration-guard rules"): the rules *CFG-AUTH-OIDC*, *CFG-AUTH-DASHBOARD-URL* and *CFG-AUTH-KEYCLOAK-ADMIN* take the next free CFG numbers at implementation (CFG-14 onward at the time of writing, in that order; `remediation/phase8` uses CFG-01 to CFG-13), before `docs/BILLING_PLAN.md`'s rules.

| Key | Type | Default | Unit | Env var | Secret | `prod` rule (new `ProductionConfigurationGuard` rule) | Step |
|---|---|---|---|---|---|---|---|
| `hookrelay.console.enabled` | boolean | `false` | — | `HOOKRELAY_CONSOLE_ENABLED` | no | must be set explicitly to `true` or `false` (no default in `application-prod.yml`; added to the existing CFG-10 list of booleans that must be set) | A.2 |
| `hookrelay.console.oidc.issuer` | URI | empty | — | `HOOKRELAY_OIDC_ISSUER` | no | rule *CFG-AUTH-OIDC*: when console enabled, non-blank and `https://` | A.2 |
| `hookrelay.console.oidc.jwks-uri` | URI | empty | — | `HOOKRELAY_OIDC_JWKS_URI` | no | rule *CFG-AUTH-OIDC*: when console enabled, non-blank; `http://` allowed only for an internal service name (one label starting with a letter, such as `keycloak-edge`; never `localhost` or an IP literal) | A.2 |
| `hookrelay.console.oidc.audience` | string | `hookrelay-api` | — | `HOOKRELAY_OIDC_AUDIENCE` | no | non-blank | A.2 |
| `hookrelay.console.oidc.authorized-party` | string | `hookrelay-dashboard` | — | `HOOKRELAY_OIDC_AUTHORIZED_PARTY` | no | non-blank | A.2 |
| `hookrelay.console.oidc.clock-skew` | duration | `30s` | seconds | — | no | 0 to 120 s | A.2 |
| `hookrelay.console.oidc.jwks-connect-timeout` / `jwks-read-timeout` | duration | `2s` / `2s` | seconds | — | no | 100 ms to 10 s | A.2 |
| `hookrelay.console.oidc.jwks-cache-ttl` | duration | `5m` (PROPOSED) | minutes | — | no | binding: 1 s to 1 h and strictly greater than `jwks-min-refetch-interval` (Nimbus `JWKSourceBuilder.build()` throws otherwise); `prod` (CFG-AUTH-OIDC): at least 1 min | A.2 |
| `hookrelay.console.oidc.jwks-min-refetch-interval` | duration | `30s` (PROPOSED) | seconds | — | no | binding: 500 ms to 5 min and strictly less than `jwks-cache-ttl`; `prod` (CFG-AUTH-OIDC): at least 5 s. Nimbus semantics: at most **two** JWKS fetches per interval (one spare for key rotation) | A.2 |
| `hookrelay.console.oidc.jwks-outage-tolerance` | duration | `1h` (PROPOSED) | minutes | — | no | 1 min to 6 h (always on; Nimbus `outageTolerant(long)` with 0 would enable the wrapper with a zero time-to-live rather than disable it, so 0 is not accepted) | A.2 |
| `hookrelay.console.organizations.max-owned-per-user` | int | `5` (**APPROVED 2026-12-05**) | count | — | no | 1 to 100 | A.3 |
| `hookrelay.console.invitations.ttl` | duration | `7d` (**APPROVED 2026-12-05**) | days | — | no | 1 h to 30 d | A.4 |
| `hookrelay.console.invitations.max-pending-per-organization` | int | `50` (**APPROVED 2026-12-05**) | count | — | no | 1 to 1,000 | A.4 |
| `hookrelay.console.dashboard-base-url` | URI | `http://localhost:3001` (the local dashboard port; Grafana holds 127.0.0.1:3000 locally) | — | `HOOKRELAY_DASHBOARD_BASE_URL` | no | rule *CFG-AUTH-DASHBOARD-URL*: `https://` when console enabled | A.4 |
| `hookrelay.console.api-keys.max-active-per-project` | int | `20` (**APPROVED 2026-12-05**) | count | — | no | 1 to 1,000 | A.5 |
| `hookrelay.console.projects.max-per-organization` | int | `20` (**APPROVED 2026-12-05**; replaced by plan limits in B.1) | count | — | no | 1 to 1,000 | A.5 |
| `hookrelay.console.memberships.max-per-user` | int | `100` (**APPROVED 2026-12-05**) | count | — | no | 1 to 100 (the unpaged organization lists' length; PR #48 review, comment 8) | A.3 |
| `hookrelay.console.keycloak-admin.base-url` | URI | empty | — | `HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL` | no | when console enabled, non-blank | A.7 |
| `hookrelay.console.keycloak-admin.realm` | string | `hookrelay` | — | — | no | non-blank | A.7 |
| `hookrelay.console.keycloak-admin.client-id` | string | `hookrelay-backend-admin` | — | — | no | non-blank | A.7 |
| `hookrelay.console.keycloak-admin.client-secret` | string | empty | — | none (file secret only) | **yes** | rule *CFG-AUTH-KEYCLOAK-ADMIN*: non-blank when console enabled | A.7 |
| `hookrelay.console.offboarding.retry-interval` | duration | `5m` | minutes | — | no | 1 min to 1 h | A.7 |
| `hookrelay.console.rate-limit.requests` / `window-seconds` | int / int | `600` / `60` (PROPOSED; **APPROVED 2026-12-05**, Q-A10) | count / s | `CONSOLE_REQUESTS_PER_WINDOW` / `CONSOLE_REQUEST_WINDOW_SECONDS` | no | 1 to 100,000 / 1 to 3,600 | A.8 |
| `hookrelay.console.rate-limit.actions.<action>.limit` / `.window` | int / duration | Section A.8 table | — | — | no | positive | A.8 |
| `hookrelay.retention.organization-audit-age` | duration | `400d` (**APPROVED 2026-12-05**) | days | — | no | at least 90 d | A.3 |

Compose (`deploy/.env.prod.example`, placeholders only): `HOOKRELAY_AUTH_HOST`, `HOOKRELAY_DASHBOARD_HOST`, `HOOKRELAY_CONSOLE_ENABLED`, `HOOKRELAY_OIDC_ISSUER`, `KEYCLOAK_IMAGE` (digest), `KEYCLOAK_SMTP_ENABLED`. Secrets directory files added by A.1/A.7: `keycloak.conf` (contains `db-password`), `keycloak-db-password`, `keycloak-dashboard-client-secret`, `hookrelay.console.keycloak-admin.client-secret`. R8.4's `render-secrets.sh` gains these names.

---

## 9. Steps A.1 to A.9

Every step uses the same headings: A Objective · B Preconditions · C Existing implementation (verify on the branch before writing) · D Files · E Database · F API · G Configuration and deployment · H Behaviour · I Security controls and abuse cases · J Tests · K Documentation, runbooks and ADR · L Verification commands and PR evidence · M Acceptance criteria · N Risk, rollback and scope. Section N also carries, as in the master plan, an "Alternatives rejected" line where the step makes a design choice and a **completion gate** (PASS / CONDITIONAL PASS / FAIL). Two FAIL conditions apply to every step without being repeated: any existing test weakened or removed (other than the documented D-A16 case in A.2), and a HIGH step merged without its independent review.

---

### Step A.1 — Keycloak in the Compose stacks: pinned image, own database and role, realm as code, auth host behind Caddy, private admin access, backups

**Effort:** M · **Risk:** MEDIUM · **Independent review:** recommended, not required (a second reader reviews the Caddy and nftables changes) · **ADR:** ADR-028

#### A. Objective
Run Keycloak 26.x (one realm `hookrelay`) as a hardened Compose service on the beta VM and in the local stack, reachable from the Internet only for the realm's OIDC and asset paths, with its own PostgreSQL database and least-privilege role, its realm configuration in the repository, its admin console reachable only through an SSH tunnel, its data inside the existing backups, and no effect on the machine API when it is down.

#### B. Preconditions
- Merged: R8.1 (`application-prod.yml`, `ProductionConfigurationGuard`), R8.2 (release workflow, `scripts/check-image-pins.py`, Trivy gate), R8.3 (`deploy/compose.prod.yml`, `deploy/caddy/Caddyfile`, `deploy/caddy/hookrelay-site.caddy`, `deploy/egress/hookrelay-egress.nft`, `deploy/bin/deploy.sh`, `scripts/verify-compose-prod.py`), R8.3a (`deploy/azure/README.md`, `deploy/azure/cloud-init.yaml`), R8.4 (`deploy/bin/render-secrets.sh`), R8.5 (backup scripts and restore drill), R8.6 (runbooks completed).
- Maintainer answers to Q-A02 (host names) and Q-A03 (SMTP provider) recorded in the PR. Without an SMTP provider the step still merges with `KEYCLOAK_SMTP_ENABLED=false` (email verification then cannot complete on the beta, so A.2's verified-email rule blocks console use; acceptable only for staging).

#### C. Existing implementation (verify on the branch before writing)
- `deploy/compose.prod.yml` (R8.3): services `caddy` (ingress .10, edge .10), `backend` (edge .20, data .20, egress .20), `postgres` (data .10, `deploy/postgres/initdb/10-application-role.sh`), `rabbitmq` (data .11); networks `ingress` 172.27.0.0/24, `edge` 172.30.0.0/24 internal, `data` 172.29.0.0/24 internal, `egress` 172.28.0.0/24; secrets from `HOOKRELAY_SECRETS_DIR`.
- `deploy/caddy/Caddyfile`: global options, one site `{$HOOKRELAY_PUBLIC_HOST}` importing `hookrelay-site.caddy`; `Caddyfile.smoke` for CI.
- `deploy/egress/hookrelay-egress.nft`: forward-chain rules keyed on the fixed subnets and the backend's data address.
- `scripts/verify-compose-prod.py`: static checks (only Caddy publishes ports, internal networks, no secret env names, digest pins, hardening) and `--live` smoke.
- `docker-compose.yml` (local): postgres, rabbitmq, backend, observability profile; ports bound to 127.0.0.1.
- No Keycloak material anywhere in the repository.

#### D. Files
Create:
- `deploy/keycloak/Dockerfile` — two-stage optimized build (Keycloak container guide, verified 2026-12-04 at https://www.keycloak.org/server/containers) (since 2026-12-12 the builder also sets `KC_VAULT=file`, D-A22, and the runtime stage edits its own Java trust, D-A21; both stages stay on one base, `scripts/check-image-pins.py`):
  ```dockerfile
  # Keycloak for HookRelay (ADR-028). Build options are persisted in plain text: no secrets here.
  FROM quay.io/keycloak/keycloak:26.8.2@sha256:<multi-platform index digest resolved at implementation> AS builder
  ENV KC_DB=postgres \
      KC_HEALTH_ENABLED=true \
      KC_METRICS_ENABLED=true \
      KC_HTTP_RELATIVE_PATH=/ \
      KC_CACHE=local
  RUN /opt/keycloak/bin/kc.sh build
  FROM quay.io/keycloak/keycloak:26.8.2@sha256:<same digest>
  COPY --from=builder /opt/keycloak/ /opt/keycloak/
  ENTRYPOINT ["/opt/keycloak/bin/kc.sh"]
  ```
  `cache` is a build option (like `db`, `health-enabled` and `metrics-enabled`), so with `start --optimized` it must be set in the builder stage; `local` is the single-node cache (no cluster discovery on the one VM). Version: 26.8.2 is the current release on https://www.keycloak.org/downloads on 2026-12-04 (verified); resolve the digest with `docker buildx imagetools inspect quay.io/keycloak/keycloak:26.8.2` and record it in `docs/stack-versions.md` (keep `scripts/check-stack-versions.py` green; add a Keycloak row and teach the script the new pin if it tracks images).
- `deploy/keycloak/realm/hookrelay-realm.json` — realm import file (content in H.2). Environment-specific values use the tokens `@HOOKRELAY_DASHBOARD_ORIGIN@` and `@HOOKRELAY_AUTH_ORIGIN@`, replaced by `deploy/keycloak/bin/render-realm.py`; the file holds no secret.
- `deploy/keycloak/bin/render-realm.py` — stdlib Python: reads the template and `deploy/.env.prod`, replaces the two tokens, refuses any other `@...@` token, writes `${HOOKRELAY_RUNTIME_DIR}/keycloak-import/hookrelay-realm.json` with mode 0644 (no secrets inside).
- `deploy/keycloak/bin/configure-realm.sh` — idempotent post-start configuration through `kcadm.sh` inside the container (`docker compose exec -T keycloak /opt/keycloak/bin/kcadm.sh <command> --config /tmp/kcadm.config ...` on **every** call: the container is `read_only: true`, so `kcadm.sh`'s default `~/.keycloak/kcadm.config` is not writable, and `/tmp` is the tmpfs of G.1; the script deletes `/tmp/kcadm.config` on exit with a `trap`; authenticated with the operator's master-realm admin, password read interactively): sets the client secrets of `hookrelay-dashboard` and `hookrelay-backend-admin` from the secrets directory by piping a JSON document on stdin (`-f -`, never a command-line argument), sets the realm SMTP settings when `KEYCLOAK_SMTP_ENABLED=true` (password from `keycloak-smtp-password`), grants the `hookrelay-backend-admin` service account exactly `realm-management/manage-users` and `realm-management/view-users`, and disables direct-access grants on the realm's built-in `admin-cli` client in realm `hookrelay` (`kcadm.sh update clients/<id> -r hookrelay -s directAccessGrantsEnabled=false`; the import file sets the same value, H.2).
- `deploy/keycloak/changes/README.md` — rule: every later realm change is a reviewed, idempotent `kcadm.sh` script `deploy/keycloak/changes/NNNN-<slug>.sh` plus the matching edit of `hookrelay-realm.json`; the import file is applied only once (Keycloak skips the import when the realm exists; verified 2026-12-04 at https://www.keycloak.org/server/importExport).
- `deploy/postgres/initdb/20-keycloak-database.sh` — for a fresh volume: creates role and database (script in E), following `deploy/postgres/initdb/10-application-role.sh` (R8.3) exactly: `psql --no-psqlrc --set ON_ERROR_STOP=1 … --set password_file="$HOOKRELAY_KEYCLOAK_DB_PASSWORD_FILE" <<'SQL'`, the logging guard, reading the password with a psql backtick `\set` from `:'password_file'`, and `\unset` afterwards (full text in E).
- `deploy/postgres/bin/ensure-keycloak-database.sh` — the same script, idempotent, for an existing volume; run by `deploy/bin/deploy.sh` before `up` (`docker compose exec -T postgres psql --no-psqlrc --set ON_ERROR_STOP=1 -U postgres --set password_file=/run/secrets/keycloak-db-password -f -`).
- `config/keycloak/hookrelay-realm.local.json` — local realm: same settings, redirect URI `http://localhost:3001/auth/callback` and post-logout redirect URI `http://localhost:3001/signed-out` (the local dashboard port; Grafana holds `127.0.0.1:3000` in `docker-compose.yml`), `sslRequired: external` (allows localhost HTTP), registration enabled, SMTP off, `verifyEmail` false only here (documented: local only).
- `deploy/caddy/snippets/edge-hardening.caddy` — the top-level snippet definitions of Section 5.3 (`(edge-headers)`, `(edge-proxy-headers)`, `(edge-log)`), extracted from the existing `hookrelay-site.caddy` block. `Caddyfile` and `Caddyfile.smoke` import it once at the top level by absolute path; `hookrelay-site.caddy` then uses `import edge-headers`, `import edge-log` and `import edge-proxy-headers` instead of its inline copies and keeps its own `Referrer-Policy no-referrer`, with no change in behaviour (`scripts/verify-compose-prod.py`'s existing Caddy assertions keep passing); the sign-in site uses all three, the dashboard site (F.3) the first two.
- `scripts/check-keycloak-realm.py` + `scripts/test_check_keycloak_realm.py` — static realm policy check (rules in J).
- `docs/runbooks/keycloak-operations.md`, `docs/runbooks/keycloak-outage.md` — seven-section schema of `docs/runbooks/README.md`.

Change:
- `deploy/compose.prod.yml` — service `keycloak` (G.1); `postgres` memory limit 1,280 MiB (PROPOSED), secret `keycloak-db-password` and environment `HOOKRELAY_KEYCLOAK_DB_PASSWORD_FILE: /run/secrets/keycloak-db-password` (read by the initdb script, the R8.3 pattern); network `kc-egress` (172.32.0.0/24, bridge `hr-kc-egress`, IPv6 off; corrected 2026-12-05 from 172.31.0.0/24, which R8.5's `backup` network holds) used only when SMTP is enabled (the overlay `deploy/compose.smtp.yml`, added by `deploy.sh` when `KEYCLOAK_SMTP_ENABLED=true`).
- `deploy/caddy/Caddyfile` — top-level `import /etc/caddy/snippets/edge-hardening.caddy`, and site `{$HOOKRELAY_AUTH_HOST}` with `import /etc/caddy/keycloak-site.caddy` (new file, G.2); `Caddyfile.smoke` the same with `tls internal`.
- `deploy/compose.prod.yml` (and the smoke Compose file) `caddy` service — two new read-only bind mounts next to the existing per-file mounts (`./caddy/snippets/edge-hardening.caddy:/etc/caddy/snippets/edge-hardening.caddy:ro`, `./caddy/keycloak-site.caddy:/etc/caddy/keycloak-site.caddy:ro`); F.3 adds `dashboard-site.caddy` the same way.
- `scripts/verify-compose-prod.py` — a static check that runs `caddy validate --adapter caddyfile --config /etc/caddy/Caddyfile.smoke` in the pinned Caddy image (same digest as `compose.prod.yml`, the `deploy/caddy` files mounted at `/etc/caddy`, placeholder host names in the environment), so the snippet structure and imports are proven in CI.
- `deploy/egress/hookrelay-egress.nft` — rules for keycloak's data address, the `kc-egress` subnet and the `from_edge` chain (G.3); `deploy/egress/verify-egress.sh` (R8.3) — new checks (G.3).
- `deploy/bin/deploy.sh` — runs `render-realm.py` and `ensure-keycloak-database.sh` before `up`; post-deploy smoke adds the discovery-document check; prints the Keycloak image digest with the others.
- `deploy/bin/render-secrets.sh` (R8.4) — new secret names and the Keycloak DB password alphabet (G.4); `scripts/verify-compose-prod.py` gains a static check of that alphabet in `render-secrets.sh`.
- `deploy/.env.prod.example` — `HOOKRELAY_AUTH_HOST`, `KEYCLOAK_IMAGE`, `KEYCLOAK_SMTP_ENABLED`, `HOOKRELAY_RUNTIME_DIR` placeholders.
- `.github/workflows/release.yml` (R8.2) — builds `ghcr.io/<owner>/hookrelay-keycloak:<tag>` from `deploy/keycloak/Dockerfile`, Trivy-scans it before push (same gate as the backend image), attaches its digest to `image-digest.txt`.
- `scripts/verify-compose-prod.py` + tests — static and live checks (J).
- R8.5 logical-dump script (path as R8.5 left it, for example `deploy/backup/bin/logical-dump.sh`) — dumps database `keycloak` in addition to `hookrelay`, same encryption and container; restore drill verifies the realm row.
- `docker-compose.yml` (local) — service `keycloak` built from `deploy/keycloak/Dockerfile`, `127.0.0.1:8180:8080`, local realm import, environment `KC_HOSTNAME: http://localhost:8180` and `KC_HOSTNAME_BACKCHANNEL_DYNAMIC: "true"` (so tokens carry `iss=http://localhost:8180/realms/hookrelay` even when the backend and the BFF call `http://keycloak:8080` from containers; without `KC_HOSTNAME` the issuer would follow the calling host and fail the backend's issuer check), local database created by the shell init script `config/postgres/initdb-local/20-keycloak.sh` (a `.sql` init file cannot read an environment variable; the script reads `KEYCLOAK_LOCAL_DB_PASSWORD` from the container environment and uses the same psql pattern as E). Init scripts run only on an empty data directory: for an existing local volume, `config/postgres/bin/ensure-keycloak-local.sh` runs the same script through `docker compose exec`, and `README.md` documents both it and the alternative `docker compose down -v` (destroys local data).
- `.env.example` — `KEYCLOAK_LOCAL_DB_PASSWORD=local_only_change_me` (local only, marked as such).
- `docs/runbooks/README.md` and `scripts/test_verify_observability.py` — the canonical runbook list grows by two (`keycloak-operations.md`, `keycloak-outage.md`) from whatever count R8.6 leaves (21 runbooks plus `README.md` on `remediation/phase8` at the time of writing; R8.5 and R8.6 may add more).
- `docs/architecture.md` — append ADR-028 (K).
- `docs/stack-versions.md`, `deploy/README.md`, `README.md` ("Deployment" pointer, one paragraph).

#### E. Database (PostgreSQL cluster level; no Flyway migration)
Both `20-keycloak-database.sh` (fresh volume, run by the postgres image's initdb as `POSTGRES_USER`) and `ensure-keycloak-database.sh` (existing volume, run by `deploy.sh`) pipe the same script to psql, invoked exactly like R8.3's `10-application-role.sh`: `psql --no-psqlrc --set ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" --set password_file=<path>` with a quoted heredoc (`<<'SQL'`, so the shell expands nothing), where `<path>` is `"$HOOKRELAY_KEYCLOAK_DB_PASSWORD_FILE"` (initdb; the Compose `postgres` service sets it to `/run/secrets/keycloak-db-password`) or `/run/secrets/keycloak-db-password` (ensure script):
```sql
-- Logging guard copied from deploy/postgres/initdb/10-application-role.sh (R8.3). psql interpolates
-- :'keycloak_password' into the statement text as a literal (it is not a bind parameter), so a slow
-- statement (log_min_duration_statement) or a failing one (log_min_error_statement) would otherwise
-- write the password to the server log. These settings apply to this session only.
SET log_statement = 'none';
SET log_min_error_statement = 'panic';
SET log_min_duration_statement = -1;
\set keycloak_password `cat :'password_file'`
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'keycloak') THEN
    CREATE ROLE keycloak LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS
      CONNECTION LIMIT 20;
  END IF;
END
$$;
ALTER ROLE keycloak WITH PASSWORD :'keycloak_password';
\unset keycloak_password
SELECT 'CREATE DATABASE keycloak OWNER keycloak ENCODING ''UTF8'''
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = 'keycloak') \gexec
REVOKE ALL ON DATABASE keycloak FROM PUBLIC;
GRANT CONNECT, TEMPORARY ON DATABASE keycloak TO keycloak;
\connect keycloak
ALTER SCHEMA public OWNER TO keycloak;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
```
The script does not touch database `hookrelay`: R8.3's `10-application-role.sh` already runs `REVOKE ALL ON DATABASE <application database> FROM PUBLIC` and makes the application role its owner, so role `keycloak` cannot connect to it; the application role has no grant on database `keycloak` (whose `PUBLIC` privileges are revoked above), so it cannot connect either (both asserted in J). `ALTER ROLE ... PASSWORD` runs on every deploy so a rotated secret file takes effect. The password value never appears on a command line (psql reads it from the mounted file) and, with the guard, never in the server log; the live smoke asserts the latter (J). The password is generated from `[A-Za-z0-9]` only (G.4), so the psql literal needs no escaping and `keycloak.conf` needs no quoting. Connection budget: Keycloak pool `db-pool-max-size=10` (G.1) plus the backend's 24 and operator sessions stay below PostgreSQL's default `max_connections=100`.

#### F. API
No HookRelay API change. Public Keycloak surface (served through Caddy): `https://<auth host>/realms/hookrelay/.well-known/openid-configuration`, `/realms/hookrelay/protocol/openid-connect/{auth,token,certs,logout,userinfo}`, `/realms/hookrelay/login-actions/*`, `/realms/hookrelay/account/*` (Keycloak account console: profile, password, sessions; account deletion stays disabled, A.7), `/resources/*`.

#### G. Configuration and deployment
**G.1 Compose service** (`deploy/compose.prod.yml`):
```yaml
  keycloak:
    image: ${KEYCLOAK_IMAGE:?set the Keycloak release image by digest from image-digest.txt}
    restart: unless-stopped
    command: ["start", "--optimized", "--import-realm", "--config-file=/run/secrets/keycloak.conf"]
    read_only: true
    tmpfs:
      - /tmp:rw,nosuid,nodev,noexec,size=64m
      - /opt/keycloak/data/tmp:rw,nosuid,nodev,noexec,size=64m
    cap_drop: [ALL]
    security_opt: ["no-new-privileges:true"]
    environment:
      KC_DB_URL: jdbc:postgresql://postgres:5432/keycloak
      KC_DB_USERNAME: keycloak
      KC_DB_POOL_INITIAL_SIZE: "2"
      KC_DB_POOL_MIN_SIZE: "2"
      KC_DB_POOL_MAX_SIZE: "10"
      KC_HOSTNAME: https://${HOOKRELAY_AUTH_HOST:?set the public DNS name of the sign-in host}
      KC_HOSTNAME_ADMIN: http://localhost:8081
      KC_HOSTNAME_STRICT: "true"
      KC_HOSTNAME_BACKCHANNEL_DYNAMIC: "true"
      KC_HTTP_ENABLED: "true"
      KC_HTTP_PORT: "8080"
      KC_PROXY_HEADERS: xforwarded
      KC_LOG_CONSOLE_OUTPUT: json
    secrets:
      - keycloak.conf
    volumes:
      - ${HOOKRELAY_RUNTIME_DIR:?set the runtime directory}/keycloak-import:/opt/keycloak/data/import:ro
    healthcheck:
      test: ["CMD-SHELL", "exec 3<>/dev/tcp/127.0.0.1/9000 && printf 'GET /health/ready HTTP/1.0\\r\\n\\r\\n' >&3 && head -n1 <&3 | grep -q ' 200 '"]
      interval: 15s
      timeout: 3s
      retries: 20
      start_period: 120s
    deploy:
      resources:
        limits:
          memory: 1024m
          pids: 512
    stop_grace_period: 30s
    logging: *logging
    depends_on:
      postgres:
        condition: service_healthy
    networks:
      edge:
        ipv4_address: 172.30.0.30
      data:
        ipv4_address: 172.29.0.12
```
`keycloak.conf` (a Compose file secret rendered by `render-secrets.sh`) contains exactly one line `db-password=<value>`. Keycloak reads options from a configuration file given with `--config-file` (verified 2026-12-04 at https://www.keycloak.org/server/configuration; the KeyStore config source is the documented alternative). **VERIFY AT IMPLEMENTATION** at https://www.keycloak.org/server/configuration and https://www.keycloak.org/server/containers: (1) that `--config-file` works together with `start --optimized`; (2) that the image runs with `read_only: true` given the two tmpfs mounts (start the container and watch for write errors; if Keycloak needs another writable path, add a tmpfs for exactly that path and record it); (3) that `bash` and `/dev/tcp` exist in the image for the health check (`docker run --rm --entrypoint bash <image> -c 'echo ok'`); otherwise use the documented alternative of the guide; (4) that `KC_HOSTNAME_BACKCHANNEL_DYNAMIC=true` lets the BFF and the backend use `http://keycloak:8080` for token, JWKS and admin requests while tokens keep `iss=https://<auth host>/realms/hookrelay` (A.9 asserts it end to end); (5) that `KC_HOSTNAME_ADMIN=http://localhost:8081` serves the admin console through the SSH tunnel of H.4 (https://www.keycloak.org/server/hostname: "If `hostname-admin` is configured, `hostname` must be set to a URL", verified); (6) that `KC_CACHE=local` in the builder stage (D) is the 26.x single-node cache and that `kc.sh show-config` in the built image reports `cache=local` (https://www.keycloak.org/server/caching); build options cannot be changed at `start --optimized`. Caddy gets **no** `depends_on` on Keycloak: the machine API must start and serve when Keycloak is down.

When `KEYCLOAK_SMTP_ENABLED=true`, the overlay `deploy/compose.smtp.yml` adds network `kc-egress` (`ipv4_address: 172.32.0.30`) to the keycloak service; the realm's SMTP host, port, user and TLS mode are set by `configure-realm.sh` from `deploy/.env.prod` (`KEYCLOAK_SMTP_HOST`, `KEYCLOAK_SMTP_PORT`, `KEYCLOAK_SMTP_FROM`, `KEYCLOAK_SMTP_USER`, optional `KEYCLOAK_SMTP_REPLY_TO`). Since 2026-12-12 the relay is Resend's (D-A19): `smtp.resend.com`, 465 (implicit TLS: `ssl=true`, `starttls=false`), pinned with its port in `deploy.sh` and `configure-realm.sh` (D-A23) and the only port the host policy allows (D-A25); user `resend`; sender `no-reply@notify.beta.hook-relay.dev` on the beta and `no-reply@notify.staging.hook-relay.dev` on staging, the environments where `deploy.sh` accepts SMTP (D-A24; production is refused); the sender's display name `senders.fromName` of the brand registry, `brand/brand.json` (marketing step MW.1, 2026-12-16; before, the realm's `displayName`, which the registry's `productName` now fills); "Forgot password" on only with SMTP (D-A20). The password is the vault reference `${vault.smtp-password}`: the overlay mounts the secret `keycloak-smtp-password` as the vault file of the image's file vault (D-A22), so the key is never stored in the realm.

**G.2 Caddy** (`deploy/caddy/keycloak-site.caddy`, imported by absolute path inside the `{$HOOKRELAY_AUTH_HOST}` site block of `Caddyfile` and `Caddyfile.smoke`; the snippets are defined at the top level by `snippets/edge-hardening.caddy`, Section 5.3):
```
import edge-headers
import edge-log
encode zstd gzip
request_body {
	max_size 64KB
}
header {
	Referrer-Policy no-referrer
}
@keycloak_public path /realms/hookrelay/* /resources/*
handle @keycloak_public {
	reverse_proxy 172.30.0.30:8080 {
		import edge-proxy-headers
	}
}
handle {
	respond 404
}
```
`snippets/edge-hardening.caddy` defines, at the top level, `(edge-headers)`, `(edge-proxy-headers)` and `(edge-log)` as listed in Section 5.3 (`edge-log` copied from `hookrelay-site.caddy`'s log filter). The site's own `header { … }` block (here `Referrer-Policy no-referrer`) sits beside the imported one; Caddy applies both `header` directives. Keycloak runs with `KC_PROXY_HEADERS: xforwarded` and sets its own session cookies, so both matter here: a client-supplied `X-Forwarded-Prefix`/`-Port` must not reach Keycloak, and Keycloak's `Set-Cookie` values must not reach the access log. Verify the directive names against the pinned Caddy version's documentation (as R8.3 did; https://caddyserver.com/docs/caddyfile/concepts#snippets, https://caddyserver.com/docs/caddyfile/directives/log#filter); the `caddy validate` static check proves the structure. `/realms/master/*`, `/admin/*`, `/health*`, `/metrics` and `/` fall into the 404 handler.

**G.3 Host policy** (`deploy/egress/hookrelay-egress.nft`). The Phase 8 policy filters bridged traffic: `iifname "hr-edge" jump from_edge`, and `from_edge` accepts only established/related flows and `ip saddr 172.30.0.10 ip daddr 172.30.0.20 tcp dport { 8080, 9090 }` (Caddy → backend), then counts and drops everything else (`counter name "edge_denied" drop`; IPv6 dropped first). Without new rules Caddy → Keycloak, backend → Keycloak (JWKS, admin API) and BFF → Keycloak (token endpoint) would all be dropped on the VM while the CI smoke (no nftables) passes. A.1 therefore adds, before the final drop of `from_edge`:
```
# A.1: Caddy (.10), backend (.20) and frontend (.40, from F.3) reach Keycloak's HTTP listener only.
ip saddr { 172.30.0.10, 172.30.0.20, 172.30.0.40 } ip daddr 172.30.0.30 tcp dport 8080 accept
```
Port 9000 (Keycloak's management interface: health and metrics) is not allowed from any source; the container's own health check uses `127.0.0.1:9000`. `docs/FRONTEND_PLAN.md` F.3 adds the two frontend rules in the same chain (`ip saddr 172.30.0.10 ip daddr 172.30.0.40 tcp dport 3000 accept` for Caddy → frontend and `ip saddr 172.30.0.40 ip daddr 172.30.0.20 tcp dport 8080 accept` for frontend → backend); until F.3 merges the `.40` source address in the A.1 rule matches no container. Data network: from keycloak's data address 172.29.0.12 allow only `172.29.0.10 tcp dport 5432`, drop the rest (mirror of the backend rule). `kc-egress` (172.32.0.0/24): established/related accept, `ip daddr @bogons_v4 drop`, `tcp dport { 465, 587 } accept`, then log and drop; IPv6 from the bridge dropped. `deploy/egress/verify-egress.sh` (R8.3) gains checks run on the host after deploy, written with the script's existing helpers (`reach()` uses bash `/dev/tcp` inside the backend container; `probe_from` starts a throwaway probe container on a network with a chosen source address; `expect_blocked` and `expect_growth edge_denied`; the Caddy image `caddy:2.11.9-alpine` has busybox `wget` but no `curl` or `bash`): allowed — `reach 172.30.0.30 8080` from the backend is `open`, and `docker exec <caddy container> wget -q -T 5 -O- http://172.30.0.30:8080/realms/hookrelay/.well-known/openid-configuration` succeeds; denied — `probe_from "${project}_edge" 172.30.0.99 172.30.0.30:8080 172.30.0.30:9000` is blocked for both targets (the probe address `.99` is not on the allowlist, so even `:8080` must be refused) with `expect_growth edge_denied` by at least 2; and, because a probe from `.99` cannot prove that an **allowlisted** source is refused on `:9000`, `docker exec <caddy container> wget -q -T 5 -O- http://172.30.0.30:9000/health/ready` must time out (exit status non-zero, and `edge_denied` grows by at least 1); once F.3 runs a frontend, the same `wget` from caddy to `172.30.0.40:8080` must time out.

**G.4 Secrets** (`HOOKRELAY_SECRETS_DIR`, rendered by `render-secrets.sh`, root-owned 0700 directory, files 0444 as R8.3 documents): `keycloak.conf`, `keycloak-db-password` (same value as inside `keycloak.conf`; mounted only into postgres; generated as 40 characters drawn from `[A-Za-z0-9]` only, because `keycloak.conf` is parsed by SmallRye/Quarkus configuration, where `${…}` expressions and backslashes are interpreted, and because the psql literal of E must not need escaping; `render-secrets.sh` refuses an existing value that does not match `^[A-Za-z0-9]{32,}$`, and `scripts/verify-compose-prod.py` statically checks that `render-secrets.sh` uses that alphabet for this name), `keycloak-dashboard-client-secret` (32 random bytes, base64url; used by `configure-realm.sh` and by the frontend in F.3), `hookrelay.console.keycloak-admin.client-secret` (used by `configure-realm.sh` and the backend in A.7), `keycloak-smtp-password` (optional). Extend `scripts/verify-compose-prod.py`'s forbidden-environment list with `KC_DB_PASSWORD`, `KC_BOOTSTRAP_ADMIN_PASSWORD`, `KC_SPI_*PASSWORD*` and `KEYCLOAK_ADMIN_PASSWORD`.

#### H. Behaviour
**H.1 Start-up order.** postgres healthy → keycloak (imports the realm on first start only; "If a realm already exists in the server, the import operation is skipped", verified) → `configure-realm.sh` (operator, once after the first start and after each client-secret rotation). The backend does not wait for Keycloak.

**H.2 Realm settings** (`hookrelay-realm.json`; every value checked by `scripts/check-keycloak-realm.py`):
- `realm: hookrelay`, `enabled: true`, `sslRequired: external`, `registrationAllowed: true`, `registrationEmailAsUsername: true`, `loginWithEmailAllowed: true`, `duplicateEmailsAllowed: false`, `verifyEmail: true`, `resetPasswordAllowed: true`, `rememberMe: false`, `editUsernameAllowed: false`. On self-registration (`verifyEmail: true`), Keycloak sets `email_verified: false` until the user confirms their email; on any email change with `UPDATE_EMAIL` and `verifyEmail: true` (`editUsernameAllowed: false` prevents changing the address through username edits), Keycloak keeps the user's **existing** account email unchanged while the new address is pending confirmation and updates the account email (as verified) only after the user confirms the verification link sent to the new address. `UserProvisioningService` (A.2 H.3) syncs updated claims monotonically by token `iat`. **VERIFY AT IMPLEMENTATION** in the Keycloak Server Administration Guide (https://www.keycloak.org/docs/latest/server_admin/index.html) the realm registration (`registrationAllowed`, `registrationEmailAsUsername`, `duplicateEmailsAllowed`), `"Verify email"` (`verifyEmail`), and email-update (`UPDATE_EMAIL` required action / `editUsernameAllowed` / User Profile email attributes) settings of Keycloak 26.8.2 to confirm that self-registered emails carry `email_verified: false` until confirmed and `UPDATE_EMAIL` keeps the existing email active while a replacement address is pending confirmation (never exposing an unconfirmed address with `email_verified: true`).
- `bruteForceProtected: true`, `permanentLockout: false`, `failureFactor: 10`, `waitIncrementSeconds: 60`, `maxFailureWaitSeconds: 900`, `maxDeltaTimeSeconds: 43200` (APPROVED 2026-12-05, Q-A10).
- `passwordPolicy: "length(12) and maxLength(128) and notUsername and notEmail and passwordHistory(3)"` (APPROVED 2026-12-05, Q-A10).
- Token and session lifetimes (APPROVED 2026-12-05, Q-A10): `accessTokenLifespan: 300`, `ssoSessionIdleTimeout: 1800`, `ssoSessionMaxLifespan: 43200`, `revokeRefreshToken: true`, `refreshTokenMaxReuse: 0`, offline access not granted to any client (`offline_access` removed from default roles).
- Client `hookrelay-dashboard`: `publicClient: false`, `clientAuthenticatorType: client-secret` (the BFF sends it as `client_secret_basic`, D-A15), `standardFlowEnabled: true`, `implicitFlowEnabled: false`, `directAccessGrantsEnabled: false`, `serviceAccountsEnabled: false`, `frontchannelLogout: false`, `redirectUris: ["@HOOKRELAY_DASHBOARD_ORIGIN@/auth/callback"]` (exact, no wildcard), `webOrigins: []`, attributes `pkce.code.challenge.method: S256`, `post.logout.redirect.uris: "@HOOKRELAY_DASHBOARD_ORIGIN@/signed-out"` (exactly the URI the BFF sends after logout, `docs/FRONTEND_PLAN.md` F.2; Keycloak compares it exactly), `access.token.lifespan` unset (realm value); `defaultClientScopes: ["basic", "profile", "email"]` (`basic` carries the `sub` mapper for access tokens since Keycloak 25 — verified 2026-12-04 in the upgrading guide, https://www.keycloak.org/docs/latest/upgrading/index.html, "A new default client scope named `basic`"; `openid` is a scope parameter value, not a client scope; `roles` and `web-origins` are omitted because no realm roles and no browser CORS calls are used), `optionalClientScopes: []`; protocol mapper of type `oidc-audience-mapper` named `hookrelay-api-audience` with `included.custom.audience: hookrelay-api`, `access.token.claim: true`, `id.token.claim: false`. No `secret` attribute (set by `configure-realm.sh`).
- Client `hookrelay-backend-admin`: `publicClient: false`, `serviceAccountsEnabled: true`, `standardFlowEnabled: false`, `directAccessGrantsEnabled: false`, `implicitFlowEnabled: false`, no redirect URIs.
- Built-in client `admin-cli` of realm `hookrelay`: `directAccessGrantsEnabled: false` (a new realm's public `admin-cli` allows the password grant; its tokens fail the backend's `azp` check, but it would offer a password-guessing path outside the dashboard flow; brute-force protection still applies). `configure-realm.sh` enforces the same value on an existing realm.
- Required actions enabled: `VERIFY_EMAIL`, `UPDATE_PASSWORD`, `UPDATE_EMAIL` (configured so a replacement email stays pending confirmation while the existing address remains unchanged until the new address is verified), `CONFIGURE_TOTP` (enabled but not default, users opt in); `delete_account` disabled.
- Client policies (D-A15): the built-in profile `oauth-2-1-for-confidential-client` is **not** applied. Keycloak's `keycloak-default-client-profiles.json` defines it with `secure-client-authenticator` (`allowed-client-authenticators: ["client-jwt", "client-x509"]`, which rejects the client secret), `holder-of-key-enforcer` (mTLS-bound tokens) and `secure-redirect-uris-enforcer` in OAuth 2.1 mode (rejects the local `http://localhost` redirect), so it would break the code exchange and every refresh. Instead the realm defines a custom profile `hookrelay-dashboard-profile` with only the executors `pkce-enforcer` (`auto-configure: false`, S256 required), `reject-implicit-grant` and `reject-ropc-grant`, and a policy `hookrelay-dashboard-policy` that applies it to `hookrelay-dashboard` only, through the `client-attributes` condition matching the client attribute `hookrelay.client-policy: dashboard` (set in the import file; no other client carries it). The client attribute `pkce.code.challenge.method: S256` stays as the first, independent control; `scripts/check-keycloak-realm.py` checks both. **VERIFY AT IMPLEMENTATION** the executor and condition provider IDs and their JSON shape in the pinned version (https://www.keycloak.org/docs/latest/server_admin/index.html, "Client Policies"; the default profiles file in the tag's `services/src/main/resources/keycloak-default-client-profiles.json`), and the JSON attribute names for the brute-force, PKCE, audience-mapper and client-policy settings against the realm representation of the pinned version (export a realm configured through the admin console with `kc.sh export --realm hookrelay` and diff) at https://www.keycloak.org/docs-api/latest/rest-api/ ("RealmRepresentation", "ClientRepresentation"). If the custom profile cannot be expressed in the import file, the client attribute alone is the control and the realm check enforces it.

**H.3 Bootstrap administrator.** No bootstrap password in any environment variable. `docs/runbooks/keycloak-operations.md` describes the procedure of the official guide (https://www.keycloak.org/server/bootstrap-admin-recovery, checked 2026-12-04: all Keycloak nodes must be stopped first; the command takes the same options the server starts with, including the database options, and `--optimized` for an optimized image):
1. `docker compose stop keycloak`
2. `docker compose run --rm --no-deps -it keycloak bootstrap-admin user --optimized --config-file=/run/secrets/keycloak.conf --username tmp-admin` (the service's environment supplies `KC_DB_URL` and `KC_DB_USERNAME`; the command prompts for the password on the interactive TTY; nothing is passed on the command line or in the environment)
3. `docker compose start keycloak`, wait for health
4. sign in through the tunnel (H.4), create a named master-realm administrator with TOTP, delete `tmp-admin`.
**VERIFY AT IMPLEMENTATION** the exact option set accepted by `bootstrap-admin user` in the pinned version (`kc.sh bootstrap-admin user --help` inside the image).

**H.4 Admin access.** `ssh -L 8081:172.30.0.30:8080 deploy@<host>` from the operator's machine, then `http://localhost:8081/admin/`. The NSG (R8.3a) still opens only 22 (admin IP), 80 and 443; no port is published; `scripts/verify-compose-prod.py` keeps asserting that only Caddy publishes ports.

**H.5 Keycloak down.** The machine API is unaffected (no dependency). Console requests: the backend's JWKS source (A.2 H.2) serves cached keys for the cache TTL (5 minutes, PROPOSED) and, when a refresh fails, keeps serving the last good key set for the outage-tolerance period (1 hour, PROPOSED); tokens signed with a cached key therefore keep validating until they expire (at most 5 minutes after issue) for up to that hour, and a token with an unknown `kid` fails closed (401). New logins and token refreshes fail at Keycloak, so console use ends within one access-token lifetime of the outage. `docs/runbooks/keycloak-outage.md` covers diagnosis (`docker compose ps keycloak`, `logs`, health on 9000 from inside the container), restart, and the restore path.

**H.6 Backup and restore.** pgBackRest (R8.5) copies the whole cluster, so database `keycloak` is included; the nightly logical dump adds `pg_dump --format=custom --dbname=keycloak`. Restore drill addition: after restoring, `SELECT count(*) FROM realm WHERE name = 'hookrelay'` in database `keycloak` returns 1. Realm signing keys live in the database; restoring it keeps existing sessions' tokens verifiable; re-importing the realm instead (database lost, no backup) creates new keys and signs every user out (documented).

#### I. Security controls and abuse cases
- Admin console, master realm, health and metrics are not reachable from the Internet (Caddy 404; live smoke asserts it).
- Brute-force protection on; password policy; email verification required on the beta.
- PKCE S256 required for the dashboard client (client attribute and custom client profile, D-A15); implicit and password grants off, including on `admin-cli` (realm check script).
- Edge flows limited to Caddy/backend/frontend → Keycloak `:8080` (nft `from_edge`, G.3); port 9000 unreachable from other containers.
- Forwarded headers stripped and credential headers redacted in the sign-in site's access log (shared snippet, G.2).
- The Keycloak database password never reaches the PostgreSQL log (logging guard, E).
- Least privilege: role `keycloak` owns only database `keycloak`; the application role cannot connect to it, and Keycloak cannot connect to `hookrelay` (`psql` checks in J).
- No secret in environment variables, command lines, the realm file or the repository; the realm check script fails on any `secret`, `password` or `credentials` key with a value.
- Keycloak egress limited to TCP 465 (the relay's implicit-TLS port, D-A25) on public addresses; no other outbound path.
- Abuse cases tested: `GET https://<auth host>/admin/master/console/` → 404; `GET /realms/master/.well-known/openid-configuration` → 404; authorization request without `code_challenge` → Keycloak error page (no code issued); authorization request with an unregistered `redirect_uri` → error, no redirect.

#### J. Tests
- Python unit (`scripts/test_check_keycloak_realm.py`): `test_givenRealmWithImplicitFlow_whenChecked_thenViolation`, `test_givenRealmWithoutPkceS256_whenChecked_thenViolation`, `test_givenRealmWithWildcardRedirect_whenChecked_thenViolation`, `test_givenRealmWithClientSecretValue_whenChecked_thenViolation`, `test_givenRealmWithoutBruteForceProtection_whenChecked_thenViolation`, `test_givenRealmWithAccessTokenLifespanAbove300_whenChecked_thenViolation`, `test_givenDashboardClientWithoutBasicScope_whenChecked_thenViolation`, `test_givenPostLogoutRedirectOtherThanSignedOut_whenChecked_thenViolation` (the only allowed value is `@HOOKRELAY_DASHBOARD_ORIGIN@/signed-out`, `http://localhost:3001/signed-out` in the local file), `test_givenOauth21ConfidentialProfileApplied_whenChecked_thenViolation`, `test_givenDashboardClientNotClientSecret_whenChecked_thenViolation`, `test_givenAdminCliWithDirectAccessGrants_whenChecked_thenViolation`, `test_givenRepositoryRealmFiles_whenChecked_thenNoViolation` (the local file is checked with the local exemptions `verifyEmail=false` and `http://localhost` redirects).
- Python unit (`scripts/test_verify_compose_prod.py`, extended): `test_givenKeycloakPublishesPort_whenChecked_thenViolation`, `test_givenKeycloakDbPasswordInEnvironment_whenChecked_thenViolation`, `test_givenKeycloakNotReadOnly_whenChecked_thenViolation`, `test_givenAuthSiteWithoutAdminBlock_whenChecked_thenViolation`, `test_givenCaddyDependsOnKeycloak_whenChecked_thenViolation`, `test_givenSiteWithoutEdgeHardeningSnippet_whenChecked_thenViolation`, `test_givenSnippetsImportedInsideSiteBlock_whenChecked_thenViolation`, `test_givenCaddyFileNotMounted_whenChecked_thenViolation`, `test_givenNftFromEdgeAllowsKeycloakPort9000_whenChecked_thenViolation`, `test_givenNftFromEdgeWithoutKeycloakRule_whenChecked_thenViolation`, `test_givenKeycloakDbPasswordAlphabetNotAlphanumeric_whenChecked_thenViolation`, `test_givenKeycloakSqlWithoutLoggingGuard_whenChecked_thenViolation` (the two database scripts must contain the three `SET log_*` lines before the `\set` and an `\unset` after the `ALTER ROLE`), `test_givenCompliantKeycloakService_whenChecked_thenNoViolation`.
- Live (`python3 scripts/verify-compose-prod.py --live --image hookrelay-review:local --keycloak-image hookrelay-keycloak:local`, CI build job): discovery document at `https://auth.localhost/realms/hookrelay/.well-known/openid-configuration` (via `--resolve`) → 200 with `issuer` equal to `https://auth.localhost/realms/hookrelay` and `code_challenge_methods_supported` containing `S256`; `/admin/` → 404; `/realms/master/.well-known/openid-configuration` → 404; `/metrics` → 404; `docker compose port keycloak 8080` and `9000` empty; `docker compose stop keycloak` then `GET https://api.localhost/v1/endpoints` → 401 (machine API independent); `psql -U hookrelay -d keycloak` fails with "permission denied for database"; `psql -U keycloak -d hookrelay` fails likewise; after `ensure-keycloak-database.sh` has run, `docker compose logs postgres` does not contain the value of `keycloak-db-password` (the smoke greps for it and fails on a match); sign-in site responses carry `Strict-Transport-Security: max-age=31536000; includeSubDomains` and no `Server`/`Via`; a request with `X-Forwarded-Prefix: /evil` does not change the discovery document's URLs; the caddy access log for a request with `Authorization: Bearer x` and a cookie contains neither value.
- JUnit e2e (`@Tag(Tags.E2E)`, `backend/src/test/java/com/hookrelay/identity/KeycloakRealmImportE2ETest.java`, Testcontainers `GenericContainer` built from `deploy/keycloak/Dockerfile` with `ImageFromDockerfile`, PostgreSQL from `SharedContainers` with a new database `keycloak_<n>`, the local realm file mounted at `/opt/keycloak/data/import`). Wiring (`SharedContainers.postgres()` runs on Docker's default network without a Testcontainers `Network`, so a network alias is not available): the Keycloak container reaches the database through `Testcontainers.exposeHostPorts(postgres.getMappedPort(5432))` and `KC_DB_URL=jdbc:postgresql://host.testcontainers.internal:<mapped port>/keycloak_<n>`. Issuer: the container gets a fixed host-port binding `18180:8080` (`withCreateContainerCmdModifier` port binding; the helper first checks that the port is free and fails with a clear message otherwise) and `KC_HOSTNAME=http://localhost:18180` with `KC_HOSTNAME_BACKCHANNEL_DYNAMIC=true`. The browser-side requests of the tests (authorization endpoint, login form) use `http://localhost:18180`; the backchannel requests (token endpoint, JWKS for the backend under test, admin API) use `http://127.0.0.1:18180`, a different host string, which proves the backchannel-dynamic behaviour: `iss` in every token stays `http://localhost:18180/realms/hookrelay`, and the backend under test is configured with that issuer and with the `127.0.0.1` JWKS URI. No DNS override is needed (`testsupport/dns/StaticDnsResolver` implements the application's SSRF `DnsResolver`, not the JDK's `InetAddressResolverProvider`, so it could not resolve a host name for the JDK `HttpClient` or Nimbus's `HttpURLConnection`). `ImageFromDockerfile` pulls `quay.io/keycloak/keycloak` by digest and builds the image on first use (several minutes, cached afterwards). These tests carry `@Tag(Tags.E2E)` and therefore run in the existing `e2eTest` task, which is part of `check`; if CI time becomes a problem the maintainer may move them to a separate `keycloakE2eTest` task, recorded in `docs/testing.md`. Tests: `givenImportedRealm_whenDiscoveryRequested_thenIssuerAndS256Advertised`, `givenAuthorizationRequestWithoutCodeChallenge_whenSent_thenNoCodeIsIssued`, `givenUnregisteredRedirectUri_whenAuthorizationRequested_thenKeycloakRefusesToRedirect`, `givenSecondStartWithExistingRealm_whenStarted_thenImportSkippedAndRealmUnchanged`, `givenClientSecretBasicAndPkce_whenAuthorizationCodeExchanged_thenTokensIssuedWithSubAndAudience` (the test container alone gets a random, per-run bootstrap admin through `KC_BOOTSTRAP_ADMIN_USERNAME`/`KC_BOOTSTRAP_ADMIN_PASSWORD`, test code only, to create a verified test user and set the dashboard client secret; the test drives the code flow with PKCE S256 and exchanges the code with HTTP Basic client authentication; the access token carries `sub`, `aud` containing `hookrelay-api` and `azp` `hookrelay-dashboard`), `givenClientSecretPostWithoutPkce_whenCodeExchanged_thenRejected`, `givenImportedRealm_whenClientPoliciesExported_thenOnlyHookrelayDashboardProfileApplies` (reads `GET /admin/realms/hookrelay/client-policies/profiles` and `/client-policies/policies`; **VERIFY AT IMPLEMENTATION** the paths in the Admin REST API, https://www.keycloak.org/docs-api/latest/rest-api/). Add `testsupport/keycloak/KeycloakTestContainer` (a lazily started singleton with Ryuk cleanup, like `SharedContainers`; memory limit 1 GiB; owns the wiring above) for reuse by A.9.
- Restore drill (R8.5's JUnit drill extended): `givenBackupWithKeycloakDatabase_whenRestored_thenHookrelayRealmPresent`.

#### K. Documentation, runbooks and ADR
- `deploy/README.md`: Keycloak section (provisioning order: secrets → `ensure-keycloak-database.sh` → deploy → bootstrap admin → `configure-realm.sh` → verify discovery); `docs/stack-versions.md` row; `docs/configuration.md`: the Compose variables; runbooks `keycloak-operations.md` (bootstrap admin, admin tunnel, realm change procedure, client-secret rotation with overlap: set the new secret in Keycloak and in the secrets directory, redeploy frontend/backend within the access-token lifetime, SMTP settings, upgrade procedure: read release notes, bump digest, restart, verify) and `keycloak-outage.md`.
- Append to `docs/architecture.md`:

> **ADR-028: Dashboard identity — Keycloak authenticates, HookRelay authorizes**
>
> *Context.* HookRelay had only machine credentials (project API keys, ADR-005, ADR-011). A dashboard needs human sign-up, sign-in, email verification, password reset and brute-force protection. Building these in the backend would add password storage and recovery flows to a codebase whose security effort is concentrated on delivery; a hosted identity service would add a vendor dependency and data residency questions. The beta runs on one Azure VM with Docker Compose (ADR-024).
>
> *Decision.* Run Keycloak (Apache-2.0, release 26.8.2 at adoption, image pinned by digest, built with the optimized two-stage procedure) as a Compose service on the same VM, with one realm `hookrelay`, its own PostgreSQL database and least-privilege role in the existing cluster, and its realm configuration in `deploy/keycloak/realm/` applied once by import and changed afterwards only by reviewed idempotent `kcadm.sh` scripts. Keycloak provides authentication only (OIDC Authorization Code with PKCE S256 for the confidential client `hookrelay-dashboard`; a service-account client `hookrelay-backend-admin` limited to user management). Organizations, memberships and roles live in HookRelay's database (ADR-030); Keycloak's Organizations feature and realm roles are not used for authorization. Caddy exposes only `/realms/hookrelay/*` and `/resources/*` on a dedicated sign-in host; the admin console is reachable only through an SSH tunnel to the container's private address. Keycloak has no published port, no Internet egress except SMTP, and no start-up dependency in either direction with the machine API.
>
> *Consequences.* One more JVM on the VM (about 1 GiB; Q-A05) and one more component to patch (Keycloak release notes are reviewed on every bump; the image is Trivy-scanned in the release workflow). Keycloak's database is covered by the existing pgBackRest and logical backups. A Keycloak outage blocks sign-in and console use but not ingestion or delivery. Realm drift is possible through the admin console; the change-script rule and `scripts/check-keycloak-realm.py` on the committed file are the controls, and an export-and-diff check is a follow-up. Moving to a managed identity provider later changes only the issuer, JWKS and client settings of the backend and BFF, because authorization data stays in HookRelay.

#### L. Verification commands and PR evidence
```
docker buildx imagetools inspect quay.io/keycloak/keycloak:26.8.2
docker build -t hookrelay-keycloak:local deploy/keycloak
python3 scripts/check-keycloak-realm.py
python3 scripts/verify-compose-prod.py
python3 scripts/verify-compose-prod.py --live --image hookrelay-review:local --keycloak-image hookrelay-keycloak:local
python3 scripts/check-image-pins.py
python3 -m unittest discover -s scripts -p 'test_*.py'
python3 scripts/check-docs-placeholders.py && python3 scripts/check-stack-versions.py
HOOKRELAY_IMAGE=hookrelay-keycloak:local scripts/scan-containers.sh
cd backend && ./gradlew --no-daemon e2eTest --tests 'com.hookrelay.identity.KeycloakRealmImportE2ETest'
cd backend && ./gradlew --no-daemon clean check
nft -c -f deploy/egress/hookrelay-egress.nft
sudo deploy/egress/verify-egress.sh          # on the R8.3a host after deploy
python3 scripts/verify-compose.py --image hookrelay-review:local --fanout
```
PR evidence: the resolved digest; the exported effective client profiles and policies of realm `hookrelay` (`kcadm.sh get client-policies/profiles -r hookrelay --config /tmp/kcadm.config` and `… client-policies/policies …`, showing `hookrelay-dashboard-profile` and no OAuth 2.1 profile) and the log of the `client_secret_basic` + PKCE code-exchange test; `verify-egress.sh` output with the `edge_denied` counter before and after; outputs of the realm check and both compose checks; the live-smoke log lines for discovery, 404s, machine-API-with-Keycloak-stopped and the two `psql` refusals; Trivy result for the Keycloak image; `docker stats --no-stream` of the live stack after 1,000 scripted logins (memory per container); answers to Q-A02, Q-A03, Q-A05.

#### M. Acceptance criteria
1. `deploy/keycloak/Dockerfile` pins `quay.io/keycloak/keycloak:26.8.2` (or a newer 26.x patch with its release notes reviewed in the PR) by `@sha256:` in both stages; `scripts/check-image-pins.py` passes.
2. The Keycloak image passes the Trivy HIGH/CRITICAL gate in the release workflow before push, or every finding has a reviewed, version-scoped exception in the existing exception file with owner and expiry.
3. `scripts/verify-compose-prod.py` (static) passes with the keycloak service (including the `caddy validate` check) and fails on each of the twelve violation fixtures of J's `test_verify_compose_prod.py` list; the compliant fixture passes.
4. Live smoke: discovery 200 with the expected `issuer` and `S256`; `/admin/`, `/realms/master/...`, `/metrics` → 404; no published Keycloak port; the Keycloak DB password is absent from the postgres log; HSTS includes `includeSubDomains`; forwarded-prefix injection has no effect; the access log holds no credential header value.
5. With Keycloak stopped, `GET /v1/endpoints` through Caddy returns 401 and `POST /v1/events` with a valid key returns 202.
6. Role `hookrelay` cannot connect to database `keycloak`, role `keycloak` cannot connect to `hookrelay` (both `psql` commands fail with a permission error).
7. `scripts/check-keycloak-realm.py` passes on both realm files and fails on each fixture of J.
8. `KeycloakRealmImportE2ETest` passes (seven tests) in `e2eTest`, including the `client_secret_basic` + PKCE code exchange.
9. No secret appears in `deploy/**`, `config/**`, the realm files or any environment block (static check + `git grep -nE 'db-password=|client-secret|KC_DB_PASSWORD' -- deploy config` shows only names, never values).
10. The restore drill verifies the `hookrelay` realm after restore.
11. Runbook index lists the R8.6 count plus two; `scripts/test_verify_observability.py` passes; both new runbooks have the seven sections.
12. ADR-028 appended; `./gradlew clean check` green; existing compose smoke (`verify-compose.py --fanout`) green.
13. `nft -c -f deploy/egress/hookrelay-egress.nft` passes; on the R8.3a host `verify-egress.sh` shows Caddy and backend → Keycloak `:8080` allowed, off-list edge flows (including `:9000`) dropped and counted by `edge_denied`.
14. The realm check enforces `basic` in the dashboard client's default client scopes and the exact `/signed-out` post-logout URI; A.9's E2E test asserts that a real access token carries `sub`.
15. Realm settings enforce `verifyEmail: true`, `editUsernameAllowed: false` and `UPDATE_EMAIL` so a self-registered email carries `email_verified: false` until confirmed and a pending replacement email does not overwrite the account email until verified (verified against the Keycloak Server Administration Guide at implementation).

#### N. Risk, rollback and scope
- Risk MEDIUM: new public surface (sign-in host) and new secrets; mitigated by path allowlist, no admin exposure, no API dependency.
- Rollback: remove the `keycloak` service, the auth site and the nft rules, redeploy; database `keycloak` can stay (no effect) or be dropped by the operator. No Flyway change.
- Not in this step: any backend or frontend code (A.2, F.2); invitation email (Q-A03); MFA policy (Q-A07); Keycloak metrics scraping (optional follow-up: add a Prometheus job for `keycloak:9000/metrics` only if the observability profile runs on the VM and can reach the edge network; it would need its own nft rule).
- Alternatives rejected: Keycloak's built-in OAuth 2.1 confidential-client profile (incompatible with the client-secret client, D-A15); a separate PostgreSQL cluster for Keycloak (more memory, a second backup chain); publishing the admin console behind Caddy with an IP allowlist (larger exposure than an SSH tunnel).
- Completion gate: **PASS** when criteria 1 to 14 hold with evidence in the PR; **CONDITIONAL PASS** only for criterion 13's host part when the R8.3a host is not yet provisioned (the static `nft -c` check must still pass; the host check runs before A.2 merges); **FAIL** if any existing test or check was weakened or removed, or if a secret value appears anywhere in the repository or logs.


#### O. Implementation record (2026-12-05)
Facts verified while implementing A.1 against Keycloak 26.8.2 (digest
`sha256:7e66a96e4739239070aeaf72e4c5decf0f7f682cfc725b9f7ea2b336eaba38b3`), and where the
implementation differs from D to J above. The code and ADR-028's implementation notes are
authoritative for the details.
- D (Dockerfile): `cache` is a **run-time** option in 26.8.2: `kc.sh build` does not persist
  `KC_CACHE` (`show-config` of the optimized image lists no persisted `kc.cache`) and
  `kc.sh start --help` lists `--cache`, so `KC_CACHE=local` is set in the runtime stage instead of
  the builder stage (no JGroups channel starts). `db`, `health-enabled`, `metrics-enabled` and
  `http-relative-path` stay build options.
- G.1 (Compose service): `--config-file` is an option of `kc.sh` itself and must precede the
  command (`["--config-file=/run/secrets/keycloak.conf", "start", "--optimized", "--import-realm"]`);
  after `start` it is refused. `read_only: true` needs a third tmpfs,
  `/opt/keycloak/data/transaction-logs` (the transaction manager fails at start with ARJUNA048006
  without it). `bash` and `/dev/tcp` exist in the image (health check as written).
  `KC_HOSTNAME_BACKCHANNEL_DYNAMIC` keeps `iss` on the public origin for backchannel requests to
  another host name (E2E test and live smoke). `KC_HOSTNAME_ADMIN` serves the Admin REST API to
  `kcadm.sh` inside the container; the console through the SSH tunnel is not yet exercised on a
  beta host. (2026-12-27: it failed on staging with v0.4.1; the console signs in at realm `master`'s
  frontend URL, which `configure-realm.sh` now sets to the tunnel, ADR-028 implementation note 2.)
- SMTP through Resend (2026-12-12, Q-A03, D-A19 to D-A26):
  - Keycloak 26.8.2's SMTP client (`DefaultEmailSenderProvider`, read from the bytecode of
    `keycloak-services-26.8.2.jar` in the pinned image) takes its TLS socket factory from
    Keycloak's trust store and sets `mail.smtp.ssl.checkserveridentity=true` unless
    `tls-hostname-verifier` is `ANY`; with `starttls` it also sets `mail.smtp.starttls.required`.
    Its connect, read and write timeouts default to 10 s. HookRelay sets none of the trust options,
    and `scripts/verify-compose-prod.py` refuses them (and trust-store mounts) in Keycloak's
    service.
  - Security review of the Keycloak Trivy exceptions for the new exposure (TLS from Keycloak to
    `smtp.resend.com` through `kc-egress`): CVE-2026-91403 (the JDK's eMudhra intermediates) is
    reachable in principle, because a mis-issued certificate chaining to eMudhra would let an on-path
    attacker read verification and reset links and the API key; mitigated by D-A21 (the root deleted,
    117 of the store's 118 roots remain; the seven eMudhra-branded intermediates that Sectigo's
    USERTrust roots certify blocked, after the CCADB showed that removing the root alone left them
    valid). `smtp.resend.com`'s certificate is issued by Amazon Trust Services, per Certificate
    Transparency logs on 2026-12-12. The rewritten exception is APPROVED by the maintainer (2026-12-12), after the CCADB check of D-A21. CVE-2026-102554 (Guava
    deserialization) and CVE-2026-136270 (glibc `gettext` in setuid programs) are unchanged by SMTP:
    Keycloak's mail client deserializes nothing, and no privileged local program is reachable.
  - Abuse: the four paths of D-A19 (registration, password reset, verification resend, email change).
    Keycloak throttles only the last two, per user (`emailResendCooldownSeconds`, 120 s since D-A26;
    its default is 30 s; since the upgrade to Keycloak 26.8.4 also password reset, one email per
    user every 30 s); the user-initiated action lifespan stays at its default of 300 s;
    brute-force protection covers sign-in only; Resend's team rate limit (10 requests per second,
    SMTP included) caps the volume for every component that shares the team, which is one team for
    all environments. The risk on the beta and staging: Accepted (maintainer, 2026-12-12) (D-A19, D-A24:
    staging in bounded windows only, `deploy.sh` refuses production) until the edge controls of
    D-A19 (D-07) exist.
  - Egress is TCP 465 only (D-A25). Narrowing it to Resend's addresses was not done:
    `smtp.resend.com` is a cloud load balancer whose addresses change without notice, and an nft set
    kept in step with DNS would need a new updater; the trust store and host-name check, not the
    address, authenticate the relay.
  - The key stays out of Keycloak's database through the file vault (D-A22), and the relay is pinned
    in `deploy.sh` and `configure-realm.sh` (D-A23).
- G.1 (SMTP): `kc-egress` is `172.32.0.0/24` (Keycloak `.30`), not `172.31.0.0/24`, which R8.5's
  `backup` network holds; the overlay `deploy/compose.smtp.yml` is added by `deploy.sh` (no Compose
  profile). Without SMTP (`KEYCLOAK_SMTP_ENABLED=false`; the beta until its SMTP is enabled, D-A19, D-A24)
  registration stops at email verification and password reset cannot complete;
  `docs/runbooks/keycloak-operations.md` holds the operator procedure (Accepted (maintainer, 2026-12-12)) to mark a known
  user's email as verified with `kcadm.sh` where SMTP is off.
- H.2 (realm): the condition key of `client-attributes` is `is-negative-logic`; every executor of
  `hookrelay-dashboard-profile` needs `"auto-configure": "false"` (an empty configuration of
  `reject-ropc-grant` throws a NullPointerException on every client update); `UPDATE_EMAIL` must be
  listed as an enabled required action (the import otherwise disables it); the import re-adds
  `offline_access` to `default-roles-hookrelay`, so `configure-realm.sh` removes it (the realm check
  checks the file). `hookrelay-backend-admin` additionally gets `fullScopeAllowed: false`, client-scope
  mappings of exactly `realm-management/manage-users` and `view-users`, and a client scope
  `kc-admin-api` with the audience `realm-management`, without which the Admin REST API answers 401
  to its tokens.
- `configure-realm.sh`: `kcadm.sh` 26.8.2 refuses a password on standard input without a console,
  so without a terminal the script passes it as `KC_CLI_PASSWORD` in the exec environment (never an
  argument); client updates use `--merge`, because the client policy refuses a partial
  representation.
- Local stack: the observability smoke (`scripts/verify-observability.py`) leaves the local
  `keycloak` service out of its disposable stack (nothing there depends on it).
- J: the live smoke uses `api.localhost` and `auth.localhost` and PostgreSQL with
  `log_statement=all` (`deploy/compose.smoke.yml`), so the password-absence assertion also proves the
  logging guards. The `e2eTest` floor is 30 (22 plus the seven realm tests and the Keycloak restore
  drill).
- L (evidence): 1,000 scripted logins (code flow with PKCE S256 and `client_secret_basic`) on the
  local stack under a 1,024 MiB limit: about 480 MiB before and 600 MiB after, no failure, 34 ms per
  login (Q-A05: the 1 GiB limit holds for the beta). Trivy could not run locally (database download
  blocked by the development proxy): the Keycloak image's first scan result is the CI run.
  `verify-egress.sh` has not run on a beta host (R8.3a not provisioned).
- PR #48 review (2026-12-07), deployment comments 1, 4, 11, 13, 17, 23, 24 and 25:
  - The backend calls Keycloak `http://keycloak-edge:8080`, an alias on `edge` only. The service
    name resolves to Keycloak's `data` address `172.29.0.12` inside the backend (Docker Engine
    29.9.3, every query; the live smoke records it), which `from_data` drops for the backend. The
    alias has no dot, so CFG-14 and CFG-16 accept it.
  - `KC_PROXY_TRUSTED_ADDRESSES=172.30.0.10/32`: without it, forged `X-Forwarded-*` headers from
    the backend turned the backchannel `token_endpoint` into `https://evil.example:8443/...` in the
    live smoke.
  - The sign-in site answers 404 for `/realms/hookrelay/clients-registrations/*`. Without the block,
    Keycloak answered 401 to a registration GET and 403 to an anonymous POST.
  - The host firewall carries a version marker that `deploy.sh` compares with the checkout, plus a
    final drop for unknown `hr-*` bridges (deploy/README.md, Upgrades).
  - `deploy.sh` refuses two cases: a `keycloak-db-password` rotation without
    `--recreate-keycloak`, and SMTP while a Trivy exception still assumes Keycloak has no egress.
  - `configure-realm.sh` stops when a role listing fails.
  - G13's exception for the backend-to-Keycloak edge rule is recorded in architecture.md,
    Deployment item 3.
- Review of PR #48 (comment 12): the realm check also refuses what the import could add beyond
  H.2: it allowlists the top-level and client keys of the committed file, refuses
  `identityProviders`, `identityProviderMappers`, `components`, `authenticationFlows`,
  `authenticatorConfig`, `clientScopes`, every `*Flow` binding and a client's
  `authenticationFlowBindingOverrides` by name (none is in either realm file, so none is pinned),
  allows no protocol mapper beyond `hookrelay-api-audience` (a hard-coded `email_verified` claim
  would bypass the invitation check), and bounds `client.session.idle.timeout` and
  `client.session.max.lifespan` by the realm's 1,800 s and 43,200 s (Q-A10), with no
  `client.offline.session.*` value.

---

### Step A.2 — Console authentication: Spring Security resource server on `/v1/console/**`, users table, `GET /v1/console/me`, typed problems, public-host block

**Effort:** M · **Risk:** HIGH · **Independent review:** required · **ADR:** ADR-029

#### A. Objective
Authenticate the BFF's requests to `/v1/console/**` with Keycloak access tokens (signature, issuer, audience, authorized party, lifetime), provision a `users` row for each Keycloak subject on first use, expose `GET /v1/console/me`, and keep every other path's admission (ADR-016) and every existing response header unchanged, with the single documented exception of D-A16 (firewall-rejected non-canonical paths answer 400). When `hookrelay.console.enabled=false` no console bean exists and the application behaves as before this step apart from that exception.

#### B. Preconditions
- A.1 merged (realm, clients, audience mapper exist; the live smoke serves a discovery document).
- The X-09 follow-up merged (`ApiExceptionHandler` in the feature-neutral `api` package).
- R8.7 merged (dependency-governance procedure and `docs/dependency-review.md` format used for the admission record).

#### C. Existing implementation (verify on the branch before writing)
- `auth/ApiKeyAuthenticationFilter` (order `HIGHEST_PRECEDENCE + 10`, `config/FilterConfiguration`): resolves `AdmissionPath`, rejects non-canonical paths with 400, then requires `X-Api-Key` for every path.
- `auth/AuthenticationEntryPoint` and `ApiKeyAuthenticationEntryPoint` (401 problem with `WWW-Authenticate: ApiKey realm="hookrelay"`).
- `common/Problems` (package-private builder, `type: about:blank`), `common/ProblemResponseWriter` (filters' problem writer), `common/RequestIdFilter`, `common/logging/LogContext` (MDC keys).
- No Spring Security on the classpath (`backend/build.gradle.kts`; ADR-016 "Default-deny admission without Spring Security").
- `config/ProductionConfigurationGuard` rules CFG-01 to CFG-12 (R8.1) and CFG-13 (structured console logging, Phase 8, on `remediation/phase8`); the next free number at the time of writing is CFG-14.
- `contract/OpenApiContractTest` with `EVERY_OPERATION_PROOFS` (401 proof is API-key specific) and `testsupport/OpenApiContract`.

#### D. Files
Build:
- `backend/build.gradle.kts`: `implementation("org.springframework.boot:spring-boot-starter-security-oauth2-resource-server")` (BOM-managed, no version). Regenerate and review `backend/gradle.lockfile` and `backend/gradle/verification-metadata.xml` (AGENTS.md sections 4.3 and 4.4; inspect every new artifact: expected `spring-security-config`, `-core`, `-web`, `-crypto`, `-oauth2-core`, `-oauth2-jose`, `-oauth2-resource-server` 7.1.2 and `com.nimbusds:nimbus-jose-jwt`; any other new artifact is explained in the PR).

Create (package `com.hookrelay.auth.console` unless noted; the leaf package `com.hookrelay.console` of Section 5.11 holds the cross-cutting primitives):
- `console/ConsoleProperties` — `@ConfigurationProperties(prefix = "hookrelay.console", ignoreUnknownFields = false)` record (unknown `hookrelay.console.*` keys fail start-up; `docs/BILLING_PLAN.md` B.1 relies on the same binding for its keys): `boolean enabled`, nested `Oidc(URI issuer, URI jwksUri, String audience, String authorizedParty, Duration clockSkew, Duration jwksConnectTimeout, Duration jwksReadTimeout, Duration jwksCacheTtl, Duration jwksMinRefetchInterval, Duration jwksOutageTolerance)`; compact constructors validate ranges (Section 8), the cross-field rule `jwksMinRefetchInterval < jwksCacheTtl` (Nimbus requirement, H.2) and, when `enabled`, non-blank issuer/JWKS.
- `ConsoleJwtDecoderFactory` — builds the `JwtDecoder` and its JWKS source (H.2).
- `ConsolePrincipal` — record `(String subject, Instant issuedAt, String email, boolean emailVerified, String displayName)`; built from the validated `Jwt` (`iat` non-null) by `ConsolePrincipalConverter implements Converter<Jwt, AbstractAuthenticationToken>` (no authorities).
- `ConsoleAuthenticationEntryPoint` — imports Spring Security's `AuthenticationEntryPoint` (`org.springframework.security.web`) and implements it; writes the 401 problem (H.4). The simple name differs from the existing `auth.AuthenticationEntryPoint` interface only by package; inside `auth.console` the Spring type is imported and the HookRelay interface is not used, so no fully-qualified name is needed (AGENTS.md section 3.4).
- `ConsoleAccessDeniedHandler` — writes a 403 problem `urn:hookrelay:problem:insufficient-role` (used if Spring Security ever denies; normal role denials come from A.3's interceptor).
- `console/ConsoleContext` — `ThreadLocal` holder (pattern of `auth/TenantContext`) of `console/ConsoleCaller(UUID userId, String subject, boolean emailVerified)` (A.3 adds `organizationId`, `projectId` and `console.Role`); `require()`, `current()` (`Optional`), `set()`, `clear()`.
- `auth/RequestContextCleanupFilter extends OncePerRequestFilter` (always registered, so its name and package carry no "console"; in `auth` because it clears `auth.TenantContext` and `console.ConsoleContext`, and `common` must not depend on either) — wraps the whole request: `try { filterChain.doFilter(request, response); } finally { ConsoleContext.clear(); TenantContext.clear(); MDC.remove(LogContext.USER_ID); }` (D-A17). Registered in `config/FilterConfiguration` at `Ordered.HIGHEST_PRECEDENCE + 6` (after `RequestIdFilter` at +5, before `ApiKeyAuthenticationFilter` at +10 and Spring Security's chain at −100 relative to the default order), for **all** paths, so it also protects a machine request that follows a console request on the same Tomcat thread.
- `ConsoleUserInterceptor implements HandlerInterceptor` — resolves the user (H.3), runs **all** checks first (user active, verified-email rule on the resolved authoritative user state; A.8 adds the request limit) and only then sets `ConsoleContext` and MDC `userId`; it does not clear anything in `afterCompletion` (the cleanup filter does, H.1).
- `config/PathRejectedRequestHandler implements RequestRejectedHandler` (always present, so no "console" in its name) — writes the existing 400 problem for firewall rejections (H.1): `ProblemResponseWriter`, detail "Request path is not acceptable" (the constant `ApiKeyAuthenticationFilter.PATH_REJECTED_DETAIL`, moved to a shared constant), `Cache-Control: no-store`, so the body shape of today's path rejection is kept. Registered as a bean in `config/SecurityConfiguration` whether or not the console is enabled.
- `config/ConsoleConfiguration` — one `@Configuration @ConditionalOnBooleanProperty("hookrelay.console.enabled")` class (annotation present in `spring-boot-autoconfigure-4.1.2.jar`, `org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty`, verified in the local Gradle cache) that declares or `@Import`s **every** console bean: the console filter chain, `ConsoleJwtDecoderFactory`, `ConsoleWebConfiguration`, every console controller (A.2 to A.7 add theirs to the import list or put them in a package scanned only by this configuration), the interceptors, `ConsolePermissionCoverageValidator` (A.3), `UserOffboardingJob` (A.7), the limiters (A.8). With the console disabled none of them exists, so a machine key that reaches `/v1/console/**` through `ApiKeyAuthenticationFilter` gets the existing 404 "No route" and no console handler can run with an API-key tenant (I, J). Controllers annotated `@RestController` outside this configuration's control would be picked up by component scanning; the implementer therefore marks each console controller `@ConditionalOnBooleanProperty("hookrelay.console.enabled")` as well (belt and braces), and `ConsoleBeansConditionalTest` (J) starts a context with the console disabled and fails if any bean whose class name starts with `Console` or lives in a `…console…` package exists, except an explicit allowlist that contains exactly one entry: the `console.ConsoleProperties` binding (it must be bound so that `ApiKeyAuthenticationFilter` can read `enabled()`). The two beans that exist whatever the setting, `RequestContextCleanupFilter` and `PathRejectedRequestHandler`, are named and placed so that the pattern does not match them.
- `AllowUnverifiedEmail` — method annotation (`@Target(METHOD) @Retention(RUNTIME)`) that exempts a console handler from the verified-email rule; used only on `GET /v1/console/me`.
- `ConsoleAuthenticationException` hierarchy is not needed (Spring Security's `AuthenticationException` reaches the entry point).
- `auth/user/User` — record `(UUID id, String subject, String email, boolean emailVerified, String displayName, UserStatus status, Instant emailClaimsIat, boolean emailClaimsConflicted, boolean deletionEmailConfirmed, Instant createdAt)`; `auth/user/UserStatus` enum `ACTIVE`, `DELETION_PENDING`, `DELETED`.
- `auth/user/AuthoritativeUserClaimsLookup` — interface (`Optional<AuthoritativeClaims> lookup(ConsolePrincipal principal)`) resolved outside any database transaction to break equal-`iat` claim conflicts against live Keycloak (`A.2 H.3`; implemented via OIDC `userinfo` in `A.2` and augmented by `KeycloakAdminClient.getUser` in `A.7`).
- `auth/user/UserRepository` — `findBySubject`, `upsertFromToken` (SQL in H.3), `findById`.
- `auth/user/UserProvisioningService` — `User resolve(ConsolePrincipal)`; throws `ConsoleUserInactiveException` (→ 401) for non-ACTIVE users.
- `auth/console/api/ConsoleMeController` — `@RequestMapping("/v1/console/me")`, `GET` (A.3 adds memberships; A.7 adds `DELETE`).
- `auth/console/api/ConsoleMeResponse` — record (F).
- `config/SecurityConfiguration` — the `SecurityFilterChain` beans and the `RequestRejectedHandler` bean (H.1).
- `config/ConsoleWebConfiguration implements WebMvcConfigurer` (conditional, above) — registers `ConsoleUserInterceptor` for `/v1/console/**` (A.3 adds the permission interceptor after it).
- `common/ProblemTypes` (or the `api` package's equivalent after X-09) — `URI` constants of Section 5.9; `Problems.of(status, type, detail)` overload; `ProblemResponseWriter.write(response, status, type, detail, headers)` overload.
- Migration `V<next>__console_users.sql` (E).
- Test support: `backend/src/test/java/com/hookrelay/testsupport/oidc/TestOidcProvider.java` (H.6) and `TestOidcProviderTest.java`.

Change:
- `auth/ApiKeyAuthenticationFilter` — (1) calls `ConsoleContext.clear()` defensively before it authenticates a machine request (a leaked console caller can never be observed by a machine handler, even if a cleanup ever fails); (2) when `consoleProperties.enabled()` and the resolved path is `/v1/console` or starts with `/v1/console/`, it first applies the **raw-URI canonical check**: the raw request URI after the context path must be byte-equal to the resolved path, that is, it contains no `;` and no `%` and no dot segment (`/v1;x/console/me`, `/v1/console;x/me`, `/v1/%63onsole/me` → 400 "Request path is not acceptable"); only a canonical console path is passed to `filterChain.doFilter` without API-key authentication, rate limiting or tenant context (the Spring Security chain decides). Path rejections (400) still apply first. Machine paths keep their current `AdmissionPath` handling; the `;` forms are then rejected later in the same request by `StrictHttpFirewall` inside Spring Security's `FilterChainProxy` (order −100, after this filter at `HIGHEST_PRECEDENCE + 10`), D-A16. Consequence: such a request with a valid key is still charged against the project's request allowance before the 400, as any request the filter admits; documented in ADR-029.
- `config/ProductionConfigurationGuard` — rule *CFG-AUTH-OIDC* (next free CFG number, Section 8) for `hookrelay.console.oidc.*`, and `hookrelay.console.enabled` added to CFG-10's list; messages name properties only.
- `common/logging/LogContext` — constant `USER_ID = "userId"`; `docs/observability.md` lists it.
- `application.yml` — `hookrelay.console` block with comments (Section 8 keys owned by A.2); `application-prod.yml` — `hookrelay.console.enabled: ${HOOKRELAY_CONSOLE_ENABLED}` (no default).
- `deploy/caddy/hookrelay-site.caddy` — `@console path_regexp console ^/v1(;[^/]*)?/console(;[^/]*)?(/|$)` → `respond 404` before the proxy (the plain `path` matcher compares the path as sent, so `/v1;x/console/me` would not match it; **VERIFY AT IMPLEMENTATION** whether the pinned Caddy version matches `path_regexp` against the escaped or the unescaped path, https://caddyserver.com/docs/caddyfile/matchers#path-regexp, and extend the expression to `%`-encoded forms if it matches the escaped path); the site already uses the top-level snippets from A.1 (`import edge-headers`, `import edge-log`, `import edge-proxy-headers`); `deploy/compose.prod.yml` backend environment: `HOOKRELAY_CONSOLE_ENABLED`, `HOOKRELAY_OIDC_ISSUER: https://${HOOKRELAY_AUTH_HOST}/realms/hookrelay`, `HOOKRELAY_OIDC_JWKS_URI: http://keycloak:8080/realms/hookrelay/protocol/openid-connect/certs`; `scripts/verify-compose-prod.py` asserts the Caddy block.
- `docs/openapi.yaml` (F; `info.description` gains the D-A16 note on non-canonical paths), `contract/OpenApiContractTest` and `testsupport/OpenApiContract` (per-scheme every-operation proofs, F), `http/ApiStatusContractIntegrationTest` and the other every-operation tests (filter operations by security scheme, F), `http/HttpSecurityIntegrationTest` (`;`-path cases, F), `auth/AdmissionPathTest` (unchanged: `AdmissionPath` itself keeps resolving `;` forms; the firewall rejects such requests afterwards), `docs/architecture.md` (ADR-029, plus a one-paragraph amendment note under ADR-016), `docs/dependency-review.md` (admission record), `README.md` (one paragraph: console API is internal), `docs/configuration.md`.

#### E. Database
`V<next>__console_users.sql`:
```sql
-- Dashboard users (step A.2, ADR-029). One row per Keycloak subject of realm hookrelay, created on
-- the subject's first console request. Authorization data (memberships) follows in A.3.
--
-- Locks taken. CREATE TABLE and CREATE INDEX touch only the new, empty table; no existing table is
-- locked. Populated-table safety: not applicable. Rollback: additive; an older build ignores it.
SET LOCAL lock_timeout = '5s';

CREATE TABLE users (
    id UUID PRIMARY KEY,
    identity_provider VARCHAR(16) NOT NULL DEFAULT 'keycloak'
        CHECK (identity_provider = 'keycloak'),
    subject VARCHAR(255) NOT NULL CHECK (length(subject) BETWEEN 1 AND 255),
    email VARCHAR(320),
    email_normalized VARCHAR(320)
        CHECK (email_normalized IS NULL OR email_normalized = lower(email_normalized)),
    email_verified BOOLEAN NOT NULL DEFAULT FALSE,
    email_claims_iat TIMESTAMPTZ,
    email_claims_conflicted BOOLEAN NOT NULL DEFAULT FALSE,
    deletion_email_confirmed BOOLEAN NOT NULL DEFAULT FALSE,
    display_name VARCHAR(120),
    status VARCHAR(24) NOT NULL DEFAULT 'ACTIVE'
        CHECK (status IN ('ACTIVE', 'DELETION_PENDING', 'DELETED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen_at TIMESTAMPTZ,
    deletion_requested_at TIMESTAMPTZ,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT uq_users_subject UNIQUE (identity_provider, subject),
    CONSTRAINT ck_users_email_pair CHECK ((email IS NULL) = (email_normalized IS NULL)),
    CONSTRAINT ck_users_deletion CHECK (
        (status = 'ACTIVE' AND deletion_requested_at IS NULL AND deleted_at IS NULL AND NOT deletion_email_confirmed)
        OR (status = 'DELETION_PENDING' AND deletion_requested_at IS NOT NULL AND deleted_at IS NULL)
        OR (status = 'DELETED' AND deletion_requested_at IS NOT NULL AND deleted_at IS NOT NULL
            AND email IS NULL AND email_claims_iat IS NULL AND NOT email_verified
            AND NOT email_claims_conflicted AND NOT deletion_email_confirmed AND display_name IS NULL))
);
CREATE INDEX idx_users_email_active ON users (email_normalized) WHERE status = 'ACTIVE';
```
Bump the migration-version pins (`AbstractDeliveryIntegrationTest.migrate(...)`, the max-version assertion in `DeliveryStoreIntegrationTest`, `SchemaUpgradeIntegrationTest`) as ruling X-13 requires.

#### F. API
`GET /v1/console/me` — `security: [{consoleBearer: []}]`; tag `console`.
- 200 `application/json`, `Cache-Control: no-store`:
  ```json
  {"id": "6f1c…", "email": "dev@example.com", "emailVerified": true, "displayName": "Dev Example"}
  ```
  Schema `ConsoleMe`: `id` (string, uuid), `email` (string or null, maxLength 320), `emailVerified` (boolean), `displayName` (string or null, maxLength 120). `additionalProperties: false` is not used (A.3 adds `memberships`).
- 401 `urn:hookrelay:problem:console-authentication-required` (component `ConsoleUnauthorized`: headers `WWW-Authenticate` and `Cache-Control: no-store`), 500, 503 (existing components).

OpenAPI additions: `components.securitySchemes.consoleBearer: {type: http, scheme: bearer, bearerFormat: JWT, description: "Keycloak access token of client hookrelay-dashboard, audience hookrelay-api. BFF only: Caddy answers 404 for /v1/console/* on the public API host."}`; `components.responses.ConsoleUnauthorized`, `ConsoleForbidden` (used from A.3), `EmailNotVerified`; tag `console` with the same "BFF only" description; the info description gains one paragraph: console routes, their credential and that they are not part of the public machine API. The existing global `security` (API key) stays; console operations override it.

Contract (per security scheme). Today the every-operation tests iterate `OpenApiContract.operations()` and assume one scheme: `ApiStatusContractIntegrationTest.givenMissingApiKey_whenCallingAnyRoute_then401WithWwwAuthenticateAndCacheControlNoStore` asserts `WWW-Authenticate: ApiKey realm="hookrelay"` for every operation and `assertThat(operations).hasSize(19)`, and the 413, 429, 500 and 503 every-operation tests seed API-key tenants. A.2 changes them as follows, and only as follows (no assertion about the status, headers or body of a machine operation changes; the edits filter which operations a test iterates):
- `testsupport/OpenApiContract` gains `operations(SecurityScheme scheme)` (`API_KEY`, `CONSOLE_BEARER`, `NONE` for the Razorpay webhook of B.5); `operations()` keeps returning all.
- `ApiStatusContractIntegrationTest` and the 413/429/500/503 every-operation tests iterate `operations(API_KEY)`; `hasSize(19)` becomes a per-scheme count (`operations(API_KEY)` has 19, `operations(CONSOLE_BEARER)` has 1 after A.2 and grows by the count each later step states).
- `OpenApiContractTest.requiredEvidence()` maps each documented every-operation status to a proof **per scheme**: for `consoleBearer` operations the 401 proof is `ConsoleAuthenticationHttpIntegrationTest#givenNoAuthorizationHeader_whenCallingEveryConsoleRoute_then401ConsoleProblemDocumented`; the 413, 500 and 503 proofs are new console-scheme parameterized tests (`givenOversizedBody_whenCallingEveryConsoleRoute_then413Documented`, `givenDatabaseUnavailable_whenCallingEveryConsoleRoute_then503Documented`, `givenUnexpectedFailure_whenCallingEveryConsoleRoute_then500Documented`) that iterate `operations(CONSOLE_BEARER)` with a valid token. The API-key every-operation 429 proof (`givenExhaustedProjectQuota_whenCallingEveryOperation_then429Documented`) iterates only `operations(API_KEY)`: console operations are never charged by the project quota. Console operations document 429 only from A.8, which adds the console-scheme 429 proof (`givenEveryConsoleOperation_whenQuotaExhausted_then429Documented`); A.3 to A.7 therefore do **not** list 429 for console operations.
- Every console HTTP proof test records its evidence through `OpenApiContract.expect(...)` (the `ContractEvidenceExtension` mechanism the machine proofs use), so the evidence check covers console operations exactly like machine ones.
- `PROOFS` entry: `"get /v1/console/me 401"` → `ConsoleAuthenticationHttpIntegrationTest#givenExpiredToken_whenGetMe_then401ConsoleProblem` plus the other rejection tests of J.

Non-canonical machine paths (D-A16). `ApiKeyAuthenticationFilter` (`HIGHEST_PRECEDENCE + 10`) and `RequestBodySizeLimitFilter` (`+ 20`) run before `springSecurityFilterChain` (−100), so every request they reject keeps its current answer: the existing `HttpSecurityIntegrationTest` cases `givenPathParameterInPrefix_whenPostWithoutKey_thenFilterRejects401WithChallenge` (`/v1;x/events`, no key → 401), `givenPathParameterInPrefix_whenOversizedBodyWithKey_thenReturns413` (→ 413, rejected on `Content-Length` before the chain; **VERIFY AT IMPLEMENTATION** by running it), `givenOtherNonCanonicalTarget_whenRequestWithKey_thenRejected400` and `givenHealthProbePaths_whenGetOrHeadWithoutKey_thenReturns401` (`/actuator/health;x`) stay unchanged. What changes is a request the filters admit: a valid key, an acceptable body and a `;` path, which `StrictHttpFirewall` now rejects. A new test pins it: `givenPathParameterInPrefix_whenValidRequestWithKey_then400PathRejectedProblem` (`POST /v1;x/events` with `KEY_A` and a valid body → 400, body "Request path is not acceptable", `Cache-Control: no-store`, no event row) and `givenEncodedPercentInPath_whenValidRequestWithKey_then400PathRejectedProblem` (`GET /v1/endpoints/%25` with `KEY_A`). If the implementer finds an existing assertion that expected acceptance of such a request, changing it is allowed only for D-A16 cases and is quoted in the PR with the ADR-029 reference. `docs/openapi.yaml` `info.description` gains: "Request paths must be canonical: path parameters (`;`), encoded slashes or backslashes and dot segments are rejected with 400."

#### G. Configuration and deployment
Section 8 rows owned by A.2. Local `docker-compose.yml` backend: `HOOKRELAY_CONSOLE_ENABLED: "true"`, `HOOKRELAY_OIDC_ISSUER: http://localhost:8180/realms/hookrelay`, `HOOKRELAY_OIDC_JWKS_URI: http://keycloak:8080/realms/hookrelay/protocol/openid-connect/certs` (local issuer may be `http`; CFG-AUTH-OIDC applies only in `prod`). The console stays disabled in `deploy/.env.prod.example` (`HOOKRELAY_CONSOLE_ENABLED=false`) until the operator enables it after A.3.

#### H. Behaviour
**H.1 Filter chains, firewall and request-scoped context.**
- `consoleSecurityFilterChain` (`@Order(1)`, declared in the conditional `ConsoleConfiguration`, so it exists only with `hookrelay.console.enabled=true`): `securityMatcher("/v1/console", "/v1/console/**")`; `authorizeHttpRequests(anyRequest().authenticated())`; `oauth2ResourceServer(jwt(decoder(consoleJwtDecoder), jwtAuthenticationConverter(new ConsolePrincipalConverter())), authenticationEntryPoint(consoleEntryPoint), accessDeniedHandler(consoleAccessDeniedHandler))`; `sessionManagement(STATELESS)`; `csrf(disable)` — documented: the chain accepts only the `Authorization` header and never a cookie, so there is no ambient credential to forge; `requestCache(disable)`, `anonymous(disable)`, `formLogin(disable)`, `httpBasic(disable)`, `logout(disable)`; `headers(h -> h.cacheControl(disable))` — Spring Security's `CacheControlHeadersWriter` would otherwise write `Cache-Control: no-cache, no-store, max-age=0, must-revalidate`, `Pragma: no-cache` and `Expires: 0` whenever the application has not set `Cache-Control`, which contradicts the exact `Cache-Control: no-store` of Section 6.3. Every console response therefore gets `Cache-Control: no-store` explicitly from the chain itself: `headers(h -> h.cacheControl(disable).addHeaderWriter(new StaticHeadersWriter("Cache-Control", "no-store")))`, which covers 2xx, 204, problem responses and the entry point's 401 alike; the entry point and access-denied handler (H.4) also set it, for clarity. **VERIFY AT IMPLEMENTATION** that `StaticHeadersWriter` does not duplicate a header the application already set (`HeaderWriterFilter`, Spring Security 7.1.2 API docs). The remaining Spring Security default headers on console responses are `X-Content-Type-Options: nosniff` and `X-Frame-Options: DENY` (and `Strict-Transport-Security` only on secure requests, which the internal HTTP hop is not); the OpenAPI console response components list exactly `Cache-Control`, `X-Content-Type-Options` and `X-Frame-Options`, and J asserts the full header set.
- `defaultSecurityFilterChain` (`@Order(2)`, always present): matches every other request (and every request when the console is disabled); `authorizeHttpRequests(anyRequest().permitAll())`; `headers(disable)`, `csrf(disable)`, `sessionManagement(STATELESS)`, `requestCache(disable)`, `securityContext(disable)`, `anonymous(disable)`, `formLogin`, `httpBasic`, `logout` disabled. Admission for these paths remains `ApiKeyAuthenticationFilter`, which runs earlier (`HIGHEST_PRECEDENCE + 10` versus Spring Security's −100; **VERIFY AT IMPLEMENTATION** with a test that logs the servlet filter order: RequestId → ConsoleContextCleanup → ApiKey → BodySize → springSecurityFilterChain).
- **Firewall** (D-A16): `FilterChainProxy` applies `StrictHttpFirewall` to every request it sees, whichever chain matches, also with the console disabled. It is kept at its defaults. `PathRejectedRequestHandler` (bean of type `RequestRejectedHandler`, picked up by Spring Security's web configuration; **VERIFY AT IMPLEMENTATION** in the 7.1.2 reference, https://docs.spring.io/spring-security/reference/7.1/servlet/exploits/firewall.html) writes the existing 400 path problem so the body shape matches today's admission rejections. Header-value and method checks of the firewall also apply: the allowed methods (`DELETE, GET, HEAD, OPTIONS, PATCH, POST, PUT`) cover every documented operation; Tomcat already refuses `TRACE` before the filters (existing test); J asserts that a header value with a control character is answered by the handler's 400, not by an empty body.
- **Management port.** Boot registers `springSecurityFilterChain` in the management child context too (port 9090, used by Caddy's `health_uri`, the image `HEALTHCHECK` and Prometheus). The default chain permits everything with headers disabled there; J asserts that readiness, liveness and `/actuator/prometheus` on 9090 keep their status, body type and headers.
- **Request-scoped context** (D-A17): `RequestContextCleanupFilter` (D) clears `ConsoleContext`, `TenantContext` and MDC `userId` in `finally` for every request. Spring MVC's `HandlerExecutionChain.triggerAfterCompletion` runs `afterCompletion` only for interceptors before the one whose `preHandle` threw, so clearing in `afterCompletion` alone would leave a `ConsoleCaller` on the Tomcat worker thread after a 403 `email-not-verified` or a 429, where the next request on that thread (possibly a machine request through an API key) could observe it, and the A.6 audit listener would attribute a machine mutation to that user in another organization. Rules: interceptors perform every check before they set any context; nothing outside the cleanup filter relies on `afterCompletion` for clearing; `ApiKeyAuthenticationFilter` additionally clears `ConsoleContext` before authenticating a machine request.
- `UserDetailsService` auto-configuration backs off when `spring-security-oauth2-resource-server` is on the classpath (verified 2026-12-04, https://docs.spring.io/spring-boot/4.1/reference/web/spring-security.html), so no generated password is logged; J asserts the log line "Using generated security password" is absent.
- **Body buffering.** `RequestBodySizeLimitFilter` (`+20`) runs before `springSecurityFilterChain`, so an unauthenticated console request is buffered up to the 264 KiB cap before the token is checked. This reverses decision D-07's rationale for machine routes (authenticate before buffering) and is accepted because the console is reachable only from the internal network (TB-3); ADR-029 records it.

**H.2 Token validation and JWKS retrieval** (`ConsoleJwtDecoderFactory`). Spring Security's `withJwkSetUri(...)` builder documents only a `cache(Cache)` hook with a 5-minute default TTL and no rate limit for refetches on unknown `kid` values (Spring Security reference, checked 2026-12-04, https://docs.spring.io/spring-security/reference/servlet/oauth2/resource-server/jwt.html), so the factory builds the JWKS source itself with Nimbus's `JWKSourceBuilder` and hands it to `NimbusJwtDecoder.withJwkSource(...)` (a public factory method "since 7.0" in the Spring Security API docs, https://docs.spring.io/spring-security/reference/api/java/org/springframework/security/oauth2/jwt/NimbusJwtDecoder.html, checked 2026-12-04; the `NimbusJwtDecoder(JWTProcessor)` constructor is the fallback):

```java
ResourceRetriever retriever = new DefaultResourceRetriever(
    Math.toIntExact(oidc.jwksConnectTimeout().toMillis()),
    Math.toIntExact(oidc.jwksReadTimeout().toMillis()),
    64 * 1024);                                            // JWKS size limit, bytes
JWKSource<SecurityContext> jwkSource = JWKSourceBuilder
    .create(oidc.jwksUri().toURL(), retriever)
    .cache(oidc.jwksCacheTtl().toMillis(), oidc.jwksReadTimeout().toMillis())
    .refreshAheadCache(false)                               // no background refresh executor
    .rateLimited(oidc.jwksMinRefetchInterval().toMillis())  // at most two fetches per interval (Nimbus)
    .outageTolerant(oidc.jwksOutageTolerance().toMillis())  // serve the last good set while the endpoint fails
    .retrying(false)
    .build();
NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSource(jwkSource)
    .jwsAlgorithm(SignatureAlgorithm.RS256)
    .build();
decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
    new JwtTimestampValidator(oidc.clockSkew()),
    new JwtIssuerValidator(oidc.issuer().toString()),
    new JwtClaimValidator<List<String>>(JwtClaimNames.AUD, aud -> aud != null && aud.contains(oidc.audience())),
    new JwtClaimValidator<String>("azp", oidc.authorizedParty()::equals),
    new JwtClaimValidator<String>("typ", "Bearer"::equals),
    new JwtClaimValidator<Instant>(JwtClaimNames.IAT, Objects::nonNull),
    new JwtClaimValidator<String>(JwtClaimNames.SUB, sub -> sub != null && !sub.isBlank() && sub.length() <= 255)));
```
Only RS256 is accepted (rejects `none`, HS256 and key-confusion tokens). The `typ` claim check rejects Keycloak ID and refresh tokens. Values (PROPOSED, Section 8): cache TTL 5 minutes; refetch interval 30 seconds, during which Nimbus's `RateLimitedJWKSetSource` allows **two** JWKS fetches ("two invocations per time period are allowed, so that … there is always one invocation left in case the keys are rotated", Connect2id source, checked 2026-12-04), so an unknown-`kid` flood costs at most two fetches per 30 s; outage tolerance 1 hour; connect and read timeouts 2 seconds; 64 KiB size limit. `JWKSourceBuilder.build()` throws `IllegalStateException` unless the cache TTL is strictly greater than the refetch interval (same source), so `ConsoleProperties` enforces that cross-field rule at binding and start-up fails with a property-named message; `refreshAheadCache(false)` turns off the builder's default refresh-ahead mode (`refreshAhead = true`, which schedules background refreshes), so the only fetches are the ones a request triggers. `DefaultResourceRetriever` uses the JDK's `HttpURLConnection` with those timeouts; no `RestTemplate` or second HTTP client library is introduced. The JWKS fetch happens on a request thread outside any database transaction (the decoder runs in the security filter chain before any controller). **VERIFY AT IMPLEMENTATION**: the `JWKSourceBuilder` method names, millisecond units, the TTL-greater-than-interval check and the two-per-interval rate limit (all checked on 2026-12-04 in the Connect2id source on `master`, https://bitbucket.org/connect2id/nimbus-jose-jwt/src/master/src/main/java/com/nimbusds/jose/jwk/source/) in the `nimbus-jose-jwt` version the Spring Security 7.1.2 BOM resolves (not yet in `backend/gradle.lockfile`, because Spring Security is not a dependency before A.2; read the version from the A.2 lockfile diff) (https://javadoc.io/doc/com.nimbusds/nimbus-jose-jwt/latest/com/nimbusds/jose/jwk/source/JWKSourceBuilder.html), and the `JwkSourceJwtDecoderBuilder.jwsAlgorithm` method in 7.1.2; Keycloak's access-token `typ` claim value (`Bearer`) on a real token in A.9.

**Internal transport (D-A18).** Public traffic is TLS-terminated at Caddy. For the single-host beta only, the BFF → Keycloak token endpoint, BFF → backend console API and backend → Keycloak admin/token endpoints use plain HTTP on internal Docker bridge networks. Root or `docker`-group users on the beta host, or a compromised container on the same bridge, can observe client secrets, authorization codes, access and refresh tokens, and Keycloak admin-client credentials. The compensating controls are a single-tenant host, internal networks with fixed subnets, nftables egress and host-input policy, no published internal ports and short token lifetimes; they do not provide transport confidentiality against these observers. Require TLS (or mTLS) on these hops before paid production, before adding a second host or backend instance, or after any host compromise. The admin client described in A.7 H.2 is subject to the same boundary. The maintainer accepted D-A18 on 2026-12-04 (Q-A15 decided).
**H.3 User provisioning** (`UserProvisioningService.resolve`): one indexed read `SELECT id, email, email_verified, display_name, status, last_seen_at, email_claims_iat, email_claims_conflicted FROM users WHERE identity_provider = 'keycloak' AND subject = ?`. If the stored row is not `ACTIVE` → throw `ConsoleUserInactiveException` → 401.
- **No-write fast path:** when the stored row exists, is `ACTIVE`, `!row.emailClaimsConflicted()`, `row.emailClaimsIat() != null`, **`!principal.issuedAt().isAfter(row.emailClaimsIat())`** (the incoming token is **not** newer than the stored watermark — tokens with `principal.issuedAt() > row.emailClaimsIat()` must still advance `email_claims_iat` even when claims match, preventing an `A → B → A` replay race), `(principal.issuedAt().isBefore(row.emailClaimsIat()) || claimsMatch(row, principal))`, and `last_seen_at` is within 60 seconds, return the stored row with no write.
- **Equal-`iat` conflict resolution:** Keycloak 26.8.2 emits `iat` in whole epoch seconds, so two tokens on opposite sides of an email change can share `iat`. When `row != null && row.emailClaimsIat() != null && principal.issuedAt().equals(row.emailClaimsIat())` and `(email_normalized, email_verified, email_claims_conflicted)` conflicts with the stored row (do **not** silently drop same-second updates with `>`, and do **not** let stale replays revert claims with `>=`), resolve outside any transaction via `AuthoritativeUserClaimsLookup` (calling Keycloak OIDC `userinfo` in `A.2` — **VERIFY AT IMPLEMENTATION** on Keycloak `26.8.2` in A.9 that `/userinfo` reflects the live user state on `200`, augmented by `KeycloakAdminClient.getUser` in `A.7`). If Keycloak returns live authoritative claims, run the upsert with `:authoritativeResolved = TRUE` and those live claims (`email_claims_conflicted = FALSE`); if Keycloak is unreachable or returns empty during that same-second conflict, fail closed on verification (`:authoritativeResolved = FALSE`, marking `email_verified = FALSE` and `email_claims_conflicted = TRUE` until live lookup or a strictly newer `iat > u.email_claims_iat` resolves it). Normal requests with `iat > stored.iat` or matching claims never contact Keycloak.

```sql
INSERT INTO users AS u (id, subject, email, email_normalized, email_verified, display_name, last_seen_at, email_claims_iat, email_claims_conflicted)
VALUES (?, ?, ?, lower(?), ?, ?, now(), ?, FALSE)
ON CONFLICT (identity_provider, subject) DO UPDATE SET
    email = CASE
        WHEN u.email_claims_iat IS NULL OR EXCLUDED.email_claims_iat > u.email_claims_iat
             OR (EXCLUDED.email_claims_iat = u.email_claims_iat AND :authoritativeResolved)
            THEN EXCLUDED.email
        ELSE u.email END,
    email_normalized = CASE
        WHEN u.email_claims_iat IS NULL OR EXCLUDED.email_claims_iat > u.email_claims_iat
             OR (EXCLUDED.email_claims_iat = u.email_claims_iat AND :authoritativeResolved)
            THEN EXCLUDED.email_normalized
        ELSE u.email_normalized END,
    email_verified = CASE
        WHEN u.email_claims_iat IS NULL OR EXCLUDED.email_claims_iat > u.email_claims_iat
             OR (EXCLUDED.email_claims_iat = u.email_claims_iat AND :authoritativeResolved)
            THEN EXCLUDED.email_verified
        WHEN EXCLUDED.email_claims_iat = u.email_claims_iat
             AND (u.email_normalized IS DISTINCT FROM EXCLUDED.email_normalized OR u.email_verified <> EXCLUDED.email_verified)
            THEN FALSE
        ELSE u.email_verified END,
    display_name = CASE
        WHEN u.email_claims_iat IS NULL OR EXCLUDED.email_claims_iat > u.email_claims_iat
             OR (EXCLUDED.email_claims_iat = u.email_claims_iat AND :authoritativeResolved)
            THEN EXCLUDED.display_name
        ELSE u.display_name END,
    email_claims_iat = GREATEST(u.email_claims_iat, EXCLUDED.email_claims_iat),
    email_claims_conflicted = CASE
        WHEN u.email_claims_iat IS NULL OR EXCLUDED.email_claims_iat > u.email_claims_iat
             OR (EXCLUDED.email_claims_iat = u.email_claims_iat AND :authoritativeResolved)
            THEN FALSE
        WHEN EXCLUDED.email_claims_iat = u.email_claims_iat
             AND (u.email_normalized IS DISTINCT FROM EXCLUDED.email_normalized OR u.email_verified <> EXCLUDED.email_verified)
            THEN TRUE
        ELSE u.email_claims_conflicted END,
    last_seen_at = now()
WHERE u.status = 'ACTIVE'
RETURNING id, email, email_verified, display_name, status, email_claims_iat, email_claims_conflicted, deletion_email_confirmed, created_at;
```
No row returned (a non-ACTIVE user) → `ConsoleUserInactiveException` → 401 console problem. A token whose `iat` is older than `u.email_claims_iat` therefore never restores a previous `email` or `email_verified = true` flag; newer tokens with matching claims still advance `email_claims_iat` monotonically (`GREATEST`); and any equal-`iat` conflict is decided by live Keycloak lookup (or fails closed to `email_verified = FALSE`, `email_claims_conflicted = TRUE` if unreachable). Email from the token is trimmed, at most 320 characters (longer → stored as null and `emailVerified` treated as false). Display name: `name` claim, control characters removed, at most 120 characters. Concurrent first requests of one subject create exactly one row (unique constraint + upsert). The write runs in its own short transaction; the request's work runs after it.

**H.4 401 problem** (`ConsoleAuthenticationEntryPoint`): status 401, `type urn:hookrelay:problem:console-authentication-required`, title "Unauthorized", detail "A valid bearer token is required.", headers `WWW-Authenticate: Bearer realm="hookrelay-console"` (plus `, error="invalid_token"` when an `Authorization: Bearer` header was present — RFC 6750 section 3), `Cache-Control: no-store`. The detail never names the failed check; the log line names it (class of the `AuthenticationException` and the failed validator's error code only, never the token).

**H.5 Verified-email rule** (`ConsoleUserInterceptor`): resolves the user first via H.3, then for every console handler without `@AllowUnverifiedEmail`, rejects any user whose resolved authoritative `User.emailVerified()` is not `true` with 403 `urn:hookrelay:problem:email-not-verified`, detail "Verify your email address to continue." (so a stale token from before an email unverification/change cannot pass with its cached `email_verified: true` claim). The check runs before `ConsoleContext` is set (H.1). `@AllowUnverifiedEmail` is used on `GET /v1/console/me` (A.2) and `DELETE /v1/console/me` (A.7) only; `ConsolePermissionCoverageValidator` (A.3) fails start-up if it appears on any other handler.

**H.6 Test OIDC provider** (`TestOidcProvider`): generates an RSA-2048 key pair per JVM, serves `/jwks`, `/userinfo` (returning configurable live user claims `(email, email_verified, name)` per subject for equal-`iat` tie-break testing, or connection error/5xx when switched unreachable), and a minimal discovery document on a loopback `com.sun.net.httpserver.HttpServer` (permitted in test code, AGENTS.md section 3.4), mints tokens with `com.nimbusds.jose` (`RS256`, configurable `kid`, claims), mints deliberately broken tokens (`none`, HS256 with the public key as secret, wrong `kid`, expired), counts JWKS and `/userinfo` requests, and can be switched to "unreachable" (returns connection refused).

**H.7 Metrics.** `hookrelay.console.requests{outcome}` with outcomes `authenticated`, `unauthenticated`, `email_unverified` (A.3 adds `forbidden`, `not_found`; A.8 adds `rate_limited`); `hookrelay.console.jwks_fetch_failures` counter (alert in A.9). Tags are bounded; no user, organization or path tags (AGENTS.md section 14).

#### I. Security controls and abuse cases
Tested (J): missing token, malformed header, wrong scheme, expired, not yet valid, wrong issuer, missing audience, wrong `azp`, ID token, refresh token, `alg: none`, HS256 key confusion, unknown `kid` flood, JWKS unreachable (fail closed with 401, never 500 and never accept), API key on a console route (not accepted), bearer token on a machine route (not accepted: `/v1/endpoints` with only a bearer token → 401 API-key challenge), deactivated/deleted user with a still-valid token (401), oversized `Authorization` header (Tomcat's 8 KiB header cap, 400 or 431 as Tomcat answers; documented), console route reached through the public API host (Caddy 404 for `/v1/console/me`, `/v1;x/console/me`, `/v1/console;x/me` and `/v1/%63onsole/me`; the backend answers 400 to the non-canonical forms even if Caddy were bypassed), a console request that fails the verified-email check or (A.8) the request limit followed by a machine request on the same thread (no leaked user, no organization audit row), a machine key on any console route with the console disabled (404, no handler runs), a request path with `;` on a machine route (400, D-A16). Tokens are never logged (`ConsoleJwtDecoderFactory` logs `kid` and validator codes only; a test greps the captured log for the token's signature segment).

#### J. Tests
Unit (`backend/src/test/java/com/hookrelay/auth/console/`):
- `ConsolePropertiesTest`: `givenEnabledWithoutIssuer_whenBound_thenStartupFails`, `givenClockSkewAbove120Seconds_whenBound_thenStartupFails`, `givenDisabled_whenBoundWithoutIssuer_thenAccepted`.
- `ConsoleJwtValidatorsTest` (`@ParameterizedTest` over a `@MethodSource` of broken claim sets): `givenTokenWithBrokenClaim_whenValidated_thenRejectedWithThatValidator` (includes missing `iat`), `givenValidKeycloakShapedToken_whenValidated_thenAccepted`.
- `ConsolePrincipalConverterTest`: `givenEmailLongerThan320_whenConverted_thenEmailNullAndUnverified`, `givenNameWithControlCharacters_whenConverted_thenCharactersRemoved`.
- `ProductionConfigurationGuardTest` (extended): `givenConsoleEnabledWithHttpIssuer_whenPostProcessEnvironment_thenFailsWithCfgAuthOidc`, `givenConsoleEnabledWithoutJwksUri_whenPostProcessEnvironment_thenFailsWithCfgAuthOidc`, `givenConsoleEnabledUnset_whenPostProcessEnvironment_thenFailsWithBooleanMustBeSetRule`.
HTTP integration (`auth/console/ConsoleAuthenticationHttpIntegrationTest`, extends `AbstractHookRelayIntegrationTest`, `@SpringBootTest(webEnvironment = RANDOM_PORT)`, console enabled against `TestOidcProvider`):
- *red first* `givenValidToken_whenGetMe_thenUserProvisionedAnd200NoStore`
- `givenNoAuthorizationHeader_whenCallingEveryConsoleRoute_then401ConsoleProblemDocumented` (iterates every `consoleBearer` operation of `docs/openapi.yaml`)
- `givenExpiredToken_whenGetMe_then401ConsoleProblem`, `givenTokenFromOtherIssuer_whenGetMe_then401ConsoleProblem`, `givenTokenWithoutApiAudience_whenGetMe_then401ConsoleProblem`, `givenTokenOfOtherClient_whenGetMe_then401ConsoleProblem`, `givenIdToken_whenGetMe_then401ConsoleProblem`, `givenUnsignedToken_whenGetMe_then401ConsoleProblem`, `givenHs256TokenKeyedWithPublicKey_whenGetMe_then401ConsoleProblem`, `givenTokenNotYetValid_whenGetMe_then401ConsoleProblem`
- `givenUnknownKidFlood_whenRequested_thenAtMostTwoJwksFetchesPerRefetchInterval`
- `ConsolePropertiesTest` (extended): `givenRefetchIntervalNotBelowCacheTtl_whenBound_thenStartupFails`, `givenZeroOutageTolerance_whenBound_thenStartupFails`; `ProductionConfigurationGuardTest`: `givenJwksCacheTtlBelowOneMinute_whenPostProcessEnvironment_thenFailsWithCfgAuthOidc`
- `givenJwksUnreachableAndCachedKey_whenGetMe_then200`, `givenJwksUnreachableAndUnknownKid_whenGetMe_then401NotServerError`
- `givenApiKeyWithoutToken_whenGetMe_then401ConsoleProblem`, `givenBearerTokenWithoutApiKey_whenListEndpoints_then401ApiKeyChallenge`
- `givenUnverifiedEmail_whenGetMe_then200WithEmailVerifiedFalse`
- `givenDeletionPendingUser_whenGetMe_then401ConsoleProblem`
- `givenSameSubjectTwiceWithinSixtySeconds_whenGetMe_thenNoSecondWrite` (asserts `last_seen_at` unchanged when `iat <= stored.email_claims_iat`)
- *red first* `givenStaleTokenIssuedBeforeNewerClaims_whenProvisioned_thenStoredEmailAndVerifiedFlagNotRegressed` (token `iat = t1` updates `email` / `email_verified`; later replaying an older token `iat = t0 < t1` carrying the prior `email` and `email_verified: true` keeps the stored `email`, `email_verified` and `email_claims_iat` unchanged, updates at most `last_seen_at`, and uses the resolved authoritative `email_verified` for H.5)
- *red first* `givenAtoBtoATokenSequence_whenDelayedBTokenReplayedAfterMatchingNewerAToken_thenWatermarkAdvancedAndClaimsNotRegressed` (`A` stored at `t0`, `t2` arrives within 60 s with matching claims `A` → advances `email_claims_iat` to `t2`; delayed `t1` (`t0 < t1 < t2`) token carrying `B` does not overwrite `A`)
- *red first* `givenConflictingClaimsWithEqualIat_whenAuthoritativeTieBreakConfirmsLiveClaim_thenNewerLiveClaimWinsAndStaleReplayCannotRevert` (store `A` at `iat = t`, issue conflicting `B` at the same whole-second `iat = t` with `/userinfo` returning `B` → `B` persists rather than being discarded; subsequent replay of `A` at `iat = t` sees live `B` and cannot revert)
- *red first* `givenConflictingClaimsWithEqualIatAndKeycloakUnreachable_whenProvisioned_thenFailsClosedWithEmailVerifiedFalseUntilResolved` (conflicting `iat = t` while `AuthoritativeUserClaimsLookup` fails → sets `email_verified = FALSE` and `email_claims_conflicted = TRUE`, returning 403 on verified-only routes until live lookup or a strictly newer `iat > t` clears it)
- `givenConcurrentFirstRequestsOfOneSubject_whenGetMe_thenExactlyOneUserRow` (`testsupport.concurrency.Races`, 16 threads)
- `givenTokenInRequest_whenRejected_thenTokenNotInLogs`
- `givenMachineRoutes_whenCalled_thenNoSpringSecurityHeadersAdded` (asserts absence of `X-Frame-Options`, `Pragma`, `Expires`, `X-XSS-Protection` on `GET /v1/endpoints`, `POST /v1/events`, and the 401/404/429 answers; protects the existing contract)
- `givenApplicationStarted_whenLogInspected_thenNoGeneratedSecurityPassword`
- `givenConsoleResponse_whenInspected_thenExactlyNoStoreAndDefaultSecurityHeaders` (`Cache-Control: no-store` exactly, no `Pragma`, no `Expires`, `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`; for 200, 204, 401, 403 and 404 answers)
- `givenJwksUnreachableWithinOutageTolerance_whenCachedKidUsedAfterCacheTtl_then200` (test properties: cache TTL 2 s, refetch interval 1 s, outage tolerance 60 s — a valid pair under the binding rule; the production minimums apply only through CFG-AUTH-OIDC in `prod`; `Poll` waits past the TTL, no sleep), `givenJwksUnreachableBeyondOutageTolerance_whenGetMe_then401NotServerError`
- `givenRawConsolePathWithPathParameter_whenRequested_then400PathRejected` (`@ParameterizedTest @ValueSource`: `/v1;x/console/me`, `/v1/console;x/me`, `/v1/%63onsole/me`, `/v1/console/./me`), `givenPathParameterInPrefix_whenValidRequestWithKey_then400PathRejectedProblem` (D-A16), `givenHeaderValueWithControlCharacter_whenRequested_then400ProblemBody`
Thread-local cleanup (`auth/console/ConsoleContextLeakHttpIntegrationTest`, `server.tomcat.threads.max=1` and `server.tomcat.threads.min-spare=1` in the test properties so consecutive requests are guaranteed to reuse the one worker thread): *red first* `givenUnverifiedEmailRejected_whenNextRequestOnSameThreadIsMachineMutation_thenNoUserActorAndNoOrganizationAuditRow` (from A.6 on, the machine mutation is `POST /v1/endpoints`; in A.2 the test asserts through a test-only controller that `ConsoleContext.current()` is empty), `givenRateLimitedConsoleRequest_whenNextRequestOnSameThread_thenConsoleContextEmpty` (enabled by A.8; A.2 adds it `@Disabled("A.8")` with the reason), `givenInterceptorThrowsAfterUserResolved_whenNextRequestOnSameThread_thenConsoleContextAndMdcEmpty` (a test interceptor ordered after `ConsoleUserInterceptor` throws), `givenConsoleRequestCompleted_whenNextMachineRequest_thenTenantContextIsTheMachineTenant`. Unit: `RequestContextCleanupFilterTest` — `givenChainThrows_whenFiltered_thenAllContextsCleared`.
Management port (`config/ManagementPortSecurityIntegrationTest`): `givenManagementPort_whenReadinessProbed_thenUnchangedStatusAndHeaders` (readiness, liveness, `/actuator/prometheus` on the management port: status, content type and the absence of Spring Security headers equal the pre-step values recorded in the test).
Disabled-console regression (`auth/console/ConsoleDisabledHttpIntegrationTest`): `givenConsoleDisabled_whenGetMe_then401ApiKeyChallengeAsBefore`, `givenConsoleDisabled_whenAnyConsoleRouteWithApiKey_then404AndNoRowChanged` (`@ParameterizedTest @MethodSource` over every `consoleBearer` operation of `docs/openapi.yaml`, with path variables filled with the key's own organization and project IDs; asserts 404 "No route" and unchanged row counts of every table; later steps' routes join automatically), `ConsoleBeansConditionalTest` — `givenConsoleDisabled_whenContextStarted_thenNoConsoleBeanExists`.
Existing suites keep every assertion about machine operations (`HttpSecurityIntegrationTest`, `ApiStatusContractIntegrationTest`, `OpenApiContractTest`, `RequestIdFilterIntegrationTest`): the only edits are the per-scheme operation filters and counts of F; the new D-A16 case is a new test.
Scripts: `scripts/test_verify_compose_prod.py` `test_givenApiSiteWithoutConsoleBlock_whenChecked_thenViolation`, `test_givenApiSiteConsoleBlockWithPlainPathMatcher_whenChecked_thenViolation` (the block must use the `path_regexp` of D); live smoke asserts `GET https://api.localhost/v1/console/me`, `/v1;x/console/me` and `/v1/console;x/me` → 404 from Caddy.

#### K. Documentation, runbooks and ADR
- `docs/dependency-review.md`: admission record for `spring-boot-starter-security-oauth2-resource-server` (Section 12 of this plan), lockfile diff summary, verification-metadata review notes.
- ADR-016 gets a dated amendment line: "Amended by ADR-029: `/v1/console/**` is admitted by the Spring Security resource-server chain; every other path is unchanged."
- Append:

> **ADR-029: Console API authentication — Spring Security resource server beside default-deny API-key admission**
>
> *Context.* ADR-016 chose servlet filters without Spring Security for the machine API and planned Spring Security for dashboard users (decision D-07). The dashboard's BFF calls the backend with Keycloak access tokens (ADR-028). Bearer-token validation (JWKS retrieval and caching, signature algorithms, issuer, audience, time checks) is security-critical code that the Spring Security project maintains and tests.
>
> *Decision.* Add `spring-boot-starter-security-oauth2-resource-server` (Spring Boot 4 name; Spring Security 7.1.2 managed by the Boot 4.1.2 BOM). Two filter chains: `/v1/console/**` requires a JWT that is RS256-signed by the realm's JWKS, has issuer `hookrelay.console.oidc.issuer`, audience `hookrelay-api`, `azp` `hookrelay-dashboard`, `typ` `Bearer`, a non-null `iat`, a valid lifetime within 30 s skew, and a subject; every other path is passed through with Spring Security's headers, sessions and CSRF disabled, and keeps the `X-Api-Key` admission filter of ADR-016, which no longer authenticates console paths and accepts a console path only in canonical form (no `;`, `%` or dot segment in the raw URI). Spring Security's `StrictHttpFirewall` stays at its defaults for every request; a deliberate machine-API contract change follows: a non-canonical path that the admission filters let through (for example `/v1;x/events` with a valid key) is now answered 400 "Request path is not acceptable" with the existing problem body (written by a `RequestRejectedHandler`), where it used to be resolved and served; the project request allowance has already been charged for such a request. CSRF protection is disabled on the console chain because it accepts no cookie. JWKS keys come from a Nimbus `JWKSourceBuilder` source with a 5-minute cache, rate limiting at most two fetches per 30-second interval (Nimbus semantics: one spare fetch for key rotation), refresh-ahead caching disabled (no background executor), and a 1-hour outage tolerance, fetched with the JDK HTTP client (no `RestTemplate`). Console thread-locals (`ConsoleContext`, `TenantContext`, MDC `userId`) are cleared by a servlet filter's `finally` block, because `HandlerInterceptor.afterCompletion` does not run for an interceptor whose `preHandle` threw. Every console bean is conditional on `hookrelay.console.enabled`. Console responses carry exactly `Cache-Control: no-store` (Spring Security's cache-control writer is disabled on the console chain). Users are provisioned monotonically by `iat` on first and subsequent use from the token (subject, email, verification flag, name, `email_claims_iat`) so newer matching tokens still advance `email_claims_iat`, older tokens cannot restore an earlier email or verified flag, and rare same-second `iat` claim conflicts break ties against live Keycloak (failing closed on `email_verified` if unreachable). New console errors use typed problem URIs `urn:hookrelay:problem:<slug>` (decision D-A13); existing responses keep `about:blank`. The console is off unless `hookrelay.console.enabled=true`, and Caddy answers 404 for `/v1/console/*` on the public API host, so only the BFF on the internal network reaches it. Internal console and Keycloak transport follows the beta-only risk decision D-A18.
>
> *Consequences.* Spring Security joins the runtime classpath (admission record in `docs/dependency-review.md`); its default headers apply to console responses only, and its firewall to every request (the `;`-path contract change above, documented in `docs/openapi.yaml`). Console request bodies are buffered up to the 264 KiB cap by `RequestBodySizeLimitFilter` before the token is checked, the reverse of D-07's order for machine routes; this is accepted because only the BFF on the internal network reaches the console. Two credentials coexist without exchange: an API key never opens a console route and a token never opens a machine route (tested). JWKS retrieval is a network call outside any database transaction; an unreachable Keycloak fails console requests closed (401) once a token's key is not cached. A future public user API (for a CLI) would need its own client and audience and a review of the Caddy block.

#### L. Verification commands and PR evidence
```
cd backend && ./gradlew --no-daemon dependencies --configuration runtimeClasspath > /tmp/runtime-deps.txt
cd backend && ./gradlew --no-daemon dependencyInsight --dependency nimbus-jose-jwt --configuration runtimeClasspath
cd backend && ./gradlew --no-daemon spotlessApply spotlessCheck
cd backend && ./gradlew --no-daemon test --tests 'com.hookrelay.auth.console.*'
cd backend && ./gradlew --no-daemon clean check bootJar
cd backend && ./gradlew --no-daemon dependencyCheckAnalyze   # NVD_API_KEY required; report "not verified" if it cannot run
cd backend && ./gradlew --no-daemon cyclonedxBom
python3 scripts/verify-compose-prod.py && python3 scripts/verify-compose-prod.py --live --image hookrelay-review:local --keycloak-image hookrelay-keycloak:local
python3 scripts/verify-compose.py --image hookrelay-review:local --fanout
```
PR evidence: red run of the first test; the lockfile and verification-metadata diffs with the reviewed artifact list; the filter-order log; dependency-check result (or "not verified" with the reason); Caddy 404 line from the live smoke.

#### M. Acceptance criteria
1. Every J test passes; the red-first test failed on the parent commit.
2. With `hookrelay.console.enabled=false`, `ConsoleDisabledHttpIntegrationTest` and `ConsoleBeansConditionalTest` pass, and no assertion about the status, headers or body of a machine operation is changed anywhere in the pre-existing suite (the every-operation tests change only which operations they iterate and their per-scheme counts, F; D-A16's new behaviour is pinned by a new test).
3. No Spring Security header appears on any machine-route response (`givenMachineRoutes_whenCalled_thenNoSpringSecurityHeadersAdded`).
4. Each of the 13 token-rejection cases of I returns 401 with the console problem and the `Bearer` challenge; none returns 500.
5. JWKS fetches for unknown `kid` values are bounded at two per refetch interval (Nimbus `RateLimitedJWKSetSource` semantics) as tested; an invalid TTL/interval pair fails start-up; cached keys keep validating within the outage tolerance and fail closed (401) beyond it.
6. `OpenApiContractTest` passes with the new operation, scheme and components; every documented status of `get /v1/console/me` has a proof.
7. `ProductionConfigurationGuard` CFG-AUTH-OIDC cases pass; the message lists property names only and carries the CFG number assigned at implementation.
8. Caddy returns 404 for `/v1/console/*` on the API host (live smoke).
9. Lockfile and verification metadata contain only the reviewed new artifacts; dependency-check reports no unresolved CVSS ≥ 7.0 finding (or is reported "not verified").
10. ADR-029 appended; ADR-016 amendment line present; `./gradlew clean check bootJar` green.
11. No console thread-local survives a request: the four `ConsoleContextLeakHttpIntegrationTest` cases enabled in this step pass with a one-thread Tomcat pool.
12. The management port's readiness, liveness and Prometheus responses are unchanged (`ManagementPortSecurityIntegrationTest`).
13. Firewall rejections answer the existing 400 problem body with `Cache-Control: no-store`, never an empty body; console paths in non-canonical form answer 400 from the backend and 404 from Caddy.
14. Console responses carry exactly `Cache-Control: no-store` plus the two listed default headers; machine responses carry none of Spring Security's headers.
15. A token whose `iat` is older than `users.email_claims_iat` cannot overwrite `email`, `email_normalized`, `email_verified` or `email_claims_iat`; newer matching tokens still advance `email_claims_iat`; and equal-`iat` conflicting claims resolve against live Keycloak or fail closed (`email_verified: false`, `email_claims_conflicted: true`) (J).

#### N. Risk, rollback and scope
- Risk HIGH: authentication code and a new framework on the request path. Independent review covers H.1, H.2 and the filter order.
- Rollback: set `HOOKRELAY_CONSOLE_ENABLED=false` (no console bean exists; behaviour returns to the pre-step state apart from the firewall's D-A16 rejections, without a redeploy of code); full rollback = revert the PR; the `users` table stays (forward-only, harmless).
- Not here: memberships and permissions (A.3), rate limits (A.8), Keycloak end-to-end tokens (A.9), the BFF (F.2).
- Alternatives rejected: a relaxed firewall matching `AdmissionPath` (keeps today's `;` behaviour but leaves the console reachable through `;` forms if the other controls regress; Q-A14); a dedicated internal console connector on its own port (strongest reachability control, but changes the nft rules and the BFF's backend URL in all three plans; recorded as the alternative in Q-A14); `withJwkSetUri(...)` with a Spring `Cache` (no refetch rate limit or outage tolerance); clearing contexts in `afterCompletion` (skipped when `preHandle` throws).
- Completion gate: **PASS** when criteria 1 to 14 hold and the independent review approved H.1, H.2 and the filter order; **FAIL** if any existing assertion about a machine operation was weakened or removed outside the D-A16 case, or if the independent review is missing (HIGH step).

#### O. Implementation record (2026-12-05)
Facts verified while implementing A.2 against the resolved Spring Security 7.1.2, nimbus-jose-jwt
10.9.1 and Spring Boot 4.1.2 sources and the pinned Caddy 2.11.9 image, and where the implementation
differs from D to J above. The code and ADR-029's implementation notes are authoritative for the
details.
- Rule numbers: *CFG-AUTH-OIDC* is **CFG-14**; `hookrelay.console.enabled` joins CFG-10. Q-A14 / D-A16
  approved 2026-12-05.
- D-A16 forms: besides `;` and `%25`, the 7.1.2 firewall also refuses an encoded period (`%2e`), an
  encoded semicolon (`%3b`) and a decoded U+2028 or U+2029 that `AdmissionPath` admits, and a
  method outside `DELETE, GET, HEAD, OPTIONS, PATCH, POST, PUT` (for example `PROPFIND`); each is a 400 with the existing problem body
  (`HttpSecurityIntegrationTest`, `OpenApiContractHarnessTest`; documented in `docs/openapi.yaml`).
  `givenPathParameterInPrefix_whenOversizedBodyWithKey_thenReturns413` was run and is unchanged.
  The firewall's lazy header checks inside the console chain reach `PathRejectedRequestHandler`
  (400 path problem with `no-store`); on a machine route the rejection surfaces in Spring MVC and is
  mapped by `ApiExceptionHandler` to 400 "Request header or parameter is not acceptable" without a
  cache header (the documented machine 400).
- H.1: the default chain is a `DefaultSecurityFilterChain` with no filter at all rather than an
  `HttpSecurity` chain with every feature disabled: the same behaviour with no header writer,
  session, exception-translation or anonymous filter left on machine requests. Spring Security
  7.1.2's default headers include `X-XSS-Protection: 0`; the console chain disables it so console
  answers carry exactly the three headers of criterion 14. `BearerTokenAuthenticationFilter` rethrows
  `AuthenticationServiceException` (a JWKS outage would be a 500) unless its failure handler is told
  otherwise; an object post-processor does so. `UserDetailsServiceAutoConfiguration` backs off.
- H.2: `MappedJwtClaimSetConverter` fills a missing `iat` with `exp` minus one second, so a Nimbus
  claims-set verifier refuses a raw token without `iat`; `JwtTimestampValidator` needs
  `setAllowEmptyExpiryClaim(false)`. `JWKSourceBuilder` takes milliseconds, `rateLimited` allows two
  fetches per interval and `build()` refuses a TTL that is not above the interval.
  `DefaultResourceRetriever` also reads `file:` URLs, so the binding accepts only `http(s)`.
- H.3: `AuthoritativeUserClaimsLookup.lookup` takes the access token as a second argument (the OIDC
  userinfo request needs it); the userinfo endpoint is the JWKS URI's `userinfo` sibling.
- Configuration: issuer and JWKS URI bind as text, validated as URIs (Boot leaves an empty `URI`
  value unbound, which `ignoreUnknownFields = false` turns into a start-up failure).
- OpenAPI: `ConsoleForbidden` and `EmailNotVerified` are added by A.3 with the first operation that
  answers them, because `OpenApiContractTest` requires every component to be referenced and proven.
  The console 401 and 500 components carry the typed URN and `about:blank` respectively.
- J: `givenRateLimitedConsoleRequest_whenNextRequestOnSameThread_thenConsoleContextEmpty` is not
  added as `@Disabled` (the build fails on skipped tests); A.8 adds it. A fourth leak case
  (inactive user) is enabled instead. The oversized `Authorization` header is answered by Tomcat
  (400 or 431) before any token check.
- G: the backend does not mount `hookrelay.console.keycloak-admin.client-secret` yet (A.7 reads it;
  the binding would refuse the unknown key). `deploy.sh` requires `HOOKRELAY_CONSOLE_ENABLED`;
  `docker-compose.yml` enables the console locally against the local Keycloak.
- Caddy 2.11.9 matches `path_regexp` on the unescaped, cleaned path (checked with the pinned image:
  `/v1;x/console/me`, `/v1/console;x/me`, `/v1/%63onsole/me`, `/v1%3Bx/console/me`,
  `/v1/./console/me`, doubled slashes all 404), so the expression of D needs no encoded variant.
- Review fix (2026-12-07, PR #48 review, comment 3): `OPTIONS` on a console path reached
  `ConsolePermissionInterceptor` with Spring MVC's built-in OPTIONS handler (a handler method
  without `@ConsolePermission`) and was refused as a wiring fault: 500 and an ERROR stack trace
  (403 for an unverified email). Both console interceptors now pass an `OPTIONS` request whose
  handler is not a console handler (`ConsoleUserInterceptor.implicitOptions`), after the security
  chain validated the token: the answer is Spring MVC's empty 200 with the path's `Allow` and the
  console headers, as on the machine API, or the 404 of an unknown path, and no user is
  provisioned, charged or read. Without a valid token it stays the console's 401; there is still no
  CORS (no `Access-Control-*` header) and CSRF is unchanged. A console handler that matched
  `OPTIONS` would keep every check, because every console handler carries `@ConsolePermission`.
  `x-unmatched-requests` documents it; `ConsoleAuthenticationHttpIntegrationTest` "OPTIONS" (every
  console path, verified and unverified email, no user row, no request window, no ERROR line).
- Review fix (2026-12-07, PR #48 review, comments 14 and 15): eight console operations with a JSON
  body (`POST /v1/console/organizations`, `PATCH .../organizations/{organizationId}`,
  `PATCH .../members/{userId}`, `POST .../invitations`, `POST /v1/console/invitations/accept`,
  `POST .../organizations/{organizationId}/projects`, `PATCH /v1/console/projects/{projectId}`,
  `POST .../api-keys`) now document their 415 (`ConsoleUnsupportedMediaType`), and
  `GET /v1/console/organizations` its firewall 400 (`PathRejected`). `OpenApiContractTest` gains
  two rules: every operation with a `requestBody` declares 415 (the console component on console
  operations), and every console operation declares 400.
  `ConsoleFailureHttpIntegrationTest.givenTextPlainBody_whenCallingConsoleOperationWithBody_then415Documented`
  sends `text/plain` to each of the 12 console operations with a body as an owner;
  `ConsoleAuthenticationHttpIntegrationTest`'s control-character case covers the new 400.

- Review fix (2026-12-07, PR #48 review, comment 21): CFG-14 and CFG-16 accepted plain `http://`
  to any host without a dot, which included `localhost` and bracketed IPv6 literals such as
  `http://[fd00::1]:8080`. Plain `http://` now needs an internal service name
  (`ProductionConfigurationGuard.isInternalServiceName`): one DNS label of letters, digits and
  hyphens that starts with a letter and does not end with a hyphen, and is not `localhost`. Any
  service or alias name passes, so the deployment's edge-only alias `keycloak-edge` is accepted
  (tested) as `keycloak` was; IPv4, integer (`2130706433`, `0x7f000001`) and IPv6 literals and
  `localhost` are refused. `https://` URLs are unchanged.
- Review fix (2026-12-07, PR #48 review, comment 20): `setJwtValidator` replaced Spring Security
  7.1's `JwtValidators.createDefault()`, which also holds the `typ` header check
  (`JwtTypeValidator`, present in the resolved spring-security-oauth2-jose 7.1.2) and the X.509
  `cnf` binding check. `ConsoleJwtDecoderFactory.validator` is now built with
  `JwtValidators.createDefaultWithValidators`, so both defaults apply again (`typ` header `JWT` or
  absent, as Keycloak signs; a certificate-bound token without its client certificate is refused),
  while the console's own lifetime check keeps its skew and required `exp`. The claim-level
  `typ == "Bearer"` check stays. Tests: `ConsoleJwtValidatorsTest` (other `typ` headers, no `typ`
  header, a `cnf` claim), red against the previous validator.
- Follow-up (2026-12-11, finding R9.1-D3 of `docs/verification/FAILURE_INJECTION_EVIDENCE.md`;
  the maintainer decided the same day that it blocks S-A3 and Gate B and assigned it to A.2): the
  refetch for an unknown `kid` ran on the request thread. Nimbus's `JWKSetBasedJWKSource` asks
  `CachingJWKSetSource` for a newer set, which fetches on the calling thread while every other
  caller waits for its lock up to the cache-refresh timeout (the 2 s read timeout), so while the
  JWKS was slow a wave of such tokens at least `server.tomcat.threads.max` strong held every
  request thread for about 2 s and delayed cached-kid console and machine requests alike.
  Configuring Nimbus alone cannot fix it in 10.9.1: the refresh timeout of `cache(ttl, timeout)`
  also bounds the waiters for the first fetch and the post-TTL refresh, so lowering it would refuse
  valid cached-key tokens while Keycloak is slow, and the thread that wins the lock still fetches
  on its own thread; refresh-ahead refreshes only ahead of TTL expiry. `BoundedUnknownKidJwkSource`
  therefore replaces only the builder's outer `JWKSetBasedJWKSource` around the unchanged chain
  (cache, rate limit, outage tolerance, retriever): the cached-set read is unchanged, and the
  unknown-`kid` refresh runs as one shared task on a virtual thread (at most one in flight, no
  executor or queue); the request waits at most `hookrelay.console.oidc.jwks-unknown-kid-wait`
  (new, default 100 ms, 0 to 1 s), then fails with `JWKSetUnavailableException`, the console's
  existing 401. The refresh carries on and caches its result, so a rotated key validates on a
  retry; the fetch bound is still the rate limit's two per interval. 100 ms: a healthy JWKS fetch
  on the internal network takes milliseconds, so a rotation's first token still validates at once
  (`ConsoleKeycloakE2ETest`), while the request-thread time an unknown-`kid` token costs while a
  refetch is in flight drops twentyfold (48 threads then need about 480 such requests a second to
  stay saturated, against 24). That window exists only while one of the at most two refetches per
  30 s interval runs, each bounded by the connect and read timeouts; outside it an unknown-`kid`
  request fails on the rate limit at once, before and after the fix.
  Tests: `BoundedUnknownKidJwkSourceTest`, `ConsoleJwksSlowEndpointHttpIntegrationTest` (S-A3's
  strong form: 6 request threads, a wave of 10, a held JWKS; red before the fix with the cached-kid
  request at 2.004 s), `ConsoleJwksKeyRotationHttpIntegrationTest`. No API response changes.
- Independent review of the R9.1-D3 fix (2026-12-11, approved, no blocker or high finding) and
  the maintainer's decisions of the same day:
  - S-A3's pass criterion in `docs/verification/phase-a-identity.md` section 8 is restated to
    what the fix guarantees: each unknown-`kid` request holds a request thread for at most
    `jwks-unknown-kid-wait`, and cached-`kid` console and machine API latency stay below 1 s while
    a wave larger than `server.tomcat.threads.max` runs. "`tomcat_threads_busy_threads` below its
    maximum" is dropped: such a wave fills the pool for about the wait per round.
  - Accepted: a key rotation during a Keycloak slowdown longer than the wait signs the users whose
    token carries the new key out once, because the BFF ends the session on a console 401 (H.9).
    No BFF retry is added, since it would weaken that rule; the default stays 100 ms.
  - Not a defect on nimbus-jose-jwt 10.9.1 (raised in the first report): an unknown-`kid` flood
    cannot make the post-TTL refresh fail for a whole refetch interval, because every fetch that
    passes the rate limit and returns re-caches the set and resets its TTL (a 6 s flood against
    the real chain in the review had no failed cached-`kid` request). Do not raise it again.
  - Review fixes: an `Error` of the refetch is rethrown, not turned into a 401; the refetch runs
    with a copy of the starting request's MDC (its `requestId`) and clears it; the new untagged
    counter `hookrelay.console.jwks_unknown_kid_wait_expiries` counts expired waits
    (`docs/observability.md`); the S-A3 regression test sends a wave of 18 (three times the
    pool), so the full pool stays observable for about 300 ms, and its cached-`kid` and machine
    requests answer in about 300 ms; `ConsoleKeycloakE2ETest` runs with a 1 s wait, so its
    first-request rotation assertion depends on the console, not on the CI runner's Keycloak
    latency.
  - Follow-ups: the JWKS fetch has no total deadline (the read timeout applies per read, so an
    endpoint that trickles bytes keeps the refetch, and now only its virtual thread, alive);
    pre-existing, the fix makes it strictly better; add one with the next retriever change. The
    first fetch after start-up and the refresh after the cache TTL still run on a request thread,
    bounded by the JWKS timeouts as before.
---

### Step A.3 — Organizations, memberships, roles and permissions; last-owner invariant; organization audit log; organization and member console API

**Effort:** L · **Risk:** HIGH · **Independent review:** required · **ADR:** ADR-030, ADR-031

#### A. Objective
Give organizations members with one of four roles, enforce the role → permission matrix of Section 6 on every console route by default, keep at least one owner per organization in the database, record every console mutation in an append-only audit log, and expose the organization, member and audit routes of Section 6.3.

#### B. Preconditions
A.2 merged. The maintainer has approved (or changed) the PROPOSED limits: `max-owned-per-user` 5, membership cap per user 100, audit retention 400 days.

#### C. Existing implementation (verify on the branch before writing)
- `organizations(id, name, created_at)` (V1), `projects(organization_id …)`; no membership tables.
- `organization/package-info.java` only.
- `delivery/application/KeysetCursor` and `InvalidCursorException` (ADR-023): generic `(created_at, id)` and sequence cursors with a scope binding; `ApiExceptionHandler` maps `InvalidCursorException` to 400 "Invalid cursor".
- `retention/RetentionJob`, `RetentionStore`, `RetentionProperties` (R5.2, ADR-021 addendum): batched rules, `lock_timeout 2s`, `statement_timeout 10s`.
- A.2's `ConsoleContext`, `ConsoleUserInterceptor`, `ConsoleWebConfiguration`.

#### D. Files
Move (no behaviour change, one commit): `delivery/application/KeysetCursor` → `common/pagination/KeysetCursor`; rename its record `DeliveryPosition` → `TimeIdPosition`; `delivery/application/InvalidCursorException` → `common/pagination/InvalidCursorException`; update delivery call sites, `KeysetCursorTest` (moved to `common/pagination`), the exception handler import. `common` keeps no feature import.

Create in the leaf package `com.hookrelay.console` (Section 5.11): `Role` (enum `OWNER`, `ADMIN`, `DEVELOPER`, `VIEWER`; `rank()`; `permissions()` returning an `EnumSet<Permission>` exactly as Section 6.2; `fromDatabase(String)` / `databaseValue()` lower-case), `Permission` (Section 6.1), `ConsolePermission` (annotation, below), `ConsoleMutationGuard` (interface: `void lockActiveOrganization(UUID organizationId)` and `void lockActiveOrganizationOfProject(UUID projectId)`, both running `SELECT 1 FROM organizations WHERE id = ? AND deactivated_at IS NULL FOR NO KEY UPDATE` and throwing the 404 exception when no active row is locked). `ConsoleCaller` gains `organizationId`, `projectId` and `Role`.

Create (`com.hookrelay.organization`):
- `domain/RoleChangePolicy` (the rank rule and the self rule of Section 6.2 as pure functions `boolean mayChange(Role actor, Role targetCurrent, Role targetNew, boolean self)` and `mayRemove(Role actor, Role target, boolean self)`), `domain/AuditAction` (enum: `ORGANIZATION_CREATED`, `ORGANIZATION_RENAMED`, `ORGANIZATION_DEACTIVATED`, `MEMBERSHIP_ADDED`, `MEMBERSHIP_ROLE_CHANGED`, `MEMBERSHIP_REMOVED`, `MEMBERSHIP_LEFT`, `INVITATION_CREATED`, `INVITATION_REVOKED`, `INVITATION_ACCEPTED`, `PROJECT_CREATED`, `PROJECT_RENAMED`, `API_KEY_CREATED`, `API_KEY_REVOKED`, `ENDPOINT_CREATED`, `ENDPOINT_UPDATED`, `ENDPOINT_ENABLED`, `ENDPOINT_DISABLED`, `ENDPOINT_DELETED`, `ENDPOINT_SECRET_ROTATED`, `SUBSCRIPTION_ADDED`, `SUBSCRIPTION_REMOVED`, `DELIVERY_REPLAYED`, `USER_DELETED`; Phase B adds its own), `domain/AuditTargetType`, `domain/Organization`, `domain/Membership` records.
- `repository/OrganizationRepository`, `repository/MembershipRepository`, `repository/OrganizationAuditRepository` (JdbcTemplate, parameterized SQL, organization predicate in every statement).
- `application/OrganizationService` (create, list for user, get, rename), `application/MembershipService` (list, change role, remove, leave), `application/ConsoleAccessService` (`OrganizationAccess authorizeOrganization(UUID userId, UUID organizationId, Permission p)`, `ProjectAccess authorizeProject(UUID userId, UUID projectId, Permission p)`; records `OrganizationAccess(UUID organizationId, Role role)`, `ProjectAccess(UUID organizationId, UUID projectId, Role role)`), `application/OrganizationAuditService` (`record(...)`, asserts an active transaction like `DeliveryStoreEndpointDeliveryHooks` does), `application/OrganizationMutationGuard implements console.ConsoleMutationGuard` (the first-lock statement of Section 5.6, which also re-reads the caller's membership and role from `ConsoleContext` and throws 404/403 like the interceptor); configuration additions are in `console.ConsoleProperties` (`organizations.maxOwnedPerUser`, `memberships.maxPerUser`).
- Exceptions (`application/`): `OrganizationNotFoundException` (404), `MemberNotFoundException` (404), `InsufficientRoleException` (403, typed), `LastOwnerException` (409, typed), `OrganizationLimitReachedException` (409, typed), `MembershipLimitReachedException` (409, `urn:hookrelay:problem:organization-limit-reached` reused with detail "Membership limit reached").
- `console/ConsolePermission` (annotation in the leaf package: `Permission value()`, `Scope scope()`; `enum Scope { ORGANIZATION, PROJECT, AUTHENTICATED }`), `api/ConsolePermissionInterceptor` (H.4), `api/ConsolePermissionCoverageValidator` (`SmartInitializingSingleton`: every handler method mapped under `/v1/console/**` carries `@ConsolePermission`, or start-up fails with the list of offending methods), `api/OrganizationConsoleController`, `api/MemberConsoleController`, `api/OrganizationAuditConsoleController`, DTO records (F).
- Migrations `V<next>__projects_organization_unique.sql` and `V<next+1>__organizations_memberships_audit.sql` (E).
- `docs/identity-operations.md` — operator procedures: assign an owner to a legacy organization (SQL in H.7), reactivate an organization, read the audit log by SQL.

Change:
- `auth/console/api/ConsoleMeController` + `ConsoleMeResponse` — add `memberships` (F), read through `console/ConsoleMembershipQuery` (interface in the leaf package: `List<MembershipSummary> activeMembershipsOf(UUID userId)`, record `MembershipSummary(UUID organizationId, String organizationName, Role role)`), implemented by `organization/application/ConsoleMembershipQueryAdapter`, so `auth` does not depend on `organization` (Section 5.11); annotate `@ConsolePermission(value = …, scope = AUTHENTICATED)`: `AUTHENTICATED` scope uses no permission value; give the annotation a `Permission` default `ORG_READ` ignored for `AUTHENTICATED`, or split into two annotations — implementer's choice, documented in Javadoc.
- `config/ConsoleWebConfiguration` — registers `ConsolePermissionInterceptor` after `ConsoleUserInterceptor`.
- `retention/RetentionProperties` (`organizationAuditAge`, default 400d, minimum 90d), `retention/RetentionStore` + `RetentionJob` (new rule "R6 organization audit", batched delete under `SET LOCAL hookrelay.audit_purge = 'on'`), `application.yml` (key with comment).
- The `api` package exception handler — mappings of the new exceptions; `DataIntegrityViolationException` whose SQL state is `23514` and constraint `ck_organization_has_owner` → 409 last-owner.
- `docs/openapi.yaml`, `OpenApiContractTest`, `docs/architecture.md` (ADR-030, ADR-031), `README.md` (console paragraph), `docs/configuration.md`, `docs/observability.md` (new outcomes).

#### E. Database
`V<next>__projects_organization_unique.sql` (its own migration, so the `projects` lock is not held together with the locks of the next one, ADR-027 rule 6):
```sql
-- Composite tenant key on projects (step A.3, ADR-031): lets organization_audit_events reference a
-- project only within its own organization (the V10 uq_*_project_id pattern).
--
-- Locks taken. ADD CONSTRAINT ... UNIQUE builds a unique index and takes ACCESS EXCLUSIVE on
-- projects for the build; ApiKeyAuthService joins api_keys and projects on every authenticated
-- request and waits for at most the build time. projects holds a few rows per customer, so the
-- build takes milliseconds; lock_timeout bounds the wait for the lock itself.
-- Populated-table safety: (organization_id, id) is unique because id is the primary key.
-- Rollback: additive; an older build ignores the constraint.
SET LOCAL lock_timeout = '5s';

ALTER TABLE projects ADD CONSTRAINT uq_projects_organization_id UNIQUE (organization_id, id);
```
`V<next+1>__organizations_memberships_audit.sql`:
```sql
-- Organizations get members, roles and an audit log (step A.3, ADR-030, ADR-031).
--
-- Locks taken. ALTER TABLE organizations ADD COLUMN (nullable, no default) and ADD CONSTRAINT
-- FOREIGN KEY take ACCESS EXCLUSIVE on organizations for a catalog change; the foreign keys are
-- validated against the new all-NULL columns, a scan of a small table. SHARE ROW EXCLUSIVE on users
-- and projects for the new tables' foreign keys (the previous build writes neither organizations
-- nor projects, so ADR-027 rule 6 holds). ApiKeyAuthService reads api_keys and projects, not organizations, so
-- ingestion does not wait. The new tables are empty.
-- Populated-table safety: organizations holds one row per customer; the scan is short.
-- Rollback: forward-only and additive; an older build ignores the new columns, tables, function and
-- triggers. Existing organizations have no members; they keep working through API keys and get an
-- owner through docs/identity-operations.md.
SET LOCAL lock_timeout = '5s';

ALTER TABLE organizations
    ADD COLUMN created_by_user_id UUID,
    ADD COLUMN updated_at TIMESTAMPTZ,
    ADD COLUMN deactivated_at TIMESTAMPTZ,
    ADD COLUMN deactivated_by_user_id UUID;
ALTER TABLE organizations
    ADD CONSTRAINT fk_organizations_created_by
        FOREIGN KEY (created_by_user_id) REFERENCES users(id),
    ADD CONSTRAINT fk_organizations_deactivated_by
        FOREIGN KEY (deactivated_by_user_id) REFERENCES users(id),
    ADD CONSTRAINT ck_organizations_deactivation
        CHECK (deactivated_by_user_id IS NULL OR deactivated_at IS NOT NULL);

CREATE TABLE organization_memberships (
    organization_id UUID NOT NULL REFERENCES organizations(id),
    user_id UUID NOT NULL REFERENCES users(id),
    role VARCHAR(16) NOT NULL CHECK (role IN ('owner', 'admin', 'developer', 'viewer')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_by_user_id UUID REFERENCES users(id),
    PRIMARY KEY (organization_id, user_id)
);
CREATE INDEX idx_memberships_user ON organization_memberships (user_id, organization_id);
CREATE INDEX idx_memberships_org_created
    ON organization_memberships (organization_id, created_at, user_id);

-- Last-owner invariant (decision D-A10): checked at commit, so an ownership transfer (promote B,
-- then demote A) can run in one transaction in either order. Only a change that can remove an owner
-- fires it, including moving an owner to another organization. A deactivated organization may lose its owners (A.7).
-- The trigger first locks the organization row. Without it, two transactions that each demote a
-- different owner of a two-owner organization could both pass their deferred checks under READ
-- COMMITTED (write skew). With it, the second committer waits for the first; its next query takes
-- a new snapshot after the wait, sees the first demotion and raises. The service path already holds
-- this lock (H.2), so the trigger's lock is a no-op there and the lock order (organizations before
-- memberships) is unchanged; it protects SQL run directly (operator procedures, H.7).
CREATE FUNCTION hookrelay_require_organization_owner() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    affected_ids UUID[];
BEGIN
    affected_ids := ARRAY[OLD.organization_id];
    IF TG_OP = 'UPDATE' THEN
        affected_ids := array_append(affected_ids, NEW.organization_id);
    END IF;
    -- Lock all affected organization rows in ascending ID order, then check both.
    PERFORM 1 FROM organizations WHERE id = ANY(affected_ids) ORDER BY id FOR NO KEY UPDATE;
    IF EXISTS (SELECT 1 FROM organizations o
               WHERE o.id = ANY(affected_ids) AND o.deactivated_at IS NULL
                 AND NOT EXISTS (SELECT 1 FROM organization_memberships m
                                 WHERE m.organization_id = o.id AND m.role = 'owner')) THEN
        RAISE EXCEPTION 'affected organization would have no owner'
            USING ERRCODE = 'check_violation', CONSTRAINT = 'ck_organization_has_owner';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER trg_organization_has_owner
    AFTER UPDATE OF role, organization_id OR DELETE ON organization_memberships
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.role = 'owner')
    EXECUTE FUNCTION hookrelay_require_organization_owner();

CREATE TABLE organization_audit_events (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES organizations(id),
    project_id UUID,
    actor_type VARCHAR(16) NOT NULL CHECK (actor_type IN ('USER', 'OPERATOR', 'SYSTEM')),
    actor_user_id UUID REFERENCES users(id),
    action VARCHAR(48) NOT NULL CHECK (action ~ '^[A-Z][A-Z_]{2,47}$'),
    target_type VARCHAR(24) NOT NULL CHECK (target_type ~ '^[A-Z][A-Z_]{2,23}$'),
    target_id UUID,
    details JSONB NOT NULL DEFAULT '{}'::jsonb
        CHECK (jsonb_typeof(details) = 'object' AND octet_length(details::text) <= 2048),
    request_id VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_audit_actor CHECK ((actor_type = 'USER') = (actor_user_id IS NOT NULL)),
    -- A project can only be named within its own organization (composite tenant key; MATCH SIMPLE
    -- skips the check when project_id is NULL).
    CONSTRAINT fk_org_audit_project FOREIGN KEY (organization_id, project_id)
        REFERENCES projects (organization_id, id)
);
CREATE INDEX idx_org_audit_org_created
    ON organization_audit_events (organization_id, created_at DESC, id DESC);
CREATE INDEX idx_org_audit_created ON organization_audit_events (created_at);

-- Append-only (ADR-031): only the retention purge, which sets hookrelay.audit_purge for its own
-- transaction, may delete; nothing may update.
CREATE FUNCTION hookrelay_forbid_audit_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' AND current_setting('hookrelay.audit_purge', true) = 'on' THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'organization_audit_events is append-only' USING ERRCODE = 'insufficient_privilege';
END
$$;
CREATE TRIGGER trg_org_audit_append_only
    BEFORE UPDATE OR DELETE ON organization_audit_events
    FOR EACH ROW EXECUTE FUNCTION hookrelay_forbid_audit_mutation();
```
Action and target values are validated by the Java enums (the CHECK keeps the column well-formed without a migration per new action). **Lock order** for every console mutation (documented in ADR-030 and asserted by a test): (1) the acting or affected `users` row when the operation is per user (organization creation, invitation acceptance, account deletion), (2) SHA-256 normalized-email advisory lock when creating an invitation or deleting a verified-email account (A.4 H.1, A.7 H.1), (3) `organizations` rows `FOR NO KEY UPDATE` in ascending ID order, always with `deactivated_at IS NULL` when the operation acts on an active organization (no row → 404; Section 5.6 "Re-check under the lock"), (4) `organization_memberships` rows, (5) project-level rows (and, from Phase B, `billing_accounts` rows locked `FOR NO KEY UPDATE` after the organization row, `docs/BILLING_PLAN.md`). The last-owner trigger's `PERFORM … FOR NO KEY UPDATE` on the organization row at commit is consistent with this order (the row is already locked by step 3 on the service path).

#### F. API
All routes: `security consoleBearer`, tag `console`, `Cache-Control: no-store`, problems 401/403/404/500/503 as applicable (429 is added to every console operation by A.8, not here; Section A.2 F). Request bodies: JSON; unknown properties are **ignored**, exactly as on the machine API (the backend runs Boot's default `FAIL_ON_UNKNOWN_PROPERTIES = false`; `application.yml` does not change it, and A.6 reuses the machine DTOs), so the OpenAPI schemas do not declare `additionalProperties: false`; the security property that matters, "no `organizationId` or `projectId` is ever read from a body", holds because no request record has such a field. Bodies are at most 4 KiB by schema (the global 264 KiB body cap applies; a dedicated per-route limit is not needed). Strings are trimmed; control characters (`Character.isISOControl`) → 400.

| Operation | Request | Success | Errors |
|---|---|---|---|
| `GET /v1/console/me` (changed) | — | 200 `ConsoleMe` + `memberships: [{organizationId, organizationName, role}]`, at most 100, ordered by organization name, deactivated organizations excluded | 401 |
| `GET /v1/console/organizations` | — | 200 `{"organizations": [Organization]}` (≤ 100) | 401, 403 email |
| `POST /v1/console/organizations` | `{"name": string 1..120}` | 201 `Organization`, `Location: /v1/console/organizations/{id}` | 400, 401, 403 email, 409 `organization-limit-reached` |
| `GET /v1/console/organizations/{organizationId}` | — | 200 `Organization` | 400 (malformed UUID), 401, 403 email, 404 |
| `PATCH /v1/console/organizations/{organizationId}` | `{"name": string 1..120}` | 200 `Organization` | 400, 401, 403, 404 |
| `GET /v1/console/organizations/{organizationId}/members` | query `limit` 1..100 (default 50), `cursor` | 200 `{"members": [Member], "nextCursor": string or null}` ordered by `joinedAt`, then `userId` | 400 (incl. "Invalid cursor"), 401, 403, 404 |
| `PATCH /v1/console/organizations/{organizationId}/members/{userId}` (annotated `MEMBER_READ`; the service applies `MEMBER_MANAGE` + rank rule for others and the self rule for self) | `{"role": "owner"\|"admin"\|"developer"\|"viewer"}` | 200 `Member` | 400, 401, 403 `insufficient-role`, 404, 409 `last-owner` |
| `DELETE /v1/console/organizations/{organizationId}/members/{userId}` (annotated `MEMBER_READ`; self-leave needs only membership, removing another member needs `MEMBER_MANAGE` + rank rule in the service) | — | 204 | 401, 403, 404, 409 `last-owner` |
| `GET /v1/console/organizations/{organizationId}/audit-events` | `limit` 1..100, `cursor`, optional `projectId` | 200 `{"events": [AuditEvent], "nextCursor"}` newest first | 400, 401, 403, 404 |

Schemas: `Organization {id uuid, name string ≤120, role enum, createdAt date-time}`; `Member {userId uuid, email string|null, displayName string|null, role enum, joinedAt date-time}`; `AuditEvent {id uuid, action string, targetType string, targetId uuid|null, projectId uuid|null, actor {type enum USER|OPERATOR|SYSTEM, userId uuid|null, email string|null}, details object, requestId string|null, createdAt date-time}`. 404 problems use `about:blank` with fixed details ("Organization not found", "Member not found"). A non-member, a deactivated organization and an unknown ID give the same 404.

OpenAPI: the operations above, schemas, `ConsoleForbidden` (typed `insufficient-role`), `LastOwnerConflict`, `OrganizationLimitReached` response components with examples reproduced by named tests (the R7.2 rule). `PROOFS` entries for every documented non-2xx status of every new operation (J lists the tests).

#### G. Configuration and deployment
Keys: `hookrelay.console.organizations.max-owned-per-user` (5), `hookrelay.console.memberships.max-per-user` (100, **APPROVED 2026-12-05**), `hookrelay.retention.organization-audit-age` (400d). No Compose change.

#### H. Behaviour
**H.1 Create organization** (`OrganizationService.create`, one transaction): `SELECT id FROM users WHERE id = ? AND status = 'ACTIVE' FOR NO KEY UPDATE` (serializes one user's concurrent creations; `NO KEY` so that foreign-key checks on the user row — the request limiter's upsert into `console_request_limits.user_id`, membership inserts and audit inserts with `actor_user_id` — do not wait; `console_action_limits.subject_id` has no foreign key); `SELECT count(*) FROM organization_memberships m JOIN organizations o ON o.id = m.organization_id WHERE m.user_id = ? AND m.role = 'owner' AND o.deactivated_at IS NULL` ≥ limit → 409; membership count ≥ `max-per-user` → 409; insert organization (`created_by_user_id`), membership `owner`, audit `ORGANIZATION_CREATED` (`details {"name": …}` is not stored: names can be personal data; details `{}`).

**H.2 Change role** (`MembershipService.changeRole`, one transaction): `SELECT 1 FROM organizations WHERE id = ? AND deactivated_at IS NULL FOR NO KEY UPDATE` (missing → 404); re-read the actor's membership in the transaction (the interceptor's check is repeated to close the time-of-check gap); `SELECT role FROM organization_memberships WHERE organization_id = ? AND user_id = ? FOR UPDATE` (missing → 404); when the target is another member, the actor's role must hold `MEMBER_MANAGE` (else 403 `insufficient-role`) and `RoleChangePolicy.mayChange(actor, current, new, false)` must hold (else 403); when the target is the caller, the self rule applies (`mayChange(actor, actor, new, true)`; raising → 403); when the target is an owner and the new role is not owner, `SELECT count(*) … role = 'owner'` must be ≥ 2 (else 409); update role and `updated_at`; audit `MEMBERSHIP_ROLE_CHANGED` with `details {"from": "admin", "to": "developer"}`. Same role → 200 without update or audit (idempotent).

**H.3 Remove / leave** (`MembershipService.remove`): same locks. The route is annotated `@ConsolePermission(value = MEMBER_READ, scope = ORGANIZATION)`, so any member passes the interceptor (`@ConsolePermission` takes one permission, and developers and viewers do not hold `MEMBER_MANAGE`). Inside the transaction, under the organization lock: when `userId` equals the caller, it is a self-removal (`MEMBERSHIP_LEFT`) and needs no permission beyond membership; otherwise the actor's role must hold `MEMBER_MANAGE` (else 403 `insufficient-role`) and `RoleChangePolicy.mayRemove(actor, target, false)` must hold (else 403). Last-owner rule as H.2; delete the row; audit. Removing a non-existent membership → 404 (not idempotent 204, so a typo is visible). The PATCH route uses the same annotation and service-side rule (H.2).

**H.4 Permission interceptor** (`ConsolePermissionInterceptor.preHandle`): reads the handler's `@ConsolePermission`; for `ORGANIZATION` scope it reads path variable `organizationId`, for `PROJECT` scope `projectId` (a missing variable is a programming error: start-up validation checks that the variable exists in the mapping); calls `ConsoleAccessService` (one SQL statement, Section 5.6; deactivated organizations never match) and checks the permission; only after both checks pass does it store the result in `ConsoleContext` (`organizationId`, `projectId`, `role`) and, for `PROJECT` scope, set `TenantContext.set(new ProjectIdentity(organizationId, projectId, null))` (A.5 makes the actor explicit). It clears nothing in `afterCompletion`: `RequestContextCleanupFilter` clears every context in `finally` (A.2 H.1, D-A17). 404 and 403 are thrown as exceptions so the advice writes the problem. Metric outcomes `forbidden`, `not_found`.

**H.5 Audit writing.** `OrganizationAuditService.record(organizationId, projectId, action, targetType, targetId, details)` reads the actor from `ConsoleContext` (type USER) or takes an explicit `SYSTEM`/`OPERATOR` actor, and the request ID from MDC; it requires an active transaction (throws `IllegalStateException` otherwise) so an audit row commits or rolls back with its mutation. `details` is built from an allowlisted map per action (never free text from the request).

**H.6 Audit read.** Keyset by `(created_at, id)` descending using `common.pagination.KeysetCursor` with scope `"audit", organizationId, projectId-or-empty`; statement binds `organization_id` first; joins `users` for the actor email (null for deleted users).

**H.7 Legacy organizations** (created by SQL before A.3) have no members. `docs/identity-operations.md` gives the operator SQL: look up the user by email (`SELECT id FROM users WHERE email_normalized = lower(:email) AND status = 'ACTIVE'`), then in one transaction insert the owner membership and an audit row with `actor_type = 'OPERATOR'`, action `MEMBERSHIP_ADDED`, details `{"reason": "legacy-owner-assignment"}`. For a deactivated organization that has lost its last owner, this assignment precedes reactivation (A.7 H.3, Q-A16); lock the ACTIVE user and then organization before the INSERT.

#### I. Security controls and abuse cases
- Default deny: a console handler without `@ConsolePermission` stops start-up (`ConsolePermissionCoverageValidatorTest`).
- Cross-organization: every route with another organization's or project's ID → 404, never 403 (no existence oracle) and never data.
- Role escalation: admin → owner, admin changes an admin or owner, developer/viewer any member change, self-promotion by any role → 403; owner demotion of the last owner → 409 (also under concurrency).
- Time-of-check: permission re-checked inside the mutation transaction under the organization lock.
- Body and query injection: unknown JSON properties are ignored, as on the machine API (F); an `organizationId` or `projectId` in a body is never read, because no console request record declares such a field (asserted by `givenBodyWithForeignOrganizationId_whenRenameOrganization_thenPathOrganizationRenamedOnly`).
- Deactivation race: every mutation's first organization lock re-checks `deactivated_at IS NULL` (Section 5.6), so a deactivation that commits between the interceptor and the transaction turns the mutation into a 404.
- Audit integrity: UPDATE and DELETE on `organization_audit_events` fail (trigger) outside the retention purge.

#### J. Tests
Unit (Mockito / pure): `RoleTest` — `@ParameterizedTest @CsvSource` restating Section 6.2 row by row: `givenRoleAndPermission_whenChecked_thenMatchesPlanMatrix`; `RoleChangePolicyTest` — `@ParameterizedTest` over all 4 × 4 × 4 other-member combinations (expected values derived in the test from the rank rule text of Section 6.2) and the 4 × 5 self combinations (expected values restated from the self table of Section 6.2): `givenActorTargetAndNewRole_whenMayChange_thenMatchesRankRule`, `givenActorAndTarget_whenMayRemove_thenMatchesRankRule`, `givenSelfChange_whenMayChange_thenMatchesSelfTable`, `givenSelfLeave_whenMayRemove_thenAllowedForEveryRole`; `ConsolePermissionCoverageValidatorTest` — `givenConsoleHandlerWithoutAnnotation_whenValidated_thenStartupFailsNamingMethod`, `givenProjectScopedHandlerWithoutProjectIdVariable_whenValidated_thenStartupFails`; `OrganizationAuditServiceTest` — `givenNoTransaction_whenRecord_thenIllegalStateException`; `KeysetCursorTest` (moved, unchanged assertions).
Integration (Testcontainers, `organization/repository/MembershipRepositoryIntegrationTest`): `givenLastOwnerDemotedInSql_whenCommitted_thenCheckViolation`, `givenSoleOwner_whenMovedToAnotherOrganizationInSql_thenCommitRejected` (*red first* on a role-only trigger; update only `organization_id`, commit fails with SQLSTATE `23514`, source membership and destination unchanged), `givenTwoOwnersBothDemotedConcurrently_whenCommitted_thenExactlyOneSucceeds` (*red first* against a trigger without the `PERFORM … FOR NO KEY UPDATE` line; two transactions through raw `JdbcTemplate` SQL, **no** explicit organization lock, so it proves the trigger alone; each demotes a different owner of a two-owner organization; a barrier makes both reach `COMMIT` together via `testsupport.concurrency.Races`; exactly one commit succeeds and the other fails with SQL state `23514` and constraint `ck_organization_has_owner`; repeated 20 times in the test to make a missed race visible), `givenAuditRowForProjectOfOtherOrganization_whenInserted_thenForeignKeyViolation`, `givenOwnershipTransferInOneTransaction_whenCommitted_thenSucceeds`, `givenDeactivatedOrganization_whenLastOwnerRemoved_thenAllowed`, `givenAuditRow_whenUpdated_thenRejected`, `givenAuditRow_whenDeletedWithoutPurgeSetting_thenRejected`, `givenAuditRow_whenDeletedWithPurgeSetting_thenDeleted`.
HTTP (`organization/api/OrganizationConsoleHttpIntegrationTest`, `MemberConsoleHttpIntegrationTest`, `OrganizationAuditConsoleHttpIntegrationTest`, `ConsolePermissionMatrixHttpIntegrationTest`):
- *red first* `givenVerifiedUser_whenCreateOrganization_then201OwnerMembershipAndAuditRow`
- `givenUnverifiedEmail_whenCreateOrganization_then403EmailNotVerified`
- `givenOwnerAtLimit_whenCreateOrganization_then409OrganizationLimitReached`, `givenConcurrentCreatesAtLimitMinusOne_whenCreated_thenExactlyOneSucceeds`
- `givenNonMember_whenGetOrganization_then404`, `givenDeactivatedOrganization_whenGetOrganization_then404`, `givenMalformedUuid_whenGetOrganization_then400`
- `givenViewer_whenRenameOrganization_then403InsufficientRole`, `givenAdmin_whenRenameOrganization_then200AndAuditRow`
- `givenAdmin_whenPromoteDeveloperToOwner_then403`, `givenAdmin_whenChangeAdminToViewer_then403`, `givenAdmin_whenChangeDeveloperToViewer_then200`, `givenOwner_whenPromoteAdminToOwner_then200`, `givenSoleOwner_whenDemoteSelf_then409LastOwner`, `givenSoleOwner_whenLeave_then409LastOwner`, `givenDeveloper_whenLeave_then204AndMembershipLeftAudit`, `givenDeveloper_whenRemoveOtherMember_then403InsufficientRole`, `givenViewer_whenLeave_then204`, `givenAdmin_whenDemoteSelfToDeveloper_then200`, `givenDeveloper_whenPromoteSelfToAdmin_then403`, `givenSameRole_whenChangeRole_then200WithoutAuditRow`
- `givenOrganizationDeactivatedAfterAuthorization_whenRenameOrganization_then404AndNothingChanged` (a test spy on `ConsoleAccessService` deactivates the organization in a separate committed transaction after the interceptor's check and before the service's transaction; the same pattern is reused by A.5 for key creation)
- `givenBodyWithForeignOrganizationId_whenRenameOrganization_thenPathOrganizationRenamedOnly`
- `givenConsoleRolesMatrix_whenEveryConsoleRouteCalledByEveryRole_thenStatusMatchesMatrix` (`@ParameterizedTest @MethodSource` built from Section 6.3 restated in the test: route × role → 2xx or 403; member routes appear twice, once with another member as target and once with the caller as target, so "developer removes self → 204" and "developer removes other → 403" are both rows; extended by A.4 to A.7 as routes are added; this is the role-escalation regression net)
- `givenOtherOrganizationsIdsInEveryRoute_whenCalled_then404AndNoRowsChanged` (cross-tenant, every organization-scoped route, asserts row counts unchanged)
- `givenMembersPage_whenCursorFollowed_thenAllMembersOnceInOrder`, `givenCursorOfOtherOrganization_whenUsed_then400InvalidCursor`
- `givenAuditEvents_whenReadByAdmin_thenNewestFirstAndNoSecrets`, `givenDeveloper_whenReadAudit_then403`
- `givenMeWithMemberships_whenGetMe_thenDeactivatedOrganizationsExcluded`
Retention (`retention/RetentionStoreIntegrationTest`, extended): `givenAuditOlderThanAge_whenRetentionRuns_thenDeletedInBatches`, `givenAuditYoungerThanAge_whenRetentionRuns_thenKept`.
Contract: all new proofs registered; `OpenApiContractTest` green.

#### K. Documentation, runbooks and ADR
`docs/identity-operations.md` (H.7 and reactivation); `README.md` console paragraph; `docs/configuration.md`; append ADR-030 and ADR-031:

> **ADR-030: Organizations, memberships, roles and the console permission model**
>
> *Context.* Dashboard users need shared access to an organization's projects with different levels of authority. Keycloak authenticates them (ADR-028); authorization data must sit next to the tenant data it protects so every query can join it, and so it is backed up, restored and audited with it.
>
> *Decision.* Four fixed roles per membership (owner, admin, developer, viewer) map to a fixed set of permissions in code (`Role.permissions()`), restated in `docs/AUTH_PLAN.md` Section 6 and in a parameterized test. Membership changes follow a rank rule: owners may change anyone; admins may manage only developers and viewers and grant only those roles. Members may lower their own role and leave; raising one's own role is refused. An organization that has an owner keeps at least one: the service checks it under the organization row lock and a deferred constraint trigger on `organization_memberships` enforces it at commit; the trigger itself first locks the organization row, so two concurrent demotions cannot both pass (no write skew), and the lock is consistent with the lock order below. Every console mutation's first organization lock is the organization row with `deactivated_at IS NULL`, re-checked inside the transaction, so a deactivation between authorization and mutation turns the mutation into a 404. Every console route declares `@ConsolePermission` with an organization or project scope; a route without it stops start-up. The interceptor resolves the path's organization or project ID only through a membership of the token's user (one SQL statement) and binds the IDs it returns; anything else is 404. Project-scoped console requests set the existing `TenantContext`, so existing services run unchanged. Roles are never cached across requests. Lock order: action-limit row (A.8), user row, SHA-256 normalized-email advisory lock during invite creation and verified-account deletion (A.4/A.7), organization rows by ascending ID, membership rows, project rows (and `billing_accounts` in Phase B); `organizations`, `projects` and `users` rows are locked `FOR NO KEY UPDATE`, so foreign-key checks on the ingestion path (`FOR KEY SHARE`) never wait for a console mutation. Invitations (A.4) are email-bound single-use links that grant at most the inviter's manageable roles. An owner move checks both OLD and NEW organization IDs at commit, with the affected organization locks acquired in ascending ID order.
>
> *Consequences.* One extra indexed query per console request. Custom roles, per-project roles and resource-level ACLs are out of scope; adding them means changing the enum, the matrix test and the plan together. Legacy organizations without members are reachable only through API keys until an operator assigns an owner (`docs/identity-operations.md`).

> **ADR-031: Human actors and the organization audit log**
>
> *Context.* Guarantee G17 requires auditable customer-facing mutations. Machine mutations are audited per feature with the acting API key (`endpoint_audit_events`, `delivery_replay_audit_events`, ADR-020). Console mutations have a user as actor, span several features and must be readable by the customer's owners and admins.
>
> *Decision.* One append-only table `organization_audit_events` records every console mutation in the mutation's transaction: organization, optional project, actor type (USER, OPERATOR, SYSTEM) and user, action and target from Java enums, a bounded allowlisted `details` object (≤ 2,048 bytes, never secrets, tokens, raw keys, payloads or free text from requests), request ID and time. A trigger rejects UPDATE and DELETE except inside the retention job's transaction, which sets `hookrelay.audit_purge = 'on'`; rows are kept 400 days (**APPROVED 2026-12-05**). Existing machine audit tables stay; console actions on shared resources (replay through the console, A.6) record a user actor in those tables too (A.5 makes their actor columns accept a user).
>
> *Consequences.* Audit writes add one insert per console mutation. Users are never hard-deleted while audit rows reference them; deleted users are anonymised (A.7) and appear as "deleted user". The trigger is a guard against application bugs, not against a database superuser.

#### L. Verification commands and PR evidence
```
cd backend && ./gradlew --no-daemon spotlessApply spotlessCheck
cd backend && ./gradlew --no-daemon test --tests 'com.hookrelay.organization.*' --tests 'com.hookrelay.common.pagination.*' --tests 'com.hookrelay.retention.*'
cd backend && ./gradlew --no-daemon clean check bootJar
python3 scripts/check-docs-placeholders.py
python3 scripts/verify-compose.py --image hookrelay-review:local --fanout
```
PR evidence: red run; the matrix test's generated case count (routes × roles); the concurrency test output; migration lock notes reviewed.

#### M. Acceptance criteria
1. Every J test passes; red-first test failed on the parent commit.
2. `RoleTest` and `RoleChangePolicyTest` restate Section 6.2 and the rank rule independently of the production code and pass.
3. Start-up fails for a console handler without `@ConsolePermission` (test).
4. The last-owner invariant holds under the two-transaction raw-SQL race without an explicit lock (the trigger alone) and in SQL executed directly (tests). A raw SQL move of the sole owner to another organization fails at commit; both affected organization rows are checked under ascending-ID locks.
5. Every organization-scoped route answers 404 for another organization's ID and changes no row (test).
6. Every console mutation of this step writes exactly one audit row in the same transaction (asserted per test); UPDATE/DELETE on the audit table fail outside the purge.
7. `KeysetCursor` move leaves every delivery read API test unchanged and green.
8. OpenAPI contract test green with proofs for every documented non-2xx status.
9. ADR-030 and ADR-031 appended; `./gradlew clean check bootJar` green; compose smoke green.
10. Self-changes follow the self table; self-leave works for every role through the `MEMBER_READ` annotation.
11. A deactivation committed between authorization and mutation makes the mutation 404 with no row changed.
12. `organization_audit_events.project_id` cannot reference another organization's project (composite foreign key test).

#### N. Risk, rollback and scope
- Risk HIGH: authorization logic and a database trigger. Independent review covers `RoleChangePolicy`, the interceptor, the access SQL and the trigger.
- Rollback: `HOOKRELAY_CONSOLE_ENABLED=false`; revert the PR for code; the migration is forward-only (tables stay unused).
- Not here: invitations (A.4), projects and keys (A.5), project resource routes (A.6), deactivation (A.7), rate limits (A.8).
- Alternatives rejected: SERIALIZABLE isolation for membership changes (retries everywhere instead of one row lock); a trigger without the organization lock (write skew, finding of the plan review); two annotations for self versus other (one `MEMBER_READ` annotation plus a service-side rule keeps the single-permission interceptor).
- Completion gate: **PASS** when criteria 1 to 12 hold and the independent review approved `RoleChangePolicy`, the interceptor, the access SQL and the trigger; **FAIL** if any existing test was weakened or removed, or the independent review is missing (HIGH step).

#### O. Implementation record (2026-12-05)
Facts verified while implementing A.3 against the resolved Spring Framework 7.0.10 and Spring Boot
4.1.2 classes and PostgreSQL 18.7, and where the implementation differs from D to K above. The code
and the implementation notes of ADR-030 and ADR-031 are authoritative for the details.
- Approved values: `max-owned-per-user` 5, `memberships.max-per-user` 100 and
  `organization-audit-age` 400 days, **APPROVED 2026-12-05** (maintainer decision, all PROPOSED
  Phase A defaults); Section 8 and ADR-031 are updated.
- Migrations: `V27__projects_organization_unique.sql` and `V28__organizations_memberships_audit.sql`
  (V26 was the newest). V28 is E's text except the trigger's `RAISE` message, which also names
  `ck_organization_has_owner`: the PostgreSQL driver is a runtime-only dependency, so the
  application cannot read the constraint field of the server message without a new compile
  dependency, and `ApiExceptionHandler` recognises the deferred violation (SQLSTATE 23514) by the
  name in the message. Spring Boot 4.1.2 auto-configures a `JdbcTransactionManager`, which
  translates the commit-time error into a `DataIntegrityViolationException`
  (`givenLastOwnerDemotedThroughBootTransactionManager_whenCommitted_thenDataIntegrityViolation`).
- Retention: the new rule is **R8** (`RetentionRule.ORGANIZATION_AUDIT`), not "R6": rules R1 to R7
  existed (R7 is `fanout_rejections`, step R5.5). The purge runs last in a run, in batches of its
  own transactions that set `hookrelay.audit_purge`.
- `ConsoleCaller` also carries the route's `Permission`, so `OrganizationMutationGuard` re-applies
  the interceptor's permission under the organization lock. `@ConsolePermission.value()` defaults
  to `ORG_READ`, ignored for `AUTHENTICATED` (Javadoc). A `ProjectNotFoundException` (404 "Project
  not found", `about:blank`) is the `PROJECT` scope's 404; no route of A.3 uses that scope yet.
- The interceptor counts `forbidden` and `not_found` for its own decisions; a 403 or 404 from the
  re-check inside a mutation's transaction is not counted (`docs/observability.md`).
- Membership limits count memberships and owned organizations of **active** organizations only.
  The audit list defaults to 50 entries, like the member list.
- OpenAPI: one 403 response per operation. Operations whose permission every member holds (list,
  create and read an organization, list members) document `EmailNotVerified`; the others
  document `ConsoleForbidden` (`insufficient-role`) with a description that names the
  unverified-email answer. `OpenApiContractTest`'s UUID-route check runs per security scheme:
  the 15 machine routes keep their assertions, and the 6 console routes must reference
  `ConsoleBadRequest` (the console's headers) and name their path variables.
- `docs/identity-operations.md`: the owner lookup also requires `email_verified` (an unverified
  address is not evidence of identity), and the reactivation writes no audit row because
  `AuditAction` has no reactivation action. Both procedures were run against a PostgreSQL 18.7
  database migrated to V28.
- Build rule: `verifyImportHygiene` enforces the "must not depend on" column of Section 5.11 for
  `console`, `auth`, `project`, `endpoint`, `delivery` and `event` (production sources).
- The A.2 console tests clean up with `TRUNCATE users CASCADE`, because the new foreign keys
  reference `users`; their assertions are unchanged.
- Diagrams: `docs/diagrams/07-identity-and-console.md` (the console request, organization
  creation and rename, member changes, the last-owner trigger at commit, the membership lifecycle
  and the audit log) and `docs/diagrams/05-data-model.md` section 5.5 (V26 to V28); 1.3, 5.4 and
  6.7 are updated. Rendered with `minlag/mermaid-cli` 12.0.1 (pinned digest) without errors.

- Review fix (2026-12-07, PR #48 review, comment 8): `memberships.max-per-user` binds from 1 to
  100 (`ConsoleProperties.Memberships.MAX_PER_USER` is `ConsoleMembershipQuery.MAX_LISTED`), not
  1,000: `GET /v1/console/me` and `GET /v1/console/organizations` are not paged and list at most
  100 memberships, so a larger limit would have left memberships out without a signal.
  `ConsolePropertiesTest` binds 100 and refuses 101 at start-up.
- Review fix (2026-12-07, PR #48 review, comment 19): names shown to other members (display names,
  organization, project and API-key names) refused or removed only control characters (Cc), so
  bidirectional overrides (U+202E), isolates (U+2066 to U+2069) and zero-width characters (Cf)
  could spoof a name in member lists, the audit view and invitation responses.
  `common.DisplayText` now also refuses format (Cf), private-use (Co), unassigned (Cn) and unpaired
  surrogate (Cs) code points: the display name drops them, the three request names answer the
  same 400 with the same fixed detail. The zero-width joiner and non-joiner (U+200D, U+200C) stay
  allowed: Indic scripts, Persian and emoji sequences need them, and they cannot reorder or hide
  text. Tests: `DisplayTextTest`, the
  converter's and `OrganizationConsoleHttpIntegrationTest`'s invalid-name cases.
- Review fix (2026-12-07, PR #48 review, comment 22): `ConsolePermissionCoverageValidator` also
  refuses, at start-up, an `ORGANIZATION`-scoped route with a `{projectId}` variable and a
  `PROJECT`-scoped one with `{organizationId}`: the interceptor authorizes only its scope's
  selector, so a handler binding the other one would use it unchecked. No current route does.
  `ConsolePermissionCoverageValidatorTest` covers both.
---

### Step A.4 — Invitations: email-bound, single-use, expiring links; create, list, revoke, accept

**Effort:** M · **Risk:** MEDIUM · **Independent review:** recommended, not required (a second reader walks through H.3) · **ADR:** amendment of ADR-030

#### A. Objective
Let owners and admins invite a person by email to a role they may grant; let that person, once signed in with the same verified email, accept exactly once before expiry.

#### B. Preconditions
A.3 merged. Q-A03 answered (email delivery of invitations stays out of scope unless the maintainer decides otherwise; this step is complete without email).

#### C. Existing implementation (verify on the branch before writing)
A.3's `OrganizationService`, `MembershipService`, `RoleChangePolicy`, `OrganizationAuditService`, `ConsolePermissionInterceptor`; `users.email_normalized`; `RetentionStore` rules.

#### D. Files
Create: `organization/domain/Invitation` (record), `organization/domain/InvitationStatus` (`PENDING`, `EXPIRED` — derived, not stored), `organization/repository/InvitationRepository`, `organization/application/InvitationService`, `organization/application/InvitationTokens` (generate: 32 bytes `SecureRandom` → base64url without padding, 43 characters, prefixed `hri_`; hash: lowercase hex SHA-256 of the full token), exceptions `InvitationInvalidException` (404 typed), `InvitationEmailMismatchException` (403 typed), `AlreadyMemberException` (409 typed), `InvitationLimitReachedException` (409, `about:blank`, detail "Too many pending invitations"), `organization/api/InvitationConsoleController`, `organization/api/InvitationAcceptConsoleController`, DTOs; migration `V<next>__organization_invitations.sql`.
Change: `auth/console/ConsoleProperties` (`invitations.ttl`, `invitations.maxPendingPerOrganization`, `dashboardBaseUrl`), `RetentionStore`/`RetentionJob` (rule: delete invitations accepted, revoked or expired more than 30 days ago), the `api` exception handler, `docs/openapi.yaml`, `OpenApiContractTest`, `ConsolePermissionMatrixHttpIntegrationTest` (routes added), `docs/architecture.md` (ADR-030 amendment).

#### E. Database
`V<next>__organization_invitations.sql`:
```sql
-- Organization invitations (step A.4, ADR-030 amendment). Only the SHA-256 of the token is stored.
-- Locks taken: new table only (SHARE ROW EXCLUSIVE on organizations and users for the foreign keys,
-- catalog change). Rollback: additive.
SET LOCAL lock_timeout = '5s';

CREATE TABLE organization_invitations (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES organizations(id),
    email_normalized VARCHAR(320) NOT NULL
        CHECK (email_normalized = lower(email_normalized) AND email_normalized LIKE '_%@_%'),
    role VARCHAR(16) NOT NULL CHECK (role IN ('owner', 'admin', 'developer', 'viewer')),
    token_hash CHAR(64) NOT NULL CHECK (token_hash ~ '^[a-f0-9]{64}$'),
    created_by_user_id UUID NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL,
    accepted_at TIMESTAMPTZ,
    accepted_by_user_id UUID REFERENCES users(id),
    revoked_at TIMESTAMPTZ,
    revoked_by_user_id UUID REFERENCES users(id),
    CONSTRAINT uq_invitation_token UNIQUE (token_hash),
    CONSTRAINT ck_invitation_expiry CHECK (expires_at > created_at),
    CONSTRAINT ck_invitation_single_outcome CHECK (accepted_at IS NULL OR revoked_at IS NULL),
    CONSTRAINT ck_invitation_accepted_pair CHECK ((accepted_at IS NULL) = (accepted_by_user_id IS NULL)),
    CONSTRAINT ck_invitation_revoked_pair CHECK ((revoked_at IS NULL) = (revoked_by_user_id IS NULL))
);
-- At most one open invitation per organization and email (expired ones are revoked on re-invite).
CREATE UNIQUE INDEX uq_invitation_open_email
    ON organization_invitations (organization_id, email_normalized)
    WHERE accepted_at IS NULL AND revoked_at IS NULL;
CREATE INDEX idx_invitations_org_created
    ON organization_invitations (organization_id, created_at DESC, id DESC);
CREATE INDEX idx_invitations_closed ON organization_invitations (coalesce(accepted_at, revoked_at, expires_at));
CREATE INDEX idx_invitations_open_address ON organization_invitations (email_normalized, organization_id)
    WHERE accepted_at IS NULL AND revoked_at IS NULL;
```

#### F. API
| Operation | Permission | Request | Success | Errors |
|---|---|---|---|---|
| `POST /v1/console/organizations/{organizationId}/invitations` | INVITATION_MANAGE + rank rule on new role and existing invitation's role | `{"email": string 3..320 (RFC 5322 addr-spec subset: one '@', no whitespace or control characters), "role": enum}` | 201 `{"invitation": Invitation, "acceptUrl": "https://app.<domain>/invitations/accept#token=hri_…"}` — the only response that ever contains the token; `Cache-Control: no-store` (superseded by `docs/EMAIL_PLAN.md` E3: the 201 is `{"invitation": Invitation}` and the link is emailed) | 400, 401, 403 (`insufficient-role`, `email-not-verified`), 404, 409 `already-member`, 409 `invitation-address-unavailable`, 409 too many pending (429 added by A.8) |
| `GET /v1/console/organizations/{organizationId}/invitations` | INVITATION_MANAGE | `limit` 1..100, `cursor` | 200 `{"invitations": [Invitation], "nextCursor"}` open invitations (pending and expired-unrevoked), newest first | 400, 401, 403, 404 |
| `DELETE /v1/console/organizations/{organizationId}/invitations/{invitationId}` | INVITATION_MANAGE + rank rule on the invitation's role | — | 204 | 401, 403 `insufficient-role`, 404 (unknown or not open) |
| `POST /v1/console/invitations/accept` | AUTHENTICATED, verified email | `{"token": string ^hri_[A-Za-z0-9_-]{43}$}` | 200 `{"organizationId", "organizationName", "role"}` | 400 (shape), 401 `console-authentication-required`, 403 `email-not-verified`, 403 `invitation-email-mismatch`, 404 `invitation-invalid`, 409 `already-member`, 409 membership limit (429 added by A.8) |

`Invitation {id uuid, email string, role enum, status PENDING|EXPIRED, createdAt, expiresAt, createdBy {userId uuid|null, email string|null}}`. The accept link carries the token in the URL **fragment** so browsers never send it to any server on navigation and it never appears in access logs or `Referer` headers; the dashboard's accept page (F.4) reads the fragment in the browser and posts it to the BFF. Expired-unrevoked invitations matching a deleting user's verified address (`email_verified = true`) are revoked in A.7; revoked invitations are never returned by any invitation API, including expired/revoked rows retained for the retention window.

#### G. Configuration and deployment
`hookrelay.console.invitations.ttl` (7d), `.max-pending-per-organization` (50), `hookrelay.console.dashboard-base-url` (Section 8; local default `http://localhost:3001`; `prod`: rule *CFG-AUTH-DASHBOARD-URL*, next free CFG number, requires `https://` when the console is enabled; environment variable `HOOKRELAY_DASHBOARD_BASE_URL`, which `docs/FRONTEND_PLAN.md` F.3's `verify-compose-prod.py` check compares with the dashboard origin, so the name is fixed). `ProductionConfigurationGuardTest`: `givenConsoleEnabledWithHttpDashboardBaseUrl_whenPostProcessEnvironment_thenFailsWithCfgAuthDashboardUrl`.

#### H. Behaviour
**H.1 Create** (one transaction): normalize the address and acquire the email-address lock described below, then lock the organization `FOR NO KEY UPDATE` with `deactivated_at IS NULL` (no row → 404; Section 5.6); re-check the actor's role and `RoleChangePolicy.mayChange(actor, VIEWER, invitedRole, false)` (admins may invite developer and viewer only; owners anyone); if an ACTIVE user with this `email_normalized` is already a member → 409 `already-member`; read any open invitation for the same email under the organization lock (including expired-unrevoked rows); apply H.2's rank rule to its existing role before changing it, returning 403 `urn:hookrelay:problem:insufficient-role` with the old invitation unchanged if the actor cannot revoke it; otherwise revoke it (`revoked_by_user_id` = actor); count remaining open, unexpired invitations under the organization lock using database `now()`; if adding one would exceed the limit return 409 and roll back the revocation. An expired-unrevoked row did not contribute to that count. Insert the new row with `expires_at = now() + ttl`; audit `INVITATION_CREATED` (`targetId` = invitation ID, `details {"role": "developer"}`; the email is not copied into the audit row). Return the token once.

**Address serialization (A.4/A.7).** Serialization applies only while a deletion is pending (no suppression digest, no suppression table and no HMAC secret). Compute SHA-256 (UTF-8) over the canonical normalized email; derive the signed 64-bit advisory key from its first eight bytes (big-endian), and acquire `SELECT pg_advisory_xact_lock(?)`. Lock order (Section 5.6, A.3 E, ADR-030): after the A.8 action-limit row and (for per-user operations) the user row `FOR NO KEY UPDATE`, and **before** any `organizations` lock; collisions only serialize unrelated addresses. Invitation creation never locks a user row after taking the advisory lock; after authorization, in a fresh READ COMMITTED statement under the advisory lock, reject any matching user row with `email_normalized = ? AND email_verified = TRUE AND deletion_email_confirmed = TRUE AND status = 'DELETION_PENDING'` with 409 `urn:hookrelay:problem:invitation-address-unavailable` and generic detail `"Invitation cannot be created for this address."` (an unverified or unconfirmed `DELETION_PENDING` user does not block invitations). Hold the advisory lock through commit. Account deletion locks the affected user row `FOR NO KEY UPDATE` first, and only when live-confirmed `email_verified = TRUE` (`deletion_email_confirmed = TRUE`) and `email_normalized` is non-null takes this same SHA-256 advisory lock before locking ordered organizations (used by Transaction 1, `UserOffboardingJob`'s pre-delete confirmation transaction, and Transaction 2). Once finalization commits (`status = 'DELETED'`, `email = NULL`, `email_normalized = NULL`, `deletion_email_confirmed = FALSE`) and releases the advisory lock, new invitations to that email address are allowed again (they create a new invitation without exposing any data of the deleted user).

**H.2 Revoke**: lock the organization with `deactivated_at IS NULL` (no row → 404); re-read the actor's membership and the open invitation scoped to this organization under the lock (absent → 404); apply the rank rule of Section 6.2 to the invitation's current role (owner may revoke any; admin only developer/viewer; otherwise 403 `urn:hookrelay:problem:insufficient-role`, no mutation); `UPDATE … SET revoked_at = now(), revoked_by_user_id = ? WHERE id = ? AND organization_id = ? AND accepted_at IS NULL AND revoked_at IS NULL`; 0 rows → 404; audit `INVITATION_REVOKED`.

**H.3 Accept** (one transaction, lock order of ADR-030; from A.8 on, the `invitation-accept` quota is charged in its own short transaction that commits before this one starts): (1) lock the user row `FOR NO KEY UPDATE` and re-read its status and verified email; require `ACTIVE`, otherwise throw `ConsoleUserInactiveException` (401 `urn:hookrelay:problem:console-authentication-required`, A.2 H.4), including on an idempotent repeat; use the locked row's verified address for step 5; (2) `SELECT organization_id FROM organization_invitations WHERE token_hash = ?` (no lock) — none → 404; (3) lock the organization `FOR NO KEY UPDATE` (`deactivated_at IS NULL`, else 404); (4) re-read the invitation `FOR UPDATE`; if `accepted_by_user_id` equals this user → return the same 200 (idempotent repeat); if accepted by someone else, revoked, or `expires_at <= now()` → 404 `invitation-invalid` (one answer for every invalid state); (5) the user's verified `email_normalized` must equal the invitation's → else 403 `invitation-email-mismatch` (the invitation stays open); (6) existing membership → 409 `already-member`; (7) membership count ≥ `max-per-user` → 409; (8) insert membership (`created_by_user_id` = invitation creator), set `accepted_at`, `accepted_by_user_id`; audit `INVITATION_ACCEPTED` and `MEMBERSHIP_ADDED` (actor = accepting user). The token's SHA-256 is compared through the unique index (an equality lookup on a hash of a 256-bit secret; no timing oracle on the secret itself).

#### I. Security controls and abuse cases
256-bit tokens, hash at rest, single use, expiry by database clock, email binding to a Keycloak-verified address, fragment-only transport, one 404 for every invalid state, admins cannot invite owners or admins, a revoked or expired invitation cannot be accepted, acceptance into a deactivated organization is impossible, token never logged (a test captures logs), invitation creation and acceptance rate-limited (A.8). Abuse cases tested: replay of an accepted token by another user, acceptance with an unverified email, acceptance with a different verified email, brute-force shape (random tokens → 404 and A.8's limit), admin inviting an owner, invitation to an existing member.

#### J. Tests
Unit: `InvitationTokensTest` — `givenGeneratedToken_whenInspected_thenMatchesFormatAnd256BitsOfEntropy`, `givenToken_whenHashed_thenLowercaseHexSha256`. HTTP (`organization/api/InvitationConsoleHttpIntegrationTest`): *red first* `givenOwner_whenInviteAndInviteeAccepts_thenMembershipWithInvitedRole`; `givenAdmin_whenInviteOwner_then403InsufficientRole`; `givenAdmin_whenInviteDeveloper_then201`; `givenExistingMember_whenInvited_then409AlreadyMember`; `givenOpenInvitation_whenReinvited_thenOldRevokedAndNewIssued`; *red first* `givenAdminAndOpenOwnerOrAdminInvitation_whenReinvitedAsViewer_then403AndOldInvitationUnchanged` (also expired-unrevoked); `givenAdminAndOwnerInvitation_whenRevoked_then403AndUnchanged`; `givenInactiveUserAlreadyAuthenticated_whenAcceptInvited_then401AndNoMembership` (DELETION_PENDING and DELETED, including same-user repeat; lock status is decisive); `givenFiftyOpenInvitations_whenAnotherCreated_then409`; *red first* `givenFiftyPendingInvitations_whenAuthorizedReplacement_then201AndCountUnchanged`; `givenFiftyPendingAndExpiredInvitation_whenReplaced_then409AndOldRowUnchanged`; `givenFiftyPendingAndPrivilegedInvitation_whenAdminReplaces_then403AndUnchanged`; *red first* `givenVerifiedDeletionPendingUser_whenInvited_then409InvitationAddressUnavailableAndNoInvitation`; `givenUnverifiedDeletionPendingUser_whenInvited_then201InvitationCreated`; `givenConcurrentInviteCreationDuringDeletionPending_whenSerializedOnAddressLock_thenWaitsAndRejects409` (concurrent connection holds the SHA-256 address advisory lock across an insertion/state transition to `DELETION_PENDING` so invite creation serializes on the lock and observes the committed `DELETION_PENDING` state; paired with `givenConcurrentInviteCreationDuringDeletion_whenSerializedOnAddressLockAndFinalized_thenNoOpenInvitationRemainsAndPostFinalizationInviteSucceeds` in A.7 J); `givenExpiredInvitation_whenAccepted_then404InvitationInvalid`; `givenRevokedInvitation_whenAccepted_then404InvitationInvalid`; `givenAcceptedInvitation_whenAcceptedByOtherUser_then404InvitationInvalid`; `givenAcceptedInvitation_whenAcceptedAgainBySameUser_then200Idempotent`; `givenDifferentVerifiedEmail_whenAccepted_then403EmailMismatchAndInvitationStaysOpen`; `givenUnverifiedEmail_whenAccepted_then403EmailNotVerified`; `givenDeactivatedOrganization_whenAccepted_then404`; `givenConcurrentAcceptsBySameUser_whenAccepted_thenOneMembership`; `givenInvitationOfOtherOrganization_whenRevoked_then404`; `givenCreatedInvitation_whenListed_thenNoTokenInResponse`; `givenInvitationFlow_whenLogsCaptured_thenTokenAbsent`; `givenInvitationRoutes_whenCalledByEveryRole_thenMatrixHolds` (added to the matrix test). Retention: `givenClosedInvitationOlderThan30Days_whenRetentionRuns_thenDeleted`.

#### K. Documentation, runbooks and ADR
The amendment also records rank checking of the existing invitation before replacement/revocation and the locked ACTIVE status check before acceptance.
ADR-030 amendment paragraph (dated): "Invitations (step A.4): single-use, 256-bit tokens stored as SHA-256, valid for 7 days (**APPROVED 2026-12-05**), bound to the invited email and accepted only by a user whose Keycloak-verified email is equal; delivered as a URL fragment shown once to the inviter (no email in Phase A); every invalid state answers the same 404; creation serializes on a SHA-256 normalized-address advisory lock and rejects addresses with a verified `DELETION_PENDING` account (cleared again once deletion is finalized)." `docs/identity-operations.md`: revoking all open invitations of an organization by SQL in an incident.

#### L. Verification commands and PR evidence
`./gradlew --no-daemon test --tests 'com.hookrelay.organization.*'`, `./gradlew --no-daemon clean check bootJar`, docs lint. Evidence: red run, concurrency test output.

#### M. Acceptance criteria
1. All J tests pass; red-first failed on the parent commit.
2. The token appears only in the 201 response of the create call (asserted on every other response and on captured logs).
3. Every invalid acceptance state returns the identical 404 problem body apart from `timestamp`.
4. Matrix test covers the four invitation routes for all roles.
5. OpenAPI proofs complete; ADR-030 amendment present; `clean check bootJar` green.
6. Replacing and revoking an invitation enforce the same current-role rank rule, and acceptance re-checks ACTIVE under the user-row lock; the corresponding J tests pass.
7. At the limit an authorized replacement of an unexpired invitation succeeds; expired replacements cannot exceed the limit, unauthorized replacements fail, invitation creation serializes on the SHA-256 normalized-address advisory lock and rejects only while a verified account for that address is `DELETION_PENDING` (not unverified accounts and not after deletion commits) (J).

#### N. Risk, rollback and scope
Risk MEDIUM. Rollback: revert; table stays. Not here: sending email (Q-A03), resending, invitation to the dashboard sign-up page with prefilled email (F.4 may add `login_hint` to the authorization request; no backend change).
Completion gate: **PASS** when criteria 1 to 5 hold; **FAIL** if any existing test was weakened or removed.

#### O. Implementation record (2026-12-06)
Facts verified while implementing A.4 against PostgreSQL 18.7 and the resolved Spring Boot 4.1.2
classes, and where the implementation differs from D to K above. The code and the amendment of
ADR-030 (with its implementation notes) are authoritative for the details.
- Approved values: `invitations.ttl` 7 days and `invitations.max-pending-per-organization` 50,
  **APPROVED 2026-12-05** (maintainer decision, all PROPOSED Phase A defaults); Section 8 and the
  ADR-030 amendment are updated.
- Migration: `V29__organization_invitations.sql` (V28 was the newest), E's text with the header
  sections of ADR-027. Rule number: *CFG-AUTH-DASHBOARD-URL* is **CFG-15** (so step A.7's
  *CFG-AUTH-KEYCLOAK-ADMIN* takes CFG-16). `deploy/compose.prod.yml` passes
  `HOOKRELAY_DASHBOARD_BASE_URL=https://${HOOKRELAY_DASHBOARD_HOST}` to the backend (without it a
  console-enabled backend would stop at CFG-15) and `scripts/verify-compose-prod.py` checks its
  form statically; F.3 adds the comparison with the frontend's origin.
- `hookrelay.console.dashboard-base-url` binds as an absolute `http` or `https` URI without user
  information, query or fragment, stored without trailing slashes, in every profile; CFG-15 adds
  `https://` with a host when the console is enabled.
- Address syntax: the plan's RFC 5322 subset is enforced as printable ASCII (3 to 320 characters
  after trimming, no white space or control characters, exactly one `@` with characters on both
  sides), lower-cased with `Locale.ROOT`. Non-ASCII addresses are refused (400), because Java's
  and PostgreSQL's lower-casing are only known to agree on ASCII and the column's CHECK compares
  with `lower()`.
- H.3 step 1 also re-reads `email_verified` under the user row lock: an address that is no longer
  verified answers 403 `email-not-verified` (the interceptor's check, repeated under the lock).
- H.2: an invitation that is unknown, another organization's or no longer open answers 404
  `about:blank` "Invitation not found" (`InvitationNotFoundException`), the console's not-found
  shape; acceptance keeps the typed `invitation-invalid`.
- Audit details: `INVITATION_CREATED` and `INVITATION_ACCEPTED` carry the role, `INVITATION_REVOKED`
  the role and, when a new invitation to the address replaced it, the fixed reason `replaced`;
  `MEMBERSHIP_ADDED` of an acceptance carries the role. The address is never copied.
- Retention: rule **R9** (`RetentionRule.CLOSED_INVITATIONS`, after R8), with the plan's fixed 30
  days as a constant rather than a setting; `RetentionPlanIntegrationTest` shows it walks
  `idx_invitations_closed`.
- Contract: one status carrying several problem types is documented with the operation extension
  `x-problem-alternatives` (status to response components), checked by `OpenApiContract` and proven
  per alternative in `OpenApiContractTest` (`docs/testing.md`).
- Matrix: the invitation routes are a second table of the matrix test,
  `givenInvitationRoutes_whenCalledByEveryRole_thenMatrixHolds` (6 rows, 24 cases: invite a
  viewer, invite an admin, list, revoke a developer and an owner invitation, accept); the cross-tenant
  test also sends a foreign invitation's ID and checks that it stays unchanged.
- Beyond J: `InvitationServiceTest` (lock order and every refusal without a write),
  `InvitationAddressLockTest` (the advisory key against digests computed outside Java, which A.7
  must reproduce), request validation, paging and cursor binding, the membership limit and an
  existing member on acceptance, the unverified email on every invitation route, re-invitation after
  a finalized deletion, the R9 batch and plan tests, CFG-15 tests and `ApiExceptionHandlerTest`
  rows.
- `docs/identity-operations.md`: revoking every open invitation of an organization on an owner's
  request (attributed to that owner, audit rows with actor `OPERATOR` and reason
  `operator-revocation`), and ending their validity when no owner can be reached
  (`expires_at = now()`, no user and no audit row). Both were run against a PostgreSQL 18.7
  database migrated to V29.
- Diagrams: `docs/diagrams/07-identity-and-console.md` 7.7 to 7.10 (creation, acceptance, the
  address serialization with a deletion, the invitation lifecycle) and 7.5's new entry arrows;
  `05-data-model.md` (5.4 row, 5.5 text and entity); the retention flow of `06-operations.md`
  (R9); `01-system-overview.md`. Rendered with `minlag/mermaid-cli` 12.0.1 (pinned digest).
- Review fixes (2026-12-07, PR #48 review, comments 2 and 7). **The creator's authority**: an
  invitation grants its role only while its creator may (`RoleChangePolicy.mayInvite`, H.1's rule
  as a function). Under the organization lock each path already holds, `MembershipService.remove`
  (removal and leaving) revokes every open invitation the member created in the organization
  (reason `creator-removed`), `changeRole` on a lowered role the ones the new role may not grant
  (reason `creator-role-lowered`), and account deletion's `lockAndRemoveMemberships` the deleting
  user's open invitations in the organizations it leaves (SYSTEM, reason `creator-deleted`); each
  writes one `INVITATION_REVOKED` row (role and reason) and sets `revoked_by_user_id` to the caller
  (the deleting user for a deletion). The statement binds the locked organizations first, then
  the creator and the roles, and runs after the membership row, so the lock order of A.3 and A.7 is
  unchanged. H.3 re-reads the creator's role under the organization lock after step 4 and answers
  the uniform 404 when the creator is no longer a member or may no longer grant the role (defense
  in depth for rows from before this fix). H.3 step 4's idempotent repeat answers 200 only while
  the accepting user is still a member; after a removal or departure it is the same 404.
  Tests: `InvitationConsoleHttpIntegrationTest` "the creator's authority" section (remove, leave,
  demote owner to admin and admin to viewer, the acceptance re-check per role, the repeat after a
  removal), `AccountDeletionHttpIntegrationTest.givenDeletedUsersOpenInvitations_whenAccepted_then404AndRevokedBySystem`,
  and the unit tests of the three services and `RoleChangePolicy`.

---

### Step A.5 — Projects and API-key management for users; explicit actor in the tenant context

**Effort:** M · **Risk:** HIGH · **Independent review:** required (key generation and the delivery-cycle constraint change) · **ADR:** ADR-031 amendment

#### A. Objective
Let members create and rename projects and create, list and revoke project API keys through the console; record which user created or revoked a key; make the actor of a request explicit (API key or user) so that console actions on shared resources (replay, A.6) are attributed correctly in the existing delivery audit tables.

#### B. Preconditions
A.3 merged (A.4 not required).

#### C. Existing implementation (verify on the branch before writing)
- `api_keys(id, project_id, name ≤80, key_prefix ≤32 UNIQUE, key_hash CHAR(64), created_at, last_used_at, revoked_at)`, `uq_api_keys_project_id (project_id, id)` (V10); `ApiKeyAuthService.KEY_PATTERN = ^hr_live_([A-Za-z0-9]{4,16})_([A-Za-z0-9_-]{16,200})$`; `sha256()`; sampled `last_used_at` (R5.3).
- `projects(id, organization_id, name ≤120, environment development|staging|production, created_at)`, `UNIQUE (organization_id, name, environment)`.
- `auth/ProjectIdentity(organizationId, projectId, apiKeyId)`; `delivery/api/DeliveryReplayController` passes `identity.apiKeyId()`; `delivery/repository/DeliveryStore` writes `delivery_cycles.actor_api_key_id` and `delivery_replay_audit_events.actor_api_key_id` (NOT NULL, composite FK to `api_keys(project_id, id)`); V9's unnamed CHECK on `delivery_cycles` requires `actor_api_key_id IS NOT NULL` for `cycle_number > 0`.
- `docs/runbooks/api-key-compromise.md` (operator SQL revocation).

#### D. Files
Create:
- `auth/Actor` — `sealed interface Actor permits ApiKeyActor, UserActor`; records `ApiKeyActor(UUID apiKeyId)`, `UserActor(UUID userId)`.
- `project/domain/Project`, `project/domain/Environment` (enum), `project/repository/ProjectRepository`, `project/application/ProjectService`, `project/application/ProjectNotFoundException` (404), `project/application/ProjectLimitReachedException` (409 `about:blank` "Project limit reached"), `project/application/ProjectAlreadyExistsException` (409 `about:blank` "A project with this name and environment already exists"), `project/api/ProjectConsoleController`, DTOs.
- `auth/apikey/ApiKeyGenerator` (H.2), `auth/apikey/ApiKeyRepository`, `auth/apikey/ApiKeyManagementService`, `auth/apikey/ApiKeyLimitReachedException` (409 typed), `auth/apikey/ApiKeyNotFoundException` (404), `auth/apikey/api/ApiKeyConsoleController`, DTOs. (Package `auth.apikey`: API keys are authentication material; the controller depends only on `console.ConsolePermission` and `console.ConsoleMutationGuard` (leaf package, Section 5.11), never on `organization`.)
- Migrations `V<next>__console_project_actor_columns.sql`, `V<next+1>__console_api_key_actor_columns.sql`, `V<next+2>__delivery_cycle_user_actor.sql`, `V<next+3>__replay_audit_user_actor.sql` and `V<next+4>__validate_console_actor_constraints.sql` (E; one table per migration, ADR-027 rule 6).

Change:
- `auth/ProjectIdentity` → `record ProjectIdentity(UUID organizationId, UUID projectId, Actor actor)`; `ApiKeyAuthService` builds `new ApiKeyActor(keyId)`; every `apiKeyId()` call site changes to pattern matching on `actor()`.
- `organization/api/ConsolePermissionInterceptor` — project scope sets `ProjectIdentity(organizationId, projectId, new UserActor(userId))`.
- `delivery/api/DeliveryReplayController`, `delivery/application/DeliveryReplayService.replay` and `delivery/repository/DeliveryStore.replay` — the `UUID actorApiKeyId` parameter becomes `Actor actor`; `DeliveryStore.replay` (which owns the transaction: `transactions.execute(…)`) binds `actor_api_key_id` or `actor_user_id` in `INSERT_REPLAY_CYCLE` and `INSERT_REPLAY_AUDIT` from the `Actor` (exactly one non-null).
- `LocalDevDataInitializer` — unchanged behaviour (still seeds via SQL).
- `docs/runbooks/api-key-compromise.md` — add "revoke through the console" and note `revoked_by_user_id`.
- `docs/openapi.yaml`, `OpenApiContractTest`, matrix test, `docs/architecture.md` (ADR-031 amendment).

#### E. Database
Five migrations, applied in this order, each in its own Flyway transaction. They are split per table because of ADR-027 rule 6 ("a migration does not lock two tables that the previous build writes in the opposite order"): a replay transaction of the running build inserts into `delivery_cycles` (ROW EXCLUSIVE) and then checks `fk_cycle_actor (project_id, actor_api_key_id) → api_keys`, which takes a row-level key-share lock on `api_keys`, and every API-key authentication reads `api_keys JOIN projects`. One migration holding ACCESS EXCLUSIVE on `projects` and `api_keys` while it waits for `delivery_cycles` would take the opposite order (deadlock risk) and would queue every authenticated request behind its wait. With one table per migration, each migration holds ACCESS EXCLUSIVE on one hot table for a catalog change only (plus SHARE ROW EXCLUSIVE on `users`, which the previous build never writes).

`V<next>__console_project_actor_columns.sql`:
```sql
-- Console-managed projects: creating user (step A.5, ADR-031 amendment).
--
-- Locks taken. ADD COLUMN (nullable, no default) takes ACCESS EXCLUSIVE on projects for a catalog
-- change only; ADD CONSTRAINT ... NOT VALID adds the foreign key without a scan (SHARE ROW
-- EXCLUSIVE on users, which the previous build never writes). projects is read by every
-- authenticated request (ApiKeyAuthService joins it): the statement waits at most lock_timeout and
-- the migration fails instead of queueing requests behind it; re-run it at a quieter moment
-- (deploy-rollback-rollforward.md). No other existing table is locked.
-- Populated-table safety: no rewrite, no scan; validation follows in a later migration.
-- Rollback: forward-only and additive; the previous build ignores the columns.
SET LOCAL lock_timeout = '5s';

ALTER TABLE projects
    ADD COLUMN created_by_user_id UUID,
    ADD COLUMN updated_at TIMESTAMPTZ;
ALTER TABLE projects
    ADD CONSTRAINT fk_projects_created_by FOREIGN KEY (created_by_user_id) REFERENCES users(id) NOT VALID;
```
`V<next+1>__console_api_key_actor_columns.sql`:
```sql
-- Console-managed API keys: creating and revoking user (step A.5, ADR-031 amendment).
--
-- Locks taken. ADD COLUMN takes ACCESS EXCLUSIVE on api_keys for a catalog change; the NOT VALID
-- constraints need no scan (SHARE ROW EXCLUSIVE on users). CREATE INDEX is a transactional build
-- under the same lock (api_keys holds tens of rows per project: milliseconds). Every authenticated
-- request reads api_keys and waits for at most lock_timeout plus the build. No other existing table
-- is locked.
-- Populated-table safety: no rewrite; the index build reads the table once; if api_keys ever grows
-- large, the R8.6 populated-table procedure (CREATE INDEX CONCURRENTLY in a separate,
-- non-transactional migration) applies.
-- Rollback: forward-only and additive.
SET LOCAL lock_timeout = '5s';

ALTER TABLE api_keys
    ADD COLUMN created_by_user_id UUID,
    ADD COLUMN revoked_by_user_id UUID;
ALTER TABLE api_keys
    ADD CONSTRAINT fk_api_keys_created_by FOREIGN KEY (created_by_user_id) REFERENCES users(id) NOT VALID,
    ADD CONSTRAINT fk_api_keys_revoked_by FOREIGN KEY (revoked_by_user_id) REFERENCES users(id) NOT VALID,
    ADD CONSTRAINT ck_api_keys_revoker CHECK (revoked_by_user_id IS NULL OR revoked_at IS NOT NULL) NOT VALID;
CREATE INDEX IF NOT EXISTS idx_api_keys_project_active
    ON api_keys (project_id, created_at DESC, id DESC) WHERE revoked_at IS NULL;
```
`V<next+2>__delivery_cycle_user_actor.sql`:
```sql
-- Replay cycles may be started by a user (step A.5, ADR-031 amendment).
--
-- Locks taken. ADD COLUMN and DROP/ADD CONSTRAINT take ACCESS EXCLUSIVE on delivery_cycles for
-- catalog changes; the new CHECK and foreign key are NOT VALID (no scan); SHARE ROW EXCLUSIVE on
-- users. delivery_cycles is written by fan-out, claims and replay: the statement waits at most
-- lock_timeout; writers queue behind the migration only for the catalog change. api_keys and
-- projects are not locked, so the replay transaction's order (delivery_cycles, then the api_keys
-- key-share check) cannot be reversed by this migration.
-- Populated-table safety: no rewrite, no scan.
-- Rollback: forward-only. A previous build never writes actor_user_id, so it satisfies the new
-- CHECK (exactly one actor) as it satisfied the old one.
SET LOCAL lock_timeout = '5s';

ALTER TABLE delivery_cycles ADD COLUMN actor_user_id UUID;
ALTER TABLE delivery_cycles
    ADD CONSTRAINT fk_cycle_actor_user FOREIGN KEY (actor_user_id) REFERENCES users(id) NOT VALID;
-- Replace V9's unnamed replay-fields CHECK (it requires an API-key actor) with a named one that
-- requires exactly one actor. The lookup fails the migration unless exactly one CHECK matches.
DO $$
DECLARE
    old_check TEXT;
BEGIN
    SELECT conname INTO STRICT old_check
    FROM pg_constraint
    WHERE conrelid = 'delivery_cycles'::regclass AND contype = 'c'
      AND pg_get_constraintdef(oid) LIKE '%actor_api_key_id IS NOT NULL%';
    EXECUTE format('ALTER TABLE delivery_cycles DROP CONSTRAINT %I', old_check);
END
$$;
ALTER TABLE delivery_cycles ADD CONSTRAINT ck_cycle_replay_fields CHECK (
    (cycle_number = 0 AND replay_key IS NULL AND replay_fingerprint IS NULL
        AND actor_api_key_id IS NULL AND actor_user_id IS NULL AND reason IS NULL)
    OR (cycle_number > 0 AND replay_key IS NOT NULL AND replay_key ~ '^[A-Za-z0-9._:-]{1,128}$'
        AND replay_fingerprint IS NOT NULL AND replay_fingerprint ~ '^[a-f0-9]{64}$'
        AND num_nonnulls(actor_api_key_id, actor_user_id) = 1
        AND reason IS NOT NULL AND length(reason) > 0)) NOT VALID;
```
`V<next+3>__replay_audit_user_actor.sql`:
```sql
-- Replay audit rows may name a user (step A.5, ADR-031 amendment).
--
-- Locks taken. ADD COLUMN, ALTER COLUMN ... DROP NOT NULL and ADD CONSTRAINT take ACCESS
-- EXCLUSIVE on delivery_replay_audit_events for catalog changes (DROP NOT NULL needs no scan); the
-- new constraints are NOT VALID; SHARE ROW EXCLUSIVE on users. A running replay transaction that
-- already holds delivery_cycles waits for this table; this migration does not wait for
-- delivery_cycles, so there is no cycle of waits.
-- Populated-table safety: no rewrite, no scan.
-- Rollback: forward-only; the previous build always writes actor_api_key_id.
SET LOCAL lock_timeout = '5s';

ALTER TABLE delivery_replay_audit_events
    ADD COLUMN actor_user_id UUID,
    ALTER COLUMN actor_api_key_id DROP NOT NULL;
ALTER TABLE delivery_replay_audit_events
    ADD CONSTRAINT fk_replay_audit_actor_user FOREIGN KEY (actor_user_id) REFERENCES users(id) NOT VALID,
    ADD CONSTRAINT ck_replay_audit_one_actor
        CHECK (num_nonnulls(actor_api_key_id, actor_user_id) = 1) NOT VALID;
```
`V<next+4>__validate_console_actor_constraints.sql`:
```sql
-- Validates the NOT VALID constraints of the four previous migrations (step A.5).
--
-- Locks taken. VALIDATE CONSTRAINT takes SHARE UPDATE EXCLUSIVE on the altered table (reads and
-- writes continue; it conflicts only with schema changes, VACUUM FULL and other validations) and
-- ROW SHARE on users for the foreign keys, and scans the table once. Because SHARE UPDATE
-- EXCLUSIVE does not conflict with the running build's reads and writes, holding it on several
-- tables in one transaction cannot deadlock with them (ADR-027 rule 6 concerns conflicting locks).
-- Populated-table safety: one sequential scan per table; delivery_cycles is the largest (bounded
-- by the 30-day retention).
-- Rollback: nothing to undo.
SET LOCAL lock_timeout = '5s';
ALTER TABLE projects VALIDATE CONSTRAINT fk_projects_created_by;
ALTER TABLE api_keys VALIDATE CONSTRAINT fk_api_keys_created_by;
ALTER TABLE api_keys VALIDATE CONSTRAINT fk_api_keys_revoked_by;
ALTER TABLE api_keys VALIDATE CONSTRAINT ck_api_keys_revoker;
ALTER TABLE delivery_cycles VALIDATE CONSTRAINT fk_cycle_actor_user;
ALTER TABLE delivery_cycles VALIDATE CONSTRAINT ck_cycle_replay_fields;
ALTER TABLE delivery_replay_audit_events VALIDATE CONSTRAINT fk_replay_audit_actor_user;
ALTER TABLE delivery_replay_audit_events VALIDATE CONSTRAINT ck_replay_audit_one_actor;
```

#### F. API
| Operation | Permission | Request | Success | Errors |
|---|---|---|---|---|
| `GET /v1/console/organizations/{organizationId}/projects` | PROJECT_READ | — | 200 `{"projects": [Project]}` (≤ `max-per-organization`) | 401, 403, 404 |
| `POST /v1/console/organizations/{organizationId}/projects` | PROJECT_MANAGE | `{"name": 1..120, "environment": "development"\|"staging"\|"production"}` | 201 `Project`, `Location` | 400, 401, 403, 404, 409 exists, 409 limit (429 added by A.8) |
| `GET /v1/console/projects/{projectId}` | PROJECT_READ | — | 200 `Project` | 401, 403, 404 |
| `PATCH /v1/console/projects/{projectId}` | PROJECT_MANAGE | `{"name": 1..120}` | 200 `Project` | 400, 401, 403, 404, 409 exists |
| `GET /v1/console/projects/{projectId}/api-keys` | API_KEY_READ | `includeRevoked` (default false), `limit` 1..100, `cursor` | 200 `{"apiKeys": [ApiKey], "nextCursor"}` newest first | 400, 401, 403, 404 |
| `POST /v1/console/projects/{projectId}/api-keys` | API_KEY_MANAGE | `{"name": 1..80}` | 201 `{"apiKey": ApiKey, "secret": "hr_live_<12>_<43>"}`, `Cache-Control: no-store` | 400, 401, 403, 404, 409 `api-key-limit-reached` (429 added by A.8) |
| `DELETE /v1/console/projects/{projectId}/api-keys/{apiKeyId}` | API_KEY_MANAGE | — | 204 (also when already revoked) | 401, 403, 404 |

`Project {id, organizationId, name, environment, createdAt}`; `ApiKey {id, name, keyPrefix, createdAt, createdBy {userId|null, email|null}|null, lastUsedAt|null (accurate to the sampling window), revokedAt|null, revokedBy {…}|null}`. The secret is never returned again and never logged.

#### G. Configuration and deployment
`hookrelay.console.projects.max-per-organization` (20, PROPOSED; Phase B replaces it with the plan limit), `hookrelay.console.api-keys.max-active-per-project` (20, PROPOSED).

#### H. Behaviour
**H.1 Create project** (transaction): first lock `SELECT 1 FROM organizations WHERE id = ? AND deactivated_at IS NULL FOR NO KEY UPDATE` (no row → 404; Section 5.6); count projects ≥ limit → 409; `INSERT … ON CONFLICT (organization_id, name, environment) DO NOTHING RETURNING id` (none → 409 exists); audit `PROJECT_CREATED`.

**H.2 Key generation** (`ApiKeyGenerator`, one `SecureRandom` instance per bean, `SecureRandom.getInstanceStrong()` not used because it may block; the default `new SecureRandom()` is a CSPRNG): prefix = 12 characters drawn uniformly from `[A-Za-z0-9]` (rejection sampling on bytes); secret = base64url without padding of 32 random bytes (43 characters); raw key `hr_live_<prefix>_<secret>`; the generator asserts the result matches `ApiKeyAuthService.KEY_PATTERN` (move the pattern to a shared constant in `auth`). Hash = `ApiKeyAuthService.sha256(raw)`.

**H.3 Create key** (transaction): first lock the organization with `deactivated_at IS NULL` (`ConsoleMutationGuard.lockActiveOrganization`, no row → 404; without this re-check a deactivation committed after the interceptor's check would leave a new active key that `ApiKeyAuthService`, which does not read `organizations`, accepts), then the project row (`SELECT … FROM projects WHERE id = ? AND organization_id = ? FOR NO KEY UPDATE`); count active keys ≥ limit → 409; up to three attempts of `INSERT INTO api_keys (id, project_id, name, key_prefix, key_hash, created_by_user_id) VALUES (…) ON CONFLICT (key_prefix) DO NOTHING RETURNING id, created_at` with a fresh key each time (a prefix collision is astronomically unlikely; three misses → `IllegalStateException`, 500); audit `API_KEY_CREATED` with `details {"keyPrefix": "…"}` (the prefix is not secret; it is shown in lists and is the lookup key). The raw key lives only in the response object; the controller sets `Cache-Control: no-store`.

**H.4 Revoke** (transaction): first lock the organization with `deactivated_at IS NULL` (no row → 404; keys of a deactivated organization are already revoked); then `UPDATE api_keys SET revoked_at = now(), revoked_by_user_id = ? WHERE id = ? AND project_id = ? AND revoked_at IS NULL`; 1 row → audit `API_KEY_REVOKED`; 0 rows → exists in this project (revoked) → 204 without audit; else 404. Effective on the key's next request (per-request `revoked_at IS NULL`, ADR-011, G12).

**H.5 Actor.** Every place that wrote `apiKeyId` as the actor now switches on `ProjectIdentity.actor()`: `ApiKeyActor` → `actor_api_key_id`, `UserActor` → `actor_user_id`. Replay idempotency (ADR-020) is unchanged: keys stay scoped to `(project, delivery, key)` whoever replays; an idempotent repeat (200, `replayed=false`) returns the original cycle, whose actor is whoever started it.

#### I. Security controls and abuse cases
Raw key shown once and never stored or logged (log-capture test; the response object's `toString` redacts the secret); keys of another project or organization → 404; viewer cannot create or revoke (403); revocation effective on the next machine request (test with the revoked key → 401); key limit; creation rate-limited (A.8); entropy and format tested; a key created through the console authenticates exactly like an operator-created key (test).

#### J. Tests
Unit: `ApiKeyGeneratorTest` — `givenGeneratedKey_whenMatchedAgainstAuthPattern_thenMatches`, `givenTenThousandKeys_whenGenerated_thenPrefixesAndSecretsDistinct`, `givenGeneratedPrefix_whenInspected_thenOnlyAlphanumericOfLength12`; `ActorTest` (pattern-matching exhaustiveness compiles; trivial). Migration (`migration/SchemaUpgradeIntegrationTest`, extended): `givenExistingReplayCycles_whenMigrated_thenConstraintsValidAndOldRowsAccepted`, `givenCycleWithBothActors_whenInserted_thenCheckViolation`, `givenReplayCycleWithoutActor_whenInserted_thenCheckViolation`, and the ADR-027 rule-6 evidence test in the V15/V16 style: `givenOpenReplayTransactionOfPreviousBuild_whenActorMigrationsRun_thenBothCommitWithoutDeadlock` (start the previous-build replay transaction, insert its cycle, signal a latch before its audit INSERT; start the migrations on a second connection and use bounded polling of `pg_locks`/`pg_blocking_pids` to observe the migration waiting for `ACCESS EXCLUSIVE` on `delivery_cycles` (identify both connection PIDs); release the latch immediately while it is waiting, let replay insert its audit row and commit, then let the migrations acquire the cycle lock and proceed to the audit-table step; bounded future waits shorter than the configured lock timeout, no sleeps; assert both commits succeed, the replay cycle and audit row remain, no `40P01` occurs and migrations complete within their lock timeouts), `givenOpenApiKeyAuthenticationRead_whenApiKeyMigrationRuns_thenMigrationWaitsAtMostLockTimeout`. HTTP (`project/api/ProjectConsoleHttpIntegrationTest`, `auth/apikey/api/ApiKeyConsoleHttpIntegrationTest`): *red first* `givenDeveloper_whenCreateApiKey_then201SecretOnceAndKeyAuthenticatesMachineApi`; `givenOrganizationDeactivatedAfterAuthorization_whenCreateApiKey_then404AndNoKey` (spy between the interceptor and the service, as in A.3); `givenCreatedKey_whenListed_thenNoSecretAndHashNotExposed`; `givenViewer_whenCreateApiKey_then403`; `givenRevokedKey_whenUsedOnMachineApi_then401`; `givenAlreadyRevokedKey_whenRevokedAgain_then204WithoutSecondAuditRow`; `givenKeyOfOtherProject_whenRevoked_then404AndKeyStillActive`; `givenTwentyActiveKeys_whenAnotherCreated_then409ApiKeyLimitReached`; `givenConcurrentCreatesAtLimitMinusOne_whenCreated_thenExactlyOneSucceeds`; `givenKeyCreation_whenLogsCaptured_thenSecretAbsent`; `givenAdmin_whenCreateProject_then201AndAuditRow`; `givenDuplicateNameAndEnvironment_whenCreateProject_then409`; `givenProjectOfOtherOrganization_whenGetProject_then404`. Replay actor (`delivery/api/DeliveryReplayHttpIntegrationTest`, extended): `givenApiKeyReplay_whenAudited_thenActorApiKeySet` (unchanged behaviour). Matrix test extended with the seven routes.

#### K. Documentation, runbooks and ADR
ADR-031 amendment (dated): "Step A.5: `ProjectIdentity` carries an explicit `Actor` (API key or user). `delivery_cycles` and `delivery_replay_audit_events` accept exactly one of `actor_api_key_id` and `actor_user_id` (CHECK `num_nonnulls(...) = 1`). API keys record the creating and revoking user." `docs/runbooks/api-key-compromise.md` updated; `README.md` ("Creating API keys": console first, SQL for break-glass).

#### L. Verification commands and PR evidence
`./gradlew --no-daemon test --tests 'com.hookrelay.project.*' --tests 'com.hookrelay.auth.*' --tests 'com.hookrelay.delivery.*' --tests 'com.hookrelay.migration.*'`; `./gradlew --no-daemon clean check bootJar`; compose smoke with `--fanout --e2e` (replay path unchanged). Evidence: red run; migration run against a database populated by the R5.4 seed scripts (lock wait and duration of each statement from the Flyway log).

#### M. Acceptance criteria
1. All J tests pass; red-first failed on the parent commit.
2. A console-created key authenticates `POST /v1/events` (202) and stops working after revocation (401) — one test.
3. The secret appears only in the 201 response (response and log assertions).
4. The five migrations apply on an empty database and on a populated V-current database; the DO block finds exactly one constraint; validation succeeds; the rule-6 evidence test shows no deadlock with an open replay transaction of the previous build.
5. Machine replay records `actor_api_key_id` as before; the R4.3 replay tests pass unmodified.
6. Matrix test covers the new routes; OpenAPI proofs complete; ADR-031 amendment present; `clean check bootJar` green.
7. No key can be created in an organization deactivated after authorization (test).

#### N. Risk, rollback and scope
Risk HIGH (credential issuance; constraint replacement on a hot table). Rollback: revert code; migrations forward-only and compatible with the previous build (it never writes user actors). Not here: project deletion (Q-A08), key expiry dates and scopes (follow-up), console replay (A.6).
Alternatives rejected: one migration for all four tables (holds ACCESS EXCLUSIVE on `projects` and `api_keys` while waiting for `delivery_cycles`, the opposite of replay's order; ADR-027 rule 6); a separate `user_api_keys` table (two authentication paths).
Completion gate: **PASS** when criteria 1 to 7 hold and the independent review approved key generation and the constraint change; **FAIL** if any existing test (notably the R4.3 replay tests) was weakened or removed, or the independent review is missing (HIGH step).

#### O. Implementation record (2026-12-06)
Facts verified while implementing A.5 against PostgreSQL 18.7 and the resolved Spring Boot 4.1.2
classes, and where the implementation differs from D to K above. The code and the amendment of
ADR-031 (with its implementation notes) are authoritative for the details.
- Approved values: `projects.max-per-organization` 20 and `api-keys.max-active-per-project` 20,
  **APPROVED 2026-12-05** (maintainer decision, all PROPOSED Phase A defaults); Section 8 and
  `docs/configuration.md` are updated.
- Migrations: `V30__console_project_actor_columns.sql` to `V34__validate_console_actor_constraints.sql`
  (V29 was the newest), one existing table each with `SET LOCAL lock_timeout = '5s'`, NOT VALID
  constraints validated in V34. The DO block of V32 uses `SELECT ... INTO STRICT`, so zero or two
  matching CHECKs stop the migration (tested both ways).
- Rule-6 evidence differs from J's expectation: an open replay transaction of the previous build
  (cycle inserted, audit row not yet) holds ROW SHARE on `api_keys` through the key-share check of
  `fk_cycle_actor`, so a deployment from V29 first waits in **V31 for `api_keys`**, not in V32 for
  `delivery_cycles`; a deployment from V31 waits in V32 for `delivery_cycles`. In both cases the
  waiting migration holds no other application table and both sides commit without `40P01`.
  `givenOpenReplayTransactionOfPreviousBuild_whenActorMigrationsRun_thenBothCommitWithoutDeadlock`
  is therefore parameterized over the two starting versions; the migration headers say which lock
  each migration can wait for. The SHARE ROW EXCLUSIVE lock on `users` for the new foreign keys can
  wait only for the console's single-statement user upsert.
- Populated run (L): V30 to V34 applied with `psql -1` per file (Flyway's transaction per
  migration) to a PostgreSQL 18.7 container at V29 seeded with `generate_series` (5,000 projects,
  10,000 API keys, 200,000 dead-lettered deliveries, 300,000 cycles of which 100,000 API-key
  replays, 100,000 replay audit rows; the R5.4 seeders fill only the outbox, which A.5 does not
  touch). With no concurrent session every statement of V30 to V33 took under 5 ms (the V31 index
  build 4.3 ms, V32's DO block 2.0 ms), and in V34 only `VALIDATE CONSTRAINT
  ck_cycle_replay_fields` took long, 1.5 s, under SHARE UPDATE EXCLUSIVE, which does not block reads
  or writes; the other seven validations took under 20 ms. All eight constraints ended validated
  and every replay cycle and audit row kept its API-key actor. This was a local scratch run on a
  laptop, not the reference runner.
- API-key creation locks through `ConsoleMutationGuard.lockActiveOrganizationOfProject(projectId)`
  (prepared in A.3; the same organization row, found from the project, with the role re-read)
  instead of H's `lockActiveOrganization(organizationId)` literal, then the project row `FOR NO KEY
  UPDATE`. A project that is not the caller's answers 404 "Project not found", a key ID that is not
  the project's 404 "API key not found". Project creation locks with `lockActiveOrganization` as
  written; a rename locks with `lockActiveOrganizationOfProject`.
- Packages: the leaf interface `console.ConsoleAuditLog` (implemented by
  `organization.application.ConsoleAuditLogAdapter`) lets `project` and `auth.apikey` write the
  organization audit log without importing `organization` (Section 5.11 updated);
  `ProjectNotFoundException` moved from `organization.application` to `project.application`, and
  the console's `Page` and `PageLimits` to `common.pagination`. `verifyImportHygiene` enforces the
  directions.
- Audit details: `PROJECT_CREATED` and `PROJECT_RENAMED` carry none; `API_KEY_CREATED` carries
  `{"keyPrefix": "<prefix>"}`, the one details value that is not a lower-case token, accepted only
  in the form of `ApiKeyFormat.PREFIX`; `API_KEY_REVOKED` carries none. A second revocation of a
  revoked key answers 204 without a write or an audit row.
- Key format: `ApiKeyFormat.KEY_PATTERN` is now shared by `ApiKeyAuthService`,
  `ApiKeyGenerator` and `LocalDevDataInitializer`; generated keys are
  `hr_live_<12 of [A-Za-z0-9], rejection-sampled>_<43 base64url characters of 32 random bytes>`,
  inserted with `ON CONFLICT (key_prefix) DO NOTHING` and at most three attempts.
- The project list is bounded by `projects.max-per-organization` (no cursor; an organization never
  holds more). Project names are trimmed, 1 to 120 characters; key names 1 to 80. Jackson coerces a
  JSON number to a string name, as for organization names (A.3), so only non-scalar names are 400.
- Tests beyond J: `ApiKeyManagementServiceTest`, `ProjectServiceTest`, `EnvironmentTest`,
  `ConsoleAuditLogAdapterTest`, `LocalDevDataInitializerIntegrationTest` (a console revocation of
  the development key no longer breaks the local seed), the user-actor replay test in
  `DeliveryReplayIntegrationTest`, V32's zero-or-two-match refusal, every name and cursor
  refusal, and the unverified email on every new route. The matrix test's project table covers the
  seven routes (28 cases) and the cross-tenant test sends another organization's project and key.
- R4.3 replay tests: the replay signature takes an `Actor`, so the call sites in
  `DeliveryReplayIntegrationTest` and its siblings pass `new ApiKeyActor(key)` instead of the key's
  UUID, and the audit column list gains `actor_user_id` (asserted null). No assertion was removed
  or weakened; M.5's "unmodified" holds for behaviour, not for the source text.
- Diagrams: `docs/diagrams/07-identity-and-console.md` 7.11 to 7.13 (project creation and rename,
  key creation and revocation, the key lifecycle with the actor of a request), `05-data-model.md`
  (5.1, 5.3, 5.4, 5.5) and `01-system-overview.md` (1.1, 1.3). Rendered with
  `minlag/mermaid-cli` 12.0.1 (pinned digest).

---

### Step A.6 — Console routes over the existing project resources (endpoints, subscriptions, events, deliveries, attempts, cycles, replay)

**Effort:** M · **Risk:** MEDIUM · **Independent review:** not required · **ADR:** none (covered by ADR-030)

#### A. Objective
Give the dashboard the same project operations a machine client has, under `/v1/console/projects/{projectId}/...`, with role checks, user attribution and organization audit rows, by reusing the existing application services and DTOs unchanged.

#### B. Preconditions
A.5 merged (user actor in `TenantContext`).

#### C. Existing implementation (verify on the branch before writing)
Controllers `endpoint/api/EndpointController` (`/v1/endpoints`), `endpoint/api/EndpointSubscriptionController`, `event/api/EventController` (`@RequestMapping("/v1/events")`: `POST` and `GET /{eventId}` only), `delivery/api/DeliveryController` (`@RequestMapping("/v1")`: `GET /deliveries`, `/deliveries/{deliveryId}`, `/deliveries/{deliveryId}/attempts`, `/deliveries/{deliveryId}/cycles` and `GET /events/{eventId}/deliveries`), `delivery/api/DeliveryReplayController`; `delivery/repository/DeliveryStore.replay`, which owns the replay transaction (`transactions.execute(…)`) and returns early on an idempotent repeat (`repeat.isPresent()`); services `EndpointService`, `EndpointSubscriptionService`, `EventQueryService`, `DeliveryQueryService`, the replay service of R4.3; `endpoint/application/EndpointDeliveryHooks` (the dependency-inversion pattern of ruling X-09/R4.2); ADR-008 (DNS resolution outside the transaction during endpoint registration).

#### D. Files
Create:
- `endpoint/api/ConsoleEndpointController` (`@RequestMapping("/v1/console/projects/{projectId}/endpoints")`), `endpoint/api/ConsoleEndpointSubscriptionController`, `event/api/ConsoleEventController` (`GET /v1/console/projects/{projectId}/events/{eventId}` only), `delivery/api/ConsoleDeliveryController` (`@RequestMapping("/v1/console/projects/{projectId}")`: `GET /deliveries`, `/deliveries/{deliveryId}`, `/deliveries/{deliveryId}/attempts`, `/deliveries/{deliveryId}/cycles` and `GET /events/{eventId}/deliveries`, mirroring `DeliveryController` one to one), `delivery/api/ConsoleDeliveryReplayController`. All are conditional on the console (A.2 `ConsoleConfiguration`). Each method mirrors its machine twin one to one (same request/response DTOs, same validation, same query parameters, same status codes), carries `@ConsolePermission(<Section 6.3 permission>, scope = PROJECT)` and reads the project from `TenantContext` exactly as the twin does (the `{projectId}` path variable is consumed by the interceptor only).
- `endpoint/application/EndpointMutationListener` (interface: `beforeMutation(UUID projectId, EndpointMutation kind)` with `enum EndpointMutation { CREATE, UPDATE, ENABLE, DISABLE, DELETE, ROTATE_SECRET, SUBSCRIBE, UNSUBSCRIBE }`, `onEndpointCreated(UUID projectId, UUID endpointId)`, `onEndpointUpdated`, `onEndpointEnabled`, `onEndpointDisabled`, `onEndpointDeleted`, `onSecretRotated`, `onSubscriptionAdded(UUID projectId, UUID endpointId, String eventType)`, `onSubscriptionRemoved`), with a no-op default bean when no other implementation exists; `delivery/application/DeliveryMutationListener` (`beforeReplay(UUID projectId)`, `onReplayed(UUID projectId, UUID deliveryId, int newCycleNumber)`). Both interfaces live in `endpoint`/`delivery` and are implemented in `organization` (Section 5.11).
- `organization/application/ConsoleAuditMutationListeners` — implements both interfaces and acts only when `ConsoleContext` holds a user (machine requests: no lock, no audit row). `beforeMutation`/`beforeReplay` first charge the console action quota where one applies — for `kind == ROTATE_SECRET`, `ConsoleActionLimiter.acquire(ENDPOINT_SECRET_ROTATE, projectId)` (from A.8 on; charge-on-success, because it runs inside `EndpointService`'s transaction and rolls back with it), keeping the combined order of Section 5.6 — and then call `ConsoleMutationGuard.lockActiveOrganizationOfProject(projectId)`. Machine requests through an API key skip both, because `ConsoleContext` is empty, so machine rotations are never charged. The lock step is the console mutation's first lock (`organizations … deactivated_at IS NULL FOR NO KEY UPDATE`, Section 5.6), plus the re-read of the caller's membership and permission. The `on…` methods write an `organization_audit_events` row; target types `ENDPOINT`, `DELIVERY`; `details` for subscriptions `{"eventType": "<validated type>"}` (event types are validated identifiers, not free text).
Change:
- `EndpointService` and `EndpointSubscriptionService` call `beforeMutation(projectId, kind)` (the operation's `EndpointMutation` value) as the **first statement inside their existing transaction** and the `on…` method **after the row change in the same transaction**, never around the DNS step of ADR-008 (verify where each method's transaction begins; add the calls next to the existing `EndpointDeliveryHooks` calls where those exist).
- `DeliveryStore.replay` (not `DeliveryReplayService`, which has no transaction) calls `beforeReplay` as the first statement inside its `transactions.execute(…)` block and `onReplayed` after `INSERT_REPLAY_AUDIT`, **only on the `replayed = true` path**; the idempotent-repeat branch (`repeat.isPresent()`, 200 `replayed=false`) returns before it, so a repeat writes no second audit row. The listener receives the cycle number the store just inserted; the actor binding (`actor_user_id` versus `actor_api_key_id`) is A.5's.
- `docs/openapi.yaml` — mirrored operations (`security consoleBearer`, tag `console`, `operationId` prefixed `console`), each referencing the machine operation's schemas and response components and adding `403 ConsoleForbidden`; the twin's 401 is replaced by the console 401 component, and the twin's project-quota 429 is not copied (console requests are not charged by the project quota; A.8 adds the console 429 to every console operation); the replay mirror keeps its replay-quota 429 with an operation-specific proof. `OpenApiContractTest` — a rule that every console mirror documents exactly the twin's statuses plus 403, minus the project-quota 429 (until A.8), and `PROOFS` entries for each.
- Matrix test with all mirrored routes.

#### E. Database
None.

#### F. API
Eighteen mirrored operations (Section 6.3 rows marked A.6). Example: `POST /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay`, header `Idempotency-Key` (same rules as the machine route), body `ReplayRequest`, responses 202/200 `ReplayResponse`, 400, 401 (console), 403, 404, 409, 413, 429 (replay quota, shared with machine replays of the project), 503 (signing). The project request allowance (`ProjectRateLimiter`, 1,000/60 s) is **not** charged for console requests (they are limited per user by A.8); the replay quota (ADR-020) is charged, because it protects delivery capacity.

#### G. Configuration and deployment
None.

#### H. Behaviour
Identical to the twin operations for the same project and input, including problem bodies, except: authentication (console), the permission check, `Cache-Control: no-store` on every response, the extra audit row for mutations, and non-canonical paths: A.2's raw-URI check answers any console path containing `%`, `;` or a dot segment with the 400 "Request path is not acceptable" problem before the handler runs, so a console mirror called with a percent-encoded path variable (for example an invalid, encoded `eventType`) answers that 400 where the machine twin reaches validation and returns its own 400. Valid event types (`^[a-z0-9]+([._-][a-z0-9]+)*$`) and UUIDs never need encoding, so no valid request is affected. Signing-secret values returned by endpoint creation and rotation (ADR-015) are returned to the BFF exactly as the machine API returns them; the BFF shows them once (F.6). Status semantics are the twins': a console replay answers 202 with `replayed=true` for a new cycle and 200 with `replayed=false` for an idempotent repeat (ADR-020); the console has no event-ingestion route, and machine ingestion keeps answering an idempotent repeat with 202 and `Idempotent-Replayed: true` (`docs/openapi.yaml`).

#### I. Security controls and abuse cases
Viewer write attempts → 403 and no row change; another organization's project → 404 for every route; another project's endpoint or delivery ID under an authorized project → 404 (existing service predicates); replay by a developer recorded with `actor_user_id` and an organization audit row; machine twins unaffected (their tests pass unmodified).

#### J. Tests
`endpoint/api/ConsoleEndpointHttpIntegrationTest`, `delivery/api/ConsoleDeliveryHttpIntegrationTest`, `event/api/ConsoleEventHttpIntegrationTest`: *red first* `givenDeveloper_whenCreateEndpointThroughConsole_then201SameBodyAsMachineApiAndAuditRow`; `givenViewer_whenCreateEndpointThroughConsole_then403AndNoEndpoint`; `givenViewer_whenListDeliveries_then200SameItemsAsMachineApi`; `givenDeveloper_whenReplayThroughConsole_then202ActorUserRecordedAndAuditRow`; `givenReplayQuotaExhaustedByMachineClient_whenConsoleReplay_then429`; `givenEndpointOfOtherProject_whenFetchedUnderAuthorizedProject_then404`; `givenProjectOfOtherOrganization_whenAnyConsoleProjectRoute_then404AndNoRowsChanged` (parameterized over all 18 routes); `givenSigningKeyMissing_whenConsoleCreateEndpoint_then503SigningUnavailable`; `givenMachineRequest_whenEndpointCreated_thenNoOrganizationAuditRow`; `givenIdempotentConsoleReplayRepeat_whenReplayed_then200AndNoSecondAuditRow`; `givenOrganizationDeactivatedAfterAuthorization_whenConsoleCreateEndpoint_then404AndNoEndpoint`; `givenConsoleEventDeliveries_whenListed_thenSameBodyAsMachineEventDeliveries` (the route served by `ConsoleDeliveryController`); `givenMirroredOperations_whenComparedWithTwins_thenSameStatusesDocumentedPlus403` (contract rule test); `givenPercentEncodedPathVariable_whenConsoleMirrorCalled_then400PathRejectedNotTwinValidationProblem` (pins the documented exception; the body-equality assertions of M.2 use only canonical paths). Matrix test extended.

#### K. Documentation, runbooks and ADR
`README.md` console paragraph lists the mirrored resources; `docs/openapi.yaml` description notes the mirroring rule.

#### L. Verification commands and PR evidence
`./gradlew --no-daemon test --tests 'com.hookrelay.endpoint.*' --tests 'com.hookrelay.delivery.*' --tests 'com.hookrelay.event.*' --tests 'com.hookrelay.contract.*'`; `clean check bootJar`; compose smoke `--fanout --e2e --newman-image …` (machine contract unchanged). Evidence: red run; Newman results unchanged.

#### M. Acceptance criteria
1. All J tests pass; red-first failed on the parent commit.
2. For each mirrored GET, the console response body equals the machine response body for the same project and query (asserted per route).
3. Every existing machine-route test passes without modification; Newman collections unchanged and green.
4. Every console mutation writes exactly one organization audit row; machine mutations write none.
5. OpenAPI mirror rule and proofs pass; `clean check bootJar` green.

#### N. Risk, rollback and scope
Risk MEDIUM. Rollback: revert (no data change). Not here: event ingestion from the dashboard ("send test event", Q-A09), payload rendering (F.6).
Completion gate: **PASS** when criteria 1 to 5 hold; **FAIL** if any existing machine-route test or Newman assertion was weakened or removed.

#### O. Implementation record (2026-12-06)
Facts verified while implementing A.6 against the resolved Spring Boot 4.1.2 classes and
PostgreSQL 18.7, and where the implementation differs from D to K above. The code, ADR-030's
implementation notes for A.6 and `docs/openapi.yaml` are authoritative for the details.
- Mirrors: the five console controllers declare their machine twin's parameters and then call the
  twin's handler method (`ConsoleEndpointController` calls `EndpointController`, and so on), so
  binding, validation, services, bodies and problems are the twin's by construction. Eighteen
  operations: every machine operation except `POST /v1/events`.
- Listeners: `EndpointMutationListener.beforeMutation` is the first statement of the existing
  transaction of every endpoint and subscription mutation, before the signing-key check and the
  event-type validation as well; an endpoint deletion calls it right after its two `SET LOCAL`
  timeouts, so the 5-second lock timeout bounds the organization lock too. The `on...` calls follow
  a real row change only: enabling an enabled endpoint, disabling a disabled one and subscribing an
  existing subscription write no audit row, like a replay repeat. `DeliveryStore.replay` calls
  `beforeReplay` first and `onReplayed` after `INSERT_REPLAY_AUDIT`, only for a new cycle.
- Lock order: after `ConsoleMutationGuard.lockActiveOrganizationOfProject` (organization row, step
  4 of Section 5.6) the listener locks the project row `FOR KEY SHARE` (step 5), the lock that the
  audit row's composite foreign key `fk_org_audit_project` takes at the insert anyway. Taking it
  late deadlocked: a machine `POST /v1/endpoints` holds the project row `FOR UPDATE` and waits for
  a console deletion's or URL change's endpoint row in `idx_endpoints_project_url_active` (the
  same URL), while that console transaction's audit insert waited for the project row. Reproduced
  before the fix (`givenConsoleDeletionPausedBeforeItsAuditRow_whenMachineCreatesTheSameUrl_
  thenNoDeadlockAndBothSucceed`: the machine request was the deadlock victim, 503); with the lock
  taken first, the creation waits for the console change to commit and both succeed. The key-share
  lock conflicts only with `FOR UPDATE` (project rename; endpoint creation until the second ADR-019
  amendment of 2026-12-15 moved its project lock to `FOR NO KEY UPDATE`, which also keeps the cycle
  above from forming), never with the key-share locks of ingestion.
- No-op defaults: `config.MutationListenerDefaults` declares `NoOpEndpointMutationListener` and
  `NoOpDeliveryMutationListener` under `@ConditionalOnBooleanProperty(name =
  "hookrelay.console.enabled", havingValue = false, matchIfMissing = true)` (attributes verified
  with `javap` on `spring-boot-autoconfigure-4.1.2.jar`), the exact complement of
  `ConsoleConfiguration`, which imports `organization.application.ConsoleAuditMutationListeners`.
  `@ConditionalOnMissingBean` was not used: outside auto-configuration its outcome depends on the
  processing order of configuration classes. `EndpointService` and `DeliveryStore` keep their
  previous constructors (no listener) beside the `@Autowired` ones, so the existing machine-route
  and store tests that build them stay unmodified (M.3).
- Audit details: `SUBSCRIPTION_ADDED` and `SUBSCRIPTION_REMOVED` carry `{"eventType": ...}` in
  the form of the new shared `common.EventTypes` (up to 128 characters, also used by event
  ingestion and the subscription service, unchanged in behaviour); `DELIVERY_REPLAYED` carries
  `{"cycleNumber": "<n>"}` (the listener's new cycle number); `ENDPOINT_*` carry none. Target
  types `ENDPOINT` (subscriptions too) and `DELIVERY`.
- OpenAPI rule, stricter than D's wording: a mirror documents its twin's statuses plus 403 **and
  404** (the project selector of Section 5.6, needed where the twin has no 404: `GET` and `POST
  /v1/endpoints`, `GET /v1/deliveries`), minus the project quota's 429; the replay mirror keeps
  the replay quota's 429. A read's 403 is `EmailNotVerified` (every role holds `ENDPOINT_READ`,
  `EVENT_READ` and `DELIVERY_READ`, as for A.5's reads); a change's is `ConsoleForbidden` with
  `EmailNotVerified` in `x-problem-alternatives`. Problems reference the console counterpart of the
  twin's component, because every console response carries `Cache-Control: no-store` and the
  machine `BadRequest`, `NotFound`, `Conflict`, `UnsupportedMediaType` and `InternalError` do not
  declare it: `ConsoleBadRequest`, `ConsoleNotFound`, `ConsoleInternalError` and the new
  `ConsoleConflict` and `ConsoleUnsupportedMediaType`; `PayloadTooLarge`, `RateLimited`,
  `ServiceUnavailable` and `SigningUnavailable` are shared. Only the mirrors carry an
  `operationId` (`console...`); the machine operations have none and are unchanged.
- Quotas: console requests are never charged by `ProjectRateLimiter` (they do not pass the API-key
  filter; tested by reading `project_request_limits`), a console replay is charged by the
  project's replay quota, shared with machine replays (tested with a quota the machine client
  exhausted).
- Package map: `verifyImportHygiene` now enforces Section 5.11's "listener interfaces only": a
  production file under `organization` may import from `endpoint` and `delivery` only
  `EndpointMutationListener` and `DeliveryMutationListener` (with their nested types).
- Tests beyond J: `ConsoleAuditMutationListenersTest` (unit), the A.6 detail forms in
  `OrganizationAuditServiceTest`, every change and its audit row with the no-ops, every machine
  change without an organization audit row, a body comparison per mirrored GET and query
  (M.2), the twin's 400, 409 and 415 problems on the console, the unverified email on all 18
  mirrors, and the console's missing ingestion route. The matrix adds 18 rows (72 cases) and its
  cross-tenant project test covers the mirrors. `givenSigningKeyMissing_...` reports the real
  signing service unconfigured through a Mockito spy (`isConfigured` false) inside the class's own
  context, instead of a context without a signing key. A.2's
  `ConsoleContextLeakHttpIntegrationTest` unverified-email case now ends with a machine
  `POST /v1/endpoints` on the same thread and asserts no organization audit row (A.2's note);
  A.3's malformed-UUID test malforms only UUID path variables (an event type is not one); A.2's
  every-route 401 test counts 38 console operations.
- Diagrams: `docs/diagrams/07-identity-and-console.md` 7.14 (an endpoint change through a mirror)
  and 7.15 (a console replay); `01-system-overview.md` view 1.3.
- Review fix (2026-12-07, PR #48 review, comment 6): `EndpointService.updateEndpoint` always
  saved and always reported `onEndpointUpdated`, so `PATCH {}` or a repeat of the current values
  took the organization lock and wrote `ENDPOINT_UPDATED`, and `PATCH {"enabled": false}` was
  audited as an update. A patch that changes nothing (the URL compared in canonical form) now
  returns the endpoint before any transaction: no lock, no write (`updated_at` stays, on the
  machine API too) and no audit row. Under the row lock the change is compared again;
  `onEndpointUpdated` is reported for a URL or description change, `onEndpointEnabled` or
  `onEndpointDisabled` when the flag flips (two rows for a patch that does both). Tests:
  `ConsoleEndpointHttpIntegrationTest.givenNoOpPatches_whenSentThroughConsole_then200WithoutAuditRowOrOrganizationLock`
  (answered while another transaction holds the organization row) and
  `givenEnabledFlagPatches_whenSentThroughConsole_thenAuditedAsDisabledAndEnabled`, both red
  before the fix; `EndpointLifecycleIntegrationTest`'s same-URL case now asserts no write.

---

### Step A.7 — Offboarding: account deletion, organization deactivation, Keycloak admin client

**Effort:** M · **Risk:** MEDIUM · **Independent review:** recommended, not required (a second reader reviews H.1's failure handling) · **ADR:** ADR-032

#### A. Objective
Let a user delete their account (HookRelay data anonymised, Keycloak user deleted, access ends within one request) unless they are the last owner of an active organization, and let an owner deactivate an organization (all its API keys revoked at once, console access ended, accepted work still delivered).

#### B. Preconditions
A.4 and A.5 merged (invitations table and key revocation columns). A.1's `hookrelay-backend-admin` client and its secret exist in the secrets directory.

#### C. Existing implementation (verify on the branch before writing)
`users.status`, `deletion_email_confirmed` and `deletion_requested_at`/`deleted_at` (A.2); `AuthoritativeUserClaimsLookup` (A.2); `organizations.deactivated_at` (A.3); last-owner trigger (A.3); `spring.task.scheduling.pool.size: 5` with the start-up check "pool below the loops this instance runs" and `config/ConnectionBudgetValidator` (scheduler loops reserve one connection each, R3.4); `RestClient` not yet used in the backend (the webhook transport uses HttpClient 5 directly).

#### D. Files
Create: `auth/keycloak/KeycloakAdminProperties` (`hookrelay.console.keycloak-admin.*`, Section 8), `auth/keycloak/KeycloakAdminClient` (H.2), `auth/keycloak/KeycloakAdminUnavailableException`; `auth/user/UserOffboardingService`, `auth/user/OrganizationOffboardingPort` (interface declared in `auth.user`: `List<UUID> lockAndRemoveMemberships(UUID userId)` returning the organizations where the user is the sole owner of an active organization, or removing every membership and writing the audit rows when that list is empty; it must run inside the caller's transaction), `auth/user/UserOffboardingJob` (`@Scheduled(fixedDelayString = "${hookrelay.console.offboarding.retry-interval:5m}")`, a console bean, so it exists only when the console is enabled); `organization/application/OrganizationOffboardingAdapter implements OrganizationOffboardingPort` (the X-09/R4.2 hooks pattern: `auth` does not depend on `organization`, Section 5.11); `organization/application/OrganizationDeactivationService`; DTOs; `organization/application/ConfirmationMismatchException` (400 `about:blank`, "The confirmation does not match the organization name").
Change: `auth/user/UserProvisioningService`'s `AuthoritativeUserClaimsLookup` wiring (A.2: A.7 uses `KeycloakAdminClient.getUser` as the authoritative live lookup when `keycloak-admin` is enabled), `auth/console/api/ConsoleMeController` (`DELETE`), `organization/api/OrganizationConsoleController` (`POST …/deactivate`), `application.yml` (`spring.task.scheduling.pool.size: 6` and the loop list comment: "6. offboarding UserOffboardingJob"), the scheduler-pool start-up check and `ConnectionBudgetValidator` (six loops when the console is enabled), `ProductionConfigurationGuard` rule *CFG-AUTH-KEYCLOAK-ADMIN* (next free CFG number; admin secret non-blank when console enabled; test `givenConsoleEnabledWithoutAdminSecret_whenPostProcessEnvironment_thenFailsWithCfgAuthKeycloakAdmin`), `docs/openapi.yaml`, `OpenApiContractTest`, matrix test, `docs/architecture.md` (ADR-032), `docs/identity-operations.md` (reactivation SQL), the R8.6 data-subject-request procedure if present (otherwise a section in `docs/identity-operations.md`).

#### E. Database
None (columns exist). Statement shapes in H.

#### F. API
| Operation | Permission | Request | Success | Errors |
|---|---|---|---|---|
| `DELETE /v1/console/me` | AUTHENTICATED, `@AllowUnverifiedEmail` (a user who never verified the address can still delete the account; they are authenticated by Keycloak, and an unverified user can hold no membership, because every membership route requires a verified email) | header `X-Confirm-Delete: delete-my-account` (exact) | 204 (Keycloak user deleted) or 202 `{"status": "DELETION_PENDING"}` (Keycloak deletion will be retried) | 400 (missing confirmation), 401, 409 `last-owner` with extension `organizationIds: [uuid]` (the organizations the user must transfer first) (429 added by A.8) |
| `POST /v1/console/organizations/{organizationId}/deactivate` | ORG_DEACTIVATE | `{"confirmName": string}` equal to the current name | 200 `{"deactivatedAt": date-time, "revokedApiKeys": int, "revokedInvitations": int}` | 400 (mismatch), 401, 403, 404, 409 `billing-state-conflict` (added by `docs/BILLING_PLAN.md` B.6: a TRIALING account with a pending subscription or an open `CLIENT_VERIFIED`/`AUTHENTICATED` checkout, ACTIVE or PAST_DUE) (429 added by A.8) |

#### G. Configuration and deployment
Section 8 keys `hookrelay.console.keycloak-admin.*`, `offboarding.retry-interval`. `deploy/compose.prod.yml` backend: `HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL: http://keycloak:8080`, secret `hookrelay.console.keycloak-admin.client-secret` mounted. The backend reaches Keycloak over `edge`; no egress change.

#### H. Behaviour
**H.1 Delete account** — three phases (+ pre-check / pre-delete persistence); no network call inside a transaction (AGENTS.md rule 9):
0. Pre-Phase-1 current-address check (outside any transaction): `UserOffboardingService` calls `KeycloakAdminClient.getUser(subject)` (`GET /admin/realms/hookrelay/users/{subject}`, using the `view-users` role of I) so cross-organization revocation and deletion-window blocking bind to **live** Keycloak address ownership rather than a stale access token (`accessTokenLifespan = 300 s`, A.1 H.2) or outdated `users` claims:
   - `200` → returns live `(liveEmail, liveEmailVerified)` (authoritative for Phase 1).
   - `404` (already gone in Keycloak) → live ownership unconfirmable (`deletionEmailConfirmed = false`).
   - `KeycloakAdminUnavailableException` → Keycloak unreachable (`keycloakReachable = false`); Phase 1 proceeds without touching other organizations' invitations and defers live address confirmation + pre-delete revocation to `UserOffboardingJob` **before** it calls `deleteUser`.
1. Transaction 1 (`UserOffboardingService`, calling `OrganizationOffboardingPort` inside it): lock the user row `FOR NO KEY UPDATE` and read `email_normalized`, `email_verified`, `email_claims_iat`, `deletion_email_confirmed` and `status`. When pre-check 0 reached Keycloak (`200`), synchronize `email`, `email_normalized` and `email_verified` under the lock from live `(liveEmail, liveEmailVerified)` and set `deletion_email_confirmed = TRUE`; when Keycloak returned `404` or was unreachable, set `email_verified = FALSE` and `deletion_email_confirmed = FALSE` (live ownership is unconfirmed, so `DELETION_PENDING` never blocks or revokes third-party invitations blindly on stale claims). Only when `deletion_email_confirmed = TRUE` and `email_verified = TRUE` and `email_normalized` is non-null, acquire the A.4 SHA-256 normalized-address advisory lock before the adapter selects the union of membership organizations and organizations with an open invitation (including expired-unrevoked) matching that `email_normalized`; when unverified or unconfirmed, skip the address advisory lock and select **only** the user's membership organizations (leave every invitation matching any address in other organizations untouched). Lock the selected organization rows `FOR NO KEY UPDATE` in ascending ID order, then re-read the user's memberships (and, only when `deletion_email_confirmed = TRUE` and `email_verified = TRUE`, matching open/expired-unrevoked invitations) under the locks; for each active organization where the user is the only owner → collect; if any → roll back, 409 with their IDs. Otherwise delete all the user's memberships (active and deactivated organizations). When `deletion_email_confirmed = TRUE` and `email_verified = TRUE`, revoke every matching open invitation across all organizations (`revoked_at = now()`, `revoked_by_user_id =` the deleting user, retaining the stored address to satisfy NOT NULL and format checks) and write a SYSTEM `INVITATION_REVOKED` audit row per revoked invitation without the email or the deleting user's ID in its details. Invitation reads return only open rows and never expose revoked addresses (A.4 F); the retained closed rows age out normally. The open invitations the user created in the organizations it leaves are revoked with the memberships (`revoked_by_user_id =` the deleting user; a SYSTEM `INVITATION_REVOKED` row each with the reason `creator-deleted`), so an invitation cannot grant a role after its creator is gone (PR #48 review, comment 2; A.4 O); their `created_by_user_id` reference stays. Set `status = 'DELETION_PENDING'`, `deletion_requested_at = now()`; one audit row `USER_DELETED` per organization the user left (actor USER, target USER). Commit. From here every console request of this user is 401 (A.2's ACTIVE check). *(Accepted residual risk — cross-boundary email release race: because network calls are forbidden inside Transaction 1 (`AGENTS.md` rule 9) and sole-owner `409` checks forbid mutating or disabling Keycloak before Transaction 1, if a deleting user clicks a confirmation link changing their email in Keycloak to another address in the sub-second window between pre-check 0 `getUser` and Transaction 1 acquiring the locks, Keycloak releases the old address while Transaction 1 revokes open invitations for it; no data is disclosed and no access is granted, and the affected organization can immediately issue a fresh invitation once deletion completes — Section 13 `R-A8`, N.)*
2. Outside any transaction: if `keycloakReachable` is `true` and Keycloak did not already return `404`, call `KeycloakAdminClient.deleteUser(subject)`.
3. Success (`204`, or `404` = already gone) → transaction 2: lock the user row `FOR NO KEY UPDATE`, re-check `DELETION_PENDING`, and read the **persisted** `(deletion_email_confirmed, email_verified, email_normalized)` columns on the locked `users` row (never dropping confirmed ownership merely because a post-delete `getUser` returns `404`): only when `deletion_email_confirmed = TRUE` and `email_verified = TRUE` and `email_normalized` is non-null, acquire the same A.4 SHA-256 address advisory lock and repeat the cross-organization invitation lookup, ordered organization locks and revocation for any matching rows committed before phase 1 / pre-delete confirmation acquired the lock (when unverified or unconfirmed, skip the address lock and leave all other organizations' invitations untouched); then `UPDATE users SET status = 'DELETED', deleted_at = now(), email = NULL, email_normalized = NULL, email_verified = FALSE, email_claims_iat = NULL, email_claims_conflicted = FALSE, deletion_email_confirmed = FALSE, display_name = NULL WHERE id = ? AND status = 'DELETION_PENDING'`; respond 204. Once transaction 2 commits, new invitations to the address are allowed again (they create a fresh invitation without leaking deleted user data).
4. Failure (`keycloakReachable == false`, timeout, 5xx, connection error) → respond 202; `UserOffboardingJob` retries every 5 minutes for users in `DELETION_PENDING` (`SELECT id, subject, deletion_email_confirmed …` up to 50 rows without a lock, short read-only statement):
   - If `deletion_email_confirmed` is `FALSE` (Keycloak was unreachable during Phase 1): first call `getUser(subject)` **outside any transaction**. On transient failure, leave `deletion_email_confirmed = FALSE` and skip until the next tick. On `200 (liveEmail, liveEmailVerified)`, **persist ownership and revoke invitations BEFORE calling `deleteUser`** in a dedicated short pre-delete confirmation transaction: lock the user row `FOR NO KEY UPDATE WHERE id = ? AND status = 'DELETION_PENDING'`, return if already finalized or already `deletion_email_confirmed = TRUE`; otherwise update `(email, email_normalized, email_verified)` from `(liveEmail, liveEmailVerified)`, set `deletion_email_confirmed = TRUE`, and **if `email_verified = TRUE` and `email_normalized` is non-null**, acquire the A.4 SHA-256 advisory lock, lock matching organizations `FOR NO KEY UPDATE`, revoke all matching open/expired-unrevoked invitations across organizations (writing `INVITATION_REVOKED` audit rows), and **commit before any `deleteUser` call**. On `404` while `deletion_email_confirmed` was `FALSE` (an operator removed the Keycloak user externally before HookRelay ever confirmed live ownership), leave `deletion_email_confirmed = FALSE`, skip `deleteUser`, and run transaction 2 to finalize `DELETED` without touching other organizations' invitations.
   - Only once `deletion_email_confirmed = TRUE` is durably committed on `users`, call `deleteUser(subject)` outside any transaction (no-op if already `404` on an earlier race/crash after pre-delete commit), and finalize in transaction 2 above. Because `deletion_email_confirmed`, `email_verified`, `email_normalized` and the initial revocation all committed before `deleteUser`, a crash between `deleteUser` and transaction 2 (where the retry sees Keycloak `404`, or a second worker picks up the row after `404`) still reads `deletion_email_confirmed = TRUE` in transaction 2, sweeps any remaining invitations under the SHA-256 lock, and finalizes `DELETED` cleanly. Two instances may call Keycloak for the same user; the second call gets 404, which counts as success, and the guarded UPDATE changes the row once. After 7 days of failures the job logs at ERROR once per day per user and increments `hookrelay.console.offboarding_stuck` (alert in A.9).
The `subject` is the Keycloak user ID (`sub` of Keycloak access tokens). **VERIFY AT IMPLEMENTATION** on a real token in A.9 that `sub` equals the Keycloak user ID used by `GET`/`DELETE /admin/realms/{realm}/users/{id}` (Keycloak Admin REST API, https://www.keycloak.org/docs-api/latest/rest-api/).

**H.2 Keycloak admin client.** `RestClient` built from `RestClient.builder()` with `HttpComponentsClientHttpRequestFactory` (HttpClient 5 is already a dependency) — connect timeout 2 s, response timeout 5 s, no redirects, base URL from configuration (internal `http://keycloak:8080`). Token: `POST /realms/hookrelay/protocol/openid-connect/token` with `grant_type=client_credentials`, HTTP Basic client authentication; cached in memory until 30 s before `expires_in`; on 401 from the admin API, drop the cache and retry once. Lookup and delete: `GET /admin/realms/hookrelay/users/{subject}` (`getUser`, 200 → `KeycloakUser(email, emailVerified)`, 404 → `Optional.empty()`, transient/5xx → `KeycloakAdminUnavailableException`) and `DELETE /admin/realms/hookrelay/users/{subject}`. The secret and tokens are never logged; error logs carry status codes and exception class names only. Metrics: `hookrelay.console.keycloak_admin_requests{outcome}` (`success`, `not_found`, `failure`). The credential-bearing token and admin requests use the beta-only internal HTTP exception D-A18; public requests use TLS at Caddy.

**H.3 Deactivate organization** (one transaction): lock the organization (`deactivated_at IS NULL`, else 404); from B.6 on, the billing deactivation guard runs next in the same transaction and keeps the billing lock order (organization row `FOR NO KEY UPDATE` first, then `billing_accounts … FOR NO KEY UPDATE`, `docs/BILLING_PLAN.md` B.6 H.7); compare `confirmName` with the stored name (exact, after trimming) → 400 on mismatch; `UPDATE organizations SET deactivated_at = now(), deactivated_by_user_id = ?, updated_at = now() WHERE id = ?`; `UPDATE api_keys k SET revoked_at = now(), revoked_by_user_id = ? FROM projects p WHERE k.project_id = p.id AND p.organization_id = ? AND k.revoked_at IS NULL` (bounded: at most projects × active-key limit plus operator keys); revoke open invitations; audit `ORGANIZATION_DEACTIVATED` with counts. Endpoints, subscriptions, deliveries and the dispatcher are untouched: queued and retrying deliveries of accepted events proceed to their terminal states (G1; nothing accepted is dropped). Events and deliveries age out through the retention job (30 days, ADR-021 addendum). Memberships remain (audit and reactivation). Reactivation is operator-only (`docs/identity-operations.md`: under the organization `FOR NO KEY UPDATE` lock, check for at least one membership with role owner and an ACTIVE user; PROPOSED default (Q-A16): refuse reactivation if none exists, leave `deactivated_at` unchanged, and require the operator to assign an ACTIVE owner first using H.7 of A.3 with user-before-organization locking; alternative: assign an ACTIVE owner and clear `deactivated_at` in the same transaction under the same lock order. Only after the check succeeds clear `deactivated_at`; keys stay revoked; owners create new keys).

#### I. Security controls and abuse cases
Last owners cannot orphan an active organization; deletion requires an explicit confirmation header (protects against a forged or accidental call from the BFF); a deleted user's still-valid token is refused (401) from the first request after phase 1; the admin client holds only `manage-users`/`view-users`; Keycloak failure leaves the user unable to use HookRelay (fail closed) and retried; deactivation revokes machine access atomically (test: a key of the organization gets 401 immediately after the 200); deactivation needs the owner role and the exact name.

#### J. Tests
Unit: `KeycloakAdminClientTest` (against a `com.sun.net.httpserver` stub): `givenTokenCached_whenDeleteUser_thenOneTokenRequestForTwoDeletes`, `givenAdminApi401_whenDeleteUser_thenTokenRefreshedOnceAndRetried`, `givenAdminApi404_whenDeleteUser_thenTreatedAsDeleted`, `givenTimeout_whenDeleteUser_thenKeycloakAdminUnavailableException`, `givenUserPresent_whenGetUser_thenEmailAndVerifiedReturned`, `givenAdminApi404_whenGetUser_thenEmpty`, `givenTimeout_whenGetUser_thenKeycloakAdminUnavailableException`, `givenFailure_whenLogged_thenNoSecretOrTokenInLog`. HTTP (`auth/user/AccountDeletionHttpIntegrationTest`, stub Keycloak): *red first* `givenMemberOnly_whenDeleteMe_then204UserAnonymisedAndMembershipsRemoved`; `givenSoleOwnerOfActiveOrganization_whenDeleteMe_then409LastOwnerWithOrganizationIds`; `givenMissingConfirmationHeader_whenDeleteMe_then400`; `givenUnverifiedEmail_whenDeleteMe_then204`; *red first* `givenUnverifiedAccount_whenDeleted_thenOtherOrganizationsInvitationUntouchedAndAddressCanBeInvited` (an unverified user holding an address invited by another organization calls `DELETE /v1/console/me` → 204; the other organization's pending/expired-unrevoked invitation remains open, and inviting that address during or after deletion returns 201); *red first* `givenStaleVerifiedToken_whenDeleteMeRequested_thenOtherHoldersInvitationNotRevoked` (covers both cases: (1) a newer token updated `users` to a different/unverified email before a stale earlier verified token calls `DELETE /v1/console/me`, and (2) `users` still cached an earlier verified address that changed in Keycloak before any new token reached HookRelay so `getUser` sees the changed/unverified live state — in both cases the other organization's open invitation for the stale address remains untouched and new invitations to it succeed); `givenKeycloakDown_whenDeleteMe_then202AndUserCannotCallConsole`; `givenPendingDeletion_whenJobRunsAfterKeycloakRecovers_thenDeleted`; *red first* `givenKeycloakDownInPhaseOne_whenJobConfirmsVerifiedAddressAndCrashesBeforeTxTwoReturning404NextRun_thenInvitationsRevokedBeforeDeleteAndPostCrashRetrySweepsAndFinalizes` (Keycloak unreachable during Phase 1 leaves `deletion_email_confirmed = FALSE`; after recovery `UserOffboardingJob` confirms `getUser` = `200`, persists `deletion_email_confirmed = TRUE` and revokes open invitations *before* calling `deleteUser`, then crashes before Tx 2; next run and concurrent second worker both see Keycloak `404`, read persisted `deletion_email_confirmed = TRUE`, keep no open invitation visible, and finalize `DELETED` with `deletion_email_confirmed = FALSE`); `givenDeletedUser_whenAuditRead_thenActorShownWithoutEmail`; *red first* `givenOpenInvitationsAcrossOrganizations_whenInviteeDeleted_thenAllRevokedAndAddressAbsentFromInvitationLists` (verified email; include non-membership organizations and expired-unrevoked invitations, test pending and completed deletion); *red first* `givenConcurrentInviteCreationDuringDeletion_whenSerializedOnAddressLockAndFinalized_thenNoOpenInvitationRemainsAndPostFinalizationInviteSucceeds` (two connections/latches: while verified deletion holds the SHA-256 advisory lock or user is in `DELETION_PENDING`, invite creation for another organization waits on the lock and gets 409 `invitation-address-unavailable`; in the reverse order, an invitation committed just before Phase 1 locks the address is found and revoked in Phase 1 / Phase 2 / `UserOffboardingJob` retry, leaving no open invitation with that address; after finalization commits, a new `POST .../invitations` for the address returns 201 and creates a fresh invitation); `givenAcceptAlreadyAuthenticated_whenDeletionCommitsBeforeUserLock_then401AndNoMembership` (two transactions coordinated by latches; deletion locks user first, acceptance waits, after deletion commits acceptance re-reads status; reverse order also proves deletion removes the accepted membership; bounded waits). HTTP (`organization/api/OrganizationDeactivationHttpIntegrationTest`): *red first* `givenOwner_whenDeactivate_then200KeysRevokedAndMachineApi401`; `givenAdmin_whenDeactivate_then403`; `givenWrongConfirmName_whenDeactivate_then400AndNothingChanged`; `givenQueuedDeliveries_whenOrganizationDeactivated_thenDeliveriesStillDelivered` (dispatcher-enabled context base `AbstractDispatcherEnabledIntegrationTest`, TLS receiver); `givenDeactivatedOrganization_whenAnyConsoleRoute_then404`; `givenDeactivatedOrganization_whenLastOwnerDeletesAccount_then204`; *red first* `givenDeactivatedOrganizationWithoutOwner_whenOperatorReactivates_thenRefusedUntilActiveOwnerAssigned` (assert no mutation and keys remain revoked; assign ACTIVE owner and retry succeeds). Config: `ConnectionBudgetValidatorTest` and the scheduler-pool check extended (`givenConsoleEnabledAndPoolFive_whenStarted_thenStartupFails`).

#### K. Documentation, runbooks and ADR
`docs/identity-operations.md` (a deletion requested by a data subject who cannot sign in: after identity verification by the maintainer, the operator runs the documented SQL that performs phase 1 for that user, and `UserOffboardingJob` completes phases 2 and 3; reactivation of an organization); `docs/runbooks/keycloak-operations.md` (stuck offboarding). Append: The reactivation runbook must show the locked owner check and the default refusal/owner-assignment procedure of H.3; the operator deletion SQL must include membership removal and `email_verified`-gated email-matched invitation revocation.

> **ADR-032: Account deletion and organization deactivation**
>
> *Context.* Users must be able to leave and delete their account; owners must be able to stop all use of an organization at once. HookRelay must never drop accepted work (G1) and must keep audit history (G17). Account data spans HookRelay and Keycloak, and a network call must not run inside a database transaction.
>
> *Decision.* Account deletion is refused while the user is the only owner of an active organization (409 naming the organizations). Otherwise, after reading live address state from the Keycloak admin API outside any transaction, the user's memberships are removed in one transaction, audit rows are written and the user becomes `DELETION_PENDING` (refused by the console from the next request); the Keycloak user is then deleted through the admin API with a least-privilege service account; a final transaction anonymises the row (`DELETED`, email, claims timestamp, confirmation/conflict flags and name cleared). Keycloak failures are retried by a scheduled job that persists live Keycloak email confirmation and revokes cross-organization invitations in a transaction **before** calling `deleteUser`, so any later `404` retry or crash retains confirmed ownership until finalization completes; a `404` with `deletion_email_confirmed = false` leaves other organizations' invitations untouched. Organization deactivation is owner-only, needs the exact name, and in one transaction marks the organization deactivated, revokes every API key and open invitation of its projects and writes an audit row; deliveries of accepted events continue to their terminal states and data ages out through the retention job. There is no hard deletion and no self-service reactivation in Phase A. While an account confirmed as verified in Keycloak (`deletion_email_confirmed = true`) is in `DELETION_PENDING`, offboarding and invite creation serialize on a SHA-256 normalized-address advisory lock; offboarding revokes open invitations matching the address across organizations **only when live Keycloak state confirms `email_verified` is true** under the user-row lock (unverified or unconfirmed deletion touches only the user's own data, preventing stale tokens from revoking another holder's invitations), hides revoked invitations from all invitation reads, and checks ACTIVE under the user lock at acceptance (accepting as a bounded residual risk the sub-millisecond window between pre-check `getUser` and Phase 1 locking if the user completes a Keycloak email change in that exact interval). Once finalization commits (`DELETED`), new invitations to the address are allowed again (there is no permanent address suppression). Reactivation requires an ACTIVE owner under the organization lock (Q-A16).
>
> *Consequences.* Deleted users remain as anonymous rows so audit references stay valid, with no permanent email suppression blocking future legitimate invitations to an address once deletion completes. A deactivated organization's data stays readable to the operator until retention removes it; data-subject requests for faster erasure are handled by the operator (Q-A08). One more scheduler loop (pool size 6) and its reserved connection.

#### L. Verification commands and PR evidence
`./gradlew --no-daemon test --tests 'com.hookrelay.auth.*' --tests 'com.hookrelay.organization.*' --tests 'com.hookrelay.config.*'`; `clean check bootJar`; e2e with the dispatcher (`e2eTest`). Evidence: red runs; the Keycloak-down sequence log (202 then 204 after recovery).

#### M. Acceptance criteria
1. All J tests pass; red-first tests failed on the parent commit.
2. No Keycloak call happens while a database transaction is open (asserted with `TransactionSynchronizationManager.isActualTransactionActive()` in a test spy).
3. After deactivation every API key of the organization returns 401 on the next request, and queued deliveries still reach a terminal state.
4. A deleted user's email no longer appears in any API response (audit, members, invitation lists across organizations).
5. Scheduler pool and connection budget checks updated and tested; ADR-032 appended; `clean check bootJar` green.
6. The deletion/acceptance race cannot leave a membership for a deleted user; ownerless reactivation is refused until an ACTIVE owner is assigned (J).
7. Concurrent invite creation during verified-account deletion cannot leave an open invitation after finalization; stale verified tokens (whether superseded by `email_claims_iat` or live Keycloak state) and unverified-account deletion leave other organizations' invitations untouched; `UserOffboardingJob` persists `deletion_email_confirmed` and completes cross-org revocation before `deleteUser` so a crash followed by Keycloak `404` finalizes cleanly; and after finalization the address can be invited again (J).

#### N. Risk, rollback and scope
Risk MEDIUM. Rollback: revert; data changes made (anonymisation, revocations) are intended and not rolled back. Not here: hard deletion and export of organization data (Q-A08), billing checks on deactivation (B.6). Accepted residual risk: if a deleting user completes an email change inside Keycloak in the sub-millisecond window between pre-check `getUser` and Phase 1 acquiring its database locks, Transaction 1 revokes open invitations for the just-released address without disclosing data or granting access (`R-A8`, H.1).
Alternatives rejected: deleting the Keycloak user synchronously inside the database transaction (network call in a transaction, AGENTS.md rule 9); deleting the user asynchronously only (the user would keep console access until the job runs; phase 1 ends access at once instead); letting Keycloak's account console delete accounts (HookRelay data would be orphaned).
Completion gate: **PASS** when criteria 1 to 5 hold; **FAIL** if any existing test was weakened or removed, or a Keycloak call happens inside a transaction.

#### O. Implementation record (2026-12-06)
Facts verified while implementing A.7 against the resolved Spring Boot 4.1.2 (Spring Framework
7.0.10, Apache HttpClient 5.6.5) classes and PostgreSQL 18.7, and where the implementation differs
from D to K above. The code, ADR-032's implementation notes and `docs/openapi.yaml` are
authoritative for the details.
- Configuration: D's `auth/keycloak/KeycloakAdminProperties` is the nested record
  `console.ConsoleProperties.KeycloakAdmin` (with `Offboarding` for the retry interval), because
  `hookrelay.console` binds with unknown fields refused and the leaf package `console` holds the
  console's configuration; the keys are those of Section 8. CFG-AUTH-KEYCLOAK-ADMIN is CFG-16 and
  also requires an `https://` base URL or `http://` to a dotless internal host, like CFG-14's JWKS
  URI (since the PR #48 review, comment 21: an internal service name, never `localhost` or an IP
  literal). Without the secret (local and most tests) the client logs one WARN and fails closed.
- Transport: `HttpComponentsClientHttpRequestFactory` of Spring Framework 7 has no connect-timeout
  setter (verified with `javap`); the 2 s connect timeout is the pooling connection manager's
  `ConnectionConfig`, the 5 s response timeout the request config's and the factory's read timeout.
  The client refuses every call while `TransactionSynchronizationManager.isActualTransactionActive()`
  holds, which makes M.2 an invariant of the code; the tests' spy asserts it as well.
- Port: `OrganizationOffboardingPort.lockAndRemoveMemberships(UUID userId, String confirmedAddress)`
  takes the confirmed verified address explicitly (null otherwise) instead of reading it itself,
  so the decision of H.1 step 1 stays in `UserOffboardingService` under the user lock; a second
  method `revokeOpenInvitations(userId, confirmedAddress)` serves the job's pre-delete confirmation
  and transaction 2's sweep. A separate `auth/user/UserOffboardingRepository` holds the deletion's
  `users` statements (lock, live-address sync, `DELETION_PENDING`, confirmation, finalization, the
  job's keyset read).
- Audit: `USER_DELETED` carries `{"role": ...}` (the role left); each invitation revoked by a
  deletion is a SYSTEM `INVITATION_REVOKED` with `{"reason": "account-deleted", "role": ...}`;
  `ORGANIZATION_DEACTIVATED` carries `revokedApiKeys` and `revokedInvitations` as decimal strings
  (the audit service's new count form). The operator procedure writes `USER_DELETED` with actor
  OPERATOR.
- Masking (criterion 4): a user's email is masked in member lists, invitation creators, audit
  actors and API-key creators and revokers as soon as the user is not `ACTIVE`, not only after
  finalization, because a `DELETION_PENDING` row keeps the address until transaction 2.
- Job: the in-memory cursor continues after the previous run's last row and wraps to the oldest
  at the end, and a Keycloak outage ends the run (continuing after that user next time), so a
  permanently failing deletion never starves the others; the stuck report is at most once per day
  per user. Its first run is one interval after start-up (`initialDelayString`), which keeps
  scheduled runs out of the test classes (`retry-interval: 1h` in the test profile).
- Scheduler and budget: the loop list lives in `config.SchedulerLoops`, used by the retention
  job's bean and the offboarding job's bean; `ConnectionBudgetValidator` is unchanged (it reserves
  `spring.task.scheduling.pool.size`, now 6); the test profile's Hikari maximum is 20 and the two
  minimum-pool tests use 10.
- OpenAPI: `POST .../deactivate` documents `415` (a body route) and `403` with `EmailNotVerified`
  in `x-problem-alternatives`; the 409 of `DELETE /v1/console/me` is the new component
  `AccountDeletionLastOwner` (schema `AccountDeletionLastOwnerProblem` with the required
  `organizationIds`), and `OpenApiContractTest`'s example rule now allows the extension members a
  problem schema requires. Billing's 409 (B.6) and the rate limits' 429 (A.8) are not added here.
- Deployment: `deploy/compose.prod.yml` sets `HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL:
  http://keycloak:8080` and mounts the admin secret into the backend only
  (`scripts/verify-compose-prod.py` requires both); the local `docker-compose.yml` leaves the admin
  client unconfigured, because no secret is committed.
- Data-subject requests: `docs/identity-operations.md` gains "Deleting the account of a data
  subject who cannot sign in" (phase 1 by SQL with membership removal and an invitation revocation
  gated on an address both HookRelay and Keycloak hold verified; the job completes it), run as
  written by `AccountDeletionHttpIntegrationTest` through the new `testsupport.sql.PsqlProcedure`;
  the reactivation and owner-assignment SQL of A.3 is run the same way by
  `OrganizationDeactivationHttpIntegrationTest`, so `docs/identity-operations.md` is now a Gradle
  test input (and not documentation-only for `scripts/classify-changes.py`).
- Index: `users` has no index for the job's `DELETION_PENDING` read or A.4's
  `deletionPendingFor`; both scan a table of one row per dashboard user. Not added: no plan at the
  expected size shows the need; the follow-up is a partial index on
  `(deletion_requested_at, id) WHERE status = 'DELETION_PENDING'`.
- Q-A16: the code and the procedure implement its default (refuse an ownerless reactivation until
  an ACTIVE owner is assigned), **APPROVED 2026-12-05** with every other PROPOSED Phase A default.
- Tests beyond J: `UserOffboardingServiceTest`, `UserOffboardingJobTest`,
  `OrganizationOffboardingAdapterTest`, `OrganizationDeactivationServiceTest`, `SchedulerLoopsTest`
  (unit), the unverified-email 403 and the 415 of the deactivation, the operator procedure for a
  confirmed and an unconfirmed address, and the matrix's 8 offboarding cases. The console operation
  count of the every-route tests is 40.
- Diagrams: `docs/diagrams/07-identity-and-console.md` 7.16 (account deletion), 7.17
  (deactivation) and 7.18 (user lifecycle).

- Review fix (2026-12-07, PR #48 review, comment 16): the machine API's key lookup reads only
  `revoked_at`, never `organizations.deactivated_at` (H.3), so two paths could bring a deactivated
  organization's key back. `LocalDevDataInitializer` no longer re-activates the development key
  while its organization (or the organization of the key with the same prefix) is deactivated, and
  logs that the key stays revoked; the break-glass insert of `docs/runbooks/api-key-compromise.md`
  is an `INSERT ... SELECT` that inserts nothing for a deactivated organization, after a documented
  check. Tests: `LocalDevDataInitializerIntegrationTest.givenDevelopmentOrganizationDeactivated_whenLocalSeedRunsAgain_thenKeyStaysRevoked`
  and `ApiKeyCompromiseRunbookIntegrationTest` (the runbook's statement as written, active and
  deactivated organization), both red before the fix. The key lookup itself is unchanged (no
  extra read per machine request).
- Review fix (2026-12-07, PR #48 review, comment 28): during a full Keycloak outage each run of
  `UserOffboardingJob` attempted one deletion, and a deletion was reported stuck only when
  attempted, so with a few hundred pending deletions `HookRelayConsoleOffboardingStuck` could
  resolve and fire again. When an outage ends a run, the batch's remaining stuck deletions are now
  reported too (still at most once a day each), so every stuck deletion within a batch of the
  cursor keeps the alert's 25-hour window filled. `UserOffboardingJobTest` covers it.
---

### Step A.8 — Console rate limits and per-action quotas

**Effort:** S · **Risk:** MEDIUM · **Independent review:** not required · **ADR:** ADR-030 amendment, ADR-029 amendment

#### A. Objective
Bound each user's console request rate and the rate of expensive or abusable actions, counted in PostgreSQL across instances, answered with 429 and `Retry-After`.

#### B. Preconditions
A.4, A.5, A.6 and A.7 merged (the limited actions exist).

#### C. Existing implementation (verify on the branch before writing)
`auth/ProjectRateLimiter` (one-row fixed window, `clock_timestamp()` read once per statement) and `project_request_limits` (V7); the replay quota `project_replay_limits` (V14) and its limiter; ADR-020's quota semantics.

#### D. Files
Create: `auth/console/ConsoleRateLimiter` (request window), `auth/console/ConsoleActionLimiter` (`void acquire(ConsoleAction action, UUID subjectId)` throws `ConsoleRateLimitedException(retryAfterSeconds)`; in `auth.console` so that `auth.apikey`, `auth.user`, `organization`, `endpoint` and Phase B's `billing` can all call it without depending on `organization`, Section 5.11), `console/ConsoleAction` (enum with the action name used in the table), `auth/console/ConsoleRateLimitProperties`; migration `V<next>__console_rate_limits.sql`.
Change: `ConsoleUserInterceptor` (request limit after user resolution and before any context is set, A.2 H.1), `organization/application/ConsoleAuditMutationListeners.beforeMutation` (the `endpoint-secret-rotate` charge for console rotations, A.6 D), the services of A.3 to A.7 (action limit as the first statement of each limited operation's transaction, before the user and organization locks: the counter commits or rolls back with the operation, so a failed attempt is not charged — except the charge-on-attempt actions `invitation-accept`, below, and Phase B's `checkout-start`; combined order in Section 5.6), `InvitationService.accept` (A.4: the `invitation-accept` charge runs in its **own short transaction, committed before** the accept transaction starts, sequentially rather than nested; a nested `REQUIRES_NEW` would hold the accept transaction's connection and user-row lock while taking a second pool connection, which doubles connection use per request and can exhaust the Hikari pool that `ConnectionBudgetValidator` sizes; the sequential charge keeps "failed guesses count" with one connection at a time), the exception handler (429 typed, `Retry-After`, `Cache-Control: no-store`), `docs/openapi.yaml` (`ConsoleRateLimited` component on every console operation), `OpenApiContractTest` and `testsupport/OpenApiContract` (the console-scheme every-operation 429 proof, A.2 F), `ConsoleContextLeakHttpIntegrationTest` (enable `givenRateLimitedConsoleRequest_whenNextRequestOnSameThread_thenConsoleContextEmpty`), `application.yml`.

#### E. Database
```sql
-- Console rate limits (step A.8). Fixed windows, one row per user or per (action, subject); the
-- subjects are authenticated IDs, never attacker-chosen strings (V7 pattern).
-- Locks taken: new tables only. Rollback: additive.
SET LOCAL lock_timeout = '5s';

CREATE TABLE console_request_limits (
    user_id UUID PRIMARY KEY REFERENCES users(id),
    window_end TIMESTAMPTZ NOT NULL,
    requests INTEGER NOT NULL CHECK (requests > 0)
);
CREATE TABLE console_action_limits (
    action VARCHAR(32) NOT NULL CHECK (action ~ '^[a-z][a-z-]{2,31}$'),
    subject_id UUID NOT NULL,
    window_end TIMESTAMPTZ NOT NULL,
    count INTEGER NOT NULL CHECK (count > 0),
    PRIMARY KEY (action, subject_id)
);
```
Statement (both tables, shape of `ProjectRateLimiter.acquire`): `WITH clock AS MATERIALIZED (SELECT clock_timestamp() AS now) INSERT … ON CONFLICT … DO UPDATE SET count = CASE WHEN window_end <= now THEN 1 ELSE count + 1 END, window_end = CASE … END WHERE window_end <= now OR count < ? RETURNING count`; no row → read `Retry-After` from `window_end`. Retention: rows whose `window_end` is older than 1 day are deleted by a new retention rule.

#### F. API
Every console operation documents `429` (`ConsoleRateLimited`: `type urn:hookrelay:problem:console-rate-limited`, headers `Retry-After`, `Cache-Control: no-store`).

#### G. Configuration and deployment
Request limit `hookrelay.console.rate-limit.requests` 600 per `window-seconds` 60 (PROPOSED; **APPROVED 2026-12-05**, Q-A10). Action quotas (PROPOSED; **APPROVED 2026-12-05**, Q-A10; `hookrelay.console.rate-limit.actions.<action>.{limit,window}`):

| Action | Subject | Limit | Window |
|---|---|---|---|
| `organization-create` | user | 5 | 24 h |
| `invitation-create` | organization | 30 | 1 h |
| `invitation-accept` | user | 20 | 1 h |
| `api-key-create` | project | 30 | 1 h |
| `endpoint-secret-rotate` | project | 30 | 1 h |
| `account-delete` | user | 3 | 24 h |
| `organization-deactivate` | organization | 3 | 24 h |
| `checkout-start` | organization | 10 | 1 h |
| `spend-cap-change` | organization | as `docs/BILLING_PLAN.md` B.3 states (PROPOSED there) | — |
| `trial-start` | organization | as B.6 states | — |
| `subscription-cancel` | organization | as B.6 states | — |
| `plan-change` | organization | as B.6 states | — |

The Phase B actions are charged by the billing steps: `checkout-start` by B.5 when a checkout is created (`POST …/billing/checkouts`), `spend-cap-change` by B.3 (`PUT …/billing/spend-cap`, including its explicit reset form `{"source": "DEFAULT"}`), `trial-start`, `subscription-cancel` and `plan-change` by B.6; `checkout-start` is charge-on-attempt, the other four charge-on-success (charging rule below). A.8 defines the `checkout-start` action, its default and its configuration key now (so B.5 only calls `ConsoleActionLimiter.acquire(CHECKOUT_START, organizationId)`); the other four are added to `ConsoleAction` with their defaults by the billing step that charges them, in the same PR, so the start-up check ("unknown action key fails") stays exact. Every one of them answers `429 urn:hookrelay:problem:console-rate-limited` with `Retry-After`.

**Charging rule.** Three actions are **charge-on-attempt**: `invitation-accept` (failed token guesses must count), `account-delete` (a successful deletion ends the user's console access, so only refused attempts, a sole owner's 409, can repeat, and each costs a Keycloak Admin round trip before transaction 1 and that transaction's locks; it is charged before the Keycloak lookup; PR #48 review, comment 5) and `checkout-start` (each attempt creates a Razorpay subscription and costs an outbound call, `docs/BILLING_PLAN.md` B.5). They are charged in their own statement, committed **before** the operation's transaction begins (and, for `account-delete`, before the Keycloak lookup), so a failed attempt still counts and no request holds two pool connections. Every other action is **charge-on-success**: it is charged as the first statement inside the operation's transaction and rolls back with it. This covers `organization-create`, `invitation-create`, `api-key-create`, `endpoint-secret-rotate`, `organization-deactivate` and the Phase B actions `spend-cap-change`, `trial-start`, `subscription-cancel` and `plan-change` (a failed spend-cap, trial, cancellation or plan change does not count); only `invitation-accept`, `account-delete` and `checkout-start` are charged before the transaction. `organization-deactivate` stays charge-on-success by decision: a refused attempt makes no outbound call (the organization lock and a name comparison, bounded by the request window), a success ends the organization's console access, so the quota only bounds deactivations repeated after an operator's reactivation, and charging refusals would lock an owner out for a day after three mistyped confirmation names. In both cases the limiter row comes before the user and organization rows (Section 5.6, "Combined order"). An unknown action key or a non-positive value fails start-up.

#### H. Behaviour
Request limit is checked once per console request after authentication (before the permission check, and before `ConsoleContext` is set, so a 429 leaves no context behind), so unauthenticated floods are handled by the edge (ruling X-19) and Keycloak, not by these tables. A database failure in the limiter returns 503 (existing `DatabaseUnavailability` handling), never "allow". The machine API's limits are unchanged.

#### I. Security controls and abuse cases
Token-guessing on invitation acceptance (charged even when it fails), organization spam, key churn, rotation storms (each rotation re-encrypts a secret), repeated deletion attempts; limits are per authenticated subject so one user cannot exhaust another's quota.

#### J. Tests
`auth/console/ConsoleRateLimitHttpIntegrationTest`: *red first* `givenRequestLimitThree_whenFourthRequestInWindow_then429ConsoleRateLimitedWithRetryAfter`; `givenTwoUsers_whenOneExhaustsLimit_thenOtherUnaffected`; `givenWindowElapsed_whenRequested_thenAllowedAgain` (`MutableClock` is not usable for a database clock; use a 1-second window and `Poll`); `givenInvalidInvitationTokens_whenAcceptedTwentyOneTimes_thenLastIs429`; `givenInvitationAccept_whenCharged_thenChargeCommittedBeforeAcceptTransactionAndAtMostOneConnectionHeld` (a test spy records `TransactionSynchronizationManager.isActualTransactionActive()` and the Hikari active-connection count at the charge); `givenCheckoutStartAction_whenBound_thenDefaultTenPerHour`; `givenConsoleRotationsAtQuota_whenRotated_then429`; `givenMachineRotations_whenRotated_thenNotCharged`; `givenFailedConsoleRotation_whenRetried_thenFailedAttemptNotCharged`; `givenFailedApiKeyCreation_whenRetried_thenFailedAttemptNotCharged`; `givenConcurrentRequestsAtLimit_whenSent_thenExactlyLimitAdmitted` (`Races`, 32 threads); `givenEveryConsoleOperation_whenQuotaExhausted_then429Documented` (contract proof). Properties: `ConsoleRateLimitPropertiesTest` — `givenUnknownAction_whenBound_thenStartupFails`.

#### K. Documentation, runbooks and ADR
ADR-030 amendment paragraph: limits and their subjects, including `checkout-start` for Phase B. ADR-029 amendment paragraph (dated): "Step A.8: every console operation documents 429 `urn:hookrelay:problem:console-rate-limited`; the console-scheme every-operation 429 proof covers it; console requests are never charged by the project request allowance." `docs/configuration.md` rows. `docs/runbooks/auth-failure-spike.md` — console outcome `rate_limited` and what to check.

#### L. Verification commands and PR evidence
`./gradlew --no-daemon test --tests 'com.hookrelay.auth.console.*' --tests 'com.hookrelay.organization.*'`; `clean check bootJar`. Evidence: red run; concurrency output.

#### M. Acceptance criteria
1. All J tests pass; red-first failed on the parent commit.
2. Exactly `limit` requests are admitted under concurrency.
3. Every console operation documents 429 with a proof (console-scheme every-operation proof; no API-key every-operation proof covers a console operation).
4. `clean check bootJar` green.
5. The `invitation-accept` charge is committed before the accept transaction begins; no request holds two pool connections.
6. A rate-limited console request leaves no `ConsoleContext` on its thread (leak test enabled).

#### N. Risk, rollback and scope
Risk MEDIUM (a too-low limit locks users out): values are PROPOSED and configuration-only. Rollback: raise the limits by configuration; revert for code. Not here: per-IP limits (edge, X-19), Keycloak login throttling (A.1 brute-force settings).
Completion gate: **PASS** when criteria 1 to 6 hold; **FAIL** if any existing test was weakened or removed.

---

#### O. Implementation record (2026-12-06)
Facts verified while implementing A.8 against the resolved Spring Boot 4.1.2 (Spring Framework
7.0.10, HikariCP of the Boot BOM) classes and PostgreSQL 18.7, and where the implementation differs
from D to K above. The code, ADR-030's A.8 implementation notes and `docs/openapi.yaml` are
authoritative for the details.
- Migration: `V35__console_rate_limits.sql` (the next free version after A.5's V34), exactly E's
  DDL. Retention rule R10 (`EXPIRED_CONSOLE_LIMITS`, R1 to R9 exist) deletes rows of both tables
  whose window ended more than one day ago (`RetentionStore.EXPIRED_CONSOLE_LIMIT_AGE`, fixed).
- Configuration: D's `auth/console/ConsoleRateLimitProperties` is `console.ConsoleRateLimitProperties`,
  bound as `ConsoleProperties.rateLimit()`: `hookrelay.console` refuses unknown keys, so a second
  `@ConfigurationProperties` binding of `hookrelay.console.rate-limit` would fail start-up (the
  reason A.7 nested its settings), and the leaf package keeps it next to `ConsoleAction`. Beyond
  "positive", an action's `limit` is at most 1,000,000 and its `window` whole seconds up to 31
  days. The request window keeps Section 8's ranges and environment variables; the action keys
  have none (a map key's dash cannot be written in an environment variable name).
- Charging rule enforced in code: `ConsoleActionLimiter.acquire` refuses (`IllegalStateException`)
  a charge-on-attempt action inside a transaction and a charge-on-success action outside one.
  `InvitationService.accept` is no longer `@Transactional`: it charges, then runs H.3 through a
  `TransactionTemplate`, so the charge is committed before the accept transaction begins and the
  request holds one connection at a time (measured in the J test: no transaction and 0 active
  Hikari connections at the charge, 1 inside the accept transaction, which already sees the
  committed charge from another connection). `account-delete` is charged as the first statement of
  A.7's transaction 1, after the Keycloak lookup that runs before any transaction. *Superseded by
  the review fix below.*
- Review fix (2026-12-07, PR #48 review, comment 5): charged on success, `account-delete` could
  never refuse (a success makes every later request 401, a 409 rolled the charge back), while the
  Keycloak lookup it should guard ran first. It is now charge-on-attempt
  (`ConsoleAction.ACCOUNT_DELETE`), charged by `UserOffboardingService.requestDeletion` in its own
  statement before the Keycloak lookup and before transaction 1, so a sole owner's fourth attempt
  within 24 h is 429 without a Keycloak call or a lock. `organization-deactivate` stays
  charge-on-success (G's charging rule gives the reason). Tests:
  `AccountDeletionHttpIntegrationTest.givenSoleOwnerRepeatingDeleteMe_whenQuotaUsed_then429BeforeTheKeycloakLookup`
  (red before the fix), the sole-owner 409 now counting its charge, `UserOffboardingServiceTest`
  (charge first, outside a transaction; a used quota asks Keycloak nothing), and the charging-rule
  cases of `ConsoleActionLimiterTest` and `ConsoleRateLimitPropertiesTest`.
- Request window placement: after the user is resolved (an inactive user stays 401) and before
  the verified-email rule, so an unverified user's requests count too; `hookrelay.console.requests`
  gains the outcome `rate_limited` (also counted for an action quota's 429).
- Review fix (2026-12-07, PR #48 review, comment 10): an equal-`iat` claim conflict asked the
  identity provider for live claims (Admin API or `userinfo`, seconds each) during the user's
  resolution, before the window was charged, so the window did not bound those lookups. The
  window is now charged inside `UserProvisioningService.resolve` (the interceptor passes
  `rateLimiter::acquire`), exactly once per request: before the live lookup when there is one,
  with the stored row's ID, and otherwise once the user is known, as before. An inactive user is
  still refused before any charge and an unverified user is still charged before the email rule,
  so the contract of unauthenticated and unverified requests is unchanged; a used window now
  answers 429 without a lookup. A per-subject cache was not needed: the window (600 per minute by
  default) is the bound. Tests:
  `ConsoleRateLimitHttpIntegrationTest.givenEqualIatClaimConflict_whenWindowUsed_then429BeforeTheLiveClaimLookup`
  (red before the fix) and `UserProvisioningServiceTest`.
- Tests: J's list is split over two Spring contexts, because the request-window cases need a
  request limit of three and the action cases twenty or more requests of one user:
  `auth/console/ConsoleRateLimitHttpIntegrationTest` (limit 3 per 3,600 s: the red-first case, two
  users, the elapsed window, 32 racing requests admitting exactly 3, the every-operation 429 proof,
  a limiter database failure answering 503, `checkout-start`'s default) and
  `auth/console/ConsoleActionQuotaHttpIntegrationTest` (defaults: 21 invalid acceptances, the
  connection and commit proof, console and machine rotations, the failed rotation and key creation,
  and every limited action at its quota answering 429 with nothing changed). The elapsed-window case
  sets the user's stored window to end one second ahead and polls (`Poll`), instead of configuring a
  one-second window for the class, which the other request-window cases could outlive.
  `ConsoleRateLimitPropertiesTest` is in `console`, next to the record it binds.
- Row-count snapshots: `testsupport.console.ConsoleFixtures.rowCounts()` leaves out
  `console_request_limits`, because every console request, admitted or refused, is charged to its
  user's window, so a refused request's first call adds that row by design; the request-window
  tests assert on the table directly.
- OpenAPI: every console operation references `ConsoleRateLimited` for 429 (40 operations); the
  replay mirror's replay-quota 429 is its `x-problem-alternatives` entry `RateLimited` (22
  alternatives now). The seven action-limited operations describe their quota on the 429.
- Interplay with A.3's limit: `organization-create` (5 per 24 h) equals the owned-organization
  limit (5), so a user who created five organizations within a day is refused with 429 before the
  409 `organization-limit-reached`; both values are approved, and the 409 remains for organizations
  created over a longer period. Project creation has no action quota: G's table has none.
- Rebase: the branch was rebased onto `main` `934fdf0` (PRs #46 and #47) at the maintainer's
  request before this step; PR #47's new `DeliveryReplayServiceTest` passes an explicit
  `ApiKeyActor` (step A.5's actor API), and `scripts/verify-compose-prod.py` merges v0.1.1's
  `postgres-readiness` rule and two live assertions with the Keycloak and console rules.

### Step A.9 — Identity verification suite with a real Keycloak, alerts, documentation and the Phase A gate

**Effort:** M · **Risk:** MEDIUM · **Independent review:** required for the gate decision (the reviewer reads the evidence document, not the transcripts) · **ADR:** none

#### A. Objective
Prove the Phase A chain end to end with a real Keycloak (real tokens through Authorization Code with PKCE), add the identity alerts, write the evidence document and the scenarios R9.1 and R9.2 must add, and decide the Phase A gate.

#### B. Preconditions
A.1 to A.8 merged. F.2 and F.3 merged are recommended (the Playwright journey of F.3 is the browser-level proof of the same chain); without them, criteria 7 and 8 are CONDITIONAL.

#### C. Existing implementation (verify on the branch before writing)
`testsupport/keycloak/KeycloakTestContainer` (A.1), `TestOidcProvider` (A.2), the matrix and cross-tenant tests (A.3 to A.7), `deploy/alerts/hookrelay.rules.yml` and its promtool tests (R6.3), `scripts/verify-observability.py`.

#### D. Files
Create:
- `backend/src/test/java/com/hookrelay/identity/ConsoleKeycloakE2ETest.java` (`@Tag(Tags.E2E)`): starts `KeycloakTestContainer` with the local realm, creates a test user through the admin API (random password generated per run, never committed), drives the Authorization Code + PKCE flow with the JDK `HttpClient` and a cookie manager (GET authorization URL → parse the login form `action` → POST credentials → capture the redirect to the registered callback without following it → exchange the code with the verifier at the token endpoint reached through `http://127.0.0.1:18180`, the backchannel host string), then calls the backend (console enabled, issuer `http://localhost:18180/realms/hookrelay` as the browser saw it, JWKS `http://127.0.0.1:18180/realms/hookrelay/protocol/openid-connect/certs`; wiring of A.1 J).
- `docs/verification/phase-a-identity.md` — evidence (test names, run IDs, commands, results), the threat checklist with the test that covers each item, measured Keycloak memory (A.1), and the "Scenarios for R9.1 and R9.2" section (H).
- Alert rules in `deploy/alerts/hookrelay.rules.yml`: `HookRelayConsoleJwksFetchFailing` (`increase(hookrelay_console_jwks_fetch_failures_total[10m]) > 0` for 10m, warning, runbook `keycloak-outage.md`), `HookRelayConsoleOffboardingStuck` (`hookrelay_console_offboarding_stuck > 0`, warning, runbook `keycloak-operations.md`), `HookRelayConsoleAuthFailureSpike` (ratio of `hookrelay_console_requests_total{outcome="unauthenticated"}` to all console requests > 0.5 for 15m with at least 50 requests, warning, runbook `auth-failure-spike.md`); promtool unit tests in `deploy/alerts/tests/hookrelay.rules.test.yml`. Metric names follow ADR-022's catalogue rules (verify the exported names with `scripts/verify-observability.py`).
Change: `docs/observability.md` (console metrics and alerts), `docs/runbooks/README.md` (alert mapping), `README.md` ("Status by capability" row for dashboard identity, citing the CI run, with the hand-off sentence "Phase 9 must also run S-A1 to S-A5 and G-A1 to G-A4, see `docs/verification/phase-a-identity.md`"), `docs/testing.md` (a dated line with the same sentence, where R9.1/R9.2 implementers read the test procedures), `docs/architecture.md` cross-links (ADR-028 to ADR-032 consistency check).

#### E. Database
None.

#### F. API
None.

#### G. Configuration and deployment
None beyond alert rules.

#### H. Behaviour (what is proven, and the scenarios handed to Phase 9)
E2E tests prove: real token accepted (`iss` is the public URL even though the code was exchanged at the internal URL — verifies `KC_HOSTNAME_BACKCHANNEL_DYNAMIC`; `aud` contains `hookrelay-api` from the audience mapper; `typ` is `Bearer`; `sub` is the Keycloak user ID); PKCE is enforced (exchange without or with a wrong verifier fails); refresh-token rotation (second use of a refresh token fails, `revokeRefreshToken`); Keycloak user deletion through A.7 makes the next console call 401 and the next login impossible; a Keycloak restart with the same database keeps tokens verifiable; a realm key rotation (add a new active RS256 key through the admin API) keeps old tokens valid until expiry and new tokens validate after one JWKS refresh.
Scenarios R9.1 must add (failure injection, recorded in the evidence document): (S-A1) Keycloak stopped: machine API ingestion and delivery unaffected; console requests with unexpired tokens keep validating against the cached keys (outage tolerance, A.2 H.2), token refresh and new logins fail, so console use ends within one access-token lifetime (5 minutes); a token with an unknown `kid` gets 401; recovery without restart of the backend. (S-A2) Keycloak database connection lost: Keycloak readiness fails; same expectations as S-A1. (S-A3) JWKS endpoint slow (5 s): console requests fail within the JWKS timeout, no thread pile-up (Tomcat threads bounded). (S-A4) Membership removed while a session is active: next console request 404/403. (S-A5) Organization deactivated during ingestion: in-flight 202s are delivered; new requests 401.
Scenarios R9.2 must add (game day on the staging VM): (G-A1) restore the PostgreSQL cluster from the R8.5 backup and verify sign-in with an existing account and that the realm, users and memberships match; (G-A2) bootstrap a Keycloak admin through the tunnel from the runbook alone; (G-A3) rotate the dashboard client secret with the documented overlap and verify no user is signed out; (G-A4) memory headroom of the VM under the R5.4 load profile with Keycloak and the frontend running (record `free -m` and `docker stats`).

#### I. Security controls and abuse cases
The evidence document's threat checklist maps each item to a test: credential stuffing (Keycloak brute-force, A.1), token forgery and confusion (A.2), cross-tenant read/update/delete/replay (A.3, A.5, A.6), role escalation (A.3 matrix, A.4 invitations), CSRF and session fixation (F.2 tests, referenced), invitation token theft (A.4 fragment transport and email binding), secret leakage in logs (log-capture tests in A.2, A.4, A.5, A.7), admin surface exposure (A.1 live smoke), Keycloak outage impact (S-A1).

#### J. Tests
`ConsoleKeycloakE2ETest`: `givenRealKeycloakLogin_whenGetMe_then200AndUserProvisioned`, `givenCodeExchangedWithoutVerifier_whenExchanged_thenRejected`, `givenCodeExchangedWithWrongVerifier_whenExchanged_thenRejected`, `givenRefreshTokenUsedTwice_whenRefreshed_thenSecondUseRejected`, `givenTokenExchangedAtInternalUrl_whenInspected_thenIssuerIsPublicUrl`, `givenRealAccessToken_whenInspected_thenSubEqualsAdminApiUserIdAndTypIsBearer`, `givenRpInitiatedLogout_whenPostLogoutRedirectIsSignedOut_thenKeycloakRedirectsWithoutError`, `givenUserDeletedThroughConsole_whenOldTokenUsed_then401`, `givenRealmKeyRotated_whenOldAndNewTokensUsed_thenBothAccepted`, `givenKeycloakRestarted_whenOldTokenUsed_then200`. Promtool tests for the three alerts (fires and does not fire). `scripts/verify-observability.py` evaluates the new runbook `promql` blocks.

#### K. Documentation, runbooks and ADR
`docs/verification/phase-a-identity.md` (follows `docs/VERIFICATION_POLICY.md`: every claim names the command and run that proved it); README status row; observability catalogue.

#### L. Verification commands and PR evidence
```
cd backend && ./gradlew --no-daemon e2eTest --tests 'com.hookrelay.identity.*'
cd backend && ./gradlew --no-daemon clean check bootJar
promtool test rules deploy/alerts/tests/hookrelay.rules.test.yml     # through the digest-pinned image R6.3 uses
python3 scripts/verify-observability.py
python3 scripts/verify-compose-prod.py --live --image hookrelay-review:local --keycloak-image hookrelay-keycloak:local
python3 scripts/check-docs-placeholders.py
```
Evidence: CI run URL with the e2e results; promtool output; the completed evidence document.

#### M. Acceptance criteria (Phase A gate)
1. The ten E2E tests named in J pass in CI's `e2eTest` task (`ConsoleKeycloakE2ETest` holds them and
   three more, O; all thirteen must pass).
2. Every threat-checklist item maps to a named, passing test or to an explicitly accepted risk with owner and review date.
3. The role matrix test covers every console route of Section 6.3 that exists after A.8, for all four roles.
4. Cross-tenant tests cover every console route.
5. The three alerts have passing promtool tests and runbook links.
6. `docs/verification/phase-a-identity.md` lists the R9.1 and R9.2 scenarios S-A1 to S-A5 and G-A1 to G-A4, and the hand-off pointer to it is present and dated in `docs/testing.md` and in the `README.md` status row.
7. (CONDITIONAL without F.3) The Playwright sign-in journey of `docs/FRONTEND_PLAN.md` F.3 passes against the same stack.
8. (CONDITIONAL without F.2) The BFF's CSRF and session-fixation tests of F.2 pass.
9. An independent reviewer records APPROVE on the evidence document. Gate result: PASS when 1 to 9 hold; CONDITIONAL PASS when only 7 and/or 8 are pending (they must pass before R9.2); FAIL otherwise.

#### N. Risk, rollback and scope
Risk MEDIUM (test-only and alert changes). Rollback: revert. Not here: the failure-injection execution itself (R9.1), the game day (R9.2).
The Phase A gate is criterion 9 of M (this step's completion gate); FAIL also if any existing test was weakened or removed during Phase A.

#### O. Implementation record (2026-12-06)
Facts verified while implementing A.9 against the pinned Keycloak 26.8.2 image (the optimized build
of `deploy/keycloak/Dockerfile`), the Prometheus image of R6.3 and the branch's backend, and where
the implementation differs from D to K above. `docs/verification/phase-a-identity.md` is the
evidence and gate record.
- `identity/ConsoleKeycloakE2ETest` has J's ten tests and three more: a 16-worker race of one
  user's reads and audited renames that records latencies for risk R-A5 (it asserts outcomes only),
  a brute-force lockout (after ten wrong passwords the right one is refused like a wrong one, and
  the Admin REST API's attack detection reports the account disabled), and both live claim lookups
  after an email change. The account-deletion test also captures the whole output and requires that
  no token, client secret or password appears in it. The `e2eTest` floor is 43.
- The test's `@BeforeAll` does what `configure-realm.sh` does on the host (the realm import cannot):
  random per-run secrets for both clients and exactly `manage-users` and `view-users` for the
  service account. Keycloak 26.8.2's built-in client scope `kc-admin-api` (the realm file's default
  scope of `hookrelay-backend-admin`) supplies the `realm-management` audience the Admin REST API
  requires. The restart test uses `docker restart` on the singleton (same container, database and
  fixed host port) and asserts that the container's start time changed.
- VERIFY AT IMPLEMENTATION items of Section 15 settled on real tokens: the access token's `typ` is
  `Bearer` (ID token `ID`, refresh token `Refresh`; the console refuses both, the ID token by its
  audience and the refresh token by its signature, and `ConsoleJwtValidatorsTest` isolates the
  `typ` check); `sub` is the user's
  ID in the Admin REST API, and the backend's `KeycloakAdminClient` reads and deletes that user (A.7's
  stub-only item); `KC_HOSTNAME_BACKCHANNEL_DYNAMIC` keeps `iss` at the public URL for a code
  exchanged on the internal host; the userinfo endpoint, called on the internal host with the public
  issuer's token, answers from the user's current state (an email changed after the token was
  issued), as does the Admin REST API, so both tie-break lookups of A.2 H.3 work.
- Further facts: a failed PKCE exchange spends the code (the right verifier cannot redeem it
  afterwards); the end-session endpoint answers 400 without a redirect for a post-logout URI other
  than the registered one, and the session's refresh token is refused after sign-out; a token of a
  newly added, higher-priority RS256 key validates on its first console request (one JWKS fetch for
  the unknown `kid`) while the old key's tokens stay valid; a Keycloak restart keeps the key set and
  the user sessions (a refresh token issued before the restart is redeemed after it), because both
  live in database `keycloak`.
- Criteria 3 and 4: `ConsolePermissionMatrixHttpIntegrationTest` gains the cross-tenant cases of the
  five routes without a selector (with the other organization's ID or invitation token in the body
  where the route takes one), a test pinning the organization (12), project (23) and user (5)
  groups to the 40 documented console operations, and a test that the running application's
  `/v1/console` handler mappings equal the documented operations, so the matrix and the
  cross-tenant tests cover the routes that exist, not only the documented ones.
- Alerts (D): `HookRelayConsoleOffboardingStuck` cannot be `hookrelay_console_offboarding_stuck > 0`:
  A.7's meter is the counter `hookrelay_console_offboarding_stuck_total`, incremented once a day per
  deletion still stuck. The rule is `sum(increase(hookrelay_console_offboarding_stuck_total[25h])) > 0`
  without a `for` clause, so it fires on the first report, stays active between daily reports and
  across a restart, and resolves 25 hours after the last report. `HookRelayConsoleAuthFailureSpike`
  uses 5-minute windows; its denominator (`authenticated`, `unauthenticated`, `email_unverified`,
  `rate_limited`) counts each console request once, except a request refused by an action quota,
  which counts under both `authenticated` and `rate_limited` and can only lower the ratio
  (`forbidden` and `not_found` are second decisions on an `authenticated` request and are left
  out). The other two rules are as written in D. No rule was added for
  `hookrelay_console_requests_total{outcome="rate_limited"}` or the admin API's `failure` outcome
  (A.8's and A.7's notes): both are diagnosis queries of the runbooks.
- `scripts/verify-observability.py` accepted only R6.3's 21 runbooks as an alert's target; it now
  accepts every canonical runbook (the two Keycloak runbooks of A.1 included).
- Not done in A.9: the CI run (criterion 1; the branch is not pushed), F.2 and F.3 (criteria 7 and
  8: no dashboard exists), the independent review (criterion 9), and the scenarios handed to R9.1
  and R9.2.

---

## 10. Implementation order and parallelism

```
Phase 8 (R8.1..R8.7, R8.3a) --> A.1 Keycloak ---------------------------+
X-09 follow-up -----------------> A.2 console authentication --> A.3 organizations, roles, audit
                                                                   |            |
                                                                   v            v
                                                      A.4 invitations    A.5 projects, keys, actor
                                                                   |            |        |
                                                                   |            v        v
                                                                   |      A.6 console   A.7 offboarding
                                                                   |      routes         |
                                                                   +------> A.8 rate limits <---+
                                                                                 |
                                                                                 v
                                                             A.9 verification, alerts, Phase A gate --> R9.1
Frontend: F.1 (now) --> F.2 (after A.2) --> F.3 (after A.1, F.2) --> F.4 (A.3, A.4) --> F.5 (A.5) --> F.6 (A.6) --> F.7 (A.7)
```
Dependency edges: `A.4 --> A.7` and `A.6 --> A.8`.

- Strictly serial: A.1 → A.2 → A.3 (each builds on the previous one's files).
- Parallel after A.3: A.4 and A.5 touch different packages (`organization` invitations vs `project`/`auth.apikey`/`delivery`) but both edit `docs/openapi.yaml`, `OpenApiContractTest`, the exception handler and the matrix test; develop in parallel, merge one after the other and rebase the second.
- A.6 needs A.5; A.7 needs A.4 and A.5; once both are merged A.6 and A.7 can proceed in parallel (A.6: controllers and listeners; A.7: offboarding and scheduler); same merge rule.
- A.8 last among the features because it charges actions that A.4, A.5, A.6 and A.7 create.
- Frontend steps start as soon as the API they call is merged (`docs/FRONTEND_PLAN.md` Section 10); F.1 has no backend dependency.
- Phase 9 starts only after A.9's gate is PASS or CONDITIONAL PASS (decision D-A06).

---

## 11. ADR list (ADR-028 to ADR-038, all three plans)

The numbers are fixed (Section 2, "ADR numbering"): each ADR is appended to `docs/architecture.md` by the step named under "Written by", whenever that step merges, so ADRs may appear out of numeric order; an ADR not yet written is a gap. Each step named under "amended by" appends a dated "Amendment (step X.n)" paragraph to that ADR. Full texts are in the steps.

| ADR | Title | Written by | Decision summary |
|---|---|---|---|
| ADR-028 | Dashboard identity — Keycloak authenticates, HookRelay authorizes | A.1 | Self-hosted Keycloak (one realm, pinned image, own database and role, realm as code, admin only through a tunnel, no API coupling); authorization data stays in HookRelay's PostgreSQL. |
| ADR-029 | Console API authentication — Spring Security resource server beside default-deny API-key admission | A.2 (amends ADR-016; amended by A.8) | `/v1/console/**` accepts only RS256 Keycloak access tokens with fixed issuer, audience, `azp`, `typ` and non-null `iat`, keys from a rate-limited, outage-tolerant JWKS source; all other paths keep ADR-016's API-key filter with Spring Security's defaults disabled; `StrictHttpFirewall` kept for every request (non-canonical paths → 400, a documented contract change); console paths accepted only in canonical form; console thread-locals cleared in a servlet filter's `finally`; every console bean conditional on `hookrelay.console.enabled`; typed problem URNs for new errors; users provisioned monotonically by `iat` (`email_claims_iat`, advancing on matching newer tokens) with live Keycloak tie-break (fail closed on unreachable) for equal-`iat` conflicts so older tokens cannot restore stale email/verified claims. A.8: console operations document 429. |
| ADR-030 | Organizations, memberships, roles and the console permission model | A.3 (amended by A.4, A.8) | Four fixed roles mapped to permissions in code; rank rule for membership changes and a self rule (lower or leave, never raise); last owner enforced by the service and a deferred trigger that locks the organization row; every console mutation's first organization lock re-checks that the organization is active; every console route declares a permission or start-up fails; selectors honoured only via membership; invitations email-bound and single-use; per-user and per-action quotas (including Phase B's actions).; owner moves check both organizations; invitation replacement uses current-role rank and acceptance re-checks ACTIVE |
| ADR-031 | Human actors and the organization audit log | A.3 (amended by A.5) | Append-only `organization_audit_events` written in each console mutation's transaction, project tied to its organization by a composite foreign key; explicit `Actor` (API key or user) in the tenant context; delivery audit tables accept exactly one actor. |
| ADR-032 | Account deletion and organization deactivation | A.7 | Deletion refused for sole owners; three-phase deletion with Keycloak admin API outside transactions (persisting `deletion_email_confirmed` + revocation before `deleteUser` across both immediate and job paths); deactivation revokes all keys at once and lets accepted work finish; live-Keycloak-confirmed `email_verified`-gated cross-org invitation revocation and deletion-window SHA-256 serialization (post-finalization invites allowed again; cross-boundary address release between `getUser` and Phase 1 lock recorded as an accepted residual risk), require ACTIVE owner for reactivation |
| ADR-033 | Billing model — accepted-event metering, calendar-month periods, plan catalogue, caps that never drop accepted work | `docs/BILLING_PLAN.md` B.1 (amended by B.2, B.3, B.9) | Meter accepted events (PROPOSED) counted in the ingestion transaction; free and trial hard caps and paid spend caps reject new ingestion with typed 429s; overage in integer minor units of the account's billing currency (INR at launch; USD for foreign businesses from B.9). A spend-cap change applies only to usage after it takes effect: overage already accrued is always billed, and a new cap below the accrued overage stops new over-quota events at once without reducing the accrued amount (D-B13, PROPOSED). Outstanding-balance rule (D-B14, PROPOSED): only **outstanding** overage counts — issued, unpaid overage invoices of closed periods, not the current period's accrual; when it exceeds the plan's credit ceiling (2 × the monthly fee, PROPOSED) or any overage invoice is overdue, over-quota ingestion gets the spend-cap 429 with reason `OUTSTANDING_BALANCE` (`liftable: true`) until payment. Every new paid account starts with a default spend cap of 2 × the monthly fee (PROPOSED), which the owner can raise or remove (audited). An expired unpaid overage invoice is reissued automatically; if the reissue fails, the `OUTSTANDING_BALANCE` 429 carries `liftable: false` with a "contact support" detail and an alert fires. The owner can reset the spend cap to the default with `{"source": "DEFAULT"}`. The 429 reasons are `USAGE_CAP`, `SPEND_CAP` and `OUTSTANDING_BALANCE`. Accepted events are never dropped. |
| ADR-034 | Razorpay integration — Subscriptions for the fixed fee, Invoices for overage, REST without the SDK, webhook inbox and command outbox | `docs/BILLING_PLAN.md` B.5 (amended by B.7) | Razorpay Subscriptions charge the monthly plan fee; overage is invoiced after period close (B.7); the backend calls Razorpay's REST API with `RestClient` through a leased command outbox; webhooks are HMAC-verified, deduplicated by event ID, stored and processed asynchronously from fetched snapshots. |
| ADR-035 | Trial and billing-account state machine | `docs/BILLING_PLAN.md` B.6 | 14-day trial of a paid plan without card upfront (PROPOSED); explicit states and sixteen legal transitions T1 to T16 plus the PAST_DUE self-loop T6b; dunning grace; downgrade to free at the end of a cancelled or unpaid period. |
| ADR-036 | Period close, statements and the tax-invoice boundary | `docs/BILLING_PLAN.md` B.7 (amended by B.8, B.9) | Idempotent period close into immutable statements; Razorpay invoices are payment requests, not GST tax invoices (Razorpay states API invoices cannot be GST-compliant); the tax-invoice process is a maintainer/legal decision. |
| ADR-037 | Dashboard backend-for-frontend — server-side sessions, CSRF and CSP | `docs/FRONTEND_PLAN.md` F.2 (amended by F.8) | Confidential OIDC client in the Next.js server authenticated with `client_secret_basic` plus PKCE S256, `state` and `nonce` (D-A15); tokens only in a bounded in-memory session store (single instance); opaque `__Host-` cookie; an exact Origin check on every unsafe method that never accepts a missing or `null` Origin; `Referrer-Policy: same-origin`; nonce CSP; no `experimental.taint`; no `NEXT_PUBLIC_*` secrets. |
| ADR-038 | Frontend toolchain, supply chain and release | `docs/FRONTEND_PLAN.md` F.1 (amended by F.3) | Pinned Node and Next.js, npm with a committed lock file, `npm ci`, audit, CycloneDX SBOM, secret scan, digest-pinned non-root image scanned by Trivy, released with the backend. |

---

## 12. Dependency admission notes (AGENTS.md section 4.1)

| Component | Identity and provenance | Maintainer health | Compatibility | Vulnerabilities | License | Transitive footprint | Alternatives | Versions |
|---|---|---|---|---|---|---|---|---|
| Keycloak server (container) | `quay.io/keycloak/keycloak`, project https://www.keycloak.org, source https://github.com/keycloak/keycloak | Active: release 26.8.2 listed on the downloads page on 2026-12-04 (verified). Governance (CNCF status) and security-response process: **VERIFY AT IMPLEMENTATION** at https://github.com/keycloak/keycloak/security and https://www.keycloak.org/security | PostgreSQL 18.x supported and tested (verified at https://www.keycloak.org/server/db); runs its own bundled JVM; independent of the backend's Java 25 | Check GitHub Security Advisories for `keycloak/keycloak` and the release notes of every version between the pinned and the candidate; Trivy on the built image (A.1 criterion 2) | Apache-2.0 (maintainer decision note; **VERIFY AT IMPLEMENTATION** the `LICENSE.txt` of the pinned tag) | The whole image (base OS packages included) is scanned by Trivy; no Keycloak library enters the backend | Hosted identity providers (vendor lock-in, data location, cost), Spring Authorization Server (no user self-service flows: sign-up, verification, reset, brute-force protection would be built by hand), Ory Kratos/Hydra (two components, smaller ecosystem) | 26.8.2, digest pinned in A.1 |
| `spring-boot-starter-security-oauth2-resource-server` | `org.springframework.boot`, Maven Central, managed by the Boot 4.1.2 BOM (verified in the local Gradle cache: BOM 4.1.2 lists the artifact and `spring-security.version` 7.1.2) | Spring project, active | Boot 4.1.2, Java 25 (same BOM as the rest of the backend) | dependency-check and OSV run in CI on the resolved graph (A.2 criterion 9) | Apache-2.0 | Spring Security modules and `com.nimbusds:nimbus-jose-jwt` (review the lockfile diff) | Hand-written JWT validation with Nimbus only (rejected: security-critical code we would own), opaque-token introspection against Keycloak (rejected: one network call per request) | BOM-managed, no explicit version |
| `com.nimbusds:nimbus-jose-jwt` (transitive) | Connect2id, Maven Central | Active | via Spring Security 7.1.2 | as above | Apache-2.0 | none beyond itself (verify with `dependencyInsight`) | — | BOM/Spring Security managed |
| Testcontainers `GenericContainer` for Keycloak | existing test dependency | — | — | — | MIT | none new | `dasniko/testcontainers-keycloak` (a new test dependency; not needed) | existing |

The frontend's npm packages and the Razorpay integration are assessed in `docs/FRONTEND_PLAN.md` Section 12 and `docs/BILLING_PLAN.md` Section 12.

---

## 13. Risks and open questions

Each question has a recommendation; the maintainer answers in the PR of the step named.

| # | Question | Recommendation | Needed by |
|---|---|---|---|
| Q-A01 | Confirm the dashboard lives in this repository under `frontend/` (decision recorded as "accepted implicitly"). | Yes: one CI, one release, shared OpenAPI contract and docs lint; `frontend/README.md` already exists. | F.1 |
| Q-A02 | Host names. The Azure DNS label gives one name (`<label>.<region>.cloudapp.azure.com`); separate `api.`, `app.`, `auth.` names need a registered domain. | Register a domain and use three sub-domains (separate origins isolate cookies and CSP; Keycloak cookies never reach the dashboard origin). Fallback with one name: Caddy path routing (`/v1/*` → backend, `/realms/*` and `/resources/*` → Keycloak, the rest → frontend); this changes what the API host answers for unmatched paths (no longer the backend's 401) and shares one cookie origin between Keycloak and the dashboard; not recommended. **DECIDED 2026-12-06**: registered domain `hook-relay.dev` with the three sub-domains (D-A14). | A.1 |
| Q-A03 | Email delivery: Keycloak needs SMTP for verification and password reset; invitations and billing alerts would also send email. | Choose one transactional email provider with an SMTP relay, DKIM and SPF on the domain of Q-A02, and a data-processing agreement; until then run the console only on staging. Invitation emails stay a follow-up (Phase A shows a link). **ANSWERED 2026-12-12** (D-A19): Resend, one team for all environments; Keycloak through its SMTP relay on 465 (implicit TLS), the backend later over its HTTPS API, one API key per component; sending domains `notify.beta.hook-relay.dev` (beta), `notify.staging.hook-relay.dev` (staging, bounded verification windows, never during R9.2) and `notify.hook-relay.dev` (production, refused by `deploy.sh` until the edge controls of D-A19 exist: D-A24). The abuse risk of open registration and password reset is accepted by the maintainer for the beta and staging (D-A19); the resend cooldown is 120 s (D-A26). Security review: D-A21 (Keycloak's Java trust without eMudhra: the root removed and seven cross-certified intermediates blocked; the Trivy exception is approved after the CCADB check, and `deploy.sh` refuses SMTP while it is not); D-A22 (the file vault); D-A23 and D-A25 (pinned relay, egress 465 only). Resend's DPA and terms: reviewed and accepted by the maintainer on 2026-12-13 (D-A19); the retention of message content and Q-A08 stay open. | A.1 (beta) |
| Q-A04 | The project's own licence, which R8.7 left open. | Decide before F.1 merges: npm dependency licence review (AGENTS.md section 4.1 item 5) needs the project's own licence; Keycloak (Apache-2.0) runs as a separate service and is compatible with any choice. **DECIDED 2026-12-05** (maintainer): HookRelay is proprietary, all rights reserved ([LICENSE](../LICENSE), SPDX `LicenseRef-HookRelay-Proprietary`); every admission checks its licence against proprietary hosted use ([dependency-review.md](dependency-review.md#hookrelays-own-licence--2026-12-05)). | F.1 |
| Q-A05 | Keycloak's footprint on the B2ms VM (8 GiB shared with PostgreSQL, RabbitMQ, backend, Caddy, frontend and possibly the observability profile; Section 5.10 totals about 6.5 GiB of container limits plus observability). | Accept a 1 GiB limit for the beta, measure in A.1 and the game day (G-A4); if headroom is below 512 MiB, move the observability profile off the VM first, then consider Standard_B4ms. | A.1 |
| Q-A06 | Is the dashboard part of the private beta (F.1 to F.7 merged before R9.2)? | Yes, so the game day covers sign-in and console use; otherwise Phase A is proven by API tests only. | before R9.2 |
| Q-A07 | Multi-factor authentication. | Optional TOTP for everyone in the beta; require it for owners before paid production (a Keycloak required action per user group, follow-up step). | before Phase B |
| Q-A08 | Hard deletion and export of organization data, and data-protection obligations (for example India's Digital Personal Data Protection Act, 2023). | Flag for maintainer and legal review; Phase A deactivates and lets retention remove events after 30 days; add an operator purge-and-export procedure before paid launch. This plan does not decide legal matters. | before Phase B |
| Q-A09 | "Send a test event" from the dashboard. | Defer; developers use their API key. | — |
| Q-A10 | Approve the PROPOSED values: token and session lifetimes, password policy, brute-force settings, limits (Sections 8, A.8). | Approve as proposed for the beta; revisit with usage data. **APPROVED 2026-12-05** as proposed (applied in A.1 H.2). | A.1, A.3, A.8 |
| Q-A11 | Terms of service and privacy notice shown at Keycloak sign-up. | Required before public sign-up; legal text is the maintainer's; Keycloak supports a terms-and-conditions required action. | before beta |
| Q-A12 | Who watches Keycloak security advisories and how fast patches ship. | Dependabot `docker` ecosystem on `/deploy/keycloak`, release-notes review on every bump, patch HIGH/CRITICAL advisories within 7 days. | A.1 |
| Q-A13 | Approve the BFF client-authentication method (D-A15): `client_secret_basic` with PKCE S256, `state` and `nonce`, Keycloak's OAuth 2.1 confidential-client profile not applied. | **APPROVED 2026-12-05** for the beta: `client_secret_basic` + PKCE S256 under the custom profile `hookrelay-dashboard-profile`, no OAuth 2.1 profile (implemented in A.1). Alternative: `private_key_jwt` (openid-client 6 `PrivateKeyJwt`; removes the shared secret) once a key-rotation procedure exists and Keycloak's client-assertion audience check has been verified against the public-issuer / internal-token-endpoint split (A.9 can test it). Same answer applies to `docs/FRONTEND_PLAN.md` F.2. | A.1, F.2 |
| Q-A14 | Approve D-A16 (PROPOSED): keep `StrictHttpFirewall`, so non-canonical machine paths such as `/v1;x/events` change from accepted to 400 (pre-release contract change), and close console reachability with the Caddy regular expression plus the backend's raw-URI canonical check. | Approve. Alternative: serve `/v1/console/**` only on a dedicated internal connector (for example port 8081) that Caddy never proxies to; strongest by construction, but it changes the nft rules, the BFF's backend URL and the compose checks of all three plans, so it is a follow-up decision rather than part of A.2. **APPROVED 2026-12-05**: `StrictHttpFirewall` kept at its defaults (implemented in A.2; ADR-029, `docs/openapi.yaml`). | A.2 |
| Q-A15 | D-A18, beta-only cleartext credential-bearing internal hops. | DECIDED: maintainer accepted 2026-12-04 under the documented controls and mandatory TLS/mTLS revisit triggers. | A.1, A.2, A.7, F.2 |
| Q-A16 | Approve ownerless deactivated-organization reactivation policy (A.7 H.3, PROPOSED). | Refuse reactivation until an ACTIVE owner exists; an alternative is assigning an owner in the reactivation transaction. **APPROVED 2026-12-05** as proposed (implemented in A.7; ADR-032). | A.7 |

Risks (beyond the questions): R-A1 authorization bug exposing another organization's data (mitigation: one access SQL path, 404 for non-members, matrix and cross-tenant tests over every route, independent review of A.2/A.3/A.5); R-A2 Keycloak misconfiguration drift through the admin console (change scripts, realm check, export-and-diff follow-up); R-A3 memory pressure on the VM (Q-A05); R-A4 Spring Security altering machine-API responses (header regression test in A.2); R-A5 lock contention from audit and limit rows (bounded per subject; measured in A.9's soak); R-A6 request-scoped context leaking across requests on a pooled thread (mitigation: D-A17 cleanup filter, defensive clear in the machine filter, one-thread-pool regression tests in A.2 and A.8); R-A7 machine-API behaviour change from Spring Security's firewall (D-A16, documented and tested; Q-A14); R-A8 cross-boundary Keycloak email release between `getUser` and Phase 1 database locks in `DELETE /v1/console/me` (accepted residual risk in A.7 H.1/N: network calls are forbidden inside transactions, zero data or access leaks, and affected organizations can immediately issue a fresh invitation once deletion completes).

---

## 14. Step summary table

| ID | Title | Risk | Independent review | Depends on | Phase gate |
|---|---|---|---|---|---|
| A.1 | Keycloak in Compose: pinned image, own database, realm as code, auth host, private admin, backups | MEDIUM | recommended, not required | Phase 8 (R8.1 to R8.7, R8.3a) | Phase A gate (A.9), before R9.1 |
| A.2 | Console authentication: resource server, users, `GET /v1/console/me`, typed problems | HIGH | required | A.1, X-09 follow-up, R8.7 | same |
| A.3 | Organizations, memberships, roles, permissions, last owner, audit log | HIGH | required | A.2 | same |
| A.4 | Invitations | MEDIUM | recommended, not required | A.3 | same |
| A.5 | Projects and API keys for users; explicit actor | HIGH | required | A.3 | same |
| A.6 | Console routes over existing project resources | MEDIUM | not required | A.5 | same |
| A.7 | Account deletion, organization deactivation, Keycloak admin client | MEDIUM | recommended, not required | A.4, A.5 | same |
| A.8 | Console rate limits and action quotas | MEDIUM | not required | A.4, A.5, A.6, A.7 | same |
| A.9 | Verification suite with real Keycloak, alerts, evidence, gate | MEDIUM | required (gate) | A.1 to A.8 (F.2, F.3 recommended) | decides the Phase A gate |

---

## 15. External facts: verified and to verify

Verified on 2026-12-04 from official sources:
- Keycloak current release 26.8.2 and container location `quay.io/keycloak/keycloak` — https://www.keycloak.org/downloads
- Keycloak reverse-proxy exposure table (`/realms/`, `/resources/`, `/.well-known/`, `/lb-check` exposed; `/admin/`, `/realms/master/`, `/metrics`, `/health` internal or not at all), `proxy-headers` values, management port 9000 — https://www.keycloak.org/server/reverseproxy
- Keycloak PostgreSQL support (tested 18; supported 18.x to 14.x), options `db`, `db-url`, `db-username`, `db-password`, `db-schema` — https://www.keycloak.org/server/db
- Keycloak `hostname` (full URL with path allowed), `hostname-admin` (requires `hostname` as a URL), `hostname-strict` — https://www.keycloak.org/server/hostname
- Realm import from `/opt/keycloak/data/import` with `--import-realm`, skipped when the realm exists — https://www.keycloak.org/server/importExport
- Options from `conf/keycloak.conf` or `--config-file`; KeyStore config source for sensitive options; no `KC_*_FILE` mechanism documented — https://www.keycloak.org/server/configuration
- Optimized two-stage image build and `start --optimized` — https://www.keycloak.org/server/containers
- Keycloak memory sizing (1,250 MB base with 10,000 sessions, 1,360 MB limit, 70 % heap) — https://www.keycloak.org/high-availability/single-cluster/concepts-memory-and-cpu-sizing
- Keycloak client-policy profiles `oauth-2-1-for-confidential-client`/`-public-client` exist — https://www.keycloak.org/securing-apps/oidc-layers; the confidential profile's executors (`secure-client-authenticator` allowing only `client-jwt`/`client-x509`, `holder-of-key-enforcer`, `secure-redirect-uris-enforcer`, `pkce-enforcer`, `reject-implicit-grant`, `reject-ropc-grant`) make it unfit for a client-secret client (plan review against `services/src/main/resources/keycloak-default-client-profiles.json`); hence not applied (D-A15)
- Keycloak 25+ default client scope `basic` carries the access token's `sub` mapper — https://www.keycloak.org/docs/latest/upgrading/index.html
- `bootstrap-admin` requires stopped nodes, the server's start options (database options) and `--optimized` for optimized images — https://www.keycloak.org/server/bootstrap-admin-recovery
- `NimbusJwtDecoder.withJwkSource(JWKSource)` is public "since 7.0" and `NimbusJwtDecoder(JWTProcessor)` is a public constructor — https://docs.spring.io/spring-security/reference/api/java/org/springframework/security/oauth2/jwt/NimbusJwtDecoder.html
- Spring Security's documented JWKS caching is `cache(Cache)` with a 5-minute default and no unknown-`kid` refetch limit — https://docs.spring.io/spring-security/reference/servlet/oauth2/resource-server/jwt.html
- `@ConditionalOnBooleanProperty` is present in `spring-boot-autoconfigure-4.1.2.jar` (`org.springframework.boot.autoconfigure.condition`) — local Gradle cache
- Phase 8 facts read through `git show remediation/phase8:<path>`: `ProductionConfigurationGuard` uses CFG-01 to CFG-13; `deploy/egress/hookrelay-egress.nft`'s `from_edge` chain accepts only Caddy → backend `{8080, 9090}` and drops the rest (`edge_denied`); `deploy/postgres/initdb/10-application-role.sh`'s logging guard and `\unset`; `deploy/caddy/hookrelay-site.caddy`'s header stripping and log redaction; `docs/runbooks/` holds 21 runbooks plus `README.md`; `docker-compose.yml` binds Grafana to `127.0.0.1:3000`
- Backend code on `main`: `DeliveryController` maps `GET /v1/events/{eventId}/deliveries`; `DeliveryStore.replay` owns the replay transaction and returns early on an idempotent repeat; `DeliveryReplayController` answers 202 for a new cycle and 200 for a repeat; `ApiKeyAuthenticationFilter` (`HIGHEST_PRECEDENCE + 10`) clears only `TenantContext` and MDC `projectId` in `finally`; `ApiStatusContractIntegrationTest` asserts `hasSize(19)` and the `ApiKey` challenge for every operation
- Spring Boot 4 starter rename to `spring-boot-starter-security-oauth2-resource-server` (and `-test`) — https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide; the local Gradle cache's `spring-boot-dependencies-4.1.2.pom` manages it with `spring-security.version` 7.1.2
- Boot 4.1 resource-server properties `spring.security.oauth2.resourceserver.jwt.issuer-uri`, `jwk-set-uri`, `audiences` — https://docs.spring.io/spring-boot/4.1/reference/security/oauth2.html
- `UserDetailsService` auto-configuration backs off with `spring-security-oauth2-resource-server` on the classpath — https://docs.spring.io/spring-boot/4.1/reference/web/spring-security.html
- Next.js Server Actions accept only POST and compare `Origin` with `Host`/`X-Forwarded-Host` — https://nextjs.org/docs/app/guides/data-security

Verified on 2026-12-12 (Q-A03, D-A19), read with `curl` from the official pages that day:
- Resend SMTP: host `smtp.resend.com`, ports 25, 465, 587, 2465 and 2587 (465 and 2465 implicit TLS; 25, 587 and 2587 STARTTLS), user `resend`, password the API key; SMTP shares the API's rate limit — https://resend.com/docs/send-with-smtp; 10 requests per second per team by default — https://resend.com/docs/api-reference/introduction
- Resend API keys: `full_access` or `sending_access`; a `sending_access` key can be restricted to one domain (`domain_id`) — https://resend.com/docs/api-reference/api-keys/create-api-key, https://resend.com/docs/create-an-api-key. The pages do not say whether the domain restriction is enforced on SMTP: **not verified**, checked by the staging test of `docs/runbooks/keycloak-operations.md` (SMTP settings).
- Resend sending domain: a subdomain is recommended; DKIM is a TXT record at `resend._domainkey.<domain>`, SPF a TXT record and the bounce MX a record at `send.<domain>` (the default Return-Path), all with the exact values of the domain's Records tab; domains created after August 2026 may get CNAME records instead of the MX/TXT pair on the Return-Path subdomain; a DMARC TXT record at `_dmarc.<domain>` is recommended after verification, starting with `p=none` — https://resend.com/docs/add-a-domain, https://resend.com/docs/dashboard/domains/introduction, https://resend.com/docs/knowledge-base/how-do-i-avoid-conflicting-with-my-mx-records, https://resend.com/docs/dashboard/domains/dmarc, https://resend.com/docs/guides/dns/namecheap
- `smtp.resend.com` resolves to an AWS load balancer (`dig`, 2026-12-12); its current certificate (valid 2026-09-08 to 2027-03-24, names `smtp.resend.com` and `smtp.apps.resend.com`) is issued by Amazon Trust Services — Certificate Transparency search at https://api.certspotter.com/v1/issuances?domain=smtp.resend.com. A TLS handshake from the development network was not possible (outbound 465 and 587 blocked): **not verified** live.
- Keycloak 26.8.2 trust store: the Java default trust store is always trusted, and `truststore-paths` adds certificates; `tls-hostname-verifier` (default `DEFAULT`; `ANY` disables the check) applies to outgoing HTTPS and SMTP — https://www.keycloak.org/server/keycloak-truststore
- Keycloak 26.8.2 realm email settings: From, From display name, Reply to, Reply to display name, Envelope from, host, port, SSL/StartTLS, authentication (password or token), Allow UTF-8; the SMTP password can come from a vault; "Forgot password" needs the Email tab's host and From — https://www.keycloak.org/docs/26.8.2/server_admin/index.html ("Configuring email for a realm", "Enabling forgot password")
- The pinned image's Java trust store (`/etc/pki/ca-trust/extracted/java/cacerts`) holds 118 roots, one of them eMudhra's (`emsignrootca-g1`, "emSign Root CA - G1"); after the trust edit of the final stage it holds 117 and none of eMudhra, with Amazon Root CA 1 to 4 and Starfield Services Root CA G2 still present (local build, 2026-12-12)
- CCADB, all certificate records (https://ccadb.my.salesforce-sites.com/ccadb/AllCertificateRecordsCSVFormatv4, and the PEMs of https://ccadb.my.salesforce-sites.com/ccadb/AllCertificatePEMsCSVFormat?NotBeforeDecade=2010, read 2026-12-12): 162 records name eMudhra or emSign (16 roots, of which only emSign Root CA - G1 is in the image's store); 39 eMudhra-branded intermediates have a non-eMudhra parent: 32 under Sectigo's AAA Certificate Services (not in the store, all revoked) and seven under USERTrust RSA and ECC Certification Authority (in the store, not revoked, valid to 2029-05-13: eMudhra RSA and ECC Domain, Organization and Extended Validation Secure Server CA, and eMudhra RSA Client Authentication and Secure Email CA). A PKIX validation in the built image (no revocation check) accepted all seven before the change and answers "Untrusted certificate" after it (D-A21). The maintainer's condition (no eMudhra intermediate certified by a root the image still trusts, beyond those seven) was checked again on 2026-12-12 by walking every record's parent chain in the report: the only non-eMudhra parents are those two USERTrust roots and AAA Certificate Services, whose root is absent from the image's store.
- Keycloak 26.8.2's email cooldown: `EmailCooldownManager` (`keycloak-services-26.8.2.jar`) keys a 30 s default (`emailResendCooldownSeconds`) by user ID, used only by the `VerifyEmail` and `UpdateEmail` required actions; `ResetCredentialEmail` has no cooldown (bytecode of the pinned image, 2026-12-12). The key is a config property of each required action (`GET authentication/required-actions/{alias}/config-description` lists it with default "30"); an import of the realm file with `"config": {"emailResendCooldownSeconds": "120"}` and `kcadm.sh update authentication/required-actions/{alias}/config -s config.emailResendCooldownSeconds=120` both set it and `GET .../config` returned "120", run on the built image with `start-dev` on 2026-12-12 (D-A26); the update also succeeds on a realm imported before the change, whose actions have `"config": {}` (the beta's).
- Keycloak 26.8.2 vault: `vault` is a build option (`kc.sh build --help`), `vault-dir` a run-time one; the file vault serves "the SMTP Mail server Password", with the file name `<realm>_<key>` — https://www.keycloak.org/server/vault
- Keycloak 26.8.2 trust store: `TruststoreBuilder.includeDefaultTruststore` reads the store of the `javax.net.ssl.trustStore` system property when it is set and the JRE's `cacerts` otherwise (bytecode of the pinned image); `truststore-paths` only adds certificates — https://www.keycloak.org/server/keycloak-truststore

VERIFY AT IMPLEMENTATION (thing to check → where):
- `--config-file` with `start --optimized`; read-only root file system; `bash`/`/dev/tcp` in the image; `KC_CACHE=local` as a build option; `hostname-backchannel-dynamic` keeps the public issuer; admin console via `hostname-admin` and a tunnel → https://www.keycloak.org/server/configuration, https://www.keycloak.org/server/containers, https://www.keycloak.org/server/caching, https://www.keycloak.org/server/hostname (A.1)
- exact option set of `bootstrap-admin user` in the pinned version (`--help` in the image) → https://www.keycloak.org/server/bootstrap-admin-recovery (A.1)
- custom client-profile executor and `client-attributes` condition provider IDs, and the Admin REST paths `client-policies/profiles` / `client-policies/policies` → https://www.keycloak.org/docs/latest/server_admin/index.html, https://www.keycloak.org/docs-api/latest/rest-api/ (A.1)
- Caddy `path_regexp` matching against the escaped or unescaped path, and snippet syntax → https://caddyserver.com/docs/caddyfile/matchers#path-regexp, https://caddyserver.com/docs/caddyfile/concepts#snippets (A.1, A.2)
- Realm and client JSON attribute names (brute force, PKCE attribute, audience mapper, client policies) → export from the pinned version; https://www.keycloak.org/docs-api/latest/rest-api/ (A.1)
- Realm registration (`registrationAllowed`, `registrationEmailAsUsername`, `duplicateEmailsAllowed`), `"Verify email"` (`verifyEmail`), and email-update (`UPDATE_EMAIL` required action / `editUsernameAllowed` / User Profile `email`) behaviour in Keycloak 26.8.2 to confirm self-registered emails carry `email_verified: false` until verified and `UPDATE_EMAIL` keeps the existing email active while a replacement address is pending confirmation until verified → https://www.keycloak.org/docs/latest/server_admin/index.html (A.1)
- Keycloak security-response process and licence file of the pinned tag → https://github.com/keycloak/keycloak/security, the tag's `LICENSE.txt` (A.1)
- `JwkSourceJwtDecoderBuilder.jwsAlgorithm` in 7.1.2; Nimbus `JWKSourceBuilder` method names and units (`cache`, `rateLimited`, `outageTolerant`, `retrying`) and `DefaultResourceRetriever` constructor in the resolved `nimbus-jose-jwt` → https://docs.spring.io/spring-security/reference/7.1/servlet/oauth2/resource-server/jwt.html, https://javadoc.io/doc/com.nimbusds/nimbus-jose-jwt/latest/com/nimbusds/jose/jwk/source/JWKSourceBuilder.html (A.2)
- `RequestRejectedHandler` bean pick-up and `StaticHeadersWriter` not duplicating an existing header → https://docs.spring.io/spring-security/reference/7.1/servlet/exploits/firewall.html, Spring Security 7.1.2 API docs (A.2)
- Fetch-standard behaviour that `Referrer-Policy: no-referrer` serialises `Origin: null` on same-origin form POSTs (the reason for the dashboard's `same-origin`) → https://fetch.spec.whatwg.org/#origin-header (F.2 tests it in a browser)
- Servlet filter order of `springSecurityFilterChain` relative to the application filters → a start-up test (A.2)
- Boot 4.1 Jackson default for unknown properties (expected: ignored, as the machine API behaves today) → https://docs.spring.io/spring-boot/4.1/reference/features/json.html (A.3)
- Keycloak access-token `typ` claim value and `sub` equal to the admin API's user ID, and live `/userinfo` (`UserInfoEndpoint`) behaviour reflecting a same-second email update before `iat` advances → A.9 E2E test against the pinned image; https://www.keycloak.org/docs-api/latest/rest-api/ (A.2, A.7)
- Commit-time exception translation of the deferred trigger by the Boot-configured transaction manager → A.3's race test

---

## Appendix: Review disposition

Disposition of the independent review of this plan (2026-12-04; 1 blocker, 12 major, 21 minor, 6 nit). Each claim was checked against the code on `main` (`db52615`), the Phase 8 files on `remediation/phase8` (read with `git show`) or the official documentation before the change. All 40 findings are FIXED; none was judged NOT-A-DEFECT. Where the fix differs from the reviewer's suggestion, the note says why.

| Finding | Severity | Disposition | Where fixed / note |
|---|---|---|---|
| #1 thread-local leak when an interceptor throws | blocker | FIXED | D-A17; Section 5.6; A.2 D (`RequestContextCleanupFilter`, defensive clear in `ApiKeyAuthenticationFilter`), H.1, J (`ConsoleContextLeakHttpIntegrationTest` with a one-thread Tomcat pool), M.11; A.3 H.4; A.8 (rate-limit case enabled). |
| #2 last-owner trigger write skew | major | FIXED | A.3 E (`PERFORM 1 FROM organizations … FOR UPDATE` first), J (raw-SQL race without explicit lock, red first), M.4; ADR-030 text. |
| #3 nft `from_edge` drops new edge flows | major | FIXED | A.1 G.3 (explicit rule for .10/.20/.40 → .30:8080, no port 9000, F.3's two rules named), `verify-egress.sh` checks, J fixtures, M.13. Verified: `remediation/phase8:deploy/egress/hookrelay-egress.nft`. |
| #4 realm default scopes omit `basic` | major | FIXED | A.1 H.2 (`["basic","profile","email"]`), realm-check rule and test, M.14; A.9 `sub` assertion. |
| #5 OAuth 2.1 confidential-client profile incompatible | major | FIXED | D-A15 (`client_secret_basic` + PKCE S256 + `state` + `nonce`; alternative `private_key_jwt`), Q-A13; A.1 H.2 (custom `hookrelay-dashboard-profile`, client attribute), J (code-exchange test, profile export), §15. |
| #6 firewall, management port, contradicting criteria | major | FIXED | D-A16, Q-A14, §1.3; A.2 D (`PathRejectedRequestHandler`), F (per-scheme every-operation proofs, `hasSize(19)` per scheme), H.1, J (management-port test, new `;`-path test), M.2 reworded; ADR-029. Note: the two existing `;`-path tests at `HttpSecurityIntegrationTest` lines 346–363 keep their assertions, because `ApiKeyAuthenticationFilter` (+10) and `RequestBodySizeLimitFilter` (+20) reject those requests before `springSecurityFilterChain` (−100); only an admitted request (valid key, acceptable body) changes, pinned by a new test. |
| #7 console reachable through `;` forms | major | FIXED | Reviewer's minimum fix chosen: raw-URI canonical check in `ApiKeyAuthenticationFilter` (A.2 D), Caddy `path_regexp` (A.2 D, §5.3), live-smoke cases (A.2 J), plus `StrictHttpFirewall` (D-A16). The preferred dedicated connector is recorded as the alternative in Q-A14, because it would change the nft rules and BFF backend URL already fixed across the three plans. |
| #8 Keycloak DB password can reach the PostgreSQL log | major | FIXED | A.1 E (R8.3 logging guard, `\unset`, `--set password_file`, redundant `REVOKE/GRANT` on `hookrelay` dropped), D, J (log-leak smoke and static fixture), M.4. Verified against `remediation/phase8:deploy/postgres/initdb/10-application-role.sh`. |
| #9 self-leave blocked by the interceptor | major | FIXED | §6.3 (annotated `MEMBER_READ`), §6.2 self rule, A.3 F, H.2, H.3, J and matrix rows. |
| #10 circular package dependencies | major | FIXED | New Section 5.11 (leaf `console` package, allowed edges); A.2 D, A.3 D (`ConsoleMembershipQuery`, `ConsoleMutationGuard`), A.5 D, A.6 D (listener interfaces in `endpoint`/`delivery`), A.7 D (`OrganizationOffboardingPort`), A.8 D (`ConsoleActionLimiter` in `auth.console`). |
| #11 A.5 migration locks four tables (ADR-027 rule 6) | major | FIXED | A.5 E split into five migrations (one table each plus validation), rule-6 evidence test in J, M.4; §0 lock-pattern note. |
| #12 locks do not re-check `deactivated_at` | major | FIXED | Section 5.6 general rule; A.3 E lock order, H.2; A.4 H.1/H.2; A.5 H.1/H.3/H.4; A.6 (`beforeMutation`/`beforeReplay`); tests in A.3, A.5, A.6; ADR-030. |
| #13 console-disabled behaviour underspecified | major | FIXED | A.2 D (`ConsoleConfiguration` with `@ConditionalOnBooleanProperty`, verified in the Boot 4.1.2 jar), J (`givenConsoleDisabled_whenAnyConsoleRouteWithApiKey_then404AndNoRowChanged`, `ConsoleBeansConditionalTest`), M.2. |
| #14 `API_KEY_CREATE` does not exist | minor | FIXED | §5.6, §5.8 use `API_KEY_MANAGE`. |
| #15 CFG-13 already taken | minor | FIXED | §0, §8 (labels `CFG-AUTH-OIDC`, `CFG-AUTH-DASHBOARD-URL`, `CFG-AUTH-KEYCLOAK-ADMIN`, next free numbers from CFG-14), A.2/A.4/A.7 tests named by label. Verified on `remediation/phase8`. |
| #16 event-deliveries route in the wrong controller | minor | FIXED | A.6 C and D (`ConsoleDeliveryController` serves `…/events/{eventId}/deliveries`), J. Verified: `DeliveryController` line 87. |
| #17 replay listener location, repeats, actor binding | minor | FIXED | A.5 D (`Actor` parameter, `INSERT_REPLAY_CYCLE`/`INSERT_REPLAY_AUDIT` binding), A.6 D (`DeliveryStore.replay`, only on `replayed = true`), J (idempotent-repeat test). |
| #18 JWKS behaviour not achievable as written | minor | FIXED | A.2 H.2 (Nimbus `JWKSourceBuilder` with cache, rate limit, outage tolerance via `NimbusJwtDecoder.withJwkSource`, verified "since 7.0"; no `RestTemplate`), §8 keys, A.1 H.5 corrected, J (deterministic outage tests). |
| #19 unknown-JSON-property rule wrong | minor | FIXED | A.3 F and I: unknown properties ignored like the machine API; `additionalProperties: false` removed; body-injection test. |
| #20 `bootstrap-admin` procedure would fail | minor | FIXED | A.1 H.3 (stop, run with `--optimized --config-file`, start). |
| #21 `cache` build option; `kcadm.sh` config file | minor | FIXED | A.1 D (`KC_CACHE=local` in the builder, `--config /tmp/kcadm.config` on every call), G.1 VERIFY item. |
| #22 Keycloak site lacks header and log hardening | minor | FIXED | §5.3 and A.1 D/G.2 (shared `snippets/edge-hardening.caddy`, HSTS `includeSubDomains`, callback `code`/`state` redaction on the dashboard site), J smoke checks. |
| #23 `keycloak.conf` value escaping | minor | FIXED | A.1 G.4 (`[A-Za-z0-9]`, ≥ 32, refusal and static check), E note, J fixture. |
| #24 429 documented before A.8; evidence machinery | minor | FIXED | A.2 F (per-scheme proof map, `OpenApiContract.expect` for console proofs); 429 removed from A.3 to A.7; A.6 contract rule; A.8 console 429 proof and ADR-029 amendment. |
| #25 audit rows can reference another organization's project | minor | FIXED | A.3 E (`uq_projects_organization_id` in its own migration, composite FK), J, M.12; ADR-031 summary. |
| #26 self-change table missing | minor | FIXED | §6.2 self rule and 4 × 5 table; A.3 J (`RoleChangePolicyTest` restates it). |
| #27 Testcontainers wiring underspecified | minor | FIXED | A.1 J (host-port exposure for PostgreSQL, fixed issuer `http://localhost:18180` with backchannel calls at `127.0.0.1` (corrected in round 2, R2-3), `e2eTest` task within `check`). |
| #28 local stack underspecified | minor | FIXED | A.1 D (`KC_HOSTNAME`, backchannel-dynamic, shell init script, ensure script for existing volumes, local port 3001). |
| #29 `REQUIRES_NEW` charge doubles connections | minor | FIXED | A.8 D (sequential charge committed before the accept transaction), A.4 H.3 note, J and M.5. |
| #30 console `Cache-Control` and default headers ambiguous | minor | FIXED | A.2 H.1 (cache-control writer disabled, `StaticHeadersWriter` for `no-store`, remaining default headers listed), J, M.14. |
| #31 step format and gates | minor | FIXED | Section 9 intro; "Alternatives rejected" lines in A.1, A.2, A.3, A.5, A.7; completion gate in every step A.1 to A.9. |
| #32 Phase 9 implementers will not find the scenarios | minor | FIXED | §2 Phase 9 row; A.9 D (dated pointers in `docs/testing.md` and `README.md`), M.6. |
| #33 ADR rule contradicts pre-assignment | minor | FIXED | §0, §2 ADR row, §11 (fixed numbers, gaps allowed, out-of-order appends, amendment paragraphs); "next free number" sentence deleted. |
| #34 runbook count is a guess | minor | FIXED | A.1 D and M.11 ("+2 on whatever R8.6 leaves"; 21 plus `README.md` on `remediation/phase8` at the time of writing). |
| #35 memory sum wrong | nit | FIXED | §5.10 (about 6.5 GiB, arithmetic shown), Q-A05. |
| #36 fully-qualified name in the spec | nit | FIXED | A.2 D (`ConsoleAuthenticationEntryPoint` imports Spring Security's `AuthenticationEntryPoint`). |
| #37 console bodies buffered before authentication | nit | FIXED | A.2 H.1 and ADR-029 consequences. |
| #38 `DELETE /v1/console/me` requires a verified email | nit | FIXED | §6.3, A.7 F (`@AllowUnverifiedEmail`), A.2 H.5 (validator allows it on two handlers only), A.7 J. |
| #39 default `admin-cli` direct grants | nit | FIXED | A.1 D (`configure-realm.sh`), H.2, realm-check rule and test. |
| #40 review wording disagrees | nit | FIXED | A.1, A.4, A.7 headers and §14 use "recommended, not required"; A.6 and A.8 "not required". |

Cross-plan alignment made in the same round (requested by the coordinator and the companion plans' fix rounds): D-B04 citation (§2); ADR owner and amendment entries and the ADR-033/035/037 summaries (§11, including D-B13 late spend cap and D-B14 outstanding-balance rule and default spend cap from `docs/BILLING_PLAN.md`, as revised in round 2); `checkout-start` and the other Phase B action quotas (A.8); `pendingSubscription {status, startAt} | null` in `BillingAccount` (§6.3); billing lock order and deactivation guard (A.3 E, A.7 H.3); `Referrer-Policy: same-origin` on the dashboard (§5.3, §5.5); post-logout URI `/signed-out` (§5.4, A.1 H.2); local dashboard port 3001 and `HOOKRELAY_DASHBOARD_BASE_URL` unchanged (§8, A.1, A.4); replay statuses (delivery replay 202 new cycle / 200 idempotent repeat; event ingestion repeats 202 with `Idempotent-Replayed: true`, A.5 H.5, A.6).

### Round 2

Disposition of the round-2 re-review (`APPROVE`; 0 blocker, 0 major, 6 minor, 5 nit). Each claim was verified first: the Nimbus constraints against the Connect2id source on `master` (`JWKSourceBuilder.build()` throws unless the cache TTL exceeds the rate-limit interval; `RateLimitedJWKSetSource` allows two invocations per period; `refreshAhead` defaults to `true`) — `backend/gradle.lockfile` does not yet contain `nimbus-jose-jwt`, because Spring Security enters only with A.2, so the resolved version is re-checked there; the PostgreSQL row-lock conflict table (`FOR KEY SHARE` conflicts with `FOR UPDATE` only, not with `FOR NO KEY UPDATE`); Caddy's rule that snippets are defined at the top level; `StaticDnsResolver implements DnsResolver` and the absence of any `InetAddressResolverProvider` in `backend/src`; `remediation/phase8`'s `verify-egress.sh` helpers (`reach`, `probe_from`, `expect_blocked`, `expect_growth`), its Caddy image `caddy:2.11.9-alpine`, and its per-file Caddy mounts; `AdmissionPath`'s existing `ENCODED_SEPARATOR_OR_CONTROL` rejection. All eleven findings are FIXED; none was judged NOT-A-DEFECT.

| Finding | Severity | Disposition | Where fixed / note |
|---|---|---|---|
| R2-1 bean-name test contradicts always-on beans | minor | FIXED | A.2 D: always-on beans renamed `auth/RequestContextCleanupFilter` (in `auth`, not `common`, because it clears `auth.TenantContext`) and `config/PathRejectedRequestHandler`; `ConsoleBeansConditionalTest` has an explicit one-entry allowlist (`ConsoleProperties`); names updated in D-A17, Section 5.6, H.1, J and the round-1 table. |
| R2-2 JWKS settings break `JWKSourceBuilder.build()`; fetch bound | minor | FIXED | Section 8 ranges and the cross-field rule `jwksMinRefetchInterval < jwksCacheTtl` (binding), production minimums through CFG-AUTH-OIDC; A.2 D (`ConsoleProperties`), H.2 (two fetches per interval, `refreshAheadCache(false)`), J (valid test pair TTL 2 s / interval 1 s, renamed flood test, binding and guard tests), M.5, ADR-029 text. |
| R2-3 `StaticDnsResolver` is not a JDK resolver | minor | FIXED | A.1 J: `KC_HOSTNAME=http://localhost:18180`, backchannel calls at `http://127.0.0.1:18180`, no DNS override; A.9 D wiring; round-1 row #27 corrected. |
| R2-4 `verify-egress.sh` checks name missing tools | minor | FIXED | A.1 G.3: existing `reach()` from the backend, busybox `wget` from Caddy, `probe_from` from `172.30.0.99` with `expect_blocked`/`expect_growth edge_denied`, and an explicit Caddy → `:9000` timeout check for an allowlisted source. |
| R2-5 Caddy snippet structure invalid and not mounted | minor | FIXED | Section 5.3 and A.1 D/G.2: `snippets/edge-hardening.caddy` imported once at the top level by absolute path, three snippets `(edge-headers)`, `(edge-proxy-headers)`, `(edge-log)` (names aligned with `docs/FRONTEND_PLAN.md`); the dashboard site defines its own log block; new Compose bind mounts; `caddy validate` in the pinned image as a static check; two new fixtures. |
| R2-6 `FOR UPDATE` blocks foreign-key checks | minor | FIXED | Section 5.6 "Row-lock mode": `organizations`, `projects` and `users` rows locked `FOR NO KEY UPDATE` everywhere (A.3 E trigger `PERFORM`, A.3 H.1/H.2, A.4 H.1/H.3, A.5 H.1/H.3, A.6 listeners, A.7 H.1/H.3, `ConsoleMutationGuard`, ADR-030 lock order); membership and invitation rows, which are deleted or unreferenced, keep `FOR UPDATE`. The user row is included beyond the reviewer's list because the A.8 limiter and audit inserts reference it. Billing order: organization `FOR NO KEY UPDATE`, then `billing_accounts FOR NO KEY UPDATE`. |
| R2-7 section order | nit | FIXED | Section 5.11 moved to the end of Section 5. |
| R2-8 fixture count | nit | FIXED | A.1 M.3: twelve violation fixtures (ten from round 1 plus the two snippet/mount fixtures of R2-5) and the compliant fixture. |
| R2-9 first-statement and charging rules | nit | FIXED | Section 5.6 "Combined order, including quotas" (limit row, then user row, then organization row); A.8 D and the "Charging rule" note: `invitation-accept` and `checkout-start` are charge-on-attempt (own statement before the transaction), all other actions charge-on-success. |
| R2-10 encoded-slash wording | nit | FIXED | §1.3 and D-A16 list only what changes (`;` path parameters and `%25`); forms `AdmissionPath` already rejects are named as unchanged; A.2 F gains a `%25` test. |
| R2-11 canonical-path check vs identical problem bodies | nit | FIXED | A.6 H documents the exception for percent-encoded path variables; A.6 J pins it. |

Cross-plan alignment in round 2: ADR-033 summary in Section 11 follows the revised D-B14 (outstanding overage only, credit ceiling 2 × monthly fee, reason `OUTSTANDING_BALANCE`, default spend cap 2 × monthly fee for new paid accounts; reason vocabulary `USAGE_CAP`, `SPEND_CAP`, `OUTSTANDING_BALANCE`); Caddy snippet file and names as in `docs/FRONTEND_PLAN.md`; `FOR NO KEY UPDATE` lock mode and the combined order as in `docs/BILLING_PLAN.md`.

### Round 3

Disposition of the round-3 re-review (`APPROVE`; 0 blocker, 0 major, 1 minor, 4 nit). Verified first: AUTH A.8 already limited charge-on-attempt to `invitation-accept` and `checkout-start` (R3-1 concerned BILLING's text; the orchestrator confirmed AUTH A.8 as the reference); the PostgreSQL explicit-locking documentation states that an `UPDATE` changing a column of a non-partial, non-expression unique index takes `FOR UPDATE`, and V1's `UNIQUE (organization_id, name, environment)` on `projects` covers `name`; `console_action_limits.subject_id` has no foreign key (A.8 E) while `console_request_limits.user_id` does. All five items are FIXED; none was judged NOT-A-DEFECT.

| Finding | Severity | Disposition | Where fixed / note |
|---|---|---|---|
| R3-1 charging rule contradicted by BILLING | minor | FIXED (AUTH side) | Section 5.6 "Combined order" and A.8 (Phase B actions paragraph and "Charging rule") now name every action: only `invitation-accept` and `checkout-start` are charged before the transaction; `spend-cap-change`, `trial-start`, `subscription-cancel`, `plan-change` and all other actions are charged inside the transaction on success. `docs/BILLING_PLAN.md` is aligned to this in its own round. |
| R3-2 "never `FOR UPDATE`" untrue for a project rename | nit | FIXED | Section 5.6 "Row-lock mode": explicit locks are `FOR NO KEY UPDATE`; the project rename takes `FOR UPDATE` implicitly (unique index on `name`), briefly blocking that project's foreign-key checks; accepted and kept short. |
| R3-3 outage tolerance "0 = off" | nit | FIXED | Section 8: range 1 min to 6 h, always on, 0 rejected (the zero case would enable the wrapper with a zero time-to-live); `ConsolePropertiesTest` zero case. |
| R3-4 where the rotation quota is charged on the console mirror | nit | FIXED | A.6 D: `beforeMutation(projectId, EndpointMutation kind)`; for `ROTATE_SECRET` the console listener charges `endpoint-secret-rotate` inside `EndpointService`'s transaction before the organization lock; machine rotations skip it. A.8 D and J (console at quota → 429, machine not charged, failed rotation not charged). |
| R3-5 rationale for the user-row lock mode | nit | FIXED | A.3 H.1 names the request limiter's `console_request_limits.user_id`, membership and audit inserts; notes that `console_action_limits.subject_id` has no foreign key. |

Billing changes reflected where AUTH mentions them: the spend-cap reset form `{"source": "DEFAULT"}` (A.8) and the automatic reissue of an expired unpaid overage invoice with `liftable: false` plus an alert when the reissue fails (Section 11, ADR-033 summary).

### Round 4 (CodeRabbit PR #36)

| Finding | Severity | Disposition | Where |
|---|---|---|---|
| P1 | minor | FIXED | D-A18, Q-A15, TB-3/4/6, A.2 H.2, A.7 H.2; F.2 |
| P2 | major | FIXED | A.3 E/J/M, ADR-030 (superseded by Round 5: repaired dollar-quote terminator) |
| P3 | minor | FIXED | A.4 F/H.1/H.2/J/M, ADR-030 |
| P4 | major | FIXED | A.5 J, migration concurrency sequence |
| P5 | minor | FIXED | A.7 B, section 10, summary table |
| P6 | minor | FIXED | A.4 F; A.7 H.1/J/K/M, ADR-032 |
| P7 | major | FIXED | A.3 H.7; A.7 H.3/J/K/M, Q-A16, ADR-032 |
| P8 | minor | FIXED | A.8 B, section 10, summary table |
| P9 | major (review body) | FIXED | A.4 H.3/J/M; A.7 H.1/J/M, ADR-030/032 |

### Round 5 (CodeRabbit PR #36, second review)

| Finding | Severity | Disposition | Where or why |
|---|---|---|---|
| R1 | major | FIXED | A.3 E: matching dollar-quote delimiter. |
| R2 | minor | FIXED | A.4 F/H.1/J/M: replacement authorization and net pending count. |
| R3 | minor | FIXED | A.3 lock order, A.4 E/F/H.1/J/M, A.7 H.1/J/M, ADR-032, Q-A17. (superseded by Round 6: E1/S1/S5/S6 removed permanent address suppression, HMAC secret and Q-A17, gated cross-org revocation and deletion-window blocking on `email_verified = true`, and switched the deletion-window advisory lock to SHA-256.) |
| R4 | follow-up | FIXED | D-A18 accepted, Q-A15 decided. |

### Round 6 (CodeRabbit PR #36, third review)

| Finding | Severity | Disposition | Where or why |
|---|---|---|---|
| S1 | major (security) | FIXED | Decision E1: dropped `invitation_address_suppressions`, its HMAC secret and Q-A17; §5.6, §5.9 (`invitation-address-unavailable`), A.3 E/ADR-030, A.4 E/F/G/H.1/J/K/M (SHA-256 deletion-window advisory lock; block only while verified user is `DELETION_PENDING`, allow invites again after finalization), A.7 H.1/J/K/M and ADR-032 (cross-organization revocation and deletion-window lock gated on `email_verified = true` under the user-row lock); A.1 H.2/M/§15 (changed email unverified until confirmed, VERIFY AT IMPLEMENTATION with Keycloak Server Administration Guide URL). (superseded by Round 7: A.1 H.2/M/§15 aligned to Keycloak 26.8.2 `UPDATE_EMAIL` pending-email flow, and A.2/A.7 add `email_claims_iat` monotonic provisioning plus live Keycloak `getUser` confirmation before deletion-time cross-organization revocation.) |
| S5 | follow-up | FIXED | Named concurrent invite creation and deletion tests in both A.4 J (`givenConcurrentInviteCreationDuringDeletionPending_whenSerializedOnAddressLock_thenWaitsAndRejects409`) and A.7 J (`givenConcurrentInviteCreationDuringDeletion_whenSerializedOnAddressLockAndFinalized_thenNoOpenInvitationRemainsAndPostFinalizationInviteSucceeds`) using the SHA-256 normalized-address advisory lock. |
| S6 | major (review body) | FIXED | Addressed by Decision E1 (permanent suppression table, HMAC digest/secret and Q-A17 removed; post-finalization invitations allowed again). |

### Round 7 (CodeRabbit PR #36, fourth review)

| Finding | Severity | Disposition | Where or why |
|---|---|---|---|
| Stale token restoring previous verified email before deletion (`4797539951` + review body) | minor (security) | FIXED | Glossary (`iat`), §5.9 (`email-not-verified`), A.2 D/E/H.2/H.3/H.5/J/M (`email_claims_iat` on `users`, non-null `iat` claim check, monotonic claim upsert guard, `ConsoleUserInterceptor` checks resolved authoritative `email_verified`), A.7 H.1/H.2/J/K(ADR-032)/M.7 (`KeycloakAdminClient.getUser` outside transactions verifies live Keycloak `(email, emailVerified)` ownership before cross-organization revocation or `DELETION_PENDING` blocking; unreachable Keycloak defers verification/revocation to `UserOffboardingJob` pre-delete `getUser`), §11 ADR-029/ADR-032 summaries, plus regression tests in A.2 J and A.7 J. (superseded by Round 8: A.2 H.3 advances `email_claims_iat` even when newer tokens carry matching claims and breaks equal-`iat` conflicts via live Keycloak lookup/fail-closed `email_verified = FALSE`, and A.7 H.1 persists `deletion_email_confirmed` + pre-delete revocation before calling `deleteUser`.) |
| Keycloak `UPDATE_EMAIL` pending-email flow (`4797566395` on `4797053315`) | minor | FIXED | A.1 H.2, A.1 M.15 and §15: aligned with Keycloak 26.8.2 `UPDATE_EMAIL` + `verifyEmail: true` behaviour (existing verified email stays unchanged while the replacement address is pending confirmation and switches only after verification), keeping the `VERIFY AT IMPLEMENTATION` check against the Keycloak Server Administration Guide. |

### Round 8 (CodeRabbit PR #36, fifth review)

| Finding | Severity | Disposition | Where or why |
|---|---|---|---|
| Persist verified ownership before `deleteUser` (`4797886715` / `PRRT_kwDOVvasLc6_nvUd` + Arch #1) | major | FIXED | A.2 D/E (`users.deletion_email_confirmed` + `ck_users_deletion`), A.4 H.1 (`deletion_email_confirmed = TRUE` on pending block), A.7 C/H.1/J/K(ADR-032)/M.7, §11: `UserOffboardingJob` now persists live Keycloak ownership (`deletion_email_confirmed = TRUE`) and executes cross-organization revocation in a pre-delete transaction *before* calling `deleteUser`, so post-delete `404` retries or concurrent workers retain confirmed ownership until `DELETED` commits; added crash-before-Tx-2 regression test in A.7 J. |
| Advance watermark on matching newer claims (`4797886687` / `PRRT_kwDOVvasLc6_nvUH`) | minor | FIXED | A.2 H.3/J/M.15, §11 ADR-029: zero-write fast path now requires `principal.issuedAt() <= row.emailClaimsIat()`, so matching newer tokens still advance `email_claims_iat` monotonically (`GREATEST`), and added `givenAtoBtoATokenSequence_whenDelayedBTokenReplayedAfterMatchingNewerAToken_thenWatermarkAdvancedAndClaimsNotRegressed` in A.2 J. |
| Resolve conflicting claims with equal `iat` (`4797886699` / `PRRT_kwDOVvasLc6_nvUR`) | minor | FIXED | A.2 D/E (`email_claims_conflicted`)/H.3/H.6 (`TestOidcProvider` `/userinfo`)/J/K(ADR-029)/M.15, A.7 D, §11, §15 (`VERIFY AT IMPLEMENTATION`): same-second conflicting claims resolve outside transactions via `AuthoritativeUserClaimsLookup` (OIDC `/userinfo` in A.2; `KeycloakAdminClient.getUser` in A.7) or fail closed (`email_verified = FALSE`, `email_claims_conflicted = TRUE`) if unreachable; normal requests still make zero Keycloak calls. |
| Address release race between `getUser` and Tx 1 (`c260facfe0a7506e012cff00`) | minor (review body) | FIXED | A.7 H.1, A.7 N, ADR-032, §13 `R-A8`: explicitly recorded as an accepted residual risk (network calls are forbidden inside DB transactions per `AGENTS.md` rule 9, sole-owner 409 checks prevent disabling Keycloak before Tx 1, zero data or access leaks, and affected orgs can re-issue invitations immediately after finalization). |
