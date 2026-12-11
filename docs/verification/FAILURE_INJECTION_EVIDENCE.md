# Failure-injection evidence (remediation step R9.1, Gate B input)

Step R9.1 of [`PRODUCTION_REMEDIATION_MASTER_PLAN.md`](../PRODUCTION_REMEDIATION_MASTER_PLAN.md)
executes every scenario of audit Appendix A ([`PRODUCTION_READINESS_AUDIT.md`](../PRODUCTION_READINESS_AUDIT.md))
as an automated test, plus the identity scenarios S-A1 to S-A5 that Phase A handed to Phase 9
([`phase-a-identity.md`](phase-a-identity.md) section 8), proves with six kill checks that the key
regression tests can fail, and records the results for Gate B. This record follows
[`VERIFICATION_POLICY.md`](../VERIFICATION_POLICY.md): every result names the test or command that
produced it, and everything that did not run is listed under [NOT VERIFIED](#11-not-verified). It is
never rewritten after merge; corrections are dated addenda.

**Gate B: not passed (FAIL by the plan's rule).** Every row has an executed test, but rows 5 and 9
are blocked by two product defects found here (R9.1-D1 and R9.1-D2, section 5) and no fix pull
request under their owning steps is open yet. Section 10 gives the assessment per criterion.

## 1. Record

| Field | Value |
|---|---|
| Step | R9.1, branch `remediation/R9.1-failure-injection-suite` |
| Integration commit | `321988f135183b2108231531c0c26c5a0b893407` (`321988f1`, `main`: Phases 0 to 8, Phase A, dashboard F.1 to F.9, the billing documents, the CI work and Node.js 26.15.0 merged) |
| What ran | that commit's production code unchanged, with this pull request's test and documentation changes applied (`git diff --stat origin/main...HEAD` lists only `backend/src/test/**`, `docs/**` and `backend/test-shards.txt`; section 2) |
| Date | 2026-12-10 and 2026-12-11 (UTC) |
| Environment | macOS 27.2.1 (Darwin 27.2.0, arm64); OpenJDK 25.0.2 (Homebrew build; CI uses the baseline's Temurin 25.0.5+8); Gradle 9.9.3 (the committed Wrapper, `--no-build-cache`, a Gradle daemon; the plan writes the commands with `--no-daemon`); Docker Engine 29.9.3 (Docker Desktop, linux/arm64); Python 3.14.7 |
| Images | `postgres:18.7-alpine` and `rabbitmq:4.4.1-management` of `SharedContainers`; Keycloak `hookrelay-keycloak-test:d2aa1a98f8034160`, built by `KeycloakTestContainer` from `deploy/keycloak/Dockerfile` (`quay.io/keycloak/keycloak:26.8.2@sha256:7e66a96e4739239070aeaf72e4c5decf0f7f682cfc725b9f7ea2b336eaba38b3`) |
| Concurrent load | another session ran the dashboard end-to-end Compose stack (`hookrelay-dashboard-e2e-*`, with its own Keycloak, PostgreSQL and RabbitMQ) on the same Docker daemon during the stability runs and the final `clean check`; section 8 records the one run it may have disturbed |
| CI run | none yet: the branch is not pushed. Add the Verify run URL here, as a dated addendum, when CI has run this pull request |

## 2. Commands and results

Gradle commands ran from `backend/`, the other commands from the repository root.

| Command | Exit | Result |
|---|---|---|
| `./gradlew clean check` on `321988f1` before any change (task F.1 pre-flight) | 0 | `test`: 209 JUnit XML files, 4,129 tests, 0 failures, 0 errors, 0 skipped; `e2eTest`: 13 files, 43 tests, 0 failures, 0 errors, 0 skipped; `BUILD SUCCESSFUL in 13m 5s` |
| `./gradlew spotlessApply spotlessCheck` | 0 | `BUILD SUCCESSFUL` |
| `./gradlew clean check bootJar` (final, test code as committed) | 0 | `test`: 216 files, 4,144 tests, 0 failures, 0 errors, 0 skipped (15 more: the seven `test` classes of `com.hookrelay.resilience`); `e2eTest`: 16 files, 49 tests, 0 failures, 0 errors, 0 skipped (6 more: the three identity classes); `spotlessCheck` and `verifyImportHygiene` passed; boot jar built; `BUILD SUCCESSFUL in 15m 4s`. Counts summed from `backend/build/test-results/<task>/TEST-*.xml` |
| `./gradlew test --tests 'com.hookrelay.resilience.*' e2eTest --tests 'com.hookrelay.resilience.*' --rerun-tasks`, fifteen times | see section 8 | five series of three runs; the last series 3 of 3 green on the final test code |
| `./gradlew test --tests '<regression test>'` in a scratch worktree, seven times | 1 six times, 0 once | the kill checks of section 7 |
| `grep -rn "mock(\|Thread.sleep" backend/src/test/java/com/hookrelay/resilience/` | 1 | no output (criteria 6 and 7) |
| `grep -rn -A1 "@Test" backend/src/test/java/com/hookrelay/resilience/ \| grep "void " \| grep -v "void given"` | 1 | no output (criterion 8). The grep sees only test methods whose `void` and name share a line; a parse of every `@Test` method of the package (21) confirmed each name is `given…_when…_then…` |
| `python3 scripts/check-test-shards.py` | 0 | `testShard1`: 12 classes, `testShard2`: 21, `testShard3`: 181; `e2eTest`: 14 e2e-only classes; every one of the 214 other test classes in exactly one shard |
| `PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s scripts -p 'test_*.py'` | 0 | 962 tests, `OK` |
| `python3 scripts/check-docs-placeholders.py` | 0 | every documentation check passed (with this record in place) |
| `python3 scripts/check-azure-host.py`, `check-beta-host.py`, `check-config-hygiene.py`, `check-dependency-records.py`, `check-frontend.py`, `check-image-pins.py`, `check-keycloak-realm.py`, `check-runbooks.py`, `check-stack-versions.py`, `check-suppression-expiry.py` | 0 | every check passed |
| `git diff --stat origin/main...HEAD` | 0 | only `backend/src/test/java/com/hookrelay/resilience/` (12 files: 10 test classes, 2 package-private helpers), `backend/src/test/java/com/hookrelay/testsupport/` (`Tags.java`, `containers/ContainerPause.java`, `containers/BrokerConnections.java`, `keycloak/KeycloakSessions.java`, `keycloak/DelayedJwksProxy.java`), `backend/test-shards.txt`, `docs/testing.md` and this record. `backend/test-shards.txt` is outside the plan's allowed paths (criterion 5): it assigns the seven new `test` classes to shards 1 and 2, which the CI shard balance needs; unassigned they would run in shard 3 |

`scripts/check-frontend-sbom.py` was not run: it takes the dashboard image's SBOM, which only the CI
`images` job produces, and this change touches neither the dashboard nor an image.

## 3. Scenario matrix

Infra: PG = real PostgreSQL (`SharedContainers`), RMQ = real RabbitMQ, TLS = the loopback
`TlsReceiver`, HTTP = `@SpringBootTest(RANDOM_PORT)`, DOCKER = `docker pause` or `docker stop`
of a container, KC = the real Keycloak test container, "unit" = no infrastructure. "new" marks a test written in this step
(package `com.hookrelay.resilience`, `@Tag(Tags.FAILURE_INJECTION)`); otherwise the owning step
of an existing test. Result, the number of JUnit cases (parameterized tests count each case)
and duration are read from the JUnit XML of the final `clean check` run (section 2); the XML path
is relative to the repository root.

| Row | Scenario | Test (owner) | Infra | Gradle task | Result (cases) | Duration | JUnit XML |
|---|---|---|---|---|---|---|---|
| 1 | Crash before outbox publication | `PublisherCrashFailureInjectionTest#givenBatchClaimedByCrashedOwner_whenLeaseExpires_thenOtherOwnerPublishesAndStaleMarkPublishedIsFenced` (new) | PG+RMQ | test | passed (1) | 0.28 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.PublisherCrashFailureInjectionTest.xml` |
| 1 | Crash before outbox publication | `OutboxIntegrationTest#givenExpiredInFlightLease_whenRecoverExpiredLeases_thenRowPendingWithLeaseExpiredReasonAndClaimable` (R5.1a) | PG+RMQ | test | passed (1) | 0.01 s | `backend/build/test-results/test/TEST-com.hookrelay.outbox.OutboxIntegrationTest.xml` |
| 1 | Crash before outbox publication | `OutboxStoreIntegrationTest#givenLeaseStolenForOneRow_whenMarkPublishedBatch_thenOnlyOwnedRowsPublishedAndLossReported` (R5.1a) | PG | test | passed (1) | 0.56 s | `backend/build/test-results/test/TEST-com.hookrelay.outbox.OutboxStoreIntegrationTest.xml` |
| 2 | Crash after broker accept, before mark | `PublisherCrashFailureInjectionTest#givenConfirmedMessageNeverMarked_whenLeaseExpiresAndRepublished_thenQueueHoldsTwoCopiesAndConsumerMaterializesOneDelivery` (new) | PG+RMQ | test | passed (1) | 0.28 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.PublisherCrashFailureInjectionTest.xml` |
| 2 | Crash after broker accept, before mark | `FanoutIntegrationTest#publisherAndConcurrentConsumersMaterializeOnlyOneInitialDelivery` (main) | PG+RMQ | test | passed (1) | 0.29 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.messaging.FanoutIntegrationTest.xml` |
| 3 | Duplicate RabbitMQ delivery | `FanoutIntegrationTest#zeroRecipientCommitRemainsFinalOnBrokerRedelivery` (main) | PG+RMQ | test | passed (1) | 0.38 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.messaging.FanoutIntegrationTest.xml` |
| 3 | Duplicate RabbitMQ delivery | `FanoutIntegrationTest#committedFanoutSurvivesChannelCrashBeforeAcknowledgement` (main) | PG+RMQ | test | passed (1) | 0.39 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.messaging.FanoutIntegrationTest.xml` |
| 4 | Consumer crash during fan-out | `ConsumerCrashFailureInjectionTest#givenListenerConnectionLostAfterCommitBeforeAck_whenListenerRecovers_thenRedeliveryIsCountedDuplicateAndNoDeliveryIsLost` (new) | PG+RMQ | test | passed (1) | 1.50 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.ConsumerCrashFailureInjectionTest.xml` |
| 4 | Consumer crash during fan-out | `FanoutIntegrationTest#failedMaterializationRollsBackDeliveriesCyclesAndMarker` (main) | PG | test | passed (1) | 0.03 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.messaging.FanoutIntegrationTest.xml` |
| 4 | Consumer crash during fan-out | `FanoutIntegrationTest#acknowledgementObservesCommitOnIndependentConnection` (main) | PG+RMQ | test | passed (1) | 0.40 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.messaging.FanoutIntegrationTest.xml` |
| 5 | DB outage during fan-out | `DatabaseOutageFailureInjectionTest#givenPostgresPaused_whenNotificationArrives_thenNothingRejectedOrLostAndFannedOutOnceAfterUnpause` (new) | PG+RMQ+DOCKER | test | passed (1) | 0.56 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.DatabaseOutageFailureInjectionTest.xml` |
| 5 | DB outage during fan-out | `FanoutIntegrationTest#givenDatabaseUnreachable_whenOnMessage_thenConsumerPausesAndMessageStaysUnacked` (R5.5) | RMQ, closed database port | test | passed (1) | 0.35 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.messaging.FanoutIntegrationTest.xml` |
| 5 | DB outage during fan-out | `FanoutIntegrationTest#givenEventRowLockHeldBeyondLockTimeout_whenOnMessage_thenRequeuedWithoutPausingAndProcessedAfterRelease` (R5.5) | PG+RMQ | test | passed (1) | 2.56 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.messaging.FanoutIntegrationTest.xml` |
| 6 | Worker crash before HTTP | `CrashAndFencingWindowsIntegrationTest#givenClaimWithoutStart_whenLeaseExpiresAndOtherInstanceRecovers_thenNoAttemptConsumedAndDeliveredOnce` (R3.5) | PG+TLS | e2eTest | passed (1) | 2.56 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.delivery.execution.CrashAndFencingWindowsIntegrationTest.xml` |
| 6 | Worker crash before HTTP | `DeliveryStoreIntegrationTest#abandonedClaimBeforeStartConsumesNoAttempt` (main) | PG | test | passed (1) | 0.46 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.repository.DeliveryStoreIntegrationTest.xml` |
| 6 | Worker crash before HTTP | `DeliveryStoreIntegrationTest#expiredWorkerCannotStartOrCompleteAndRecoveryFencesItsToken` (main) | PG | test | passed (1) | 0.59 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.repository.DeliveryStoreIntegrationTest.xml` |
| 7 | Worker crash after HTTP, before persistence | `CrashAndFencingWindowsIntegrationTest#givenCrashAfterHttpBeforeFinish_whenOtherInstanceRecoversAndRedelivers_thenExactlyOneDuplicateAndUnknownAttemptRecorded` (R3.5) | PG+TLS | e2eTest | passed (1) | 1.50 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.delivery.execution.CrashAndFencingWindowsIntegrationTest.xml` |
| 8 | Lease expiry during slow request | `CrashAndFencingWindowsIntegrationTest#givenLeaseExpiredDuringBlockedRequest_whenStaleWorkerFinishes_thenResultFencedAndSecondInstanceOutcomeKept` (R3.5) | PG+TLS | e2eTest | passed (1) | 2.55 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.delivery.execution.CrashAndFencingWindowsIntegrationTest.xml` |
| 8 | Lease expiry during slow request | `TotalDeadlineIntegrationTest#givenSlowDripReceiver_whenDispatched_thenAttemptSucceededWithTotalDeadlineExceededWithinBudget` (R3.5) | PG+TLS | e2eTest | passed (1) | 3.53 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.delivery.execution.TotalDeadlineIntegrationTest.xml` |
| 8 | Lease expiry during slow request | `TotalDeadlineIntegrationTest#givenReceiverNeverSendsStatus_whenDispatched_thenRetryScheduledWithTotalDeadlineExceeded` (R3.5) | PG+TLS | e2eTest | passed (1) | 3.47 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.delivery.execution.TotalDeadlineIntegrationTest.xml` |
| 8 | Lease expiry during slow request | `SsrfSafeWebhookTransportDeadlineIntegrationTest#givenSlowDripBody_whenSend_thenAbortedWithinTotalTimeoutPlusGrace` (R3.1) | TLS | test | passed (1) | 3.01 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.transport.SsrfSafeWebhookTransportDeadlineIntegrationTest.xml` |
| 8 | Lease expiry during slow request | `DispatcherEnabledContextIntegrationTest#givenLeaseBelowAttemptBudgetPlusPreparationMargin_whenContextStarts_thenFailsFast` (R3.1) | PG+RMQ | test | passed (2) | 2.76 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.application.DispatcherEnabledContextIntegrationTest.xml` |
| 8 | Lease expiry during slow request | `DeliveryTimingInvariantsTest#givenTransportTimeouts_whenAttemptBudget_thenConnectPlusHandshakePlusTotalPlusMargin` (R3.1) | unit | test | passed (1) | 0.00 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.application.DeliveryTimingInvariantsTest.xml` |
| 9 | HTTP 429 | `DeliveryOutcomeFailureInjectionTest#givenReceiverAnswers429WithRetryAfter_whenEventDelivered_thenRetryScheduledByRetryAfterNotBySchedule` (new) | PG+RMQ+TLS | test | passed (1) | 0.22 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.DeliveryOutcomeFailureInjectionTest.xml` |
| 9 | HTTP 429 | `SsrfSafeWebhookTransportTlsIntegrationTest#givenRetryAfterLongMaxOn429_whenSend_thenStatus429AndRetryAtClampedTo24Hours` (R2.2) | TLS | test | passed (1) | 0.01 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.transport.SsrfSafeWebhookTransportTlsIntegrationTest.xml` |
| 9 | HTTP 429 | `RetryAfterParserTest#givenRfc1123FutureDate_whenParsed_thenInstant` (R2.2) | unit | test | passed (1) | 0.00 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.transport.RetryAfterParserTest.xml` |
| 9 | HTTP 429 | `RetryAfterParserTest#givenRfc1123DateBeyondBound_whenParsed_thenClampedTo24Hours` (R2.2) | unit | test | passed (1) | 0.00 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.transport.RetryAfterParserTest.xml` |
| 9 | HTTP 429 | `DeliveryWorkerIntegrationTest#givenHttp429ThenHttp200_whenProcess_thenRetriesAndDelivers` (main) | PG, mocked transport | test | passed (1) | 0.61 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.application.DeliveryWorkerIntegrationTest.xml` |
| 10 | HTTP 500 | `DeliveryOutcomeFailureInjectionTest#givenReceiverAnswers500Once_whenEventDelivered_thenRetriedAsHttp5xxAndDelivered` (new) | PG+RMQ+TLS | test | passed (1) | 0.23 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.DeliveryOutcomeFailureInjectionTest.xml` |
| 10 | HTTP 500 | `EndToEndDeliveryIntegrationTest#givenReceiverReturning503Once_whenEventIngested_thenRetryScheduledWithHttp5xxThenDelivered` (R1.4) | PG+RMQ+TLS+HTTP | e2eTest | passed (1) | 1.08 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.delivery.EndToEndDeliveryIntegrationTest.xml` |
| 11 | Permanent HTTP 400 | `DeliveryOutcomeFailureInjectionTest#givenReceiverAnswers400_whenEventDelivered_thenDeadLetteredAsHttp4xxAfterOneAttempt` (new) | PG+RMQ+TLS | test | passed (1) | 0.33 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.DeliveryOutcomeFailureInjectionTest.xml` |
| 11 | Permanent HTTP 400 | `EndToEndDeliveryIntegrationTest#givenReceiverReturning410_whenEventIngested_thenDeadLetteredWithHttp4xxAfterExactlyOneAttempt` (R1.4) | PG+RMQ+TLS+HTTP | e2eTest | passed (1) | 0.22 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.delivery.EndToEndDeliveryIntegrationTest.xml` |
| 12 | DNS rebinding | `DnsRebindingFailureInjectionTest#givenNameRebindsToMetadataAfterFirstAnswer_whenSend_thenOneLookupAndOnlyTheValidatedAddressReceivesTheRequest` (new) | TLS | test | passed (1) | 0.01 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.DnsRebindingFailureInjectionTest.xml` |
| 12 | DNS rebinding | `DnsRebindingFailureInjectionTest#givenNameRebindsToMetadataAfterRegistration_whenSend_thenRejectedPermanentlyBeforeAnyConnection` (new) | TLS | test | passed (1) | 0.01 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.DnsRebindingFailureInjectionTest.xml` |
| 12 | DNS rebinding | `SsrfSafeWebhookTransportTlsIntegrationTest#givenReceiver_whenSend_thenSniAndHostHeaderAreOriginalHostnameAndSocketPeerIsResolvedAddress` (R1.2) | TLS | test | passed (1) | 0.01 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.transport.SsrfSafeWebhookTransportTlsIntegrationTest.xml` |
| 13 | TLS hostname mismatch | `DeliveryOutcomeFailureInjectionTest#givenCertificateNotNamingEndpointHost_whenEventDelivered_thenDeadLetteredAsTlsFailureWithNothingReceived` (new) | PG+RMQ+TLS | test | passed (1) | 0.26 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.DeliveryOutcomeFailureInjectionTest.xml` |
| 13 | TLS hostname mismatch | `SsrfSafeWebhookTransportTlsIntegrationTest#givenValidCertificateForOriginalHost_whenSendToPinnedIp_thenReturns2xx` (R1.2) | TLS | test | passed (1) | 0.01 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.transport.SsrfSafeWebhookTransportTlsIntegrationTest.xml` |
| 13 | TLS hostname mismatch | `SsrfSafeWebhookTransportTlsIntegrationTest#givenCertificateForOtherHost_whenSend_thenTlsFailurePermanentAndNoRequestLineReceived` (R1.2) | TLS | test | passed (1) | 0.01 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.transport.SsrfSafeWebhookTransportTlsIntegrationTest.xml` |
| 14 | Signing-secret rotation | `DeliveryOutcomeFailureInjectionTest#givenSigningSecretRotatedAfterDeadLetter_whenReplayed_thenReplaySignedWithNewSecretOnly` (new) | PG+RMQ+TLS | test | passed (1) | 0.55 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.DeliveryOutcomeFailureInjectionTest.xml` |
| 14 | Signing-secret rotation | `EndpointControllerIntegrationTest#rotateSecretOldSecretNoLongerDecrypts` (main) | PG | test | passed (1) | 0.01 s | `backend/build/test-results/test/TEST-com.hookrelay.endpoint.api.EndpointControllerIntegrationTest.xml` |
| 14 | Signing-secret rotation | `SigningSecretReencryptionServiceIntegrationTest#givenFormatTwoRowUnderOldKey_whenReencryptPending_thenCurrentKeyAndSamePlaintext` (R2.3) | PG | test | passed (1) | 0.05 s | `backend/build/test-results/test/TEST-com.hookrelay.endpoint.application.SigningSecretReencryptionServiceIntegrationTest.xml` |
| 14 | Signing-secret rotation | `EndToEndDeliveryIntegrationTest#givenTwoDeliveriesToDifferentEndpoints_whenProcessed_thenEachBodyIsSignedWithItsOwnSecret` (R1.4) | PG+RMQ+TLS+HTTP | e2eTest | passed (1) | 0.24 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.delivery.EndToEndDeliveryIntegrationTest.xml` |
| 15 | Endpoint deletion during active delivery | `EndpointDeletionIntegrationTest#givenEndpointDeletedWhileAttemptInFlight_whenFinishAttemptRetryable_thenDeliveryCancelledAndRealOutcomeRecorded` (R4.4) | PG | test | passed (1) | 0.04 s | `backend/build/test-results/test/TEST-com.hookrelay.endpoint.application.EndpointDeletionIntegrationTest.xml` |
| 15 | Endpoint deletion during active delivery | `EndpointDeletionIntegrationTest#givenEndpointDeletedWhileAttemptInFlight_whenFinishAttemptSucceeds_thenDelivered` (R4.4) | PG | test | passed (1) | 0.03 s | `backend/build/test-results/test/TEST-com.hookrelay.endpoint.application.EndpointDeletionIntegrationTest.xml` |
| 15 | Endpoint deletion during active delivery | `EndpointDeletionIntegrationTest#givenQueuedDeliveries_whenDeleteEndpoint_thenPendingAndRetryScheduledCancelledWithEndpointDeletedAndCyclesClosed` (R4.4) | PG | test | passed (1) | 0.05 s | `backend/build/test-results/test/TEST-com.hookrelay.endpoint.application.EndpointDeletionIntegrationTest.xml` |
| 15 | Endpoint deletion during active delivery | `EndpointDeletionLockOrderIntegrationTest#givenClaimTransactionHoldsEndpointControlRow_whenDeleteEndpoint_thenDeleteWaitsThenCompletesWithoutDeadlock` (R4.4) | PG | test | passed (1) | 0.57 s | `backend/build/test-results/test/TEST-com.hookrelay.endpoint.application.EndpointDeletionLockOrderIntegrationTest.xml` |
| 15 | Endpoint deletion during active delivery | `DeliveryStoreIntegrationTest#cancellationWinsOverLateCompletionAndRetainsDeletedEndpointHistory` (main) | PG | test | passed (1) | 0.47 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.repository.DeliveryStoreIntegrationTest.xml` |
| 16 | Duplicate concurrent replay | `DeliveryReplayIntegrationTest#givenEightConcurrentReplaysWithSameKey_whenRaced_thenOneCycleOneAuditRowAndConsistentResponses` (R4.3) | PG | test | passed (1) | 0.10 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.application.DeliveryReplayIntegrationTest.xml` |
| 16 | Duplicate concurrent replay | `DeliveryReplayIntegrationTest#givenEightConcurrentReplaysWithDistinctKeys_whenRaced_thenOneSucceedsAndOthersConflict409` (R4.3) | PG | test | passed (1) | 0.10 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.application.DeliveryReplayIntegrationTest.xml` |
| 17 | Retry horizon expiration | `DeliveryStoreIntegrationTest#givenEnabledDisabledAndDeletedEndpointsPastDeadline_whenExpireHorizons_thenReasonsDistinct` (R3.3) | PG | test | passed (4) | 1.97 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.repository.DeliveryStoreIntegrationTest.xml` |
| 17 | Retry horizon expiration | `DeliveryStoreIntegrationTest#retryHorizonExceededDeadLettersWithoutAttempt` (main) | PG | test | passed (1) | 0.46 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.repository.DeliveryStoreIntegrationTest.xml` |
| 17 | Retry horizon expiration | `DeliveryStoreIntegrationTest#expiresDisabledPendingWorkWithoutInventingAttempts` (main) | PG | test | passed (1) | 0.52 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.repository.DeliveryStoreIntegrationTest.xml` |
| 18 | Restart during retry backoff | `RestartDuringBackoffFailureInjectionTest#givenRetryScheduledDelivery_whenDispatcherStoppedAndRestarted_thenDeliveredOnceDueAndNotBefore` (new) | PG+RMQ+TLS | test | passed (1) | 2.54 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.RestartDuringBackoffFailureInjectionTest.xml` |
| 18 | Restart during retry backoff | `DeliveryStoreIntegrationTest#retryableFailureReschedulesAndRestartRecoveryResumes` (main) | PG | test | passed (1) | 0.53 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.repository.DeliveryStoreIntegrationTest.xml` |
| 19 | DB connection exhaustion | `PoolExhaustionHttpIntegrationTest#givenPoolExhaustedDuringAuthentication_whenRequest_then503WithRetryAfterProblem` (R3.4) | PG+HTTP | test | passed (1) | 0.27 s | `backend/build/test-results/test/TEST-com.hookrelay.http.PoolExhaustionHttpIntegrationTest.xml` |
| 19 | DB connection exhaustion | `PoolExhaustionHttpIntegrationTest#givenPoolReleasedAfterExhaustion_whenSameRequestRetried_thenAccepted` (R3.4) | PG+HTTP | test | passed (1) | 0.53 s | `backend/build/test-results/test/TEST-com.hookrelay.http.PoolExhaustionHttpIntegrationTest.xml` |
| 19 | DB connection exhaustion | `PoolExhaustionHttpIntegrationTest#givenPoolExhausted_whenCallingEveryOperation_then503ServiceUnavailableDocumented` (R3.4) | PG+HTTP | test | passed (1) | 4.91 s | `backend/build/test-results/test/TEST-com.hookrelay.http.PoolExhaustionHttpIntegrationTest.xml` |
| 20 | RabbitMQ unavailability and recovery | `OutboxBrokerOutageFailureInjectionTest#givenBrokerPaused_whenPublishing_thenRowsReturnToPendingWithPublisherErrorAndNoneMarkedPublished` (new) | PG+RMQ+DOCKER | test | passed (1) | 2.05 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.OutboxBrokerOutageFailureInjectionTest.xml` |
| 20 | RabbitMQ unavailability and recovery | `OutboxBrokerOutageFailureInjectionTest#givenBrokerUnpaused_whenPublishing_thenBacklogDrainsAndEveryEventIsPublished` (new) | PG+RMQ+DOCKER | test | passed (1) | 3.08 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.OutboxBrokerOutageFailureInjectionTest.xml` |
| 20 | RabbitMQ unavailability and recovery | `OutboxBrokerOutageFailureInjectionTest#givenBrokerPausedDuringConsumption_whenUnpaused_thenConsumerResumesWithoutLoss` (new) | PG+RMQ+DOCKER | test | passed (1) | 1.94 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.OutboxBrokerOutageFailureInjectionTest.xml` |
| 20 | RabbitMQ unavailability and recovery | `OutboxIntegrationTest#givenBrokerPaused_whenBacklogFailsToPublish_thenAgeGrowsFromCreationOneWarnLineAndDrainedAfterResume` (R5.4b) | PG+RMQ+DOCKER | test | passed (1) | 2.15 s | `backend/build/test-results/test/TEST-com.hookrelay.outbox.OutboxIntegrationTest.xml` |
| 20 | RabbitMQ unavailability and recovery | `OutboxIntegrationTest#givenBrokerConnectionRefused_whenPublishPendingMessages_thenRowsReleasedWithSendFailedAndNoSecondBatchClaimed` (R5.1a) | PG, closed broker port | test | passed (1) | 0.07 s | `backend/build/test-results/test/TEST-com.hookrelay.outbox.OutboxIntegrationTest.xml` |
| S-A1 | Keycloak stopped | `KeycloakOutageFailureInjectionTest#givenKeycloakStopped_whenMachineAndConsoleRequestsContinue_thenMachineUnaffectedCachedKeysServeAndBackendRecoversWithoutRestart` (new) | KC+PG+RMQ+TLS+HTTP+DOCKER | e2eTest | passed (1) | 13.40 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.resilience.KeycloakOutageFailureInjectionTest.xml` |
| S-A2 | Keycloak's database connection lost | `KeycloakOutageFailureInjectionTest#givenKeycloakDatabaseRefused_whenSignInAttempted_thenSignInFailsCachedKeysServeAndSignInRecoversAfterReconnect` (new) | KC+PG+RMQ+TLS+HTTP | e2eTest | passed (1) | 0.64 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.resilience.KeycloakOutageFailureInjectionTest.xml` |
| S-A3 | JWKS endpoint slow (5 s) | `SlowJwksFailureInjectionTest#givenJwksAnswersFiveSecondsLate_whenUnknownKidRequestsArrive_thenEachFailsWithinTimeoutsFetchesStayRateLimitedAndOthersUnaffected` (new) | KC+PG+HTTP+stub | e2eTest | passed (1) | 2.20 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.resilience.SlowJwksFailureInjectionTest.xml` |
| S-A4 | Membership removed or role lowered mid-session | `ConsoleMembershipFailureInjectionTest#givenMemberRemovedMidSession_whenSameTokenUsed_then404AndOrganizationGoneFromMe` (new) | KC+PG+HTTP | e2eTest | passed (1) | 0.36 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.resilience.ConsoleMembershipFailureInjectionTest.xml` |
| S-A4 | Membership removed or role lowered mid-session | `ConsoleMembershipFailureInjectionTest#givenRoleLoweredMidSession_whenSameTokenUsed_then403InsufficientRoleAndReadsStillAllowed` (new) | KC+PG+HTTP | e2eTest | passed (1) | 0.31 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.resilience.ConsoleMembershipFailureInjectionTest.xml` |
| S-A5 | Organization deactivated during ingestion | `ConsoleMembershipFailureInjectionTest#givenOrganizationDeactivatedDuringIngestion_whenLoadContinues_thenAcceptedEventsDeliveredAndLaterRequestsRefused` (new) | KC+PG+RMQ+TLS+HTTP | e2eTest | passed (1) | 0.68 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.resilience.ConsoleMembershipFailureInjectionTest.xml` |

Row verdicts:

| Row | Verdict | Note |
|---|---|---|
| 1 to 4, 6 to 8, 10 to 20 | covered, passed | the infrastructure of the plan's matrix, with the tests named in the table |
| 5 | **blocked by defect R9.1-D1** | the safety half passes (no reject, no broker DLQ, no loss, exactly one fan-out after the outage); the plan's bound, a consumer pause within Hikari `connection-timeout` + 5 s, fails (section 5) |
| 9 | **blocked by defect R9.1-D2** | 429 is retryable and `Retry-After` replaces the schedule, but the retry is due 119 s after the receiver read the request when it asked for 120 s (section 5) |
| S-A1 to S-A5 | covered in process, passed | the differences from the staging procedure are in section 6, "In-process equivalents" |

Divergences between the plan's expected names and the tree (plan section C was written against
`main` `6c31087`):

- Row 1: `expiredZeroSecondLeaseBecomesClaimableAgain` no longer exists; R5.1a replaced it with
  `OutboxIntegrationTest#givenExpiredInFlightLease_…`. A crashed owner's late `markPublished` now
  returns the IDs it marked (an empty list) instead of throwing `IllegalStateException`.
- Row 4: the plan's "listener stopped after commit but before ack" is realised by closing the
  listener's broker connection while its fan-out transaction waits on a row lock, so the commit
  lands and the acknowledgement meets a closed channel; the test is named
  `givenListenerConnectionLostAfterCommitBeforeAck_…`. No stop/start hook in the harness can stop
  the production listener between its commit and its `basic.ack`.
- Row 5: `databaseLockFailurePausesAndRedeliversInsteadOfPoisoningMessage` was replaced in R5.5 by
  `givenEventRowLockHeldBeyondLockTimeout_…` (contention requeues without pausing).
- Row 7: R3.5 delivered the equivalent (`CrashAndFencingWindowsIntegrationTest#givenCrashAfterHttpBeforeFinish_…`),
  so no `WorkerCrashFailureInjectionTest` was written.
- Row 8: the startup invariant is `connect + handshake + total + 5 s` (the attempt budget) plus a
  preparation margin of the larger of 5 s and four Hikari connection waits, at most the lease
  (`DeliveryTimingInvariants`).
- Rows 10 and 11: the R1.4 end-to-end tests use 503 and 410; this step adds the literal 500 and
  400 through the whole engine.
- Row 14: `givenReplayAfterSigningSecretRotation_thenUsesNewSecret` does not exist on this tree;
  the new row 14 test verifies the receiver-side HMAC of the replay after a rotation.
- Row 16: the PR19 test was replaced by R4.3's two `givenEightConcurrentReplays…` tests.
- Row 19: the plan expected a new test with a pool of 2; R3.4's `PoolExhaustionHttpIntegrationTest`
  already covers the row (pool 10, the smallest the connection budget accepts, all ten connections
  held; 503 `application/problem+json` with `Retry-After`, then 202 after release), so no
  `ConnectionPoolExhaustionFailureInjectionTest` was written.
- Row 20: rows go back to `PENDING` with `last_error = 'confirm_timeout'` (a paused broker
  accepts the bytes and never confirms), not a text starting `publisher_`; R5.1a replaced those codes.

## 4. Duplicate counts (criterion 9)

At-least-once delivery produces duplicates; these are the numbers the tests asserted or logged
(the `R9.1 row <n>` lines in the JUnit XML's system output), not estimates.

| Row | Test | Count |
|---|---|---|
| 2 | `PublisherCrashFailureInjectionTest#givenConfirmedMessageNeverMarked_…` | 2 broker copies of one outbox row; 1 duplicate delivered to the fan-out consumer and counted `outcome=duplicate`; 1 fan-out, 1 delivery, 1 cycle (asserted) |
| 7 | `CrashAndFencingWindowsIntegrationTest#givenCrashAfterHttpBeforeFinish_…` (R3.5) | 2 requests with the same `webhook-id` at the receiver, so 1 duplicate send; attempts `UNKNOWN/LEASE_EXPIRED`, `SUCCEEDED/-` (asserted) |
| 20, publisher | `OutboxBrokerOutageFailureInjectionTest#givenBrokerUnpaused_…` | 10 rows; queue depth 20 after the outage; 10 duplicates: each row once from the send the paused broker accepted without a confirm, once from the republication (asserted: every row 1 or 2 times, 0 to 10 duplicates; logged 10 in every run of section 8) |
| 20, consumer | `OutboxBrokerOutageFailureInjectionTest#givenBrokerPausedDuringConsumption_…` | 100 events; 100 fan-outs created, 0 duplicates (logged in every run; the pause came after 6 to 8 messages had been handled, and the listener worked off its prefetched messages, 24 to 26 handled in all, during it) |
| 4 | `ConsumerCrashFailureInjectionTest#givenListenerConnectionLostAfterCommitBeforeAck_…` | 1 redelivery, counted `outcome=duplicate`; 1 fan-out, 1 delivery (asserted) |
| S-A5 | `ConsoleMembershipFailureInjectionTest#givenOrganizationDeactivatedDuringIngestion_…` | final `clean check`: 23 requests, 13 answered 202 and all 13 delivered, 10 answered 401, no 5xx (asserted in every run; the numbers vary with timing) |

## 5. Product defects found

Neither defect is fixed here (test-and-docs step). Both block Gate B until their fixes merge and
the rows are re-run.

### R9.1-D1: the fan-out consumer blocks without a bound on a database that stops answering (row 5)

- **Reproduction.** `DatabaseOutageFailureInjectionTest` in the plan's form (section G): with one
  notification queued, the shared PostgreSQL container is paused (`docker pause`), the context's
  `FanoutConsumer` is started, and the test polls for the consumer's pause (the log line
  `Fan-out paused; retrying consumer in` and `hookrelay.fanout.paused` = 1) for Hikari's
  `connection-timeout` (2 s) plus its `validation-timeout` (3 s) plus 5 s. Run twice on
  2026-12-10; both runs failed with
  `java.lang.AssertionError: fan-out consumer paused on the database outage not satisfied after PT10.0…S`.
  A thread dump taken at that moment showed the listener thread `RUNNABLE` in
  `java.net.Socket$SocketInputStream.read` under `org.postgresql.core.PGStream.receiveChar`,
  `PgConnection.getTransactionIsolation`, `DataSourceUtils.prepareConnectionForTransaction`,
  `DataSourceTransactionManager.doBegin`, `EventFanoutService.fanOut` and
  `FanoutConsumer.process`. `outcome=transient_failure` stayed 0; 205 ms after the unpause the
  delivery row existed.
- **Cause.** Hikari hands out a connection used within its 500 ms bypass window without
  validating it, and the PostgreSQL JDBC driver has no socket read timeout: `socketTimeout` is
  not set in `spring.datasource.url` or in Hikari's data-source properties. The fan-out
  transaction's 10 s timeout, `lock_timeout` and `statement_timeout` are enforced by the server, or
  by a cancel request that needs a new connection to the same server, so none of them ends the
  wait.
- **Impact.** While PostgreSQL does not answer (a frozen host, a storage stall, a network
  partition that leaves the TCP connection half open), every listener thread holding such a
  connection waits with no bound and no failure signal, and the consumer never pauses. Nothing is
  lost or rejected, and processing resumes when the server answers (the committed test proves
  that half). The same driver setting governs every other database path (outbox publisher,
  dispatcher, HTTP requests); only the fan-out consumer was measured.
- **Owning step.** No plan step covers JDBC client timeouts. Proposed: R3.4 (connection pool and
  timeout budget) for the driver setting, with R5.5 (fan-out pause scope, finding M-16) for the
  consumer's behaviour; the maintainer decides. The committed test asserts the safety half only;
  its Javadoc names this defect, and the bound is added back when the fix merges.

### R9.1-D2: `Retry-After` is honoured up to one second early (row 9)

- **Reproduction.** `DeliveryOutcomeFailureInjectionTest#givenReceiverAnswers429WithRetryAfter_…`:
  the receiver answers 429 with `Retry-After: 120` and the retry is due 119.000 s after the
  receiver read the request (logged in every run: `retry due 119000 ms after the request was
  received`). The test's first form asserted at least 119 s between the attempt's `completed_at`
  and `next_attempt_at` and failed twice:
  `Expecting actual: 1M58.999733S to be greater than or equal to: 1M59S` (then `1M58.999339S`).
- **Cause.** `SsrfSafeWebhookTransport` computes `retryAt` as the response's receipt plus the
  `Retry-After` seconds (RFC 9110 section 10.2.3); `DeliveryWorker.retryAfterSeconds` converts it
  back to whole seconds from a later `Instant.now()` with `Duration.getSeconds()`, which floors 120
  s minus a few milliseconds to 119, and `RetryScheduler.nextAttemptAt` adds those 119 s to that
  later clock. The retry is due before the time the receiver asked for.
- **Impact.** Low. A receiver that enforces its `Retry-After` strictly can answer 429 again,
  which spends an attempt of the cycle. AGENTS.md section 8.3 requires honouring valid `Retry-After`
  values.
- **Owning step.** R2.2 (`Retry-After` handling, finding H-10). The committed test's lower bound is
  `Retry-After` minus 1 s with a comment naming this defect; it tightens to `Retry-After` with the
  fix.

## 6. Other findings (not blocking)

| ID | Finding | Proposed owner |
|---|---|---|
| O1 | Row 4: when the fan-out commit's `basic.ack` meets a closed channel, the client throws `AlreadyClosedException` (a runtime exception), not the `IOException` that `FanoutConsumer.onMessage` handles. Neither `outcome=created` nor `outcome=acknowledgement_failure` is counted (the test logged `createdCounted=0 duplicates=1`), and the container's error handler logs `Fan-out container rejected an unhandled message failure` at ERROR. No delivery is lost: the redelivery is a duplicate. The created count under-reports by one per such crash | R5.5 / R6.1 |
| O2 | `DnsPinningIntegrationTest` lines 100 and 120 verify `never()` on the two-argument `execute(HttpHost, ClassicHttpRequest)`, while the transport calls the three-argument overload (`SsrfSafeWebhookTransport` line 425), so those two checks cannot fail (audit M-27 pattern). The behaviour they mean, no connection attempt, is now proven at the socket by `DnsRebindingFailureInjectionTest` (no request and no TLS handshake reached the receiver) | R1.2 |
| O3 | `DeliveryStoreIntegrationTest#givenStaleTokenTransition_whenFinishAttempt_thenDeliveryRowUnchanged` passed with all of `finishAttempt`'s lease-token checks removed (kill check G7): the stale attempt is already `UNKNOWN`, so the `outcome = 'STARTED'` predicate refuses it first. The token fence itself is proven by `EndpointDeletionIntegrationTest#givenStaleWorker_…` (case "foreign token") | R3.2 |
| O4 | Test harness: `KeycloakTestContainer` reaches the shared PostgreSQL through Testcontainers' host-port forwarding (an `sshd` container). In stability series 2, run 2, the forwarding broke (`java.io.IOException: There was a problem while connecting to localhost:<port>`, caused by `java.net.SocketException: Broken pipe`); Keycloak's log then shows `Connection to host.testcontainers.internal:<port> refused` and it exited with code 1, so the three identity classes failed in `@BeforeAll` before any scenario ran (section 8). Putting Keycloak and PostgreSQL on a Testcontainers network would remove the forward | test harness (A.1 owner) |

**In-process equivalents of the identity scenarios** (section 8 of `phase-a-identity.md` allows
them where it names them):

- S-A1: `docker stop` and `docker start` of the Keycloak container (same container, database and
  fixed port 18180) instead of `docker compose stop keycloak`; the outage lasts seconds, not 15
  minutes, and the JWKS cache is 2 s instead of 5 minutes, so "after the cache expired" is reached
  in about 2.5 s; the outage tolerance keeps its 1-hour default. The sign-in host's 502 is the
  Caddy edge of the staging stack; in process, the token endpoint refuses the connection.
- S-A2: Keycloak's database refuses every connection (`ALTER DATABASE … ALLOW_CONNECTIONS false`)
  and its sessions are terminated, the alternative section 8 names to disconnecting the `data`
  network; Keycloak's readiness answered 503 within 20 ms and sign-in was served again less than
  100 ms after the database accepted connections, without a restart (every run; the Docker health
  status is not observed: the test container has no Docker health check).
- S-A3: a slow stub in front of the real Keycloak JWKS (`DelayedJwksProxy`, 5 s), as section 8
  allows, instead of `tc qdisc … netem delay 5s`; in series 5 and the final `clean check` ten
  unknown-kid requests in two waves all answered 401, the slowest after 2,005 to 2,007 ms; one JWKS
  fetch in the slow phase; cached-kid and machine requests answered in under 10 ms; at most 6 of
  the 48 request threads busy (sampled every 20 ms).
- S-A4 and S-A5: as specified, through the console API with real Keycloak tokens; the endpoint is
  created through the production endpoint service because the receiver's port must be stored
  (ruling X-01); the load generator is two threads, not R5.4's load profile.

## 7. Kill checks (criterion 4)

Each defect was re-introduced in a scratch worktree of `321988f1` (`git worktree add --detach`),
only its regression test was run with `./gradlew test --tests '<test>'`, the failing assertion
was recorded and the file restored (`git diff --quiet` confirmed a clean tree after each check);
the worktree was removed afterwards. Nothing of it is committed.

| Check | Re-introduced defect | Regression test run | Result | Failing assertion (excerpt) |
|---|---|---|---|---|
| C-01 | `SsrfSafeWebhookTransport`: `HttpsSupport.getDefaultHostnameVerifier()` replaced by `HttpsURLConnection.getDefaultHostnameVerifier()` | `SsrfSafeWebhookTransportTlsIntegrationTest#givenValidCertificateForOriginalHost_whenSendToPinnedIp_thenReturns2xx` | killed | `TransportException: TLS failed: Certificate for <receiver.test> doesn't match any of the subject alternative names: [receiver.test, 127.0.0.1]` |
| H-02 | `ApiKeyAuthenticationFilter` given `shouldNotFilter` returning `!request.getRequestURI().startsWith("/v1/")` (the raw-URI exemption) | `HttpSecurityIntegrationTest#givenPathParameterInPrefix_whenPostWithoutKey_thenFilterRejects401WithChallenge`, `#givenPercentEncodedPrefix_whenPostWithoutKey_thenFilterRejects401` | killed (both) | `expected: 401 but was: 400` twice; for `/%76%31/events` the body is the controller's `Request validation failed`, so the request reached the controller unauthenticated |
| H-04 | `SsrfSafeWebhookTransport`: the total-deadline watchdog schedules a no-op instead of `httpPost::abort` | `SsrfSafeWebhookTransportDeadlineIntegrationTest#givenSlowDripBody_whenSend_thenAbortedWithinTotalTimeoutPlusGrace` | killed | `AssertionError: send() did not return within PT4S` |
| H-07 | `EndpointService.deleteEndpoint`: the `endpoints` row locked before the dispatch-control row (reverse order) | `EndpointDeletionLockOrderIntegrationTest` (all ten) | killed (4 of 10 failed) | `givenClaimTransactionHoldsEndpointControlRow_…thenDeleteWaitsThenCompletesWithoutDeadlock`: `Expecting value to be true but was false`; `givenPatchUrlAndDeleteRace_…`: `round 1 racer failed`; `givenReplayHoldsEndpointRowShared_…` and `givenEndpointRowHeldByAnotherSession_…`: `Expecting value to be false but was true` |
| G3 | `OutboxStore.markPublished`: `AND locked_by = ?` replaced by `AND (locked_by = ? OR true)` | `OutboxStoreIntegrationTest#givenLeaseStolenForOneRow_whenMarkPublishedBatch_thenOnlyOwnedRowsPublishedAndLossReported` | killed | `Expecting actual: [<3 ids>] to contain exactly in any order: [<2 ids>] but the following elements were unexpected: [<the stolen row>]` |
| G7 | `DeliveryStore.finishAttempt` without its own lease-token checks: the ownership test reduced to status and expiry, and the attempt update's `lease_token = ?` neutralised (`(lease_token = ? OR true)`) | `EndpointDeletionIntegrationTest#givenStaleWorker_whenFinishAttemptAfterDeletion_thenFencingStillRejects` (and `DeliveryStoreIntegrationTest#givenStaleTokenTransition_…`) | killed (case "foreign token") | `IllegalStateException: Delivery transition was fenced`; the cases "expired lease" and the `DeliveryStoreIntegrationTest` test passed (O3) |
| G7, plan's literal form | only the attempt update's `lease_token = ?` neutralised | the same two tests | survived | expected: `finishAttempt` is still fenced on the token by its ownership test (`owns`) and by the transition's own token predicate, so the defect is not re-introduced by this edit alone. The complete form above is the kill check of record |

## 8. Stability runs (criterion 3)

Command, from `backend/`, each time:
`./gradlew test --tests 'com.hookrelay.resilience.*' e2eTest --tests 'com.hookrelay.resilience.*' --rerun-tasks`
(15 tests in `test`, 6 in `e2eTest`). Every run is listed, the failed ones included.

| Series | Test code | Run | Result | Duration | Note |
|---|---|---|---|---|---|
| 1 | before the fixes below | 1 | 21 of 21 passed | 1m 35s | |
| 1 | | 2 | **failed**: `ConsumerCrashFailureInjectionTest` | 52 s | `closedConnections` was 0: expected at least 1 |
| 1 | | 3 | **failed**: the same | 47 s | the same |
| 2 | with fix 1 | 1 | 21 of 21 passed | 1m 36s | |
| 2 | | 2 | **failed**: the three identity classes, `initializationError` | 11 min | Keycloak did not start (O4); no scenario ran; the 15 `test` cases passed |
| 2 | | 3 | 21 of 21 passed | 1m 36s | |
| 3 | with fix 1 | 1 to 3 | 21 of 21 passed, three times | 1m 41s, 1m 37s, 1m 42s | S-A3's thread bound held vacuously at 0 (fix 2) |
| 4 | with fixes 1 and 2 | 1 to 3 | 21 of 21 passed, three times | 1m 45s, 1m 38s, 1m 39s | the next `clean check` failed S-A3's new positive-sample check (fix 3) |
| 5 | final | 1 | 21 of 21 passed | 1m 37s | S-A3: at most 6 of 48 request threads busy |
| 5 | | 2 | 21 of 21 passed | 1m 34s | the same |
| 5 | | 3 | 21 of 21 passed | 1m 35s | the same |

Investigation of the failures and the fixes (all three in this pull request):

- **Fix 1, series 1 runs 2 and 3 (a test defect).** The RabbitMQ management API lists a new
  connection only after the broker's next statistics emission (`collect_statistics_interval`, 5 s by
  default). With `--rerun-tasks` the class ran while the publisher's connection was younger than
  that, `BrokerConnections.closeAll` found nothing to close, the listener acknowledged normally, and
  the test failed on its injection check (it did not pass vacuously). The test now polls until the
  management API lists the connection before it injects the crash.
- **Series 2, run 2 (harness and environment, not a scenario).** Keycloak's container could not
  reach PostgreSQL through the Testcontainers host-port forwarding, whose SSH connection had broken
  (O4), and exited with code 1; Testcontainers waited the full 5-minute start-up timeout for each
  of the identity classes. Another session's Compose stack was starting on the same Docker daemon
  at the time (section 1). Nothing in the scenarios ran, so nothing about them is concluded from
  this run; the Docker events of the failed containers had expired before they could be read.
- **Fixes 2 and 3 (a test weakness found while writing this record).** S-A3 sampled one
  `tomcat.threads.busy` gauge; in series 2 and 3 its bound "below the maximum" held at 0. Summing
  every connector's gauge (fix 2) read 2 in series 4, but the following `clean check` read 0 again
  and failed the new positive-sample check: `e2eTest` starts several embedded Tomcats in one JVM,
  and the meter can be bound to an earlier one's thread pool. The test now reads
  `currentThreadsBusy` of the Tomcat `ThreadPool` MBean whose `localPort` is the application's
  port (fix 3).

Criterion 3 asks for three green runs: series 5 is 3 of 3 green on the final test code, followed
by the green final `clean check` (section 2); the earlier series are recorded above with their
causes.

## 9. Red-before-fix evidence (criterion 10)

Searched in the repository's documents (`docs/**`, the verification records, the architecture
decision records and the plan's implementation notes) and in the merged pull requests' descriptions
(`gh pr view <n> --json body`). The owning steps were merged through cumulative pull requests whose
verification sections list post-fix runs only. A cell says "not verified" unless a document states
that the regression test failed before the fix.

| Finding | Owning step | Red-before-fix evidence |
|---|---|---|
| C-01 | R1.2 (proof in R1.4) | [`PHASE_3_DELIVERY_ENGINE.md`](../PHASE_3_DELIVERY_ENGINE.md) section 10, "Executed end-to-end verification": "Run against the code before remediation step R1.2, the same test fails: every delivery is dead-lettered with `TLS_FAILURE` (audit finding C-01)" (`EndToEndDeliveryIntegrationTest`); also [`architecture.md`](../architecture.md) ADR-026, Evidence. Prose only: no captured output, and nothing for `SsrfSafeWebhookTransportTlsIntegrationTest` |
| H-02 | R2.1 | not verified |
| H-04 | R3.1 (proof in R3.5) | not verified |
| H-05 | R1.2 | not verified |
| H-07 | R4.4 (lock order R3.2) | [`architecture.md`](../architecture.md) ADR-017, "Amendment (remediation step R4.4, see ADR-019)": "The two-session deadlock test announced above is `EndpointDeletionLockOrderIntegrationTest`; the same scenario against PR #19's order reproduced `40P01`." Class level only: no method named, no output captured |
| H-08 | R4.4 | not verified |
| H-10 | R2.2 | not verified |
| M-22 | R4.3 | not verified |
| M-23 | R4.3 | not verified |

The kill checks of section 7 are this step's own evidence that the regression tests for C-01, H-02,
H-04 and H-07 fail with their defect present; they are not red-before-fix records of the owning
steps.

## 10. Gate B assessment

| # | Criterion | Status |
|---|---|---|
| 1 | Every row has an executed test with the matrix infra | met (section 3; rows 5 and 9 executed but blocked by defects) |
| 2 | `clean check` green, 0 failed, 0 skipped | met locally (section 2); the CI run is still to come (section 1) |
| 3 | Resilience package 3 of 3 green with `--rerun-tasks` | met by series 5 on the final test code (section 8); series 1 and 2 had failures (a test defect fixed here, and the harness, O4), and fixes 2 and 3 corrected a vacuous S-A3 check |
| 4 | All six kill checks fail with their defect | met: C-01, H-02, H-04, H-07, G3 and G7 killed; the plan's single-predicate form of G7 survives because the defect is not re-introduced by it (section 7) |
| 5 | Only `backend/src/test/**` and `docs/**` changed | met, with one stated exception: `backend/test-shards.txt` (shard assignment the CI requires; section 2) |
| 6 | No Mockito in `com.hookrelay.resilience` | met (grep: no output) |
| 7 | No `Thread.sleep` in the new tests | met (grep: no output; waits use `Poll`, latches and `ScheduledExecutorService`) |
| 8 | Every `@Test` named `given…_when…_then…` | met (grep and a parse of all 21) |
| 9 | Duplicate counts for rows 2, 7 and 20 as numbers | met (section 4) |
| 10 | Red-before-fix links or "not verified" | met (section 9) |

**Decision: FAIL by the plan's rule** (section N and the step prompt: PASS only when all ten
criteria hold and no row is blocked; CONDITIONAL PASS only when at most two rows are blocked by a
defect whose fix pull request under the owning step is already open and linked, with a re-run
date). Rows 5 and 9 are blocked by R9.1-D1 and R9.1-D2 and no fix pull request exists yet. Once
both fix pull requests are open and linked here with a re-run date, the gate becomes CONDITIONAL
PASS; it becomes PASS when they have merged and rows 5 and 9 pass with the plan's bounds (and
criterion 2's CI run is recorded). No production code was changed in this step.

