# Local build environment

This guide describes what a developer workstation needs to build and test the HookRelay backend,
which checks can and cannot run locally, and how to report a check that did not run. It applies to
every change, including the remediation programme described in
[`docs/PRODUCTION_REMEDIATION_MASTER_PLAN.md`](../PRODUCTION_REMEDIATION_MASTER_PLAN.md).

All Gradle commands below run from `backend/`.

## JDK 25

- CI builds with **Eclipse Temurin 25.0.5+8** (`actions/setup-java`, `.github/workflows/verify.yml`).
  That build is the reference; a local result on another JDK 25 build is supporting evidence only.
- Any JDK 25 build compiles and tests the project, because the Gradle toolchain and
  `options.release` are pinned to 25. Do not downgrade the toolchain to make a build pass.
- **Homebrew `openjdk@25`** works, but `/usr/libexec/java_home` may not list it because Homebrew
  does not link it into `/Library/Java/JavaVirtualMachines` by default. Set `JAVA_HOME` explicitly
  for the shell that runs Gradle:

  ```bash
  export JAVA_HOME="$(brew --prefix openjdk@25)/libexec/openjdk.jdk/Contents/Home"
  "$JAVA_HOME/bin/java" -version   # must report 25
  ```

- Record the JDK vendor and build (`java -version`) in any verification record you write.

## Gradle Wrapper only

- Always run `./gradlew` (or `gradlew.bat`). Never run a `gradle` executable from `PATH`: a
  machine-wide Gradle (for example 8.13) is not the project build version, and Spring Boot 4.1.4
  does not support Gradle 8.13 (8.14 is its minimum in the 8.x line).
- `./gradlew --version` must report Gradle 9.9.3.
- `backend/gradle/wrapper/gradle-wrapper.properties` pins the distribution URL and
  `distributionSha256Sum=4f2135b741f272acc88c168a52202a0a63fceee0cd61ee753da79694cd2b1e4b`.
  Never remove or edit the checksum, and never disable `validateDistributionUrl`.

### Out-of-band Wrapper distribution

If the Wrapper cannot download `gradle-9.9.3-bin.zip` (blocked egress, intercepting proxy):

1. Fetch `gradle-9.9.3-bin.zip` from `https://downloads.gradle.org/distributions/` through any
   channel you trust.
2. Verify it before use. The digest must equal the committed `distributionSha256Sum`:

   ```bash
   shasum -a 256 gradle-9.9.3-bin.zip
   # expected: 4f2135b741f272acc88c168a52202a0a63fceee0cd61ee753da79694cd2b1e4b
   ```

   Discard the file if the digest differs.
3. Run `./gradlew --version` once so the Wrapper creates its hash-named directory under
   `~/.gradle/wrapper/dists/gradle-9.9.3-bin/`, then copy the verified zip into that hash-named
   directory and run `./gradlew --version` again. The Wrapper checks the zip against
   `distributionSha256Sum` before unpacking it.

