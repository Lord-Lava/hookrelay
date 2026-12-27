# Dependency update procedure

Remediation step R8.7 (AGENTS.md 4.3, 4.4, 4.6). Dependabot opens the pull requests; a maintainer makes them
mergeable. Dependabot does **not** regenerate `backend/gradle.lockfile`, `backend/buildscript-gradle.lockfile`,
`backend/settings-gradle.lockfile` or `backend/gradle/verification-metadata.xml`, so a Gradle pull
request that changes a version fails `clean check` until those files are refreshed. Nothing merges
on a red build, and no lock or metadata change is committed without review.

## What Dependabot proposes

Configuration: `.github/dependabot.yml` (weekly, prefix `chore(deps)`, label `dependencies`).

| Ecosystem | Directories | Grouping and limits |
|---|---|---|
| gradle | `/backend` | One group `gradle-routine` for patch and minor updates (one lock refresh). Spring Boot (plugin and BOM) is excluded from the group and arrives individually; Spring Boot major versions are ignored (a framework major is a maintainer decision with AGENTS.md 2.2 evidence). A Boot minor, such as 4.1 to 4.2, still arrives individually and needs the same evidence. |
| github-actions | `/` | CodeQL actions grouped. Actions are pinned by commit SHA; the pull request must keep the SHA and the version comment. |
| docker | `/backend`, `/deploy/postgres`, `/postman/newman` | Tag and digest together. |
| docker-compose | `/`, `/deploy`, `/deploy/staging-receiver` | Tag and digest together (`scripts/check-image-pins.py`). |

## Refresh procedure for every Gradle pull request

Run from the pull request branch, using the committed Wrapper.

1. `cd backend && ./gradlew --no-daemon dependencies --write-locks` (rewrites the lockfiles).
2. `./gradlew --no-daemon --write-verification-metadata sha256 help` (adds missing checksums; add a
   resolving task such as `compileTestJava` if a configuration was not resolved).
3. Review both diffs line by line: only the coordinates the pull request intends to change may
   appear. An unexpected addition or a changed checksum for an unchanged version is a stop.
4. `python3 scripts/verify-dependency-provenance.py` from the repository root: every new sha256 must
   match the official repository (needs network; expect `N/N artifacts`).
5. `./gradlew --no-daemon clean check` (and `bootJar cyclonedxBom` for a release candidate).
6. If a version outside the Spring Boot BOM changed (`libs.versions.toml`: `lombok`,
   `apacheHttpClient5`), update its record in `docs/dependency-review.md`,
   `docs/stack-versions.md` and the matching comment in `backend/build.gradle.kts`;
   `python3 scripts/check-dependency-records.py` and `python3 scripts/check-stack-versions.py` fail
   otherwise.
7. For a foundational change (Java, Spring Boot, Gradle, database driver, broker client, images) add
   the AGENTS.md 2.2 evidence: previous and new versions, release-note and compatibility links, the
   reason, migration changes, and the test and scan results.
8. Commit the refresh on the pull request branch as `chore(deps): refresh lockfiles and verification metadata`,
   separate from the version change (AGENTS.md 4.4).

CI backs this up: `dependencies` (Dependency-Check, CVSS >= 7; pull requests scan against main's
verified NVD cache, at most 24 hours old, and the push to `main` scans with live NVD data), `osv-lockfile` (key-less, all pull requests) and the nightly `dependency-provenance`
and `suppression-expiry` jobs. `suppression-expiry` fails from 30 days before a suppression or OSV
exception expires, and from 7 days before a Trivy exception (every `*trivyignore.yaml`) stops working: those
are approved for as little as 14 days. A Trivy `expired_at` is the first day (UTC) on which the entry no
longer works, so the new review must merge before that day. A new OSV finding is either fixed by the
upgrade or recorded as a narrow, expiring exception in `backend/osv-scanner.toml` with the AGENTS.md 4.5 fields.

## Documentation-site sample images (manual refresh)

Dependabot does not read `docs-site/scripts/run-samples.ts`, whose `TOOLCHAIN_IMAGES` pin the images
that run the documentation's verification samples (step DD.1). Refresh them when the Trivy gate
`scripts/scan-docs-sample-images.sh` fails (a new finding, or an entry of
`docs-site/sample-images.trivyignore.yaml` past its `expired_at`) and whenever the matching repository pin
(Python, Temurin) moves:

1. Read the current digest of the same tag from Docker Hub (`docker buildx imagetools inspect
   <image>:<tag>`; linux/amd64 and linux/arm64 must be present), and prefer a newer official tag of
   the same release that fixes the findings (for example a newer Alpine variant).
2. Update `TOOLCHAIN_IMAGES`, the header of `docs-site/sample-images.trivyignore.yaml`, the rows of
   `docs/stack-versions.md` and the record in `docs/dependency-review.md` ("Sample toolchain
   images"); delete every exception whose package version the new image no longer has.
3. Run `scripts/scan-docs-sample-images.sh`, `npm run samples` in `docs-site/`,
   `python3 scripts/check-image-pins.py`, `python3 scripts/check-stack-versions.py` and
   `python3 -m unittest scripts/test_scan_docs_sample_images.py`. A finding that still has no fixed
   image needs a new, reviewed exception (AGENTS.md 4.5, at most 92 days).

## Renovate

Evaluated on 2026-12-04 and not adopted. Renovate can refresh Gradle lockfiles, but it would add a
second bot and app with repository permissions while Dependabot is already in place, and its
handling of `verification-metadata.xml` was not verified in this step (confirm current support
before any move). Revisit when the Gradle refresh above exceeds roughly two maintainer-hours a
month for two consecutive months, or when Renovate documents maintained support for
`verification-metadata.xml`; adoption then needs its own review and AGENTS.md 4.1 admission record.