## 11. NOT VERIFIED

- **CI.** No GitHub Actions run covers this change; the branch is not pushed (section 1).
- **Staging.** Everything on the staging VM: S-A1 to S-A5 with the Compose stack (the 15-minute
  outage, the sign-in host's 502, `docker network disconnect` of the `data` network, `tc netem`,
  R5.4's load profile), G-A1 to G-A4 and the game day are R9.2.
- **Alerts.** That `HookRelayConsoleJwksFetchFailing` fires and resolves during S-A1 (needs
  Prometheus scraping the backend for 10 minutes); only the failure counter was asserted. The
  rule itself is tested by `promtool` (phase-a-identity.md section 6).
- **Row 7 signatures.** The two copies of the duplicate send in R3.5's crash test are counted, but
  their HMAC is not verified by that test.
- **Row 12 in an engine.** The rebinding tests drive the transport directly; no test runs a
  rebinding resolver through the dispatcher and worker.
- **Row 20, new channel during a hung broker.** The publisher polled with a cached channel. A poll
  that must open a channel on a connection whose broker hangs waits for the channel RPC timeout
  (`spring.rabbitmq.channel-rpc-timeout`, not set in `application.yml`; Boot's default is 10
  minutes); not exercised.
- **Row 5, other database paths.** Defect R9.1-D1 was measured on the fan-out consumer only; the
  outbox publisher, dispatcher and HTTP paths were not paused against a hung database here.
- **Load.** No capacity or soak measurement (R5.4, R9.3); the identity load generator ran two
  threads for about a second.
- **`dependencyCheckAnalyze`, Trivy and the image builds.** Not run: this change adds no dependency,
  changes no lockfile, verification metadata, Dockerfile or plugin, and builds no image.
- **`scripts/check-frontend-sbom.py`.** Not run (section 2).
