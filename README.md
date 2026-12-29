# HookRelay

HookRelay is a multi-tenant webhook delivery service. A project sends an event to
`POST /v1/events`; HookRelay stores it in PostgreSQL, fans it out to every endpoint subscribed to
its event type, and delivers it to each as a signed HTTPS `POST`, retrying failures on a fixed
schedule and keeping undeliverable deliveries as dead letters that the project can inspect and
replay. It is one Spring Boot service on PostgreSQL and RabbitMQ (ADR-001 to ADR-003 in
[`docs/architecture.md`](docs/architecture.md)).
Diagrams of the architecture and of every implemented flow are in
[`docs/diagrams/`](docs/diagrams/README.md).

**The delivery promise is at least once, never exactly once (ADR-004).** A receiver can be sent
the same delivery more than once; every copy carries the same `webhook-id`, and receivers must
deduplicate by it ([`docs/receiving-webhooks.md`](docs/receiving-webhooks.md), section 7).

**Status.** HookRelay is not production-ready. An independent audit of `6c31087`
([`docs/PRODUCTION_READINESS_AUDIT.md`](docs/PRODUCTION_READINESS_AUDIT.md), 2026-11-23) rated
it NOT READY. The remediation programme
([`docs/PRODUCTION_REMEDIATION_MASTER_PLAN.md`](docs/PRODUCTION_REMEDIATION_MASTER_PLAN.md))
has merged Phases 0 to 8 into `main`: Phase 7 (API contract and documentation) in PR #35 on
2026-12-03 and Phase 8 (deployment, secrets, backups, runbooks, dependency governance) in PR #37 on
2026-12-05, with its follow-up step R8.4b in PRs #51 and #52. Phase 9 (verification gates and
re-audit) is pending: no result of its steps is recorded on `main`. The plan's gates, not this
README, decide when HookRelay may take customer traffic. Each statement below names the test or CI
step that proves it, or the step that will deliver it.

## Contents

