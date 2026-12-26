# HookRelay — Transactional Email Plan (backend-owned email: invitations, reminders, security notifications; Resend HTTPS API)

**Plan date:** 2026-12-12 · **Revised:** 2026-12-12 (independent review APPROVE WITH CHANGES, findings H1 to H4, M1 to M8, L1 to L11 applied; maintainer requirements R1 to R11 of 2026-12-12 applied, D-E34 to D-E44; maintainer decisions of 2026-12-12 on the shared Resend team and the sending domains applied, D-E58 to D-E62; see the Appendix) · **Baseline:** `main` @ `e30ea851` (Phase A and F.1 to F.9 merged; latest Flyway migration V35) · **Status:** open questions Q-E01 to Q-E06 answered by the maintainer on 2026-12-12, each with the recommended option (Section 21); milestones E1 to E6 implemented (2026-12-12, one feature pull request, ADR-041); E7 verified on `hr-staging` and `hr-beta` (`v0.4.1`, `2026-12-14` to `2026-12-26`; recorded in [`verification/email-staging.md`](verification/email-staging.md), with non-blocking gaps listed under NOT VERIFIED) · **Nature:** engineering execution plan; it changes no code. Milestones E1 to E6 are implemented as **one feature pull request** against `main` (maintainer decision D-E06) by a coding agent that reads this document, `AGENTS.md`, [`AUTH_PLAN.md`](AUTH_PLAN.md) and the files each milestone names. E7, the operator's staging verification under the procedure of Section 18, was completed from `2026-12-14` to `2026-12-26` and recorded in [`verification/email-staging.md`](verification/email-staging.md).

**Companion plans.** [`AUTH_PLAN.md`](AUTH_PLAN.md) owns the architecture, trust boundaries, roles and permissions (Section 6), the console API conventions, the lock order (Section 5.6), the typed problem URNs (Section 5.9), the audit log (ADR-031) and the invitation design (step A.4, decision D-A11, open question Q-A03). [`FRONTEND_PLAN.md`](FRONTEND_PLAN.md) owns the dashboard's invitation pages (step F.4). [`BILLING_PLAN.md`](BILLING_PLAN.md) step B.4 plans its own email path for billing notifications; question Q-E05 recommends that B.4 reuse this subsystem instead. This document does not repeat those plans; it references them by section and step ID.

**Conventions.** As [`AUTH_PLAN.md`](AUTH_PLAN.md) Section 0: milestone IDs `E<n>`; decisions `D-E<nn>`, open questions `Q-E<nn>`; migrations `V<next>__<name>.sql` with `SET LOCAL lock_timeout = '5s'` and the "Locks taken / Populated-table safety / Rollback" header (ADR-027); BDD test names `givenX_whenY_thenZ`; unit tests with `@ExtendWith(MockitoExtension.class)`; integration tests extend `AbstractHookRelayIntegrationTest` and take containers from `SharedContainers`; no wall-clock sleeps (an injected `MutableClock`, bounded polling with `Poll` or Awaitility conditions); *red first* where marked; **PROPOSED** marks a default the maintainer approves or changes in review; **VERIFY AT IMPLEMENTATION** marks an external fact that could not be confirmed while writing, with the exact check and the official URL. Wording follows AGENTS.md section 16: nothing here is claimed to be "secure", "exactly once" or "production-ready".

**Production-guard rule labels.** Rules added by this plan carry the labels `CFG-EMAIL-EXPLICIT`, `CFG-EMAIL-PROVIDER`, `CFG-EMAIL-RESEND`, `CFG-EMAIL-CONSOLE` and `CFG-EMAIL-BUDGET`. `ProductionConfigurationGuard` uses CFG-01 to CFG-17 on `main`; each label takes the next free number when E2 is implemented (CFG-18 onward at the time of writing, unless a billing step lands first); as implemented, `CFG-EMAIL-EXPLICIT` is CFG-18, `CFG-EMAIL-PROVIDER` CFG-19, `CFG-EMAIL-RESEND` CFG-20, `CFG-EMAIL-CONSOLE` CFG-21 and `CFG-EMAIL-BUDGET` (review M2 of the deployment) CFG-22. The number is written into the guard and `docs/configuration.md`; test names use the label, never a number.

**ADR numbers.** ADR-028 to ADR-038 are fixed by the three product plans, ADR-039 by [`DEVELOPER_DOCS_PLAN.md`](DEVELOPER_DOCS_PLAN.md) and ADR-040 by the monitoring-stack branch (D-E50). This plan writes **ADR-041** and amends ADR-030 (invitations) and ADR-010 (master-key use) with dated "Amendment (step E.n)" paragraphs.

**Coordination.** The monitoring-stack branch and the restore branch also edit `deploy/compose.prod.yml`, `deploy/bin/render-secrets.sh` and the nftables policy. This plan therefore keeps the deploy wiring minimal and additive: one environment line and one comment in `compose.prod.yml`, a new overlay file `deploy/compose.email.yml` (the pattern of `compose.smtp.yml`), one optional store name and one format case in `render-secrets.sh`, and a comment-only change to `deploy/egress/hookrelay-egress.nft` (Section 12.4). Whichever branch merges second rebases. Two CI jobs start the stack under the `prod` profile with the console enabled and are therefore affected by `CFG-EMAIL-CONSOLE`: the dashboard e2e (`scripts/verify-dashboard-e2e.py`) and the live topology check (`scripts/verify-compose-prod.py --live`, the `image-topology` step of `verify.yml`); both get the generated fake-Resend override of Section 18, E3, and `deploy/compose.smoke.yml` is not changed.

---

## Contents

1. Context
2. Ownership
3. Decision log
4. What the code shows today
5. Architecture
6. Data model
7. State machine, retry and idempotency
8. Template catalogue
9. Secret handling
10. API and UI changes
11. Configuration
12. Deploy wiring
13. Observability, alerts and runbooks
14. Retention and erasure
15. Abuse limits
16. Threat model
17. Resend facts (verified and to verify)
18. Milestones E1 to E7
19. Commit split
20. Risks
21. Open questions for the maintainer
22. Out of scope
23. Dependency admission
24. Estimate summary

Appendix: Review disposition

---

## 1. Context

Phase A shipped invitations as single-use, email-bound, expiring links that the backend returns **once to the inviter** (decision D-A11; `CreatedInvitationResponse.acceptUrl`); the inviter copies the link and sends it by other means. Email delivery was deferred by question Q-A03. Keycloak has no SMTP on the beta (`KEYCLOAK_SMTP_ENABLED=false`), so verification and password reset mails do not go out either.

On 2026-12-12 the maintainer decided:

- Keycloak keeps email verification and password reset, sent over Resend SMTP in a **separate** pull request.
- The backend owns every other transactional email: organization invitations, invitation reminders, API key created, API key revoked, endpoint signing secret rotated, and account/security notifications.
- The provider is **Resend over its HTTPS API** (TCP 443), not SMTP, behind a provider-agnostic port.
- Invitations stop returning the link to the creator and **email the invitee** instead.
- All email delivery is asynchronous. The work ships as one feature PR.

The goal is a reusable transactional email subsystem — a durable queue, a provider port, a template layer, encrypted content at rest, retention, limits, metrics and alerts — that later steps (billing notifications, step B.4) can use unchanged.

---

## 2. Ownership

| Email | Sender | Transport | Owner of the change |
|---|---|---|---|
| Email verification, password reset, Keycloak's own account mails | Keycloak | Resend **SMTP** (`kc-egress`, port 465 only since AUTH_PLAN D-A25; `deploy/compose.smtp.yml`) | separate Keycloak SMTP PR (out of scope, Section 22) |
| Organization invitation | backend | Resend **HTTPS API** (`hr-egress`, TCP 443) | this plan, E3 |
| Invitation reminder | backend | Resend HTTPS API | this plan, E3 |
| API key created | backend | Resend HTTPS API | this plan, E4 |
| API key revoked | backend | Resend HTTPS API | this plan, E4 |
| Endpoint signing secret rotated | backend | Resend HTTPS API | this plan, E4 |
| Account and security notifications (member joined, role changed, member removed or left, organization deactivated, account deletion) | backend | Resend HTTPS API | this plan, E4 (exact set in Section 8) |
| Billing notifications (trial, caps, payment) | backend | this subsystem (recommended, Q-E05) | `docs/BILLING_PLAN.md` B.4 |
| Monitoring alerts (Alertmanager email) | Alertmanager | its own SMTP route, over the same Resend team (D-E58) | monitoring-stack branch (out of scope) |

Recommendation recorded for the Keycloak PR: use a **separate** Resend API key (its SMTP password) from the backend's key, so either can be revoked without stopping the other (Section 16, T1). All three senders use **one Resend team** for every environment (D-E58): its rate limit and quotas are shared, so each environment's backend budget is a share (D-E60) and a 429 is shared backpressure (D-E61); the monitoring branch keeps Alertmanager's mail within its expected share (grouping, a repeat interval of at least 4 h).

---

## 3. Decision log

"Maintainer" decisions are the maintainer's of 2026-12-12 and are binding. Rows marked **APPROVED 2026-12-12** were settled by the maintainer's answers to Q-E01 to Q-E06 on that date (Section 21) and are binding as well. "Lead" decisions follow the architectural direction given by the lead for this plan, "plan" and "review" decisions are made here; all three become binding when the maintainer approves the plan and are marked **PROPOSED**. Rows marked **Confirmed by the maintainer, 2026-12-13** or **Confirmed by the maintainer, 2026-12-14** were confirmed on that date and are binding. Where this plan deviates from the lead's direction, the row says so and why.

