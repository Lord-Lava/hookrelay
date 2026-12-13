# Phase A (dashboard identity): verification evidence and gate record

Step A.9 of [`docs/AUTH_PLAN.md`](../AUTH_PLAN.md) proves the Phase A chain end to end with a real
Keycloak, adds the identity alerts, and hands the identity scenarios to Phase 9. This record follows
[`docs/VERIFICATION_POLICY.md`](../VERIFICATION_POLICY.md): every claim names the command or test that
proved it, against the commit below, and everything that did not run is listed under
[NOT VERIFIED](#10-not-verified). It is the document the independent reviewer of criterion M.9
reads; it is never rewritten after merge (corrections are dated addenda).

## 1. Record

| Field | Value |
|---|---|
| Step | A.9 of [`AUTH_PLAN.md`](../AUTH_PLAN.md) (Phase A gate), branch `feature/phase-a-console-identity` |
| Commit verified | `86b20fb4436b0c5cf29d33392b13a7921462493c` (`86b20fb`): steps A.1 to A.9 on `main` `934fdf0` (the merge of PR #46). This record's final form comes in the next commit, which changes only this file (no Gradle test task reads `docs/verification/`). The same commands had passed on `6a65298`, the last commit that changed code or tests; `06aa1da` added A.9's documentation and `86b20fb` corrected the alert-denominator wording in `docs/observability.md`, the auth-failure runbook and the plan, two of which Gradle tests read, so everything below was run again on `86b20fb` |
| Date | 2026-12-06 (UTC) |
| Environment | macOS 27.2.1 (Darwin 27.2.0, arm64); OpenJDK 25.0.2 (Homebrew build 25.0.2; CI uses the baseline's Temurin 25.0.5+8); Gradle 9.9.3 (the committed Wrapper); Docker Engine 29.9.3 (linux/arm64, Docker Desktop); Python 3.14.7 |
| Images | Keycloak `quay.io/keycloak/keycloak:26.8.2@sha256:7e66a96e4739239070aeaf72e4c5decf0f7f682cfc725b9f7ea2b336eaba38b3`, built by `deploy/keycloak/Dockerfile` into the test image `hookrelay-keycloak-test:d2aa1a98f8034160`; `postgres:18.7-alpine` and `rabbitmq:4.4.1-management` of `SharedContainers`; `prom/prometheus:v3.16.0@sha256:e04987641b57704f408e31f6373ba4138ecf27cb4a165d24aabb6c38fddd0f06` for `promtool` |
| CI run | None. The branch is not pushed (pushing needs the maintainer's authorization), so no GitHub Actions run covers this commit; criterion M.1 needs one |

## 2. Commands and results

Gradle commands ran from `backend/` with the committed Wrapper, `--no-build-cache` and a Gradle
daemon (section L of the plan writes them with `--no-daemon`); the other commands ran from the
repository root.

| Command | Exit | Result |
|---|---|---|
| `./gradlew e2eTest --tests 'com.hookrelay.identity.*'` | 0 | 20 tests (`ConsoleKeycloakE2ETest` 13, `KeycloakRealmImportE2ETest` 7), 0 failures, 0 errors, 0 skipped; `BUILD SUCCESSFUL in 38s` |
| `./gradlew clean check bootJar` | 0 | `test`: 204 JUnit XML files, 3,960 tests, 0 failures, 0 errors, 0 skipped; `e2eTest`: 13 files, 43 tests, 0 failures, 0 errors, 0 skipped (the new floor is 43) (sums of `build/test-results/<task>/TEST-*.xml`); formatting and import hygiene passed; `BUILD SUCCESSFUL in 12m 37s` |
| `docker run --rm --entrypoint promtool -v "$PWD/deploy/alerts:/alerts:ro" <pinned Prometheus> check rules /alerts/hookrelay.rules.yml` | 0 | `SUCCESS: 31 rules found` |
| `docker run --rm --entrypoint promtool -v "$PWD/deploy/alerts:/alerts:ro" <pinned Prometheus> test rules /alerts/tests/hookrelay.rules.test.yml` | 0 | `SUCCESS` (every scenario, the seven new ones included) |
| `python3 -m unittest discover -s scripts -p 'test_*.py'` | 0 | 454 tests, `OK` |
| `python3 scripts/verify-observability.py --image hookrelay-review:local` | 0 | 31 alerting rules loaded and evaluated, each with a severity and an existing runbook (28 in step A.1's run); 30 of the 32 metric names the rules read are emitted, the three console meters included (the other two are registered on a delivery's first attempt); 96 runbook PromQL lines evaluated (89 in A.1's run); `Observability profile smoke passed.` |
| `python3 scripts/verify-compose-prod.py --live --image hookrelay-review:local --postgres-image hookrelay-postgres:local --keycloak-image hookrelay-keycloak:local` | 0 | 22 of 22 static rules and 22 of 22 live assertions passed, among them `live-auth-hides-admin`, `live-auth-log-redaction`, `live-edge-hides-console`, `live-api-without-keycloak` (with Keycloak stopped the machine API answered 401 and 202, the sign-in host 502) and `live-no-secrets-in-logs`; `hookrelay-keycloak:local` and `hookrelay-postgres:local` were built from `deploy/keycloak` and `deploy/postgres` for this run |
| `minlag/mermaid-cli:12.0.1@sha256:18938e53497376d524e04b1fc0bf7b6d61a491ce9ff7032bb2855d57155acb10` (`mmdc`) on every Mermaid block of `docs/diagrams/*.md`, rendered to SVG outside the repository | 0 | 60 of 60 blocks rendered without an error |
| `python3 scripts/check-docs-placeholders.py`, `check-runbooks.py`, `check-stack-versions.py`, `check-dependency-records.py`, `check-config-hygiene.py`, `check-image-pins.py`, `check-keycloak-realm.py`, `check-azure-host.py`, `check-test-shards.py`; `node postman/check-collections.mjs` | 0 | every check passed |

`<pinned Prometheus>` is `python3 scripts/verify-observability.py --print-image prometheus`, the image
CI uses. Local substitute: `hookrelay-review:local` is the runtime stage of `backend/Dockerfile`
with the boot jar built on the host by the `clean check bootJar` run above (labelled with the
commit), because `docker build backend` cannot download Gradle dependencies through this
workstation's TLS-intercepting proxy; CI builds the real Dockerfile.

## 3. End-to-end tests against a real Keycloak (criterion M.1)

`identity.ConsoleKeycloakE2ETest` (`@Tag(Tags.E2E)`, part of `e2eTest` and therefore of `check`)
starts `KeycloakTestContainer` (the pinned image above with `config/keycloak/hookrelay-realm.local.json`)
and the backend on a random port with the console enabled. Its `@BeforeAll` does what
`deploy/keycloak/bin/configure-realm.sh` does on the beta host: random per-run secrets for
`hookrelay-dashboard` and `hookrelay-backend-admin`, and exactly `manage-users` and `view-users`
for the service account. Users are created through the Admin REST API with a random password per
run. The test plays the dashboard's BFF: a `KeycloakBrowser` (a cookie manager for Keycloak's
`Secure` cookies on `http://localhost`) opens the authorization URL on the browser-side host
`http://localhost:18180`, posts the credentials to the login form's `action` and captures the redirect
to `http://localhost:3001/auth/callback` without following it; the code is exchanged with
`client_secret_basic` and the PKCE verifier on the backchannel host `http://127.0.0.1:18180`. The
backend's issuer is `http://localhost:18180/realms/hookrelay`; its JWKS URI and Keycloak admin base
URL use the backchannel host; every other console setting is the `application.yml` default (JWKS
cache 5 minutes, at most two fetches per 30 seconds, outage tolerance 1 hour).

| Test | What it proves | Result on `86b20fb` |
|---|---|---|
| `givenRealKeycloakLogin_whenGetMe_then200AndUserProvisioned` | a real access token is accepted: `GET /v1/console/me` 200 with `Cache-Control: no-store`, the `users` row keyed by `sub` with the token's verified email and name; the browser's Keycloak cookies alone get 401 (the console reads no cookie) | passed |
| `givenCodeExchangedWithoutVerifier_whenExchanged_thenRejected` | PKCE is enforced: the BFF's authenticated exchange without `code_verifier` gets 400 `invalid_grant` "PKCE code verifier not specified", no token | passed |
| `givenCodeExchangedWithWrongVerifier_whenExchanged_thenRejected` | a wrong verifier gets 400 `invalid_grant`, and the code is spent: the right verifier cannot redeem it afterwards | passed |
| `givenRefreshTokenUsedTwice_whenRefreshed_thenSecondUseRejected` | refresh-token rotation (`revokeRefreshToken`, reuse 0): the first use returns a new refresh token and an access token the backend accepts; the second use of the old one gets 400 `invalid_grant` | passed |
| `givenTokenExchangedAtInternalUrl_whenInspected_thenIssuerIsPublicUrl` | `KC_HOSTNAME_BACKCHANNEL_DYNAMIC`: a code exchanged on the backchannel host yields access and ID tokens whose `iss` is the browser-side URL; `aud` contains `hookrelay-api` (audience mapper), `azp` is `hookrelay-dashboard`, `alg` RS256; the backend accepts the token | passed |
| `givenRealAccessToken_whenInspected_thenSubEqualsAdminApiUserIdAndTypIsBearer` | `sub` is the user's ID in the Admin REST API, `typ` is `Bearer`; the backend's own `KeycloakAdminClient` reads that user (A.7 had tested it only against a stub); the ID token (`typ` `ID`) and refresh token (`typ` `Refresh`) get 401, the ID token by its audience and the refresh token by its signature (`ConsoleJwtValidatorsTest` isolates the `typ` check) | passed |
| `givenEmailChangedAfterTokenIssued_whenLiveClaimsLookedUp_thenBothLookupsReturnNewAddress` | after the address changes in Keycloak, both lookups that settle a same-second claim conflict answer from the current state: userinfo on the backchannel host with the token of the public issuer (the local stack, which has no admin client) and the Admin REST API (production, CFG-16) | passed |
| `givenRpInitiatedLogout_whenPostLogoutRedirectIsSignedOut_thenKeycloakRedirectsWithoutError` | the end-session endpoint answers 400 without a redirect for another post-logout URI, then for `id_token_hint` with exactly `http://localhost:3001/signed-out` a 302 to it with the `state` and no error; the session's refresh token is refused afterwards | passed |
| `givenUserDeletedThroughConsole_whenOldTokenUsed_then401` | step A.7's `DELETE /v1/console/me` through the real Admin REST API answers 204; the old, unexpired token gets 401 `console-authentication-required`; the row is `DELETED` and anonymised; Keycloak answers 404 for the user; the next sign-in shows the login form again; no token, client secret or the password appears in the captured output | passed |
| `givenRealmKeyRotated_whenOldAndNewTokensUsed_thenBothAccepted` | a new active RS256 key with a higher priority (Admin REST API) signs new tokens with a new `kid`; such a token is accepted on its first console request (one JWKS fetch for the unknown `kid`); the old key is still published and its token is still accepted; the test deletes the key afterwards | passed |
| `givenKeycloakRestarted_whenOldTokenUsed_then200` | after `docker restart` of the Keycloak container (its start time changes) on the same database: the same key set is published, the old token and a token issued after the restart are accepted, and the refresh token issued before the restart is redeemed (sessions are persisted) | passed |
| `givenTenWrongPasswords_whenRightPasswordSubmitted_thenRefusedWhileLockedOut` | credential stuffing: after ten wrong passwords the right one is refused like a wrong one (login form, no code), and the Admin REST API's attack detection reports the account disabled | passed |
| `givenOneUsersConcurrentReadsAndAuditedRenames_whenRaced_thenEveryRequestSucceeds` | risk R-A5: 16 racers, one user, 160 reads and 160 audited organization renames: every request 200, exactly one audit row per rename; the latencies of section 3.2 | passed |

The first ten are the tests J names; the last three were added for the threat checklist (section 5)
and risk R-A5. `KeycloakRealmImportE2ETest` (step A.1, seven tests) runs in the same JVM against
the same container, after the restart test, and passes.

### 3.1 The tests can fail (mutation runs)

No defect was fixed in A.9, so "red before green" means: each test fails when the behaviour it
proves is taken away. Each mutation below was applied to a scratch copy or reverted right after
the run; none is committed.

| # | Mutation | Run | Outcome |
|---|---|---|---|
| M1 | backend issuer set to the backchannel URL `http://127.0.0.1:18180/realms/hookrelay` | `e2eTest --tests '...ConsoleKeycloakE2ETest'` | 7 of 11 tests failed (first run, before the brute-force and claim-lookup tests existed); repeated on `86b20fb` in a scratch worktree: 8 of 13 failed, each with `expected: 200 but was: 401` for a real token |
| M2 | service account without `manage-users` and `view-users` | same | 2 failed: `KeycloakAdminUnavailableException: status 403`; the deletion answered 202 `DELETION_PENDING` instead of 204 |
| M3 | the restart replaced by a container inspection | same | the restart test failed: the start time did not change |
| M5 | realm `revokeRefreshToken` switched off before the refresh test | same | the refresh test failed: the second use answered 200 |
| M6 | the user predicate of the organization list query removed (`OrganizationRepository`) | `test --tests '...ConsolePermissionMatrixHttpIntegrationTest.givenOtherOrganizationsData*'` | `GET /v1/console/me` and `GET /v1/console/organizations` failed: the other organization appeared in the body |
| M7 | realm `bruteForceProtected` switched off | `e2eTest --tests '...ConsoleKeycloakE2ETest'` | the brute-force test failed: the right password answered 302 with a code |
| M8 | the access token printed during the deletion test | same | the deletion test failed: the captured output contained the token |
| M9 | an undocumented route `GET /v1/console/me/undocumented` with `@ConsolePermission` | `test --tests '...givenRunningApplication*'` | the mapping test failed: the mapped set had one route more than the document |
| P1 | rule `HookRelayConsoleAuthFailureSpike` without its 50-request floor | `promtool test rules` on a scratch copy | the low-volume scenario failed (the alert fired) |
| P2 | rule `HookRelayConsoleOffboardingStuck` with a `[1d]` window | same | both stuck scenarios failed (the alert stopped between daily reports) |
| P3 | rule `HookRelayConsoleJwksFetchFailing` without `for: 10m` | same | both JWKS scenarios failed (it fired on a single failure) |
| P4 | `scripts/verify-observability.py` before A.9 (alert runbooks limited to R6.3's 21) | `python3 -m unittest ...test_given_rule_linking_a_keycloak_runbook_when_cross_checked_then_no_problem` | failed: "runbook keycloak-outage.md is not in the canonical stub set" |

There is no M4: a planned mutation was dropped before it ran, and the numbers are kept because
sections 4 and 5 cite M1, M6, M8 and M9.

### 3.2 Measured values

- **Risk R-A5 (lock contention from audit and limit rows).** The contention test of the
  `clean check` run above, on this workstation: reads p50 7 ms, p95 15 ms, maximum 24 ms; renames p50 12 ms, p95 27 ms, maximum 44 ms (160 of each from 16 racers; the first run on `6a65298`: reads p95 16 ms, renames p95 24 ms), every request 200 and one audit row per rename. Every console request of the user charges
  the same `console_request_limits` row, and every rename takes the organization row lock and
  inserts an audit row, so these are the serialized paths. The measurement is local, single-user
  and short; the load profile of R9.2's G-A4 repeats it on the staging VM.
- **Keycloak memory (A.1, not re-measured in A.9).** Step A.1's soak of 1,000 scripted logins (code
  flow with PKCE S256 and `client_secret_basic`) on the local Compose stack under a 1,024 MiB limit:
  about 480 MiB before and 600 MiB after, no failure, 34 ms per login (Docker Desktop on this
  workstation; recorded in A.1's implementation record in `AUTH_PLAN.md`). G-A4 measures it on the
  VM.

## 4. Role matrix and cross-tenant coverage (criteria M.3 and M.4)

Section 6.3 lists 40 console operations that exist after A.8: 1 from A.2 (`GET /v1/console/me`), 8
from A.3, 4 from A.4, 7 from A.5, 18 from A.6 and 2 from A.7 (`DELETE /v1/console/me`, the
deactivation); A.8 adds none. All are in `docs/openapi.yaml` under the console's bearer scheme.

`organization.api.ConsolePermissionMatrixHttpIntegrationTest` (real HTTP, real PostgreSQL, tokens
of `TestOidcProvider` for members of each role):

- **Role matrix (M.3).** 44 + 24 + 28 + 72 + 8 = 176 cases: every one of the 40 operations for
  owner, admin, developer and viewer, with the expected status and the audit rows a successful
  change writes (`givenConsoleRolesMatrix_whenEveryConsoleRouteCalledByEveryRole_thenStatusMatchesMatrix`,
  `givenInvitationRoutes_whenCalledByEveryRole_thenMatrixHolds`,
  `givenProjectAndApiKeyRoutes_whenCalledByEveryRole_thenMatrixHolds`,
  `givenMirroredProjectRoutes_whenCalledByEveryRole_thenMatrixHolds`,
  `givenOffboardingRoutes_whenCalledByEveryRole_thenMatrixHolds`).
  `givenDocumentedConsoleOperations_whenComparedWithMatrix_thenEveryOperationHasARow` requires a row
  for every documented operation, and step A.9's
  `givenRunningApplication_whenConsoleHandlerMappingsListed_thenEqualDocumentedOperations` requires
  the application's `/v1/console` handler mappings to equal the 40 documented operations (M9 above),
  so the matrix covers the routes that exist.
- **Cross-tenant (M.4).** Every console route: the 12 with an organization selector
  (`givenOtherOrganizationsIdsInEveryRoute_whenCalled_then404AndNoRowsChanged`), the 23 with a
  project selector, replay and the deletes included
  (`givenOtherOrganizationsProjectInEveryProjectRoute_whenCalled_then404AndNoRowsChanged`): 404 with
  a fixed detail and no row changed anywhere; and, added by A.9, the 5 without a selector
  (`givenOtherOrganizationsData_whenUserScopedRouteCalled_thenNothingDisclosedAndNoRowOfItChanged`):
  with another organization's data present, and its ID or invitation token in the body where the
  route takes one, the answer is the documented one (200, 202, 201, 403 `invitation-email-mismatch`),
  discloses nothing of the other organization and changes none of its rows.
  `givenDocumentedConsoleOperations_whenComparedWithCrossTenantTests_thenEveryOperationCovered` pins
  12 + 23 + 5 to the 40 operations.

## 5. Threat checklist (criterion M.2)

Each item of the step's section I maps to named tests that passed on `86b20fb` (in `clean check`
unless stated), or is open with the reason.

| # | Threat | Control | Tests | Status |
|---|---|---|---|---|
| T1 | Credential stuffing | Keycloak brute-force detection (`bruteForceProtected`, `failureFactor` 10, temporary lockout of 60 s up to 900 s, no permanent lockout), password policy (A.1 H.2) | `ConsoleKeycloakE2ETest#givenTenWrongPasswords_whenRightPasswordSubmitted_thenRefusedWhileLockedOut` (runtime); `scripts/test_check_keycloak_realm.py` `test_givenRealmWithoutBruteForceProtection_whenChecked_thenViolation` and `scripts/check-keycloak-realm.py` on both realm files (static) | covered |
| T2 | Token forgery and confusion | RS256 only; exact `iss`, `aud` `hookrelay-api`, `azp`, `typ` `Bearer`, `iat`, lifetime, `sub` (A.2) | `ConsoleAuthenticationHttpIntegrationTest#givenUnsignedToken_whenGetMe_then401ConsoleProblem`, `#givenHs256TokenKeyedWithPublicKey_whenGetMe_then401ConsoleProblem`, `#givenTokenFromOtherIssuer_whenGetMe_then401ConsoleProblem`, `#givenTokenWithoutApiAudience_whenGetMe_then401ConsoleProblem`, `#givenTokenOfOtherClient_whenGetMe_then401ConsoleProblem`, `#givenIdToken_whenGetMe_then401ConsoleProblem`, `#givenExpiredToken_whenGetMe_then401ConsoleProblem`, `#givenTokenNotYetValid_whenGetMe_then401ConsoleProblem`, `#givenOtherRejectedToken_whenGetMe_then401ConsoleProblem`, `#givenUnknownKidFlood_whenRequested_thenAtMostTwoJwksFetchesPerRefetchInterval`; with real Keycloak tokens: `ConsoleKeycloakE2ETest#givenRealAccessToken_whenInspected_thenSubEqualsAdminApiUserIdAndTypIsBearer` (ID and refresh tokens refused, by audience and signature), `ConsoleJwtValidatorsTest` for the `typ` check itself, and M1 (a wrong issuer refuses every real token) | covered |
| T3 | Cross-tenant read, update, delete, replay | one membership lookup per request; 404 for a non-member; IDs bound from the lookup (A.3, A.5, A.6) | the cross-tenant tests of section 4 (all 40 routes) and M6 | covered |
| T4 | Role escalation | permission matrix, rank and self rules, re-check under the organization lock (A.3), the rank rule on invitations (A.4) | the role matrix of section 4 (176 cases); `RoleTest#givenRoleAndPermission_whenChecked_thenMatchesPlanMatrix`; `RoleChangePolicyTest#givenActorTargetAndNewRole_whenMayChange_thenMatchesRankRule`, `#givenSelfChange_whenMayChange_thenMatchesSelfTable`; `InvitationConsoleHttpIntegrationTest#givenAdmin_whenInviteOwner_then403InsufficientRole`, `#givenAdminAndOwnerInvitation_whenRevoked_then403AndUnchanged` | covered |
| T5 | CSRF and session fixation | BFF: exact Origin check, a new session after sign-in (F.2); backend: authenticates only the `Authorization` header, never a cookie | backend half: `ConsoleKeycloakE2ETest#givenRealKeycloakLogin_whenGetMe_then200AndUserProvisioned` (Keycloak's cookies alone get 401), `ConsoleAuthenticationHttpIntegrationTest#givenNoAuthorizationHeader_whenCallingEveryConsoleRoute_then401ConsoleProblemDocumented`. BFF half: F.2's tests do not exist yet | **open**: no BFF exists, so nothing serves a cookie session yet; criterion M.8 is CONDITIONAL and must pass before R9.2. Proposed owner `@Lord-Lava` (CODEOWNERS), due with F.2's merge; not an accepted risk, the maintainer decides |
| T6 | Invitation token theft | the token only in the link's fragment, only its SHA-256 stored, single use, expiry, bound to a verified email, acceptance rate-limited (A.4, A.8) | `InvitationConsoleHttpIntegrationTest#givenOwner_whenInviteAndInviteeAccepts_thenMembershipWithInvitedRole` (fragment link, hash stored), `#givenDifferentVerifiedEmail_whenAccepted_then403EmailMismatchAndInvitationStaysOpen`, `#givenEveryInvalidState_whenAccepted_thenIdentical404ApartFromTimestamp`, `#givenCreatedInvitation_whenListed_thenNoTokenInResponse`; `ConsoleActionQuotaHttpIntegrationTest#givenInvalidInvitationTokens_whenAcceptedTwentyOneTimes_thenLastIs429` | covered |
| T7 | Secret leakage in logs | tokens, raw keys, invitation tokens and client secrets are never logged (A.2, A.4, A.5, A.7) | `ConsoleAuthenticationHttpIntegrationTest#givenTokenInRequest_whenRejected_thenTokenNotInLogs` (A.2), `InvitationConsoleHttpIntegrationTest#givenInvitationFlow_whenLogsCaptured_thenTokenAbsent` (A.4), `ApiKeyConsoleHttpIntegrationTest#givenKeyCreation_whenLogsCaptured_thenSecretAbsent` (A.5), `KeycloakAdminClientTest#givenFailure_whenLogged_thenNoSecretOrTokenInLog` (A.7), `ConsoleKeycloakE2ETest#givenUserDeletedThroughConsole_whenOldTokenUsed_then401` (A.9, real Keycloak, M8) | covered |
| T8 | Admin surface exposure | the sign-in site serves only `/realms/hookrelay/*` and `/resources/*`; no published Keycloak port; the admin console only through an SSH tunnel (A.1) | `scripts/verify-compose-prod.py --live` (`/admin/`, `/realms/master/...` and `/metrics` 404 at the sign-in host, no published 8080 or 9000; section 2); `scripts/test_verify_compose_prod.py` `test_givenAuthSiteWithoutAdminBlock_whenChecked_thenViolation`, `test_givenKeycloakPublishesPort_whenChecked_thenViolation` | covered |
| T9 | Keycloak outage impact | no start-up dependency between Keycloak and the machine API; cached keys with a 1-hour outage tolerance (A.2) | `ConsoleAuthenticationHttpIntegrationTest#givenJwksUnreachableAndCachedKey_whenGetMe_then200`, `#givenJwksUnreachableAndUnknownKid_whenGetMe_then401NotServerError`; `ConsoleJwksOutageHttpIntegrationTest#givenJwksUnreachableWithinOutageTolerance_whenCachedKidUsedAfterCacheTtl_then200`, `#givenJwksUnreachableBeyondOutageTolerance_whenGetMe_then401NotServerError`; `ConsoleKeycloakE2ETest#givenKeycloakRestarted_whenOldTokenUsed_then200`; `verify-compose-prod.py --live` (Keycloak stopped, the machine API still answers); the full injection is S-A1 (R9.1) | covered by tests; the staging run is S-A1 |

## 6. Identity alerts (criterion M.5)

`deploy/alerts/hookrelay.rules.yml` (31 rules) and `deploy/alerts/tests/hookrelay.rules.test.yml`;
details and reasoning in [`docs/observability.md`](../observability.md#alerts-and-thresholds).

| Alert | Expression | For | Runbook | promtool scenarios |
|---|---|---|---|---|
| `HookRelayConsoleJwksFetchFailing` | `increase(hookrelay_console_jwks_fetch_failures_total[10m]) > 0` | 10m | [keycloak-outage.md](../runbooks/keycloak-outage.md#diagnosis) | fires after 15 minutes of failures, not after 8; one failed fetch never fires |
| `HookRelayConsoleOffboardingStuck` | `sum(increase(hookrelay_console_offboarding_stuck_total[25h])) > 0` | none | [keycloak-operations.md](../runbooks/keycloak-operations.md#stuck-offboarding) | fires on the first report and until 25 hours after the last; keeps firing across daily reports and an instance restart |
| `HookRelayConsoleAuthFailureSpike` | console `unauthenticated` / (`authenticated` + `unauthenticated` + `email_unverified` + `rate_limited`) over 5m `> 0.5`, with that denominator `>= 50` | 15m | [auth-failure-spike.md](../runbooks/auth-failure-spike.md#diagnosis) | fires at 83 % rejected after 15 minutes; never with 20 requests per window, never at exactly half |

All three are `warning` (routed to the `ticket` receiver), the healthy scenario asserts them
silent, and the runbooks' Trigger sections name them. Deviation from the plan: D names
`hookrelay_console_offboarding_stuck > 0`, a gauge; step A.7's meter is the counter
`hookrelay_console_offboarding_stuck_total`, incremented once a day per deletion still stuck, hence
the 25-hour `increase` (a day plus the job's interval and margin). `scripts/verify-observability.py`
checks every metric a rule reads against a real scrape and evaluates the new runbook `promql`
lines (section 2).

## 7. Existing tests during Phase A (section N)

Phase A is `934fdf0..86b20fb` (the step commits on top of `main`). Distinct `Class#method`
declarations `void given...(` or `void test...(` under `backend/src/test/java`: 1,262 at `934fdf0`,
1,850 at `f6a0ecb` (after A.8) and 1,866 at `86b20fb` (16 added by A.9, none removed by it). Two
methods of `934fdf0` are no longer present under their names; step A.7 (`5d88140`) renamed them
when the scheduler pool grew from five loops to six, with the asserted count raised accordingly:
`DispatcherEnabledContextIntegrationTest#givenDispatcherEnabled_whenContextStarts_thenSchedulerHasFiveHookrelaySchedThreads`
became `...thenSchedulerHasSixHookrelaySchedThreads`, and
`RetentionPropertiesBindingTest#givenPackagedApplicationYml_whenRead_thenSchedulerPoolCommentListsExactlyTheFiveLoops`
became `...ListsExactlyTheSixLoops`. Every other removed assertion line of a pre-existing test file
was moved or generalised, not dropped: `OpenApiContractTest` (machine operations counted by their
scheme as 19 while console operations were added; problem examples check the five members plus a
schema's required extensions, and `about:blank` for every component the machine API references),
`ApiKeyAuthServiceTest` (`ProjectIdentity` with an explicit `ApiKeyActor`, step A.5),
`BackupRestoreDrillIntegrationTest` (the dump copy and its size assertion extracted into
`copyDumpToTarget`), `DeliveryStoreIntegrationTest` (the migration target 25 raised to 35),
`DeliveryQueryRepositoryIntegrationTest` (a renamed cursor method), `ConnectionBudgetIntegrationTest`
(the start helper takes the web application type), `RetentionPropertiesBindingTest` and
`DispatcherEnabledContextIntegrationTest` (five to six loops). Step A.9 changed
`KeycloakRealmImportE2ETest` only to use the shared `testsupport.keycloak` helpers; its seven test
bodies and assertions are unchanged. No test was disabled (`check` fails on a skipped test).

## 8. Scenarios for R9.1 and R9.2 (criterion M.6)

The frozen master plan's Phase 9 prompts do not mention identity. **Phase 9 must also run S-A1 to
S-A5 and G-A1 to G-A4** (the hand-off pointer is in [`docs/testing.md`](../testing.md) and in the
`README.md` status table, dated 2026-12-06). Each result is recorded in Phase 9's evidence documents
under `docs/verification/` with the commit, the commands and the observed values. Service names are
those of `deploy/compose.prod.yml` on the staging VM; the console is enabled and a test account
with a verified address is signed in (through the dashboard once F.3 exists, otherwise a scripted
code flow as in `ConsoleKeycloakE2ETest`).

### Failure injection (R9.1)

| ID | Injection | Expected | Observe and pass criteria |
|---|---|---|---|
| S-A1 | Keycloak stopped: `docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml stop keycloak` for 15 minutes (longer than the 5-minute access-token lifetime, shorter than the 1-hour outage tolerance), then `start keycloak` | Machine ingestion and delivery unaffected. Console requests with unexpired tokens keep answering 200 from the cached keys (also after the 5-minute cache, within the outage tolerance). Token refresh and new sign-ins fail (the sign-in host answers 502), so console use ends within one access-token lifetime. A token with an unknown `kid` gets 401, never 5xx. After the start the backend recovers without a restart: a new sign-in and its console requests answer 200 | `POST /v1/events` 202 and deliveries `DELIVERED` throughout; console status codes over time; `hookrelay_console_jwks_fetch_failures_total` grows only while fetches are attempted and stops after recovery; `HookRelayConsoleJwksFetchFailing` fires with sustained console traffic and resolves; no 5xx on the console; refresh tokens issued before the stop are redeemed after the start (sessions are persisted, as the restart test showed) |
| S-A2 | Keycloak's database connection lost: disconnect Keycloak from `data` (`docker network disconnect` of the `data` network, later reconnected with `--ip 172.29.0.12`), or terminate its sessions while its role is refused | Keycloak's readiness on port 9000 fails and the container turns unhealthy; sign-in and refresh fail; otherwise as S-A1 | as S-A1; record the time until Keycloak serves sign-in again after the reconnect, and whether it needed a restart ([keycloak-outage.md](../runbooks/keycloak-outage.md)) |
| S-A3 | JWKS endpoint slow (5 s): delay Keycloak's answers to the backend (for example `tc qdisc ... netem delay 5s` on Keycloak's `edge` interface, or a slow stub in the JUnit suite) while console requests with an unknown `kid` arrive | A request with an unknown `kid` is refused with the console 401 after at most `hookrelay.console.oidc.jwks-unknown-kid-wait` (100 ms) while the refetch it shares is in flight, not after 5 s; the refetch runs off the request thread and ends within the JWKS timeouts (2 s connect, 2 s read); at most two fetches per 30 seconds; requests with a cached `kid` and the machine API are unaffected, also while a wave of unknown-`kid` requests larger than `server.tomcat.threads.max` (48 by default and on the beta host) runs (amended 2026-12-11, finding R9.1-D3) | each unknown-`kid` request holds a request thread for at most the configured wait (its latency about the wait, well under the 2 s read timeout; `hookrelay_console_jwks_unknown_kid_wait_expiries_total` counts them); while a wave larger than the pool runs, cached-`kid` console latency and machine API latency stay below 1 s (`tomcat_threads_busy_threads` may reach its maximum for about the wait per round of the wave); no 5xx |
| S-A4 | Membership removed while a session is active: an owner removes the signed-in member (`DELETE /v1/console/organizations/{organizationId}/members/{userId}`), or lowers its role | The member's next console request to that organization's routes gets 404 (removal) or 403 `insufficient-role` (lowered role), with the same, still valid access token; its other organizations are unaffected | status of the next request (no caching of roles); `GET /v1/console/me` no longer lists the organization; the organization audit log has the change |
| S-A5 | Organization deactivated during ingestion: a load generator sends events with the organization's API key; the owner deactivates the organization (`POST /v1/console/organizations/{organizationId}/deactivate` with the exact name) | Events answered 202 before the deactivation commit are delivered (their deliveries reach terminal states); every later machine request with the organization's keys gets 401; console routes of the organization get 404; no 5xx | count of 202s before the commit equals the count of those events' deliveries in terminal states; first 401 after the commit; no accepted event lost |

### Game day on the staging VM (R9.2)

| ID | Procedure | Pass criteria |
|---|---|---|
| G-A1 | Restore the PostgreSQL cluster from the R8.5 backup ([restore-from-backup.md](../runbooks/restore-from-backup.md)), then run `deploy/keycloak/bin/configure-realm.sh` with a temporary administrator | an existing account signs in; realm `hookrelay` present once; the counts of Keycloak users of realm `hookrelay` and of HookRelay's `users` and `organization_memberships` equal the counts recorded before the backup; the account sees the same memberships |
| G-A2 | Bootstrap a temporary Keycloak administrator and open the admin console through the SSH tunnel using only [keycloak-operations.md](../runbooks/keycloak-operations.md) | done from the runbook alone (record every deviation); the administrator is deleted at the end (`kcadm.sh get users -r master -q username=...` lists nothing) |
| G-A3 | Rotate the dashboard client secret (`keycloak-dashboard-client-secret`) with the documented overlap (keycloak-operations.md "Client-secret rotation") | a signed-in user is signed in again without a password prompt: the documented rotation recreates the dashboard, whose sessions live in memory (ADR-037), so the user's next request goes through Keycloak and back with a clean redirect (no error page, no `token_exchange_failed`) and the Keycloak session stays intact; needs the dashboard (F.2/F.3, question Q-A06) (amended 2026-12-12, maintainer decision P8 of R9.2, section 17; before: "no signed-in user is signed out: a session established before the rotation keeps refreshing through the BFF after it") |
| G-A4 | Memory headroom under R5.4's load profile with Keycloak and the frontend running | record `free -m` and `docker stats --no-stream` at the start, at the peak and at the end; no container OOM-killed (`docker inspect` `OOMKilled` false); headroom of at least 512 MiB (Q-A05); repeat the R-A5 measurement of section 3.2 under that load |

## 9. Gate (criteria M.1 to M.9)

| # | Criterion | Status on `86b20fb` |
|---|---|---|
| M.1 | The ten E2E tests named in AUTH_PLAN A.9 J pass in CI's `e2eTest` task (`ConsoleKeycloakE2ETest` holds them and three more) | met: CI run [47678878411](https://github.com/Lord-Lava/hookrelay/actions/runs/47678878411) (pull request #48), `test-shard-3`'s `e2eTest` 43 tests, 0 failed, 0 skipped, `ConsoleKeycloakE2ETest` 13 of 13 |
| M.2 | Every threat-checklist item maps to a passing test or an accepted risk with owner and date | met except T5's BFF half, which is criterion M.8's (section 5) |
| M.3 | The role matrix covers every console route of Section 6.3, all four roles | met (section 4) |
| M.4 | Cross-tenant tests cover every console route | met (section 4) |
| M.5 | The three alerts have passing promtool tests and runbook links | met (sections 2 and 6) |
| M.6 | This document lists S-A1 to S-A5 and G-A1 to G-A4; the dated hand-off pointer is in `docs/testing.md` and the `README.md` status row | met (section 8) |
| M.7 | (CONDITIONAL without F.3) the Playwright sign-in journey passes | **conditional**: F.3 is not implemented |
| M.8 | (CONDITIONAL without F.2) the BFF's CSRF and session-fixation tests pass | **conditional**: F.2 is not implemented |
| M.9 | An independent reviewer records APPROVE on this document | met: APPROVE on `7914e28` (section 12) |

Gate decision. By the plan's rule (PASS when M.1 to M.9 hold, CONDITIONAL PASS when only M.7 and M.8
are pending, FAIL otherwise), the gate is **CONDITIONAL PASS**: M.1 holds in CI run 47678878411 and the review approved this
document (section 12). M.7 and M.8 must pass before R9.2.

## 10. NOT VERIFIED

- A CI run of this commit (criterion M.1): the branch was not pushed when this document was
  written; CI run 47678878411 has since passed it (section 9).
- `./gradlew dependencyCheckAnalyze`: not verified locally (no `NVD_API_KEY`). A.9 adds no dependency
  and changes no lockfile, verification metadata, Dockerfile or plugin.
- Trivy scans of the application, Keycloak and PostgreSQL images: not run locally (the vulnerability
  database cannot be downloaded through this workstation's proxy); A.9 changes no image.
- `docker build backend`: replaced by the local substitute of section 2; CI builds it.
- F.2 and F.3 (criteria M.7 and M.8): not implemented; T5's BFF half and G-A3 depend on them.
- Keycloak's lockout duration and reset (T1): the test proves the lockout state, not the 60-second
  wait or its growth to 900 seconds.
- Keycloak memory: not re-measured in A.9 (section 3.2); the soak is A.1's.
- Everything on the staging VM or the beta host: `deploy/egress/verify-egress.sh`, a deployment,
  S-A1 to S-A5 and G-A1 to G-A4 (Phase 9).
- The OIDC userinfo lookup's behaviour for two tokens of the same second: A.9 proves that userinfo
  answers from the current state (section 3); the provisioning race itself is A.2's
  `ConsoleAuthenticationHttpIntegrationTest` with `TestOidcProvider`.

## 11. Open items for the maintainer

- Q-A16 (refuse an ownerless reactivation until an ACTIVE owner exists) was a PROPOSED default, so
  the maintainer's approval of every PROPOSED Phase A default on 2026-12-05 covers it; ADR-032 and
  `docs/AUTH_PLAN.md` now record it as approved.
- No alert watches `hookrelay_console_requests_total{outcome="rate_limited"}` or
  `hookrelay_console_keycloak_admin_requests_total{outcome="failure"}`; both are runbook diagnosis
  queries ([`docs/observability.md`](../observability.md#alerts-and-thresholds) gives the reasons).
- T5's owner and due date are proposed, not decided (section 5).

## 12. Independent review (criterion M.9)

Reviewed 2026-12-06 on `7914e28` by a separate review agent that did not write A.9's changes. Verdict:
**APPROVE**, gate **CONDITIONAL PASS** (M.1 pending CI; M.7 and M.8 conditional by the plan's rule).

- Re-ran `clean check bootJar` on `7914e28`: `test` 3,960 tests and `e2eTest` 43 tests, 0 failed,
  0 errors, 0 skipped; R-A5 read p95 14 ms, rename p95 24 ms.
- Re-ran every section L command: the identity `e2eTest` (20 tests), promtool `check rules` (31
  rules) and `test rules`, the script unit tests (454), `verify-observability.py`,
  `verify-compose-prod.py --live` (22 of 22 static rules, 22 of 22 live assertions, images rebuilt
  from `7914e28`), the `check-*.py` scripts, the Postman lint and the Mermaid render (60 of 60).
- Repeated mutations M6 and M9 (3 of 219 matrix tests fail) and four alert-rule mutations (each
  fails its promtool scenario), so the new tests and scenarios are not vacuous.
- Confirmed that A.9 removes or weakens no test (0 test methods removed since `f6a0ecb`, 16 added)
  and changes nothing under `backend/src/main`, the lockfiles, the Dockerfiles or the migrations.
- Finding (minor, fixed after the review): the evidence wording said the console refuses Keycloak's
  ID and refresh tokens because of their `typ`; with the `typ` validator removed the E2E test still
  passes, because the ID token fails the audience check and the refresh token the signature check.
  Sections 3 and 5, the test comment and `docs/AUTH_PLAN.md` now say so and cite
  `ConsoleJwtValidatorsTest` for the `typ` check itself.

## 13. Addendum (step F.2, 2026-12-07): criterion M.8

Step F.2 of [`docs/FRONTEND_PLAN.md`](../FRONTEND_PLAN.md) built the dashboard's backend-for-frontend
([ADR-037](../architecture.md#adr-037-dashboard-backend-for-frontend--server-side-sessions-csrf-and-csp)),
so the BFF half of threat T5 (section 5) now has tests. This addendum records them; sections 1 to 12
are unchanged.

| Field | Value |
|---|---|
| Branch and parent | `feature/dashboard-foundation`, step F.2 on top of `c5e1f82` (step F.1); the commit that adds this addendum |
| Date | 2026-12-07 (UTC) |
| Environment | the same workstation as section 1; Node.js 26.13.0 in `node:26.13.0-alpine3.24@sha256:8996bb5821d62a8fd9bb27c1cb07462f3fdce6e47d640c6a881ead0b064ce216` without network (frontend/README.md, "Development on a TLS-intercepting network"); Keycloak 26.8.2 as `hookrelay-keycloak:local` with the local realm for the local run |
| CI run | none (nothing is pushed); the `frontend` job of `verify.yml` runs the same `npm test` (superseded: section 15 records the CI run of PR #53) |

**T5, BFF half: CSRF and session fixation.**

| Control | Tests (all in `frontend/test/`) |
|---|---|
| Exact Origin check on every unsafe method, in `proxy.ts` (covers Server Actions and route handlers). Corrected 2026-12-09: only on the paths the proxy matcher selects, and until commit `143619d` the matcher let lookalike paths such as `/favicon.icoX`, `/_next/staticX` and `/_next/imageX` skip the proxy (section 15) | `proxy.test.ts`: `givenPostWithNullOrigin_whenProxied_then403`, `givenServerActionPostFromSiblingOrigin_whenProxied_then403`, `givenUnsafeMethodWithoutOrigin_whenProxied_then403` (POST, PUT, PATCH, DELETE) |
| The same check repeated by the sign-out handler | `origin.test.ts` (missing, `null`, foreign, same-site sibling `https://api.example.in`, `Sec-Fetch-Site: cross-site`, near misses; same origin with and without fetch metadata accepted); `logout.test.ts`: `givenForgedLogout_whenHandled_thenForbiddenAndSessionKept` (no Origin, `null`, `https://evil.localhost`) |
| Login CSRF: `state` bound to a single-use server-side transaction and its `__Host-hr_login` cookie | `oidc-flow.test.ts`: `givenStateMismatch_whenCallbackHandled_thenRejectedAndNoSession`, `givenReusedLoginTransaction_whenCallbackHandledTwice_thenSecondRejected`, `givenErrorAnswerWithForeignState_whenCallbackHandled_thenExpiredPageWithoutErrorCode` |
| Code injection: PKCE S256, `nonce`, ID-token signature, `iss`, `aud` and `exp` | `oidc-flow.test.ts`: `givenTokenRequest_whenSent_thenClientSecretBasicAuthorizationHeaderAndCodeVerifier`, `givenWrongNonce_whenIdTokenValidated_thenRejected`, the four `givenIdToken…_whenValidated_thenRejected` cases |
| Session fixation: a new 256-bit ID after every sign-in, any incoming session deleted | `oidc-flow.test.ts`: `givenExistingSessionCookie_whenLoginCompletes_thenOldSessionDeletedAndNewIdIssued` (a live session and a planted cookie value) |
| Logout CSRF through `/auth/session-ended`: a live session is never touched | `session-ended.test.ts`: `givenLiveSessionCookie_whenSessionEndedRequested_thenNothingClearedAndRedirectToReturnTo` |

Commands and results:

| Command | Exit | Result |
|---|---|---|
| `npm ls --all`, `npm run lint`, `npm run typecheck`, `npm test`, `npm run build` (in the container above) | 0 | `npm test`: 210 tests in 36 suites, 210 passed, 0 failed, 0 skipped (56 of step F.1, 154 of step F.2) |
| `npm test -- --test-name-pattern='given'` | 0 | 210 of 210 |
| The 14 new test files on the parent commit `c5e1f82` (a worktree with only the test files copied) | 1 | 14 files fail with `ERR_MODULE_NOT_FOUND` (the BFF does not exist there); the 56 tests of F.1 pass |
| Behavioural red run: `givenValidCallback_whenHandled_thenNewSessionCookieAndRedirectToReturnTo` against a callback handler that answered 501 | 1 | `AssertionError: 501 !== 303` at the callback's status; the sign-in half of the test passed |
| Mutation: `enableNonRepudiationChecks` removed from `src/server/oidc/client.ts` | 1 | `givenIdTokenSignedByKeyOutsideJwks_whenValidated_thenRejected` and the JWKS test fail; restored |

**Local run against the real Keycloak** (outside the repository; the committed tree plus one
scratch page `/auth-check` under the F.2 dashboard layout; since the review of F.2 it is committed
as `frontend/src/app/(dashboard)/auth-check/page.tsx`):
the local Compose stack with `hookrelay-review:pr48all` as the backend, a scripted browser and
Chromium. The authorization request without `code_challenge` was refused (`error=invalid_request`,
no code); sign-in through Keycloak's form landed on the page with the user from
`GET /v1/console/me`; a planted cookie value was replaced; `POST /auth/logout` with `Origin: null`,
`https://evil.localhost`, no Origin, and a Server Action POST from another origin were answered
403 and the session stayed; every script tag carried the response's nonce; no JWT, session ID or
client secret was in the HTML, the RSC payload or the BFF's log; after 292 seconds the access
token was refreshed (`refresh_ok`); sign-out ended Keycloak's session and landed on `/signed-out`;
the old cookie replayed afterwards went to `/auth/session-ended`, was cleared, and was sent to
sign-in once.

**Gate.** Criterion M.8 ("the BFF's CSRF and session-fixation tests of F.2 pass") is **met** on
this branch, locally; CI evidence follows with the first push. T5's BFF half maps to the tests
above. Criterion M.7 (the Playwright sign-in journey) stays **conditional** until step F.3. With
M.8 met and M.7 conditional, the gate remains CONDITIONAL PASS by the plan's rule.

**Not verified here.** The browser-level proofs of F.3 (Playwright in Chromium and Firefox against
`https://app.localhost`, Firefox's `form-action` behaviour, the loop breaker with a backend that
answers 401 to every console call); a CI run.

**Review of step F.2, fix round 1 (2026-12-07).** The independent review ran the built standalone
server and found that `instanceof` checks failed across Next.js bundles: a backend 401 rendered a
500 page instead of ending the session (the loop breaker was never reached), and an unreachable
token endpoint gave 400 instead of 502. The controls of the table above were not affected (the
reviewer's mutation run killed 18 of 19 mutants, the survivor being equivalent). The fix brands
every BFF error class and tests it with guards (ADR-037 note 3). Results after the fix, in the
same container:

| Command | Exit | Result |
|---|---|---|
| `npm ls --all`, `npm run lint`, `npm run typecheck`, `npm test`, `npm run build` | 0 | `npm test`: 240 tests in 42 suites, 240 passed, 0 failed, 0 skipped |
| `npm run test:standalone` (the built standalone server, fake realm and fake console API) | 0 | 4 of 4 (5 of 5 from `143619d`, 6 of 6 on the final tree of the PR #53 review; section 15): the protected page with the user and nonced scripts; a persistent backend 401 after a fresh sign-in answers 307 to `/auth/session-ended?returnTo=%2Fauth-check&fresh=1`, then the error page with the sign-out form and no redirect, and the store entry is gone; an unreachable token endpoint answers 502; no token, code or secret and no unhandled error in the server's output |
| The same check on the commit under review (the placeholder page added, nothing else) | 1 | `status 500 without Location`, `400 !== 502`, and `⨯ [SessionEndedError]` in the server's output |
| `test/cross-bundle.test.ts` and `test/lint-rules.test.ts` with the two consumers' `instanceof` checks and the ESLint configuration of the commit under review restored | 1 | `Error [SessionEndedError]` thrown from the second module instance, `400 !== 502`, and the eight new lint cases fail |

The browser-level loop-breaker test of F.3 still runs against the built image; this record does
not replace it.

## 14. Addendum (step F.3, 2026-12-07): criterion M.7

Step F.3 of [`docs/FRONTEND_PLAN.md`](../FRONTEND_PLAN.md) ships the dashboard as the container
`frontend` of the beta topology (ADR-038 amendment) and adds the Playwright suite that drives the
sign-in chain in real browsers against the real Keycloak. This addendum records criterion M.7
("the Playwright sign-in journey passes"); sections 1 to 13 are unchanged.

| Field | Value |
|---|---|
| Branch and parent | `feature/dashboard-foundation`, step F.3 on top of `b309ae8` (step F.2 and its review fix); the commit that adds this addendum |
| Date | 2026-12-07 (UTC) |
| Stack | `deploy/compose.prod.yml` with `deploy/compose.smoke.yml` (Caddy's internal CA, hosts `api.localhost`, `auth.localhost`, `app.localhost`), started by `scripts/verify-dashboard-e2e.py` with generated secrets: backend `hookrelay-review:pr48all`, `hookrelay-postgres:local`, `hookrelay-keycloak:local` (Keycloak 26.8.2, the realm rendered and configured by `configure-realm.sh` with a temporary bootstrap administrator), and `hookrelay-frontend:local` |
| Dashboard image | `hookrelay-frontend:local` built from this tree with the local substitute of `frontend/Dockerfile` (npm read from a host cache offline, the runtime stage's `apk` minimum-version upgrade left out, because this workstation's proxy blocks both inside containers); 278,979,708 bytes |
| Browsers | `mcr.microsoft.com/playwright:v1.65.2-noble@sha256:d25b33f3d4d72b7cdc149823ebe8ced8df5d9cd2ceb543cfc92e1bfac071d2e5` (the tag's OCI index digest, checked with `docker buildx imagetools inspect`), Chromium and Firefox, `@playwright/test` 1.65.2 from the lock file, in Caddy's network namespace |
| CI run | none (nothing is pushed); job `frontend-e2e` of `verify.yml` runs the same script (superseded: section 15 records the CI run of PR #53) |

**The journey and the browser-level proofs** (`frontend/e2e/`, each test in Chromium and Firefox):

| Test | Proves |
|---|---|
| `givenTestUser_whenSigningInToAuthCheck_thenAuthenticatedPlaceholderShown` | sign-in through Keycloak's own pages lands on the protected `/auth-check` with the user from `GET /v1/console/me`; no CSP violation |
| `givenSignedIn_whenSignOut_thenLandsOnSignedOutWithoutKeycloakError` | the sign-out form's redirect to Keycloak's end-session endpoint passes `form-action`; `/signed-out` without a Keycloak error page; the session cookie is gone |
| `givenJavaScriptDisabled_whenSignOutFormSubmitted_thenSignedOut` | Keycloak's form and the dashboard's sign-out form work without JavaScript; the next visit asks for the password again |
| `givenSignedIn_whenCookiesInspected_thenSessionCookieHttpOnlySecureLaxHostPrefixed` | `__Host-hr_session`: HttpOnly, Secure, SameSite=Lax, Path=/, host-only, a session cookie, 43 base64url characters; no cookie readable by scripts |
| `givenSignedIn_whenStorageInspected_thenNoTokenInLocalStorageSessionStorageOrDocumentCookie` | no JWT and no session ID in `localStorage`, `sessionStorage`, `document.cookie` or the page HTML |
| `givenPlantedSessionCookie_whenSignInCompletes_thenCookieValueChanged` | session fixation: a planted value is replaced at sign-in |
| `givenForeignOriginForm_whenPostingLogout_thenForbiddenAndStillSignedIn` | a form on `https://evil.localhost` posting to `/auth/logout` gets 403 and the session stays. Corrected 2026-12-09: this row called the origin same-site, so that SameSite=Lax sends the cookie; it is cross-site (`localhost` is a public suffix), the browser withheld the cookie, and the test did not exercise the signed-in case. Two tests replace it (section 15) |
| `givenSignedOut_whenBackNavigation_thenRedirectedToLogin` | the back button after sign-out shows no protected content and leads to Keycloak's sign-in |
| `givenBackend401AfterFreshLogin_whenPageRequested_thenErrorPageAndNoRedirectLoop` | with the backend's audience mismatched (second phase), one authorization request, then `/auth/session-ended?returnTo=/auth-check&fresh=1` answers 200 with the error page and the sign-out form; no loop |
| `givenCallbackCompleted_whenCaddyAccessLogRead_thenNoCodeOrStateValue` | the callback's `code`, `state` and `session_state` values and any JWT are absent from Caddy's access log, on the sign-in host and the dashboard host |
| `givenInjectedInlineScript_whenPageLoaded_thenBlockedByCspAndViolationObserved` | an inline script without the nonce, served with the page's real headers, is blocked: one `script-src` violation, its side effect absent, the nonced scripts ran |
| `givenAuthCheckDashboardPage_whenHeadersInspected_thenCspNonceFrameAncestorsNoneNoStoreAndReferrerPolicySameOrigin` | one CSP with the response's nonce and `'strict-dynamic'`, `frame-ancestors 'none'`, no `unsafe-*`, every script tag with the nonce, `no-store`, exactly one `Referrer-Policy: same-origin`, `nosniff`, HSTS, no `Server` or `Via` |
| `givenApiHost_whenConsolePathRequested_then404` | `/v1/console/me` through the API host answers 404, `/v1/endpoints` 401 |

Commands and results (the last run of each on the final tree):

| Command | Exit | Result |
|---|---|---|
| `python3 scripts/verify-dashboard-e2e.py --image hookrelay-review:pr48all --postgres-image hookrelay-postgres:local --keycloak-image hookrelay-keycloak:local --frontend-image hookrelay-frontend:local` | 0 | 6 of 6 assertions: stack healthy (the frontend healthy by its image's health check), realm configured, main phase 24 of 24 (12 Chromium, 12 Firefox; JUnit 24 tests, 0 failures, 0 errors, 0 skipped; superseded by section 15), backend recreated with the mismatched audience, loop-breaker phase 2 of 2, no generated secret, password or token in any container log |
| The same run's evidence | — | frontend 64.79 MiB after the suite, memory limit 536,870,912 bytes, 256 processes; `HEAD https://app.localhost/auth-check` without a session: 303 to `/auth/login?returnTo=%2Fauth-check` with the nonce CSP, `Cache-Control: no-store`, `Referrer-Policy: same-origin`, HSTS, `nosniff`, no `Server` |
| `python3 scripts/verify-compose-prod.py --live … --frontend-image hookrelay-frontend:local` | 0 | 26 of 26 static rules and 27 of 27 live assertions, among them `live-dashboard-edge`, `live-dashboard-log-redaction`, `live-frontend-hardening` and `live-auth-log-redaction` with the extended redaction |
| `npm ls --all`, `npm run lint`, `npm run typecheck`, `npm test`, `npm run build`, `npm run test:standalone` (in `node:26.13.0-alpine3.24`, offline) | 0 | `npm test` 240 of 240 (unchanged by F.3); standalone 4 of 4 (superseded by section 15); lint and type check include `e2e/` and `playwright.config.ts` |
| `deploy/egress/verify-egress.sh` in a Docker-in-Docker host (Docker Engine 29.10.1) with the committed firewall loaded and the topology running (production ports, Caddy's internal CA) | 0 | 58 expectations met, among them the dashboard's: it resolves `backend` and `keycloak-edge` to their `edge` addresses and reaches 8080 on both; 9090 and 9000 get no answer and `edge_denied` grows; no route to PostgreSQL, RabbitMQ or the Internet; Caddy reaches its `/healthz` and not 8080; neither another `edge` address nor the backend opens it |

Red first (scratch logs, not committed):

| Change | Exit | Result |
|---|---|---|
| The dashboard site removed from `Caddyfile.smoke` | 1 | `givenTestUser_whenSigningInToAuthCheck_thenAuthenticatedPlaceholderShown` failed in both browsers (`net::ERR_SSL_PROTOCOL_ERROR`, `SSL_ERROR_UNKNOWN`): no site for `app.localhost` |
| The access-log test before the `edge-log` change | 1 | failed in both browsers: `expect(log).not.toContain(value)` found the callback's code in the sign-in host's log line, from Keycloak's 302 `Location` after the sign-in form (and `state` in the authorization request's URI). `edge-log` now deletes `Location` and replaces `client_data`, `state` and `nonce` (ADR-038 amendment, item 5) |
| `frontend/.dockerignore` without its `*` line | 1 | `scripts/test_frontend_build_context.sh`: `excluded from the build context but present: .env.local` |
| The firewall without the two F.3 rules; then with an extra rule admitting the dashboard to the backend's 9090 | 1, 1 | `verify-egress.sh`: `frontend cannot reach backend:8080: timeout` and `Caddy cannot fetch http://172.30.0.40:3000/healthz`; then `172.30.0.20:9090 not blocked: connected` |

**Gate.** Criterion M.7 is **met** on this branch, locally: the Playwright sign-in journey passes in
Chromium and Firefox against the real Keycloak, on the protected `/auth-check` fixture without any
F.4 route or action. CI evidence follows with the first push (FRONTEND_PLAN F.3 M.1 asks for CI).
Every criterion M.1 to M.9 now holds: M.1 in CI run 47678878411 (section 9), M.8 (section 13) and
M.7 locally on this branch. The gate decision stays **CONDITIONAL PASS** until a CI run of this
branch passes the `frontend` and `frontend-e2e` jobs; it is PASS by the plan's rule from then on.

**Not verified here.** A CI run (`frontend-e2e`, the dashboard image's Trivy gate, the release dry
run); `deploy/egress/verify-egress.sh` on a beta host (it ran in Docker-in-Docker only); the
dashboard image built from the committed `frontend/Dockerfile` (the local build replaced two lines,
above); WebKit (Q-F08, F.9).

## 15. Addendum (PR #53 review, 2026-12-09): criteria M.7 and M.8 re-recorded

The independent review of PR #53 (steps F.1 to F.3) found that sections 13 and 14 overstated two
proofs, and its fixes changed the code and tests behind M.7 and M.8. This addendum records both
criteria again from one run of every command on the final tree of the review fixes; the statements
of sections 13 and 14 that it supersedes are marked there.

| Field | Value |
|---|---|
| Branch and commit | `fix/pr53-review` at `a6abb89`: PR #53's head `3b7eb39` and the 16 review-fix commits (`git log --oneline 3b7eb39..a6abb89`) |
| Date | 2026-12-09 (UTC) |
| Environment | the workstation of section 1 (macOS 27.2.1, arm64; Docker Engine 29.9.3, linux/arm64; Python 3.14.7); Node.js 26.13.0 in `node:26.13.0-alpine3.24@sha256:8996bb5821d62a8fd9bb27c1cb07462f3fdce6e47d640c6a881ead0b064ce216` without network |
| Images | backend `hookrelay-review:pr53fix` (the runtime stage of `backend/Dockerfile` with the jar built from this tree by `./gradlew bootJar`); `hookrelay-frontend:pr53fix` built from this tree with the local substitute of `frontend/Dockerfile` described in section 14 (npm offline from a host cache, the runtime `apk` upgrade left out), 278,980,479 bytes; `hookrelay-postgres:local` and `hookrelay-keycloak:local` (Keycloak 26.8.2), unchanged by the branch (`git diff 3b7eb39..a6abb89 -- deploy/postgres deploy/keycloak backend` is empty; the PostgreSQL image's three scripts are identical to `deploy/postgres/`) |
| Browsers | the Playwright image of section 14 (`v1.65.2-noble@sha256:d25b33f3…`), Chromium and Firefox |
| CI run | PR #53's head `3b7eb39`, run [48115522191](https://github.com/Lord-Lava/hookrelay/actions/runs/48115522191), before the review fixes: every job passed; `frontend` 240 of 240 unit tests and standalone 5 of 5; `frontend-e2e` main phase 24 of 24 (12 Chromium, 12 Firefox) and the backend-401 phase 2 of 2, both on the old same-site premise (below). The run of the previous head `d3e328f` (48113599996) was cancelled before `frontend-e2e` finished. **This branch has not run in CI.** |

**Findings of the review that touch M.7 and M.8.**

1. *The same-site premise was false (M.7, T5).* `app.localhost` and `evil.localhost` are different
   sites because `localhost` is a public suffix. The browser withheld the `SameSite=Lax` session
   cookie from the forged sign-out, so the browser test proved the 403 only for a request without
   a session, not the production case (`app.<domain>` and `api.<domain>` are one site, the cookie
   is sent, and only the Origin check refuses the request).
2. *The proxy matcher's lookalike-path bypass (M.8, T5).* The matcher's exclusions were an
   unanchored prefix with an unescaped dot, so `/favicon.icoX`, `/_next/staticX` and
   `/_next/imageX` skipped `proxy.ts`: on the built server they were answered without the CSP and
   the other headers, and a cross-site POST to them was not refused by the Origin check. Section 13
   said the check covered every unsafe method. Commit `143619d` ("fix(frontend): anchor the proxy
   matcher's exclusions", on PR #53 before this review) excludes only `/_next/static/...`, exactly
   `/_next/image` and exactly `/favicon.ico`. `test/public-paths.test.ts` checks six lookalikes
   against Next's matcher; the standalone check
   `givenLookalikesOfExcludedPaths_whenRequested_thenProxyHeadersAndOriginCheckApply` asserts, on
   the built server, the CSP and `nosniff` on each lookalike and 403 for a cross-site POST.

**Fixes of this review that touch M.7 and M.8.**

| Commit | Change |
|---|---|
| `173cf58` | The browser test of the Origin check is split. `givenSameSiteForeignOriginForm_whenPostingLogout_thenSessionCookieSentButForbiddenAndStillSignedIn` serves the attacker page at `https://app.localhost:8443` (SameSite ignores the port: cross-origin, same-site) and asserts that the forged POST carried `__Host-hr_session` with the value in the browser's cookie jar (the request's Cookie header as Playwright reports it from the browser) before it asserts the 403 and the live session. `givenCrossSiteOriginForm_whenPostingLogout_thenNoSessionCookieAndForbiddenAndStillSignedIn` keeps `https://evil.localhost` and asserts that the cookie was withheld |
| `022df10` | `scripts/verify-dashboard-e2e.py`: a phase passes only with exactly the Chromium and Firefox projects, each running the phase's number of tests counted from `e2e/*.spec.ts`, and no failure, error or skip; every service's log is scanned from before the backend recreate and from the end; the Playwright containers are named and removed; a failed teardown fails the run |
| `b966aae` | `test/logout.test.ts`: the case with `Origin: https://evil.localhost` and `Sec-Fetch-Site: same-site` is labelled as a claimed, not a real, same-site origin |
| `e46e8ec`, `45a1c46` | at most 10 sessions per Keycloak subject (one account cannot evict every other session); the loop-breaker unit test fills the store with distinct subjects |
| `68fbc0f` | `HOOKRELAY_SESSION_MAX_ENTRIES` bounded by the image's heap (at most 25,000) |
| `f072ab8` | at most 10 pending sign-ins per client address; `HEAD /auth/login` answers 405 without a login transaction (standalone check `givenHeadRequest_whenSignInRouteAsked_then405WithoutLoginCookieAndOptionsOmitsHead`) |
| `64ebeea` | a session deleted while its refresh grant ran (a sign-out in another tab) ends the render's session instead of being reported live |
| `7db6de7` | tests for a missing or foreign `iss` in the authorization response (400, no session, no token request) and for the BFF's idle and absolute timeouts |
| `abb6c70` | Caddy's error log redacts the sign-in values (`code`, `state`, action tokens, `id_token_hint`, `login_hint`, the Referer); live assertion `live-error-log-redaction` |

**Commands and results on `a6abb89`** (each run once, all on this tree):

| Command | Exit | Result |
|---|---|---|
| `npm ls --all && npm run lint && npm run typecheck && npm test && npm run build && npm run test:standalone` (in the Node.js container above, `--network none`) | 0 | `npm test`: 256 tests in 44 suites, 256 passed, 0 failed, 0 skipped; `test:standalone`: 6 of 6 (the protected page with nonced scripts, the backend-401 loop breaker, 502 for an unreachable token endpoint, 405 for `HEAD /auth/login`, the lookalike paths through the proxy, no token, code or secret and no unhandled error in the server's output) |
| `python3 scripts/verify-dashboard-e2e.py --image hookrelay-review:pr53fix --postgres-image hookrelay-postgres:local --keycloak-image hookrelay-keycloak:local --frontend-image hookrelay-frontend:pr53fix` | 0 | 6 of 6 assertions: stack healthy; realm configured; main phase 26 of 26, 13 in Chromium and 13 in Firefox (JUnit 26 tests, 0 failures, 0 errors, 0 skipped); backend recreated with the mismatched audience; backend-401 phase 2 of 2, 1 per browser; no generated secret, test password, administrator password or token in 12 log captures (every service before the backend recreate and at the end) |
| The same run, the Origin-check tests | — | `givenSameSiteForeignOriginForm_…` passed in Chromium and Firefox: the forged POST from `https://app.localhost:8443` carried `__Host-hr_session`, was answered 403 `Forbidden`, and `/auth-check` still showed the signed-in page. `givenCrossSiteOriginForm_…` passed in both: no session cookie, 403, still signed in |
| `python3 scripts/verify-compose-prod.py --live --image hookrelay-review:pr53fix --postgres-image hookrelay-postgres:local --keycloak-image hookrelay-keycloak:local --frontend-image hookrelay-frontend:pr53fix` | 0 | 26 of 26 static rules and 28 of 28 live assertions, among them `live-dashboard-edge`, `live-dashboard-log-redaction`, `live-frontend-hardening`, `live-auth-log-redaction` and the new `live-error-log-redaction` (the frontend and Keycloak stopped: Caddy's error entries carry no sign-in value) |
| `python3 -m unittest discover -s scripts -p 'test_*.py'` | 0 | 812 tests, OK |
| every `scripts/check-*.py` except `check-frontend-sbom.py` (it needs an SBOM argument); `python3 scripts/verify-compose-prod.py`; actionlint | 0 | all pass; static policy 26 of 26 rules |

Red evidence for the same-site test (on the e2e fix branch before it was combined, the same test
code): with the attacker page moved back to `https://evil.localhost`, the harness's main phase
failed in Chromium and Firefox at `expect(forged.cookies).toContain(sessionCookie)` (received no
cookie pair). The matcher fix's red runs are in the message of commit `143619d` (standalone 4 pass,
1 fail on the previous matcher).

**Gate.** M.7 (the Playwright sign-in journey in Chromium and Firefox against the real Keycloak)
and M.8 (the BFF's CSRF and session-fixation tests, the Origin check now proved for a same-site
forged POST that carries the session cookie and on the lookalike paths) are **met on this branch,
locally**. In CI, PR #53's head `3b7eb39` passed `frontend` and `frontend-e2e` (run 48115522191),
but on the old premise and without the review fixes. By the rule of section 14 the gate stays
**CONDITIONAL PASS** until a CI run of the combined branch passes `frontend` and `frontend-e2e`.

**Not verified here.** A CI run of this branch; the dashboard image built from the committed
`frontend/Dockerfile` (local substitute, section 14); `deploy/egress/verify-egress.sh` on this tree
(section 14's Docker-in-Docker run predates the review; the review changed no firewall rule);
WebKit (Q-F08, F.9).

## 16. Addendum (2026-12-10): CI evidence for M.7 and M.8, gate PASS

Sections 14 and 15 left one condition: a CI run of the combined branch must pass the `frontend` and
`frontend-e2e` jobs. PR #53 (steps F.1 to F.3 with the review fixes of section 15) has since merged,
together with steps F.4 to F.7. This addendum records the first CI evidence on `main` that satisfies
that condition; sections 1 to 15 are unchanged.

| Field | Value |
|---|---|
| Commit | `main` at `576a5a3caa90650b89b71442e50afc2caca16ae5` (`576a5a3`, the merge of PR #76) |
| CI run | [48603469754](https://github.com/Lord-Lava/hookrelay/actions/runs/48603469754) (`push`, attempt 1, 2026-12-10, 17:23 to 17:36 UTC): all 19 jobs succeeded, `build` included; the only run on that commit |
| Evidence read | The run's artifacts `frontend-e2e-reports-chromium`, `frontend-e2e-reports-firefox` (JUnit XML of both phases) and `junit-xml-shard-3`, and the `frontend` job's log, downloaded with `gh run download` and `gh run view --log` on 2026-12-10 |

**M.1, re-confirmed on this commit.** `junit-xml-shard-3` shows `ConsoleKeycloakE2ETest` 13 of 13
passed (0 failures, errors or skips), in addition to CI run 47678878411 of section 9.

**M.7: the Playwright sign-in journey, in CI.** Job `frontend-e2e` ran once per browser against the
real Keycloak 26.8.2 image the `images` job built.
- Main phase: 66 of 66 tests in Chromium and 66 of 66 in Firefox, with 0 failures, 0 errors and
  0 skipped.
- Backend-401 phase: 1 of 1 in each browser
  (`givenBackend401AfterFreshLogin_whenPageRequested_thenErrorPageAndNoRedirectLoop`).
- **The sign-in journey test**, `givenTestUser_whenSigningIn_thenOrganizationsOrOnboardingShown`
  (`e2e/organizations.spec.ts`), passed in both browsers. It is the successor of section 14's
  `givenTestUser_whenSigningInToAuthCheck_thenAuthenticatedPlaceholderShown`: step F.4 removed the
  `/auth-check` fixture and replaced that test with this one. Section 14's
  `givenAuthCheckDashboardPage_whenHeadersInspected…` likewise became
  `givenProtectedDashboardPage_whenHeadersInspected_thenCspNonceFrameAncestorsNoneNoStoreAndReferrerPolicySameOrigin`,
  which also passed in both browsers.
- Every signed-in test signs in through Keycloak's own pages (`signIn` in `e2e/support.ts`); no
  session is injected. The sign-in tests of `e2e/auth.spec.ts` all passed in both browsers:
  - `givenSignedIn_whenSignOut_thenLandsOnSignedOutWithoutKeycloakError`
  - `givenJavaScriptDisabled_whenSignOutFormSubmitted_thenSignedOut`
  - `givenSignedIn_whenCookiesInspected_thenSessionCookieHttpOnlySecureLaxHostPrefixed`
  - `givenSignedIn_whenStorageInspected_thenNoTokenInLocalStorageSessionStorageOrDocumentCookie`
  - `givenSignedOut_whenBackNavigation_thenRedirectedToLogin`
  - `givenCallbackCompleted_whenCaddyAccessLogRead_thenNoCodeOrStateValue`

**M.8: the BFF's CSRF and session-fixation tests, in CI.**
- Job `frontend`'s unit tests: 806 of 806 in 121 suites, with 0 failures, 0 cancelled, 0 skipped and
  0 todo. **Every test that section 13's T5 tables name passed**: 11 named tests and four ID-token
  rejection cases for signature, audience, issuer and expiry, 15 in all. Each passed in the job's
  log. Section 13's tables cover:
  - the exact Origin check in `proxy.ts`, which also covers Server Actions;
  - the sign-out handler's repeated check (`origin.test.ts`; its seven tests all passed:
    `givenMissingOrigin_whenAsserted_thenForbidden`, `givenNullOrigin_whenAsserted_thenForbidden`,
    `givenForeignOrigin_whenAsserted_thenForbidden`, `givenSameSiteSiblingOrigin_whenAsserted_thenForbidden`,
    `givenSameOriginButCrossSiteFetchMetadata_whenAsserted_thenForbidden`,
    `givenSameOrigin_whenAsserted_thenAllowed`, `givenSameOriginWithoutFetchMetadata_whenAsserted_thenAllowed`);
  - login CSRF and code injection (`oidc-flow.test.ts`);
  - session fixation, `givenExistingSessionCookie_whenLoginCompletes_thenOldSessionDeletedAndNewIdIssued`;
  - logout CSRF through `/auth/session-ended` (`session-ended.test.ts`).
- The same job's standalone built-server check passed 7 of 7. That includes section 15's matcher
  fix, `givenLookalikesOfExcludedPaths_whenRequested_thenProxyHeadersAndOriginCheckApply`.
- In `frontend-e2e`, both browsers passed the browser-level proofs of section 15:
  - `givenPlantedSessionCookie_whenSignInCompletes_thenCookieValueChanged` (fixation)
  - `givenSameSiteForeignOriginForm_whenPostingLogout_thenSessionCookieSentButForbiddenAndStillSignedIn`
  - `givenCrossSiteOriginForm_whenPostingLogout_thenNoSessionCookieAndForbiddenAndStillSignedIn`

**Items of sections 10, 11, 14 and 15 that this run closes.**
- **A CI run of the dashboard.** The `frontend` and `frontend-e2e` jobs above.
- **Container images built and scanned in CI.**
  - `images` ran `docker build backend` and built the dashboard image from the committed
    `frontend/Dockerfile`; `frontend-e2e` and `image-scans` loaded it by its recorded image ID.
  - `image-scans` ran the Trivy gates of the application, Keycloak, PostgreSQL and dashboard
    images, and succeeded.
  - `dependencies` ran OWASP Dependency-Check, and succeeded.
- **The BFF half of threat T5** (section 5, criterion M.2). It is proved in CI by section 13's
  tables above, so M.2 holds without exception. Section 11's open item, "T5's owner and due date are
  proposed", is moot: T5 now maps to passing tests, not to an accepted risk.
- **Game-day scenario G-A3.** Its dependency, the dashboard with BFF sessions (F.2 and F.3), is on
  `main`. It is not yet deployed; the scenario runs in R9.2.

**Gate.** Criteria M.1 to M.9 all hold:
- M.1 in CI run 47678878411 (section 9), re-confirmed on this commit above;
- M.2 without exception, as above;
- M.3 to M.6 as recorded in section 9;
- M.7 and M.8 in CI run 48603469754;
- M.9 by section 12's APPROVE, and for this addendum by the independent review recorded below.

By the plan's rule (`docs/AUTH_PLAN.md` A.9 M: PASS when criteria 1 to 9 hold), the Phase A gate is
**PASS** as of `576a5a3`. Step R9.2's precondition that M.7 and M.8 pass before the game day is met.

**Not verified here.**
- `deploy/egress/verify-egress.sh` on the beta host for a release that ships the dashboard. No such
  release has been deployed; it runs at that deployment and again in R9.2.
- WebKit (Q-F08, F.9).
- Still open from section 10:
  - Keycloak's lockout duration and reset (T1);
  - Keycloak's memory under load (the soak is A.1's; G-A4 repeats it in R9.2);
  - the OIDC userinfo lookup for two tokens of the same second.
- The identity scenarios S-A1 to S-A5 and G-A1 to G-A4 (Phase 9, section 8).

**Independent review of this addendum (criterion M.9).** The first draft was reviewed on 2026-12-10 (UTC)
by a reviewer who wrote none of it. The reviewer re-checked every number against run 48603469754's
artifacts and logs, and the commit's code. Verdict: no Blocker, and the PASS decision is supported
by the evidence. Its findings are all addressed above:
- **1 High:** the renamed sign-in journey test was not named.
- **4 Medium:**
  - "every test signs in" was too broad;
  - only a subset of T5's tests was named;
  - a "deployed dashboard" was claimed;
  - M.9 rested on older evidence, with section 11's T5 item left open.
- **4 Low:**
  - the README's dashboard sign-in row was stale;
  - M.1 cited only the PR #48 run;
  - section 10's remaining gaps were missing;
  - one punctuation slip.

Re-reviewed on the final text of this addendum on 2026-12-10 (UTC) by the same independent reviewer, who confirmed every finding above fixed and re-checked the new claims against the same artifacts: **APPROVE**. Its three remaining wording corrections (the count of T5 tests, the UTC review date and this verdict line) are applied here; they change no evidence and no gate decision.

## 17. Addendum (2026-12-12): G-A3 expectation amended (maintainer decision)

While preparing R9.2 ([staging-game-day.md, section 2](../operations/staging-game-day.md#2-pre-registered-decisions),
decision P8) the G-A3 row of section 8 was found to contradict the dashboard's design: the
client-secret rotation of [keycloak-operations.md](../runbooks/keycloak-operations.md#client-secret-rotation)
ends with `deploy.sh --recreate-frontend`, and the dashboard keeps its sessions in memory on purpose
(ADR-037, decision D-F06 of [FRONTEND_PLAN.md](../FRONTEND_PLAN.md)), so every dashboard session ends
at the recreate. On 2026-12-12 the maintainer decided that this is the intended behaviour and that
G-A3 is judged as: **re-sign-in without a password prompt, a clean redirect, and the Keycloak session
intact**. The row of section 8 carries the amended text and the former wording. No test, gate result
or criterion M.1 to M.9 of this record changes.
