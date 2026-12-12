# Failure-injection evidence (remediation step R9.1, Gate B input)

Step R9.1 of [`PRODUCTION_REMEDIATION_MASTER_PLAN.md`](../PRODUCTION_REMEDIATION_MASTER_PLAN.md)
executes every scenario of audit Appendix A ([`PRODUCTION_READINESS_AUDIT.md`](../PRODUCTION_READINESS_AUDIT.md))
as an automated test, plus the identity scenarios S-A1 to S-A5 that Phase A handed to Phase 9
([`phase-a-identity.md`](phase-a-identity.md) section 8), proves with six kill checks that the key
regression tests can fail (two more prove review fixes of this step's own tests), and records the
results for Gate B, including three product defects it found and the re-run after their fixes. This record follows [`VERIFICATION_POLICY.md`](../VERIFICATION_POLICY.md):
every result names the test or command that produced it, and everything that did not run is
listed under [NOT VERIFIED](#11-not-verified). It is never rewritten after merge; corrections are
dated addenda.

**Gate B: PASS (addendum of 2026-12-12, section 12).** On `main` `e30ea851`, which contains the
fixes of the three product defects this step found (R9.1-D1 #86, R9.1-D2 #84, R9.1-D3 #88,
section 5), every row, S-A1 to S-A5 included, has an executed test that asserts its full bound and
passed on the tested commit (section 1); criteria 1, 3, 4 and 6 to 10 are met as written,
criterion 2 locally and in CI, and criterion 5 by maintainer approval (2026-12-11) of
`backend/test-shards.txt`. CI is green in a single attempt on the pushed head `99f21976` (Verify
run 48945310788; section 12). Section 10 gives the assessment per criterion.

**History.** The branch was first verified on `321988f1` and, after the independent review, on
`6af7b06f`, where rows 5 and 9 and S-A3 were blocked by the three defects and their tests asserted
weakened bounds. The maintainer decided on 2026-12-11 not to ship those bounds; the defects were
fixed on their own branches, this branch was rebased onto them, and rows 5 and 9 and S-A3 assert
the full bounds. The three fixes then merged into `main` (#84, #86, #88), the branch was rebased
onto that `main` as pull request #92, CodeRabbit's ten review comments were addressed, a final
independent review's two findings in the row 1 and row 20 tests were fixed (sections 3 and 7), and
the final round ran on that branch (sections 2, 7 and 8). Sections 5, 7 and 8 keep the earlier
results as history.

## 1. Record

| Field | Value |
|---|---|
| Step | R9.1, pull request #92, branch `test/r91-failure-injection-suite` (earlier rounds on the local branch `remediation/R9.1-failure-injection-suite`) |
| Base | `main` `e30ea8518cf4b2a30522d77c316edc32d4446ac3` (`e30ea851`, "Merge pull request #88"), which contains the three fixes: R9.1-D2 pull request #84 (merge `c2b5272c`), R9.1-D1 pull request #86 (merge `ab3dbe99`) and R9.1-D3 pull request #88 (merge `e30ea851`). Earlier rounds: `321988f1` (series 1 to 5), `6af7b06f` (series 6, the second kill-check round), and two local integration bases with the fix pull requests' heads merged (series 7 and 8; tested heads `89425624` and `ca4a8e7f` of the local branch, section 2) |
| Tested commit | `e32d1e46fac81f0ffdb680560247121a98030c0d` (tree `4678e6353bbc6bdb7b325557f910448e07a10231`): the head of pull request #92's branch `test/r91-failure-injection-suite` (`2327aeb7`, as rebased onto `e30ea851` by the maintainer) with the commits for CodeRabbit's comments and the final independent review's two test fixes on top (the last of them, `test(resilience): close row 20's fan-out gate before the listener starts`, is the tested commit). Series 10, the final kill-check round, the row 1 and row 20 proofs of section 7, the final `clean check` and the focused re-run ran on it. The previous round's tested commit was `a52ab44b` (tree `ce780376`), the same branch without the two test fixes (section 2). The evidence commit on top changes only this record. The commits were applied to the pull request with `git am`, which gave them new SHAs and kept the tree `4678e635` (`fbc61e68~1^{tree}`); after the maintainer rebased the branch onto `main` `df85df0b`, the pushed tree is `d78153d8` (`git rev-parse 99f21976~1^{tree}`), the tested tree plus pull request #93's four added lines in `frontend/e2e/a11y.spec.ts` (section 12) |
| What ran | `main`'s production code unchanged, with this branch's test and documentation changes applied (`git diff --stat origin/main...HEAD` lists only `backend/src/test/**`, `docs/**` and `backend/test-shards.txt`; section 2) |
| Date | 2026-12-10 to 2026-12-12 (UTC); the final round on 2026-12-11/12 (UTC), after #84, #86 and #88 merged |
| Environment | macOS 27.2.1 (Darwin 27.2.0, arm64); OpenJDK 25.0.2 (Homebrew build; CI uses the baseline's Temurin 25.0.5+8); Gradle 9.9.3 (the committed Wrapper, `--no-build-cache`, a Gradle daemon; the plan writes the commands with `--no-daemon`); Docker Engine 29.9.3 (Docker Desktop, linux/arm64); Python 3.14.7 |
| Images | `postgres:18.7-alpine` and `rabbitmq:4.4.1-management` of `SharedContainers`; Keycloak `hookrelay-keycloak-test:8f13cf7e15d6257e`, built by `KeycloakTestContainer` from `deploy/keycloak/Dockerfile` (unchanged since `6af7b06f`; `quay.io/keycloak/keycloak:26.8.2@sha256:b12c63c23040beff917078db3d32acfefae21383dc96362cd4b47dd7a9e3ec43`; series 1 to 5 used `hookrelay-keycloak-test:d2aa1a98f8034160` from the earlier digest `sha256:7e66a96e4739239070aeaf72e4c5decf0f7f682cfc725b9f7ea2b336eaba38b3`) |
| Concurrent load | another session ran the dashboard end-to-end Compose stack (`hookrelay-dashboard-e2e-*`, with its own Keycloak, PostgreSQL and RabbitMQ) on the same Docker daemon during the stability runs and the final `clean check`, before and after the rebase, and other sessions' Gradle builds may have run on the same daemon; the Cisco Secure Client listens on many ephemeral `127.0.0.1` ports of this machine (O6; test servers now bind to `127.0.0.1`). Sections 2 and 8 record the runs these disturbed |
| CI run | Verify run [48852912355](https://github.com/Lord-Lava/hookrelay/actions/runs/48852912355) on `2327aeb7` (pull request #92 before the CodeRabbit commits): conclusion `success`; jobs `changes`, `gradle-dependencies`, `osv-lockfile`, `static-analysis`, `static-analysis-typescript`, `frontend`, `dependencies`, `test-shard-1`, `test-shard-2`, `test-shard-3`, `checks`, `images`, `image-smoke`, `image-scans`, `image-topology`, `frontend-e2e` (chromium 1 and 2, firefox 1 and 2) and `build` all `success`; `cache-prune` skipped (it runs on `main` only); CodeQL skipped. The pushed head is covered by Verify run 48945310788 (section 12) |

## 2. Commands and results

Gradle commands ran from `backend/`, the other commands from the repository root.

| Command | Exit | Result |
|---|---|---|
| `./gradlew clean check` on `321988f1` before any change (task F.1 pre-flight) | 0 | `test`: 209 JUnit XML files, 4,129 tests, 0 failures, 0 errors, 0 skipped; `e2eTest`: 13 files, 43 tests, 0 failures, 0 errors, 0 skipped; `BUILD SUCCESSFUL in 13m 5s` |
| `git rebase origin/main` (onto `6af7b06f`, after the review) | 0 | no conflicts; the review fixes are new commits on top |
| `git checkout -b r91-base origin/main` (`1f8cb00b`), then `git merge --no-ff` of `fix/retry-after-never-early`, `fix/jdbc-socket-timeout` and `fix/jwks-unknown-kid-bounded-wait` (local heads `576ffcec`, `49dde022`, `9e398733`), in that order; `git rebase r91-base` (first integration base, series 7) | 0 | no conflicts. `ContainerPause.java`, byte-identical in the R9.1-D1 fix, dropped out of this branch's diff. Its tree, `e6efe940`, equalled `git merge-tree --write-tree` of `main` with the pull requests' heads at that time, `e54951ff` (#84) and `38c4e3f7` (#86), and `9e398733` |
| `git fetch origin`; `git checkout -B r91-base origin/main` (`1f8cb00b`), then `git merge --no-ff` of `e54951ff` (#84), `23242f42` (#86) and `07ef7ee8` (#88), in that order; `git rebase --onto r91-base a418a301` (`a418a301` was the first integration base) (after the second review) | 0 | no conflicts; tree `e6794fbc`; the current integration base (section 1) |
| `./gradlew spotlessApply compileTestJava`, then `spotlessApply` after each fix | 0 | `BUILD SUCCESSFUL` |
| `./gradlew clean check bootJar` on `6af7b06f` (review round), first attempt | 1 | `4145 tests completed, 59 failed`, all in four classes that ran after the Docker daemon restarted at about 12:43 local time (`RetentionStoreIntegrationTest` 29, `RetentionPlanIntegrationTest` 16, `HarnessContextIntegrationTest` 11, `SharedContainersTest` 3): `CannotGetJdbcConnectionException`, `Could not create test database`, `container … is not running`. Docker's event log shows the long-running Compose containers of another session starting again at that moment; the restart was not caused by this run. Repeated in full |
| `./gradlew clean check bootJar` on `6af7b06f` (review round), repeated | 0 | `test`: 216 files, 4,144 tests; `e2eTest`: 16 files, 49 tests; 0 failures, 0 errors, 0 skipped; `BUILD SUCCESSFUL in 15m 9s` |
| `./gradlew test --tests '…DatabaseOutageFailureInjectionTest' --tests '…DeliveryOutcomeFailureInjectionTest' e2eTest --tests '…SlowJwksFailureInjectionTest' --rerun-tasks` on the first integration base, after restoring the full bounds | 0 | 7 of 7 passed |
| `./gradlew clean check bootJar` on the first integration base | 0 | `test`: 224 files, 4,235 tests, 0 failures, 0 errors, 0 skipped (15 in the seven `test` classes of `com.hookrelay.resilience`); `e2eTest`: 16 files, 49 tests, 0 failures, 0 errors, 0 skipped (6 in the three identity classes); `spotlessCheck` and `verifyImportHygiene` passed; boot jar built; `BUILD SUCCESSFUL in 14m 49s` |
| `./gradlew test --tests '…DatabaseOutageFailureInjectionTest' --tests '…ConsumerCrashFailureInjectionTest' --tests '…RestartDuringBackoffFailureInjectionTest' --rerun-tasks` on the current base, after the second review's fixes | 0 | 3 of 3 passed |
| `./gradlew test --tests '…DatabaseOutageFailureInjectionTest' --rerun-tasks` in a scratch worktree with the R9.1-D1 merge reverted, without and with a 700 ms wait before `consumer.start()`, then with the wait and the fix present | 1, 1, 0 | the row 5 checks of section 7 |
| `./gradlew clean check bootJar` on the current integration base (final, test code as committed) | 0 | `test`: 224 files, 4,236 tests, 0 failures, 0 errors, 0 skipped (15 in the seven `test` classes of `com.hookrelay.resilience`); `e2eTest`: 16 files, 49 tests, 0 failures, 0 errors, 0 skipped (6 in the three identity classes); with every test context bound to `127.0.0.1`; `spotlessCheck` and `verifyImportHygiene` passed; boot jar built; `BUILD SUCCESSFUL in 15m 24s`. Counts summed from `backend/build/test-results/<task>/TEST-*.xml` |
| `./gradlew test --tests 'com.hookrelay.resilience.*' e2eTest --tests 'com.hookrelay.resilience.*' --rerun-tasks`, thirty-five times | see section 8 | five series of three runs on `321988f1`; series 6, 3 of 3 green, on `6af7b06f`; series 7, four runs on the first integration base: three green and one failed by a port collision with a local process (O6); series 8, 3 of 3 consecutive green on the second integration base; series 9, 3 of 3 on `2327aeb7`; one check run after the CodeRabbit commits (21 of 21); an earlier series 10, 3 of 3 on `a52ab44b`, superseded; series 10, 3 of 3 consecutive green on the tested commit |
| `./gradlew test --tests 'com.hookrelay.resilience.*' --rerun-tasks` with a scratch `backend/src/test/resources/junit-platform.properties` (not committed): `MethodOrderer$Random` (seed 9104), then `MethodOrderer$MethodName` | 0, 0 | 15 of 15 passed each time (review H1, section 7) |
| the same with `MethodOrderer$MethodName`, `--tests '…OutboxBrokerOutageFailureInjectionTest'`, in a scratch worktree of the pre-review test code | 1 | `givenBrokerUnpaused_…` failed on the other test's leftover rows (section 7) |
| `./gradlew test --tests '<regression test>'` in a scratch worktree of the `6af7b06f` round, ten times | 1 nine times, 0 once | the kill checks of section 7 (the plan's six, G7 in three forms, rows 12 and 18) |
| `./gradlew e2eTest --tests '…SlowJwksFailureInjectionTest' --rerun-tasks` with `server.tomcat.threads.max` 6 and a ten-request wave (scratch form, not committed), four times | 1 | three runs failed the cached-kid latency check (R9.1-D3, section 5); one, the third, failed earlier in `@BeforeAll` creating Keycloak's database (`PSQLException: The connection attempt failed`, caused by `SocketTimeoutException: Read timed out`; not investigated further, another session's dashboard stack was running on the same daemon) and was repeated |
| `./gradlew e2eTest --tests '…KeycloakOutageFailureInjectionTest' --rerun-tasks` in a scratch worktree holding port 18180 during S-A1's restart | 1 | S-A1 failed with the port-clash message of O5 (section 6); S-A2 passed |
| `git rebase --onto origin/main r91-base` into the draft branch `r91-pr` (`main` `e944936f`, which includes #89, #90 and #91) | 0 after one resolution | the only conflict was the edit to `DatabaseHangHttpIntegrationTest`, which `main` does not have yet; it was dropped (`git rm`), and the same change was delivered to #86 (`e8b84911`). 30 commits with this record update, 47 files; `git log origin/main..r91-pr` touches no file the fix pull requests add |
| Simulated future `main`: `origin/main` merged with `fix/retry-after-never-early` (`97d6ebb0`, #84), `fix/pgjdbc-socket-timeout` (`e8b84911`, #86), `fix/auth-jwks-unknown-kid-bounded-wait` (`00e1b932`, #88) and the branches of the other open or merged pull requests (`fix/frontend-list-timestamp-width`, `fix/skip-link-focus-and-idle-flake`, `fix/caddy-compress-cve-exception`, `docs/developer-docs-plan`); `git rebase --onto 2a2d1213 origin/main` of `r91-pr` (`2a2d1213` is the simulation's last merge); `./gradlew compileTestJava` there | 0, 0 | clean rebase; the rebased tree (`f4555d8d`; the rebased commits were not kept) has a `backend/` identical to that of the tested head `d58878b4` (`git diff --name-only d58878b4 HEAD -- backend` on the rebased branch printed nothing), and the 36 files that differ elsewhere are all changed by `main` or the other pull requests; `BUILD SUCCESSFUL` |
| `git fetch origin`; `git worktree add -b r91-final <dir> origin/test/r91-failure-injection-suite` (`2327aeb7`); `git log origin/main..HEAD` | 0 | 30 commits, all R9.1's, author and committer `76536776+Lord-Lava@users.noreply.github.com`; `git diff d58878b4 HEAD -- backend` prints nothing (the backend tree equals the one tested on the integration bases), and the R9.1 diff against `main` equals the draft branch's except for two hunk offsets in `docs/testing.md` |
| `python3 killcheck.py C-01 H-02 H-04 H-07 G3 G7-strongest` and the row 5 R9.1-D1-revert checks on `2327aeb7` (before the CodeRabbit commits) | 1 each | all killed, the same verdicts as the final round |
| CodeRabbit's ten comments on #92: one commit per comment's file (section 6 lists them), then `./gradlew spotlessApply compileTestJava` and the resilience package once (`test` and `e2eTest`) | 0 | 21 of 21 passed |
| Mutation proofs for comments 7 and 9 in a scratch worktree of `a52ab44b`: `G3-row1`, the earlier `L3` (only the `pollAndDispatch` guard) and `L3-both` | 1, 0, 1 | row 1 fails with `markPublished`'s lease-owner predicate neutralised; with the tick-count assertion gone, removing only one guard passes (the other guard still refuses the claim); removing both fails. The first `L3-both` attempt failed in context start-up (`Could not create test database …`, `SocketTimeoutException: Read timed out` from the shared PostgreSQL container) and was repeated |
| Kill-check round on `a52ab44b` (before the final independent review's two test fixes): `killcheck.py C-01 H-02 H-04 H-07 G3 G7-strongest G3-row1 L3-both`; the row 5 R9.1-D1 revert without and with the 700 ms wait | 1 each | all killed, the same verdicts as the final round (section 7) |
| `./gradlew clean check bootJar` on `2327aeb7` (started before CodeRabbit's comments arrived) | stopped | the client was stopped mid-run to apply the review first; no result is used |
| `./gradlew clean check bootJar` on `a52ab44b` (before the final independent review's two test fixes) | 0 | `test`: 224 files, 4,236 tests, 0 failures, 0 errors, 0 skipped (15 in the seven `test` classes of `com.hookrelay.resilience`); `e2eTest`: 16 files, 49 tests, 0 failures, 0 errors, 0 skipped (6 in the three identity classes); `spotlessCheck` and `verifyImportHygiene` passed; boot jar built; `BUILD SUCCESSFUL in 15m 4s` |
| `git switch -c <branch> a52ab44b`; the final independent review's two test fixes as two commits (`test(resilience): ignore the crashed owner while row 1 waits for B's recovery`, `test(resilience): close row 20's fan-out gate before the listener starts`), each after `./gradlew spotlessApply compileTestJava`; `git cherry-pick` of the evidence commit | 0 | `BUILD SUCCESSFUL`; the second fix is the tested commit (section 1) |
| Row 1 with `@RepeatedTest(20)` in a scratch worktree of the tested commit: `./gradlew test --tests 'com.hookrelay.resilience.PublisherCrashFailureInjectionTest' --rerun-tasks` with `a52ab44b`'s test file, with the fix, and with the fix and the G3 mutation | 1, 0, 1 | 18 of 20, 20 of 20 and 0 of 20 repetitions passed (section 7) |
| Row 20's consumer test in a scratch worktree of the tested commit: `./gradlew test --tests '…OutboxBrokerOutageFailureInjectionTest.givenBrokerPausedDuringConsumption_…' --rerun-tasks` with `a52ab44b`'s gate order and the race forced, with the fix and a 2 s delay, and with the fix and the gate neutralised | 1, 0, 1 | section 7 |
| Final kill-check round on the tested commit: `killcheck.py C-01 H-02 H-04 H-07 G3 G7-strongest G3-row1 L3-both`; the row 5 R9.1-D1 revert without and with the 700 ms wait | 1 each | all killed (section 7) |
| `./gradlew clean check bootJar` on the tested commit (final) | 0 | `test`: 224 files, 4,236 tests, 0 failures, 0 errors, 0 skipped (15 in the seven `test` classes of `com.hookrelay.resilience`); `e2eTest`: 16 files, 49 tests, 0 failures, 0 errors, 0 skipped (6 in the three identity classes); `spotlessCheck` and `verifyImportHygiene` passed; boot jar built; `BUILD SUCCESSFUL in 16m 26s`. Counts summed from `backend/build/test-results/<task>/TEST-*.xml` |
| `./gradlew spotlessCheck test --tests '…DatabaseOutageFailureInjectionTest' --tests '…DnsRebindingFailureInjectionTest' --tests '…OutboxBrokerOutageFailureInjectionTest' --tests '…PublisherCrashFailureInjectionTest' --tests '…RestartDuringBackoffFailureInjectionTest' e2eTest --tests '…ConsoleMembershipFailureInjectionTest' --tests '…KeycloakOutageFailureInjectionTest' --rerun-tasks` on the tested commit, after the final `clean check` (focused re-run of the classes the review rounds changed) | 0 | `spotlessCheck` passed; `test`: 5 files, 9 tests; `e2eTest`: 2 files, 5 tests; 0 failures, 0 errors, 0 skipped; `BUILD SUCCESSFUL in 2m 10s` (row 5 paused 3,048 ms after start; row 20 held with 0 of 100 fanned out at the unpause) |
| `gh pr checks 92`, `gh run view 48852912355 --json jobs` | 0 | Verify run 48852912355 on `2327aeb7`: `success` (section 1) |
| `gh api repos/Lord-Lava/hookrelay/actions/runs/48945310788/attempts/1`, `gh run view 48945310788 --json jobs,attempt,conclusion,headSha`, `gh api repos/Lord-Lava/hookrelay/commits/99f21976…/check-runs`, `gh api repos/Lord-Lava/hookrelay/actions/runs/48881483125/attempts/1` and `…/attempts/2`, `gh run download 48945310788 -n junit-xml-shard-1 -n junit-xml-shard-2 -n junit-xml-shard-3` (2026-12-12) | 0 | Verify run 48945310788 on the pushed head `99f21976`: attempt 1 `success`, every job `success` except `cache-prune` (skipped, `main` only); CodeQL `neutral`. The earlier run 48881483125 on `fbc61e68`: attempt 1 `failure`, attempt 2 `success` (section 12); JUnit XML: `test` 224 files, 4,236 tests, `e2eTest` 16 files, 49 tests, 0 failures, 0 errors, 0 skipped |
| `grep -rn "mock(\|Thread.sleep" backend/src/test/java/com/hookrelay/resilience/` | 1 | no output (criteria 6 and 7) |
| `grep -rn -A1 "@Test" backend/src/test/java/com/hookrelay/resilience/ \| grep "void " \| grep -v "void given"` | 1 | no output (criterion 8). The grep sees only test methods whose `void` and name share a line; a parse of every `@Test` method of the package (21) confirmed each name is `given…_when…_then…` |
| `python3 scripts/check-test-shards.py` | 0 | `testShard1`: 12 classes, `testShard2`: 21, `testShard3`: 189; `e2eTest`: 14 e2e-only classes; every one of the 222 other test classes in exactly one shard |
| `PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s scripts -p 'test_*.py'`, twice on the first integration base, once on the second, once on `a52ab44b` and once on the tested commit | 1, 1, 1, 1, 0 | 997 tests on the integration bases and 1,011 on `a52ab44b` and on the tested commit. On the tested commit `OK`; in each of the four earlier runs 1 failure: `test_unlock.UnlockFailureTest.test_givenSessionHangsUpDuringTheRender_whenUnlockEnds_thenNoIdentityOrDecryptedStoreIsLeft` (`AssertionError: 0 == 0`, the process exited 0 after its SIGINT). The same test passed 3 of 3 times alone and `python3 -m unittest test_unlock` passed 32 of 32 (O7). This branch changes nothing under `scripts/`; in the `6af7b06f` round the suite ran 963 tests, `OK` |
| `python3 scripts/check-docs-placeholders.py` | 0 | every documentation check passed (with this record in place) |
| `python3 scripts/check-azure-host.py`, `check-beta-host.py`, `check-config-hygiene.py`, `check-dependency-records.py`, `check-frontend.py`, `check-image-pins.py`, `check-keycloak-realm.py`, `check-runbooks.py`, `check-stack-versions.py`, `check-suppression-expiry.py` | 0 | every check passed |
| `git diff --stat origin/main...HEAD` on the tested commit | 0 | 47 files, all under `backend/src/test/**` and `docs/**` except `backend/test-shards.txt`: `backend/src/test/java/com/hookrelay/resilience/` (13 files: 10 test classes and the package-private helpers `ResilienceFixtures`, `DeliveryScenario` and `FanoutGate`); `backend/src/test/java/com/hookrelay/testsupport/` (`Tags.java`, `containers/BrokerConnections.java`, `keycloak/KeycloakSessions.java`, `keycloak/DelayedJwksProxy.java`, `keycloak/KeycloakTestContainer.java`, `console/ConsoleHttp.java`, `console/MachineHttp.java`; `containers/ContainerPause.java` comes from the R9.1-D1 fix); `backend/src/test/resources/application-test.yml` (`server.address`, O6); 23 HTTP integration test classes whose clients now connect to `127.0.0.1` instead of `localhost` (O6): `ApiKeyConsoleHttpIntegrationTest`, `ApiStatusContractIntegrationTest`, `ConsoleAuthenticationHttpIntegrationTest`, `ConsoleContextLeakHttpIntegrationTest`, `ConsoleDeliveryHttpIntegrationTest`, `ConsoleDisabledHttpIntegrationTest`, `ConsoleEndpointHttpIntegrationTest`, `ConsoleFailureHttpIntegrationTest`, `ConsoleJwksOutageHttpIntegrationTest`, `ConsoleRateLimitHttpIntegrationTest`, `DeliveryApiHttpIntegrationTest`, `DeliveryReplayHttpIntegrationTest`, `EndpointDeletionHttpIntegrationTest`, `EndpointSubscriptionCapIntegrationTest`, `EndToEndDeliveryIntegrationTest`, `EventIngestionHttpIntegrationTest`, `HttpSecurityIntegrationTest`, `OrganizationDeactivationHttpIntegrationTest`, `PoolExhaustionHttpIntegrationTest`, `RetentionHttpIntegrationTest`, `SigningUnavailableHttpIntegrationTest`, `TomcatHardeningIntegrationTest` and `UnexpectedFaultHttpIntegrationTest`. The same change to #86's `DatabaseHangHttpIntegrationTest` is in #86 (its commit `e8b84911`), so this branch does not touch that file (on the second integration base it was edited here, 48 files); `backend/test-shards.txt`; `docs/testing.md` and this record. `backend/test-shards.txt` is outside the plan's allowed paths (criterion 5); the maintainer approved it on 2026-12-11 as a balance choice and accepted that it meets the criterion. CI does not require it: unassigned, the seven new `test` classes would run in shard 3, which `check-test-shards.py` accepts. It assigns them to shards 1 and 2 (about 58 s of class time, 23 s of it row 5's held outage), because shard 3 also runs `e2eTest` with the three identity classes |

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
| 1 | Crash before outbox publication | `PublisherCrashFailureInjectionTest#givenBatchClaimedByCrashedOwner_whenLeaseExpires_thenOtherOwnerPublishesAndStaleMarkPublishedIsFenced` (new) | PG+RMQ | test | passed (1) | 0.34 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.PublisherCrashFailureInjectionTest.xml` |
| 1 | Crash before outbox publication | `OutboxIntegrationTest#givenExpiredInFlightLease_whenRecoverExpiredLeases_thenRowPendingWithLeaseExpiredReasonAndClaimable` (R5.1a) | PG+RMQ | test | passed (1) | 0.01 s | `backend/build/test-results/test/TEST-com.hookrelay.outbox.OutboxIntegrationTest.xml` |
| 1 | Crash before outbox publication | `OutboxStoreIntegrationTest#givenLeaseStolenForOneRow_whenMarkPublishedBatch_thenOnlyOwnedRowsPublishedAndLossReported` (R5.1a) | PG | test | passed (1) | 0.49 s | `backend/build/test-results/test/TEST-com.hookrelay.outbox.OutboxStoreIntegrationTest.xml` |
| 2 | Crash after broker accept, before mark | `PublisherCrashFailureInjectionTest#givenConfirmedMessageNeverMarked_whenLeaseExpiresAndRepublished_thenQueueHoldsTwoCopiesAndConsumerMaterializesOneDelivery` (new) | PG+RMQ | test | passed (1) | 0.29 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.PublisherCrashFailureInjectionTest.xml` |
| 2 | Crash after broker accept, before mark | `FanoutIntegrationTest#publisherAndConcurrentConsumersMaterializeOnlyOneInitialDelivery` (main) | PG+RMQ | test | passed (1) | 0.31 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.messaging.FanoutIntegrationTest.xml` |
| 3 | Duplicate RabbitMQ delivery | `FanoutIntegrationTest#zeroRecipientCommitRemainsFinalOnBrokerRedelivery` (main) | PG+RMQ | test | passed (1) | 0.40 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.messaging.FanoutIntegrationTest.xml` |
| 3 | Duplicate RabbitMQ delivery | `FanoutIntegrationTest#committedFanoutSurvivesChannelCrashBeforeAcknowledgement` (main) | PG+RMQ | test | passed (1) | 0.40 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.messaging.FanoutIntegrationTest.xml` |
| 4 | Consumer crash during fan-out | `ConsumerCrashFailureInjectionTest#givenListenerConnectionLostAfterCommitBeforeAck_whenListenerRecovers_thenRedeliveryIsCountedDuplicateAndNoDeliveryIsLost` (new) | PG+RMQ | test | passed (1) | 0.66 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.ConsumerCrashFailureInjectionTest.xml` |
| 4 | Consumer crash during fan-out | `FanoutIntegrationTest#failedMaterializationRollsBackDeliveriesCyclesAndMarker` (main) | PG | test | passed (1) | 0.03 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.messaging.FanoutIntegrationTest.xml` |
| 4 | Consumer crash during fan-out | `FanoutIntegrationTest#acknowledgementObservesCommitOnIndependentConnection` (main) | PG+RMQ | test | passed (1) | 0.40 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.messaging.FanoutIntegrationTest.xml` |
| 5 | DB outage during fan-out | `DatabaseOutageFailureInjectionTest#givenFanoutBlockedInStatement_whenPostgresPaused_thenSocketTimeoutPausesConsumerWithoutRejectAndFansOutOnceAfterUnpause` (new) | PG+RMQ+DOCKER | test | passed (1) | 27.57 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.DatabaseOutageFailureInjectionTest.xml` |
| 5 | DB outage during fan-out | `FanoutIntegrationTest#givenDatabaseUnreachable_whenOnMessage_thenConsumerPausesAndMessageStaysUnacked` (R5.5) | RMQ, closed database port | test | passed (1) | 0.35 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.messaging.FanoutIntegrationTest.xml` |
| 5 | DB outage during fan-out | `FanoutIntegrationTest#givenEventRowLockHeldBeyondLockTimeout_whenOnMessage_thenRequeuedWithoutPausingAndProcessedAfterRelease` (R5.5) | PG+RMQ | test | passed (1) | 2.58 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.messaging.FanoutIntegrationTest.xml` |
| 6 | Worker crash before HTTP | `CrashAndFencingWindowsIntegrationTest#givenClaimWithoutStart_whenLeaseExpiresAndOtherInstanceRecovers_thenNoAttemptConsumedAndDeliveredOnce` (R3.5) | PG+TLS | e2eTest | passed (1) | 2.50 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.delivery.execution.CrashAndFencingWindowsIntegrationTest.xml` |
| 6 | Worker crash before HTTP | `DeliveryStoreIntegrationTest#abandonedClaimBeforeStartConsumesNoAttempt` (main) | PG | test | passed (1) | 0.65 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.repository.DeliveryStoreIntegrationTest.xml` |
| 6 | Worker crash before HTTP | `DeliveryStoreIntegrationTest#expiredWorkerCannotStartOrCompleteAndRecoveryFencesItsToken` (main) | PG | test | passed (1) | 0.85 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.repository.DeliveryStoreIntegrationTest.xml` |
| 7 | Worker crash after HTTP, before persistence | `CrashAndFencingWindowsIntegrationTest#givenCrashAfterHttpBeforeFinish_whenOtherInstanceRecoversAndRedelivers_thenExactlyOneDuplicateAndUnknownAttemptRecorded` (R3.5) | PG+TLS | e2eTest | passed (1) | 2.51 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.delivery.execution.CrashAndFencingWindowsIntegrationTest.xml` |
| 8 | Lease expiry during slow request | `CrashAndFencingWindowsIntegrationTest#givenLeaseExpiredDuringBlockedRequest_whenStaleWorkerFinishes_thenResultFencedAndSecondInstanceOutcomeKept` (R3.5) | PG+TLS | e2eTest | passed (1) | 2.49 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.delivery.execution.CrashAndFencingWindowsIntegrationTest.xml` |
| 8 | Lease expiry during slow request | `TotalDeadlineIntegrationTest#givenSlowDripReceiver_whenDispatched_thenAttemptSucceededWithTotalDeadlineExceededWithinBudget` (R3.5) | PG+TLS | e2eTest | passed (1) | 3.42 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.delivery.execution.TotalDeadlineIntegrationTest.xml` |
| 8 | Lease expiry during slow request | `TotalDeadlineIntegrationTest#givenReceiverNeverSendsStatus_whenDispatched_thenRetryScheduledWithTotalDeadlineExceeded` (R3.5) | PG+TLS | e2eTest | passed (1) | 3.44 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.delivery.execution.TotalDeadlineIntegrationTest.xml` |
| 8 | Lease expiry during slow request | `SsrfSafeWebhookTransportDeadlineIntegrationTest#givenSlowDripBody_whenSend_thenAbortedWithinTotalTimeoutPlusGrace` (R3.1) | TLS | test | passed (1) | 3.01 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.transport.SsrfSafeWebhookTransportDeadlineIntegrationTest.xml` |
| 8 | Lease expiry during slow request | `DispatcherEnabledContextIntegrationTest#givenLeaseBelowAttemptBudgetPlusPreparationMargin_whenContextStarts_thenFailsFast` (R3.1) | PG+RMQ | test | passed (2) | 4.70 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.application.DispatcherEnabledContextIntegrationTest.xml` |
| 8 | Lease expiry during slow request | `DeliveryTimingInvariantsTest#givenTransportTimeouts_whenAttemptBudget_thenConnectPlusHandshakePlusTotalPlusMargin` (R3.1) | unit | test | passed (1) | 0.00 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.application.DeliveryTimingInvariantsTest.xml` |
| 9 | HTTP 429 | `DeliveryOutcomeFailureInjectionTest#givenReceiverAnswers429WithRetryAfter_whenEventDelivered_thenRetryScheduledByRetryAfterNotBySchedule` (new) | PG+RMQ+TLS | test | passed (1) | 0.23 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.DeliveryOutcomeFailureInjectionTest.xml` |
| 9 | HTTP 429 | `SsrfSafeWebhookTransportTlsIntegrationTest#givenRetryAfterLongMaxOn429_whenSend_thenStatus429AndRetryAtClampedTo24Hours` (R2.2) | TLS | test | passed (1) | 0.01 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.transport.SsrfSafeWebhookTransportTlsIntegrationTest.xml` |
| 9 | HTTP 429 | `RetryAfterParserTest#givenRfc1123FutureDate_whenParsed_thenInstant` (R2.2) | unit | test | passed (1) | 0.00 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.transport.RetryAfterParserTest.xml` |
| 9 | HTTP 429 | `RetryAfterParserTest#givenRfc1123DateBeyondBound_whenParsed_thenClampedTo24Hours` (R2.2) | unit | test | passed (1) | 0.00 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.transport.RetryAfterParserTest.xml` |
| 9 | HTTP 429 | `DeliveryWorkerIntegrationTest#givenHttp429ThenHttp200_whenProcess_thenRetriesAndDelivers` (main) | PG, mocked transport | test | passed (1) | 0.52 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.application.DeliveryWorkerIntegrationTest.xml` |
| 10 | HTTP 500 | `DeliveryOutcomeFailureInjectionTest#givenReceiverAnswers500Once_whenEventDelivered_thenRetriedAsHttp5xxAndDelivered` (new) | PG+RMQ+TLS | test | passed (1) | 0.32 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.DeliveryOutcomeFailureInjectionTest.xml` |
| 10 | HTTP 500 | `EndToEndDeliveryIntegrationTest#givenReceiverReturning503Once_whenEventIngested_thenRetryScheduledWithHttp5xxThenDelivered` (R1.4) | PG+RMQ+TLS+HTTP | e2eTest | passed (1) | 1.32 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.delivery.EndToEndDeliveryIntegrationTest.xml` |
| 11 | Permanent HTTP 400 | `DeliveryOutcomeFailureInjectionTest#givenReceiverAnswers400_whenEventDelivered_thenDeadLetteredAsHttp4xxAfterOneAttempt` (new) | PG+RMQ+TLS | test | passed (1) | 0.32 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.DeliveryOutcomeFailureInjectionTest.xml` |
| 11 | Permanent HTTP 400 | `EndToEndDeliveryIntegrationTest#givenReceiverReturning410_whenEventIngested_thenDeadLetteredWithHttp4xxAfterExactlyOneAttempt` (R1.4) | PG+RMQ+TLS+HTTP | e2eTest | passed (1) | 0.43 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.delivery.EndToEndDeliveryIntegrationTest.xml` |
| 12 | DNS rebinding | `DnsRebindingFailureInjectionTest#givenNameRebindsToForbiddenAddressAfterFirstAnswer_whenSend_thenOneLookupAndOnlyTheValidatedAddressReceivesTheRequest` (new) | TLS | test | passed (1) | 0.01 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.DnsRebindingFailureInjectionTest.xml` |
| 12 | DNS rebinding | `DnsRebindingFailureInjectionTest#givenNameRebindsToForbiddenAddressAfterRegistration_whenSend_thenRejectedPermanentlyAndTheListeningForbiddenAddressIsNeverReached` (new) | TLS | test | passed (1) | 0.01 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.DnsRebindingFailureInjectionTest.xml` |
| 12 | DNS rebinding | `SsrfSafeWebhookTransportTlsIntegrationTest#givenReceiver_whenSend_thenSniAndHostHeaderAreOriginalHostnameAndSocketPeerIsResolvedAddress` (R1.2) | TLS | test | passed (1) | 0.01 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.transport.SsrfSafeWebhookTransportTlsIntegrationTest.xml` |
| 13 | TLS hostname mismatch | `DeliveryOutcomeFailureInjectionTest#givenCertificateNotNamingEndpointHost_whenEventDelivered_thenDeadLetteredAsTlsFailureWithNothingReceived` (new) | PG+RMQ+TLS | test | passed (1) | 0.11 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.DeliveryOutcomeFailureInjectionTest.xml` |
| 13 | TLS hostname mismatch | `SsrfSafeWebhookTransportTlsIntegrationTest#givenValidCertificateForOriginalHost_whenSendToPinnedIp_thenReturns2xx` (R1.2) | TLS | test | passed (1) | 0.01 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.transport.SsrfSafeWebhookTransportTlsIntegrationTest.xml` |
| 13 | TLS hostname mismatch | `SsrfSafeWebhookTransportTlsIntegrationTest#givenCertificateForOtherHost_whenSend_thenTlsFailurePermanentAndNoRequestLineReceived` (R1.2) | TLS | test | passed (1) | 0.01 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.transport.SsrfSafeWebhookTransportTlsIntegrationTest.xml` |
| 14 | Signing-secret rotation | `DeliveryOutcomeFailureInjectionTest#givenSigningSecretRotatedAfterDeadLetter_whenReplayed_thenReplaySignedWithNewSecretOnly` (new) | PG+RMQ+TLS | test | passed (1) | 0.43 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.DeliveryOutcomeFailureInjectionTest.xml` |
| 14 | Signing-secret rotation | `EndpointControllerIntegrationTest#rotateSecretOldSecretNoLongerDecrypts` (main) | PG | test | passed (1) | 0.01 s | `backend/build/test-results/test/TEST-com.hookrelay.endpoint.api.EndpointControllerIntegrationTest.xml` |
| 14 | Signing-secret rotation | `SigningSecretReencryptionServiceIntegrationTest#givenFormatTwoRowUnderOldKey_whenReencryptPending_thenCurrentKeyAndSamePlaintext` (R2.3) | PG | test | passed (1) | 0.05 s | `backend/build/test-results/test/TEST-com.hookrelay.endpoint.application.SigningSecretReencryptionServiceIntegrationTest.xml` |
| 14 | Signing-secret rotation | `EndToEndDeliveryIntegrationTest#givenTwoDeliveriesToDifferentEndpoints_whenProcessed_thenEachBodyIsSignedWithItsOwnSecret` (R1.4) | PG+RMQ+TLS+HTTP | e2eTest | passed (1) | 0.23 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.delivery.EndToEndDeliveryIntegrationTest.xml` |
| 15 | Endpoint deletion during active delivery | `EndpointDeletionIntegrationTest#givenEndpointDeletedWhileAttemptInFlight_whenFinishAttemptRetryable_thenDeliveryCancelledAndRealOutcomeRecorded` (R4.4) | PG | test | passed (1) | 0.04 s | `backend/build/test-results/test/TEST-com.hookrelay.endpoint.application.EndpointDeletionIntegrationTest.xml` |
| 15 | Endpoint deletion during active delivery | `EndpointDeletionIntegrationTest#givenEndpointDeletedWhileAttemptInFlight_whenFinishAttemptSucceeds_thenDelivered` (R4.4) | PG | test | passed (1) | 0.04 s | `backend/build/test-results/test/TEST-com.hookrelay.endpoint.application.EndpointDeletionIntegrationTest.xml` |
| 15 | Endpoint deletion during active delivery | `EndpointDeletionIntegrationTest#givenQueuedDeliveries_whenDeleteEndpoint_thenPendingAndRetryScheduledCancelledWithEndpointDeletedAndCyclesClosed` (R4.4) | PG | test | passed (1) | 0.06 s | `backend/build/test-results/test/TEST-com.hookrelay.endpoint.application.EndpointDeletionIntegrationTest.xml` |
| 15 | Endpoint deletion during active delivery | `EndpointDeletionLockOrderIntegrationTest#givenClaimTransactionHoldsEndpointControlRow_whenDeleteEndpoint_thenDeleteWaitsThenCompletesWithoutDeadlock` (R4.4) | PG | test | passed (1) | 0.56 s | `backend/build/test-results/test/TEST-com.hookrelay.endpoint.application.EndpointDeletionLockOrderIntegrationTest.xml` |
| 15 | Endpoint deletion during active delivery | `DeliveryStoreIntegrationTest#cancellationWinsOverLateCompletionAndRetainsDeletedEndpointHistory` (main) | PG | test | passed (1) | 0.66 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.repository.DeliveryStoreIntegrationTest.xml` |
| 16 | Duplicate concurrent replay | `DeliveryReplayIntegrationTest#givenEightConcurrentReplaysWithSameKey_whenRaced_thenOneCycleOneAuditRowAndConsistentResponses` (R4.3) | PG | test | passed (1) | 0.07 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.application.DeliveryReplayIntegrationTest.xml` |
| 16 | Duplicate concurrent replay | `DeliveryReplayIntegrationTest#givenEightConcurrentReplaysWithDistinctKeys_whenRaced_thenOneSucceedsAndOthersConflict409` (R4.3) | PG | test | passed (1) | 0.07 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.application.DeliveryReplayIntegrationTest.xml` |
| 17 | Retry horizon expiration | `DeliveryStoreIntegrationTest#givenEnabledDisabledAndDeletedEndpointsPastDeadline_whenExpireHorizons_thenReasonsDistinct` (R3.3) | PG | test | passed (4) | 2.29 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.repository.DeliveryStoreIntegrationTest.xml` |
| 17 | Retry horizon expiration | `DeliveryStoreIntegrationTest#retryHorizonExceededDeadLettersWithoutAttempt` (main) | PG | test | passed (1) | 0.60 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.repository.DeliveryStoreIntegrationTest.xml` |
| 17 | Retry horizon expiration | `DeliveryStoreIntegrationTest#expiresDisabledPendingWorkWithoutInventingAttempts` (main) | PG | test | passed (1) | 0.52 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.repository.DeliveryStoreIntegrationTest.xml` |
| 18 | Restart during retry backoff | `RestartDuringBackoffFailureInjectionTest#givenRetryScheduledDelivery_whenDispatcherStoppedAndRestarted_thenDeliveredOnceDueAndNotBefore` (new) | PG+RMQ+TLS | test | passed (1) | 2.56 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.RestartDuringBackoffFailureInjectionTest.xml` |
| 18 | Restart during retry backoff | `DeliveryStoreIntegrationTest#retryableFailureReschedulesAndRestartRecoveryResumes` (main) | PG | test | passed (1) | 0.58 s | `backend/build/test-results/test/TEST-com.hookrelay.delivery.repository.DeliveryStoreIntegrationTest.xml` |
| 19 | DB connection exhaustion | `PoolExhaustionHttpIntegrationTest#givenPoolExhaustedDuringAuthentication_whenRequest_then503WithRetryAfterProblem` (R3.4) | PG+HTTP | test | passed (1) | 0.26 s | `backend/build/test-results/test/TEST-com.hookrelay.http.PoolExhaustionHttpIntegrationTest.xml` |
| 19 | DB connection exhaustion | `PoolExhaustionHttpIntegrationTest#givenPoolReleasedAfterExhaustion_whenSameRequestRetried_thenAccepted` (R3.4) | PG+HTTP | test | passed (1) | 0.50 s | `backend/build/test-results/test/TEST-com.hookrelay.http.PoolExhaustionHttpIntegrationTest.xml` |
| 19 | DB connection exhaustion | `PoolExhaustionHttpIntegrationTest#givenPoolExhausted_whenCallingEveryOperation_then503ServiceUnavailableDocumented` (R3.4) | PG+HTTP | test | passed (1) | 4.85 s | `backend/build/test-results/test/TEST-com.hookrelay.http.PoolExhaustionHttpIntegrationTest.xml` |
| 20 | RabbitMQ unavailability and recovery | `OutboxBrokerOutageFailureInjectionTest#givenBrokerPaused_whenPublishing_thenRowsReturnToPendingWithPublisherErrorAndNoneMarkedPublished` (new) | PG+RMQ+DOCKER | test | passed (1) | 2.06 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.OutboxBrokerOutageFailureInjectionTest.xml` |
| 20 | RabbitMQ unavailability and recovery | `OutboxBrokerOutageFailureInjectionTest#givenBrokerUnpaused_whenPublishing_thenBacklogDrainsAndEveryEventIsPublished` (new) | PG+RMQ+DOCKER | test | passed (1) | 3.13 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.OutboxBrokerOutageFailureInjectionTest.xml` |
| 20 | RabbitMQ unavailability and recovery | `OutboxBrokerOutageFailureInjectionTest#givenBrokerPausedDuringConsumption_whenUnpaused_thenConsumerResumesWithoutLoss` (new) | PG+RMQ+DOCKER | test | passed (1) | 1.40 s | `backend/build/test-results/test/TEST-com.hookrelay.resilience.OutboxBrokerOutageFailureInjectionTest.xml` |
| 20 | RabbitMQ unavailability and recovery | `OutboxIntegrationTest#givenBrokerPaused_whenBacklogFailsToPublish_thenAgeGrowsFromCreationOneWarnLineAndDrainedAfterResume` (R5.4b) | PG+RMQ+DOCKER | test | passed (1) | 2.13 s | `backend/build/test-results/test/TEST-com.hookrelay.outbox.OutboxIntegrationTest.xml` |
| 20 | RabbitMQ unavailability and recovery | `OutboxIntegrationTest#givenBrokerConnectionRefused_whenPublishPendingMessages_thenRowsReleasedWithSendFailedAndNoSecondBatchClaimed` (R5.1a) | PG, closed broker port | test | passed (1) | 0.07 s | `backend/build/test-results/test/TEST-com.hookrelay.outbox.OutboxIntegrationTest.xml` |
| S-A1 | Keycloak stopped | `KeycloakOutageFailureInjectionTest#givenKeycloakStopped_whenMachineAndConsoleRequestsContinue_thenMachineUnaffectedCachedKeysServeAndBackendRecoversWithoutRestart` (new) | KC+PG+RMQ+TLS+HTTP+DOCKER | e2eTest | passed (1) | 11.92 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.resilience.KeycloakOutageFailureInjectionTest.xml` |
| S-A2 | Keycloak's database connection lost | `KeycloakOutageFailureInjectionTest#givenKeycloakDatabaseRefused_whenSignInAttempted_thenSignInFailsCachedKeysServeAndSignInRecoversAfterReconnect` (new) | KC+PG+RMQ+TLS+HTTP | e2eTest | passed (1) | 0.56 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.resilience.KeycloakOutageFailureInjectionTest.xml` |
| S-A3 | JWKS endpoint slow (5 s) | `SlowJwksFailureInjectionTest#givenJwksAnswersFiveSecondsLate_whenUnknownKidWaveExceedsRequestThreads_thenEachFailsWithinTheWaitFetchesStayRateLimitedAndOthersUnaffected` (new) | KC+PG+HTTP+stub | e2eTest | passed (1) | 0.64 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.resilience.SlowJwksFailureInjectionTest.xml` |
| S-A4 | Membership removed or role lowered mid-session | `ConsoleMembershipFailureInjectionTest#givenMemberRemovedMidSession_whenSameTokenUsed_then404AndOrganizationGoneFromMe` (new) | KC+PG+HTTP | e2eTest | passed (1) | 0.31 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.resilience.ConsoleMembershipFailureInjectionTest.xml` |
| S-A4 | Membership removed or role lowered mid-session | `ConsoleMembershipFailureInjectionTest#givenRoleLoweredMidSession_whenSameTokenUsed_then403InsufficientRoleAndReadsStillAllowed` (new) | KC+PG+HTTP | e2eTest | passed (1) | 0.32 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.resilience.ConsoleMembershipFailureInjectionTest.xml` |
| S-A5 | Organization deactivated during ingestion | `ConsoleMembershipFailureInjectionTest#givenOrganizationDeactivatedDuringIngestion_whenLoadContinues_thenAcceptedEventsDeliveredAndLaterRequestsRefused` (new) | KC+PG+RMQ+TLS+HTTP | e2eTest | passed (1) | 0.98 s | `backend/build/test-results/e2eTest/TEST-com.hookrelay.resilience.ConsoleMembershipFailureInjectionTest.xml` |

Row verdicts:

| Row | Verdict | Note |
|---|---|---|
| 1 to 4, 6 to 8, 10 to 20 | covered, passed | the infrastructure of the plan's matrix, with the tests named in the table |
| 5 | covered, passed with the plan's bound (fix of R9.1-D1, pull request #86) | with the listener's fan-out transaction blocked inside a statement (`FanoutGate`) and the pgjdbc socket timeout at 3 s, the consumer paused 3.3 s after it started (bound: socket timeout 3 s + Hikari `connection-timeout` 2 s + `validation-timeout` 3 s + 5 s = 13 s; at least the socket timeout), through the `Fan-out paused` line, `hookrelay.fanout.paused` = 1 and `outcome=transient_failure`, and the first infrastructure line named `TransactionSystemException, SQLSTATE none` (the socket timeout's signature, not the pool's `08003`); during the 23 s hold nothing was rejected, fanned out or dead-lettered; afterwards exactly one fan-out. With the fix reverted the test fails (section 7) |
| 9 | covered, passed with the plan's bound (fix of R9.1-D2, pull request #84) | 429 is retryable, `Retry-After` replaces the schedule, and the retry is due at least the full 120 s after the receiver read the request (120,000 to 120,001 ms in every run) |
| S-A1, S-A2, S-A4, S-A5 | covered in process, passed | the differences from the staging procedure are in section 6, "In-process equivalents" |
| S-A3 | covered in process, passed with the amended criterion (fix of R9.1-D3, pull request #88) | with six request threads and a first wave of 18 unknown-kid requests, the pool filled, every unknown-kid request answered 401 in under 1 s (about the 100 ms wait per round), each first-wave request counted as an expired wait, one JWKS fetch, and cached-kid and machine requests sent while the pool was full answered in under 1 s |

Changes after CodeRabbit's review of pull request #92 (section 2): row 1 now calls the crashed
owner's `markPublished` while the context's publisher holds the rows `IN_FLIGHT` (the broker is
frozen during its confirm wait), so the lease-owner predicate alone must refuse it, and, after the
final independent review, its probe for the publisher's claim ignores A's rows while they are still
in flight under A; row 20's consumer test closes a `FanoutGate` before the listener starts (after
the final independent review; before it, the gate closed after the first fan-out), so the listener
is held inside its first fan-outs before the broker is frozen, and asserts that part of the stream
is still not fanned out immediately before the unpause; row 18 no longer asserts the dispatch loop's
tick count (it raced with `stop()`), only that the stopped dispatcher claimed and sent nothing; row
5's 23 s hold is measured from the pause; S-A5 waits for an accept from each load generator before
deactivating.

Divergences between the plan's expected names and the tree (plan section C was written against
`main` `6c31087`):

- Row 1: `expiredZeroSecondLeaseBecomesClaimableAgain` no longer exists; R5.1a replaced it with
  `OutboxIntegrationTest#givenExpiredInFlightLease_…`. A crashed owner's late `markPublished` now
  returns the IDs it marked (an empty list) instead of throwing `IllegalStateException`.
- S-A3: `phase-a-identity.md` section 8 restates the criterion for finding R9.1-D3 (the fix's
  documentation): each unknown-`kid` request holds a request thread for at most
  `hookrelay.console.oidc.jwks-unknown-kid-wait` (100 ms), and cached-`kid` console and machine API
  latency stay below 1 s while a wave larger than `server.tomcat.threads.max` runs;
  `tomcat_threads_busy_threads` may reach its maximum for about the wait per round of the wave.
  The test is `givenJwksAnswersFiveSecondsLate_whenUnknownKidWaveExceedsRequestThreads_…`.
- Row 4: the plan's "listener stopped after commit but before ack" is realised by closing the
  listener's broker connection while its fan-out transaction waits at a test-only gate (a trigger
  on `event_fanouts`, created in the context's own database and dropped after each test, that
  waits for an advisory lock with `lock_timeout` disabled, so the fan-out's 10 s statement and
  transaction timeouts bound the wait instead of its 2 s `lock_timeout`), so the commit lands and
  the acknowledgement meets a closed channel; the test is named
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
- Row 12: the rebound address is IPv6 loopback `::1`, refused by the production address policy,
  with a second receiver listening on it at the receiver's port, so a transport that connected to
  the rebound address would reach a real listener; the cloud metadata address cannot show that,
  because nothing listens on it on a test host. The policy's refusal of the metadata and other
  reserved ranges is covered by the address policy's unit tests.
- Row 18: before the restart the test makes the retry due and drives a claim directly
  (`DeliveryDispatcher.pollAndDispatch`), and asserts that the stopped dispatcher claimed nothing
  (its claimed-deliveries counter unchanged), left the delivery `RETRY_SCHEDULED` without a lease
  and sent nothing. The dispatch loop's tick count is not asserted (CodeRabbit comment 4892658556).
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
| 20, consumer | `OutboxBrokerOutageFailureInjectionTest#givenBrokerPausedDuringConsumption_…` | 100 events; 100 fan-outs created, 0 duplicates (logged in every run; the listener was held inside a fan-out at the `FanoutGate`, closed before the listener started, before the broker froze, with 0 of 100 fanned out at the unpause in series 10 run 1, as in runs 2 and 3, the final `clean check` and the focused re-run) |
| 4 | `ConsumerCrashFailureInjectionTest#givenListenerConnectionLostAfterCommitBeforeAck_…` | 1 redelivery, counted `outcome=duplicate`; 1 fan-out, 1 delivery (asserted) |
| S-A5 | `ConsoleMembershipFailureInjectionTest#givenOrganizationDeactivatedDuringIngestion_…` | final `clean check`: 24 requests, 16 answered 202 and all 16 delivered, 8 answered 401, no 5xx (asserted in every run; the numbers vary with timing) |

## 5. Product defects found

All three defects are fixed outside this step (test-and-docs only) and closed for this record: the
tests of rows 5 and 9 and S-A3 assert the full bounds and pass on the integration base (section 1).
The reproductions below are the results before the fixes and are kept as history; they are this
step's red-before-fix evidence for the fixes (section 9).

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
  lost or rejected, and processing resumes when the server answers (the test proved that half
  before the fix). The same driver setting governs every other database path (outbox publisher,
  dispatcher, HTTP requests); only the fan-out consumer was measured.
- **Owning step and fix.** R3.4 follow-up, pull request #86: pgjdbc `socketTimeout`
  (`DB_SOCKET_TIMEOUT_SECONDS`, 60 s by default), validated at startup. Closed for this record.
- **Two hang paths, and why the test blocks inside a statement (second review, M1).** A
  connection the pool hands out within 500 ms of its last use is not validated (Hikari 7.0.2), so
  a hang on it is a read on a connection in use, and only pgjdbc's socket timeout ends it. A
  connection idle for longer is validated first; on a hung server Hikari's `validation-timeout`
  (3 s) fails the validation, and the transaction begin fails with
  `CannotCreateTransactionException, SQLSTATE 08003` and pauses the consumer without any socket
  timeout. The first version of the fixed row 5 test reached the second path when the listener
  started more than 500 ms after the publisher last used its connection: the review showed it
  passing with the fix reverted and a 700 ms wait before `consumer.start()`. The test now holds the
  listener's fan-out transaction at a `FanoutGate` (a test-only trigger on `event_fanouts` waiting
  for an advisory lock, the same mechanism as row 4) until `pg_stat_activity` shows it waiting
  inside its insert, and only then pauses PostgreSQL, so the hang is always on a connection in use.
- **Assertion after the fix (row 5).** `DatabaseOutageFailureInjectionTest` sets
  `DB_SOCKET_TIMEOUT_SECONDS` to 3 and, with the fan-out blocked at the gate and PostgreSQL paused,
  asserts the pause within `pauseBound()` = socket timeout + `connection-timeout` +
  `validation-timeout` + 5 s (13 s here) but not before the socket timeout, and the socket
  timeout's signature in the first infrastructure line; then holds the outage to `outageHold()` =
  `pauseBound()` + the 10 s fan-out transaction timeout (23 s) with the no-reject probes, opens the
  gate after the unpause, and checks the exactly-once recovery and the gauge back to 0:

  ```java
  Poll.until(
      pauseBound(),
      Poll.DEFAULT_INTERVAL,
      "fan-out consumer paused on the database outage",
      () -> {
        if (pausedGauge() == 1.0) {
          pausedGaugeSeen.set(true);
        }
        return pausedGaugeSeen.get() && linesStartingWith(PAUSED_LINE) >= 1;
      });
  pausedAfterMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();
  assertThat(fanoutOutcome(meters, "transient_failure") - transientBefore)
      .isGreaterThanOrEqualTo(1.0);
  assertThat(fanoutOutcome(meters, "rejected")).isEqualTo(rejectedBefore);
  assertThat(fanoutOutcome(meters, "created")).isEqualTo(createdBefore);
  assertThat(fixtures.ready(DLQ)).isZero();
  assertThat(Duration.ofMillis(pausedAfterMillis))
      .as("pause after the consumer started")
      .isGreaterThanOrEqualTo(SOCKET_TIMEOUT);
  firstInfrastructureLine = firstLineStartingWith(INFRASTRUCTURE_LINE);
  assertThat(firstInfrastructureLine)
      .as("first infrastructure-failure line")
      .doesNotContain("SQLSTATE 08003")
      .containsAnyOf("SQLSTATE 08006", "TransactionSystemException");
  ```

  In series 8 and 10 and the final `clean check` the consumer paused 3,281 to 3,330 ms after it
  started, and the first infrastructure line was `Fan-out infrastructure failure
  (TransactionSystemException, SQLSTATE none)` every time: the read timed out inside the insert
  and the failed rollback replaced pgjdbc's `08006`. (Before the gate, series 7 logged
  `CannotCreateTransactionException, SQLSTATE 08006`: the read had timed out while the transaction
  began.) With the R9.1-D1 merge reverted the test fails, with and without a 700 ms wait before
  the consumer starts (section 7).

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
- **Owning step and fix.** R2.2 (`Retry-After` handling, finding H-10), pull request #84: the
  retry is never due before the receiver's instant. Closed for this record: the committed lower
  bound is the full `Retry-After`, measured from the receiver's receipt of the request, and the
  retry was due 120,000 to 120,001 ms after it in every run of series 7 and 8 and in both final
  `clean check` runs on the integration bases.

### R9.1-D3: unknown-kid requests can hold every request thread while the JWKS is slow (S-A3)

- **Reproduction.** `SlowJwksFailureInjectionTest` with `server.tomcat.threads.max` and
  `min-spare` lowered to 6, ten unknown-kid console requests sent at once while the JWKS answers
  5 s late, and, once all six request threads were busy (`currentThreadsBusy` of the
  application's Tomcat `ThreadPool` MBean), a cached-kid console request and a machine request.
  Run three times on 2026-12-11; each failed `cached.latency() < 1 s`:
  `Expecting actual: 2.005882416S to be less than: 1S` (then `2.016784708S`, sent before the
  machine request; and `2.019973042S` with the cached-kid and machine requests sent together,
  the machine request also `PT2.019820042S`). All ten unknown-kid requests answered 401 after
  about 2.02 s, one JWKS fetch was made, and a second wave of four answered 401 in 3 to 4 ms.
- **Cause.** Every unknown-kid request waits for the one in-flight JWKS fetch, up to the 2 s read
  timeout, on its request thread (Nimbus's cache refresh). The key ID is read before any
  signature check, so any client can send such tokens. A wave at least as large as
  `server.tomcat.threads.max` therefore holds every thread for about 2 s, and every other request
  on the same connector, console or machine, waits for a thread.
- **Impact.** Medium availability risk, bounded: only while the JWKS is slow (a refused
  connection fails at once, S-A1), for about the read timeout per fetch, and the refetch limit
  (two per 30 s) makes later unknown-kid requests fail in milliseconds. It contradicts S-A3's pass
  criteria "`tomcat_threads_busy_threads` below its maximum" and "machine API latency unchanged"
  for a large enough wave; section 8 of `phase-a-identity.md` does not state the wave's size.
- **Decision, owning step and fix.** The maintainer decided on 2026-12-11 that R9.1-D3 blocked S-A3
  and Gate B. Owner: Phase A step A.2; fix: pull request #88
  (`fix/auth-jwks-unknown-kid-bounded-wait`, head `07ef7ee8`): an unknown-`kid` request waits at most
  `hookrelay.console.oidc.jwks-unknown-kid-wait` (100 ms) for the shared refetch, which runs off
  the request thread, and expired waits are counted (`hookrelay.console.jwks_unknown_kid_wait_expiries`).
  The fix also restates S-A3's criterion in `phase-a-identity.md` (this record, section 3). Closed for this
  record: `SlowJwksFailureInjectionTest` runs the strong form, six request threads and a first
  wave of 18; in series 7 and 8 and both final `clean check` runs the pool filled (6 of 6 busy),
  all 22 unknown-kid requests answered 401 after at most 353 ms, the 18 first-wave requests
  counted 18 expired waits, one JWKS fetch was made, and cached-kid and machine requests sent while
  the pool was full answered in 212 to 321 ms.

## 6. Other findings (not blocking)

| ID | Finding | Proposed owner |
|---|---|---|
| O1 | Row 4: when the fan-out commit's `basic.ack` meets a closed channel, the client throws `AlreadyClosedException` (a runtime exception), not the `IOException` that `FanoutConsumer.onMessage` handles. Neither `outcome=created` nor `outcome=acknowledgement_failure` is counted (the test logged `createdCounted=0 duplicates=1`), and the container's error handler logs `Fan-out container rejected an unhandled message failure` at ERROR. No delivery is lost: the redelivery is a duplicate. The created count under-reports by one per such crash | R5.5 / R6.1 |
| O2 | `DnsPinningIntegrationTest` lines 100 and 120 verify `never()` on the two-argument `execute(HttpHost, ClassicHttpRequest)`, while the transport calls the three-argument overload (`SsrfSafeWebhookTransport` line 425), so those two checks cannot fail (audit M-27 pattern). The behaviour they mean, no connection to a refused address, is now proven at the socket by `DnsRebindingFailureInjectionTest`: a receiver listens on the refused address `::1`, and it saw no TLS handshake and no request; with the transport's address check removed, the test fails (kill check L2, section 7) | R1.2 |
| O3 | `DeliveryStoreIntegrationTest#givenStaleTokenTransition_whenFinishAttempt_thenDeliveryRowUnchanged` passed with every lease-token check of `finishAttempt` removed, the transition's included (kill check G7, section 7): the stale attempt is already `UNKNOWN`, so the `outcome = 'STARTED'` predicate refuses it first. The token fence itself is proven by `EndpointDeletionIntegrationTest#givenStaleWorker_…` (case "foreign token") | R3.2 |
| O4 | Test harness: `KeycloakTestContainer` reaches the shared PostgreSQL through Testcontainers' host-port forwarding (an `sshd` container). In stability series 2, run 2, the forwarding broke (`java.io.IOException: There was a problem while connecting to localhost:<port>`, caused by `java.net.SocketException: Broken pipe`); Keycloak's log then shows `Connection to host.testcontainers.internal:<port> refused` and it exited with code 1, so the three identity classes failed in `@BeforeAll` before any scenario ran (section 8). Putting Keycloak and PostgreSQL on a Testcontainers network would remove the forward | test harness (A.1 owner) |
| O5 | Test harness: the Keycloak test container's HTTP listener uses the fixed host port 18180 (its issuer URL). Docker releases the port while S-A1 has the container stopped, so another process (another session's test JVM, for example) can take it and the restart fails. `KeycloakSessions.startContainer()` now checks the port first and fails with `IllegalStateException: Keycloak was stopped and cannot start again: Keycloak's test issuer http://localhost:18180 needs host port 18180 on the loopback interface, which is in use; stop the process holding it` (shown once in a scratch run that held the port during the restart), and names the port again if `docker start` fails. No clash occurred in the recorded runs. A per-JVM issuer port would remove the risk | test harness (A.1 owner) |
| O6 | Environment, fixed in the test harness: the Cisco Secure Client on this machine listens on many ephemeral ports of `127.0.0.1` (for example `127.0.0.1:51967`, seen with `lsof -nP -iTCP -sTCP:LISTEN`). Spring Boot's random server port bound the wildcard address, so Tomcat could start on a port that a loopback-bound process already held, and the test's client then reached that process. In series 7, run 2, the S-A1/S-A2 context's Tomcat started on port 51967, held by the Cisco client: both tests' first console request failed (`HttpTimeoutException: request timed out`; `IOException: HTTP/1.1 header parser received no bytes`, caused by `SocketException: Connection reset`) before any fault was injected. The R9.1-D3 fix hit the same kind of collision. After the second review, `application-test.yml` sets `server.address: 127.0.0.1` for every test context (the system then assigns a random port that is free on loopback), and `ConsoleHttp`, `MachineHttp` and the tests' own HTTP clients connect to `http://127.0.0.1:<port>`; series 8 and the final `clean check` ran with it. Not a product defect | test harness (this step) |
| O7 | Not this step's code: in four runs of the whole `scripts` unit-test discovery (the integration bases and `a52ab44b`), `test_unlock.UnlockFailureTest.test_givenSessionHangsUpDuringTheRender_whenUnlockEnds_thenNoIdentityOrDecryptedStoreIsLeft` failed (`AssertionError: 0 == 0`), while it passed alone (3 of 3), in its own module (32 of 32) and in the discovery on the tested commit (1,011 tests, `OK`). It looks order- or load-dependent; `main` added 34 script tests since `6af7b06f` (pull request #83). Not investigated further | owner of the host unlock script (`scripts/test_unlock.py`) |

**CodeRabbit's review of pull request #92** (ten comments, all Minor; each verified against the
code; all ten valid and fixed, one commit per file):

| Comment | Finding | Fix |
|---|---|---|
| 4892658468 | S-A5's latch counted accepts across both generators; a generator whose first request landed after the deactivation (a correct 401) failed the ordering check | `test(resilience): wait for an accept from each S-A5 generator before deactivating` |
| 4892658478 | row 5's hold was measured from before the listener started, so the 23 s could be about 19 s of pause | `test(resilience): measure row 5's held outage from the pause` |
| 4892658487 | a failed IPv6 bind left `forbiddenListener` null and `@AfterEach` leaked the IPv4 receiver | `test(resilience): close row 12's receivers even if one failed to start` |
| 4892658502 | after a failed S-A2 assertion, `finally` skipped the recovery wait | `test(resilience): wait for Keycloak after a failed S-A2 assertion` |
| 4892658512 | row 20's recovery and seeding polls ran on the polling thread and could overrun their loop's deadline | `test(resilience): bound row 20's polls and hold its consumer during the pause` |
| 4892658520 | row 20's consumer check measured progress when the pause began; a listener that drained its prefetch during the pause would hide a failed recovery | the same commit: `FanoutGate` holds the listener, and part of the stream must still be open at the unpause; after the final independent review, `test(resilience): close row 20's fan-out gate before the listener starts` closes the gate before the listener starts (section 7) |
| 4892658532 | row 1's stale `markPublished` ran after B had published, so the `IN_FLIGHT` predicate refused it first | `test(resilience): fence row 1's stale mark while the rows are in flight under B`; after the final independent review, `test(resilience): ignore the crashed owner while row 1 waits for B's recovery` (mutation proof and repeated runs in section 7) |
| 4892658543 | the fixtures' `RabbitAdmin.initialize()` declared nothing outside Spring | `test(resilience): drop the fixtures' no-op RabbitAdmin initialize` |
| 4892658556 | row 18's tick-count check raced with `stop()`, which waits for reservations, not for a round's metric | `test(resilience): stop asserting row 18's dispatch tick count` (mutation proof in section 7) |
| 4892658571 | the record named the integration base's tree, not the tested commit, and left two comparison placeholders unnamed | this record: section 1 names the tested commit, its tree and the earlier rounds' tested heads; section 2 names the comparison SHAs |

**In-process equivalents of the identity scenarios** (section 8 of `phase-a-identity.md` allows
them where it names them):

- S-A1: `docker stop` and `docker start` of the Keycloak container (same container, database and
  fixed port 18180) instead of `docker compose stop keycloak`; the outage lasts seconds, not 15
  minutes, and the JWKS cache is 2 s instead of 5 minutes, so "after the cache expired" is reached
  in about 2.5 s; the outage tolerance keeps its 1-hour default. The sign-in host's 502 is the
  Caddy edge of the staging stack; in process, the token endpoint refuses the connection.
- S-A2: Keycloak's database refuses every connection (`ALTER DATABASE … ALLOW_CONNECTIONS false`)
  and its sessions are terminated, the alternative section 8 names to disconnecting the `data`
  network; Keycloak's readiness answered 503 within 30 ms (at most 27 ms in the recorded runs), and
  sign-in was served again without a restart: in most runs at the first attempt, under 100 ms after
  the database accepted connections; when that attempt failed, at the next attempt of the test's
  1 s poll (1,097 ms in series 6 run 3, 1,100 ms in series 10 run 2). The Docker health status is
  not observed: the test container has no Docker health check.
- S-A3: a slow stub in front of the real Keycloak JWKS (`DelayedJwksProxy`, 5 s), as section 8
  allows, instead of `tc qdisc … netem delay 5s`, and Tomcat with six request threads instead of
  48, so that a wave larger than the pool is 18 requests rather than more than 48. Once the first
  wave of 18 unknown-kid requests fills the six threads (`currentThreadsBusy` of the application's
  Tomcat `ThreadPool` MBean, sampled every 5 ms), a cached-kid and a machine request are sent
  together, then four more unknown-kid requests (results in section 5, R9.1-D3).
- S-A4 and S-A5: as specified, through the console API with real Keycloak tokens; the endpoint is
  created through the production endpoint service because the receiver's port must be stored
  (ruling X-01); the load generator is two threads, not R5.4's load profile.

## 7. Kill checks (criterion 4)

Each defect was re-introduced in a scratch worktree (`git worktree add --detach`) of the tested
commit (section 1), whose production code is `main` `e30ea851`'s unchanged. Only its regression test
was run with `./gradlew test --tests '<test>'`, the failing assertion was recorded and the file
restored (`git diff --quiet` confirmed a clean tree after each check); the worktree was removed
afterwards. Nothing of it is committed. The first round, on `321988f1`, and the second, on
`6af7b06f`, gave the same verdicts for the six plan checks. The table below is the final round, on
the tested commit (section 1); a round on `2327aeb7` before the CodeRabbit commits gave the same
verdicts for the six plan checks and both row 5 checks, and a round on `a52ab44b`, before the final
independent review's two test fixes, the same verdicts for all ten. (On the local integration bases
only the row 5 checks ran.)

Final round, on the tested commit:

| Check | Re-introduced defect | Regression test run | Result | Failing assertion (excerpt) |
|---|---|---|---|---|
| C-01 | `SsrfSafeWebhookTransport`: `HttpsSupport.getDefaultHostnameVerifier()` replaced by `HttpsURLConnection.getDefaultHostnameVerifier()` | `SsrfSafeWebhookTransportTlsIntegrationTest#givenValidCertificateForOriginalHost_whenSendToPinnedIp_thenReturns2xx` | killed | `TransportException: TLS failed: Certificate for <receiver.test> doesn't match any of the subject alternative names: [receiver.test, 127.0.0.1]` |
| H-02 | `ApiKeyAuthenticationFilter` given `shouldNotFilter` returning `!request.getRequestURI().startsWith("/v1/")` (the raw-URI exemption) | `HttpSecurityIntegrationTest#givenPathParameterInPrefix_whenPostWithoutKey_thenFilterRejects401WithChallenge`, `#givenPercentEncodedPrefix_whenPostWithoutKey_thenFilterRejects401` | killed (both) | `expected: 401 but was: 400` twice; for `/%76%31/events` the body is the controller's `Request validation failed`, so the request reached the controller unauthenticated |
| H-04 | `SsrfSafeWebhookTransport`: the total-deadline watchdog schedules a no-op instead of `httpPost::abort` | `SsrfSafeWebhookTransportDeadlineIntegrationTest#givenSlowDripBody_whenSend_thenAbortedWithinTotalTimeoutPlusGrace` | killed | `AssertionError: send() did not return within PT4S` |
| H-07 | `EndpointService.deleteEndpoint`: the `endpoints` row locked before the dispatch-control row (reverse order) | `EndpointDeletionLockOrderIntegrationTest` (all ten) | killed (4 of 10 failed) | `givenClaimTransactionHoldsEndpointControlRow_…thenDeleteWaitsThenCompletesWithoutDeadlock`: `Expecting value to be true but was false`; `givenPatchUrlAndDeleteRace_…`: `round 1 racer failed`; `givenReplayHoldsEndpointRowShared_…` and `givenEndpointRowHeldByAnotherSession_…`: `Expecting value to be false but was true` |
| G3 | `OutboxStore.markPublished`: `AND locked_by = ?` replaced by `AND (locked_by = ? OR true)` | `OutboxStoreIntegrationTest#givenLeaseStolenForOneRow_whenMarkPublishedBatch_thenOnlyOwnedRowsPublishedAndLossReported` | killed | `Expecting actual: [<3 ids>] to contain exactly in any order: [<2 ids>] but the following elements were unexpected: [<the stolen row>]` |
| G7 (complete form) | `DeliveryStore.finishAttempt` with no lease-token check at all: the ownership test reduced to status and expiry, the attempt update's `lease_token = ?` neutralised (`(lease_token = ? OR true)`), and `null` passed as the fence token to `transition()`, which neutralises the transition's `(lease_token = ?::uuid OR ?::uuid IS NULL)` predicate | `EndpointDeletionIntegrationTest#givenStaleWorker_whenFinishAttemptAfterDeletion_thenFencingStillRejects` (and `DeliveryStoreIntegrationTest#givenStaleTokenTransition_…`) | killed (case "foreign token") | `AssertionFailedError: Expecting value to be false but was true`: `finishAttempt` accepted the stale worker's result. The case "expired lease" and the `DeliveryStoreIntegrationTest` test passed (O3) |
| Row 1 (CodeRabbit comment 7) | the G3 mutation above | `PublisherCrashFailureInjectionTest` | killed (row 1; row 2 passed, as expected; in the repeated form below, 20 of 20 repetitions) | `Expecting empty but was: [<five ids>]`: the crashed owner's late `markPublished` marked the rows another owner held `IN_FLIGHT` |
| Row 18 (CodeRabbit comment 9) | both `running` guards of `DeliveryDispatcher` removed: the one in `pollAndDispatch` and the one in `reserveWorkers` | `RestartDuringBackoffFailureInjectionTest` | killed | `AssertionFailedError: [deliveries claimed while stopped] expected: 1.0 but was: 2.0`. Removing only the `pollAndDispatch` guard (the earlier L3 check) no longer fails since the tick-count assertion was dropped: `reserveWorkers` still refuses the claim, so the stopped dispatcher still claims and sends nothing, which is what the test proves (run on `a52ab44b` before its kill-check round: passed) |
| Row 5 (second review M1) | the R9.1-D1 merge reverted (`git revert --no-commit -m 1 ab3dbe99`; `ContainerPause.java` kept for the tests) | `DatabaseOutageFailureInjectionTest` | killed | `AssertionError: fan-out consumer paused on the database outage not satisfied after PT13.002052708S` |
| Row 5, the same with a 700 ms wait before `consumer.start()` | as above, plus the review's delay | the same | killed | `… not satisfied after PT13.002767792S` |

From the `6af7b06f` round, not repeated (the code they mutate is unchanged on `main`):

| Check | Re-introduced defect | Regression test run | Result | Failing assertion (excerpt) |
|---|---|---|---|---|
| G7, without the transition's fence | the ownership test and the attempt update's predicate as in G7; `transition()` still gets the worker's token | the G7 tests | killed (case "foreign token") | `IllegalStateException: Delivery transition was fenced`: the transition's own token predicate refused it |
| G7, plan's literal form | only the attempt update's `lease_token = ?` neutralised | the G7 tests | survived | expected: `finishAttempt` is still fenced on the token by its ownership test (`owns`) and by the transition's token predicate, so the defect is not re-introduced by this edit alone |
| Row 12 (review L2) | `SsrfSafeWebhookTransport`: the address-policy check of every resolved address replaced by a null check | `DnsRebindingFailureInjectionTest` (both) | killed (1 of 2) | `givenNameRebindsToForbiddenAddressAfterRegistration_…`: `Expecting actual not to be null`: no rejection was thrown, the send to the listener on `::1` succeeded. The first-answer test passed, as expected |
| Control for row 5 (integration base) | the 700 ms wait with the fix present | `DatabaseOutageFailureInjectionTest` | passed | pause after 3,351 ms, `TransactionSystemException, SQLSTATE none` |

Order dependence of row 20 (review H1), not a product kill check: before the fix, the
pre-review test code with `junit.jupiter.testmethod.order.default=org.junit.jupiter.api.MethodOrderer$MethodName`
(a scratch `junit-platform.properties`, not committed) failed
`OutboxBrokerOutageFailureInjectionTest#givenBrokerUnpaused_…` with `Expecting actual: [<ten ids>…`:
the outage test's ten PENDING rows of another project were published into it. With the fix
(`ResilienceFixtures.reset()` before and after each test), the seven `test` classes of the
package passed with `MethodOrderer$MethodName` (the outage test before the unpaused one) and with
`MethodOrderer$Random` (seed 9104), 15 of 15 each time.

Row 1's probe for the publisher's claim (final independent review, F1), not a product kill check:
the probe ran at once, while A's expired rows were still `IN_FLIGHT` under A, so it could return A
before B's lease recovery ran. Each form below ran in a scratch worktree of the tested commit with
the row 1 test made `@RepeatedTest(20)` (not committed), with `./gradlew test --tests
'com.hookrelay.resilience.PublisherCrashFailureInjectionTest' --rerun-tasks` (row 2 ran once each
time and passed):

| Form | Exit | Result |
|---|---|---|
| the probe before the fix (`a52ab44b`'s test file) | 1 | 18 of 20 passed; repetitions 5 and 10 failed with `Expecting actual: "r91-crashed-publisher-a" not to be equal to: "r91-crashed-publisher-a"` (the review's failure) |
| the probe with the fix (it ignores A) | 0 | 20 of 20 passed |
| the probe with the fix and the G3 mutation (`AND (locked_by = ? OR true)` in `OutboxStore.markPublished`) | 1 | 20 of 20 failed with `Expecting empty but was: [<five ids>]`: A's late `markPublished` marked the rows B held `IN_FLIGHT` |

Row 20's gate order (final independent review, its optional recommendation), not a product kill
check: the consumer test closed its `FanoutGate` only after the first fan-out, so a listener that
finished the stream in between left no fan-out at the gate. The test now closes the gate before
`consumer.start()`. Each form ran in a scratch worktree of the tested commit (not committed), with
`./gradlew test --tests 'com.hookrelay.resilience.OutboxBrokerOutageFailureInjectionTest.givenBrokerPausedDuringConsumption_whenUnpaused_thenConsumerResumesWithoutLoss' --rerun-tasks`:

| Form | Exit | Result |
|---|---|---|
| the order before the fix (`a52ab44b`'s test file), with the race forced: a wait until the listener had handled all 100 before the gate closed | 1 | `listener's fan-out transaction waiting at the gate not satisfied after PT10.001084667S` |
| the order with the fix, with a comparable delay: 2 s between `consumer.start()` and the check that a fan-out waits at the gate | 0 | passed; `handledAtPause=0 fannedOutBeforeUnpause=0 created=100 duplicates=0` |
| the order with the fix and the gate neutralised (the trigger function's `pg_advisory_xact_lock_shared` replaced by a no-op `PERFORM`) | 1 | `listener's fan-out transaction waiting at the gate not satisfied after PT10.0007015S`: the test cannot pass without a fan-out held before the pause |

## 8. Stability runs (criterion 3)

Command, from `backend/`, each time:
`./gradlew test --tests 'com.hookrelay.resilience.*' e2eTest --tests 'com.hookrelay.resilience.*' --rerun-tasks`
(15 tests in `test`, 6 in `e2eTest`). Every run is listed, the failed ones included. Series 1 to 5
ran on `321988f1` before the review; series 6 ran on `6af7b06f` with the review fixes; series 7 ran
on a first integration base with the full-strength bounds of rows 5 and 9 and S-A3; series 8 ran on
the second integration base after the second review's fixes; series 9 ran on `2327aeb7` (pull
request #92 on `main` `e30ea851`) and series 10, the final one, on the tested commit with the
CodeRabbit commits and the final independent review's two test fixes. An earlier series 10 on
`a52ab44b`, before those two fixes, was 3 of 3 green (2m 2s, 2m 9s, 2m 5s; row 20 held with 2, 4 and
2 of 100 fanned out at the unpause); it is superseded by the series below.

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
| 5 | final before the review | 1 | 21 of 21 passed | 1m 37s | |
| 5 | | 2 | 21 of 21 passed | 1m 34s | |
| 5 | | 3 | 21 of 21 passed | 1m 35s | |
| 6 | rebased onto `6af7b06f`, with the review fixes | 1 | 21 of 21 passed | 2m 9s | row 5 holds its outage for about 20 s |
| 6 | | 2 | 21 of 21 passed | 2m 12s | |
| 6 | | 3 | 21 of 21 passed | 2m 6s | |
| 7 | first integration base, full-strength bounds of rows 5 and 9 and S-A3 | 1 | 21 of 21 passed | 2m 3s | row 5 paused 3,271 ms after start; S-A3 cached-kid 285 ms, machine 212 ms |
| 7 | | 2 | **failed**: `KeycloakOutageFailureInjectionTest`, both tests | 2m 8s | environment (O6): that context's Tomcat started on port 51967, which the Cisco Secure Client held on `127.0.0.1`; the first console request of each test failed before any fault was injected. The other 19 passed |
| 7 | | 3 | 21 of 21 passed | 2m 2s | |
| 7 | | 4 | 21 of 21 passed | 2m 0s | run because run 2 failed |
| 8 | current integration base, second review's fixes (final) | 1 | 21 of 21 passed | 2m 8s | row 5 paused 3,321 ms after start, `TransactionSystemException`; S-A3 cached-kid and machine 308 ms |
| 8 | | 2 | 21 of 21 passed | 2m 12s | |
| 8 | | 3 | 21 of 21 passed | 2m 19s | |
| 9 | `2327aeb7` on `main` `e30ea851`, before the CodeRabbit commits | 1 | 21 of 21 passed | 2m 8s | |
| 9 | | 2 | 21 of 21 passed | 2m 2s | |
| 9 | | 3 | 21 of 21 passed | 2m 5s | |
| 10 | tested commit, with the CodeRabbit commits and the final independent review's two test fixes (final) | 1 | 21 of 21 passed | 2m 11s | row 5 paused 3,306 ms after start; row 20 consumer held with 0 of 100 fanned out at the unpause |
| 10 | | 2 | 21 of 21 passed | 2m 9s | row 20: 0 of 100 at the unpause; S-A2 sign-in served again 1,100 ms after the database came back |
| 10 | | 3 | 21 of 21 passed | 2m 9s | row 20: 0 of 100 at the unpause |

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

Series 6 needed no fix, and series 7 none in the code: run 2's failure is the port collision of O6,
identified with `lsof` while the Cisco client still held the port, and run 4 replaced it, so series
7 had three green runs of four, not three in a row. After the second review the test servers bind to
`127.0.0.1` (O6), and series 8 is 3 of 3 consecutive green runs on the final test code of that
round. Series 9 and the earlier series 10 on `a52ab44b` had no failure, but the final independent
review's twenty repeated runs of row 1 found its probe race (2 of 20 failed; section 7), which those
series had not hit; its fix and row 20's gate order are in the tested commit. Series 10 is 3 of 3
consecutive green runs on the tested commit, followed by the green final `clean check` (section 2):
criterion 3 is met as written by series 10. The earlier series are recorded above with their causes.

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
| R9.1-D1 | R3.4 follow-up, pull request #86 | this record, section 5: the plan-form row 5 test failed twice on 2026-12-10 (`fan-out consumer paused on the database outage not satisfied after PT10.0…S`), with a thread dump; the same assertion passes on the integration base |
| R9.1-D2 | R2.2, pull request #84 | this record, section 5: the strict row 9 bound failed twice (`Expecting actual: 1M58.999733S to be greater than or equal to: 1M59S`); the full bound passes on the integration base |
| R9.1-D3 | A.2, pull request #88 | this record, section 5: the strong S-A3 form failed three times on 2026-12-11 (`Expecting actual: 2.005882416S to be less than: 1S`); it passes on the integration base |

The kill checks of section 7 are this step's own evidence that the regression tests for C-01, H-02,
H-04 and H-07 fail with their defect present; they are not red-before-fix records of the owning
steps.

## 10. Gate B assessment

| # | Criterion | Status |
|---|---|---|
| 1 | Every row has an executed test with the matrix infra | met on `main` `e30ea851` with the three fixes merged (section 3): every row and S-A1 to S-A5 executed and passed, rows 5 and 9 and S-A3 with their full bounds |
| 2 | `clean check` green, 0 failed, 0 skipped | met on the tested commit (section 2) and in CI in a single attempt on the pushed head `99f21976` (Verify run 48945310788; section 12) |
| 3 | Resilience package 3 of 3 green with `--rerun-tasks` | met as written by series 10: 3 of 3 consecutive green runs on the tested commit (section 8) |
| 4 | All six kill checks fail with their defect | met on the tested commit: C-01, H-02, H-04, H-07, G3 and G7 (complete form) killed; the plan's single-predicate form of G7 survives because the defect is not re-introduced by it (section 7). Row 5 also fails with the R9.1-D1 fix reverted, with and without the review's 700 ms delay |
| 5 | Only `backend/src/test/**` and `docs/**` changed | met by maintainer approval (2026-12-11): the maintainer approved the change to `backend/test-shards.txt`, the one file outside the plan's paths, and accepted that it meets this criterion. CI does not require it (unassigned, the classes would run in shard 3, which `check-test-shards.py` accepts); it places the six context-starting classes in shard 2 (section 2) |
| 6 | No Mockito in `com.hookrelay.resilience` | met (grep: no output) |
| 7 | No `Thread.sleep` in the new tests | met (grep: no output; waits use `Poll`, latches and `ScheduledExecutorService`) |
| 8 | Every `@Test` named `given…_when…_then…` | met (grep and a parse of all 21) |
| 9 | Duplicate counts for rows 2, 7 and 20 as numbers | met (section 4) |
| 10 | Red-before-fix links or "not verified" | met (section 9) |

**Decision: PASS (addendum of 2026-12-12, section 12).** On `main` `e30ea851`, with the three
fixes merged, every row is executed and none is blocked; criteria 1, 3, 4 and 6 to 10 are met as
written; criterion 5 is met by maintainer approval (2026-12-11); criterion 2 is met on the tested
commit locally and in CI in a single attempt on the pushed head (Verify run 48945310788).

No production code was changed in this step.

## 11. NOT VERIFIED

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
- **Row 20, acknowledged messages before the outage.** The consumer test closes its gate before the
  listener starts, so no fan-out completes before the broker freezes: it proves recovery of
  delivered-but-unacknowledged and queued messages, not of a stream with some messages already
  acknowledged. Earlier forms of the test, up to the earlier series 10 on `a52ab44b`, had part of
  the stream handled when the broker froze (section 8).
- **Earlier kill-check forms on `main`.** The G7 variants without the transition's fence and in the
  plan's literal form, and the row 12 check, ran in the `6af7b06f` round only (section 7).
- **S-A3 at 48 threads.** The strong form runs with six request threads and a wave of 18; a wave
  of more than 48 against the default pool was not run.
- **Port 18180 clash.** The clear failure of `KeycloakSessions.startContainer()` on a taken port
  was shown once in a scratch run; no recorded run met a real clash.
- **Row 5, other database paths.** This suite pauses the database against the fan-out consumer
  only; the outbox publisher and dispatcher were not paused against a hung database here (the
  R9.1-D1 fix's own tests cover the HTTP path, `DatabaseHangHttpIntegrationTest`).
- **Load.** No capacity or soak measurement (R5.4, R9.3); the identity load generator ran two
  threads for about a second.
- **`dependencyCheckAnalyze`, Trivy and the image builds.** Not run: this change adds no dependency,
  changes no lockfile, verification metadata, Dockerfile or plugin, and builds no image.
- **`scripts/check-frontend-sbom.py`.** Not run (section 2).

## 12. Addendum (2026-12-12): CI on the pushed head

The maintainer applied the final round's commits to pull request #92 with `git am` (head
`fbc61e68`, tree `5cc07437`, the reviewed evidence commit's tree; `fbc61e68~1^{tree}` is
`4678e635`, the tested tree of section 1).

**First run, not counted.** Verify run
[48881483125](https://github.com/Lord-Lava/hookrelay/actions/runs/48881483125) on `fbc61e68`:
attempt 1 (2026-12-11 21:40:01 to 21:54:18 UTC) `failure`, only in `frontend-e2e (chromium, 1)`,
where the dashboard test `a11y.spec.ts:331`
(`givenMenusDialogsTooltipAndProblemViews_whenScannedWithAxe_thenNoSeriousOrCriticalViolations`)
timed out waiting for a time's tooltip, and in `build`, which requires every job. This pull request
changes no frontend file (`git diff --stat e30ea851 fbc61e68 -- frontend` is empty). The cause, diagnosed from the component, the stylesheet and the log (not
reproduced), was a race in that test: it hovered before the page had hydrated, and the tooltip
opens from React's mouseenter handler. Attempt 2, a re-run of the two failed jobs, was `success`.
The maintainer decided on 2026-12-12 that Gate B needs a Verify run that is green in a single
attempt, so this run is recorded but not counted.

**Counted run.** The test fix merged into `main` as pull request #93 (`df85df0b`), and the
maintainer rebased this branch onto it. The pushed head is
`99f21976a2c283be5aed4fc9ae35010dbc169283` (`99f21976`, this record's commit before this addendum).
Its `backend/` and `docs/` trees equal those of `fbc61e68`
(`git diff --quiet fbc61e68 99f21976 -- backend docs` exits 0), and
`git diff --stat 4678e635 99f21976~1` lists only pull request #93's four added lines in
`frontend/e2e/a11y.spec.ts`; `99f21976~1^{tree}` is `d78153d8`.

| Field | Value |
|---|---|
| Run | Verify run [48945310788](https://github.com/Lord-Lava/hookrelay/actions/runs/48945310788), event `pull_request`, head `99f21976` |
| Attempt | 1 (the only one), started 2026-12-12 07:08:20 UTC, finished 07:22:40 UTC, conclusion `success` |
| Jobs | `changes`, `gradle-dependencies`, `osv-lockfile`, `static-analysis`, `static-analysis-typescript`, `frontend`, `dependencies`, `test-shard-1`, `test-shard-2`, `test-shard-3`, `checks`, `images`, `image-smoke`, `image-scans`, `image-topology`, `frontend-e2e` (chromium 1 and 2, firefox 1 and 2) and `build` all `success`; `cache-prune` skipped (`main` only) |
| Test counts | from the run's `junit-xml-shard-1` to `junit-xml-shard-3` artifacts (`gh run download 48945310788 -n junit-xml-shard-1 -n junit-xml-shard-2 -n junit-xml-shard-3`, summed from `TEST-*.xml`): `testShard1` 12 files, 288 tests; `testShard2` 21 files, 528 tests; `testShard3` 191 files, 3,420 tests; together `test` 224 files, 4,236 tests (15 in the seven `test` classes of `com.hookrelay.resilience`); `e2eTest` 16 files, 49 tests (6 in the three identity classes); 0 failures, 0 errors, 0 skipped in each, the same counts as the final local `clean check` (section 2) |
| CodeQL | check run on `99f21976`: `neutral` ("1 configuration not found": the `release.yml` `static-analysis` configuration on `main` is absent from the pull request's analysis); not a pass, not part of Verify and not a Gate B criterion |

With this run, criterion 2 is met in CI on the pushed head in a single attempt with 0 failed and 0
skipped tests, and Gate B is PASS
(section 10 and the summary above). The two CI items of section 11 are closed by this addendum.