| ID | Source | Decision |
|---|---|---|
| D-E01 | maintainer | Ownership as Section 2. Keycloak's verification and reset mails are a separate PR over Resend SMTP. |
| D-E02 | maintainer | Resend over its HTTPS API (`https://api.resend.com`, TCP 443), not SMTP. The core is provider-agnostic: an `EmailSender` port; every Resend-specific class lives under `com.hookrelay.notification.infrastructure.resend`. |
| D-E03 | maintainer | Every email has an HTML part and a plain-text part. The subsystem is reusable, not a one-off integration. |
| D-E04 | maintainer | Staging uses a separate Resend API key for the backend, stored in the SOPS store `hookrelay.staging.enc.yaml` under the name `resend-api-key`, delivered through `render-secrets.sh`, a Compose file secret and Spring's configtree. Sending domains: `notify.staging.hook-relay.dev` (staging), `notify.hook-relay.dev` (production; for the beta superseded by D-E59: `notify.beta.hook-relay.dev`). The repository keeps `example.com` placeholders in configuration examples (D-A14's rule). |
| D-E05 | maintainer | Deliberate product change: creating an invitation emails the invitee and no longer returns the accept link to the creator. |
| D-E06 | maintainer | All email delivery is asynchronous. Milestones E1 to E7; E1 to E6 ship as one feature PR against `main`. |
| D-E07 | lead, **Confirmed by the maintainer, 2026-12-13** | A durable email outbox in PostgreSQL (`email_messages`, migration V36). The business action inserts the message row in the same transaction as its state change. One bounded scheduler loop claims due rows with `FOR UPDATE SKIP LOCKED` and a lease (the `OutboxStore` idiom), sends outside any transaction and records the outcome in a short fenced transaction. No RabbitMQ: email volume is low and the database queue gives durability without a new exchange, queue or DLQ topology. No generic job framework. |
| D-E08 | lead, **APPROVED 2026-12-12** (Q-E06; rule restated by review H4) | At-least-once delivery with provider idempotency: every request carries `Idempotency-Key: <message UUID>`; Resend keeps a key for 24 hours (verified, Section 17). **Exact rule:** `expires_at = min(first_due + max-age, kind deadline)`, where `first_due` is the `available_at` written at enqueue (so a 72 h reminder's age runs from its due time, not its creation) and `max-age` ≤ 23 h. Every provider request of a message happens at or after its first request `t1 ≥ first_due` and before `expires_at ≤ first_due + 23 h ≤ t1 + 23 h`, so every retry falls inside the 24 h key window of the first request, whether Resend measures it from the first or the latest use. The rendered request is frozen at enqueue (D-E11), so every attempt sends a byte-identical body. Duplicates remain possible (Section 7.4). The provider's message ID is recorded. |
| D-E09 | lead, **APPROVED 2026-12-12** (Q-E06; revised by review H4, M1) | Retry classification of Section 7.3. Connection errors, timeouts, 408, 5xx and an oversized non-2xx answer are retryable *counted* failures; 429 `rate_limit_exceeded`, 409 `concurrent_idempotent_requests`, quota 429s, lease-budget releases and pause releases are retryable and **not counted**. Other 4xx are permanent, except 401/403 key and domain problems, which release the message unchanged and pause the instance's loop (escalating 5, 10, 20, 30 min) with an alert. **`max-age` (23 h) is the governing bound**; `max-attempts` (40) is only a safety stop above what the backoff can reach within `max-age`. Exponential backoff with ±50 % jitter on the counted failures, then terminal `FAILED`. |
| D-E10 | lead, **Confirmed by the maintainer, 2026-12-13** | Explicit state machine `PENDING → SENDING → SENT \| RETRY_SCHEDULED \| FAILED \| CANCELLED`, with `RETRY_SCHEDULED → SENDING` and cancellation from the waiting states (Section 7.1). Legal transitions are enforced by the SQL of each statement (fenced on state and lease owner), documented in the enum and tested. Every statement that would move a row back to waiting checks `expires_at` first and fails an expired row instead (review H1). |
| D-E11 | lead, **Confirmed by the maintainer, 2026-12-13**, deviation | The lead suggested encrypting the *sensitive template parameters*. This plan renders the whole message **at enqueue** (pure CPU) and stores the rendered envelope (from, reply-to, recipient, subject, text, HTML, tags) encrypted with AES-256-GCM under the existing master keyring and a **new** AAD domain `hookrelay.notification.email-content`, bound to the message ID (Section 9). Reasons: (1) every attempt sends a byte-identical body, which keeps Resend's idempotency effective across redeploys and configuration changes (D-E08); (2) no personal content (organization names, member addresses, key names) is stored in plain text, not only the link; (3) the worker needs no feature tables and no template code to send. The ciphertext is wiped (set to NULL) in the same statement that makes a message terminal. The existing AAD `hookrelay.endpoint.signing-secret` is not changed. Reusing the master key under a separate AAD was accepted by the review (L10). |
| D-E12 | lead, **APPROVED 2026-12-12** (Q-E06: 72 h, at least 24 h remaining) | Reminders reuse the invitation's token, stored only encrypted inside a scheduled reminder message, never in `organization_invitations` and never in plain text. Creation enqueues the invitation email (due now) and one reminder (due 72 h later, only when at least 24 h of validity would remain). A manual **resend** is the existing re-invitation (same address and role), which revokes the open invitation and issues a new token (A.4 H.1); the earlier links stop working. Token rotation on the automatic reminder was rejected (Section 9.3). |
| D-E13 | lead, **Confirmed by the maintainer, 2026-12-13** (revised by review M7, M8) | Two layers stop a mail whose reason has gone. (1) **Transactional cancellation**: every path that closes an invitation (revoke, replace, accept, deactivate, creator removal or demotion, account deletion's sweeps) and offboarding's transaction 2 cancel the subject's waiting messages in the same transaction (Section 8.4). (2) **Send-time check** as the backstop, through a narrow port (`EmailSendPolicy`, declared in `notification`, implemented in `organization`) after the claim and before the provider call; it also covers operator SQL from `docs/identity-operations.md`. The port's default **refuses** invitation kinds, and start-up fails when the console is enabled without the `organization` implementation (fail closed). |
| D-E14 | lead, **APPROVED 2026-12-12** (Q-E02) | Recipients are derived server-side, never from a request: security notifications go to the organization's owners and admins (the roles holding `MEMBER_MANAGE`, `API_KEY_MANAGE` and `ENDPOINT_WRITE`), plus the acting user and the affected user where Section 8 says so. Only users with `status = 'ACTIVE'`, `email_verified = true` and `email_claims_conflicted = false` receive mail (invitations go to the invited address, which by nature is not yet a verified user). One message per recipient; recipients never see each other's addresses. At most 25 recipients per event (approved with Q-E02; owners first, then admins, by membership age). |
| D-E15 | lead, **APPROVED 2026-12-12** (Q-E02) | Catalogue v1 of Section 8: **11 kinds** from actions that exist in the code. No marketing content, no tracking pixels, no click tracking, no unsubscribe link (mandatory transactional mail; `List-Unsubscribe` is not sent). |
| D-E16 | lead, **Confirmed by the maintainer, 2026-12-13**, deviation | Content safety of Section 8.3: HTML-escape every interpolated value; sanitize single-line values (subjects) of CR, LF, control, format and bidi characters; links only absolute to the dashboard origin; no secret except the invitation link; API key mails show the key's prefix and name only. Templates are JDK-only (text blocks and a strict placeholder renderer); no template engine. The product name is one property (`hookrelay.notification.email.product-name`). **Deviation:** the lead listed a dashboard base URL inside `hookrelay.notification.email.*`; this plan uses the existing `hookrelay.console.dashboard-base-url` (CFG-15) as the only source of link origins, because two keys holding the same origin would drift. |
| D-E17 | lead, **Confirmed by the maintainer, 2026-12-13** (revised by review H3) | A dedicated `RestClient` for Resend over Apache HttpClient 5 (already a dependency, the `KeycloakAdminClient` pattern), separate from the webhook transport: fixed base URL from properties, redirects off, no proxy, no cookies, no automatic retries, connect 3 s, response 10 s, total deadline 15 s, response body at most 64 KiB, TLS verified by the JVM's default trust store (**no** per-client SSL-bundle setting: tests and the smoke stack replace the JVM trust store instead, Section 18 E3), `User-Agent: HookRelay/<version>` (Resend refuses requests without one, Section 17), `Authorization` header never logged. |
| D-E18 | lead, **Confirmed by the maintainer, 2026-12-13** | `hookrelay.notification.email.*` configuration properties (Section 11). Providers: `resend` (the only production provider) and `capture` (local profile and tests only: writes rendered messages to a directory, never logs a link). `enabled` defaults to false; while false, enqueued messages become `CANCELLED` with reason `EMAIL_DISABLED` at once and no loop runs. |
| D-E19 | lead, **APPROVED 2026-12-12** (Q-E01: fail closed) | Production fails closed: under `prod`, `enabled` must be set explicitly (`CFG-EMAIL-EXPLICIT`); `enabled=true` requires `provider=resend`, an API key from the configtree and the exact base URL `https://api.resend.com` (`CFG-EMAIL-PROVIDER`, `CFG-EMAIL-RESEND`); and a console-enabled instance requires email enabled (`CFG-EMAIL-CONSOLE`), because after E3 an invitation is otherwise undeliverable. The upgrade path for the beta is D-E28. |
| D-E20 | lead, **Confirmed by the maintainer, 2026-12-13** | Invitation API change (Section 10): `CreatedInvitation` loses `acceptUrl`; `Invitation` gains `delivery {status, updatedAt}`. The console API is internal (served only to the BFF over the `edge` network, blocked on the public host since A.2) and the BFF and backend are released and deployed together (ADR-038; an older BFF's schema requires `acceptUrl`), so this is a breaking change of the console contract only, recorded in `docs/openapi.yaml` and ADR-030's amendment; the public machine API is unchanged and needs no versioning (AGENTS.md section 11). |
| D-E21 | lead, **Confirmed by the maintainer, 2026-12-13** | Observability of Section 13: bounded-tag meters, a sampled queue gauge, alert rules with `promtool` tests (seven as implemented, Section 13.3) and a new runbook. No recipient address appears in any log line (not even masked) or metric; log lines carry the message ID, kind, organization ID and outcome. |
| D-E22 | lead, **APPROVED 2026-12-12** (Q-E06: 30 days; revised by review M5) | Retention and erasure of Section 14: terminal rows are deleted 30 days after they became terminal (rule R11); independently of retention, a deleted user's address is removed from every email row at offboarding's transaction 2 or at the row's terminal transition, whichever comes later. |
| D-E23 | lead, **APPROVED 2026-12-12** (Q-E06; revised by review M2, M3) | Abuse limits of Section 15: A.8's per-organization `invitation-create` quota, a per-inviter `invitation-email-user` quota (an authenticated subject), a per-(organization, address) cap and a higher global per-address cap counted from `email_messages` under the address advisory lock the creation already holds (no limiter row keyed by request content), and a per-organization hourly cap on security notifications counted from `email_messages` without a lock (approximate by design; over the cap the notification is not enqueued and is counted). |
| D-E24 | lead, **Confirmed by the maintainer, 2026-12-13** (worded by review L7) | No open or click tracking: Resend documents both as disabled by default per domain and configured per domain with a tracking subdomain; its send API has no per-request tracking field (verified, Section 17). The domain is created without a tracking subdomain and with tracking left off; **E7 verifies** the domain's configuration and that a received message's links are not rewritten, rather than relying on the documented default alone. |
| D-E25 | lead, **Confirmed by the maintainer, 2026-12-13** | Deploy wiring of Section 12: a new overlay `deploy/compose.email.yml` (added by `deploy.sh` when `HOOKRELAY_EMAIL_ENABLED=true`), the store name `resend-api-key` optional in `render-secrets.sh` and required by `deploy.sh` when enabled (the `keycloak-smtp-password` pattern), and no nftables rule change: `from_egress` already admits TCP 443 to public addresses only. |
| D-E26 | plan, **Confirmed by the maintainer, 2026-12-13** | ADR-041 "Transactional email: PostgreSQL email outbox, provider port, Resend HTTPS adapter, encrypted content at rest"; ADR-030 amendment (invitations delivered by email; link not returned); ADR-010 amendment (the master key also encrypts email content under a distinct AAD domain; retired-key rule of Section 9.4). |
| D-E27 | plan, **Confirmed by the maintainer, 2026-12-13**, deviation | Commit order inside the PR is E1, E2, E5, E3, E4, E6 (Section 19): invitation and security emails (E3, E4) need the durable queue and worker (E5) to exist first. The milestone numbering is kept as the maintainer gave it. |
| D-E28 | review H2, **APPROVED 2026-12-12** (Q-E01, Q-E03) | Beta upgrade: the release that ships E2 requires `HOOKRELAY_EMAIL_ENABLED` in every host's `deploy/.env.prod`. The beta sets `HOOKRELAY_EMAIL_ENABLED=false` while `HOOKRELAY_CONSOLE_ENABLED=false` (its state today), recorded in `deploy/README.md` "Upgrading" and the release notes; `deploy.sh --check` names the missing variable. Enabling the beta console later requires, together: the backend's Resend key in the beta store, the verified `notify.beta.hook-relay.dev` domain (D-E59), Resend's terms accepted for the account, data-processing agreement included (accepted through the Terms of Service; Q-E03, D-E31, completed 2026-12-13) and the Keycloak SMTP PR (A.2's verified-email rule blocks every console route until a user can verify an address; [`AUTH_PLAN.md`](AUTH_PLAN.md) A.1 B). **Amended by D-E72 (2026-12-13; Confirmed by the maintainer, 2026-12-14):** v0.3.0 enables the beta's console, so the beta upgrades to v0.4.0 with email enabled and these prerequisites done first. |
| D-E29 | review M4, **Confirmed by the maintainer, 2026-12-13** | Enqueueing a security notification never rolls back the security action: its envelopes are rendered and encrypted **before** any SQL, recipients are read with plain reads, the insert runs inside a savepoint (`PROPAGATION_NESTED`) with `ON CONFLICT (dedupe_key) DO NOTHING`, and any failure of these steps is counted and logged (no address) instead of thrown. Dedupe keys carry a per-event ID (`<KIND>:<eventId>:<recipient>`), so repeated events (a second role change, a second rotation) never collide. Invitation kinds keep failing atomically: the email is the product there. |
| D-E30 | review H4, **Confirmed by the maintainer, 2026-12-13** | Every time value of `email_messages` (`created_at`, `available_at`, `expires_at`, `locked_until`, `sent_at`, `terminal_at`) is written from an injected `Clock` (UTC) and every email statement compares with a bound `now` parameter, not the database's `now()`. This departs from the database-clock idiom of the console limiters and the outbox, deliberately: it lets tests move time (`MutableClock`) through a multi-hour outage without sleeps, and email timing needs no cross-instance precision beyond seconds (NTP on the host is assumed; documented in ADR-041). Retention R11 keeps the database clock (30-day bound). |
| D-E31 | maintainer, 2026-12-12 (Q-E03); **completed 2026-12-13** | Resend is accepted as a subprocessor. Completed by the maintainer on 2026-12-13: Resend's Terms of Service were accepted when the account was created, and the acceptance was confirmed on 2026-12-13 (the original signup time was not retrieved); Resend's data-processing agreement was reviewed and is accepted through those terms (DPA sections 1 and 12), not signed separately; Resend's published subprocessors were reviewed and accepted. Data locations: Resend processes the mail of all three notify domains in Asia Pacific (Tokyo), `ap-northeast-1`, and stores account data in the United States (Section 17); these are facts of the provider's processing, not a claim of compliance with a residency rule. The E7 prerequisite "confirm the account's acceptance" is therefore met; the privacy notice is updated before external onboarding (Q-E03). |
| D-E32 | maintainer, 2026-12-12 (Q-E04) | No break-glass mechanism to obtain an accept link when email fails. Key and provider problems do not fail queued invitations (they wait up to `max-age`); after a fix, the operator or an admin re-invites. |
| D-E33 | maintainer, 2026-12-12 (Q-E05) | Billing notifications ([`BILLING_PLAN.md`](BILLING_PLAN.md) B.4) reuse this subsystem: B.4 keeps its in-app notification rows and sends email through `EmailNotificationService` instead of its own `billing_notifications` email path and `EmailSender`; `BILLING_PLAN.md` Section 2 carries the cross-reference, and B.4 is amended when it is next revised. |
| D-E34 | maintainer, 2026-12-12 (R1) | Every limit is a `@ConfigurationProperties` setting whose default, unit and meaning are documented (Section 11), with boundary tests at limit − 1, limit and limit + 1 (Section 18). |
| D-E35 | maintainer, 2026-12-12 (R2) | A global **backend sending budget** per environment, starting at **60 emails per day** while the Resend account is on the free plan, leaving headroom for Keycloak's mails; one provider account (team quota) may be shared by staging, beta and production, so the budget is a per-environment setting and Section 7.5 documents how to split the team quota. When the budget is used up, messages are **held, not failed**, until the window resets; the absolute deadline still applies (D-E37), so a message that cannot be sent before it expires ends `FAILED` `EXPIRED`, counted. The budget is counted durably across instances from `email_messages`, never in memory only. Split across the environments of the shared Resend team: D-E58, D-E60. |
| D-E36 | maintainer, 2026-12-12 (R3) | A provider rate-limit 429 (short wait, `retry-after` honoured within bounds) is classified separately from a daily or monthly **quota exhaustion** 429 (Resend's documented `daily_quota_exceeded` and `monthly_quota_exceeded`, Section 17). Quota exhaustion holds the loop instance-wide like the auth pause: messages are released unchanged and the operator is alerted. |
| D-E37 | maintainer, 2026-12-12 (R4) | The 23 h deadline is absolute: `expires_at` is fixed at enqueue (`min(first_due + max-age, kind deadline)`) and never moved. Auth pauses, rate limits, quota holds, budget holds and concurrent-idempotency 409s never extend it; tested for each hold type. |
| D-E38 | maintainer, 2026-12-12 (R5) | Every retry reuses the same idempotency key and a byte-identical request payload; tested for attempt N against attempt 1, including the provider-relevant headers. |
| D-E39 | maintainer, 2026-12-12 (R6) | Invitation reminders count towards the recipient limits (the per-(organization, address) cap and the global per-address cap) wherever those caps are evaluated. A reminder that would exceed a cap is cancelled (D-E47). |
| D-E40 | maintainer, 2026-12-12 (R7) | Obsolete queued emails are cancelled transactionally when an invitation is revoked, replaced or accepted, or when account deletion makes them unnecessary (M5, M8); every path is covered and tested (Section 8.4). |
| D-E41 | maintainer, 2026-12-12 (R8) | Sensitive contents and invitation token material are cleared once no longer needed: on the terminal transition, on cancellation and on token rotation; for the 30-day retention only the delivery metadata of Section 14.3 is kept, each column justified; deleted users' addresses are cleared per M5. |
| D-E42 | maintainer, 2026-12-12 (R9) | Operator alerts with promtool tests and runbook entries: provider authentication failures (pause active), sustained provider unavailability, quota or budget exhaustion, abnormal queue growth or age; bounded tags only; metric names are stable because the monitoring stack (ADR-040, another branch) scrapes them (Section 13). |
| D-E43 | maintainer, 2026-12-12 (R10) | Suppressing a security email (caps, budget, no verified recipient, render or enqueue failure, cancellation) never suppresses or rolls back the underlying audit event or action; tested. |
| D-E44 | maintainer, 2026-12-12 (R11) | Provider-plan independence: no design element depends on Resend's current free-plan limits; a plan upgrade needs configuration changes only (budget, rates, windows). Provider-specific classification stays in the Resend adapter; the hold types are provider-neutral in the core (Section 7.5). |
| D-E45 | lead, **changed by the maintainer, 2026-12-12** (resolves review M1 and L6 of the E5 checkpoint) | Budget windows are the **UTC calendar day** (Resend counts its daily quota per UTC calendar day, resetting at midnight UTC, not as a rolling 24 h window, verified in Section 17, so the daily window never plans sends that Resend would refuse) and a **rolling 31-day window** for the monthly budget: the `SENT` rows whose `sent_at` lies in the 31 days before now. Every calendar month and every billing cycle lies within 31 days, so the budget never allows more than its limit in either, whichever one Resend's monthly quota follows (the lead's earlier UTC calendar month could allow twice the limit across a billing cycle that spans two calendar months, review M1). `SENT` rows are kept **at least 32 days** (the window plus a day for the clock difference between the application and the database), so retention R11 never deletes a row a budget window still counts (Section 14.1). The backends' monthly share is 1,500 per 31 days (half the free team quota), split per environment with a default of 500 (D-E60, Section 7.5). `0` turns a window off (for a paid plan without a daily quota); with email enabled the monthly window stays on, its budget greater than 0, because every Resend plan has a monthly quota (review M2 of 2026-12-12, Section 7.5). The lead's original proposal (UTC calendar month) is superseded.
| D-E46 | lead, **Accepted (maintainer, 2026-12-12)** | Ordering under a constrained budget: by kind **priority**, then oldest first (`available_at`, `created_at`) within a priority. Priority 1: `API_KEY_CREATED`, `API_KEY_REVOKED`, `ENDPOINT_SIGNING_SECRET_ROTATED`, `MEMBER_ROLE_CHANGED`, `MEMBER_REMOVED`, `ORGANIZATION_DEACTIVATED`, `ACCOUNT_DELETION_REQUESTED` (takeover and access-loss signals); 2: `INVITATION` (a user is waiting; an admin can resend); 3: `MEMBER_JOINED`, `MEMBER_LEFT`; 4: `INVITATION_REMINDER`. The priority is stored per row at enqueue. Alternative: strict oldest first, which lets a burst of invitations or reminders delay a key-compromise notice. |
| D-E47 | lead, **Accepted (maintainer, 2026-12-12)** | A reminder that would exceed a recipient cap at its send time is **cancelled** (`CANCELLED`, `last_error_code = RECIPIENT_LIMIT`, counted with reason `recipient_limit`), not deferred: the invitation email itself already reached the address, and a deferred reminder would compete with the next invitation for the same capped slots. Alternative: skip it and retry later until the invitation expires. |
| D-E48 | lead, **Accepted (maintainer, 2026-12-12)** | Quota holds: after `daily_quota_exceeded` the instance holds until the next 00:00 UTC (Resend's documented reset) plus up to 60 s of jitter; after `monthly_quota_exceeded` it re-checks every `holds.quota-recheck` (1 h), because the reset date of a billing cycle is not exposed by the API. Alternative: a fixed hold for both. |
| D-E49 | lead, **Accepted (maintainer, 2026-12-12)** | A non-2xx answer whose body is oversized or unparseable is classified by its **status**, with the error name unknown (status first, M6); an unknown-name 409 is treated as `concurrent_idempotent_requests` (retrying it is harmless under the frozen payload). This replaces the earlier row "oversized non-2xx: retryable". Alternative: retry every oversized non-2xx, which would turn an oversized 401 into repeated key failures. |
| D-E50 | lead, **Accepted (maintainer, 2026-12-12)** | This plan's ADR is **ADR-041**, because the monitoring-stack branch takes ADR-040. |
| D-E51 | lead, **Accepted (maintainer, 2026-12-12)** | `CFG-EMAIL-CONSOLE` lands in E3, together with the invitation change and the fake-Resend override of the CI stacks, not in E2: introducing it earlier would stop the live topology check and the dashboard e2e (both run the prod profile with the console enabled) before their fake exists. E2 adds the other three rules (as CFG-18 to CFG-20). `deploy.sh --check`'s matching refusal of a console-enabled host with email disabled moves to E3 with it, so the two stay identical. |
| D-E52 | lead, **Accepted (maintainer, 2026-12-12)** | (E1) The adapter accepts a recipient, sender or reply-to address only as 3 to 320 printable ASCII characters with exactly one `@` and none of `, ; < > " ( ) [ ] \ :`, so no value can carry a display name, a second address or a quoted local part into Resend's `to` field. E3 aligns invitation creation with this rule, so such an address is a 400 at the API instead of a failed enqueue. Alternative: RFC 5322 parsing, which needs a dependency or a large parser for addresses that real mailboxes almost never use. |
| D-E53 | lead, **Accepted (maintainer, 2026-12-12)** | (E1) `QuotaExhausted` has two windows, `DAY` and `MONTH`, mapped only from Resend's documented names; a 429 with another or no name is a rate limit (Section 7.3's table), so there is no `UNKNOWN` quota window and `holds.quota-recheck` applies to the monthly hold only. Alternative: an `UNKNOWN` window that holds the instance like a quota, which would turn an undocumented 429 into a loop-wide pause. |
| D-E54 | lead, **Accepted (maintainer, 2026-12-12)** | (E1) The Resend request and response bodies use a private Jackson 3 `JsonMapper` with an explicit property order instead of Boot's mapper (the "specific, tested need" exception of AGENTS.md section 3.2): R5 requires byte-identical retries across restarts and configuration changes, and a golden test pins the bytes. Alternative: Boot's mapper, whose features an unrelated configuration change could alter. |
| D-E55 | lead, **Accepted (maintainer, 2026-12-12)** | (E2) Rule CFG-07 also refuses `DEBUG` and `TRACE` for `org.apache.hc` and its child loggers in production: at those levels Apache HttpClient 5's header and wire loggers print request headers, among them `Authorization` with the Resend API key (and the Keycloak admin client's token). Alternative: rely on the default levels and the log-hygiene test only, which an operator's debug setting would bypass. **Tightened by the maintainer (2026-12-12, review L4):** the rule also refuses `DEBUG` and `TRACE` on every ancestor of a guarded logger (`org.apache`, `org`, and `root`), whose level the guarded loggers inherit, and the same applies to the JDBC rule (`org.springframework.jdbc`, `org.springframework`). |
| D-E56 | lead, **Accepted (maintainer, 2026-12-12)** | (E2) Local capture needs no bind mount: the review's premise (L2) that the local backend container is read-only was wrong (the read-only container with the 32 MB tmpfs is the frontend), so the capture files stay inside the backend container and `docs/configuration.md` shows the command that prints the newest one. Alternative: the planned bind mount of a git-ignored host directory, which puts invitation links on the developer's disk. |
| D-E57 | lead, **Accepted (maintainer, 2026-12-12)** | (E2) `environment-tag` accepts `[A-Za-z0-9_-]{1,32}`, Resend's tag alphabet, instead of `[a-z0-9-]{1,32}`: the value defaults to `HOOKRELAY_ENVIRONMENT`, which no other rule restricts, and the binding is validated even with email disabled, so the narrower rule could stop an existing host whose deployment name has a capital letter or an underscore. Alternative: the narrower alphabet. |
| D-E58 | maintainer, 2026-12-12 | **One Resend team (account) serves staging, beta and production.** Its rate limit (10 requests per second) and its daily and monthly quotas are shared by every environment and every component that sends through it: the backend, Keycloak (SMTP) and Alertmanager (SMTP). R2's backend budget of 60 per day is the backends' total across environments, split per environment (D-E60); the split stays configuration only (R11). A rate-limit 429 can be caused by another environment's or component's traffic, so the backend treats it as shared backpressure (D-E61). |
| D-E59 | maintainer, 2026-12-12 | **Sending domains:** production `notify.hook-relay.dev`, beta `notify.beta.hook-relay.dev`, staging `notify.staging.hook-relay.dev`. The code is domain-agnostic: the sender is `from-address`, set per host in `deploy/.env.prod`; the repository's examples keep `example.com` values and name the real domains in comments only (D-A14's rule). |
| D-E60 | lead, **Accepted (maintainer, 2026-12-12)** | The split of the shared team (D-E58) of Section 7.5: the beta backend 40 per day and 1,000 per month, the staging backend 20 and 500, production no share until it is deployed on this team (`HOOKRELAY_EMAIL_ENABLED=false` there, not a budget of 0, which would mean no limit; review M2 of 2026-12-12) (then production and beta share the 40 and 1,000, for example 30 and 750 for production, 10 and 250 for the beta), so the backends never exceed 60 per day and 1,500 per month; Keycloak (all environments) is expected below 25 per day and Alertmanager below 15. The **defaults** in `application.yml` and `deploy/compose.email.yml` are 20 and 500, a third of the backends' share each, so an environment that does not set its share cannot take another's; the beta sets 40 and 1,000 in its `deploy/.env.prod`. Alternative: keep 60 and 1,500 as the defaults, which two environments on defaults would already exceed (120 a day against a team quota of 100). |
| D-E61 | lead, **Accepted (maintainer, 2026-12-12)** | Shared backpressure (D-E58): (1) `worker.min-send-interval` defaults to **1 s**, so a backend instance sends at most one request per second and three environments with one instance each use at most 3 of the team's 10 requests per second, leaving 7 for Keycloak, Alertmanager and a second instance; (2) a **rate-limit 429 pauses the instance**, not only the message: the limited message is retried after the provider's `retry-after` (within `[1 s, max-retry-after]`) or 1 s plus up to 1 s of jitter, uncounted; the rest of its batch is released unchanged (`RATE_LIMITED`), the tick ends, and the instance claims nothing until that time. The pause is in memory and per instance like the other holds, never moves `expires_at` (R4), and a paused tick still counts as successful. Checked against the Free plan on 2026-12-13: the beta and staging run one backend instance each and production sends no email, so the backends use at most 2 of the team's 10 requests per second and leave 8 for Keycloak's and Alertmanager's few mails an hour; a second instance in every emailing environment would still use only 4. The rule: the backend instances of all environments together stay well below the team's limit. Alternative: the earlier per-message delay only, which lets an instance keep sending into a limit that another environment's traffic has exhausted. |
| D-E62 | lead, **Accepted (maintainer, 2026-12-12)** | With email enabled, `deploy.sh --check` refuses a sender or reply-to address on a placeholder domain (`example.com`, `example.net`, `example.org`, `.example`, `.invalid`, `.localhost`), as it refuses placeholder host names and `ACME_EMAIL`, so the `.env.prod.example` value never reaches Resend. Alternative: rely on Resend's 403 for an unverified domain, which pauses the loop instead of failing the deploy. **Tightened by the maintainer (2026-12-12, review L8):** the comparison is case-insensitive (domains are). **Extended (review M1 of 2026-12-12), confirmed by the maintainer, 2026-12-13 (coordinator's decision 52):** `.test` is a placeholder domain as well (as for Keycloak's SMTP sender and Alertmanager's), and the sender's domain must be the environment's own (D-E59), compared case-insensitively: `notify.<HOOKRELAY_ENVIRONMENT>.<domain>` on the beta and the staging host, `notify.<domain>` in production, where `notify.beta.` and `notify.staging.` are refused; email enabled therefore requires `HOOKRELAY_ENVIRONMENT` to be `beta`, `staging` or `production`. A file copied from another host cannot send as that host's domain. Alternative: compare with an explicit per-host apex setting, a new variable for a mistake the environment name already catches. **At the rebase onto the monitoring stack (#95, decision 52):** the rule is one `deploy.sh` helper, `check_notify_sender`, shared by this gate and Alertmanager's `check_alert_sender` (Keycloak's SMTP sender is to use it next; at the rebase onto the Keycloak SMTP change the helper is that change's, which serves Keycloak's and Alertmanager's senders, and this gate reuses it); the apex needs at least two labels of `[a-z0-9-]` for both, which tightens the alert sender's earlier glob (it accepted `notify.beta.dev`); and the gate's own `HOOKRELAY_ENVIRONMENT` check is gone, because `check_environment_name` (#95) checks the name first; the helper still matches `beta`, `staging` and `production` explicitly and refuses any other name, so it fails closed on its own (ops final review). |
| D-E63 | lead, **Accepted (maintainer, 2026-12-12)** | (E5) The claim statement has no `expires_at > :now` predicate: with it, PostgreSQL planned the claim on `idx_email_messages_open_expiry` with a sort instead of walking `idx_email_messages_due` in its order (`EmailClaimPlanIntegrationTest`). The tick's expiry statement runs once, at the start of each tick (so a row can pass its deadline between that statement and a later claim of the same tick), and the loop checks every claimed row's deadline again immediately before the provider request, releasing a row whose deadline has passed (the release fails it `EXPIRED`), so no request is ever made at or after `expires_at` (R4). Alternative: keep the predicate and add `expires_at` to the due index, which leaves the plan choice to the planner's statistics. |
| D-E64 | lead, **Accepted (maintainer, 2026-12-12)**; rationale corrected by the review of 2026-12-12 (L8) | **Rule as implemented (E3).** With `hookrelay.notification.email.enabled=true` the context must hold the organization module's `EmailSendPolicy`, `OrganizationEmailSendPolicy`, which `config.EmailPolicyConfiguration` provides whenever email is enabled, with the console on or off; otherwise start-up fails: `NotificationConfiguration` creates the dispatch loop only when `ObjectProvider.getIfUnique()` yields one policy, and else throws "hookrelay.notification.email.enabled=true requires the organization module's EmailSendPolicy (EmailPolicyConfiguration)". With email disabled no loop runs and no policy is needed. Tests: `givenEmailEnabledWithoutOrganizationPolicy_whenContextStarts_thenFails` and `givenEmailDisabledWithoutOrganizationPolicy_whenContextStarts_thenStarts`. **Rationale.** The organization's policy is the only send-time re-check of a recipient's eligibility and of an invitation's state (D-E13), and mail is queued with the console off as well (machine-API signing-secret rotations queue security notices), so every instance that sends must have it: a running instance has no fallback policy. `EmailSendPolicy.securityKindsOnly()` (invitation kinds refused, security kinds allowed without that re-check) is a fixture of the tests that build the loop directly, never a production default. **History.** The lead first proposed the check for console-enabled contexts and moved it to E3 with D-E51's `CFG-EMAIL-CONSOLE`, because before E3 no organization policy existed and the check would have stopped the local profile; the maintainer changed the condition to email enabled (2026-12-12), and E3 implemented it. Alternative considered then: the check in E5, with email enabled only in contexts without the console until E3. |
| D-E65 | lead, **Accepted (maintainer, 2026-12-12)** | (E5) `hookrelay.notification.email.worker.scheduling-enabled` (default `true`) lets a test tick the loop itself, as `hookrelay.outbox.scheduling-enabled` does for the outbox; `check-config-hygiene.py`'s `test-flag` rule already refuses `false` in deployment files. The delivery status of Section 10.1 is a method of `EmailNotificationService` (`invitationDeliveryStates`) rather than a separate `EmailDeliveryStatusQuery` class: one organization-scoped statement does not justify a class. Alternative: the class of Section 5.2. **Tightened by the maintainer (2026-12-12, review L3):** the production guard refuses `worker.scheduling-enabled=false` when email is enabled (rule CFG-20). |
| D-E66 | lead, **Confirmed by the maintainer, 2026-12-13** | (E5 fix round, review L1 and L5) `retry.max-attempts` bounds **counted failures** (`retry_step`), not provider requests: uncounted outcomes (rate limits, concurrent 409s, quota and auth releases) are bounded by the fixed deadline only, so a burst of shared-team rate limits never fails a message early. Two more outcomes are counted failures: an unexpected runtime exception while one message is processed (the policy check or the sender; code `UNEXPECTED_FAILURE`, the rest of the batch goes on; when it came before the provider request the claim's attempt is given back, since `attempts` counts provider requests only), and a lease that expired after a crash (`LEASE_EXPIRED`), so a message that crashes its worker every time meets the safety stop in lease recovery (`FAILED` `MAX_ATTEMPTS`) instead of looping until its deadline. A `SENT` row carries no earlier attempt's code; one whose provider answer had no ID carries `PROVIDER_ID_MISSING`, counted as `hookrelay.email.messages{outcome="sent", reason="provider_id_missing"}` (review L2). Alternative: a second, higher bound on provider requests for the uncounted outcomes. |
| D-E67 | lead, **Confirmed by the maintainer, 2026-12-13** | (E3) Invitation email details not fixed by Section 8: (1) the inviter is shown by the creator's stored address (threat T4), and as "A member of the organization" when the creator's account is being deleted or was deleted (no address is stored then); (2) the organization's name is read inside the create transaction after the insert, under the organization lock the creation already holds; (3) the inviter's `invitation-email-user` quota is charged right after the organization's `invitation-create`, both charge-on-success and before the address lock (ADR-030 lock order); (4) a recipient cap answers 429 with `Retry-After` the wait until the oldest counted email leaves the window, at least 1 s, before a token is drawn, so nothing is inserted or queued; (5) while email is disabled the composer still renders (callers render before SQL, D-E29) with the placeholder sender `notifications@email-disabled.invalid`, which `EmailNotificationService` never stores because a disabled enqueue records only a content-free `CANCELLED` `EMAIL_DISABLED` row. Alternative for (1): omit the inviter, which removes the recipient's main cue for judging an unexpected invitation. |
| D-E68 | lead, **Confirmed by the maintainer, 2026-12-13** | (E4) Details of the security notifications not fixed by Section 8: (1) recipients are the named users of the kind (the actor, the affected member, a revoked key's creator while still a member) first, then the security group (owners, then admins, by membership age), each user once, cut at `limits.recipients-per-event`, so the affected user's copy is never cut by a large group; (2) the removed user's variant has its own subject, "You were removed from ${organization}", and links to `/organizations`, as does the deactivation mail (the organization's pages answer 404 then); (3) a member or actor without an active account is named "A former member" or "A member of the organization", a machine actor whose key row is gone "An API key"; (4) the security cap is read once per event before its inserts: an event whose organization had fewer than the cap's mails in the window is queued whole (it may overshoot by its recipients), otherwise all its mails are suppressed and counted once per recipient with `reason="security_cap"`, with one WARN line per organization and window; (5) the deletion notice is queued by `OrganizationOffboardingAdapter.lockAndRemoveMemberships` in transaction 1, only with a live-confirmed verified address, so a refused deletion (sole owner) rolls it back with the rest; (6) the rotation trigger reads the organization and the actor from `TenantContext.current()` (new, non-throwing), so a rotation without a project identity is never failed by its notification. Alternatives: (1) the group first, as D-E14's wording reads; (4) a cap per recipient, which would split one event's mails. Features review L2: a recipient whose stored address cannot be mailed (the envelope's address rule) is skipped and counted (`outcome="enqueue_failed"`, logged without the address); the event's other recipients are still notified. |
| D-E69 | lead, **Confirmed by the maintainer, 2026-12-13**, amended by the maintainer's decision of 2026-12-13 (features review M5, coordinator's decisions 46 and 53) | `ENDPOINT_SIGNING_SECRET_ROTATED` is capped **per recipient**: each person gets at most `limits.rotation-emails-per-organization` (default **20**) rotation emails per `limits.security-window` (1 h) per organization, however large the security group; the existing 100 per hour bucket covers the other security kinds only. Rotations are the one security event a machine key can trigger in a loop (`POST /v1/endpoints/{id}/rotate-secret`), so in one shared bucket a burst of them suppressed the role-change, API-key and member mails an owner most needs during an incident; counted per organization (the first version of this decision) a single rotation to 25 recipients used up the bucket at once. 20 per hour per person keeps an owner informed of a normal rotation schedule while bounding a loop to 20 notices an hour per person: with 25 owners and admins, the first 20 rotations of the hour reach all 25 and the 21st is suppressed for everyone. Suppressed mails are counted (`reason="security_cap"`), and the WARN line is throttled per organization and bucket. Read per event without a lock (`GROUP BY recipient_user_id HAVING count(*) >= cap` on `idx_email_messages_org_created`), approximate under concurrency like the general cap. The per-recipient cap is approximate under concurrent rotations (D-E23): two rotations committing at once can both read a count below the cap, so a recipient can get slightly more than 20 in an hour; the sending budget still bounds what goes out (core final review R3-3). |
| D-E70 | lead, **Confirmed by the maintainer, 2026-12-13** | (review M6) **Alert email shares the Resend team.** Alertmanager's alert mail goes through the same team as the backends' and Keycloak's mail (D-E58), so when the team's quota is used up or Resend is down or suspends the team, the alerts that report it (`HookRelayEmailQuotaOrBudgetExhausted`, `HookRelayEmailProviderUnavailable`, `HookRelayEmailProviderAuthFailing`) cannot be delivered by email either, and the Healthchecks.io dead man's switch (the monitoring stack's heartbeat, maintainer decision of 2026-12-12) does not notice: it proves that Prometheus and Alertmanager run and evaluate, not that a notification reached a mailbox. Mitigation: **before Keycloak SMTP or the backend's email is enabled on the beta**, sustained Alertmanager email-notification failures (its `alertmanager_notifications_failed_total{integration="email"}` rising, for example for 30 minutes) are routed to Healthchecks.io's `/fail` endpoint of that check, through a webhook receiver that does not use email, so the dead man's switch reports the broken alert path itself. A prerequisite check of E7. This plan does not implement the routing; the monitoring stack (ADR-040) owns it, and v0.3.1 implements it as maintainer decision 47: `HookRelayAlertEmailFailing` (Alertmanager's failed email notifications in every 10-minute window for 10 minutes) goes only to the receiver `heartbeat-fail` and holds the heartbeat back (`docs/runbooks/incident-response.md`, "Alert email failing"). Alternatives: a second, independent provider for alert mail only (another subprocessor, account and key), or accepting the blind spot at beta volume. |
| D-E71 | review (core re-review N1), **Confirmed by the maintainer, 2026-12-13** (coordinator's decision 54); **clarified 2026-12-13** (core final review R3-1), implementing the confirmed rationale that a message whose send might have been accepted always counts | A message counts against the sending budget, and is kept by the retention floor of the budget window, once any of its attempts had an unknown outcome (`outcome_unknown`), whether it then ended `FAILED` or `CANCELLED`; messages whose answers were all definitive (server errors, rate limits, refusals, quota or authentication answers, failures before the request was written) were never sent and do not count. `outcome_unknown` is set by lease recovery of a `SENDING` row, a response timeout, a total-deadline abort, a connection lost after it was set up (any TLS failure after the handshake included) and an unexpected failure after the request. It is **set-only**: no later answer clears it, because a rate limit, a 409 `concurrent_idempotent_requests` (the earlier request still in flight), a refusal (409 `invalid_idempotent_request` included), a quota or an authentication answer says nothing about the earlier request, and a 2xx makes the row `SENT`, which counts anyway (Section 7.5; the Resend client tells a connect timeout and a failure before the connection apart, `CONNECT_TIMEOUT` and `CONNECTION_FAILED`). It replaces the earlier rule of the E5 nit (every `FAILED` row after a request the provider did not refuse), which let an outage longer than `max-age` use up the recovery day's budget. While such a message waits for its retry (`PENDING` or `RETRY_SCHEDULED` with the flag), the budget reserves it as it reserves a `SENDING` row (`EmailMessageRepository.BUDGET_RESERVED_WAITING`, index `idx_email_messages_waiting_outcome_unknown`; core final re-check 1); one query counts each row once, as reserved while it waits or sends and as used once it has ended. Its retry needs no free unit: the claim takes the due reserved retries first, in the claim order and without a budget check, because claiming one only moves its reservation to `SENDING`, and then other rows within `min(batch - those, remaining)`. So a burst of timeouts that fills the budget with reservations never stalls their own retries (and with them every claim) until they expire (core final review). The budget is never exceeded, and a claimed retry is counted once. The budget, the retention floor and the partial index `idx_email_messages_outcome_unknown` share one predicate, `EmailMessageRepository.BUDGET_COUNTED_UNSENT` (`state IN ('FAILED', 'CANCELLED') AND outcome_unknown`; a test compares the index's predicate with it). The first wording of this row, which cleared the flag on any definitive answer and counted `FAILED` rows only, could under-count a real send. |
| D-E72 | lead (rebase onto v0.3.0's monitoring stack, 2026-12-13), **Confirmed by the maintainer, 2026-12-14** (decision 60) | **The beta upgrades to v0.4.0 with email enabled.** v0.3.0's upgrade steps enable the beta's console (`HOOKRELAY_CONSOLE_ENABLED=true`, for the dashboard), and CFG-21 refuses a console without email in `deploy.sh` and the backend, so the beta cannot run v0.4.0 with `HOOKRELAY_EMAIL_ENABLED=false` as D-E28 assumed (it was written while the beta's console was off). Recommended: the beta stays on v0.3.x until E7 step 0 has a recorded pass on the beta host, its sending domain is verified and its own Resend key exists, then upgrades with `true`, its 40 and 1,000 share and `resend-api-key` added right after the checkout (`docs/release-notes/v0.4.0.md`). Alternative: disable the beta's console for the upgrade, which stops the dashboard's pages, or relax CFG-21, which would let invitations be created that nobody receives (Q-E01 chose fail closed). **Merge order (decision 60), Confirmed by the maintainer, 2026-12-14 (the lead's recommendation of 2026-12-13):** E7 step 0 could pass nowhere before v0.3.1, because no earlier release signals Alertmanager's email failures to the Healthchecks.io check's `/fail` (decision 47, PR #103), and `release.yml` tags only ancestors of `main`, so once this PR merges every later commit of `main` carries CFG-21 and no v0.3.x patch can be cut for the beta. So: the decision-47 `/fail` change, the v0.3.1 Alertmanager rotation fix (PR #102) and any other pending v0.3.x fix merge first and are tagged as the v0.3.x release with decision 47's `/fail` signal, v0.3.1, **before** this PR merges; the beta deploys that release and proves the `/fail` path (E7 step 0); only then does this PR merge, and v0.4.0 follows. Consequence: after this PR merges there are no more v0.3.x patch releases, and whatever the beta needs before its v0.4.0 upgrade must land before the merge. Until that release was published, step 1 of `docs/release-notes/v0.4.0.md` held a sentence of its own starting with `**Placeholder`, so the release refused the notes (`scripts/check-release-notes.sh`); only the newest notes file may carry such a placeholder, and only a conditioned one (decision 61, Confirmed by the maintainer, 2026-12-14). v0.3.1 is published, so the placeholder is gone. |

---

## 4. What the code shows today

Facts read on `main` @ `e30ea851`; the implementer re-checks them on the branch.

| Area | Fact | Consequence for this plan |
|---|---|---|
| Invitation token | `InvitationTokens`: `hri_` + 43 base64url characters of 32 `SecureRandom` bytes; only `SHA-256(token)` is stored (`organization_invitations.token_hash`, unique, V29). | The raw token exists only in memory at creation. This plan adds one place where it is stored: encrypted, inside the email message ciphertext, until the message is terminal (Section 9). |
| Accept link | `InvitationService.create` returns `CreatedInvitation(invitation, acceptUrl)`; `acceptUrl = dashboardBaseUrl + "/invitations/accept#token=" + token` (fragment only). `InvitationConsoleController` returns it with `Cache-Control: no-store`. | E3 keeps the link format and the fragment transport; the link goes into the email instead of the response. |
| Re-invite | Inviting an address with an open invitation revokes the old one (rank rule) and issues a new token (A.4 H.1). | Resend = re-invite; no new endpoint (D-E12, Section 10). |
| Invitation closing paths | `InvitationRepository.revoke`, `revokeAllOpen` (deactivation), `revokeOpenCreatedBy` (creator removed, demoted or deleted), `markAccepted`, and A.7's sweep of a deleting user's verified address. | Each gains the transactional cancellation of Section 8.4. |
| Invitation quotas | `ConsoleAction.INVITATION_CREATE` 30 per hour per organization, charge-on-success (A.8); `ConsoleAction.Subject` is `USER`, `ORGANIZATION` or `PROJECT`, always an authenticated ID. | Reused; one new user-subject action; address caps are not limiter rows (Section 15). |
| Users | `users.email`, `email_normalized` (lower case), `email_verified`, `email_claims_conflicted`, `status` (`ACTIVE`, `DELETION_PENDING`, `DELETED`; DELETED rows are anonymised and kept), V26. | Recipient eligibility (D-E14); recipient FK to `users` is safe because user rows are never deleted. |
| Offboarding | `UserOffboardingService.requestDeletion`: quota, Keycloak lookup, transaction 1, Keycloak deletion, transaction 2 — usually all in one request, so transaction 2 (anonymisation) normally commits before the worker sends anything enqueued in transaction 1. | Erasure design of Section 14.2. |
| Roles | `console.Role`: owner, admin, developer, viewer; owners and admins hold `MEMBER_MANAGE`, `INVITATION_MANAGE`, `API_KEY_MANAGE`, `ENDPOINT_WRITE`; only owners hold `ORG_DEACTIVATE`. No separate "transfer ownership" action: promotion to owner is `MEMBERSHIP_ROLE_CHANGED`. | Security group = owners + admins (D-E14). |
| Mutation hooks | `ConsoleAuditLog` (interface in `console`, implemented by `organization.ConsoleAuditLogAdapter`) is called in the transaction of API-key creation (with the key ID and prefix) and revocation (key ID); `EndpointMutationListener.onSecretRotated(projectId, endpointId)` is called in the rotation transaction for console **and** machine rotations; the caller is `TenantContext.require().actor()` (`UserActor(userId)` or `ApiKeyActor(apiKeyId)`). `OrganizationAuditService.record` returns nothing. | E4 enqueues API-key mails from the audit adapter and secret-rotation mails from the listener, for machine rotations too; lookups of Section 8.5. |
| Package direction | `auth` must not depend on `organization`; `organization` may use `endpoint.application` listener interfaces only (AUTH_PLAN Section 5.11). | `notification` depends only on `common`, `console` (leaf) and `security`; the endpoint host reaches `organization` through the listener's arguments (Section 8.5). |
| Outbox idiom | `OutboxStore`: `MATERIALIZED` CTE with `LIMIT … FOR UPDATE SKIP LOCKED`, `locked_by`/`locked_until` lease, fenced marks, a recovery statement for expired leases, the claim in its own `REQUIRES_NEW` transaction. | Copied, not generalised (D-E07). |
| Retry idiom | Delivery retry policy v2: explicit schedule with equal jitter ±50 %, `max-retry-after` clamp (ADR-018). | Same jitter shape, exponential instead of an explicit schedule (Section 7.3). |
| AES-GCM | `AesGcmSigningSecretService`: AES-256-GCM, 96-bit random nonce, 128-bit tag, keyring `hookrelay.signing.encryption-key` + `decryption-keys.<v>`, format-2 AAD = ASCII `hookrelay.endpoint.signing-secret` + format byte + two UUIDs. | New AAD domain with the same construction (Section 9.1). |
| Scheduler budget | Six loops on `spring.task.scheduling.pool.size: 6`; `SchedulerLoops.require` and `ConnectionBudgetValidator` (pool 24 ≥ 6 + 2 + 8 + 4 = 20). | The email loop is the seventh: pool size 7, budget 21 ≤ 24. |
| Secrets | prod profile imports `optional:configtree:/run/secrets/`; file name = property name. | Compose secret `resend-api-key` mounted with `target: hookrelay.notification.email.resend.api-key`. |
| Egress | `from_egress` (hr-egress, 172.28.0.0/24): DNS to the resolvers, bogon and platform drops, then `tcp dport 443 accept`, IPv6 dropped. `api.resend.com` resolved on 2026-12-12 to public Cloudflare IPv4 addresses (plus IPv6, unused). | No nftables rule change (Section 12.4). |
| Retention | Rules R1 to R10 in `RetentionRule`/`RetentionStore`; R9 deletes closed invitations after 30 days; `RETENTION_ENABLED` is false on the beta until the backup drill. | R11 for email rows; erasure must not depend on retention running (Section 14). |
| Frontend | `InvitationForm` shows the link once in `OneTimeSecret`; `invitations/actions.ts` returns it; the BFF validates `acceptUrl` against the dashboard origin; e2e helper `invite()` reads the link from the page and seven references in `invitations.spec.ts` (plus `audit.spec.ts`, `api-keys.spec.ts`, `e2e/routes.ts`, the a11y and keyboard specs) depend on it. | E3's frontend scope (Section 10.2). |
| E2E and live stacks | `verify-dashboard-e2e.py` and `verify-compose-prod.py --live` run `compose.prod.yml` + `compose.smoke.yml` under the **prod** profile with `HOOKRELAY_CONSOLE_ENABLED=true`; the dashboard e2e already generates an uncommitted `receiver_override` with an ephemeral CA, a leaf for the receiver's name and `JAVA_TOOL_OPTIONS -Djavax.net.ssl.trustStore=…` for the backend. The local `docker-compose.yml` backend has a writable filesystem (the read-only container with a 32 MB `/tmp` tmpfs is the frontend; corrected at E2, D-E56). | E3 reuses the override mechanism for a fake Resend (Section 18); local capture writes inside the backend container (Section 11, D-E56). |
| Billing | `BILLING_PLAN.md` B.4 plans `billing_notifications` with its own `EmailSender`, plain-text templates and `Message-ID`-based deduplication. | Recommend B.4 reuse this subsystem (Q-E05). |

---

## 5. Architecture

### 5.1 Components

```
 console request / machine request (one PostgreSQL transaction)
 +-------------------------------------------------------------------------------------------+
 | InvitationService.create / MembershipService / OrganizationDeactivationService /          |
 | ConsoleAuditLogAdapter (API keys) / ConsoleAuditMutationListeners (secret rotation) /     |
 | UserOffboardingService (transactions 1 and 2)                                             |
 |    state change + audit row                                                               |
 |    + EmailNotificationService.enqueue(EmailNotification...)   (requires the transaction)   |
 |        render (notification.template, JDK only) -> encrypt (security, AAD email-content)  |
 |        -> INSERT email_messages (PENDING, available_at, expires_at), savepoint for         |
 |           security kinds (D-E29)                                                          |
 |    + EmailNotificationService.cancelForSubject(...) on invitation closing paths (8.4)     |
 +-------------------------------------------------------------------------------------------+
                          | commit (row durable; rollback = no email)
                          v
 +-------------------- scheduler loop 7 "email" (EmailDispatchJob, one thread) --------------+
 | tick: (1) recover expired leases (expired rows -> FAILED)  (2) expire overdue rows         |
 |       (3) claim <= batch-size rows FOR UPDATE SKIP LOCKED, lease, own short transaction   |
 |       for each claimed row, outside any transaction:                                       |
 |         lease budget check -> EmailSendPolicy (organization: invitation open? org active?  |
 |         recipient eligible?) -> decrypt -> EmailSender.send(Idempotency-Key = message id) |
 |         -> classify -> record outcome (short transaction, fenced on state + lease owner)  |
 |       while an auth pause is active: no claim, the tick still records success             |
 +-----------------------------------+-------------------------------------------------------+
                                     | EmailSender port
              +----------------------+------------------------+
              v                                               v
   ResendEmailSender (prod)                         CaptureEmailSender (local, tests)
   ResendClient: RestClient over Apache HC5          writes <id>.txt/.html, 0600, to a
   POST https://api.resend.com/emails                configured directory; never logs the
   egress: hr-egress, TCP 443, public IPv4           link; refused under prod (guard)
```

### 5.2 Package layout

| Package | Contents |
|---|---|
| `com.hookrelay.notification` | `package-info` (the dependency rule below) |
| `notification.domain` | `EmailKind` (enum: template version, subject type, allowed recipient states, whether it survives deactivation, whether it is a security kind), `EmailNotification` (record: kind, organization ID, recipient, subject reference, event ID, parameters), `EmailRecipient` (record: optional user ID, normalized address), `EmailMessageState` (enum with legal transitions), `EmailEnvelope` (record: from, reply-to, to, subject, text, html, tags; `toString` redacted), `CancelReason`, `FailureReason` |
| `notification.application` | `EmailNotificationService` (enqueue and cancel, in the caller's transaction), `EmailSender` (port), `SendOutcome` (sealed: `Accepted(providerMessageId)`, `Retryable(code, retryAfter, counted)`, `Permanent(code)`, `ProviderAuth(code)`), `EmailDispatchJob` (the loop), `EmailRetryPolicy` (backoff, jitter, expiry), `EmailSendPolicy` (port; default refuses invitation kinds), `EmailDeliveryStatusQuery` (latest state per subject within one organization), `NotificationEmailProperties` |
| `notification.template` | `EmailTemplates` (kind → subject, text, HTML), `Html` (escaper), `SingleLine` (subject and single-line sanitizer), `DashboardLinks` (absolute links from relative, validated paths), one text-block template class per kind family |
| `notification.repository` | `EmailMessageRepository` (insert, claim, recover, expire, mark sent/retry/failed/cancelled, cancel by subject, erase by user and address, counts for the caps, status query, sampled gauges) |
| `notification.infrastructure.resend` | `ResendEmailSender`, `ResendClient`, `ResendProperties`, `ResendErrors` (status first, then error `name`, → `SendOutcome`) |
| `notification.infrastructure.capture` | `CaptureEmailSender` |
| `security` | `EmailContentCipher` (AES-256-GCM, AAD domain `hookrelay.notification.email-content`), `MasterKeyring` (package-private extraction of the key decoding and version lookup now inside `AesGcmSigningSecretService`; the signing service's AAD and ciphertext format are unchanged and byte-pinned by test vectors, L10) |
| `config` | `NotificationConfiguration` (beans per provider, the loop with `SchedulerLoops.require`, the start-up check that a console-enabled context holds the organization's `EmailSendPolicy`) |

The suggested names of the maintainer's brief are kept (`EmailSender`, `EmailNotificationService`, `ResendEmailSender`, `ResendClient`, `ResendProperties`, `EmailNotification`); `repository` follows the project's existing subpackage convention.

### 5.3 Dependency direction

| Package | May depend on | Must not depend on |
|---|---|---|
| `notification` | `common`, `console` (leaf: only `ConsoleProperties.dashboardBaseUrl()`), `security`, JDK, Spring | `organization`, `auth`, `project`, `endpoint`, `delivery`, `event`, `billing` |
| `organization` | `notification` (new edge), plus its existing edges | — |
| `auth.user` | `notification` (new edge, account deletion mail and erasure) | `organization` (unchanged rule) |
| `endpoint`, `auth.apikey` | unchanged; they reach `notification` only through `organization`'s listener and audit adapter | `notification` directly (not needed) |

The import-hygiene test that encodes AUTH_PLAN Section 5.11 gains the `notification` rows.

### 5.4 Why not RabbitMQ, why not `@Async`

- RabbitMQ would need a new exchange, queue, DLQ and consumer for a few hundred messages a day, and still a database record for the UI's delivery status and for retention. The existing outbox already proves the PostgreSQL claim pattern under load (ADR-021).
- `@Async` or an in-memory executor loses the message on a crash and cannot be fenced across instances (AGENTS.md section 8.2).
- A single loop per instance, many instances: `SKIP LOCKED` plus leases keep two healthy instances from sending the same message under normal operation (tested, E5).

---

## 6. Data model

### 6.1 `V36__email_messages.sql`

```sql
-- Transactional email outbox (docs/EMAIL_PLAN.md, D-E07; ADR-041). One row per recipient and message.
-- The rendered envelope (from, reply-to, recipient, subject, text, HTML, tags) is stored only as
-- AES-256-GCM ciphertext bound to the row's ID (AAD domain hookrelay.notification.email-content) and
-- wiped in the statement that makes the row terminal. Never holds a plaintext token or link.
-- Time columns are written from the application's clock (D-E30), not now().
-- Locks taken: CREATE TABLE; its foreign keys take SHARE ROW EXCLUSIVE on organizations and users
-- until commit (blocks organization creation, deactivation and user provisioning for the duration
-- of the migration only). Populated-table safety: new table. Rollback: additive; an older build
-- ignores the table.
SET LOCAL lock_timeout = '5s';

CREATE TABLE email_messages (
    id UUID PRIMARY KEY,
    kind VARCHAR(48) NOT NULL CHECK (kind ~ '^[A-Z][A-Z0-9_]{2,47}$'),
    template_version SMALLINT NOT NULL CHECK (template_version > 0),
    organization_id UUID REFERENCES organizations(id),
    recipient_user_id UUID REFERENCES users(id),
    -- NULL only after erasure of a deleted user's address, which happens only on terminal rows.
    recipient_address VARCHAR(320)
        CHECK (recipient_address IS NULL
               OR (recipient_address = lower(recipient_address) AND recipient_address LIKE '_%@_%')),
    subject_type VARCHAR(24) NOT NULL CHECK (subject_type ~ '^[A-Z][A-Z_]{2,23}$'),
    subject_id UUID NOT NULL,
    -- Invitation kinds: the token's SHA-256 (the value organization_invitations.token_hash holds),
    -- compared at send time so a replaced token is never mailed. NULL for every other kind.
    subject_fingerprint CHAR(64) CHECK (subject_fingerprint ~ '^[a-f0-9]{64}$'),
    -- <KIND>:<invitationId> for invitation kinds; <KIND>:<eventId>:<recipient> otherwise (D-E29).
    dedupe_key VARCHAR(160) NOT NULL,
    -- 1 (first) to 4: the kind's priority under a constrained budget (D-E46).
    priority SMALLINT NOT NULL CHECK (priority BETWEEN 1 AND 9),
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING'
        CHECK (state IN ('PENDING', 'SENDING', 'RETRY_SCHEDULED', 'SENT', 'FAILED', 'CANCELLED')),
    content_ciphertext BYTEA CHECK (octet_length(content_ciphertext) <= 65536),
    content_nonce BYTEA CHECK (octet_length(content_nonce) = 12),
    content_key_version VARCHAR(32) CHECK (content_key_version ~ '^[A-Za-z0-9_-]{1,32}$'),
    -- Provider requests made (observability) and counted failures (the backoff exponent, D-E09).
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    retry_step INTEGER NOT NULL DEFAULT 0 CHECK (retry_step >= 0),
    available_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    locked_by VARCHAR(80),
    locked_until TIMESTAMPTZ,
    last_error_code VARCHAR(48) CHECK (last_error_code ~ '^[A-Z][A-Z0-9_]{2,47}$'),
    provider VARCHAR(16) CHECK (provider IN ('resend', 'capture')),
    provider_message_id VARCHAR(128),
    request_id VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL,
    sent_at TIMESTAMPTZ,
    terminal_at TIMESTAMPTZ,
    erasure_pending BOOLEAN NOT NULL DEFAULT false,  -- Section 14.2: erased while SENDING
    outcome_unknown BOOLEAN NOT NULL DEFAULT false,  -- Section 7.5: a request may have gone; set-only
    CONSTRAINT uq_email_messages_dedupe UNIQUE (dedupe_key),
    -- Only waiting rows must be due before they expire; a terminal or sending row may be past it.
    CONSTRAINT ck_email_expiry CHECK (
        state NOT IN ('PENDING', 'RETRY_SCHEDULED') OR expires_at > available_at),
    -- Waiting and sending rows hold their content; terminal rows never do.
    CONSTRAINT ck_email_content CHECK (
        (state IN ('PENDING', 'SENDING', 'RETRY_SCHEDULED'))
            = (content_ciphertext IS NOT NULL AND content_nonce IS NOT NULL
               AND content_key_version IS NOT NULL)),
    CONSTRAINT ck_email_address CHECK (
        recipient_address IS NOT NULL OR state IN ('SENT', 'FAILED', 'CANCELLED')),
    CONSTRAINT ck_email_lease CHECK (
        (state = 'SENDING') = (locked_by IS NOT NULL AND locked_until IS NOT NULL)),
    CONSTRAINT ck_email_terminal CHECK (
        (state IN ('SENT', 'FAILED', 'CANCELLED')) = (terminal_at IS NOT NULL)),
    CONSTRAINT ck_email_sent CHECK ((state = 'SENT') = (sent_at IS NOT NULL)),
    CONSTRAINT ck_email_erasure CHECK (
        NOT erasure_pending OR state IN ('PENDING', 'SENDING', 'RETRY_SCHEDULED')),
    -- Invitation rows hold the token's hash while they wait or send; it is cleared at the terminal
    -- transition (R8). Other kinds never hold one.
    CONSTRAINT ck_email_fingerprint CHECK (
        (subject_type <> 'INVITATION' AND subject_fingerprint IS NULL)
        OR (subject_type = 'INVITATION'
            AND (subject_fingerprint IS NOT NULL OR state IN ('SENT', 'FAILED', 'CANCELLED'))))
);

-- The claim: due waiting rows by priority, then due order (partial, so terminal rows cost nothing).
CREATE INDEX idx_email_messages_due ON email_messages (priority, available_at, created_at)
    WHERE state IN ('PENDING', 'RETRY_SCHEDULED');
-- The sending budget: SENT rows by send time, FAILED or CANCELLED rows with an unknown outcome by terminal time (Section 7.5).
CREATE INDEX idx_email_messages_sent ON email_messages (sent_at) WHERE state = 'SENT';
CREATE INDEX idx_email_messages_outcome_unknown ON email_messages (terminal_at)
    WHERE state IN ('FAILED', 'CANCELLED') AND outcome_unknown;
-- Lease recovery, and the SENDING rows the budget reserves.
CREATE INDEX idx_email_messages_sending ON email_messages (locked_until)
    WHERE state = 'SENDING';
-- The waiting rows with an unknown outcome the budget reserves as well, claimed first (D-E71).
CREATE INDEX idx_email_messages_waiting_outcome_unknown
    ON email_messages (priority, available_at, created_at)
    WHERE state IN ('PENDING', 'RETRY_SCHEDULED') AND outcome_unknown;
-- Expiry of overdue rows, and the oldest-age gauge.
CREATE INDEX idx_email_messages_open_expiry ON email_messages (expires_at)
    WHERE state IN ('PENDING', 'SENDING', 'RETRY_SCHEDULED');
-- Status per invitation (organization-scoped) and transactional cancellation by subject.
CREATE INDEX idx_email_messages_subject
    ON email_messages (organization_id, subject_type, subject_id, created_at DESC);
-- The caps of Section 15: security mails per organization; invitation mails per address.
CREATE INDEX idx_email_messages_org_created ON email_messages (organization_id, created_at);
CREATE INDEX idx_email_messages_invitation_address ON email_messages (recipient_address)
    WHERE subject_type = 'INVITATION' AND recipient_address IS NOT NULL;
-- Retention R11 and erasure.
CREATE INDEX idx_email_messages_terminal ON email_messages (terminal_at)
    WHERE terminal_at IS NOT NULL;
CREATE INDEX idx_email_messages_recipient_user ON email_messages (recipient_user_id)
    WHERE recipient_user_id IS NOT NULL;
CREATE INDEX idx_email_messages_erasure_pending ON email_messages (id) WHERE erasure_pending;
```

Notes:

- `organization_id` is NULL only for the user-level kind `ACCOUNT_DELETION_REQUESTED`. `subject_id` carries no foreign key, so R9's deletion of closed invitations and the deletion of API keys or endpoints never block on email rows.
- `dedupe_key` is unique fleet-wide. Invitation kinds use `INVITATION:<invitationId>` and `INVITATION_REMINDER:<invitationId>`; a conflict there is a programming error and fails the creation. Every other kind uses `<KIND>:<eventId>:<recipientUserId>`, where `eventId` is a fresh UUID generated once per business event by the enqueueing caller (or the audit row's ID if E4 makes `OrganizationAuditService.record` return it), inserted `ON CONFLICT (dedupe_key) DO NOTHING`: a recipient listed twice for one event gets one mail, and a repeated event (a second role change, a second rotation, a removal after re-joining) gets its own.
- `expires_at` follows D-E08's rule; for invitation kinds the kind deadline is the invitation's `expires_at`.
- `recipient_address` stays after the terminal state (the content does not) so support can answer "was this sent to me", until R11 deletes the row or erasure clears it (Section 14).
- No change to `organization_invitations` is needed.

### 6.2 Abuse-limit rows

One new limiter action, `invitation-email-user` (subject `USER`, the inviter: an authenticated ID, as `ConsoleAction.Subject` requires), in A.8's `console_action_limits`. No limiter row is keyed by an address or by request content. The address caps and the security-notification cap are counts over `email_messages` (Section 15) through the two `created_at` indexes above.

---

## 7. State machine, retry and idempotency

### 7.1 States and transitions

```mermaid
stateDiagram-v2
    [*] --> PENDING: enqueue (business transaction)
    [*] --> CANCELLED: enqueue while email disabled (EMAIL_DISABLED)
    PENDING --> SENDING: claim (lease, attempts + 1)
    RETRY_SCHEDULED --> SENDING: claim (lease, attempts + 1)
    SENDING --> SENT: provider answered 2xx
    SENDING --> RETRY_SCHEDULED: retryable outcome, next due before expires_at
    SENDING --> RETRY_SCHEDULED: lease expired, not yet expired (recovery)
    SENDING --> RETRY_SCHEDULED: released (lease budget, auth pause), not yet expired
    SENDING --> FAILED: lease expired or released at or past expires_at (EXPIRED)
    SENDING --> FAILED: permanent outcome / next retry past expires_at / max attempts / content undecryptable
    SENDING --> CANCELLED: send-time policy refused (invitation closed, org deactivated, recipient ineligible)
    PENDING --> FAILED: expires_at passed before a claim (EXPIRED)
    RETRY_SCHEDULED --> FAILED: expires_at passed before a claim (EXPIRED)
    PENDING --> CANCELLED: transactional cancellation (Section 8.4)
    RETRY_SCHEDULED --> CANCELLED: transactional cancellation (Section 8.4)
    SENT --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
```

Rules:

1. Terminal states (`SENT`, `FAILED`, `CANCELLED`) are final: every statement that leaves a state names it in its `WHERE` clause, so a terminal row matches none of them. The statement that enters a terminal state also sets `terminal_at`, NULLs the three content columns (enforced by `ck_email_content`), and NULLs `recipient_address` when the row's recipient user is `DELETED` (Section 14.2).
2. **No statement moves an expired row back to waiting** (review H1). Recovery, every release and every retry decision are one `UPDATE … SET state = CASE WHEN expires_at <= :now THEN 'FAILED' ELSE 'RETRY_SCHEDULED' END, last_error_code = CASE … 'EXPIRED' …, terminal_at = CASE …, content… = CASE …` statement, so `ck_email_expiry` can never be violated and a bad row can never abort a batch. The expiry statement also covers `SENDING` rows whose lease has expired, so a row whose recovery is skipped still terminates.
3. Every write after a claim is fenced: `WHERE id = ? AND state = 'SENDING' AND locked_by = ? AND attempts = ?`. Zero rows updated means the lease was lost; the outcome is dropped and counted (`hookrelay.email.fenced`), never applied to someone else's attempt.
4. `EmailMessageState.canTransition(from, to)` mirrors the diagram; `EmailMessageStateTest` checks every pair, and `EmailMessageRepositoryIntegrationTest` checks that each statement refuses an illegal source state.
5. **`expires_at` is written once, by the insert, and never updated** (R4, D-E37): no statement of the loop, the holds, the releases or the retries sets it, and `EmailMessageRepositoryIntegrationTest` asserts that every statement leaves it unchanged.
6. `CANCELLED` and `FAILED` carry `last_error_code` (`CancelReason`: `EMAIL_DISABLED`, `INVITATION_CLOSED`, `TOKEN_REPLACED`, `ORGANIZATION_DEACTIVATED`, `RECIPIENT_INELIGIBLE`, `RECIPIENT_DELETED`, `RECIPIENT_LIMIT`; `FailureReason`: `PROVIDER_REJECTED`, `PROVIDER_IDEMPOTENCY_CONFLICT`, `MAX_ATTEMPTS`, `EXPIRED`, `CONTENT_UNAVAILABLE`).

### 7.2 One tick of the loop

All statements bind `:now` from the injected clock (D-E30). None of them writes `expires_at` (R4).

1. **Recover** (own statement): `SENDING` rows with `locked_until <= :now` → `RETRY_SCHEDULED` (`available_at = :now`, `last_error_code = 'LEASE_EXPIRED'`, lease cleared) or, when `expires_at <= :now`, `FAILED` `EXPIRED` with content wiped; at most `batch-size × 10` rows, `SKIP LOCKED`. The crashed attempt stays counted in `attempts` (a request may have been sent) and, since the E5 fix round (D-E66), in `retry_step` too: a crash is a counted failure, and a row whose crashed attempt reaches `max-attempts` fails `MAX_ATTEMPTS` (when its deadline has not passed).
2. **Expire** (own statement): waiting rows with `expires_at <= :now`, and `SENDING` rows with `expires_at <= :now AND locked_until <= :now` → `FAILED` (`EXPIRED`), content wiped, counted as `hookrelay.email.messages{outcome="failed", reason="expired"}`. This is how held messages end when a hold outlasts their deadline.
3. **Loop-wide holds** (Section 7.5): while this instance's provider-auth pause or quota hold is active, the tick claims nothing, still records a successful tick (`LoopMetrics`, so `HookRelaySchedulerLoopStalled` does not fire) and keeps `hookrelay.email.hold{reason}` at 1. Holds are per instance and in memory; every instance discovers a bad key or an exhausted quota with its own first request, whose message is released unchanged.
4. **Budget and claim** (own `REQUIRES_NEW` transaction): `pg_advisory_xact_lock` on the budget key serializes claimers fleet-wide; the statement counts the budget already used in the current UTC day and the rolling 31 days (Section 7.5, D-E45) and claims at most `min(batch-size, daily remaining, monthly remaining)` due rows, `ORDER BY priority, available_at, created_at` (D-E46), `FOR UPDATE SKIP LOCKED` in a `MATERIALIZED` CTE, then `state = 'SENDING'`, `locked_by = instance-id`, `locked_until = :now + lease`, `attempts = attempts + 1`, returning the row. Commit. With the budget used up nothing is claimed: the rows are **held**, untouched, until the UTC day rolls over or the oldest counted send leaves the 31-day window.
5. **Per claimed row**, sequentially, with `TransactionSynchronizationManager.isActualTransactionActive() == false` asserted:
   1. lease budget: if `locked_until - :now < total-timeout + min-send-interval + 5 s`, release it unchanged (rule 2 of Section 7.1; `attempts` restored: no request was made) and stop the tick;
   2. `EmailSendPolicy.decide(message)`: a few short read-only statements outside any transaction; a refusal → `CANCELLED` with its reason; for `INVITATION_REMINDER` also the recipient caps of Section 15 (a reminder that would exceed one is `CANCELLED` `RECIPIENT_LIMIT`, D-E39, D-E47);
   3. decrypt the envelope (failure → `FAILED` `CONTENT_UNAVAILABLE`, an error log without content, metric);
   4. pacing of at least `min-send-interval` between two sends of this instance; then, right before the request, the deadline (a row past `expires_at` fails `EXPIRED`) and the lease again: with less than `total-timeout + 5 s` left the row and the rest of the batch are released unchanged and the tick stops (review L1 of E5, so a slow policy read or pacing never lets a request outlast its lease); `EmailSender.send(envelope, idempotencyKey = id)`;
   5. record the outcome (short transaction, fenced), using the CASE statement for every non-terminal outcome; a provider-auth, quota-exhaustion or rate-limit outcome also releases the rest of the batch unchanged and starts, extends or escalates the loop-wide hold (a rate limit pauses the instance until the limited message is due again, D-E61).
6. The tick stops claiming when a claim returns fewer rows than it asked for, after `max-batches-per-tick` claims, or once `tick-budget` (60 s) has passed since the tick began. A database failure that aborts the tick first hands the claimed rows it had not reached back unchanged, and the row it was on too when no request had been made for it (a lease-budget or interrupted stop whose release failed; core re-review N4) (`TICK_ABORTED`, no attempt or failure counted; best effort, so with the database still away lease recovery takes them).

Startup rules (`NotificationEmailProperties` validation), with `batch time = batch-size × (total-timeout + min-send-interval)`:
- `lease ≥ batch time + 10 s` (defaults: 120 s ≥ 3 × 16 s + 10 s = 58 s);
- `tick-budget + batch time ≤ 110 s`, so the longest tick ends before the 120 s stall alert (defaults: 60 s + 48 s = 108 s);
- `max-attempts` above the number of counted failures the backoff can fit into `max-age` (with the defaults about 29; so 40), so `max-age` governs (D-E09);
- `budget.daily-limit` and `budget.monthly-limit` are 0 (off) or positive, and a positive daily limit is at most the monthly one when both are set.

### 7.3 Classification and backoff

`ResendErrors` classifies by **status code first**, then by Resend's error `name` (review M6).

| Outcome from `ResendClient` | Classification | Counted in `retry_step` | Next state | Delay / note |
|---|---|---|---|---|
| any 2xx | accepted | — | `SENT` | `provider_message_id` from `{"id": …}` when the body parses within 64 KiB and the ID is at most 128 characters; an oversized, unparseable or ID-less 2xx is still `SENT`, with `PROVIDER_ID_MISSING` logged and counted, **never retried** |
| connection refused, DNS failure, a failed TLS handshake or an unverified peer, connect timeout (`CONNECTION_FAILED`, `TLS_FAILURE`, `CONNECT_TIMEOUT`: the request was not written) | retryable | yes | `RETRY_SCHEDULED` | backoff |
| response timeout, total deadline, a connection lost after it was set up, including any other TLS failure after the handshake (core final review R3-2) (`TIMEOUT`, `TOTAL_DEADLINE_EXCEEDED`, `CONNECTION_LOST`: the request may have been accepted) | retryable, `outcome_unknown` set (Section 7.5) | yes | `RETRY_SCHEDULED` | backoff; the retry carries the same idempotency key |
| 408, 500, 502, 503 (`service_unavailable`, `dns_lookup_failed`), 504, other 5xx | retryable | yes | `RETRY_SCHEDULED` | backoff |
| non-2xx answer whose body is oversized (over 64 KiB) or not the expected JSON | by its status, error name unknown (D-E49) | as its status | as its status | the body is never read past the cap nor logged |
| 429 `rate_limit_exceeded`, or a 429 without a known name | rate limit (short wait), **shared backpressure** (D-E58, D-E61) | **no** | `RETRY_SCHEDULED`; the rest of the batch released unchanged | `retry-after` clamped to `[1 s, max-retry-after]`, else 1 s plus jitter; never past `expires_at`; the instance claims nothing until then, because another environment's traffic may have used the team's limit |
| 429 `daily_quota_exceeded` | **quota exhaustion** (D-E36) | **no** | released unchanged (`available_at`, `attempts`, `retry_step` as before the claim) | instance quota hold until the next 00:00 UTC (D-E48); alert; past `expires_at` the row ends `FAILED` `EXPIRED` by the expiry step |
| 429 `monthly_quota_exceeded` | **quota exhaustion** (D-E36) | **no** | released unchanged | instance quota hold, re-checked every `holds.quota-recheck` (1 h); alert asks the operator to raise the plan |
| 409 `concurrent_idempotent_requests`, or a 409 without a known name | retryable | **no** | `RETRY_SCHEDULED` | 5 s plus jitter; never past `expires_at` |
| 409 `invalid_idempotent_request` | permanent, alerting | — | `FAILED` `PROVIDER_IDEMPOTENCY_CONFLICT` | should be impossible (frozen envelope); the original request may have been sent; an error log names the message ID |
| 401 (`missing_api_key`, `validation_error` "API key is invalid", `restricted_api_key`) | provider auth | **no** | released unchanged | instance auth pause 5, 10, 20, then 30 min (reset by the next 2xx); alert `HookRelayEmailProviderAuthFailing` |
| 403 (`restricted_api_key` "not active", `suspended_api_key`, `validation_error` for an unverified or mismatched from-domain, missing `User-Agent`) | provider auth | **no** | as 401 | as 401 |
| 400, 422 (validation, `invalid_idempotency_key`, missing fields) | permanent | — | `FAILED` `PROVIDER_REJECTED` | error log with Resend's error `name` only (never the message text, which may echo input) |
| other 4xx | permanent | — | `FAILED` `PROVIDER_REJECTED` | |

A key or domain problem therefore never fails the queue: messages wait until the operator fixes the key (runbook), bounded only by `expires_at`. The queue-age alert and the auth alert both fire meanwhile.

Backoff after counted failure n (`retry_step = n`, 1-based): `step = min(retry.cap, retry.base × 2^(n-1))`, delay drawn uniformly from `[step / 2, step × 3 / 2]` (equal jitter ±50 %, as ADR-018), from an injected `RandomGenerator`. With `retry.base` 30 s and `retry.cap` 1 h the nominal steps are 30 s, 1, 2, 4, 8, 16, 32 min, then 1 h repeated: the queue keeps trying about hourly through an outage until `expires_at` (23 h after first due), about 29 counted failures with the defaults. A delay that would reach `expires_at` makes the row `FAILED` (`EXPIRED`) at once. `max-attempts` (40, on the counted failures in `retry_step`, D-E66) is only a safety stop.

### 7.4 Idempotency and duplicates

- `Idempotency-Key` is the message UUID (36 characters; Resend accepts 1 to 256). Each recipient row has its own key.
- Resend returns the original response for a repeated key with an identical body within 24 hours and sends nothing again (verified, Section 17). D-E08's rule keeps every request of a message within 23 h of its first request.
- Duplicates remain possible and are accepted, because the guarantee is at least once (AGENTS.md rule 10): Resend loses or does not record a key (for example the first request died inside Resend before the key was stored; **VERIFY AT IMPLEMENTATION** whether a key is kept for a request answered 5xx or timed out); an operator raises `max-age` beyond the validated range by changing code; a database restored from a backup older than a send replays a row (`docs/operations/backup-restore.md` gains this note). The plan does not claim exactly-once delivery anywhere.
- A crash after Resend accepted and before the outcome commit leaves the row `SENDING`; recovery makes it `RETRY_SCHEDULED` (or `FAILED` `EXPIRED` past its expiry); the next attempt sends the same key and body, and Resend answers 200 with the same ID without a second email (E6 proves this against the fake).

---

### 7.5 Holds and the sending budget (D-E35 to D-E37, D-E44 to D-E48)

**Hold types are provider-neutral** (R11). The Resend adapter maps its answers to `SendOutcome` values; the core decides what each means:

| Hold | Trigger (`SendOutcome`) | Scope | Effect on the message | Ends | Counted in `retry_step` |
|---|---|---|---|---|---|
| Auth pause | `ProviderAuthFailure` | instance, in memory | released unchanged | 5, 10, 20, then 30 min (`holds.auth-pause`, `holds.auth-pause-max`), reset by the next 2xx | no |
| Quota hold | `QuotaExhausted(window = DAY \| MONTH)` (a 429 without a known quota name is a rate limit, Section 7.3; D-E53) | instance, in memory | released unchanged | `DAY`: next window start (00:00 UTC) plus jitter; `MONTH`: re-check after `holds.quota-recheck` | no |
| Budget hold | none: the claim finds the budget used up | fleet, durable (`email_messages`) | not claimed (untouched) | when the UTC day or month rolls over | no |
| Rate limit (shared backpressure, D-E61) | `RateLimited(retryAfter)` | message, and the instance for the same delay | the message `RETRY_SCHEDULED` with delay `retry-after` within `[1 s, max-retry-after]` (else 1 s plus jitter); the rest of its batch released unchanged | its delay | no |
| Concurrent request | `ConcurrentRequest` | message | `RETRY_SCHEDULED`, 5 s plus jitter | its delay | no |

**Absolute deadline** (R4). None of these touches `expires_at`; a held message that outlasts its deadline ends `FAILED` `EXPIRED` at the expiry step, counted with `reason="expired"`. A per-message delay that would reach `expires_at` fails the row at once instead. E5 tests each hold type with a message near its deadline and asserts `expires_at` is unchanged from enqueue to the terminal state.

**The budget** (R2). Two windows, each with its own limit (D-E45, as changed by the maintainer): the UTC calendar day (`budget.daily-limit`) and the rolling 31 days before now (`budget.monthly-limit`); the backends' totals are 60 and 1,500, each environment's share is in the table below. Used budget in a window = the `SENT` rows whose `sent_at` lies in the window, **plus** the `FAILED` and `CANCELLED` rows whose `terminal_at` lies in it and one of whose provider requests may have been accepted without an answer saying so (`outcome_unknown`, core re-review N1, D-E71 as clarified): it is set by lease recovery of a `SENDING` row (a crash or a lost database before the outcome write), by a response timeout, a total-deadline abort or a connection lost after it was set up (`TIMEOUT`, `TOTAL_DEADLINE_EXCEEDED`, `CONNECTION_LOST`, which includes a TLS failure after the handshake), and by an unexpected failure after the request, and never cleared: a later answer (a server error, a rate limit, a concurrent request, a refusal, a quota or authentication answer) says nothing about that earlier request, and an accepted one makes the row `SENT`. Only a failure before the request was written (`CONNECTION_FAILED`, `CONNECT_TIMEOUT`, `TLS_FAILURE`: a failed handshake or an unverified peer) and the definitive answers leave a message that never had an unknown outcome uncounted. Rows whose answers were all definitive, for example after an outage of 5xx or 429 answers longer than `max-age`, were never sent and do not count, so they never use up the recovery day's budget; retention keeps the counted rows as long as `SENT` ones, with the same predicate (`EmailMessageRepository.BUDGET_COUNTED_UNSENT`), **plus** every `SENDING` row (an in-flight reservation) and every waiting row with `outcome_unknown` (a reservation until its retry ends, D-E71). Counting happens inside the claim transaction under one advisory lock, so two instances never both take the last unit; a crash leaves its `SENDING` rows counted until recovery, never under-counted. Only accepted sends consume budget: a request that answered 4xx, 5xx or quota 429 sends nothing at Resend ("Resend doesn't queue or retry that email", Section 17) and frees its reservation.

**Splitting the shared Resend team** (R2, R11, D-E58, D-E60). One team serves staging, beta and production (maintainer, D-E58). The account is on the **Free transactional plan** (maintainer, 2026-12-13): 100 emails a day and 3,000 a month, 3 of its 3 domains used (the three notify domains, all sending from `ap-northeast-1`), and a rate limit of 10 requests per second; **no paid or pay-as-you-go upgrade is authorized**. The quotas count sent and received mail together, and all of these limits are shared by every API key, every environment and every component: the three backends, Keycloak's SMTP mails (verification, reset) and Alertmanager's alert mails (verified, Section 17). HookRelay sees only its own sends, so each environment's backend budget is a static share and the other senders get the rest:

| Consumer (one free team) | Daily | Monthly | Set by |
|---|---|---|---|
| beta backend (`notify.beta.hook-relay.dev`, D-E59) | 40 | 1,000 | `HOOKRELAY_EMAIL_BUDGET_DAILY`, `HOOKRELAY_EMAIL_BUDGET_MONTHLY` in the beta's `deploy/.env.prod` |
| staging backend (`notify.staging.hook-relay.dev`) | 20 | 500 | the defaults (D-E60) |
| production backend (`notify.hook-relay.dev`) | no share yet | no share yet | `HOOKRELAY_EMAIL_ENABLED=false` until production is deployed on this team; then production and the beta share the 40 and 1,000 (for example 30 and 750, 10 and 250). Not a budget of 0, which would turn the window off (no limit) |
| **Backends together** (R2) | **60** | **1,500** | |
| Keycloak, all environments (not enforced by HookRelay) | 25 expected | 775 | Resend's usage page |
| Alertmanager, all environments (not enforced by HookRelay) | 15 expected | 465 | its routes (grouping, repeat interval of at least 4 h), monitoring branch |
| **Team total** | **100** ≤ 100 | **2,740** ≤ 3,000 | |

Rules:
- The backends' budgets sum to at most 60 per day and 1,500 per month **across all environments**; raising one environment's share means lowering another's. The defaults (20 and 500, a third each) keep an environment that does not set its share inside its third.
- `0` turns a window **off** (no limit), it never means "no email": on the shared free team every environment sets a positive share, and an environment without email (production today) sets `HOOKRELAY_EMAIL_ENABLED=false`. The rule (review M2): with email enabled the monthly budget must be greater than 0 (every Resend plan has a monthly quota; `deploy.sh` refuses 0, review M2, and so does the backend's guard, CFG-22 `CFG-EMAIL-BUDGET`), while a daily 0 disables the daily window (a paid plan without a daily quota).
- The daily shares sum to the team's 100 exactly, so the headroom for Keycloak and Alertmanager is their own 40; above it Resend refuses with `daily_quota_exceeded`, the backend holds (Section 7.3) and `HookRelayEmailQuotaOrBudgetExhausted` fires. 100 per day for 31 days is 3,100, so in a busy month the monthly quota binds before the daily one; the monthly shares keep 260 in reserve.
- The rate limit is shared the same way: each backend instance paces to one request per second (D-E61), three instances use 3 of the 10 per second, and a 429 pauses the instance that received it, because another environment may have caused it.
- When production gets its own team or a paid plan, only these variables change (a paid plan has no daily quota: set `budget.daily-limit` to 0 there and the monthly budget below the plan's allowance). No code depends on these numbers (R11). R11 stays a capability only: no upgrade is approved (maintainer, 2026-12-13). The backends' budgets as confirmed on 2026-12-13: beta 40 a day and 1,000 a month, staging 20 and 500, production email disabled, which leaves 40 a day and 1,500 a month for Keycloak and Alertmanager.

**Order under a constrained budget** (D-E46): priority 1 to 4 as recorded per row, then `available_at`, then `created_at`. The due retries whose units are already reserved (`outcome_unknown`, D-E71) are claimed first, in the same order, because they need no free unit.

## 8. Template catalogue

### 8.1 Kinds (v1, 11 kinds)

Recipients "security group" = the organization's owners and admins eligible under D-E14. "Actor" = the user or API key of the request. Every kind's subject starts with `${product}: ` (the product name, default `HookRelay`). All links are absolute on `hookrelay.console.dashboard-base-url`. "Security kind" = every kind except the two invitation kinds (D-E29 applies).

| Kind | Trigger (code path, same transaction) | Recipients | Subject (`${…}` are sanitized parameters) | Parameters | Sensitivity | Send-time conditions |
|---|---|---|---|---|---|---|
| `INVITATION` | `InvitationService.create`, after the insert and audit row | the invited address (need not be a user) | `You're invited to join ${organization}` | organization name, role, inviter's stored email, expiry (UTC), accept link | **secret** (accept link); personal (inviter email) | invitation open, unexpired, `token_hash` equals the message's fingerprint; organization active |
| `INVITATION_REMINDER` | same transaction as `INVITATION`, `available_at = created_at + reminder-after` (72 h), only if `expires_at - available_at ≥ reminder-min-remaining` (24 h) | the invited address | `Reminder: your invitation to ${organization} expires on ${date}` | as `INVITATION` | **secret** | as `INVITATION` |
| `MEMBER_JOINED` | `InvitationService.accept` (after `MEMBERSHIP_ADDED`) | security group, excluding the joining user | `${member} joined ${organization}` | joining user's email, role, time, members page link | personal | organization active |
| `MEMBER_ROLE_CHANGED` | `MembershipService.changeRole` when the role changed (also promotion to or demotion from owner) | the affected member + security group | `Role changed in ${organization}: ${member} is now ${role}` | affected email, from, to, actor email, time, members link | personal | organization active; per recipient eligible |
| `MEMBER_REMOVED` | `MembershipService.remove` of another member | the removed user (variant without the remover's address) + security group (variant with the actor's email) | `${member} was removed from ${organization}` | removed email, former role, time; actor email only in the security-group variant (L9) | personal | organization active; the removed user receives it although no longer a member |
| `MEMBER_LEFT` | `MembershipService.remove` of oneself | security group | `${member} left ${organization}` | leaver's email, former role, time | personal | organization active |
| `ORGANIZATION_DEACTIVATED` | `OrganizationDeactivationService.deactivate` | security group as it was before the commit (memberships stay) | `${organization} was deactivated` | actor email, time, revoked API key and invitation counts | personal | **allowed for a deactivated organization** |
| `API_KEY_CREATED` | `ConsoleAuditLogAdapter.apiKeyCreated` | security group + actor | `New API key in ${organization} / ${project}` | project name, key name, key **prefix**, actor email, time, project API keys link | internal (prefix is public by design, A.5) | organization active |
| `API_KEY_REVOKED` | `ConsoleAuditLogAdapter.apiKeyRevoked` (not the bulk revocation of a deactivation, which `ORGANIZATION_DEACTIVATED` covers) | security group + actor + the key's creator if still a member | `API key revoked in ${organization} / ${project}` | as created | internal | organization active |
| `ENDPOINT_SIGNING_SECRET_ROTATED` | `EndpointMutationListener.onSecretRotated` in `ConsoleAuditMutationListeners`, for console **and** machine rotations | security group + actor (console) | `Signing secret rotated for an endpoint in ${organization} / ${project}` | project name, endpoint ID, endpoint **host** only (no path, query or user information: a URL can carry secrets), actor (user email, or "API key `hr_live_<prefix>`" for a machine rotation), time, endpoint link | internal | organization active; per-organization cap (Section 15) |
| `ACCOUNT_DELETION_REQUESTED` | `UserOffboardingService` transaction 1, only when the address is live-confirmed (`deletion_email_confirmed = true`) | the deleting user | `Your ${product} account is being deleted` | time, the statement that deletion cannot be undone, support contact (`reply-to`) | personal | **allowed for `DELETION_PENDING` and `DELETED`** recipients; `organization_id` NULL |

E3 implements the two invitation kinds; E4 the other **nine**.

Considered and deferred (not in v1): endpoint URL changed (needs `EndpointMutationListener` to distinguish URL from description changes; valuable against exfiltration, recommended as a follow-up), organization renamed, project created, endpoint created or deleted (noise without a security signal), sign-in from a new device (Keycloak's domain).

### 8.2 Send-time conditions (`EmailSendPolicy`)

`organization.application.OrganizationEmailSendPolicy` answers one question per claimed message with a few short reads:

- invitation kinds: `SELECT 1 FROM organization_invitations i JOIN organizations o ON o.id = i.organization_id AND o.deactivated_at IS NULL WHERE i.id = ? AND i.organization_id = ? AND i.accepted_at IS NULL AND i.revoked_at IS NULL AND i.expires_at > ? AND i.token_hash = ?`; no row → `CANCELLED` (`INVITATION_CLOSED`, or `TOKEN_REPLACED` when only the hash differs);
- user-addressed kinds: the recipient user is `ACTIVE`, `email_verified`, not `email_claims_conflicted`, and `email_normalized` still equals the row's address (an address changed in Keycloak since enqueue is not mailed); otherwise `CANCELLED` (`RECIPIENT_INELIGIBLE`), except `MEMBER_REMOVED` for its removed user (membership not required) and `ACCOUNT_DELETION_REQUESTED` (any status);
- organization-scoped kinds other than `ORGANIZATION_DEACTIVATED`: the organization is active, and the recipient is still a member (features review M2: a removed or departed member gets no more of the organization's mail, `RECIPIENT_INELIGIBLE`), except the removed user's own `MEMBER_REMOVED` copy (its subject is its recipient).

The port's default implementation (no console) allows security kinds and **refuses** invitation kinds; `NotificationConfiguration` fails start-up when `hookrelay.console.enabled=true` and the bean is not the organization's (review M7). The check narrows but cannot close the race with a revocation that commits during the provider call; such an email carries a link that answers the uniform 404 `invitation-invalid` (accepted, documented).

### 8.3 Rendering and content safety

- **Renderer.** One `EmailTemplates.render(kind, variant, parameters)` producing `subject`, `text`, `html` from text blocks with `${name}` placeholders. Unknown, missing or unused placeholders throw at render time (strict); a template set test renders every kind and variant with sample values and checks that no `${` survives.
- **Typed parameters.** `Text` (user-controlled single line: organization, project, key and member names), `Email` (validated address), `Role`, `Instant` (formatted `yyyy-MM-dd HH:mm 'UTC'`), `Count`, `KeyPrefix` (`[A-Za-z0-9]{12}`), `Host`, `DashboardLink` (a relative path validated against an allowlist of route shapes and joined to the dashboard origin; any other value is refused), `AcceptLink` (the only secret parameter; the fragment form of A.4).
- **HTML.** Every value is escaped (`&`, `<`, `>`, `"`, `'`) by `Html.escape`; user-controlled names are wrapped in `<bdi>` so a right-to-left name cannot reorder the sentence around it; links are emitted only from `DashboardLink`/`AcceptLink` into `href` attributes (attribute-escaped). No remote images, fonts, styles or scripts; inline CSS only; `lang="en"`; one call-to-action button plus the link as text for copying. No tracking pixel, no unsubscribe link, no marketing content.
- **Text part.** The same content without markup. Values pass through `SingleLine.sanitize` (below), so no value can add a line break or a control character to the text; the link stands on its own line.
- **Subjects and single-line values.** `SingleLine.sanitize`: remove CR, LF and every code point that `DisplayText.displayable` refuses (control, format including the bidi overrides and isolates, private use, unassigned, surrogates), collapse white space, NFC-normalize, truncate user-controlled parts to 60 code points with `…`, and the whole subject to 120. Names are already restricted to displayable code points at input (`OrganizationNameRequest`, `ProjectNames`, `ApiKeyRequest`); the sanitizer is the second layer for older or operator-written rows.
- **Headers.** The envelope is JSON to Resend, not a raw SMTP message, so header injection through a value is not possible; the sanitizer still applies. `from` (`"${from-name}" <from-address>`) and `reply-to` come from validated configuration only. No custom headers other than Resend `tags` with bounded values (`kind`, `environment`); no `List-Unsubscribe` (mandatory transactional mail; **VERIFY AT IMPLEMENTATION** that the bulk-sender requirements of the large mailbox providers do not apply at this volume and for these kinds).
- **Replies** (review L8). `reply-to` should name a monitored support mailbox (E7 sets it). When it is empty, replies go to `from-address`, whose domain receives no mail unless Resend receiving is configured, so the footer then says "Replies to this address are not read"; the template chooses the sentence from the configuration.
- **No secrets** other than the invitation link: API key mails carry the public prefix and the key's name, never the key or its hash; secret-rotation mails never carry the secret.
- **Product name.** `hookrelay.notification.email.product-name` (default `HookRelay`) is the only place the brand appears in templates; a rebrand is one configuration change plus the from-name.

### 8.4 Transactional cancellation (review M8)

`EmailNotificationService.cancelForSubjects(organizationId, INVITATION, invitationIds, reason)`: `UPDATE email_messages SET state = 'CANCELLED', last_error_code = ?, terminal_at = ?, content_* = NULL WHERE organization_id = ? AND subject_type = 'INVITATION' AND subject_id = ANY(?) AND state IN ('PENDING', 'RETRY_SCHEDULED')`, called in the same transaction, after the invitation rows change, by:

| Path | Reason |
|---|---|
| `InvitationService.revoke` | `INVITATION_CLOSED` |
| `InvitationService.create` replacing an open invitation (and so every resend) | `TOKEN_REPLACED` |
| `InvitationService.accept` (the reminder) | `INVITATION_CLOSED` |
| `MembershipService` revoking a removed or demoted creator's invitations | `INVITATION_CLOSED` |
| `OrganizationDeactivationService` (`revokeAllOpen`) | `ORGANIZATION_DEACTIVATED` |
| `MembershipService.remove` (a removed or departing member's own waiting mails of the organization except the deactivation notice, `EmailNotificationService.cancelForRecipient`, before the removal's notices are queued; features review M2 and re-review N2) | `RECIPIENT_INELIGIBLE` |
| A.7's sweep of a deleting user's verified address, and offboarding transaction 2 (Section 14.2) | `RECIPIENT_DELETED` |

A `SENDING` row is not touched (its worker owns it); the send-time check is the backstop for it and for operator SQL. Every row of this table has its own integration test (R7, Section 18 E3 and E4); cancellation wipes the content and the token hash in the same statement (R8). Each revocation statement of `InvitationRepository` that returns the revoked IDs passes them on; `revokeAllOpen` gains a `RETURNING id`.

### 8.5 Parameter lookups (review L3)

All lookups are reads in the triggering transaction, scoped by the authorized organization and project:

- **Organization and project names:** `OrganizationRepository.findActive` (or the locked row the service already read) and `ProjectRepository.find(organizationId, projectId)`.
- **Actor email:** a console request's `ConsoleContext.require().userId()` → `users.email`; a machine request's `TenantContext.require().actor()` is an `ApiKeyActor(apiKeyId)` → `api_keys.key_prefix` by `(project_id, id)`, rendered as "API key `hr_live_<prefix>`".
- **API key name and prefix:** `ConsoleAuditLog.apiKeyCreated` passes the prefix; the name, and for a revocation the prefix and the creator's user ID, come from `ApiKeyRepository.find(projectId, apiKeyId)` (`organization` may depend on `auth`).
- **Endpoint host:** `organization` may use only the listener interfaces of `endpoint.application`, so `EndpointMutationListener.onSecretRotated` gains a third argument, the stored URL of the row `EndpointService.rotateSigningSecret` just updated; `SecurityMail` renders only its host (`URI.getHost()`), parsed inside the notification's failure handling, so a stored URL that does not parse is a counted notification failure and never fails the rotation (features review L1; first the service computed the host, and such a URL answered 500); `NoOpEndpointMutationListener` and the tests follow.
- **Recipients:** `MembershipRepository.verifiedRecipients(organizationId, roles, limit)` (one statement joining memberships and users with D-E14's predicate, ordered owners first, then by membership age).

---

## 9. Secret handling

### 9.1 Encryption of the envelope

- `security.EmailContentCipher` encrypts the envelope's canonical JSON (UTF-8; `tools.jackson` mapper configured by Boot, records serialized in component order) with AES-256-GCM, a fresh 96-bit nonce from `SecureRandom`, a 128-bit tag, under the **current** master key of `hookrelay.signing.encryption-key`; it writes the key version beside the ciphertext.
- AAD (format 1 of this domain, 53 bytes): ASCII `hookrelay.notification.email-content` (36 bytes), the format byte `0x01`, then the message UUID (16 bytes, most then least significant 64 bits, big-endian). The kind is deliberately not part of it, so renaming a kind never breaks decryption. A ciphertext copied onto another row fails the tag check.
- The domain label differs from `hookrelay.endpoint.signing-secret`, so a signing-secret ciphertext can never authenticate as email content and vice versa, although both use the same key (domain separation by AAD; key separation by HKDF was considered, Section 9.5).
- Decryption looks the key up by stored version in the keyring; an unknown version fails the message (`CONTENT_UNAVAILABLE`) without logging content.
- `MasterKeyring` is extracted from `AesGcmSigningSecretService` without changing its behaviour: test vectors (fixed key, nonce and plaintext) pin the format-2 AAD bytes and ciphertexts before and after the extraction (`givenPinnedVectors_whenEncryptedAfterKeyringExtraction_thenBytesUnchanged`).

### 9.2 Where the token lives

| Place | Form | Lifetime |
|---|---|---|
| `organization_invitations.token_hash` | SHA-256 hex (unchanged) | until R9 deletes the closed invitation |
| `email_messages.subject_fingerprint` | the same SHA-256 hex | until R11 deletes the row |
| `email_messages.content_ciphertext` of `INVITATION` | AES-256-GCM | from creation until the message is terminal (normally seconds) |
| `email_messages.content_ciphertext` of `INVITATION_REMINDER` | AES-256-GCM | from creation until the reminder is terminal (sent at 72 h, or cancelled when the invitation closes; at most the invitation's TTL) |
| JVM memory | plaintext | the create request, and the worker's send of that message |
| Logs, metrics, traces, audit details, API responses | **never** | — |

Tests capture logs across creation, sending, retry, failure and cancellation and assert the token, the link and the recipient address are absent (`givenInvitationEmailLifecycle_whenLogsCaptured_thenNoTokenLinkOrAddress`).

### 9.3 Reminder choice (D-E12)

| | Store the token encrypted in the scheduled reminder (chosen) | Rotate the token when the reminder is sent |
|---|---|---|
| UX | The first email's link and the reminder's link are the same and both work until acceptance or expiry. | The first email's link dies at the reminder; an invitee who opens the older email gets the uniform 404. |
| At-rest exposure | Ciphertext for up to 72 h (the reminder delay) plus its retry window, in one row; useless without the master key. | Ciphertext only during send windows. |
| Value of a stolen token | Low: acceptance also needs a Keycloak session whose **verified** email equals the invited address (A.4 H.3 step 5). Whoever can read the invitee's mailbox already has the link. | Same. |
| Moving parts | None beyond the outbox: a row with a later `available_at`, cancelled in the closing transaction (Section 8.4) and by the send-time check. | A reminder sweep job (an eighth scheduler loop or a second port), a token update in `organization_invitations` from the worker, and a new audit action. |

The residual risk of the chosen option is an attacker who holds both a database copy and the master key during the reminder window **and** a verified Keycloak account for the invited address; that attacker could equally read every endpoint signing secret. Manual resend rotates the token (re-invitation), which is what an admin wants when a link was sent to the wrong person or leaked.

### 9.4 Master-key rotation

ADR-010's procedure (`docs/runbooks/signing-master-key-rotation.md`) gains one step: a retired key stays in `decryption-keys` until `SELECT count(*) FROM email_messages WHERE content_key_version = ? AND state IN ('PENDING', 'SENDING', 'RETRY_SCHEDULED')` is 0, which happens on its own within the invitation TTL (7 days) plus `max-age`. In an emergency rotation the operator may remove the key earlier; the remaining messages fail with `CONTENT_UNAVAILABLE` and the affected invitations are re-sent by re-inviting. The startup re-encryption job is not extended to email rows (their life is short).

### 9.5 Alternatives considered

- **HKDF sub-key per purpose** (JDK 25's `javax.crypto.KDF`): stronger key separation, but a second derivation path and its own test vectors for little gain over AAD domain separation with random nonces at this volume; can be adopted later without a data migration by bumping the domain's format byte.
- **Storing only the token encrypted, rendering at send time:** rejected in D-E11 (idempotent body, plaintext personal data at rest).
- **Separate key for email content:** a new secret to render, rotate and back up; rejected for the same reason as HKDF.

### 9.6 The Resend API key

- A file secret only: `/run/secrets/hookrelay.notification.email.resend.api-key` through the configtree; never an environment variable, never in YAML, `.env` or Compose. `ResendProperties.toString()` redacts it; the key is held only inside `ResendClient`, the `Authorization` header is set per request and never logged (Apache HC5 wire logging stays off; a test asserts the header and key are absent from captured logs at DEBUG).
- Least privilege on Resend's side: a key with `sending_access`, restricted to the sending domain (verified, Section 17). One key per environment (staging, beta/production) and a different key from Keycloak's and Alertmanager's SMTP passwords: `render-secrets.sh` and `deploy.sh` refuse `resend-api-key` equal to `keycloak-smtp-password` or `alertmanager-smtp-password` (deferred review M5, applied at the rebase onto the monitoring stack).

---

## 10. API and UI changes

### 10.1 Console API (`docs/openapi.yaml`)

| Operation | Change |
|---|---|
| `POST /v1/console/organizations/{organizationId}/invitations` | 201 body `CreatedInvitation {invitation: Invitation}` — **`acceptUrl` removed**. The response no longer contains a secret; `Cache-Control: no-store` stays. The 429 description adds the new quotas and caps (Section 15). Behaviour otherwise unchanged (A.4 H.1), including replacement of an open invitation. |
| `GET …/invitations` | `Invitation` gains `delivery`. |
| `DELETE …/invitations/{invitationId}` | unchanged; the invitation's waiting messages are cancelled in the same transaction (Section 8.4). |
| `POST /v1/console/invitations/accept` | unchanged; the reminder is cancelled in the same transaction. |

`Invitation.delivery` (required, `additionalProperties: false`): `{"status": "QUEUED" | "SENT" | "FAILED" | "NOT_SENT", "updatedAt": date-time | null}` from the newest `INVITATION` message of the invitation, read by `EmailDeliveryStatusQuery(organizationId, invitationIds)` with `organization_id = ?` in its predicate (review M7): `QUEUED` for `PENDING`, `SENDING`, `RETRY_SCHEDULED`; `SENT` (accepted by the provider, not proof of inbox delivery: the UI says so; with bounce and complaint webhooks deferred, an address on Resend's suppression list may also show `SENT`, see the VERIFY item of Section 17); `FAILED`; `NOT_SENT` for `CANCELLED` or no message (invitations created before V36, or email disabled). The reminder's state is not exposed.

Compatibility (AGENTS.md section 11, D-E20): the console API is internal and versioned with the dashboard. **The BFF and the backend must ship and deploy together** (review L6): an older BFF's zod schema requires `acceptUrl` and would show an error for every new invitation, and an older backend would leave the new BFF without `delivery`; `deploy.sh` deploys both images of one release (the backend's `HOOKRELAY_IMAGE` and the dashboard's `HOOKRELAY_FRONTEND_IMAGE`, each against its release digest file), but `deploy.sh --rollback` restores the backend only (`.last-good` records the backend's image; corrected by the review of 2026-12-12, M3), so going back across this release on a console host is a deployment of the earlier release's checkout with both of its images, never `--rollback` (`deploy/README.md`, "Going back to a release before this one": the `HOOKRELAY_EMAIL_*` lines and the store entry `resend-api-key` are removed first, and `resend-api-key` enters a host's store only once that host runs this release); the release notes say so. `info.description`'s change log records "console: `CreatedInvitation.acceptUrl` removed (E3)". The public machine API is unchanged. `OpenApiContractTest` proofs: the 201 without `acceptUrl`, `delivery` on list items for each status.

**Resend.** No new route: the dashboard's "Resend" posts the existing create with the invitation's address and role, which revokes the open invitation (reason `replaced`), cancels its waiting messages and issues a new one with a new token and a fresh TTL. It is charged to the quotas and caps of Section 15; the rank rule applies unchanged (an admin cannot resend an owner or admin invitation). A dedicated `POST …/invitations/{id}/resend` was considered and rejected: it would duplicate H.1's rules.

### 10.2 Dashboard (`frontend/`)

- `npm run gen:api` regenerates `src/server/backend/types.gen.ts` (inside the pinned `node:26.15.0` image, `NPM_CONFIG_USERCONFIG=/dev/null`, registry `https://registry.npmjs.org` only); `schemas.ts` drops `acceptUrl` and adds `delivery`; `dal/invitations.ts` drops the accept-link origin check.
- `src/app/(dashboard)/organizations/[organizationId]/invitations/actions.ts` returns `created {email, roleLabel, expiresAt}` without a link; `lib/form-state.ts` loses `created.acceptUrl`.
- `InvitationForm`: on success a `Banner` "Invitation sent to <address>. It expires <relative time>." No `OneTimeSecret` for invitations (it remains for API keys and signing secrets).
- `InvitationTable`: a column "Email" with a status badge (Queued, Sent, Failed, Not sent; "Sent" has the accessible description "Accepted by the email provider; delivery to the inbox is not confirmed"), and a "Resend" button for rows the actor may replace (display-only rank check in `permissions.ts`; the backend decides), behind a confirm dialog: "Send a new link to <address>? The earlier link stops working."
- E2E (review L5): `e2e/support.ts` `invite()` asserts "Invitation sent to" and reads the link from the fake Resend's mailbox (Section 18, E3); `invitations.spec.ts` (its seven link references), `audit.spec.ts`, `api-keys.spec.ts`, `e2e/routes.ts` and the a11y and keyboard specs that walk the invitation page are updated; the e2e override sets `worker.poll-interval` to 1 s so journeys do not wait 5 s per mail.
- `docs/design/dashboard.md` E.7 is updated with the copy; unit tests (`console-dal.test.ts`) follow.

---

## 11. Configuration

All keys are bound by `NotificationEmailProperties` (`@ConfigurationProperties("hookrelay.notification.email")`, `ignoreUnknownFields = false`; invalid values fail start-up). The values listed under Q-E06 (retention, reminder, `max-age`, `max-attempts`, the uncounted outcomes, the address, inviter and security caps, the auth pause) are **APPROVED 2026-12-12**, and the backends' daily budget of 60 across all environments is the maintainer's (R2; its split per environment and the per-environment defaults are D-E60's); the other defaults are PROPOSED and configuration-only. **Every limit** below has a documented default, unit and meaning (R1), is validated at start-up, and has boundary tests at limit − 1, limit and limit + 1 (Section 18).

| Key | Default | Unit / range | Sensitivity | Notes |
|---|---|---|---|---|
| `enabled` | `false` (`HOOKRELAY_EMAIL_ENABLED`) | boolean | — | prod: no default (`CFG-EMAIL-EXPLICIT`); false → enqueue writes `CANCELLED EMAIL_DISABLED` without content, token hash or address (review L2 of E5), no loop |
| `provider` | `resend` (`local` profile: `capture`) | `resend` \| `capture` | — | prod: `resend` only (`CFG-EMAIL-PROVIDER`) |
| `from-address` | — (`HOOKRELAY_EMAIL_FROM_ADDRESS`) | address on the sending domain | — | required when enabled; e.g. `notifications@notify.example.com` in examples; per host the environment's domain (D-E59): `notify.beta.hook-relay.dev`, `notify.staging.hook-relay.dev`, `notify.hook-relay.dev` |
| `from-name` | `HookRelay` | 1..64, displayable, no `"` `<` `>` | — | |
| `reply-to` | empty (`HOOKRELAY_EMAIL_REPLY_TO`) | address | — | a monitored support mailbox is recommended (Section 8.3) |
| `product-name` | `HookRelay` | 1..40, displayable | — | the only brand string in templates |
| `environment-tag` | `${HOOKRELAY_ENVIRONMENT:local}` | `[A-Za-z0-9_-]{1,32}` (Resend's tag alphabet, D-E57) | — | Resend tag; also in the footer of non-production mails |
| `worker.instance-id` | `<hostname>-<pid>` | `[A-Za-z0-9._:-]{1,80}` | — | lease owner |
| `worker.poll-interval` | `5s` | 1 s..1 min | — | fixed delay between ticks (e2e: 1 s) |
| `worker.batch-size` | `3` | 1..20 | — | rows per claim |
| `worker.max-batches-per-tick` | `4` | 1..20 | — | |
| `worker.tick-budget` | `60s` | 1 s..100 s | — | no new claim after this much of a tick; startup rules of Section 7.2 |
| `worker.lease` | `120s` | 30 s..10 min | — | startup rules of Section 7.2 |
| `worker.min-send-interval` | `1s` | 0..10 s | — | pacing per instance: at most one request per second, 3 of the shared team's 10 requests/s for three environments (D-E61) |
| `retry.max-age` | `23h` | 1 h..23 h | — | **the governing bound**, from first due (D-E08) |
| `retry.max-attempts` | `40` | 1..100 | — | safety stop on counted failures (`retry_step`: errors, timeouts, unexpected failures, crashed attempts; D-E66); startup rule: above what the backoff fits into `max-age` |
| `retry.base` | `30s` | 1 s..10 min | — | |
| `retry.cap` | `1h` | ≥ base, ≤ 6 h | — | |
| `retry.max-retry-after` | `1h` | 0..6 h | — | clamp of `retry-after` |
| `holds.auth-pause` | `5m` | 1 min..1 h | — | first instance pause after a 401/403; doubles per repeat |
| `holds.auth-pause-max` | `30m` | ≥ auth-pause, ≤ 6 h | — | longest auth pause |
| `holds.quota-recheck` | `1h` | 1 min..6 h | — | re-check interval of a monthly quota hold (D-E48) |
| `budget.daily-limit` | `20` (`HOOKRELAY_EMAIL_BUDGET_DAILY`) | emails per UTC calendar day, 0 (off: a plan without a daily quota) to 1,000,000 | — | this environment's share of the backends' 60 per day (R2) on the shared team (Section 7.5, D-E60): beta 40, staging 20 |
| `budget.monthly-limit` | `500` (`HOOKRELAY_EMAIL_BUDGET_MONTHLY`) | emails per rolling 31 days (D-E45), 0 (off) to 100,000,000; greater than 0 while email is enabled (`deploy.sh`, review M2) | — | this environment's share of the backends' 1,500 per month (D-E45, D-E60): beta 1,000, staging 500 |
| `invitations.reminder-after` | `72h` | 1 h..29 d; `0` disables reminders | — | |
| `invitations.reminder-min-remaining` | `24h` | 1 h..7 d | — | |
| `limits.recipients-per-event` | `25` | recipients, 1..100 | — | most recipients of one security event (D-E14) |
| `limits.invitation-emails-per-organization-address` | `3` | invitation-kind emails (invitations and reminders) to one address from one organization per `limits.recipient-window`, 1..100 | — | Section 15, R6 |
| `limits.invitation-emails-per-address` | `10` | the same, across all organizations, ≥ the per-organization value, ≤ 1000 | — | Section 15, R6 |
| `limits.recipient-window` | `24h` | 1 h..7 d | — | trailing window of both address caps |
| `limits.security-emails-per-organization` | `100` | security-kind emails other than signing-secret rotations enqueued per organization per `limits.security-window`, 1..10000 | — | approximate under concurrency (Section 15) |
| `limits.security-window` | `1h` | 1 min..24 h | — | trailing window of the security cap and of its rotation bucket |
| `limits.rotation-emails-per-organization` | `20` (D-E69 as amended, confirmed 2026-12-13) | `ENDPOINT_SIGNING_SECRET_ROTATED` emails one recipient may get from one organization per `limits.security-window`, 1..10000 | — | per recipient, however large the group: a burst of rotations never suppresses the other security kinds (Section 15) |
| `resend.base-url` | `https://api.resend.com` | https URI, no path, query, fragment, user info | — | prod: exactly this value (`CFG-EMAIL-RESEND`); there is no SSL-bundle or trust-store setting (D-E17) |
| `resend.api-key` | — | `re_` + letters, digits, `_`; **VERIFY AT IMPLEMENTATION** the exact shape | **secret**, file only | `/run/secrets/hookrelay.notification.email.resend.api-key` |
| `resend.connect-timeout` | `3s` | 100 ms..10 s | — | |
| `resend.response-timeout` | `10s` | 1 s..30 s | — | |
| `resend.total-timeout` | `15s` | ≥ response-timeout, ≤ 60 s | — | watchdog abort, as `SsrfSafeWebhookTransport` |
| `resend.max-response-bytes` | `65536` | 1 KiB..1 MiB | — | |
| `resend.max-connections` | `4` | 1..16 | — | |
| `capture.directory` | no default in `application.yml`; `application-local.yml`: `${HOOKRELAY_EMAIL_CAPTURE_DIR:${java.io.tmpdir}/hookrelay-email-capture}` | absolute path | local only | required when `provider=capture`; refused under prod |
| `capture.max-files` | `200` | 1..10000 | — | oldest files deleted beyond it (keeps a small tmpfs from filling) |

Other keys changed: `spring.task.scheduling.pool.size` 6 → 7 (comment lists loop 7 "email"); `hookrelay.console.rate-limit.actions` gains `invitation-email-user` (50 per 24 h, **APPROVED 2026-12-12** with Q-E06's inviter quota); `hookrelay.retention.email-message-age` `30d` (at least 7 d). Links use `hookrelay.console.dashboard-base-url` (D-E16).

Guard rules (labels; numbers at implementation):

| Label | Rule under `prod` | Test |
|---|---|---|
| `CFG-EMAIL-EXPLICIT` | `hookrelay.notification.email.enabled` must be set to true or false | `givenProdWithoutEmailEnabled_whenPostProcessEnvironment_thenFailsWithCfgEmailExplicit` |
| `CFG-EMAIL-PROVIDER` | enabled ⇒ `provider` is `resend`; `capture` and `capture.directory` refused | `givenProdWithCaptureProvider_whenPostProcessEnvironment_thenFailsWithCfgEmailProvider` |
| `CFG-EMAIL-RESEND` | enabled ⇒ `resend.api-key` non-blank, `resend.base-url` exactly `https://api.resend.com`, `from-address` set | `givenProdWithoutResendKey_whenPostProcessEnvironment_thenFailsWithCfgEmailResend`, `givenProdWithOtherResendBaseUrl_whenPostProcessEnvironment_thenFailsWithCfgEmailResend` |
| `CFG-EMAIL-CONSOLE` | `hookrelay.console.enabled=true` ⇒ email enabled (Q-E01; lands in E3, D-E51; implemented as CFG-21) | `givenProdConsoleEnabledEmailDisabled_whenPostProcessEnvironment_thenFailsWithCfgEmailConsole` |
| `CFG-EMAIL-BUDGET` | enabled ⇒ `budget.monthly-limit` is not 0 (0 would mean no monthly limit; every Resend plan has a monthly quota); a daily 0 stays allowed (review M2 of the deployment; implemented as CFG-22) | `givenProdEmailEnabledWithMonthlyBudgetOff_whenPostProcessEnvironment_thenFailsWithCfg22`, `givenProdBudgetsTheGuardAllows_whenPostProcessEnvironment_thenPasses` |

The guard's messages name properties only, never values (G11). The capture sender additionally refuses construction when the `prod` profile is active (defence in depth, tested).

**Local development** (review L2; corrected at E2, D-E56). The `local` profile sets `enabled: true`, `provider: capture` and a placeholder sender. Under `./gradlew bootRun` the files go to the JVM's temporary directory. In the local `docker-compose.yml` the backend container's filesystem is writable (the read-only container with the 32 MB `/tmp` tmpfs is the frontend), so no bind mount is added: the files land in `/tmp/hookrelay-email-capture` inside the backend container and the developer reads the newest `<message-id>.txt` with `docker compose exec backend sh -c 'cat "$(ls -t /tmp/hookrelay-email-capture/*.txt | head -n 1)"'` (`docs/configuration.md`, "Local email capture"). Files are mode 0600, at most 64 KiB each and at most `capture.max-files`; the capture sender logs only "Captured email message <id>". A dev-only HTTP endpoint that would serve links was rejected: it is an HTTP surface carrying secrets that a profile mistake could expose.

---

## 12. Deploy wiring

### 12.1 `deploy/bin/render-secrets.sh`

- Header inventory gains: `resend-api-key  optional  the backend's Resend API key (sending access, restricted to the sending domain); required by deploy.sh when HOOKRELAY_EMAIL_ENABLED=true`.
- `optional=(keycloak-smtp-password resend-api-key)`.
- One format case: `resend-api-key) LC_ALL=C grep -Eqx 're_[A-Za-z0-9_]{20,}' "$path" || fail "$name must be a Resend API key (re_...)"` (**VERIFY AT IMPLEMENTATION** the key alphabet and length against a real key without printing it); and a check that it differs from `keycloak-smtp-password` when both exist ("use separate Resend keys for the backend and Keycloak").
- The script still prints names only.

### 12.2 `deploy/compose.prod.yml` and the overlay

- `compose.prod.yml`, backend environment, one line: `HOOKRELAY_EMAIL_ENABLED: ${HOOKRELAY_EMAIL_ENABLED:?set true or false}`; the topology comment's `egress` line gains "and the transactional email API (`api.resend.com`, TCP 443, overlay `compose.email.yml`)" (review L4). Nothing else in the file changes.
- New `deploy/compose.email.yml` (added by `deploy.sh` only when enabled, because a Compose file secret whose file is missing stops the stack):

```yaml
# Backend transactional email (docs/EMAIL_PLAN.md, D-E25). Overlay of compose.prod.yml, added by
# deploy/bin/deploy.sh when HOOKRELAY_EMAIL_ENABLED=true. Egress: hr-egress, TCP 443 (unchanged policy).
services:
  backend:
    environment:
      HOOKRELAY_EMAIL_FROM_ADDRESS: ${HOOKRELAY_EMAIL_FROM_ADDRESS:?set the sender address on the sending domain}
      HOOKRELAY_EMAIL_FROM_NAME: ${HOOKRELAY_EMAIL_FROM_NAME:-HookRelay}
      HOOKRELAY_EMAIL_REPLY_TO: ${HOOKRELAY_EMAIL_REPLY_TO:-}
      # This environment's share of the shared Resend team (docs/EMAIL_PLAN.md Section 7.5).
      HOOKRELAY_EMAIL_BUDGET_DAILY: ${HOOKRELAY_EMAIL_BUDGET_DAILY:-20}
      HOOKRELAY_EMAIL_BUDGET_MONTHLY: ${HOOKRELAY_EMAIL_BUDGET_MONTHLY:-500}
    secrets:
      - source: resend-api-key
        target: hookrelay.notification.email.resend.api-key
secrets:
  resend-api-key:
    file: ${HOOKRELAY_SECRETS_DIR:?set the root-owned 0700 secrets directory}/resend-api-key
```

`application-prod.yml` maps `hookrelay.notification.email.enabled: ${HOOKRELAY_EMAIL_ENABLED}` (no default) and the from/reply-to variables.

### 12.3 `deploy/bin/deploy.sh`, `.env.prod.example`, upgrade note, checks

- `required_settings` gains `HOOKRELAY_EMAIL_ENABLED`; it must be `true` or `false`; when true: `HOOKRELAY_EMAIL_FROM_ADDRESS` set, of address shape, not on a placeholder domain (D-E62; likewise a non-empty `HOOKRELAY_EMAIL_REPLY_TO`) and on the environment's sending domain (D-E62 as extended by review M1: `notify.<HOOKRELAY_ENVIRONMENT>.<domain>` on the beta and staging, `notify.<domain>` in production, never `notify.beta.` or `notify.staging.` there), the secret file `resend-api-key` present, non-empty, root-owned, mode 0444 (the `keycloak-smtp-password` checks), and `compose_files+=(-f "$email_file")`. With `HOOKRELAY_CONSOLE_ENABLED=true` and email false, `deploy.sh --check` fails with the same message as `CFG-EMAIL-CONSOLE`, before any container starts.
- `deploy/.env.prod.example` (placeholders only): `HOOKRELAY_EMAIL_ENABLED=false`, `HOOKRELAY_EMAIL_FROM_ADDRESS=notifications@notify.example.com`, `HOOKRELAY_EMAIL_FROM_NAME=HookRelay`, `HOOKRELAY_EMAIL_REPLY_TO=`, `HOOKRELAY_EMAIL_BUDGET_DAILY=20`, `HOOKRELAY_EMAIL_BUDGET_MONTHLY=500`, with comments naming each environment's sending domain (D-E59) and share (D-E60) and pointing to Section 7.5's split of the shared team.
- **Upgrade note** (D-E28, review H2) in `deploy/README.md` ("Mandatory upgrade: transactional email (v0.4.0)") and the release notes `docs/release-notes/v0.4.0.md` (its `## Mandatory upgrade steps`, the release-notes process of the monitoring stack, #95; deferred review M4, applied at the rebase): add `HOOKRELAY_EMAIL_ENABLED=false` to the host's `deploy/.env.prod` before deploying on a host whose console is disabled; a host with the console enabled (the beta host since v0.3.0) needs `true` and the prerequisites of D-E28 first (D-E72, Confirmed by the maintainer, 2026-12-14). The note also says (review of 2026-12-12, M3 and its upgrade-note findings): add the line right after the checkout, because the scheduled jobs interpolate `compose.prod.yml` and fail on the missing variable in between; turning email on needs the domain's DNS records (DKIM, SPF and MX on `send.<sending domain>`, DMARC `p=none` first), the environment's share (the beta's 40 and 1,000), and the store entry `resend-api-key` only once the host runs this release, rendered with the identity piped into `unlock.sh --render-only`; and "Going back to a release before this one" removes the `HOOKRELAY_EMAIL_*` lines and that store entry first and never uses `deploy.sh --rollback` on a console host.
- `scripts/verify-compose-prod.py`: static rules for the overlay (secret target name, no API key in any environment value) and the merged model; its tests cover enabled and disabled; its `--live` mode runs with email enabled through the generated fake-Resend override (Section 18, E3).
- `docs/secrets.md`: inventory row for `resend-api-key` (owner operator; rotation on a trigger and yearly; blast radius: sending mail as the notify domain; runbook `docs/runbooks/email-delivery.md`), environment matrix and injection table rows.

### 12.4 Egress

`from_egress` admits TCP 443 to any address outside `bogons_v4` and `platform_v4`, and drops IPv6. `api.resend.com` resolves to public Cloudflare IPv4 addresses (observed 2026-12-12), so the backend reaches it with **no nftables rule change**. The file's header comment for `egress` gains "outbound webhooks and the transactional email API (fixed, operator-configured destination)" (review L4); the policy digest changes with the comment, so the host reloads the policy as for any policy edit. Unlike webhook destinations, the Resend destination is fixed and not customer-supplied, so no SSRF validator runs on it; the guard pins the base URL in production. In E7, `deploy/egress/verify-egress.sh` proves the egress network's policy (a throwaway container beside the backend completes a TLS handshake on 443 and is dropped elsewhere), and the email runbook's Diagnosis probe connects from the backend container itself to `api.resend.com:443`, without a request or a credential (corrected by the review of 2026-12-12: the script does not probe 443 from the backend's own address).

---

## 13. Observability, alerts and runbooks

### 13.1 Meters (all tags bounded; no address, ID or free text)

The names are stable (R9): the monitoring stack (ADR-040, another branch) scrapes them. One new tag key, `kind`, joins `HookRelayMeters.TAG_KEYS`; every other tag uses an existing key.

| Meter | Type | Tags | Meaning |
|---|---|---|---|
| `hookrelay.email.messages` | counter | `kind` (11 values), `outcome` = `enqueued`, `sent`, `retried`, `failed`, `cancelled`, `suppressed`, `enqueue_failed`, `reason` (the bounded cancel, failure and suppression reasons in lower case, `none` otherwise) | lifecycle transitions; `suppressed` and `enqueue_failed` count D-E29's and Section 15's skipped notifications |
| `hookrelay.email.provider.requests` | counter | `outcome` = `accepted`, `rate_limited`, `quota_exceeded`, `auth_failure`, `rejected`, `idempotency_conflict`, `server_error`, `connection_error`, `timeout` | one per provider call |
| `hookrelay.email.provider.duration` | timer | — | provider call latency |
| `hookrelay.email.queue.depth` | gauge (sampled) | `status` = `pending`, `retry_scheduled`, `sending` | saturating counts (cap 100,000) |
| `hookrelay.email.queue.oldest_due_age_seconds` | gauge (sampled) | — | age of the oldest **due** waiting row (scheduled reminders do not count until due) |
| `hookrelay.email.hold` | gauge | `reason` = `auth`, `quota` | 1 while this instance's hold of that type is active |
| `hookrelay.email.budget.daily_remaining`, `hookrelay.email.budget.monthly_remaining` | gauge (sampled) | — | budget left in the current UTC day and the rolling 31-day window; not registered while that window is off |
| `hookrelay.email.fenced` | counter | — | outcomes dropped because the lease was lost |
| `hookrelay.scheduler.loop.*` | existing | `loop="email"` | through `LoopMetrics`; held ticks count as successful |

The sampled gauges are refreshed at the end of a tick at most every 30 s (the outbox's `metrics-sample-interval` idiom), never per request.

### 13.2 Logs

Structured lines at INFO for sent, retried, failed and cancelled messages with `emailMessageId`, `kind`, `organizationId` (when present), `attempt`, `outcome`, `errorCode`, `durationMs`, and the request ID of the enqueueing request (`request_id` column) for correlation. Never logged: the address (in any form), subject, body, link, token, API key, `Authorization` header, Resend's error message text (only its `name`). `docs/observability.md` "Never logged" gains these items.

### 13.3 Alert rules (`deploy/alerts/hookrelay.rules.yml`) and `promtool` tests

The rules live in a separate `hookrelay-email` group of the rules file (coordination with the monitoring branch), each with a firing and a non-firing `promtool` scenario in `deploy/alerts/tests/hookrelay.rules.test.yml` and a runbook anchor (R9).

| Alert | Expression (sketch) | Severity | Runbook anchor |
|---|---|---|---|
| `HookRelayEmailProviderAuthFailing` | `max(hookrelay_email_hold{reason="auth"}) == 1` or `increase(hookrelay_email_provider_requests_total{outcome="auth_failure"}[10m]) > 0` | critical | `#provider-authentication` (key revoked, suspended, domain unverified) |
| `HookRelayEmailProviderUnavailable` | `sum(hookrelay_email_queue_depth{status="retry_scheduled"}) > 0` and `sum(increase(hookrelay_email_provider_requests_total{outcome=~"server_error\|connection_error\|timeout"}[2h])) > 0` and `sum(increase(hookrelay_email_provider_requests_total{outcome="accepted"}[2h])) == 0`, for 30 m (revised by the review of 2026-12-12, H1: the earlier "at least 5 failures in 15 min" never fired at beta volume, because the backoff spaces a message's requests up to an hour apart and the due-age gauge reads 0 between retries) | warning | `#provider-unavailable` |
| `HookRelayEmailQuotaOrBudgetExhausted` (a quota 429 may follow another environment's, Keycloak's or Alertmanager's use of the shared team, D-E58) | `max(hookrelay_email_hold{reason="quota"}) == 1`, or `min(hookrelay_email_budget_daily_remaining) == 0` (or monthly) while `sum(hookrelay_email_queue_depth{status=~"pending\|retry_scheduled"}) > 0`, for 10 m | warning | `#quota-and-budget` |
| `HookRelayEmailQueueAgeWarning` | `max(hookrelay_email_queue_oldest_due_age_seconds) > 900` for 10 m | warning | `#queue-age` |
| `HookRelayEmailQueueAgeCritical` | `max(hookrelay_email_queue_oldest_due_age_seconds) > 3600` for 10 m; both queue-age alerts are silenced while `HookRelayEmailQuotaOrBudgetExhausted` or `HookRelayEmailProviderAuthFailing` fires (`deploy/observability/alertmanager.yml`) | critical | `#queue-age` |
| `HookRelayEmailQueueGrowth` | `sum(hookrelay_email_queue_depth{status=~"pending\|retry_scheduled"}) > 200` for 15 m | warning | `#queue-growth` |
| `HookRelayEmailFailures` | `sum(increase(hookrelay_email_messages_total{outcome=~"failed\|enqueue_failed"}[1h])) > 0` | warning | `#failed-messages` |

`HookRelaySchedulerLoopStalled` already covers the loop: its 120 s bound exceeds the longest tick, which the startup rule of Section 7.2 keeps at or below 110 s, and a held tick still records success.

### 13.4 Runbook `docs/runbooks/email-delivery.md`

Sections: diagnosis (meters, the `email_messages` queries by state and error code, Resend's dashboard logs), provider authentication (rotate the key: create a new sending-access key restricted to the domain, update the SOPS store, `unlock.sh`/`render-secrets.sh`, `deploy.sh --recreate-backend`, revoke the old key; released messages resume on their own within `max-age`), queue age and growth (Resend outage: check the status page; the queue keeps retrying about hourly until `max-age`), provider unavailable, quota and budget (raise the plan or the environment's budget share; held messages resume at the next window and expire after their deadline), domain verification and DNS, suppressed recipients (Resend's suppression list; the dashboard may show "Sent"), abuse (phishing-shaped organization names, Section 16 T4), leaked key (Section 16, T1), and "a recipient says they got two copies" (Section 7.4). `docs/runbooks/README.md` and `scripts/check-runbooks.py` gain the entry; `signing-master-key-rotation.md` gains Section 9.4's step.

---

## 14. Retention and erasure

### 14.1 Retention rule R11

`RetentionRule.EMAIL_MESSAGES`, after R10, batched like the others:

```sql
DELETE FROM email_messages
WHERE id = ANY (ARRAY(
    SELECT m.id FROM email_messages m
    WHERE m.terminal_at IS NOT NULL AND m.terminal_at < now() - ?::interval
      AND (m.state <> 'SENT' OR m.sent_at < now() - interval '32 days')
    ORDER BY m.terminal_at
    LIMIT ?
    FOR UPDATE SKIP LOCKED))
```

- Terminal rows (`SENT`, `FAILED`, `CANCELLED`) are deleted `email-message-age` (30 d, **APPROVED 2026-12-12**, Q-E06) after `terminal_at`, a `SENT` row no earlier than 32 days after `sent_at` (`RetentionStore.SENT_EMAIL_MIN_AGE`, D-E45: the budget's rolling 31-day window plus a day of clock margin), so retention never deletes a row the budget still counts; their content was already wiped at the terminal transition, so what ages out is metadata: kind, organization, recipient address (if not erased), outcome, provider ID.
- Non-terminal rows are never deleted by retention; the worker's expiry makes them terminal by `expires_at`.
- `RetentionPlanIntegrationTest` shows the statement walks `idx_email_messages_terminal`; `givenTerminalEmailOlderThanThirtyDays_whenRetentionRuns_thenDeleted`, `givenPendingEmail_whenRetentionRuns_thenKept`.
- Backups: a restored backup can contain email rows (encrypted content of non-terminal rows, addresses of terminal ones); `docs/operations/backup-restore.md` notes that a restore may resend messages that were pending at backup time (Section 7.4).

### 14.2 Erasure of a deleted user's address (review M5)

Erasure does not depend on retention (which is off on the beta until the backup drill):

1. **Offboarding transaction 2** (A.7, the anonymising transaction) calls `EmailNotificationService.eraseForDeletedUser(userId, confirmedAddress)`, which, under the locks transaction 2 already holds:
   - cancels (`RECIPIENT_DELETED`) every waiting row with `recipient_user_id = ?` except the `ACCOUNT_DELETION_REQUESTED` row, and every waiting invitation row with `recipient_address = ?` (the confirmed address; such invitations were revoked by A.7's sweep in the same transaction, Section 8.4);
   - sets `recipient_address = NULL` on every **terminal** row with `recipient_user_id = ?` or, for invitation kinds (whose `recipient_user_id` is NULL), with `recipient_address = ?` (only when the address is live-confirmed, as A.7's sweep requires).
   - first marks every non-terminal row it takes (`erasure_pending`, review L3 of the E3 to E6 review, ordered so by core re-review N2), in the same transaction, which so holds their row locks; a **sending** row's worker owns it, so the erasure finishes when the row leaves `SENDING`, and since the worker's fenced write waits for the erasure's lock the row cannot go back to waiting unmarked between the mark and the cancellation (test `givenWorkerReleasesTheRowBetweenErasureStatements_whenErased_thenStillCancelledNotSent`). The terminal transition clears the address; a row that goes back to waiting (a retryable failure, a release, lease recovery) is never claimed again, and the next tick's housekeeping cancels it `RECIPIENT_DELETED` with its content, token hash and address. The request in flight during the erasure may still deliver one email.
2. **The deletion notice itself** is usually still waiting when transaction 2 commits (`requestDeletion` normally finalises in the same request). It is sent afterwards (the send-time policy allows a `DELETED` recipient), and the statement that makes it terminal NULLs its address because its recipient user is `DELETED` (rule 1 of Section 7.1).
3. Tests: `givenAccountDeleted_whenTransactionTwoCommits_thenOtherMailsCancelledAndTerminalAddressesErased`, `givenDeletionNoticeSentAfterAnonymisation_whenTerminal_thenAddressErased`, `givenInvitationRowsToDeletedAddress_whenErased_thenAddressNullDespiteNoRecipientUser`, `givenInvitationRowSendingDuringErasure_whenAccepted_thenSentWithAddressErased`, `givenInvitationRowSendingDuringErasure_whenRetryable_thenCancelledNotSentAgain`, `givenRetentionDisabled_whenAccountDeleted_thenNoAddressRemainsForUser`.

---

### 14.3 What a terminal row keeps for 30 days (R8)

The terminal transition (sent, failed, cancelled, expired) clears `content_ciphertext`, `content_nonce`, `content_key_version` (the rendered mail and, for invitations, the token), `subject_fingerprint` (the token's hash) and `locked_by`/`locked_until`. Token rotation (re-invitation) cancels the replaced invitation's mails in the same transaction, so it clears them too. What stays, each needed:

| Column | Why it is kept |
|---|---|
| `id` | correlates the row with log lines and with Resend's own records |
| `kind`, `template_version` | which mail and which template a support request is about; metrics by kind |
| `priority` | none after the terminal state; kept because it is not personal data and a column-level update would cost a write per row |
| `organization_id` | tenant scoping of the delivery-status query and of support access |
| `recipient_user_id` | targets erasure when that user is deleted (Section 14.2); NULL for invitations |
| `recipient_address` | the recipient caps count invitation-kind mails per address over 24 h (Section 15); support ("was it sent to me?") and abuse reports for 30 days; cleared for deleted users (Section 14.2) |
| `subject_type`, `subject_id` | the invitation's delivery status in the dashboard; no personal data |
| `dedupe_key` | the unique constraint against double enqueue; it holds identifiers only |
| `state`, `last_error_code`, `attempts`, `retry_step` | the outcome and its cause, for support and the runbook |
| `provider`, `provider_message_id` | lets support find the message in the provider's logs |
| `request_id` | correlates with the request that caused the mail |
| `created_at`, `available_at`, `expires_at`, `sent_at`, `terminal_at` | timeline, the sending budget (`sent_at`), the caps and retention (`terminal_at`) |

## 15. Abuse limits

Goal: a compromised or malicious admin cannot use HookRelay as a spam relay, a third party cannot block an address across organizations cheaply, and a compromised API key cannot flood an organization's owners.

| Control | Subject | Limit (**APPROVED 2026-12-12**, Q-E06) | Where and how | Over the limit |
|---|---|---|---|---|
| `invitation-create` (existing, A.8) | organization | 30 per hour | `ConsoleActionLimiter`, charge-on-success | 429 `console-rate-limited` |
| `invitation-email-user` (new `ConsoleAction`, subject `USER`) | inviting user | 50 per 24 h | `ConsoleActionLimiter`, charge-on-success, after `invitation-create` | 429 `console-rate-limited` |
| Per (organization, address) | invited address in this organization | 3 per `limits.recipient-window` (24 h) | the address's **recipient load** (below) from this organization, at creation **under the address advisory lock** the creation already holds, and again at each reminder's send time (R6) | creation: 429 `console-rate-limited`, `Retry-After` from the oldest counted row; reminder: `CANCELLED` `RECIPIENT_LIMIT` (D-E47) |
| Global per address | invited address, all organizations | 10 per 24 h | the same load without the organization predicate | as above, with the same generic detail |
| `organization-create` (existing) | user | 5 per 24 h | — | bounds how many organizations one user can spread invitations over |
| Verified inviter | — | the console requires a verified email for every route except `/me` (A.2) | interceptor | 403 `email-not-verified` |
| Security notifications (rotations) | organization and recipient | 20 per hour per recipient (D-E69 as amended, confirmed 2026-12-13) | per event, the recipients who already have 20 `ENDPOINT_SIGNING_SECRET_ROTATED` rows of the organization created in the window (`GROUP BY recipient_user_id HAVING count(*) >= cap`), **without a lock**: each person gets at most 20 rotation notices an hour from one organization however large the group, and a burst of rotations (a script, a compromised key rotating in a loop) never suppresses role-change, API-key or member mails | that recipient's copy not enqueued, counted (`reason="security_cap"`); the WARN line is throttled per organization and bucket |
| Security notifications | organization | 100 per hour, signing-secret rotations excluded (they have the bucket above) | count of the organization's security-kind rows created in the last hour (`LIMIT cap + 1`), **without a lock**, before the insert; approximate under concurrency by design | notification not enqueued; `hookrelay.email.messages{outcome="suppressed"}`; one throttled WARN line per organization and hour; the business action is never refused (D-E29) |
| Recipients per event | event | 25 | enqueue | owners first, then admins, by membership age |
| Provider pacing | instance | `min-send-interval` 1 s (D-E61) | worker | a rate-limit 429 pauses the instance (shared backpressure) |

**Recipient load** (R6): the number of invitation-kind rows (`INVITATION` and `INVITATION_REMINDER`) to the address that are either `SENT` with `sent_at` inside the trailing window, or waiting or sending with `available_at <= :now` (due now). A reminder scheduled for later is not counted at creation; it is checked, counting itself as the next mail, when it becomes due. At creation the new invitation email is the next mail; so a creation is refused when `load + 1 > cap`. The send-time check of a reminder runs without the address lock and may overshoot by one under a concurrent creation (accepted, documented).

Lock order (AUTH_PLAN Section 5.6, "Combined order") is unchanged for invitations: the limiter rows (`invitation-create`, then `invitation-email-user`), then the address advisory lock, then the organization row; the address counts are plain reads after the lock. The security cap takes no lock and adds none to `ApiKeyManagementService`, `EndpointService` or the machine rotation path (review M3), so machine rotations are not serialized by it. Machine signing-secret rotations have no console quota (A.8); the security cap is what bounds their emails. Resend's own team limit (10 requests/s) and quotas, shared by every environment (D-E58), are a last line, not a control.

Residual risk of the global cap (review M2): users who together control at least four organizations (3 per organization) can exhaust an address's global 10 per day and block further invitations to it for 24 h; this needs several verified accounts or organizations and is visible in the audit log. A refused creation reveals only that "a quota" was reached, not which, so it does not tell an inviter that other organizations invited the address unless that inviter's own counts are clearly below the limits; this inference is accepted and documented.

---

## 16. Threat model

| # | Threat | Mitigations | Residual risk |
|---|---|---|---|
| T1 | **Leaked Resend API key** (host compromise, mistaken commit, log) | file secret only, never an environment variable; `sending_access` restricted to the notify domain (cannot read logs, emails, contacts or domains); separate keys per environment and from Keycloak's; secret scanning in CI; redacted `toString` and no header logging (tested); rotation runbook; DMARC on the notify domain so spoofing outside Resend fails | an attacker can send mail as the notify domain until the key is revoked; monitored through Resend's dashboard, not by HookRelay (no inbound feed) |
| T2 | **Provider compromise or insider at Resend** | content minimised (no secrets but the invitation link; key prefix only); invitation acceptance additionally needs a verified Keycloak identity for the invited address; 7-day TTL; no tracking subdomain, so links are not rewritten (E7 checks); Resend stores account data in the US (verified) — subprocessor and DPA decision Q-E03 | Resend sees recipient addresses, organization names and live invitation links; accepted as the cost of a hosted provider |
| T3 | **Email or header injection** | JSON API (no raw SMTP); addresses validated (printable ASCII addr-spec, the A.4 rule); `from` and `reply-to` from validated configuration; subjects and single-line values sanitized of CR, LF, control, format and bidi characters; HTML escaping of every value; fixed templates; strict placeholder renderer | none known |
| T4 | **Phishing through user-controlled text** (an organization named "Claim your prize at …") | fixed sentence structure; names escaped, isolated with `<bdi>`, length-capped in subjects; the only link is the dashboard origin; the inviter's address is shown so the recipient can judge; per-inviter and per-address limits; Resend suppresses addresses that complain | mail clients may auto-link a URL inside an organization name; accepted, documented in the runbook's abuse section |
| T5 | **Link leakage** (forwarded mail, mailbox scanners, referrers, logs) | token in the URL fragment (never sent to a server, A.4); no click tracking; accept page removes the fragment and stashes the token server-side (F.4); a scanner that executes the page cannot accept without a session whose verified email matches; single use; TTL; resend rotates | a forwarded email lets the forwardee accept only if they control a verified Keycloak account with the invited address, i.e. never in practice |
| T6 | **Spam relay** by a compromised admin | Section 15 limits; verified inviter; organization-creation quota; audit rows for every invitation | up to 50 invitation mails per day per compromised user, each address at most 3 times per organization |
| T7 | **Notification flood** through a compromised API key (machine secret rotations) | per-organization cap 100/h; owners still get the first notifications, which is the signal | after the cap, further rotations in that hour are not mailed (counted and logged); the cap is approximate under concurrency |
| T8 | **Enumeration and cross-organization interference** | the invitation API's answers are unchanged (409 `already-member` reveals only this organization's membership, as today); delivery status reflects only Resend's acceptance (no bounce feed is ingested); quota 429s share one generic detail; per-(organization, address) cap keeps one organization's invitations independent of another's below the global cap | the global-cap inference and blocking of Section 15; if bounce webhooks are added later, the UI must not expose per-address bounce reasons to inviters |
| T9 | **Duplicate or replayed mail** | Section 7.4 | possible beyond Resend's key window or after a restore; harmless for invitations (same link) and notifications (informational) |
| T10 | **Tenant data in the queue** | content encrypted under the master key with a row-bound AAD; wiped at terminal; recipient eligibility re-checked at send; status query scoped by organization; retention R11; erasure of Section 14.2 | metadata (address, kind, organization) is visible to a database reader for up to 30 days |
| T11 | **Mail to a stale or hijacked address** | security mails only to verified, unconflicted addresses, re-checked at send against the current address | a Keycloak account takeover that changes the verified address before the event redirects that user's copy; the other owners and admins still receive theirs |
| T12 | **Test or smoke configuration weakening the production pin** | no SSL-bundle or trust-store property for the Resend client; the guard pins the base URL; the e2e and live stacks replace the JVM trust store with only their ephemeral CA, so a mis-resolved name fails closed against Resend's real certificate (review H3) | none known |

---

## 17. Resend facts (verified and to verify)

Read on **2026-12-12** from Resend's official documentation (the Markdown form of each page, `<page>.md`) and one unauthenticated request without a key.

| Fact | Status | Source |
|---|---|---|
| Base URL `https://api.resend.com`; HTTPS enforced, HTTP not supported | verified | https://resend.com/docs/api-reference/introduction |
| Authentication `Authorization: Bearer re_…` | verified | same |
| A `User-Agent` header is required; requests without it are refused with 403 (error code 1010) | verified | same |
| Send: `POST /emails`, body `from` (`Name <address>`), `to` (string or array, max 50), `subject`, `html`, `text`, `reply_to`, `headers`, `tags` (name and value ASCII letters, digits, `_`, `-`, at most 256 characters each), `scheduled_at`, attachments; response `{"id": "<uuid>"}`; when `text` is omitted Resend derives it from the HTML | verified | https://resend.com/docs/api-reference/emails/send-email |
| `Idempotency-Key` header supported on send; 1 to 256 characters; keys kept **24 hours**; a repeated request "will give the same response, without actually sending the email again" | verified | same, and https://resend.com/docs/dashboard/emails/idempotency-keys |
| Same key with a modified body within 24 h → 409 `invalid_idempotent_request`; a request in progress with the same key → 409 `concurrent_idempotent_requests`; an invalid key → 400 `invalid_idempotency_key` | verified | https://resend.com/docs/api-reference/errors |
| Errors: 400 `validation_error`; 401 `missing_api_key`, `restricted_api_key`, `validation_error` (invalid key on sending endpoints); 403 `restricted_api_key` (not active), `suspended_api_key`, `validation_error` (unverified domain, testing-only sender); 404 `not_found`; 405; 422 `invalid_parameter`, `missing_required_field`; 429 `rate_limit_exceeded`, `daily_quota_exceeded`, `monthly_quota_exceeded`; 500 `application_error`; 503 `service_unavailable`, `dns_lookup_failed` | verified | same |
| Error body shape `{"message": …, "name": …, "statusCode": …}` | observed (an unauthenticated `POST /emails` answered 401 `missing_api_key` with this body) | live request, 2026-12-12 |
| Rate limit: default **10 requests per second per team**, across all keys; headers `ratelimit-limit`, `ratelimit-remaining`, `ratelimit-reset`, `retry-after` (seconds); 429 when exceeded | verified | https://resend.com/docs/api-reference/rate-limit |
| Quotas: daily quota only on the Free plan, a UTC calendar day resetting at midnight UTC; monthly quota on all plans; headers `x-resend-daily-quota`, `x-resend-monthly-quota` | verified | same |
| Free plan: **100 emails per day and 3,000 per month** per team, sent and received together; each `To`, `CC` and `BCC` recipient counts; the daily quota is a UTC calendar day, "not a rolling 24-hour window"; the rate limit is per team, shared by every API key; on a quota 429 "Resend doesn't queue or retry that email" | verified (accessed 2026-12-12) | https://resend.com/docs/knowledge-base/account-quotas-and-limits |
| Whether the free plan's monthly quota is a calendar month or a billing cycle | **VERIFY AT IMPLEMENTATION** (E7, Resend's usage page). Corrected after the E5 review (M1, L6): a UTC calendar month would *not* be conservative for a billing cycle that spans two calendar months (up to twice the limit within one cycle); the budget's rolling 31-day window (D-E45) is, because every calendar month and every billing cycle lies within 31 days | same |
| Open and click tracking are documented as **disabled by default for all domains** and configured per domain together with a tracking subdomain; the send API has no tracking field | verified as documented; **E7 verifies the domain and a received message** rather than relying on the default (review L7) | https://resend.com/docs/dashboard/domains/tracking, https://resend.com/docs/api-reference/domains/update-domain, send-email page |
| API keys: `full_access` or `sending_access`; a sending-access key can be restricted to one domain | verified | https://resend.com/docs/create-an-api-key, https://resend.com/docs/api-reference/api-keys/create-api-key |
| Domain DNS: DKIM and SPF records (`TXT` and `MX`, values generated per domain, to be copied exactly); the Return-Path defaults to the `send.` subdomain of the sending domain (so `send.notify.staging.hook-relay.dev`); verification usually within 15 minutes, up to 72 hours; DMARC as a `_dmarc` TXT record, start with `p=none`, then `quarantine`/`reject` | verified | https://resend.com/docs/add-a-domain, https://resend.com/docs/dashboard/domains/dmarc |
| Exact DKIM record name (for example `resend._domainkey.<domain>`) | **VERIFY AT IMPLEMENTATION** (E7, from the domain's Records tab) | https://resend.com/docs/add-a-domain |
| TLS to receiving servers: opportunistic by default; `enforced` available per domain | verified | https://resend.com/docs/dashboard/domains/tls |
| Regions `us-east-1`, `eu-west-1`, `sa-east-1`, `ap-northeast-1`; account data is stored in the **United States** whatever the sending region. HookRelay's three notify domains send from **Asia Pacific (Tokyo), `ap-northeast-1`** (maintainer, 2026-12-13) | verified | https://resend.com/docs/dashboard/domains/regions |
| Suppression list: hard bounces and complaints are suppressed team-wide automatically; webhooks `email.bounced`, `email.complained`, `email.suppressed`, `suppression.added` exist | verified | https://resend.com/docs/dashboard/emails/email-suppressions, https://resend.com/docs/webhooks/introduction |
| `api.resend.com` resolves to public Cloudflare IPv4 (and IPv6) addresses | observed 2026-12-12 | DNS lookup |
| Whether a key is retained when the first request was answered 5xx or timed out | **VERIFY AT IMPLEMENTATION** (ask support or test against staging with a forced timeout) | https://resend.com/docs/dashboard/emails/idempotency-keys |
| Status of a send to a suppressed address (200 then a `suppressed` event, or an error); determines whether the dashboard can show "Sent" for such an address | **VERIFY AT IMPLEMENTATION** | https://resend.com/docs/dashboard/emails/email-suppressions |
| API key shape for the renderer's format check (`re_` then letters, digits, `_`) | **VERIFY AT IMPLEMENTATION** (check a real key's character set and length without printing it) | https://resend.com/docs/create-an-api-key |
| Retention of email content in Resend's logs and whether it can be shortened | **VERIFY AT IMPLEMENTATION** (privacy and DPA review, Q-E03) | https://resend.com/legal/privacy-policy |
| Whether the large mailbox providers' bulk-sender rules (one-click unsubscribe) apply to these mandatory transactional kinds at this volume | **VERIFY AT IMPLEMENTATION** | the providers' published sender guidelines |

---

## 18. Milestones E1 to E7

Each milestone lists objective, files, acceptance criteria and tests. All tests follow `givenX_whenY_thenZ`; integration tests extend `AbstractHookRelayIntegrationTest`; no sleeps (time moves through `MutableClock`, D-E30).

### E1 — Abstraction and Resend client

**Objective.** The provider-agnostic core types, the Resend adapter and the capture sender, with no caller yet.
**Files.** `notification.domain.*`, `notification.application.EmailSender`, `SendOutcome`; `notification.infrastructure.resend.{ResendClient, ResendEmailSender, ResendProperties, ResendErrors}`; `notification.infrastructure.capture.CaptureEmailSender`; `testsupport/email/FakeResendServer` (loopback HTTPS on `com.sun.net.httpserver`, permitted in test code by AGENTS.md section 3.4, with the existing `testsupport/tls` material and a test trust store; implements Resend's idempotency semantics: same key and body → same ID and no new mailbox entry; same key, other body → 409 `invalid_idempotent_request`; scripted statuses, delays, `retry-after` and oversized bodies).
**Acceptance.** Every row of Section 7.3's table maps to exactly one `SendOutcome`, classified by status first; requests carry `Authorization`, `Idempotency-Key`, `User-Agent`, `Content-Type: application/json`; redirects are not followed; the response body is capped; the API key never appears in logs or `toString`; the client refuses to run inside a transaction.
**Acceptance (R3, R5, R11).** Rate limit, daily quota and monthly quota are three different `SendOutcome` values, chosen only from Resend's documented error names; the request bytes for a fixed envelope are pinned by a golden test, so any serializer change is deliberate.
**Tests.** `ResendErrorsTest` (parameterized over the table: `givenResendStatusAndName_whenClassified_thenOutcomeMatchesPlanTable`); `givenFixedEnvelope_whenSerialized_thenBytesEqualGoldenFile`; `ResendClientTest` against `FakeResendServer`: `givenAccepted_whenSend_thenProviderIdReturned`, `givenOversizedOrUnparseable2xx_whenSend_thenAcceptedWithoutProviderId`, `givenRateLimitedWithRetryAfter_whenSend_thenUncountedRetryWithClampedDelay`, `givenServerError_whenSend_thenCountedRetry`, `givenSlowResponse_whenSend_thenTimeoutRetryable`, `givenUnauthorized_whenSend_thenProviderAuth`, `givenUnverifiedDomain403_whenSend_thenProviderAuth`, `givenUnprocessable_whenSend_thenPermanentRejected`, `givenRedirect_whenSend_thenNotFollowedAndRetryable`, `givenOversizedErrorBody_whenSend_thenBodyNotReadBeyondCapAndRetryable`, `givenSameKeyTwice_whenSend_thenOneMailboxEntryAndSameId`, `givenActiveTransaction_whenSend_thenIllegalState`, `givenDebugLogging_whenSend_thenNoAuthorizationHeaderOrKeyLogged`; `CaptureEmailSenderTest`: `givenCapturedMessage_whenWritten_thenFilesOwnerOnlyAndLinkNotLogged`, `givenMaxFilesReached_whenCaptured_thenOldestDeleted`, `givenProdProfile_whenCaptureSenderCreated_thenRefused`.

### E2 — Secret injection and configuration

**Objective.** Properties, profiles, guard rules, the encryption of envelopes, the deploy wiring and the upgrade note.
**Files.** `NotificationEmailProperties`, `config/NotificationConfiguration`, `security/EmailContentCipher`, `security/MasterKeyring` (extraction, signing format unchanged), `ProductionConfigurationGuard` (three rules), `application.yml`, `application-prod.yml`, `application-local.yml` (no `docker-compose.yml` change, D-E56), `common/InstanceIds` (the `<hostname>-<pid>` default, extracted from `DeliveryDispatcherProperties`), `scripts/backup/restore-drill.sh` (`HOOKRELAY_EMAIL_ENABLED=false` for its prod-profile backend), `deploy/compose.prod.yml` (one line and the topology comment), `deploy/compose.email.yml`, `deploy/bin/render-secrets.sh`, `deploy/bin/deploy.sh`, `deploy/.env.prod.example`, `deploy/egress/hookrelay-egress.nft` (comment only), `scripts/verify-compose-prod.py` (+ tests), `docs/configuration.md`, `docs/secrets.md`, `deploy/README.md` (upgrade note), `docs/release-process.md`.
**Acceptance.** The guard's rules `CFG-EMAIL-EXPLICIT`, `CFG-EMAIL-PROVIDER` and `CFG-EMAIL-RESEND` fail and pass as Section 11 says (`CFG-EMAIL-CONSOLE` follows in E3, D-E51); the configtree binds `/run/secrets/hookrelay.notification.email.resend.api-key`; the signing service's AAD bytes and ciphertexts are byte-identical to before (pinned test vectors); `render-secrets.sh` renders `resend-api-key` when present and refuses a malformed one; `deploy.sh --check` refuses a missing `HOOKRELAY_EMAIL_ENABLED`, email enabled without the file, and console enabled with email disabled, each naming the variable.
**Tests.** `ProductionConfigurationGuardTest` (the label tests of Section 11 plus passing cases); `NotificationEmailPropertiesTest` (`givenLeaseShorterThanBatchBudget_whenBound_thenStartupFails`, `givenTickBudgetPlusBatchAbove110Seconds_whenBound_thenStartupFails`, `givenMaxAttemptsBelowMaxAgeReach_whenBound_thenStartupFails`, `givenMaxAgeAbove23Hours_whenBound_thenStartupFails`, `givenCaptureWithoutDirectory_whenBound_thenStartupFails`, `givenUnknownKey_whenBound_thenStartupFails`); `EmailContentCipherTest` (`givenEnvelope_whenEncryptedAndDecrypted_thenRoundTrips`, `givenCiphertextOfOtherMessage_whenDecrypted_thenTagFails`, `givenSigningSecretCiphertext_whenDecryptedAsEmailContent_thenTagFails`, `givenRetiredKeyVersion_whenDecrypted_thenUsesKeyring`, `givenAad_whenBuilt_thenFiftyThreePinnedBytes`); `AesGcmSigningSecretServiceTest` unchanged and green plus `givenPinnedVectors_whenEncryptedAfterKeyringExtraction_thenBytesUnchanged`; `ResendApiKeyBindingTest` (configtree file → property, `toString` redacted); R1 binding tests for every limit and window (`givenLimitAtBound_whenBound_thenAccepted`, `givenLimitBeyondBound_whenBound_thenStartupFails`, parameterized); render-secrets and `test_verify_compose_prod.py` cases; `bash -n` and `shellcheck` of the changed scripts; `nft -c -f` of the policy.

### E5 — Async delivery, retries and idempotency (implemented before E3, D-E27)

**Objective.** The outbox table, the enqueue and cancel services, the loop, the state machine, backoff, expiry, recovery, the auth pause, the send-time policy port, the status query, meters and the alert rules.
**Files.** `V36__email_messages.sql`; `notification.repository.EmailMessageRepository`; `notification.application.{EmailNotificationService, EmailDispatchJob, EmailRetryPolicy, EmailSendPolicy, EmailDeliveryStatusQuery}`; `EmailMessageState`; `config/SchedulerLoops` (loop 7), `ConnectionBudgetValidator` comment, `application.yml` pool size; `common/metrics/HookRelayMeters` names; `deploy/alerts/hookrelay.rules.yml` and tests; `docs/observability.md`; `docs/runbooks/email-delivery.md`.
**Acceptance.** Enqueue requires an active transaction and rolls back with it (invitation kinds) or is swallowed into a savepoint failure (security kinds, D-E29, R10); the budget holds (never fails) messages and is exact across instances; quota and auth holds release messages unchanged; no statement moves `expires_at` (R4); retries send byte-identical payloads with the same key (R5); the loop sends outside transactions; two instances never send one message concurrently under normal operation; every transition of Section 7.1 is reachable and every other refused; no statement ever violates `ck_email_expiry`; outcomes are fenced; metrics carry only the bounded tags.
**Tests.** Unit: `EmailMessageStateTest` (`givenEveryStatePair_whenTransitionChecked_thenOnlyDiagramEdgesAllowed`), `EmailRetryPolicyTest` (`givenRetrySteps_whenBackoffComputed_thenWithinJitterBoundsAndCapped`, `givenRetryAfterAboveMax_whenComputed_thenClamped`, `givenDelayReachingExpiry_whenComputed_thenFailsExpired`, `givenDailyQuota_whenComputed_thenNextUtcMidnight`, `givenUncountedOutcome_whenComputed_thenRetryStepUnchanged`, `givenDefaults_whenStepsFittedIntoMaxAge_thenBelowMaxAttempts`), `EmailDispatchJobTest` (mocked repository and sender: lease budget release does not count an attempt; auth failure releases the batch, escalates 5, 10, 20, 30 min and records successful paused ticks; a 2xx resets the pause). Integration (`notification/EmailOutboxIntegrationTest`, `MutableClock`): *red first* `givenEnqueuedInRolledBackTransaction_whenLoopRuns_thenNothingSent`; `givenEnqueued_whenLoopRuns_thenSentOnceWithProviderId`; `givenNoTransaction_whenEnqueue_thenIllegalState`; `givenTwoWorkersAndFiftyMessages_whenClaimingConcurrently_thenEachSentExactlyOnceByFake` (`Races`); `givenExpiredLease_whenRecovered_thenRetriedWithSameIdempotencyKey`; *red first* `givenCrashedSendPastExpiry_whenRecoveryRuns_thenFailedExpiredContentWipedAndBatchContinues` (review H1: a `SENDING` row with an expired lease and `expires_at` in the past next to healthy rows; recovery must not abort and must terminate it); `givenReleaseOfExpiredRow_whenLeaseBudgetShort_thenFailedExpiredNotConstraintViolation`; `givenRetryable_whenSendFails_thenRetryScheduledWithBackoff`; *red first* `givenSixHourProviderOutage_whenClockAdvancedThroughIt_thenQueueDrainsAfterRecoveryAndNothingFailed` (review H4: the fake answers 503 for six hours of `MutableClock` time while ticks run; every message is `SENT` afterwards, each with at most one mailbox entry); `givenOutageLongerThanMaxAge_whenExpired_thenFailedExpired`; budget (R2, R1): `givenDailyBudgetMinusOne_whenClaiming_thenOneMoreClaimed`, `givenDailyBudgetReached_whenClaiming_thenNothingClaimedAndRowsUntouched`, `givenDailyBudgetPlusOneDue_whenClaiming_thenExactlyBudgetSent`, `givenTwoInstancesAtLastBudgetUnit_whenClaimingConcurrently_thenOnlyOneClaims` (`Races`), `givenBudgetUsedUp_whenUtcMidnightPasses_thenHeldRowsSent`, `givenMonthlyBudgetReached_whenDailyLeft_thenHeld`, `givenMonthlyBudgetMinusOne_whenClaiming_thenOneMoreClaimed`, `givenMonthlyBudgetPlusOneDue_whenClaiming_thenExactlyBudgetSent`, `givenBudgetHeldPastDeadline_whenTick_thenFailedExpiredCounted`, `givenConstrainedBudget_whenClaiming_thenPriorityThenOldestFirst`; holds and the deadline (R3, R4): `givenDailyQuota429_whenSending_thenReleasedUnchangedAndInstanceHeldUntilUtcMidnight`, `givenMonthlyQuota429_whenSending_thenHeldAndRecheckedHourly`, `givenRateLimited429_whenSending_thenDelayedNotHeld`, and for each of auth pause, rate limit, quota hold, budget hold and concurrent 409 `given<Hold>NearDeadline_whenClockPassesExpiry_thenFailedExpiredAndExpiresAtUnchanged`; bytes (R5): `givenThreeRetries_whenFakeRecordsRequests_thenBodiesAndProviderHeadersByteIdenticalToFirst`; `givenRateLimitedAndConcurrent409_whenRetried_thenRetryStepNotIncremented`; `givenRevokedKey_whenSending_thenMessagesReleasedUnchangedAndLoopPaused`; `givenTerminalTransition_whenCommitted_thenContentWiped`; `givenFencedOutcome_whenLeaseLost_thenNotApplied`; `givenEmailDisabled_whenEnqueued_thenCancelledEmailDisabled`; `givenPolicyRefuses_whenClaimed_thenCancelledWithoutProviderCall`; `givenConsoleEnabledWithoutOrganizationPolicy_whenContextStarts_thenFails`; `givenDefaultPolicy_whenInvitationKindClaimed_thenCancelled`; `givenStatusQueryForOtherOrganization_whenRead_thenNoRows`; `givenSendingStatement_whenRunOnTerminalRow_thenNoRowChanged`; `EmailClaimPlanIntegrationTest` (`EXPLAIN` uses `idx_email_messages_due`); `SchedulerLoopsTest` and `ConnectionBudgetValidatorTest` updated; `promtool test rules`.

### E3 — Invitation emails

**Objective.** The deliberate product change: invitations email the invitee; reminders; transactional cancellation; delivery status; the dashboard; limits; the e2e and live stacks.
**Files.**
- Backend: `ProductionConfigurationGuard` (`CFG-EMAIL-CONSOLE`, D-E51); `InvitationService` (enqueue `INVITATION` and `INVITATION_REMINDER` after the insert; the link exists only in the envelope; address caps under the address lock; cancellation on replace and accept), `InvitationRepository` (revocation statements return IDs), `MembershipService` and `OrganizationDeactivationService` (cancellation, Section 8.4), `InvitationService.CreatedInvitation` (no link), `CreatedInvitationResponse` (no `acceptUrl`), `InvitationResponse` (+ `delivery`), `organization.application.OrganizationEmailSendPolicy`, `ConsoleAction` (+ `invitation-email-user`), `application.yml`, templates for the two kinds, `docs/openapi.yaml`, `OpenApiContractTest`, `docs/architecture.md` (ADR-030 amendment, ADR-041), `docs/identity-operations.md` (revoking invitations now also stops queued mail).
- Frontend: Section 10.2.
- E2E and live stacks (review H3): a shared helper in `scripts/verify-compose-prod.py` (beside `generate_tls_material`) that writes a generated, **uncommitted** override, the pattern of `receiver_override` in `scripts/verify-dashboard-e2e.py`: a fake Resend container (`scripts/fake-resend.py`, standard library, idempotency semantics as `FakeResendServer`, mailbox written to a run directory) on an internal network of the run with the network alias `api.resend.com`; a leaf certificate for `api.resend.com` from the run's ephemeral CA; the backend joins that network, trusts only that CA through `JAVA_TOOL_OPTIONS -Djavax.net.ssl.trustStore=…` (the receiver override's mechanism; if the backend already gets a run trust store, both leaves come from the same CA), gets `HOOKRELAY_EMAIL_ENABLED=true`, a generated `resend-api-key` file and `worker.poll-interval` 1 s. The base URL stays `https://api.resend.com` and the guard is unchanged: if the alias ever failed to resolve, the replaced trust store would reject Resend's real certificate (fail closed). `verify-dashboard-e2e.py` and `verify-compose-prod.py --live` both use the helper (the live job runs the console enabled and would otherwise stop at `CFG-EMAIL-CONSOLE`). `deploy/compose.smoke.yml` is not changed. Bulk specs that only need a member (for example `audit.spec.ts`'s seeded invitations) keep seeding by SQL with known tokens; at least one journey per browser project uses the real email path.
**Acceptance.** The create response contains no token or link (asserted on every invitation response and on captured logs); the invitee receives one email with the accept link; a reminder is sent at 72 h only while the invitation is open and at least 24 h remain; revoking, accepting, replacing, deactivating or removing the creator cancels the waiting mails in the same transaction, and the send-time check catches operator SQL; the list shows the delivery status; resend issues a new link and the earlier one answers 404 `invitation-invalid`; the address caps answer 429; both CI stacks pass with the fake.
**Tests.** HTTP (`InvitationEmailHttpIntegrationTest`, fake Resend): *red first* `givenOwner_whenInvites_thenResponseHasNoLinkAndInviteeReceivesEmailWithLink`; `givenInvitationEmail_whenRendered_thenLinkIsDashboardFragmentAndAcceptWorks`; `givenOpenInvitation_whenReminderDue_thenReminderSentWithSameLink`; `givenShortTtl_whenInvited_thenNoReminderScheduled`; `givenRevoked_whenCommitted_thenWaitingMailsCancelledInSameTransaction`; `givenRevokedByOperatorSql_whenLoopRuns_thenCancelledBySendTimeCheck`; `givenReplacedInvitation_whenCommitted_thenOldMailsCancelledTokenReplaced`; `givenAccepted_whenCommitted_thenReminderCancelled`; `givenCreatorRemoved_whenCommitted_thenTheirInvitationMailsCancelled`; `givenDeactivatedOrganization_whenCommitted_thenInvitationMailsCancelled`; `givenResend_whenOldLinkAccepted_then404InvitationInvalid`; `givenFourthInvitationToSameAddressInOrganization_whenCreated_then429AndNoEmail`; `givenEleventhInvitationToAddressAcrossOrganizations_whenCreated_then429SameDetail`; caps at limit − 1, limit and limit + 1 for both address caps and the inviter quota (R1); reminders (R6): `givenReminderDueAtAddressCap_whenClaimed_thenCancelledRecipientLimitAndCounted`, `givenReminderBelowCap_whenClaimed_thenSent`, `givenSentReminders_whenNextInvitationCreated_thenCountedTowardsCap`; cancellation coverage (R7, R8): one test per row of Section 8.4, each asserting the content and the token hash are cleared; `givenInviterAtDailyEmailQuota_whenCreated_then429` (as `givenActionQuotaUsed_whenLimitedConsoleActionRequested_then429AndNothingChanged`), `givenInviterOneBelowTheEmailQuota_whenInvitingTwice_thenCreatedThenLimited` and the concurrent `givenOneUnitLeftOfTheGlobalAddressCap_whenTwoOrganizationsInviteAtOnce_thenOneAdmitted` (features review L5); `givenInvitationList_whenMessagesInEachState_thenDeliveryStatusMapped`; `givenInvitationFlow_whenLogsCaptured_thenTokenLinkAndAddressAbsent`; matrix and contract proofs updated. Frontend unit tests for the form, table, actions and DAL; Playwright: `givenOwner_whenInvitingDeveloper_thenSentBannerAndInviteeJoinsFromEmailLink`, `givenFailedDelivery_whenOwnerResends_thenNewLinkWorksAndOldLinkInvalid`, axe and keyboard scans of the invitation page; the live check asserts exactly one captured mail after its journeys (review L7): the live stack has no dashboard session to invite with, so its one mail is the security notice of a machine-API signing-secret rotation to the smoke organization's verified owner (`live-email-one-mail` of `scripts/verify-compose-prod.py`), and the dashboard e2e proves the invitation mail.

### E4 — Security notification templates

**Objective.** The remaining **nine** kinds of Section 8, their triggers, lookups, recipient resolution, the never-roll-back enqueue, erasure and the per-organization cap.
**Files.** `MembershipRepository.verifiedRecipients`; `ConsoleAuditLogAdapter` (API key kinds), `ConsoleAuditMutationListeners.onSecretRotated` (console and machine), `EndpointMutationListener.onSecretRotated(projectId, endpointId, endpointUrl)` (the listener renders the host only and parses it inside the notification's failure handling, features review L1) with `EndpointService` and `NoOpEndpointMutationListener` (Section 8.5), `MembershipService`, `InvitationService.accept`, `OrganizationDeactivationService`, `UserOffboardingService` (transaction 1 enqueue; transaction 2 erasure, Section 14.2); templates and variants.
**Acceptance.** Each kind is enqueued exactly in its trigger's transaction, to exactly the recipients of Section 8 (verified, unconflicted, active, deduplicated, at most 25), never to an unverified address; a render, encryption or insert failure never rolls back the action (counted, logged without address); repeated events each produce their own mails; API key mails show the prefix only; rotation mails show the host only; the removed user's copy omits the remover; machine rotations are notified; a deactivated organization's mails are cancelled except `ORGANIZATION_DEACTIVATED`; the cap suppresses without refusing the action or taking a lock.
**Tests.** `EmailTemplatesTest` (parameterized over all kinds and variants: `givenEveryKind_whenRenderedWithSampleValues_thenTextAndHtmlHaveNoUnresolvedPlaceholders`, `givenHostileName_whenRendered_thenEscapedIsolatedAndSubjectSanitized` with `<script>`, `"><img`, CR/LF, U+202E, U+2066, a 120-character name; `givenRemovedUserVariant_whenRendered_thenNoRemoverAddress`; `givenEmptyReplyTo_whenRendered_thenRepliesNotReadSentence`); `HtmlTest`, `SingleLineTest` (`@ParameterizedTest` over control, format, bidi and surrogate inputs); `DashboardLinksTest` (`givenPathOutsideAllowlist_whenLinked_thenRefused`, `givenOtherOrigin_whenLinked_thenRefused`); HTTP integration per kind, for example `givenDeveloperCreatesKey_whenCommitted_thenOwnersAdminsAndActorNotifiedWithPrefixOnly`, `givenUnverifiedAdmin_whenKeyCreated_thenNotARecipient`, `givenConflictedEmailOwner_whenKeyRevoked_thenNotARecipient`, `givenMachineRotation_whenCommitted_thenSecurityGroupNotifiedWithKeyPrefixActor`, `givenRotationRolledBack_whenLoopRuns_thenNoEmail`, *red first* `givenEnqueueInsertFails_whenKeyCreated_thenKeyCommittedAndFailureCounted` (a savepoint failure injected through the repository), `givenSecondRoleChange_whenCommitted_thenSecondMailEnqueued`, `givenMemberRemoved_whenCommitted_thenRemovedUserAndOwnersNotified`, `givenOrganizationDeactivated_whenLoopRuns_thenOnlyDeactivationMailSent`, `givenAccountDeletion_whenRequested_thenUserNotifiedAndOtherMailsCancelled`, the erasure tests of Section 14.2, `givenHundredAndOneRotationsInAnHour_whenCommitted_thenAboutHundredNotifiedAndRestSuppressed` (bounds, not an exact count), `givenThirtyAdmins_whenNotified_thenTwentyFiveRecipients`; recipients at limit − 1, limit and limit + 1, and the security cap at limit − 1, limit and limit + 1 (sequential, so exact; R1); audit independence (R10): `givenSecurityCapReached_whenKeyCreated_thenKeyAndAuditRowCommittedAndMailSuppressed`, `givenNoVerifiedRecipient_whenSecretRotated_thenAuditRowCommittedAndNoMail`, `givenRenderFailure_whenRoleChanged_thenAuditRowCommittedAndFailureCounted`, `givenMailCancelled_whenMemberRemoved_thenAuditRowsIntact`.

### E6 — Unit, integration and failure-injection tests

**Objective.** The cross-cutting suite beyond each milestone's own tests, proving durability and the idempotency-key behaviour under failure.
**Tests** (`notification/EmailFailureInjectionIntegrationTest`, fake Resend, `ContainerPause` for PostgreSQL, `MutableClock`):
- *red first* `givenOutcomeWriteLostAfterProviderAccepted_whenRetried_thenSameKeySameBytesAndOneEmail` (deterministic, review M1 of E6: the repository's `markSent` throws once after the fake accepted; the fake records two requests with one key, the same headers and bytes, and one mailbox entry; the row ends `SENT` with the first provider ID; kill checks in [`verification/email-failure-injection.md`](verification/email-failure-injection.md));
- `givenDatabasePausedAfterProviderAccepted_whenOutcomeWriteHangs_thenOneEmailAndAnyRetryWithSameKey` (a smoke test with a real `docker pause`: the buffered write may still be applied, so either path is accepted, with one email and identical requests);
- `givenWorkerCrashAfterSendBeforeStatusWrite_whenAnotherInstanceRecovers_thenSameKeyAndOneEmail` (a sender wrapper that throws after the fake accepted, simulating the crash);
- `givenCrashAfterSendThenExpiryPassed_whenRecovered_thenFailedExpiredAndNoResend`;
- `givenDatabaseDownBeforeClaim_whenTick_thenLoopFailureCountedAndNoSend`;
- `givenKeyRevokedMidQueue_whenAuthFailure_thenAllReleasedLoopPausedAndResumedAfterKeyFixed`;
- `givenConcurrentEnqueueAndRetention_whenRun_thenNoNonTerminalRowDeleted`;
- `givenRestartWithRetiredKeyStillConfigured_whenSending_thenOldCiphertextsDecrypt`, `givenRetiredKeyRemoved_whenSending_thenFailedContentUnavailableAndNothingLogged`;
- `givenTwoInstancesWithDifferentFromConfig_whenRetried_thenBodyIdenticalToFirstAttempt` (frozen envelope);
- retention and erasure tests of Section 14; `ApiExceptionHandlerTest` rows for the new 429 paths.
**Acceptance.** `./gradlew --no-daemon clean check bootJar` green; the failure-injection tests fail on a build where the outcome write happens before the send or the envelope is rendered at send time (red evidence recorded in the PR).

### E7 — Staging end-to-end verification (operator, later)

Performed by the operator on `hr-staging` when it is next allocated; recorded in `docs/verification/email-staging.md`. Never print the key or other secret values.

0. **Prerequisite check (D-E70, accepted by the maintainer, 2026-12-13), a stop gate on every host with `HOOKRELAY_ALERT_RECEIVER=email` (the beta host, production).** It needs the v0.3.x release with decision 47's `/fail` signal, v0.3.1, or a later one, on the host (D-E72, merge order, Confirmed by the maintainer, 2026-12-14). Before step 11 enables the beta's backend email, and before Keycloak SMTP is enabled on the beta: sustained Alertmanager email-notification failures of the beta host reach Healthchecks.io's `/fail` endpoint of its check through a receiver that does not use email. Prove it **on the beta host**, with the beta's own Alertmanager and check, before the beta's backend email is enabled: point its alert receiver at a relay that refuses the login, wait for the `/fail` signal on the beta's check, restore the receiver and record the result (date, commit, the check's event, no secret values). Staging cannot carry the proof once the monitoring stack (#95) lands, because staging refuses alert email and the heartbeat; a disposable stack would not prove the beta's own routing and check. Staging therefore skips step 0 and enables email under steps 1 to 10 alone, bounded to mailboxes the operator controls and its 20 and 500 share. Without a recorded pass, stop: do not enable backend email or Keycloak SMTP on the beta, because the alert mail shares the Resend team whose exhaustion or outage it must report.

1. **Resend account and domain.** The prerequisite "confirm the account's acceptance of Resend's terms" is met (D-E31, completed by the maintainer on 2026-12-13: Terms of Service accepted, the DPA accepted through them, the published subprocessors accepted). In the team that every environment shares (D-E58), add the domain `notify.staging.hook-relay.dev`; the region is Asia Pacific (Tokyo), `ap-northeast-1`, as for every notify domain (maintainer, 2026-12-13); leave the tracking subdomain unset; open the Configuration tab and confirm open tracking and click tracking are off; set TLS to `enforced` (PROPOSED: invitation links should not cross the Internet unencrypted; accept that a recipient server without TLS gets no mail) or record the decision to keep opportunistic.
2. **DNS.** Add exactly the records the Records tab shows (DKIM TXT; SPF TXT and MX on `send.notify.staging.hook-relay.dev`); add `_dmarc.notify.staging.hook-relay.dev` TXT `v=DMARC1; p=none; rua=mailto:<operator mailbox>`; wait for "Verified"; record the record names (not values) and the verification time.
3. **API key.** Create a key named for the backend and environment with **sending access restricted to that domain**; add it to `hookrelay.staging.enc.yaml` as `resend-api-key` with `sops` (editor, never `echo`); unlock or render the secrets; confirm `render-secrets: rendered resend-api-key` (a name only).
4. **Deploy.** In `deploy/.env.prod` on the host: `HOOKRELAY_EMAIL_ENABLED=true`, `HOOKRELAY_EMAIL_FROM_ADDRESS=notifications@notify.staging.hook-relay.dev`, `HOOKRELAY_EMAIL_REPLY_TO=<monitored support mailbox>`; `deploy.sh --check`, then deploy; `deploy/egress/verify-egress.sh` passes, and the runbook's backend probe of `api.resend.com:443` (Diagnosis of `docs/runbooks/email-delivery.md`) prints `connected`.
5. **Invitation journey.** Invite a test mailbox the operator controls; the dashboard shows "Invitation sent" and then "Sent"; the mail arrives with HTML and text parts, `Authentication-Results` showing `spf=pass`, `dkim=pass`, `dmarc=pass`; the link host is the dashboard host (no rewritten tracking link) and contains `#token=`; accept it with the matching verified account. Resend from the dashboard: the old link answers "invalid", the new one works.
6. **Budget and quota.** Confirm on Resend's usage page that the team's daily and monthly use matches the sends of every environment (each backend's `hookrelay_email_budget_*_remaining` against its share) plus Keycloak's and Alertmanager's mails, and that the shares of `deploy/.env.prod` on every host follow Section 7.5 (D-E60); record whether the monthly quota follows the calendar month or the billing cycle (Section 17).
7. **Security mails.** Create and revoke an API key, rotate an endpoint secret through the console and through the machine API, change a role, remove a member: each recipient of Section 8 gets one mail; an unverified test user gets none.
8. **Failure paths.** Temporarily render a revoked staging key: `HookRelayEmailProviderAuthFailing` fires, messages stay queued (not failed), the loop pauses and `HookRelaySchedulerLoopStalled` stays silent; restore the key and `--recreate-backend`: the queue drains. Stop egress briefly on staging only: messages go `RETRY_SCHEDULED` and drain afterwards; no duplicate in the mailbox. Send to Resend's documented test address for suppressed recipients, if one exists, to settle the suppression VERIFY item.
9. **Observability and hygiene.** Meters and alerts visible; `docker compose logs backend` contains no address, link or key (a scripted grep for `@`, `#token=` and `re_` over the run's log lines, printing counts only).
10. **Record** the date, commit, results and any deviations; DMARC moves to `p=quarantine` after a clean week.
11. **Beta.** Before the beta host upgrades to v0.4.0 (its console is enabled since v0.3.0, so it upgrades with email enabled, D-E72, Confirmed by the maintainer, 2026-12-14) and after step 0's recorded pass on the beta host, repeat steps 1 to 4 for the beta with its own domain `notify.beta.hook-relay.dev` (D-E59), its own sending-access key restricted to that domain, `HOOKRELAY_EMAIL_FROM_ADDRESS=notifications@notify.beta.hook-relay.dev` and its share `HOOKRELAY_EMAIL_BUDGET_DAILY=40`, `HOOKRELAY_EMAIL_BUDGET_MONTHLY=1000` (D-E60); production follows with `notify.hook-relay.dev` when it is deployed, after the split is revised.

---

## 19. Commit split

One PR, branch `feature/transactional-email`, merge commit. Suggested commits (each builds and passes `clean check`):

1. `feat(notification): add the email sender port, Resend client and capture sender` (E1)
2. `feat(security): encrypt email content under its own AAD domain` (E2, cipher and byte-pinned keyring extraction)
3. `feat(config): bind email settings and add the production guard rules` (E2)
4. `feat(deploy): wire the Resend API key through the secret renderer and an email overlay` (E2, with the upgrade note)
5. `feat(notification): add the email outbox, dispatch loop and retry policy` (E5, V36)
6. `feat(notification): add email metrics, alerts and the delivery runbook` (E5)
7. `feat(organization): email invitations and reminders instead of returning the link` (E3, backend, OpenAPI, ADR-030 amendment)
8. `test(e2e): send invitation mail to a fake Resend in the dashboard and live stacks` (E3, shared override helper)
9. `feat(frontend): show invitation delivery status and resend` (E3, frontend and e2e specs)
10. `feat(notification): add security notification templates and triggers` (E4)
11. `test(notification): prove idempotent retries under injected failures` (E6)
12. `docs(email): record ADR-041 and update configuration, secrets and observability docs`

---

## 20. Risks

| Risk | Level | Mitigation |
|---|---|---|
| Invitations become dependent on a third party: a Resend outage or a revoked key delays every invitation | MEDIUM | queue retries about hourly for `max-age` 23 h; key problems release instead of failing; visible delivery status; provider-auth and queue-age alerts; resend by re-inviting; capture sender keeps local development independent |
| The UI no longer shows the link; an invitee whose mail is filtered as spam cannot join | MEDIUM | SPF, DKIM, DMARC, no tracking, transactional subdomain, plain content; "Sent" status explained; operator can still revoke and re-invite; Q-E04 |
| The next beta deploy fails on the new required variable | LOW | upgrade note and release-notes operator action (D-E28); `deploy.sh --check` names the variable |
| Deliverability of a new domain (cold reputation) | LOW | low volume; DMARC `p=none` first; Resend's warm-up guidance |
| Duplicate mails after restores or beyond the key window | LOW | documented (Section 7.4); content is idempotent for the reader |
| Application clock for email times (D-E30) skews against the database clock | LOW | seconds of skew do not matter for minutes-to-hours schedules; host NTP; R11 keeps the database clock |
| Schema coupling: `OrganizationEmailSendPolicy` and the cancellation calls read and touch invitations, users and organizations | LOW | one class and one service method, each statement tested; `notification` itself stays free of feature tables |
| E2E harness change (fake Resend override shared by two scripts) is larger than expected | MEDIUM | reuses the existing receiver mechanism; fallback: SQL-seeded invitations for bulk specs, one real email journey per browser project |
| Conflicts with the monitoring and restore branches in deploy files | LOW | additive hunks, overlay file, comment-only nftables change (Coordination) |
| Resend's data locations (sending in `ap-northeast-1`, account data in the US) and terms | LOW | closed by D-E31 on 2026-12-13: the Terms of Service, the DPA (accepted through them, DPA sections 1 and 12) and the published subprocessors were reviewed and accepted; the privacy notice is updated before external onboarding |
| One environment or component uses up the shared team's quota or rate limit (D-E58) | MEDIUM | per-environment budgets that sum to the backends' share, with defaults of a third each (D-E60); pacing at one request per second and a pause on every 429 (D-E61); quota holds release messages unchanged; `HookRelayEmailQuotaOrBudgetExhausted`; the operator compares Resend's usage page with the split (E7) |

---

## 21. Open questions for the maintainer

**Answered.** The maintainer answered every question on **2026-12-12**, each with the recommended option; the decisions are recorded as D-E19, D-E28 (Q-E01), D-E14 and D-E15 (Q-E02), D-E31 (Q-E03), D-E32 (Q-E04), D-E33 (Q-E05), and D-E08, D-E09, D-E12, D-E22 and D-E23 (Q-E06).

| ID | Question | Recommendation | Maintainer answer (2026-12-12) |
|---|---|---|---|
| Q-E01 | Should a production instance with the console enabled refuse to start without email (`CFG-EMAIL-CONSOLE`)? The alternative is allowing it, with invitations shown as "Not sent". | **Refuse (fail closed).** After E3 an invitation without email cannot be accepted by anyone. The beta keeps both disabled until D-E28's prerequisites are met. | Recommended option: fail closed. A console-enabled production instance refuses to start without email enabled and configured; the beta keeps both off until D-E28's prerequisites are met. |
| Q-E02 | Accept catalogue v1 (Section 8, 11 kinds): owners and admins as the security group, the actor copied, at most 25 recipients, and endpoint-URL-change mail deferred to a follow-up? | **Accept as written**; add the URL-change notification as the first follow-up. | Recommended option: the 11-kind catalogue and its recipients as written; endpoint-URL-change mail is a follow-up. |
| Q-E03 | Accept Resend as a subprocessor (account data stored in the US) and its DPA, updating the privacy notice before external onboarding? | **Accept; complete the review before E7 uses real recipients** (staging uses operator-controlled mailboxes only until then). It is also a prerequisite for enabling the beta console (D-E28). | Recommended option: Resend accepted as a subprocessor (D-E31). **Completed 2026-12-13:** the Terms of Service were accepted at signup (acceptance confirmed on 2026-12-13, the signup time not retrieved), the DPA is accepted through them (DPA sections 1 and 12) and was reviewed, and the published subprocessors were reviewed and accepted; nothing is signed separately. |
| Q-E04 | Keep a break-glass way to obtain an accept link when email fails (for example an operator SQL re-invite procedure that returns the link once on the host)? | **No new mechanism now**: key and provider problems no longer fail queued invitations (they wait up to 23 h), and the operator re-invites after fixing delivery; revisit if support requests appear. | Recommended option: no break-glass (D-E32). |
| Q-E05 | Should `BILLING_PLAN.md` B.4 be amended to use this subsystem (one table, one worker, one provider) instead of its own `billing_notifications` email path? | **Yes**: B.4 keeps its in-app notification rows and enqueues email through `EmailNotificationService`; amend B.4 when it is next revised. | Recommended option: B.4 reuses this subsystem; cross-reference row in `BILLING_PLAN.md` Section 2 (D-E33). |
| Q-E06 | Approve the PROPOSED numbers: retention 30 d; reminder at 72 h; **`max-age` 23 h as the governing retry bound** from first due, with `max-attempts` 40 only as a safety stop and rate-limit, concurrency, quota and pause outcomes not counted (review H4); address caps **3 per 24 h per (organization, address)** and 10 per 24 h globally (review M2); inviter quota 50 per 24 h; security cap about 100 per hour per organization (approximate, review M3); auth pause 5 to 30 min. | **Approve**; all are configuration-only and bounded by start-up validation. | Recommended option: all numbers approved as revised. |

---

## 22. Out of scope

- Keycloak email verification and password reset over Resend SMTP (separate PR; it uses `compose.smtp.yml`, the `kc-egress` network and its own key). It is a prerequisite for enabling the beta console (D-E28), not for this PR.
- Alertmanager email (monitoring-stack branch).
- Billing emails (`BILLING_PLAN.md` B.4; see Q-E05).
- Ingesting Resend webhooks (bounces, complaints, deliveries); Resend's automatic suppression list covers reputation in the meantime.
- User-configurable notification preferences or digests; marketing or product email of any kind; localisation (English only in v1).
- Endpoint URL change notifications (follow-up, Q-E02).

---

## 23. Dependency admission

No new dependency. The HTTP client is Spring's `RestClient` over Apache HttpClient 5 (`httpclient5`, already admitted and pinned for the webhook transport and the Keycloak admin client); JSON is the Boot-managed Jackson 3 (`tools.jackson.*`); templating, escaping and encryption use the JDK. A template engine (Thymeleaf, Mustache) was considered and rejected under AGENTS.md section 4.1: eleven fixed templates do not justify a new dependency, its transitive footprint and its own escaping rules. The Resend Java SDK was rejected for the same reason and because it would bring its own HTTP stack. Test code uses `com.sun.net.httpserver` (permitted in tests, AGENTS.md section 3.4) and the existing Testcontainers setup; the fake Resend of the CI stacks is a standard-library Python script beside `scripts/smoke-receiver.py`.

---

## 24. Estimate summary

Revised after the review (L11), which suggested 18 to 22 days, and again for the maintainer requirements R1 to R11 (budget, holds, ordering, reminder caps, boundary tests, extra alerts).

| Milestone | Effort | Risk | Notes |
|---|---|---|---|
| E1 | M (about 2 days) | LOW | client, status-first classification, fake server |
| E2 | M (about 3 days) | MEDIUM | guard, cipher with byte-pinned signing format, deploy scripts and their tests, upgrade note, local capture mount |
| E5 | L (about 5.5 days) | HIGH | concurrency, fencing, expiry-safe recovery, holds, the durable budget and its ordering, application clock; independent review required (AUTH_PLAN Section 0 rule for HIGH) |
| E3 | L (about 5.5 days) | MEDIUM | backend change and cancellation paths, OpenAPI, frontend, the shared fake-Resend override for e2e and the live check |
| E4 | L (about 4 days) | MEDIUM | nine kinds, lookups, listener signature, savepoint enqueue, erasure, cap |
| E6 | M (about 2.5 days) | MEDIUM | failure injection with `ContainerPause` and `MutableClock` |
| E7 | S (about half a day of operator time, plus DNS propagation) | LOW | staging, later |
| **Total** | about 22 to 25 working days for E1 to E6 | | one PR, reviewed commit by commit |

---

## Appendix: Review disposition

Independent review of 2026-12-12: **APPROVE WITH CHANGES**, no blockers. It confirmed the code findings (six loops and a pool budget of 20 ≤ 24, the guard rules, the AAD, the invitation revocation paths, the e2e harness, `from_egress` TCP 443). Every finding is applied:

| Finding | Disposition | Where |
|---|---|---|
| H1 Recovery and release could violate `ck_email_expiry` and wedge the loop | Applied: CASE statements fail expired rows; the constraint applies to waiting states only; Expire also covers lease-expired `SENDING` rows; red-first integration tests | §6.1, §7.1 rule 2, §7.2, §18 E5, E6 |
| H2 Beta deploys break on the new required variable | Applied: upgrade note, release-notes operator action, prerequisites for enabling the beta console | D-E28, §12.3, §20, Q-E01, Q-E03 |
| H3 E2E must not weaken the production pin | Applied: no SSL-bundle setting; generated override with alias `api.resend.com`, ephemeral CA leaf and replaced JVM trust store, shared with `verify-compose-prod.py --live`; `compose.smoke.yml` untouched; SQL seeding kept for bulk specs | D-E17, Coordination, §11, §16 T12, §18 E3 |
| H4 Retry budget vs max-age | Applied: `max-age` governs; uncounted outcomes; exact first-due rule and key-window argument; application clock for tests; six-hour outage test | D-E08, D-E09, D-E30, §7.2, §7.3, §11, §18 E5, Q-E06 |
| M1 401/403 handling | Applied: release unchanged, escalating per-instance pause, paused ticks record success, unverified domain 403 included | D-E09, §7.2, §7.3, §13, §18 E7 |
| M2 Address quota | Applied: per (organization, address) plus a higher global cap, counted under the address lock, no request-content limiter subject; residual risk documented | D-E23, §6.2, §15, §16 T8 |
| M3 `security-email` cap and lock order | Applied: an unlocked approximate count over `email_messages`; no limiter row | D-E23, §15 |
| M4 Enqueue must not roll back a security action | Applied: render and encrypt first, savepoint insert, `ON CONFLICT DO NOTHING`, per-event dedupe keys, counted failures; invitations stay atomic | D-E29, §6.1, §13.1, §18 E4 |
| M5 Erasure | Applied: address NULLed at terminal for deleted recipients and in offboarding transaction 2 (by user and by confirmed address); independent of retention | D-E22, §6.1, §7.1, §14.2 |
| M6 2xx classification | Applied: status first; oversized or unparseable 2xx is `SENT` with `PROVIDER_ID_MISSING`, never retried | §7.3, §18 E1 |
| M7 Fail closed, tenant scope | Applied: default policy refuses invitation kinds, start-up check with the console; status query scoped by organization | D-E13, §8.2, §10.1, §18 E5 |
| M8 Transactional cancellation | Applied: cancellation by subject in every closing path; send-time check kept as the backstop | D-E13, §8.4, §18 E3 |
| L1 Kind count | Applied: 11 kinds, E4 covers nine, metric tag count fixed | D-E15, §8.1, §13.1, §23 |
| L2 Capture directory | Applied: default only in `application-local.yml`; bounded file count. The bind mount was dropped at E2: the local backend container is writable (D-E56) | §11, §18 E1, E2 |
| L3 Lookups | Applied: principal, project, key and actor lookups specified; listener gains the endpoint host | §8.5, §18 E4 |
| L4 Comments | Applied: `from_egress` and topology comments | §12.2, §12.4 |
| L5 Frontend and e2e scope | Applied: `actions.ts`, `routes.ts`, `invitations.spec.ts`, a11y and keyboard specs; e2e poll interval 1 s | §10.2, §11, §18 E3 |
| L6 BFF and backend together | Applied | D-E20, §10.1 |
| L7 Tracking claim | Applied: worded as documented behaviour, E7 verifies | D-E24, §17 |
| L8 Reply-to, `List-Unsubscribe`, suppressed "Sent" | Applied | §8.3, §10.1, §17, §18 E7 |
| L9 Removed user's copy | Applied: variant without the remover's address | §8.1, §18 E4 |
| L10 Master key reuse | Accepted by the review; keyring extraction byte-pinned | D-E11, §9.1, §18 E2 |
| L11 Estimate | Applied: 19 to 22 days | §24 |

### Maintainer requirements of 2026-12-12 (R1 to R11)

| Requirement | Decision | Where |
|---|---|---|
| R1 limits configurable, documented, boundary-tested | D-E34 | §11, §18 E2 to E5 |
| R2 global sending budget, 60 per day, shared team quota | D-E35, D-E45, D-E46 | §6.1, §7.2, §7.5, §11, §13, §18 E5, E7 |
| R3 rate limit vs quota exhaustion | D-E36, D-E48 | §7.3, §7.5, §18 E1, E5 |
| R4 absolute 23 h deadline | D-E37 | §7.1 rule 5, §7.2, §7.5, §18 E5 |
| R5 same key, same bytes | D-E38 | §18 E1, E5 |
| R6 reminders count against recipient caps | D-E39, D-E47 | §7.2, §15, §18 E3 |
| R7 cancel obsolete mail | D-E40 | §8.4, §18 E3, E4 |
| R8 keep only what is needed | D-E41 | §6.1, §14.3 |
| R9 operator alerts | D-E42 | §13.1, §13.3, §13.4 |
| R10 suppression never suppresses the audit event | D-E43 | §15, §18 E4 |
| R11 provider-plan independence | D-E44 | §7.5, §11 |

### Maintainer decisions of 2026-12-12 on the shared Resend team and the sending domains

| Decision | Follow-up decisions | Where |
|---|---|---|
| One Resend team for staging, beta and production; its rate limit and quotas shared by the backends, Keycloak and Alertmanager; a 429 is shared backpressure | D-E58; D-E60 (split and defaults), D-E61 (pacing and the rate-limit pause), D-E62 (placeholder senders refused) | §2, §7.2, §7.3, §7.5, §11, §12.3, §13.3, §15, §20, §18 E7 |
| Sending domains: production `notify.hook-relay.dev`, beta `notify.beta.hook-relay.dev`, staging `notify.staging.hook-relay.dev`; the code stays domain-agnostic | D-E59 (amends D-E04 and D-E28) | §3, §11, §12.3, §18 E7 |

### Independent review of the E5 checkpoint (2026-12-12) and the maintainer's answers

Review verdict: **APPROVE WITH CHANGES**, no blocker and no High. The maintainer answered the PROPOSED decisions on the same day: D-E45 changed (rolling 31-day monthly window), D-E64 changed (the policy check's condition is "email enabled"), D-E55, D-E62 and D-E65 tightened, the others accepted. Every finding was applied in the E5 fix round:

| Finding | Disposition | Where |
|---|---|---|
| M1 Calendar-month budget could exceed the quota of a billing cycle | Applied: rolling 31-day window; `SENT` rows kept at least 32 days by R11 | D-E45, §7.5, §14.1, §17 |
| M2 Address erasure at the terminal transition untested | Applied: one repository test per terminal statement with a `DELETED` recipient | §7.1 rule 1, §14.2 |
| L1 Uncounted outcomes consumed `max-attempts` | Applied: the safety stop counts counted failures only | D-E66 |
| L2 A 2xx without an ID was invisible; `SENT` rows kept stale codes | Applied: `PROVIDER_ID_MISSING` code and counter reason; earlier codes cleared | D-E66, §13.1 |
| L3 `scheduling-enabled=false` reachable in production | Applied: CFG-20 refuses it with email enabled | D-E65 |
| L4 Ancestor loggers bypassed CFG-07 | Applied, for the HTTP client and the JDBC loggers | D-E55 |
| L5 An unexpected exception stalled the batch; recovery ignored `max-attempts` | Applied: per-message handling as a counted failure; crashes counted, stop applied in recovery | D-E66 |
| L6 Section 17's "conservative either way" was wrong for a calendar month | Applied: corrected | §17 |
| L7 Documentation drift (test pool 21, D-E63's wording, the upgrade note's connection budget, the runbook's budget guarantee) | Applied | `docs/configuration.md`, D-E63, `deploy/README.md`, `docs/runbooks/email-delivery.md` |
| L8 Placeholder domains matched case-sensitively | Applied | D-E62 |
| Info: oversized responses read to the end on close | Applied: the request is aborted once the cap is exceeded | §7.3, `ResendClient` |
| Info: unquoted display name in `from` | Applied: an RFC 5322 quoted string | §8.3 |
| Info: log-hygiene coverage | Applied: content-unavailable, quota, rate-limit, recovery and capture paths | §9.2, §13.2 |