- [Status by capability](#status-by-capability)
- [Quickstart](#quickstart)
- [API overview](#api-overview)
- [Receiving webhooks](#receiving-webhooks)
- [Delivery lifecycle](#delivery-lifecycle)
- [Operations](#operations)
- [Build and verification](#build-and-verification)
- [Security posture and accepted beta risks](#security-posture-and-accepted-beta-risks)
- [Project layout](#project-layout)

## Status by capability

"Verified in CI" means the named tests ran green in GitHub Actions: the Verify run
[47075057747](https://github.com/Lord-Lava/hookrelay/actions/runs/47075057747) on `main` @
`588a8e6` (PR #34 merged; `test` 2,054 tests and `e2eTest` 22 tests, 0 failures, 0 skipped, from
its `junit-xml` artifact), or the nightly bench run
[46956926980](https://github.com/Lord-Lava/hookrelay/actions/runs/46956926980) on `80496c8`.
Phase 7 (R7.1 to R7.4) was merged into `main` by PR #35 (merge commit `db52615`, 2026-12-03). Its CI
evidence is the Verify run
[47152755915](https://github.com/Lord-Lava/hookrelay/actions/runs/47152755915) of PR #35 on
`5f4ff83` (jobs `build`, `dependencies` and `static-analysis` green; `test` 2,276 tests and
`e2eTest` 22 tests, 0 failures, 0 skipped, from its `junit-xml` artifact). Its local evidence is
`./gradlew clean check` and `scripts/verify-compose.py` on commit `67ac548`, whose tree is
identical to `5f4ff83`. Phase 8 (R8.1 to R8.7) was merged by PR #37 (merge commit `2bb58f0`,
2026-12-05); its CI evidence is the Verify run
[47514636575](https://github.com/Lord-Lava/hookrelay/actions/runs/47514636575) on `main` @
`2bb58f0` (jobs `build`, `dependencies`, `static-analysis` and `osv-lockfile` green; `test` 2,517
tests and `e2eTest` 22 tests, 0 failures, 0 errors, 0 skipped, from its `junit-xml` artifact). No
run named in this paragraph covers a later commit; a commit that changes the tree needs its own run.

| Capability | State | Evidence |
|---|---|---|
| Event ingestion with project-scoped idempotency (`POST /v1/events`) | Implemented, verified in CI | `EventIngestionIntegrationTest`, `EventIngestionHttpIntegrationTest` |
| Transactional outbox, batched publisher with publisher confirms | Implemented, verified in CI | `OutboxStoreIntegrationTest`, `OutboxIntegrationTest`; ADR-021 |
| Fan-out to subscribed endpoints | Implemented, **disabled by default** (`FANOUT_ENABLED`) | `FanoutIntegrationTest`; CI step "Verify packaged application in isolated Compose services" (`verify-compose.py --fanout`); ADR-013 |
| Dispatcher, worker and SSRF-safe HTTPS transport | Implemented, **disabled by default** (`DELIVERY_DISPATCHER_ENABLED`) | `EndToEndDeliveryIntegrationTest` (`e2eTest`), the execution suite `com.hookrelay.delivery.execution`; ADR-017, ADR-026 |
| Webhook signing (Standard Webhooks compatible) | Implemented, verified in CI | `HmacSha256WebhookSignerTest` (known-answer vectors), `ReceivingWebhooksDocumentationTest`; ADR-015 |
| Retry schedule (policy v2: 8 attempts, 24 h cycle) | Implemented, verified in CI | `RetrySchedulerTest`, `RetryPolicyBindingTest`; ADR-018 |
| Dead letters and single-delivery replay | Implemented, verified in CI | `DeliveryReplayHttpIntegrationTest`, `DeliveryReplayIntegrationTest`; ADR-020 |
| Delivery, attempt, cycle and event read API | Implemented (R7.1, merged in PR #35); verified in the PR #35 CI run | `DeliveryApiHttpIntegrationTest`, `DeliveryQueryRepositoryIntegrationTest`; ADR-023 |
| API contract: every documented status proven by a named HTTP test | Implemented (R7.2, merged in PR #35); verified in the PR #35 CI run | `OpenApiContractTest`, `ApiStatusContractIntegrationTest` |
| Compose end-to-end smoke with a TLS receiver, both Postman collections in Newman | Implemented (R7.3, merged in PR #35); verified in the PR #35 CI run (`build` job, end-to-end Compose and Newman step) | `scripts/verify-compose.py --e2e --newman-image`, [`postman/README.md`](postman/README.md) |
| Endpoint management, subscriptions, signing-secret rotation | Implemented, verified in CI | `EndpointControllerIntegrationTest`, `EndpointLifecycleIntegrationTest`, `EndpointDeletionHttpIntegrationTest`; ADR-009, ADR-019 |
| Default-deny admission, project rate limit, body and header caps | Implemented, verified in CI | `HttpSecurityIntegrationTest`, `AdmissionPathTest`; ADR-011, ADR-016 |
| Metrics, health and info on a private management port (9090) | Implemented, verified in CI | `ManagementExposureIntegrationTest`, `HealthGroupsIntegrationTest`, the Compose smoke; ADR-022 |
| Dashboards, alert rules, opt-in Compose observability profile | Implemented, opt-in | CI steps "Validate alert rules, Prometheus and Alertmanager configuration" and "Verify the observability profile against the packaged application"; [`docs/observability.md`](docs/observability.md) |
| Structured ECS logs with correlation identifiers | Implemented, verified in CI | `StructuredLoggingIntegrationTest`, `RequestIdFilterIntegrationTest` |
| Retention job | Implemented, **disabled by default** (`RETENTION_ENABLED`) | `RetentionStoreIntegrationTest`, `RetentionPlanIntegrationTest`; ADR-021 addendum |
| Capacity targets (outbox drain, dispatch throughput and isolation) | Measured on the reference runner, approved targets met | nightly run 46956926980; [`docs/capacity/README.md`](docs/capacity/README.md) |
| Configuration reference, fail-closed `prod` profile | Implemented (R8.1, merged in PR #37); verified in CI (Verify run 47514636575 on `main` @ `2bb58f0`) | `ProductionConfigurationGuardTest`, `ProdProfileStartupIntegrationTest`, `TomcatHardeningIntegrationTest`, `scripts/check-config-hygiene.py`; [`docs/configuration.md`](docs/configuration.md) |
| Release pipeline with digest-pinned images, HEALTHCHECK, Trivy gate, signed image and attached SBOM | Implemented (R8.2, merged in PR #37); the Release workflow published the pre-releases v0.1.0, v0.1.1, v0.2.0 (superseded) and v0.2.1 (runs [47572188578](https://github.com/Lord-Lava/hookrelay/actions/runs/47572188578), [47652678898](https://github.com/Lord-Lava/hookrelay/actions/runs/47652678898), [48142285675](https://github.com/Lord-Lava/hookrelay/actions/runs/48142285675) and [48252452189](https://github.com/Lord-Lava/hookrelay/actions/runs/48252452189)) | `.github/workflows/release.yml`, `scripts/check-image-pins.py`, the compose smoke's `image-contract` and `container-healthy` assertions; [`docs/release-process.md`](docs/release-process.md) |
| Beta deployment (hardened Compose, Caddy TLS, egress policy) | Implemented (R8.3, merged in PR #37); static and `--live` topology checks in CI (Verify run 47514636575); deployed to the Azure beta host `hr-beta` as v0.2.1 on 2026-12-09; the VM is deallocated between operator sessions ([deployment log](docs/operations/deployment-log.md)) | `scripts/verify-compose-prod.py` (static and `--live`), `deploy/egress/verify-egress.sh`; [`deploy/README.md`](deploy/README.md), ADR-024 |
| Staging environment and game day (R9.2) | Azure staging VMs `hr-staging` and `hr-staging-receiver` provisioned by the maintainer on 2026-12-11; release candidate v0.3.0 (`262fa2f6`) deployed on 2026-12-13, sections 3 to 21 of the deployment procedure ([report](docs/operations/staging-deployment-report-2026-12-13.md), section 13 re-checked by hand); the first game day ran on 2026-12-13 and did **not** qualify (incomplete run: GD-1 intake 41,991 of 42,000 `202`, the 9 others client-side errors; GD-2 to GD-7 in part only); game day 2 ran on 2026-12-14 and 15 against v0.3.2 and **failed** (criteria 1, 3 and 5 failed, 7 not measured, 9 and 13 not met; operated by a delegated assistant, so P4 is not met); game day 3 ran on 2026-12-26 and 27 against v0.4.1 under P11 and **failed** (criteria 1, 5, 9 and 13 failed; criteria 2, 3, 4, 6, 7, 8, 10, 11 and 12 passed; P4 deviation log signed and P11 post-run revocations/rotations completed); game day 4 has not run: the load trial of 2026-12-28 on v0.4.3 passed its steady load at 20 events per second, but one late retry closed the start gate; the trial of 2026-12-29 on v0.4.4 passed at the same load and opened it (a trial is not evidence for a criterion) | [readiness record and deployment procedure](docs/operations/staging-deployment.md), [game-day procedure](docs/operations/staging-game-day.md), [load trial](docs/operations/staging-load-trial.md), [evidence template](docs/verification/game-day-template.md), [game day 2026-12-13](docs/verification/GAME_DAY_2026-12-13.md), [game day 2026-12-14](docs/verification/GAME_DAY_2026-12-14.md), [game day 2026-12-26](docs/verification/GAME_DAY_2026-12-26.md), [load trial 2026-12-28](docs/verification/LOAD_TRIAL_2026-12-28.md), [load trial 2026-12-29](docs/verification/LOAD_TRIAL_2026-12-29.md) |
| Secret store, file injection and rotation runbooks; KMS | Implemented (R8.4, merged in PR #37; secrets in tmpfs with an unlock after every boot since R8.4b, PR #51); rotation drilled locally, and every secret carried over from v0.1.1 rotated on `hr-beta` on 2026-12-09, the signing master key from `v1` to `v2` ([deployment log](docs/operations/deployment-log.md)); KMS deferred (accepted beta risk) | `SigningPropertiesBindingTest`, `scripts/test_render_secrets.py`, `deploy/bin/render-secrets.sh`; [`docs/secrets.md`](docs/secrets.md), [rotation runbook](docs/runbooks/signing-master-key-rotation.md), ADR-025 |
| Backups and restore drill | pgBackRest + nightly encrypted dump + drill scripts and CI drill implemented (step R8.5, merged in PR #37); the nightly CI drill (`nightly.yml`, job `restore-drill`) passed, for example in run [48601632648](https://github.com/Lord-Lava/hookrelay/actions/runs/48601632648); the [deployment log](docs/operations/deployment-log.md) records a passing off-host drill (2026-12-06) and a passing `--latest` drill on `hr-beta` (2026-12-09); the monthly host drill starts with step R9.2 | [docs/operations/backup-restore.md](docs/operations/backup-restore.md) |
| Dashboard identity provider (Keycloak 26.8.4: sign-in host, realm as code, own database, admin console by SSH tunnel only) | Implemented in Phase A (step A.1 of [`docs/AUTH_PLAN.md`](docs/AUTH_PLAN.md)); verified locally; deployed to the beta host `hr-beta` with v0.2.1 on 2026-12-09; the VM is deallocated between operator sessions ([deployment log](docs/operations/deployment-log.md)); the backend's console API uses it (steps A.2 to A.8), and the dashboard signs in through it (steps F.2 and F.3); SMTP through Resend's relay prepared for the beta and staging (Q-A03 and D-A19 to D-A26; each Accepted (maintainer, 2026-12-12), the beta's abuse risk included; staging in bounded verification windows; refused on production until the abuse controls of D-A19 exist; not yet sent from any host), off until an operator enables it | `KeycloakRealmImportE2ETest` (`e2eTest`), `scripts/check-keycloak-realm.py`, `scripts/verify-compose-prod.py` (static and `--live`); [`deploy/README.md`](deploy/README.md#keycloak-dashboard-identity-step-a1), ADR-028 |
| Console organizations, memberships, roles and organization audit log | Implemented in Phase A (step A.3 of [`docs/AUTH_PLAN.md`](docs/AUTH_PLAN.md)); verified locally; the dashboard's organization and member pages use it (step F.4 of [`docs/FRONTEND_PLAN.md`](docs/FRONTEND_PLAN.md), PR #62), and its audit log page (F.7, PR #71); projects and keys added in A.5 | `ConsolePermissionMatrixHttpIntegrationTest`, `MembershipRepositoryIntegrationTest`, `RoleTest`, `RoleChangePolicyTest`; [`docs/identity-operations.md`](docs/identity-operations.md), ADR-030, ADR-031 |
| Console invitations (email-bound, single-use, expiring links, emailed to the invited address with one reminder) | Implemented in Phase A (step A.4 of [`docs/AUTH_PLAN.md`](docs/AUTH_PLAN.md)); verified locally; the dashboard's invitation pages use it (F.4, PR #62); acceptance and creation rate-limited (A.8); since E3 of [`docs/EMAIL_PLAN.md`](docs/EMAIL_PLAN.md) the link is emailed instead of returned, with per-address caps | `InvitationConsoleHttpIntegrationTest`, `InvitationServiceTest`, `InvitationTokensTest`; [`docs/identity-operations.md`](docs/identity-operations.md#revoking-every-open-invitation-of-an-organization-incident), ADR-030 amendment |
| Console projects and API keys (a raw key shown once, only its SHA-256 stored; explicit API-key or user actor in the tenant context) | Implemented in Phase A (step A.5 of [`docs/AUTH_PLAN.md`](docs/AUTH_PLAN.md)); verified locally; the dashboard's project and API-key pages use it (F.5, PR #63); key creation rate-limited (A.8) | `ProjectConsoleHttpIntegrationTest`, `ApiKeyConsoleHttpIntegrationTest`, `ApiKeyGeneratorTest`, `ActorTest`, `SchemaUpgradeIntegrationTest` (V30 to V34); [Creating API keys](#creating-api-keys), [key compromise runbook](docs/runbooks/api-key-compromise.md), ADR-031 amendment |
| Console mirrors of the machine project routes (endpoints, subscriptions, events, deliveries, attempts, cycles, replay; the machine API's bodies, a role check and one organization audit row per change) | Implemented in Phase A (step A.6 of [`docs/AUTH_PLAN.md`](docs/AUTH_PLAN.md)); verified locally; the dashboard's endpoint, event, delivery and replay pages use it (F.6, PR #67); console secret rotations rate-limited (A.8) | `ConsoleEndpointHttpIntegrationTest`, `ConsoleDeliveryHttpIntegrationTest`, `ConsoleEventHttpIntegrationTest`, `ConsoleAuditMutationListenersTest`, `ConsolePermissionMatrixHttpIntegrationTest`; [`docs/openapi.yaml`](docs/openapi.yaml) (operations `console...`), ADR-030 |
| Console offboarding (account deletion with the Keycloak user, organization deactivation revoking every API key; operator reactivation) | Implemented in Phase A (step A.7 of [`docs/AUTH_PLAN.md`](docs/AUTH_PLAN.md)); verified locally with a stub of Keycloak's Admin REST API and, since step A.9, against a real Keycloak (`ConsoleKeycloakE2ETest`); the dashboard's account deletion and organization deactivation use it (F.7, PR #71); rate-limited (A.8) | `AccountDeletionHttpIntegrationTest`, `OrganizationDeactivationHttpIntegrationTest`, `KeycloakAdminClientTest`, `UserOffboardingServiceTest`, `ConsoleKeycloakE2ETest`; [`docs/identity-operations.md`](docs/identity-operations.md#deleting-the-account-of-a-data-subject-who-cannot-sign-in), ADR-032 |
| Console rate limits (a per-user request window and per-action quotas counted in PostgreSQL; 429 `console-rate-limited` with `Retry-After`) | Implemented in Phase A (step A.8 of [`docs/AUTH_PLAN.md`](docs/AUTH_PLAN.md)); verified locally; values approved 2026-12-05 and configuration-only | `ConsoleRateLimitHttpIntegrationTest`, `ConsoleActionQuotaHttpIntegrationTest`, `ConsoleRateLimitPropertiesTest`, `ConsoleActionLimiterTest`; [configuration](docs/configuration.md), [auth failure runbook](docs/runbooks/auth-failure-spike.md), ADR-030 amendment |
| Dashboard identity end to end (real Keycloak tokens from the Authorization Code flow with PKCE through the console API, offboarding through the real Admin REST API, three identity alerts; the Phase A gate) | Implemented in Phase A (step A.9 of [`docs/AUTH_PLAN.md`](docs/AUTH_PLAN.md)); end-to-end tests passed in CI run [47678878411](https://github.com/Lord-Lava/hookrelay/actions/runs/47678878411); independent review APPROVE (2026-12-06); gate PASS on 2026-12-10: its dashboard criteria M.8 and M.7 (steps F.2 and F.3) passed in CI run [48603469754](https://github.com/Lord-Lava/hookrelay/actions/runs/48603469754) on `main`. Phase 9 must also run S-A1 to S-A5 and G-A1 to G-A4, see `docs/verification/phase-a-identity.md` (hand-off added 2026-12-06) | `ConsoleKeycloakE2ETest` (`e2eTest`), the console alerts' `promtool` scenarios, `ConsolePermissionMatrixHttpIntegrationTest`; [evidence and gate record](docs/verification/phase-a-identity.md) |
| Dashboard sign-in (Next.js backend-for-frontend with server-side sessions, Origin check and nonce CSP; its container image, Caddy site `app.`, host firewall rules, release signing and Playwright suite) | Implemented on `main` (steps F.1 to F.3 of [`docs/FRONTEND_PLAN.md`](docs/FRONTEND_PLAN.md)); Playwright in Chromium and Firefox against the real Keycloak passes in CI (for example run [48603469754](https://github.com/Lord-Lava/hookrelay/actions/runs/48603469754)); not yet deployed on a beta host; the product pages are steps F.4 to F.7 | `frontend/test/` (`npm test`), `frontend/e2e/` (`scripts/verify-dashboard-e2e.py`), `scripts/verify-compose-prod.py`; [`frontend/README.md`](frontend/README.md), [`deploy/README.md`](deploy/README.md#dashboard-step-f3), ADR-037, ADR-038 |
| Complete runbooks and alert routing | Implemented: 28 runbooks, the 21 created by R6.3 and completed in step R8.6, the two secrets runbooks of R8.4, the host-unlock runbook of R8.4b, the two Keycloak runbooks of A.1, the email delivery runbook of E5 ([`docs/EMAIL_PLAN.md`](docs/EMAIL_PLAN.md)) and the developer documentation's deploy and rollback runbook of DD.5; Alertmanager routing in `deploy/observability/alertmanager.yml` (critical to the `page` receiver, warning and info to `ticket`, seven inhibition rules), which runs in the local Compose `observability` profile and, since [ADR-040](docs/architecture.md#adr-040-on-host-monitoring-in-every-environment-with-email-alerting), on every deployment host with Prometheus and Grafana and alert e-mail through an SMTP relay (implemented on this branch, not yet deployed; the beta host needs the mandatory upgrade steps of [`deploy/README.md`](deploy/README.md#upgrades) and the maintainer's choice of SMTP provider), while what pages from outside the host is the scheduled workflow `.github/workflows/beta-host-check.yml` ([`docs/observability.md`](docs/observability.md#host-lock-state)) | [`docs/runbooks/README.md`](docs/runbooks/README.md); `scripts/check-runbooks.py`, `scripts/verify-observability.py`; an operator who did not write them executes them in the R9.2 game day (not yet run) |
| Dependency governance (httpclient5 admission record, CODEOWNERS, update automation) | Implemented in step R8.7: the httpclient5 admission record in [`docs/dependency-review.md`](docs/dependency-review.md) and `.github/CODEOWNERS`; Dependabot (`.github/dependabot.yml`, present since before the remediation) kept and extended with a group for routine Gradle updates; Renovate evaluated and not adopted ([`docs/dependency-update-procedure.md`](docs/dependency-update-procedure.md#renovate)) | [`docs/dependency-update-procedure.md`](docs/dependency-update-procedure.md); CODEOWNERS takes effect only with branch protection's "Require review from Code Owners", a maintainer setting (`CONTRIBUTING.md`) |
| Dashboard product pages (organizations, members and invitations, projects and API keys, endpoints, deliveries, replay and event payloads, account deletion, organization deactivation and the audit log) | Implemented on `main` (steps F.4 to F.7 of [`docs/FRONTEND_PLAN.md`](docs/FRONTEND_PLAN.md), PRs #62, #63, #67 and #71; the accessibility and hardening pass F.9 in PR #73, recorded in [`docs/verification/dashboard-accessibility.md`](docs/verification/dashboard-accessibility.md), not a conformance claim); not yet deployed on a beta host | Playwright journeys in `frontend/e2e/`, run by the `frontend-e2e` jobs of `verify.yml` |
| Batch replay, billing (with the dashboard's usage and billing pages, step F.8) | Not implemented | not in the remediation plan; the dashboard and billing are planned in [`docs/FRONTEND_PLAN.md`](docs/FRONTEND_PLAN.md) and [`docs/BILLING_PLAN.md`](docs/BILLING_PLAN.md); the dashboard's interface design (APPROVED 2026-12-09, for steps F.4 to F.7) is [`docs/design/dashboard.md`](docs/design/dashboard.md) |
| Public developer documentation (`docs.hook-relay.dev`: quickstart, concepts, guides, API reference, errors, changelog) | Built and gated in CI (`docs-site/`, steps DD.1 to DD.4 of [`docs/DEVELOPER_DOCS_PLAN.md`](docs/DEVELOPER_DOCS_PLAN.md)); the deploy to Cloudflare Pages is implemented (`.github/workflows/docs-deploy.yml`, step DD.5) but not yet run; not launched: DD.6, a post-release gate of the v0.4.0 milestone, passes with `noindex` on, and `noindex` comes off later in a reviewed launch erratum after the naming decision (#75; `docs/release-process.md`, "v0.4.0 milestone"); onboarding is by invitation until self-service sign-up follows Keycloak's SMTP; a prerequisite for external customer onboarding (maintainer decision D-DD17, 2026-12-11) | [`docs-site/README.md`](docs-site/README.md); [`docs/runbooks/docs-site-deploy-rollback.md`](docs/runbooks/docs-site-deploy-rollback.md) |
| Transactional email from the backend (invitations emailed to the invitee, reminders, API key, signing-secret and membership notifications; durable PostgreSQL email outbox; Resend HTTPS API) | Implemented in milestones E1 to E6 of [`docs/EMAIL_PLAN.md`](docs/EMAIL_PLAN.md) (one feature pull request; ADR-041); not enabled on the beta host, which keeps `HOOKRELAY_EMAIL_ENABLED=false` while its console is off (decision D-E28); the operator's staging verification E7 is not yet run; Keycloak's verification and reset mails are a separate change | `EmailOutboxIntegrationTest`, `EmailFailureInjectionIntegrationTest`, `InvitationEmailHttpIntegrationTest`, `SecurityNotificationHttpIntegrationTest`, the email alerts' `promtool` scenarios, the fake Resend of the dashboard e2e and the live topology check (`scripts/fake-resend.py`); runbook [`docs/runbooks/email-delivery.md`](docs/runbooks/email-delivery.md) |

## Quickstart

Prerequisites: Docker Engine with Compose v2, `curl`, `jq` and `openssl`. The commands run from
the repository root and use the local-only development credentials of
[`.env.example`](.env.example); never use them outside your machine.

Start the stack with fan-out and the dispatcher switched on. Both are off by default; fan-out
also needs an explicit rollout acknowledgement and a cutoff, and events accepted before the cutoff
are not fanned out
([`docs/PHASE_3_STEP_2_VERIFICATION.md`](docs/PHASE_3_STEP_2_VERIFICATION.md) has the rollout
checklist for a real deployment):

```bash
cp .env.example .env
sed -i.bak "s|^SIGNING_ENCRYPTION_KEY=.*|SIGNING_ENCRYPTION_KEY=$(openssl rand -base64 32)|" .env && rm .env.bak
FANOUT_ENABLED=true FANOUT_ROLLOUT_REVIEWED=true \
FANOUT_ACCEPT_EVENTS_FROM="$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
DELIVERY_DISPATCHER_ENABLED=true \
docker compose up -d --build
until [ "$(curl -s -o /dev/null -w '%{http_code}' http://localhost:8080/v1/events)" = 401 ]; do sleep 2; done
```

The last line waits until the API answers; without an API key every path answers `401`.
`SIGNING_ENCRYPTION_KEY` is required: without it the backend does not start (Compose refuses an
empty value, and the dispatcher's startup check needs the key).

Register an endpoint, subscribe it, and send an event. The example endpoint,
`https://example.com/hookrelay-quickstart`, does not accept webhooks, so the delivery ends as a
dead letter, which the last commands find and replay; register a URL you control to see it
delivered. The URL must be HTTPS on port 443 and resolve to public addresses only.

```bash
API=http://localhost:8080
KEY=hr_live_localdev_development_only_change_me
ENDPOINT=$(curl -s --fail-with-body "$API/v1/endpoints" -H "X-Api-Key: $KEY" \
  -H 'Content-Type: application/json' \
  -d '{"url":"https://example.com/hookrelay-quickstart","description":"quickstart"}' | jq -r .id)
curl -s --fail-with-body -X PUT "$API/v1/endpoints/$ENDPOINT/subscriptions/payment.succeeded" \
  -H "X-Api-Key: $KEY" | jq .
EVENT=$(curl -s --fail-with-body "$API/v1/events" -H "X-Api-Key: $KEY" \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: payment-pay_123-succeeded' \
  -d '{"eventType":"payment.succeeded","data":{"paymentId":"pay_123","amount":4999,"currency":"INR"}}' \
  | jq -r .eventId)
echo "event $EVENT"
```

The endpoint response (not shown above) carries its `signingSecret` once; a receiver needs it to
verify signatures. Ingestion answers `202 Accepted` once the event and its outbox row are
committed; delivery happens asynchronously. After a few seconds, list the event's deliveries and
look at the attempts and the reason the delivery stopped:

```bash
curl -s "$API/v1/events/$EVENT/deliveries" -H "X-Api-Key: $KEY" \
  | jq '.deliveries[] | {id, status, attemptCount, lastErrorCode, destinationUrl}'
DELIVERY=$(curl -s "$API/v1/events/$EVENT/deliveries" -H "X-Api-Key: $KEY" | jq -r '.deliveries[0].id')
curl -s "$API/v1/deliveries/$DELIVERY/attempts" -H "X-Api-Key: $KEY" \
  | jq '.attempts[] | {attemptNumber, outcome, httpStatus, errorCode, durationMs}'
curl -s "$API/v1/deliveries?status=DEAD_LETTERED" -H "X-Api-Key: $KEY" | jq '.deliveries | length'
curl -s -X POST "$API/v1/deliveries/$DELIVERY/replay" -H "X-Api-Key: $KEY" \
  -H 'Idempotency-Key: quickstart-replay-1' | jq .
```

A permanent failure (for example `HTTP_4XX` or `TLS_FAILURE`) dead-letters after one attempt; a
retryable one (`HTTP_5XX`, `TIMEOUT`, `DNS_FAILURE`, ...) shows `RETRY_SCHEDULED` with the next
attempt due on the schedule below, and replay answers `409` until the delivery is dead-lettered.
To watch a delivery succeed against a local HTTPS receiver, run the Compose end-to-end smoke
([Build and verification](#build-and-verification)).

Stop the stack with `docker compose down` (keeps the volumes) or `docker compose down -v`
(deletes the local database and broker data).

Services of the local stack:

| Service | Address |
|---|---|
| Backend API | `http://localhost:8080` |
| Management (health, probes, Prometheus, info) | `backend:9090` on the Compose network only; never published to the host |
| PostgreSQL | `localhost:5432` |
| RabbitMQ AMQP / management UI | `localhost:5672` / `http://localhost:15672` |
| Prometheus, Grafana, Alertmanager (observability profile) | `http://localhost:9091`, `http://localhost:3000` (login `GRAFANA_ADMIN_USER` / `GRAFANA_ADMIN_PASSWORD`), `http://localhost:9093` |
| Keycloak (dashboard sign-in, realm `hookrelay`) | `http://localhost:8180`, issuer `http://localhost:8180/realms/hookrelay`; the management port 9000 stays unpublished |

The `local` Spring profile, which Compose uses, seeds a development organization and project and
registers the API key from `HOOKRELAY_DEV_API_KEY`; the key is never logged.

**Local Keycloak.** `docker compose up` also builds and starts Keycloak (step A.1 of
[`docs/AUTH_PLAN.md`](docs/AUTH_PLAN.md), ADR-028) from `deploy/keycloak/Dockerfile` with the
local realm file `config/keycloak/hookrelay-realm.local.json` (redirects to the local dashboard at
`http://localhost:3001`, email verification off, local only). Nothing depends on it, and the
first build pulls the pinned Keycloak image. Its database and role are created by
`config/postgres/initdb-local/20-keycloak.sh` with the password `KEYCLOAK_LOCAL_DB_PASSWORD` of
`.env`, but only when PostgreSQL initialises an empty volume. For a volume created before step
A.1, either run the same script in the running container:

```bash
docker compose up -d --wait postgres
config/postgres/bin/ensure-keycloak-local.sh
docker compose up -d keycloak
```

or delete every local volume, including all local events and endpoints, with
`docker compose down -v`. There is no administrator; create a temporary one when you need the
admin console (`docker compose stop keycloak`, then
`docker compose run --rm --no-deps keycloak bootstrap-admin user --optimized --username tmp-admin`,
then `docker compose start keycloak`; the console is `http://localhost:8180/admin/`).

**Profiles.** `local` is for laptops and the disposable Compose smoke stacks only; the Gradle
tests use `test`; the private beta and every later environment run `prod`
(`SPRING_PROFILES_ACTIVE=prod`, never together with `local`). Before any bean is created, `prod`
refuses unsafe or incomplete configuration, such as a missing `SIGNING_ENCRYPTION_KEY`, a local or
default password, the development API key, plain-text logs or test-only flags, and names every
offending property without its value (rules CFG-01 to CFG-22). Every key, its default and its
value per environment are in [`docs/configuration.md`](docs/configuration.md).

## API overview

[`docs/openapi.yaml`](docs/openapi.yaml) (version 0.2.0) is the contract. Every documented
status, header and problem example is proven by a named HTTP test (`OpenApiContractTest` maps
each one; [`docs/testing.md`](docs/testing.md), "API contract"). Before general availability the
version's minor number goes up with every wire-visible change: a path, method, parameter, header,
status or schema that changes what a request or response carries. Changes that only describe the
wire, such as an `operationId`, a tag or description text, keep the version (they can still rename
the methods of a generated client). A deprecation is marked in the contract, announced in the
developer documentation's changelog, and kept for at least 90 days before general availability and
6 months after it; the contract's `info.description` states this policy, which the documentation's
versioning page publishes (PROPOSED values, `docs/DEVELOPER_DOCS_PLAN.md` Q-DD06). Every route below needs
`X-Api-Key`; the project comes from the key, never from the request (ADR-005).

**Console API (internal).** `/v1/console/**` (step A.2 of [`docs/AUTH_PLAN.md`](docs/AUTH_PLAN.md),
ADR-029; tag `console` in the contract) serves the dashboard's backend-for-frontend only. It
accepts a Keycloak access token of the dashboard client
(`Authorization: Bearer`, audience `hookrelay-api`) and never an API key, and an API key never
opens it. It is off unless `HOOKRELAY_CONSOLE_ENABLED=true`, and Caddy answers 404 for
`/v1/console/*` on the public API host, so it is not part of the public machine API. Request paths
must be canonical on every route: a path parameter (`;`), an encoded `%`, `.` or `;`, an encoded
slash or backslash and a dot segment are refused with `400 Request path is not acceptable`, as
is a method other than `DELETE`, `GET`, `HEAD`, `OPTIONS`, `PATCH`, `POST` and `PUT` (decision D-A16).

Since step A.3 (ADR-030, ADR-031) the console holds organizations, memberships and roles:
`GET /v1/console/me` lists the caller's organizations, `/v1/console/organizations` lists, creates,
reads and renames them, `.../{organizationId}/members` lists members, changes roles and removes
members (or lets the caller leave), and `.../{organizationId}/audit-events` reads the organization's
append-only audit log. Each route declares the permission it needs (owner, admin, developer and
viewer map to the fixed permission sets of `docs/AUTH_PLAN.md` Section 6), a route without one
stops start-up, and another organization's ID always answers 404. An organization keeps at least
one owner, enforced in the service and by a deferred database trigger. Organizations created
before A.3 have no members; [`docs/identity-operations.md`](docs/identity-operations.md) assigns an
owner.

Since step A.4 (ADR-030 amendment) owners and admins invite people:
`.../{organizationId}/invitations` creates, lists and revokes invitations (an admin invites, replaces
and revokes developer and viewer invitations only), and `POST /v1/console/invitations/accept` lets
the signed-in user whose verified email is the invited address accept once within 7 days. The
creating response alone carries the single-use link
(`<HOOKRELAY_DASHBOARD_BASE_URL>/invitations/accept#token=hri_...`, the token in the URL fragment);
HookRelay stores only its SHA-256 and sends no email. Every invalid token (unknown, expired,
revoked, used, or of a deactivated organization) answers the same 404.

Since step A.5 (ADR-031 amendment) the console manages projects and their API keys:
`.../{organizationId}/projects` lists and creates projects (owners and admins create them, at most
20 per organization by default), `/v1/console/projects/{projectId}` reads and renames one, and
`/v1/console/projects/{projectId}/api-keys` lists, creates and (with `.../{apiKeyId}`) revokes the
project's keys (owners, admins and developers; viewers read only). A project ID or key ID of
another organization answers 404. See [Creating API keys](#creating-api-keys).

Since step A.6 the console mirrors every machine route of a project's resources under
`/v1/console/projects/{projectId}`: endpoints (`/endpoints`, list, create, read, update, delete,
`enable`, `disable`, `rotate-secret`), subscriptions (`.../{endpointId}/subscriptions`), one event
(`/events/{eventId}`, read only; the console has no ingestion route), the deliveries of an event
(`/events/{eventId}/deliveries`), deliveries with their attempts and cycles (`/deliveries`), and
replay (`/deliveries/{deliveryId}/replay`). A mirror takes the machine route's parameters and
body and returns its body and status for the same project, signing secrets of creation and
rotation included; every member reads, owners, admins and developers change and replay. Each
change is checked again under the organization's row lock and writes one row of the organization's
audit log (none for an idempotent no-op such as enabling an enabled endpoint or repeating a
replay); a machine change writes none. A console replay records the user as its actor and is
charged by the project's replay quota, shared with the machine client; console requests are not
charged by the project's request quota. Console paths must be canonical, so a path value that
needs percent-encoding answers `400 Request path is not acceptable` where the machine route
validates it.

Since step A.7 (ADR-032) users and owners offboard themselves: `DELETE /v1/console/me` with the
header `X-Confirm-Delete: delete-my-account` deletes the caller's account (`204`; `202` with
`{"status": "DELETION_PENDING"}` while Keycloak cannot be reached, completed by a retry job within
minutes; `409 last-owner` listing the active organizations the caller is the only owner of). The
caller's memberships are removed and its console access ends with the next request; the user row
stays, anonymised, for the audit log. `POST /v1/console/organizations/{organizationId}/deactivate`
with `{"confirmName": "<current name>"}` (owners only) deactivates an organization: every API key
of its projects is revoked at once (the machine API answers `401` from the next request), open
invitations are revoked, and every console route of the organization answers 404; deliveries of
events accepted before keep running to their terminal states. Reactivation is an operator
procedure ([`docs/identity-operations.md`](docs/identity-operations.md)).

| Route | Purpose |
|---|---|
| `POST /v1/events` | Accept an event (`202`); optional `Idempotency-Key` |
| `GET /v1/events/{eventId}` | The event with its stored `data` (`Cache-Control: no-store`) |
| `GET /v1/events/{eventId}/deliveries` | The event's deliveries: how to find a `deliveryId` |
| `GET /v1/deliveries` | The project's deliveries, newest first; filters `status`, `endpointId`, `eventId`, `createdAfter`, `createdBefore` |
| `GET /v1/deliveries/{deliveryId}` | One delivery, including `destinationUrl` |
| `GET /v1/deliveries/{deliveryId}/attempts` | Its attempts over all cycles |
| `GET /v1/deliveries/{deliveryId}/cycles` | Its cycles (cycle 0 is the fan-out, each replay adds one) |
| `POST /v1/deliveries/{deliveryId}/replay` | Replay a dead letter in a new cycle (`202`, repeat `200`) |
| `POST /v1/endpoints`, `GET /v1/endpoints` | Create (returns the signing secret once) and list endpoints |
| `GET`, `PATCH`, `DELETE /v1/endpoints/{endpointId}` | Read, update (URL, description, enabled) and soft-delete an endpoint |
| `POST /v1/endpoints/{endpointId}/enable`, `/disable`, `/rotate-secret` | Toggle delivery; rotate the signing secret (returned once) |
| `PUT`, `DELETE /v1/endpoints/{endpointId}/subscriptions/{eventType}`, `GET .../subscriptions` | Subscribe, unsubscribe, list subscriptions |

### Errors, pagination and request IDs

- Errors are RFC 9457 `application/problem+json` documents with `type` (`about:blank`), `title`,
  `status`, `detail` and `timestamp`; bean-validation failures add an `errors` object. Details are
  fixed sentences that do not echo free-form request content; a `404` may name the validated
  endpoint ID or event type it could not find. An unexpected server error is `500` with the
  generic detail `An unexpected error occurred`; the cause is logged, never returned.
- Status codes: `400` invalid input, `401` missing or invalid key (with `WWW-Authenticate` and
  `Cache-Control: no-store`), `404` for unknown and other projects' resources alike, `405` with
  `Allow`, `409` for idempotency and state conflicts, `413` for oversized bodies or data, `415`
  for unsupported content types, `429` with `Retry-After` when the project's allowance (1,000
  requests per 60 s by default) is used up, `503` with `Retry-After` when the database pool or
  the signing key is unavailable.
- Delivery lists are keyset pages: `limit` 1 to 100 (default 20 for deliveries, 50 for attempts
  and cycles), no total, and an opaque `nextCursor` to send back as `cursor` with the same filters.
  A cursor of another project, filter set or resource is `400 Invalid cursor`. Endpoint lists are
  offset pages with a bounded page size.
- Every response carries `X-Request-Id`. A client value of 1 to 64 characters from
  `A-Z a-z 0-9 . _ : -` is echoed and logged as `requestId`; anything else is replaced by a
  random UUID.

### Events

- `eventType`: lowercase, `[a-z0-9]+([._-][a-z0-9]+)*`, at most 128 characters. `data`: a JSON
  object, at most 256 KiB (262,144 UTF-8 bytes) serialized; the request body is capped at 264 KiB
  (270,336 bytes) while it is read. Either limit returns `413`.
- Strings and object keys anywhere in `data` must not contain NUL (`\u0000`): `400`.
- `Idempotency-Key` (optional, 1 to 128 characters of `[A-Za-z0-9._:-]`) is scoped to the
  project and enforced by a database constraint. The same key and content returns the original
  event with `Idempotent-Replayed: true`; the same key with other content returns `409`. A key is
  honoured until the retention job deletes its event (at least 30 days; the job is off by
  default).
- The event and its outbox row are written in one transaction; `202` means both are committed.

#### Numbers in event data

- The delivered body (`eventId`, `eventType`, `createdAt`, `data`) is limited to 270,336 bytes.
  PostgreSQL renders numbers in plain notation (`1e300` becomes 301 digits), so ingestion builds
  the body exactly as fan-out will and refuses an event whose body would exceed the limit with
  `413`; nothing is stored. The numbers of one event may take at most 1 MiB in that rendering
  (`413` beyond), and a number with more than 1,000 plain-notation digits is `400`.
- Numbers keep every digit end to end: floats are parsed as `BigDecimal`
  (`spring.jackson.deserialization.use-big-decimal-for-floats`, R5.5), stored as `numeric` and
  delivered from that value. The idempotency fingerprint is
  `sha256(eventType + "\n" + canonicalData)` with keys sorted and each float as
  `BigDecimal.toString()`, so `1.10` and `1.1`, or `1e2` and `100`, are different content.

### Endpoints

Endpoints are HTTPS URLs on port 443 without credentials or fragment, at most 2,048 UTF-8 bytes in
canonical form, whose host resolves to public non-reserved addresses only (registration-time SSRF
policy, ADR-008; checked again at every delivery, ADR-026). A project may have 1,000 nondeleted
endpoints and an endpoint 100 active subscriptions (`409` beyond).

- Creating an endpoint and rotating its secret return the `whsec_` signing secret once, with
  `Cache-Control: no-store`, and need `SIGNING_ENCRYPTION_KEY` (`503` with `Retry-After: 5`
  otherwise, as for replay). Rotation replaces the secret at once and writes a `SECRET_ROTATED`
  audit row.
- A `PATCH` of `url` retargets the endpoint's pending, scheduled and in-flight deliveries; sent
  attempts keep their history (ADR-019).
- Disabling pauses queued deliveries without stopping their cycle deadline; one that reaches it
  while disabled dead-letters with `ENDPOINT_DISABLED_HORIZON_EXPIRED`. Enabling resumes them.
- `DELETE` soft-deletes the endpoint and cancels its queued deliveries (`ENDPOINT_DELETED`); an
  attempt in flight completes and is recorded. It answers `503` with `Retry-After` when it cannot
  get its locks within 5 s.

### Replay

`POST /v1/deliveries/{deliveryId}/replay` (ADR-020) starts a new cycle of a `DEAD_LETTERED`
delivery with the current retry policy and the endpoint's current URL; earlier cycles and attempts
are kept. It needs an `Idempotency-Key` scoped to the delivery and takes an optional body
`{"reason": "..."}` (at most 160 characters; default `manual-replay`). The same key and reason
again returns `200` with `"replayed": false`; the same key with another reason, a delivery that is
not dead-lettered, a disabled endpoint or an event older than 30 days returns `409`; an unknown or
deleted endpoint's delivery `404`. A project may send 10 replay requests per 60 s (`429` beyond).
Every replay writes an audit row.

### Creating API keys

Use the console first (step A.5 of [`docs/AUTH_PLAN.md`](docs/AUTH_PLAN.md)). An owner, admin or
developer of the project's organization calls `POST /v1/console/projects/{projectId}/api-keys` with
`{"name": "..."}` through the dashboard. The `201` response, sent with `Cache-Control: no-store`, is
the only place the whole key appears: `hr_live_<12 letters or digits>_<43 base64url characters>`.
HookRelay stores only its SHA-256, so a lost key cannot be shown again; revoke it and create a new
one. The key list shows the name, the prefix, who created and revoked the key, and when it was last
used, and never the key or its hash. A project holds at most 20 unrevoked keys by default
(`hookrelay.console.api-keys.max-active-per-project`; one more is `409 api-key-limit-reached`).
`DELETE /v1/console/projects/{projectId}/api-keys/{apiKeyId}` revokes a key; the next machine-API
request with it answers `401`, and revoking it again answers `204` without a second audit row.
Creations and revocations go into the organization's audit log with the key prefix, never the key.

SQL is for break-glass only, when no member can use the console: the
[API key compromise runbook](docs/runbooks/api-key-compromise.md) generates a key on the
maintainer's workstation and inserts only its hash. A key created or revoked with SQL has no
`created_by_user_id` or `revoked_by_user_id` and no audit row. A replay started through the
machine API records the API key as its actor; one started through the console (step A.6)
records the user.

## Receiving webhooks

[`docs/receiving-webhooks.md`](docs/receiving-webhooks.md) is the receiver contract, with
known-answer vectors and verification examples in Java, Node.js and Python. In short:

- Each delivery is an HTTPS `POST` with `webhook-id` (the delivery UUID, stable across retries and
  replays), `webhook-timestamp` (Unix seconds) and `webhook-signature` (`v1,` plus the base64
  HMAC-SHA256 of `webhook-id.webhook-timestamp.rawBody`, keyed with the base64-decoded part of the
  endpoint's `whsec_` secret).
- The scheme is Standard Webhooks compatible: new secrets are `whsec_` plus standard padded base64
  of 32 random bytes. Older URL-safe secrets still verify (contract section 4) and should be
  rotated.
- Verify the raw body with a constant-time comparison, reject timestamps more than 300 s from
  your clock, deduplicate by `webhook-id`, and answer `2xx` within the deadline (3 s connect, 3 s
  TLS handshake, 5 s per read, 10 s in total).

## Delivery lifecycle

A delivery is one event for one endpoint. Fan-out creates it `PENDING` in cycle 0; a worker claims
it (`IN_PROGRESS`), sends it, and records the attempt:

```text
PENDING -> IN_PROGRESS -> DELIVERED                       (terminal)
                       -> RETRY_SCHEDULED -> IN_PROGRESS  (next attempt on the schedule)
                       -> DEAD_LETTERED                   (terminal for the engine)
DEAD_LETTERED -> PENDING                                  (manual replay, new cycle)
queued or in flight -> CANCELLED                          (endpoint deleted; terminal)
```

Only a final `2xx` is `DELIVERED`. Retryable: connection errors and timeouts, `408`, `429` and
`5xx`, and every DNS failure. Permanent: `3xx` (never followed), other `4xx`, TLS certificate or
hostname failures, SSRF rejections. Section 3 of
[`docs/PHASE_3_DELIVERY_ENGINE.md`](docs/PHASE_3_DELIVERY_ENGINE.md) has the full table.

Retry policy v2 (ADR-018) uses an explicit schedule, not exponential backoff. A cycle makes 8
attempts; the delay before each retry is drawn within +/-50 % of its step, less a margin of at most
5 s at the top for a retry that starts a little late, a receiver's `Retry-After` is honoured up to
1 hour, and no retry is scheduled later than 60 s before the cycle deadline, 24 h after the cycle
started:

| Attempt | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 |
|---|---|---|---|---|---|---|---|---|
| Delay before it | at fan-out | 10 s | 1 min | 5 min | 30 min | 2 h | 5 h | 10 h |
| Nominal time after attempt 1 | 0 | 10 s | 1 min 10 s | 6 min 10 s | 36 min 10 s | 2 h 36 min | 7 h 36 min | 17 h 36 min |

The keys are `hookrelay.delivery.retry.schedule` (default `10s,1m,5m,30m,2h,5h,10h`),
`cycle-horizon` (`24h`), `max-retry-after` (`1h`), `deadline-margin` (`60s`) and
`policy-version` (`v2`); an invalid value or unknown key stops startup. A cycle keeps the horizon,
policy version and attempt budget it started with.

Why a delivery stopped is in `lastErrorCode` (section 5 of the engine document):

| Code | Status | Meaning |
|---|---|---|
| attempt code: `HTTP_4XX`, `HTTP_3XX`, `TLS_FAILURE`, `SSRF_REJECTED` | `DEAD_LETTERED` | Permanent failure of the last attempt |
| `RETRY_EXHAUSTED` | `DEAD_LETTERED` | All 8 attempts of the cycle failed retryably (or the last one's lease expired) |
| `RETRY_HORIZON_EXPIRED` | `DEAD_LETTERED` | No retry fits before the cycle deadline |
| `ENDPOINT_DISABLED_HORIZON_EXPIRED` | `DEAD_LETTERED` | The deadline passed while the endpoint was disabled |
| `ENDPOINT_DELETED` | `CANCELLED` (`DEAD_LETTERED` only as a late fallback) | The endpoint was deleted |
| `FANOUT_BODY_MISSING`, `SIGNING_UNAVAILABLE`, `PREFLIGHT_FAILED` | `DEAD_LETTERED` or `RETRY_SCHEDULED` | Preflight failed; no attempt was made |

Every attempt keeps its own outcome, HTTP status, error code (`HTTP_5XX`, `TIMEOUT`,
`LEASE_EXPIRED`, ...) and duration. No response body is stored (V10 forbids it). The RabbitMQ
dead-letter queue is a different thing: it holds fan-out notifications the consumer rejected,
each also recorded in `fanout_rejections` (ADR-006, ADR-013).

## Operations

Operator documentation:

| Topic | Where | State |
|---|---|---|
| Configuration reference and environment matrix | [`docs/configuration.md`](docs/configuration.md) | available; local variables in [`.env.example`](.env.example) |
| Metrics catalogue, health probes, logs, dashboards, alerts | [`docs/observability.md`](docs/observability.md) | available |
| Runbooks | [`docs/runbooks/README.md`](docs/runbooks/README.md) | 28 runbooks, complete (R8.6; R8.4, R8.4b, A.1, E5 and DD.5 wrote seven of them) |
| Deployment and rollback of migrations | [`docs/runbooks/deploy-rollback-rollforward.md`](docs/runbooks/deploy-rollback-rollforward.md), migration headers, ADR-027 | V13 to V16 rules and the general deployment, rollback and roll-forward procedure (R8.6) |
| Beta host deployment | [`deploy/README.md`](deploy/README.md) (R8.3); the Azure host: [`deploy/azure/README.md`](deploy/azure/README.md) (R8.3a) | available; the Azure setup (one Ubuntu 24.04 VM per environment, manual `az` steps and one cloud-init file, no infrastructure-as-code tool) is checked statically; the beta VM `hr-beta` was created on 2026-12-05 ([deployment log](docs/operations/deployment-log.md)) |
| Backups and restore | [`docs/operations/backup-restore.md`](docs/operations/backup-restore.md) (R8.5) | implemented (pgBackRest to Azure Blob, encrypted dumps, drill); the monthly host drill starts with step R9.2 |
| Capacity | [`docs/capacity/README.md`](docs/capacity/README.md) | available |
| Dashboard identity (Keycloak) | [`deploy/README.md`](deploy/README.md#keycloak-dashboard-identity-step-a1), [`keycloak-operations.md`](docs/runbooks/keycloak-operations.md), [`keycloak-outage.md`](docs/runbooks/keycloak-outage.md), ADR-028 | step A.1; verified locally; deployed to `hr-beta` with v0.2.1 on 2026-12-09; the VM is deallocated between operator sessions ([deployment log](docs/operations/deployment-log.md)) |
| Dashboard (container `frontend`) | [`deploy/README.md`](deploy/README.md#dashboard-step-f3), [`frontend/README.md`](frontend/README.md), ADR-038 | step F.3; Playwright suite in CI (for example run [48603469754](https://github.com/Lord-Lava/hookrelay/actions/runs/48603469754)); not yet on a beta host: the deployed release v0.2.1 predates the dashboard |

**Deployment.** The private beta runs on one hardened host with Docker Compose
([`deploy/README.md`](deploy/README.md), ADR-024): Caddy terminates TLS for the API host and, since
step A.1, for the sign-in host of Keycloak and, since step F.3, for the dashboard (`api.`, `auth.`
and `app.` of one domain; the dashboard is the container `frontend`, reachable only through Caddy). Keycloak runs in the same Compose project with its own database and
role in the existing PostgreSQL cluster, has no published port and no Internet egress (SMTP to
Resend's relay is prepared for the beta and staging and off until enabled), and the machine API runs whether it is up or not. The provisioning order, the secrets
and the verification commands are in the deployment README; the operator procedures are the two
Keycloak runbooks. The beta host `hr-beta` was upgraded to release v0.2.1 on 2026-12-09 (backend,
PostgreSQL, RabbitMQ, Keycloak and Caddy; [deployment log](docs/operations/deployment-log.md)); that
release predates the dashboard, so the `app.` site is not deployed yet. The VM is deallocated between
operator sessions (daily auto-shutdown at 19:00 UTC; an unlock after every start).

### Operator switches

`docker-compose.yml` forwards `FANOUT_ENABLED`, `FANOUT_ROLLOUT_REVIEWED`,
`FANOUT_ACCEPT_EVENTS_FROM`, `DELIVERY_DISPATCHER_ENABLED` and `RETENTION_ENABLED` from `.env`
(or the shell) to the backend. An empty or unset value means the default: fan-out and the
dispatcher off, retention on for the local stack. `FANOUT_ENABLED=true` fails startup unless
`FANOUT_ROLLOUT_REVIEWED=true` and `FANOUT_ACCEPT_EVENTS_FROM` is a UTC instant. A changed value
takes effect only when the container is recreated, `docker compose up -d --no-deps backend`;
`docker compose restart backend` keeps the old environment
([runbook conventions](docs/runbooks/README.md#conventions)). The dispatcher needs
`SIGNING_ENCRYPTION_KEY` and timing settings in which an attempt ends before its lease, otherwise
startup fails (ADR-017).

### Management port, health and metrics

The public listener (8080) serves no Actuator path: without a key every path answers `401`, with
one any `/actuator/...` path answers `404`. Health (`/actuator/health`,
`/actuator/health/liveness`, `/actuator/health/readiness`), `/actuator/prometheus` and
`/actuator/info` are served without credentials on the private management listener
(`MANAGEMENT_SERVER_PORT`, default 9090; `MANAGEMENT_SERVER_ADDRESS`, default `127.0.0.1`, set to
`0.0.0.0` by the container image). Compose does not publish that port: reach it from a container
on the Compose network as `backend:9090`, or on `127.0.0.1:9090` when the backend runs on the host
(ADR-011, ADR-022).

| Probe | URL (management port only) | Components | 503 when |
|---|---|---|---|
| Readiness | `/actuator/health/readiness` | `readinessState`, `db` | shutting down or PostgreSQL unreachable |
| Liveness | `/actuator/health/liveness` | `livenessState`, `ping` | the application reported itself broken |
| Aggregate | `/actuator/health` | `db`, `diskSpace`, `livenessState`, `ping`, `readinessState`, `ssl` | any of them is down |

RabbitMQ is in none of them (audit M-02): during a broker outage the API keeps accepting events
into the outbox, and `hookrelay_broker_connected` and the outbox backlog gauges report the outage.
Give every probe consumer a timeout and treat a timeout as a failure.

Network boundary of port 9090: without any credential it serves detailed health (database, disk
space with its free and total bytes, SSL), every metric of the instance (no tenant identifiers,
payloads or secrets, by the tag policy of ADR-022) and the build version. Every container or host
that can reach the port can read all of it, so it must stay on a private network: never publish
it (`ports:`, a load-balancer listener, a port forward), and restrict it with a firewall or
security group to the probe and scrape sources. On the beta host only Caddy's readiness probe
reaches it, over the internal edge network ([`deploy/README.md`](deploy/README.md)). It serves no tenant API: every `/v1/...` path answers `404` there.

Upgrading to Phase 6 (remediation step R6.1) or later moves the probes off the API port: 8080
answers `401` for every `/actuator/...` path, so a probe left on 8080 fails once the instance runs
the new build. Move each instance's probes to port 9090 in the same change that deploys its new
image (liveness `/actuator/health/liveness`, readiness `/actuator/health/readiness`; the
Prometheus scrape is `/actuator/prometheus` on the same port). Rolling back to a build before
Phase 6 needs the reverse: such a build has no management listener and serves the probes on 8080,
so move them back with the rollback and expect the scrape to fail (`HookRelayTargetDown`) until
the instance runs a Phase 6 build again. `docker-compose.yml` defines no backend probe, and its
scraper (`deploy/observability/prometheus/prometheus.yml`) targets `backend:9090` (ADR-022,
"Upgrade and rollback of probes").

The opt-in observability profile adds Prometheus (scraping `backend:9090`), Alertmanager (receivers
`page` and `ticket`, routed by severity) and Grafana with three dashboards, on loopback ports; alert rules are in
[`deploy/alerts/hookrelay.rules.yml`](deploy/alerts/hookrelay.rules.yml), each linking a runbook:

```bash
docker compose --profile observability up -d --build
```

Stop it with `docker compose --profile observability down`; a plain `docker compose down` leaves
the three profile containers running.

### Logs

Outside the `local` profile the console prints one Elastic Common Schema JSON object per line
(`LOGGING_STRUCTURED_FORMAT_CONSOLE`, default `ecs`; `HOOKRELAY_ENVIRONMENT` names the deployment
in `service.environment`), with `requestId`, `projectId`, `eventId`, `deliveryId`, `attempt` and
the other correlation identifiers in the MDC. The `local` profile prints human-readable lines.
Payloads, response bodies, API keys and secrets are never logged
([`docs/observability.md`](docs/observability.md), "Logs").

### Connection budget

Database connections and request threads follow a budget (Hikari pool `DB_POOL_MAX_SIZE`,
default 24; `DB_CONNECTION_TIMEOUT_MS`, default 2000; Tomcat threads `HTTP_MAX_THREADS`, default
48). Startup fails when the pool cannot cover the background components plus a floor for HTTP
requests, and a request that gets no connection in time is answered `503` with `Retry-After`
([`docs/PHASE_3_DELIVERY_ENGINE.md`](docs/PHASE_3_DELIVERY_ENGINE.md) section 8).

### Signing keys

Endpoint signing secrets are encrypted at rest with AES-256-GCM, bound to their project and
endpoint as additional authenticated data (format 2, ADR-010). There is no default key.

| Variable | Default | Purpose |
|---|---|---|
| `SIGNING_ENCRYPTION_KEY` | none | Base64-encoded 32-byte master key (`hookrelay.signing.encryption-key`). Secret. |
| `SIGNING_KEY_VERSION` | `v1` | Label of the current key, 1 to 32 characters of `[A-Za-z0-9_-]`. |
| `SIGNING_REENCRYPT_ON_STARTUP` | `false` | Run the one-shot re-encryption job after startup (format-1 rows and rows under a retired key version, batches of 100). Enable on one instance after a key rotation, read the logged report, set back to `false`. |
| `SIGNING_VERIFY_ON_STARTUP` | `false` | Run the read-only decryption check of every signed endpoint after startup and log the failures. |

Keep retired keys under `hookrelay.signing.decryption-keys.<version>` until no row uses them:
`SELECT count(*) FROM endpoints WHERE deleted_at IS NULL AND signing_secret_nonce IS NOT NULL AND (signing_secret_format <> 2 OR signing_secret_key_version IS DISTINCT FROM '<current version>')`
must return 0. On the beta host a retired key is a file of the mounted directory
`/run/secrets/hookrelay.signing.decryption-keys/` (rendered by `deploy/bin/render-secrets.sh`);
locally it can be YAML, `SPRING_APPLICATION_JSON` (for example
`{"hookrelay":{"signing":{"decryption-keys":{"v1":"<base64 key>"}}}}`) or the variable
`HOOKRELAY_SIGNING_DECRYPTIONKEYS_V1` (variables carry only versions of lower-case letters and
digits; [`docs/secrets.md`](docs/secrets.md#what-the-binding-tests-prove) has the binding and
precedence rules). Once format-2 rows exist, roll forward rather than back to a build older than
remediation step R2.3. The procedure is
[`docs/runbooks/signing-master-key-rotation.md`](docs/runbooks/signing-master-key-rotation.md)
(mechanism: ADR-010).

### Outbox and broker

The request transaction writes `events` and `outbox_messages`. The publisher (ADR-021) claims up
to 25 due rows with `FOR UPDATE SKIP LOCKED`, sends them outside any transaction with a correlated
publisher confirm each, waits for the confirms against one 5 s deadline, marks the confirmed rows
`PUBLISHED` under an owner fence, and releases the rest with a bounded reason
(`negative_confirm`, `unroutable_return`, `confirm_timeout`, `send_failed`): with backoff, or due
again at once when the row never reached the broker. It polls every 1 s
and keeps going while polls come back full (up to 20 batches per poll and 4 immediate polls). A
crash after the broker accepted a message but before the row was marked produces a duplicate,
which fan-out absorbs. The `hookrelay.outbox.*` keys, their bounds and the envelope versions are
in ADR-021; an invalid value or unknown key stops startup.

The RabbitMQ queue and DLQ are bounded by policies in
[`config/rabbitmq/definitions.json`](config/rabbitmq/definitions.json) (ADR-021 addendum):
`hookrelay-events` holds at most 100,000 messages with `overflow=reject-publish`, so the outbox
keeps further rows `PENDING` until there is room; `hookrelay-dlq` holds at most 10,000 messages,
drops the oldest first and expires them after 7 days. Compose imports the file through the
one-shot `rabbitmq-definitions` service; on another broker apply the same policies with
`rabbitmqctl set_policy`. An instance with the outbox on and fan-out off logs a WARN at startup:
unless another instance consumes the queue, it fills up to its bound.

Migrations V17, V19, V20, V23, V24 and V25 start with `SET LOCAL lock_timeout = '5s'`: behind a
long-running writer they fail with SQLSTATE `55P03`, roll back and stop startup; retry once that
transaction has ended. Populated-table procedures are in each migration header (ADR-027).

### Fan-out operations

The fan-out consumer (ADR-013) turns each notification into deliveries in one PostgreSQL
transaction and acknowledges the message only after the commit. Infrastructure failures pause the
consumer for 1 to 60 s; lock or statement timeouts and deadlocks requeue only that message, up to
`hookrelay.fanout.contention-max-redeliveries` (10) times before it is rejected as
`CONTENTION_EXHAUSTED`; anything else is rejected as `INVARIANT_FAILURE`. Every rejected
notification (also `MALFORMED`, `TOO_LARGE`, `UNKNOWN_IDENTITY`, `METADATA_MISMATCH`,
`HISTORICAL_EVENT`, `UNSUPPORTED_SCHEMA_VERSION`) goes to the broker DLQ and leaves a durable
`fanout_rejections` row written before the reject. The table is operator data; filter every query
by project when one is known:

```sql
SELECT rejected_at, reason, project_id, event_id, outbox_id, message_id, detail, redelivered
FROM fanout_rejections WHERE rejected_at > now() - interval '1 day' ORDER BY rejected_at DESC LIMIT 100;
```

Events whose outbox row was published more than 60 s ago but that have no fan-out
(`FanoutStore.findPublishedWithoutSnapshot`; no operator API yet):

```sql
SELECT e.id FROM events e WHERE e.project_id = '<project id>'
  AND EXISTS (SELECT 1 FROM outbox_messages o WHERE o.project_id = e.project_id
    AND o.aggregate_id = e.id AND o.message_type = 'EVENT_INGESTED' AND o.status = 'PUBLISHED'
    AND o.published_at < clock_timestamp() - interval '60 seconds')
  AND NOT EXISTS (SELECT 1 FROM event_fanouts f WHERE f.project_id = e.project_id AND f.event_id = e.id)
ORDER BY e.created_at, e.id LIMIT 100;
```

Such an event can be fanned out again by returning its outbox row to the publisher
(`UPDATE outbox_messages SET status = 'PENDING', available_at = now(), published_at = NULL WHERE project_id = '<project id>' AND aggregate_id = '<event id>' AND status = 'PUBLISHED'`);
fan-out is idempotent. There is no automatic re-fan-out; the procedure after a broker outage is in
[`docs/runbooks/broker-outage.md`](docs/runbooks/broker-outage.md#actions) (R8.6).

### Retention

The retention job (ADR-021 addendum) deletes data past its age in bounded batches and is
**disabled by default** (`RETENTION_ENABLED`; the local Compose stack enables it). The ages were
approved by the maintainer on 2026-12-02; deletion is irreversible, so take a backup before the
job runs anywhere with customer data (backups: [`docs/operations/backup-restore.md`](docs/operations/backup-restore.md)).

| Rule | Deletes | Default age | Never deletes |
|---|---|---|---|
| Published outbox | `PUBLISHED` outbox rows | 24 h after publication | unpublished rows; a row whose event has no fan-out yet |
| Events | the event with its deliveries, cycles, attempts, replay-audit rows, fan-out body and outbox row | 30 days after acceptance | an event with queued or in-flight deliveries, an unpublished outbox row, a published row without fan-out, or a replay-audit row younger than the audit age |
| Subscriptions, endpoints | soft-deleted rows (endpoints with their ciphertext, subscriptions and control row) | 30 days after deletion | active rows; an endpoint a delivery or audit row still references |
| Audits | `endpoint_audit_events`, `delivery_replay_audit_events` | 90 days | younger rows |
| Fan-out rejections | `fanout_rejections` | 30 days | younger rows |

Keys, bounds and the blocked-row counter `hookrelay.retention.blocked{reason}` are in the ADR-021
addendum; an invalid value or unknown key under `hookrelay.retention` stops startup.

## Build and verification

Every Gradle command runs through the committed Wrapper from `backend/` (Gradle 9.9.4, checksum
pinned in `gradle-wrapper.properties`); never use a `gradle` from your `PATH`. If the launcher
files are missing, `./backend/generate-wrapper.sh` (or `generate-wrapper.ps1`) generates them with
the pinned `gradle:9.9.4-jdk25` image and verifies the Wrapper JAR checksum. Build on JDK 25;
`./gradlew check` needs Docker (Testcontainers). Workstation notes, including TLS-intercepting
proxies, are in [`docs/development/local-environment.md`](docs/development/local-environment.md);
the test harness is described in [`docs/testing.md`](docs/testing.md) and ADR-014.

```bash
cd backend
./gradlew --version
./gradlew spotlessApply
./gradlew clean check
./gradlew bootJar
```

`check` runs Spotless, `verifyImportHygiene` (no Jackson 2 or retired `javax.*` imports, no inline
fully-qualified project class names), the `test` task (everything except end-to-end and benchmark
tests; at least 250 tests) and the `e2eTest` task (`@Tag("e2e")`, the dispatcher-enabled
end-to-end tests against real PostgreSQL, RabbitMQ and a loopback TLS receiver; at least 22 tests).
A skipped test fails the build. The capacity benchmarks run only with `./gradlew bench`
([`docs/capacity/README.md`](docs/capacity/README.md)).

Repository checks, from the repository root (CI runs them before Gradle):

```bash
python3 scripts/check-docs-placeholders.py
python3 scripts/check-stack-versions.py
python3 scripts/check-config-hygiene.py
python3 scripts/check-image-pins.py
python3 -m unittest discover -s scripts -p 'test_*.py'
node postman/check-collections.mjs
```

The docs lint rejects template tokens, to-do markers, workstation paths and broken relative links
([`docs/VERIFICATION_POLICY.md`](docs/VERIFICATION_POLICY.md)); the stack check compares
[`docs/stack-versions.md`](docs/stack-versions.md) and `AGENTS.md` with the build's pins; the
configuration check refuses test-only flags, the `local` profile and unsafe Actuator, error and
Tomcat values in the packaged and deployment configuration
([`docs/configuration.md`](docs/configuration.md#configuration-hygiene-check)); the image-pin check
(`python3 scripts/check-image-pins.py`) requires a tag and digest on every Dockerfile `FROM`,
every `image:` under `deploy/` and the Trivy image.

Compose verification of the packaged image, as in CI (from the repository root; the backend image
builds the application from source inside Docker):

```bash
docker build --build-arg VCS_REF="$(git rev-parse HEAD)" -t hookrelay-review:local backend
docker build -t hookrelay-newman:ci postman/newman
python3 scripts/verify-compose.py --image hookrelay-review:local --expect-revision "$(git rev-parse HEAD)"
python3 scripts/verify-compose.py --image hookrelay-review:local --fanout
python3 scripts/verify-compose.py --image hookrelay-review:local --e2e --newman-image hookrelay-newman:ci
```

Each run starts a uniquely named disposable Compose project and removes it afterwards. Every run
first checks the image contract (user `10001:app`, the `org.opencontainers.image.revision` label,
equal to `--expect-revision` when given, and a `HEALTHCHECK` that probes liveness on the private
port 9090 only) and that the backend container reports `healthy` while it runs with a read-only
root filesystem and no capabilities ([`docs/release-process.md`](docs/release-process.md#image-contract)).
Without flags it then checks readiness, authentication, signing-secret creation, tenant isolation, ingestion,
the private management port and its Prometheus scrape, the broker queue policies and the local log
format; `--fanout` adds reviewed fan-out and stops at a committed `PENDING` delivery; `--e2e` also enables the dispatcher and adds an HTTPS receiver container
(`scripts/smoke-receiver.py`), checks `200` delivered, `410` dead-lettered and replayed, `503`
then `200` delivered on attempt 2 and a certificate-name mismatch dead-lettered with `TLS_FAILURE`,
verifies every signature, and with `--newman-image` proves the Postman run guard and runs all three Postman collections in Newman
([`postman/README.md`](postman/README.md)).

Supply-chain checks (from `backend/`; `./gradlew securityAudit` runs both):

```bash
./gradlew cyclonedxBom
./gradlew dependencyCheckAnalyze
```

`cyclonedxBom` writes the CycloneDX SBOM of the resolved dependencies. `dependencyCheckAnalyze`
runs OWASP Dependency-Check over the application, test and build-plugin dependencies and fails at
CVSS 7.0 or higher and on any scanner error, including advisory data it could not update
(`failOnError`). `dependencyCheckAnalyze` (and `securityAudit`) needs `NVD_API_KEY`: without it
the plugin rejects the empty key and the task fails (audit L-12), so the SCA scan is "not
verified", never a clean result
([Dependency-Check needs `NVD_API_KEY`](docs/development/local-environment.md#dependency-check-needs-nvd_api_key)). CI runs it in the `dependencies` job: pushes, releases and scheduled
runs update the database live with the key from the repository secrets, and pull requests scan against main's
verified cached database, at most 24 hours old ([docs/testing.md](docs/testing.md#nvd-and-trivy-database-caches)); and the `build` job scans the application image, the Newman
test-tool image and the repository with Trivy (`scripts/scan-containers.sh hookrelay-newman:ci=postman/newman/trivyignore.yaml`; only the Newman scan loads that reviewed ignore file of approved, expiring exceptions). Inspect
dependency resolution with `./gradlew dependencies --configuration runtimeClasspath` and
`./gradlew dependencyInsight --dependency <name> --configuration runtimeClasspath`; lock files and
`gradle/verification-metadata.xml` change only in a reviewed dependency change (AGENTS.md section 4).

A verification record (a PR description or a document under `docs/`) follows
[`docs/VERIFICATION_POLICY.md`](docs/VERIFICATION_POLICY.md): commit, environment, exact
commands with exit status, JUnit counts and an explicit NOT VERIFIED list. The Phase 3 records in
`docs/` are historical and annotated with the audit's corrections.

## Security posture and accepted beta risks

What is in place, each with its ADR and tests: tenant identity only from the API key, with an
explicit project predicate in every tenant query (ADR-005); API keys stored as SHA-256 hashes;
default-deny admission on the decoded and normalized path (ADR-016); SSRF checks at registration
and again at connection time with pinned connections and original-hostname TLS verification
(ADR-008, ADR-026); signing secrets encrypted with AES-256-GCM bound to their endpoint (ADR-010);
signed deliveries (ADR-015); a private management port (ADR-022); bounded bodies, headers, pages
and replay rates.

Risks accepted for the beta, with the decision that accepts them:

- **Edge rate limiting.** The application limits authenticated requests per project; per-IP
  limiting of unauthenticated traffic is a deployment control (WAF or CDN in front of the host;
  ADR-011, ADR-016, ruling X-19). The deployment supports it (`deploy/README.md`, "Edge rate
  limiting"); the provider is an open maintainer decision, and the beta takes no customer traffic
  before it is made.
- **No public developer documentation yet.** Public documentation is a prerequisite for onboarding
  any external customer (decision D-DD17); no external customer is onboarded before the launch step
  DD.6 of [`docs/DEVELOPER_DOCS_PLAN.md`](docs/DEVELOPER_DOCS_PLAN.md) has passed.
- **KMS deferral.** The signing master key is a file rendered from the SOPS store, not held in a
  KMS (ADR-025, decision D-13): whoever controls the beta host can decrypt every endpoint secret.
  After a master-key compromise, rotating the master key does not end the exposure: every endpoint
  signing secret whose ciphertext was readable must be rotated too. The accepted risk, its
  compensating controls and the revisit triggers are in ADR-025; the rotation and compromise
  procedures in [`docs/runbooks/`](docs/runbooks/README.md).
- **Management port without authentication.** Port 9090 relies on the network boundary (ADR-022):
  in the beta topology it is never published and only Caddy's readiness probe reaches it (ADR-024).
- **Per-instance project limits.** Per-project dispatch limits are approximate per instance (audit
  M-30, ADR-017); per-endpoint concurrency is exact fleet-wide.
- **Spring Security does not authenticate the machine API.** Machine-API admission is servlet filters
  (D-07, ADR-016); Spring Security's default chain for it holds no filter, so only its HTTP firewall
  applies (D-A16); its resource-server chain authenticates only the console API `/v1/console/**` that
  the dashboard calls (ADR-029).

Never expose the `local` profile, its seeded API key, or the PostgreSQL, RabbitMQ and management
ports to a public network. Report vulnerabilities as described in
[`CONTRIBUTING.md`](CONTRIBUTING.md#security).

## Project layout

```text
hookrelay/
├── backend/
│   ├── Dockerfile                    # digest-pinned bases, non-root runtime, OCI labels, HEALTHCHECK on 9090
│   ├── build.gradle.kts              # build, test tasks and gates, verifyImportHygiene
│   ├── gradle/                       # Wrapper, libs.versions.toml, verification-metadata.xml
│   ├── generate-wrapper.sh / .ps1
│   └── src/
│       ├── main/java/com/hookrelay/
│       │   ├── auth/                 # API-key authentication, admission path, tenant context and actor, rate limit
│       │   │   ├── apikey/           # console API-key management: generator, store, service, controller
│       │   │   ├── console/          # console bearer-token validation, user interceptor, GET and DELETE /v1/console/me
│       │   │   ├── keycloak/         # Keycloak Admin REST API client (account deletion, live claim lookup)
│       │   │   └── user/             # users provisioned from Keycloak tokens, account deletion and its retry job
│       │   ├── console/              # console properties, roles, permissions, context and ports shared by the console features
│       │   ├── common/               # problem responses, request IDs, body limits, metrics and logging support
│       │   ├── config/               # framework wiring: RabbitMQ, outbox, fan-out, retention, filters, connection budget
│       │   ├── delivery/
│       │   │   ├── api/              # read API and replay controllers, their console mirrors, and DTOs
│       │   │   ├── application/      # dispatcher, worker, retry policy, replay, fan-out service
│       │   │   ├── domain/           # delivery states, attempts, cycles, error codes
│       │   │   ├── messaging/        # RabbitMQ fan-out consumer and envelope parser
│       │   │   ├── repository/       # DeliveryStore, FanoutStore, read queries
│       │   │   ├── signing/          # HMAC-SHA256 webhook signer
│       │   │   └── transport/        # SSRF-safe HTTPS transport
│       │   ├── endpoint/             # endpoints, subscriptions, signing-secret lifecycle, console mirrors
│       │   ├── event/                # event API and ingestion, console mirror of the event read
│       │   ├── outbox/               # outbox store and batch publisher
│       │   ├── retention/            # retention job
│       │   ├── security/             # signing-secret encryption
│       │   │   └── ssrf/             # URL and address policy, DNS resolution
│       │   ├── organization/         # organizations, memberships, roles, invitations, organization audit log
│       │   ├── project/              # console projects: service, store, controller
│       │   └── billing/, dlq/        # placeholders (package-info only)
│       ├── main/resources/           # application.yml, application-local.yml, application-prod.yml, db/migration (V1 to V35)
│       └── test/                     # unit, store, Spring, HTTP, e2e and bench tests; testsupport harness
├── config/rabbitmq/                  # broker definitions (queue policies) and management config
├── deploy/
│   ├── alerts/                       # Prometheus alert rules and promtool tests
│   └── observability/                # Prometheus, Alertmanager and Grafana provisioning
├── docs/                             # architecture.md (ADRs), openapi.yaml, receiver contract, runbooks, audit, plan
├── postman/                          # API and smoke collections, environments, Newman image
├── scripts/                          # docs, stack and image-pin checks, Compose smoke, smoke receiver, scans, benchmarks
├── frontend/                         # the dashboard: Next.js backend-for-frontend, image, Playwright suite (FRONTEND_PLAN F.1 to F.7 and F.9)
├── infrastructure/README.md
├── .github/workflows/                # verify.yml (build, dependencies, static analysis), release.yml (tagged releases), nightly.yml (bench, restore drill and scheduled checks), nvd-refresh.yml (NVD cache), beta-host-check.yml (beta paging)
├── docker-compose.yml                # local stack; observability profile
└── .env.example                      # local-only placeholders
```

`docs/architecture.md` is the single ADR file (ADR-001 to ADR-032 and ADR-037 to ADR-043, each
with its status; ADR-033 to ADR-036 are reserved for the billing steps; ruling X-15). The engineering
rules are in [`AGENTS.md`](AGENTS.md); contribution and remediation conventions in
[`CONTRIBUTING.md`](CONTRIBUTING.md).

## Licence

HookRelay is proprietary software: copyright (c) 2026 Snehil Sinha, all rights reserved. Being able
to see this repository grants no right to use, run, copy, modify or redistribute it; commercial
licences are available only by written agreement. See [LICENSE](LICENSE). Third-party components
keep their own licences; each release's SBOM lists them.
