# Email failure injection: the lost outcome (E6 review fix, core M1)

This record follows [`VERIFICATION_POLICY.md`](../VERIFICATION_POLICY.md). It covers the two
deterministic proofs of the lost outcome that the independent review of E6 asked for
([`EMAIL_PLAN.md`](../EMAIL_PLAN.md) E6, Section 7.4, requirement R5) and the kill checks that show
they can fail. Everything that did not run is listed under [NOT VERIFIED](#not-verified).

## Record

| Field | Value |
|---|---|
| Branch | `feature/transactional-email` |
| Tested tree | `d63abe2b` with this commit's change to `EmailFailureInjectionIntegrationTest` applied (the commit that adds this record; production code unchanged) |
| Date | 2026-12-12 (UTC) |
| Environment | macOS 27.2.1 (Darwin 27.2.0, arm64); OpenJDK 25.0.2 (Homebrew build); Gradle 9.9.3 (the committed Wrapper, `--no-daemon --no-build-cache`); Docker Engine 29.9.3 (Docker Desktop, linux/arm64) |

## What the tests prove

- `givenOutcomeWriteLostAfterProviderAccepted_whenRetried_thenSameKeySameBytesAndOneEmail`: the
  repository's `markSent` throws `DataAccessResourceFailureException` once, before its statement
  runs, after the fake provider accepted. The row is `RETRY_SCHEDULED` after the tick; after the
  backoff the retry carries the same `Idempotency-Key`, the same provider-relevant headers and the
  same bytes; the fake's mailbox holds one email; the row ends `SENT` with the first provider ID.
- `givenWorkerCrashAfterSendBeforeStatusWrite_whenAnotherInstanceRecovers_thenSameKeyAndOneEmail`:
  a sender that throws an `Error` after the fake accepted leaves the row `SENDING`; after the lease
  another instance recovers and resends it with the same key and bytes; one email; `SENT` with the
  first provider ID.
- `givenDatabasePausedAfterProviderAccepted_whenOutcomeWriteHangs_thenOneEmailAndAnyRetryWithSameKey`
  is kept as a smoke test only: with a real `docker pause` the buffered write may still be applied,
  so its path is not deterministic.

## Commands and results

All from `backend/`.

| # | Command | Change applied | Exit | Result |
|---|---|---|---|---|
| 1 | `./gradlew test --tests 'com.hookrelay.notification.EmailFailureInjectionIntegrationTest'` | none | 0 | 10 tests, 0 failures, 0 errors, 0 skipped |
| 2 | the same | kill check A: `ResendClient` sends `idempotencyKey + "-" + System.nanoTime()` as the `Idempotency-Key` | 1 | 10 tests, 5 failed: both new tests (`assertSameRequestTwice`, two requests with the message's key expected), the pause smoke test, `givenCrashAfterSendThenExpiryPassed…` and `givenTwoInstancesWithDifferentFromConfig…` |
| 3 | the same | kill check B: `EmailDispatchJob.unexpectedFailure` fails the row instead of scheduling the retry | 1 | 10 tests, 1 failed: `givenOutcomeWriteLostAfterProviderAccepted…` (the row is not `RETRY_SCHEDULED` after the lost write) |

Each kill-check change was reverted with `git checkout` before the next command.

## NOT VERIFIED

- CI: these runs are local; the branch was not pushed.
- The full `clean check` of the branch is reported in the branch's completion report, not here.