The Wrapper JAR (`backend/gradle/wrapper/gradle-wrapper.jar`) is verified in CI against Gradle's
published checksum. If you cannot fetch that checksum locally, report the Wrapper JAR check as not
run locally (see [Reporting checks that did not run](#reporting-checks-that-did-not-run)).

## Docker is required for `check`

`./gradlew check` runs the integration tests with Testcontainers, so Docker Desktop or Docker
Engine must be running and reachable by the current user. The tests start these images:

- `postgres:18.7-alpine`
- `rabbitmq:4.4.1-management`
- the Testcontainers Ryuk image (container clean-up)

The test JVM starts **one** PostgreSQL and **one** RabbitMQ container and shares them across all
test classes. Each Spring test context gets its own database and RabbitMQ virtual host (see
[`docs/testing.md`](../testing.md)). Ryuk removes the containers when the test JVM exits, so
`docker ps` shows them only while tests run.

Without Docker the integration tests fail; do not skip or exclude them to obtain a green build.
Remove any containers you start manually; do not prune containers or images you did not create.

### TLS receiver: no privileged port or `sysctl`

The delivery tests use an in-process HTTPS receiver that listens on `127.0.0.1` on an **ephemeral**
port. Its certificates are generated per run with the JDK's `keytool` (part of every JDK 25), so
no certificate files, privileged port (443) or `sysctl` change
(`net.ipv4.ip_unprivileged_port_start`) are needed on Linux, macOS or CI. Ruling X-01 in the
remediation plan replaced the earlier plan to bind port 443. The only local requirement is that
`127.0.0.1` accepts connections, which every standard loopback configuration does.

## `test` versus `check`

- `./gradlew test` runs every test except the `e2e`-tagged ones. Use it for the fast loop.
- `./gradlew e2eTest` runs only the `e2e`-tagged tests (they use the TLS receiver and Docker).
- `./gradlew check` runs both, plus formatting and import checks. Run it before you report a
  change as verified; `test` alone is not the full suite.

Both test tasks fail when a test is skipped or when fewer tests ran than the task's floor (see
"CI gates" in [`docs/testing.md`](../testing.md)). Totals are printed at the end of each task, for
example `test: ran N tests (0 skipped, 0 failed or errored) ...`.

## Repository checks without Gradle

CI runs these before the Gradle build. They need only Python 3.11 or later (standard library) and
run from the repository root:

```bash
python3 scripts/check-docs-placeholders.py   # unfilled template tokens, TODO markers, personal paths
python3 scripts/check-stack-versions.py      # documented versions against the build's pins
python3 -m unittest discover -s scripts -p 'test_*.py'
```

Both scripts accept `--root <directory>` to check another checkout or an exported ref, for example
`git archive main | tar -x -C "$dir"`.

## Dependency-Check needs `NVD_API_KEY`

- `./gradlew dependencyCheckAnalyze` (and `securityAudit`, which depends on it) requires an NVD API
  key in the `NVD_API_KEY` environment variable. Without it the plugin rejects the empty key
  ("Invalid API Key, length of 0") and the task fails.
- A failed or skipped Dependency-Check run means the SCA scan is **not verified**. It never means
  "no vulnerabilities" or "clean".
- Request a personal key from the NVD, export it only in the shell that runs the scan, and never
  write it to a file in the repository, `gradle.properties`, shell history shared with others, or
  a command line that is logged. CI injects it from the `NVD_API_KEY` repository secret.

## TLS-intercepting proxies

Corporate networks that intercept TLS make Gradle, Maven Central and the Gradle Plugin Portal
downloads fail with `PKIX path building failed`. Work around it on the workstation only:

1. Copy `$JAVA_HOME/lib/security/cacerts` to a location **outside the repository** (for example a
   directory under `~/.config/` or your OS temporary directory).
2. Import the proxy's root CA certificate into that copy with `keytool -importcert`.
3. Point both the Wrapper/launcher JVM and the Gradle daemon JVM at the copy:

   ```bash
   export GRADLE_OPTS="-Djavax.net.ssl.trustStore=/path/outside/repo/cacerts"
   ./gradlew -Dorg.gradle.jvmargs="-Djavax.net.ssl.trustStore=/path/outside/repo/cacerts" clean check
   ```

   `GRADLE_OPTS` covers the Wrapper download; `-Dorg.gradle.jvmargs` covers the daemon that resolves
   dependencies and runs the build. Keep any other `org.gradle.jvmargs` values you need (for
   example `-Xmx`) in the same argument, because the command-line value replaces the default.

Never commit a truststore, certificate or truststore password, and never change repository files
(`gradle.properties`, build scripts, `verification-metadata.xml`, the Dockerfile) to accommodate a
local proxy. Dependency verification stays enabled: the proxy changes the TLS chain, not the
artifacts, so their checksums must still match.

`docker build backend` downloads Gradle inside the builder image, which does not trust a local
proxy CA; on such a network the image build fails locally and is a CI-only check (below).

## Expected duration

With container images already pulled and a populated Gradle cache, `./gradlew clean check bootJar
cyclonedxBom` takes about 3 minutes or less: the audit baseline measured 3m02s for 282 tests, and a
run on 2026-11-23 on an Apple-silicon laptop took 1m07s. Pulling container images or populating an
empty Gradle cache adds to the first run.

## Checks that run only in CI

The `Verify` workflow runs these steps that are usually unavailable on a workstation:

| Check | Why it is CI-only locally |
|---|---|
| Wrapper JAR checksum against Gradle's published value | requires fetching `gradle-9.9.3-wrapper.jar.sha256`; often blocked by a proxy |
| `docker build backend` (strict dependency verification inside the image) | the builder downloads Gradle and dependencies without the local proxy CA |
| `docker build postman/newman` (Newman test-tool image, `npm ci` from the lock file) | npm inside the builder has no local proxy CA |
| Compose end-to-end smoke with Newman (`scripts/verify-compose.py --image hookrelay-review:local --fanout --e2e --newman-image hookrelay-newman:ci`) | needs both images built by the previous steps |
| Trivy image and secret scan (`scripts/scan-containers.sh`) | needs the image and the Trivy databases |
| `dependencyCheckAnalyze` | needs `NVD_API_KEY` |
| CodeQL (`static-analysis` job) | runs only in GitHub Actions |

## Reporting checks that did not run

Report exactly what ran. For each check that did not run locally, use this wording and fill in the
CI outcome once it is known:

> not run locally — CI result: success (job `build`, workflow run linked in the PR)

or, before CI has finished:

> not run locally — CI result: pending

Never describe a check that did not run as passed, and never describe a failed or inconclusive
vulnerability scan as clean. Copy test totals from the JUnit XML reports in
`backend/build/test-results/` rather than estimating them.

## Credential hygiene

- `.env` is git-ignored. Create it from `.env.example`, keep real values only in `.env` or your
  secret store, and never commit, paste or log it. `.env.example` holds placeholders only.
- The local seed API key (`HOOKRELAY_DEV_API_KEY`) is for the `local` profile on your machine. Do
  not reuse it in any shared, staging or production environment.
- Never log or paste API keys, signing secrets, `SIGNING_ENCRYPTION_KEY`, database or broker
  passwords, or `NVD_API_KEY` values into issues, PRs, verification records or screenshots.
- **API keys exposed by commits `aa3947e` and `30873a7` (audit finding L-19).** These intermediate
  commits inside PR #16's history logged the raw `X-Api-Key` header at WARN level on failed
  authentication; both were reverted before PR #16 merged, and `main` does not contain the
  behaviour. If a build of either commit ever ran in a shared environment (staging, demo, a shared
  development host or a CI environment with retained logs), operators must:
  1. revoke every API key that was presented to that environment while the build ran (set
     `api_keys.revoked_at`) and issue replacements;
  2. treat that environment's application logs from the period as containing secrets: restrict
     access to them and delete them according to the retention policy.

  Whether those builds ran in a shared environment cannot be determined from the repository; the
  environment owner must confirm it.
