# Verification-record policy

A verification record states what was executed against which commit and what happened. The
audit ([`PRODUCTION_READINESS_AUDIT.md`](PRODUCTION_READINESS_AUDIT.md), finding M-28) found
records that contained an unfilled template token, a workstation path, the same test count for
two different commits, and claims about TLS verification and locking that no listed command had
exercised. This policy (remediation step R7.4) applies to every new record: verification
documents under `docs/`, the completion report in a pull-request description, and the evidence
documents of remediation Phase 9 under `docs/verification/`.

## Required content

| Field | Rule |
|---|---|
| Commit | The full or abbreviated SHA that was verified. A record covers exactly that commit. |
| Date | UTC date of the run. |
| Environment | Operating system, JDK build (`java -version`), Gradle version, Docker Engine version, and for CI the runner image. |
| Commands | Each command exactly as run, with its working directory. A local substitute for a CI command (for example a locally built image instead of `docker build backend`) is named as a substitute. |
| Exit status | The exit status or outcome of each command. |
| Test counts | `tests`, `failures`, `errors` and `skipped` per Gradle test task (`test`, `e2eTest`), summed from the JUnit XML in `backend/build/test-results/<task>/TEST-*.xml` (CI runs `test` as the shard tasks `testShard1` to `testShard3`, whose totals add up to `test`'s, and uploads their XML, with `e2eTest`'s, as the `junit-xml-shard-1` to `junit-xml-shard-3` artifacts). Never copied from an earlier record or estimated. |
| CI run | The GitHub Actions run URL when the record relies on CI. |
| NOT VERIFIED | An explicit list of checks that did not run or could not run, with the reason (for example "dependencyCheckAnalyze: not verified locally, no NVD_API_KEY"). A check that did not run is never reported as passed. |

A statement about runtime behaviour ("TLS hostnames are verified", "claims skip locked rows")
belongs in a record only when a listed command exercised it; name the test class or CI step that
did. Otherwise put it in the NOT VERIFIED list or leave it out.

## Forbidden content

- Template tokens and placeholders: a line that is only an `UPPER_SNAKE` word, mustache
  expressions, to-do markers, filler text.
- Workstation paths (`/home/<user>/`, `/Users/<user>/`) and machine-specific temporary paths.
- Claims about behaviour that no listed command exercised, and results inferred from a different
  commit.
- AI-generation markers and attribution footers.

## Immutability

A record is never rewritten after it is merged. A correction is a dated addendum below the
original text ("Correction (2026-11-23): ..."). A claim refuted later stays in place, struck
through (`~~...~~`), followed by the finding or step that refuted it. Results that were never
recorded are stated as never recorded; they are not reconstructed. The Phase 3 records
(`PHASE_3_STEP_1_VERIFICATION.md` to `PHASE_3_STEP_5_VERIFICATION.md` and
`PHASE_3_DELIVERY_ENGINE.md`) carry such banners.

## Enforcement

- Mechanical: `python3 scripts/check-docs-placeholders.py` runs first in the CI `build` job and
  rejects template tokens, mustache expressions, to-do markers, workstation paths, filler text and
  relative links whose target does not exist ([`testing.md`](testing.md), "CI gates").
- Review: the pull-request checklist in [`CONTRIBUTING.md`](../CONTRIBUTING.md) requires the
  reviewer to compare the record's counts with the JUnit XML artifact and its claims with the
  commands it lists.
