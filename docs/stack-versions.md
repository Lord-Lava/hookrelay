# HookRelay technology and version baseline

**Verified on:** 2026-12-07 (UTC date): every version below was checked against the repository's build files by `scripts/check-stack-versions.py`. The Spring Boot row and the versions its BOM manages were updated and checked on 2026-12-26, the Next.js row on 2026-12-27. The release-page and compatibility statements ("latest at review date", "Compatibility checks verified") date from the 2026-11-13 review and were not re-checked. Re-check official release pages before every foundational upgrade. This is a snapshot, not a promise that these will remain latest.

Admission records for dependencies, plugins and images (identity, maintenance, licence, transitive footprint, AGENTS.md section 4.1) are in [`dependency-review.md`](dependency-review.md). The admission record for the explicitly pinned `httpclient5` and the Netty decision are there too (remediation step R8.7); `scripts/check-dependency-records.py` requires a record and a row here for every library in the version catalog.

`scripts/check-stack-versions.py` enforces both tables below and the `AGENTS.md` section 2 table: every documented version must equal the version the build pins (version catalog, Gradle lockfile, Wrapper, Dockerfile, CI workflow, scanner script and container image tags), and every machine pin needs a row here. CI runs it before the Gradle build; update the row in the same change as the pin.

## Production and development baseline

| Layer | Selected version | Selection rationale / control |
|---|---:|---|
| Java | Eclipse Temurin 25.0.5+8 (LTS) | Current Temurin 25 patch at review date; compile with Java 25 toolchain. |
| Spring Boot | 4.1.4 | Latest 4.1.x patch on 2026-12-26 (released 2026-12-18), adopted for the Spring Boot, Tomcat and Spring Security advisories in [dependency-review.md](dependency-review.md) ("Spring Boot 4.1.4"). A move to the 4.2 line is a separate decision. |
| Spring Framework | 7.0.12+ | Managed by the Spring Boot 4.1.4 BOM. Never override independently without a documented security/compatibility reason. |
| Gradle | 9.9.4 | Boot 4.1.4 supports Gradle 9.x; security patch of 2026-12-10 in the 9.9 line, adopted for its two advisories ([dependency-review.md](dependency-review.md), "Gradle 9.9.4"). |
| Gradle Wrapper | 9.9.4 `-bin` | Distribution SHA-256 is pinned in `gradle-wrapper.properties`; wrapper JAR checksum is verified by the generation script. |
| Gradle DSL | Kotlin DSL | `build.gradle.kts` and `settings.gradle.kts`. |
| PostgreSQL | 18.7 | Latest 18.x patch at review date; Docker image `postgres:18.7-alpine` (local development, CI); the beta host runs `postgres:18.7` (Debian) with pgBackRest 2.60.1, built from `deploy/postgres/Dockerfile` (remediation step R8.5). |
| PostgreSQL JDBC | 42.7.15 | Version selected through Spring Boot's BOM. |
| RabbitMQ | 4.4.2 | Newest 4.4.x patch (2026-12-14), adopted for the 62 security advisories it fixes ([dependency-review.md](dependency-review.md), "RabbitMQ 4.4.2"); use the official management image for local development. |
| Spring AMQP | 4.1.4 line | Boot-managed; do not pin separately. |
| Flyway | 12.4.0 line | Boot-managed; PostgreSQL support module is a runtime dependency. |
| Jackson | 3.1.9 line | Boot-managed Jackson 3; core/databind imports use `tools.jackson.*`. Jackson annotations still use `com.fasterxml.jackson.annotation.*`. |
| Micrometer | 1.17.4 line | Boot-managed; Prometheus registry is explicitly included. |
| Spring Security | 7.1.4 | Boot-managed through `spring-boot-starter-security-oauth2-resource-server` (step A.2 of `docs/AUTH_PLAN.md`, ADR-029); `com.nimbusds:nimbus-jose-jwt` 10.9.1 comes from Spring Security's own module metadata (not the Boot BOM) and is locked; admission record in `docs/dependency-review.md`. |
| RabbitMQ AMQP client | 5.37.1 | `amqp-client`, Boot-managed; the security override ended with the move to Spring Boot 4.1.4. Do not pin separately. |
| Next.js | 16.5.3 | Dashboard framework (`frontend/`, step F.1 of [FRONTEND_PLAN.md](FRONTEND_PLAN.md), ADR-038): newest stable 16.5.x patch on 2026-12-27, adopted in place of 16.5.0 for the eight security advisories fixed in 16.5.2 ([dependency-review.md](dependency-review.md#nextjs-1653---2026-12-27-eight-nextjs-security-advisories)); `eslint-config-next` is pinned to the same version. |
| Node.js | 26.15.1 LTS | Active LTS ('Lithium'); bug-fix release of 2026-12-17, after the security release 26.15.0 of 2026-12-09. Pinned in `frontend/.nvmrc`, `frontend/package.json` `engines.node`, the `checks` job of `verify.yml`, the Newman image base and both stages of the dashboard image (`frontend/Dockerfile`, step F.3; npm CLI removed at run time). |

## Explicitly pinned libraries (not managed by the Spring Boot BOM)

| Library | Version | Control |
|---|---:|---|
| Lombok | 1.18.48 | Annotation processor (`compileOnly`/`annotationProcessor`); not Boot-managed, pinned in `backend/gradle/libs.versions.toml`. |
| Apache HttpClient 5 | 5.6.5 | `httpclient5`, outbound webhook transport. The Spring Boot 4.1.4 BOM manages the same 5.6.5 (published BOM, 2026-12-26), so the explicit catalog pin is a redundant floor; admission record "Admission review - httpclient5 5.6.5" in `docs/dependency-review.md`. Transitive: `httpcore5` and `httpcore5-h2` 5.4.4. |

Transitive libraries recorded for completeness (no catalog pin, so `check-stack-versions.py` does not compare them):

- Awaitility 4.3.0: test-only, transitive through `spring-boot-starter-test` (Boot-managed); not a declared dependency.
- Netty 4.2.22.Final (eleven `io.netty` jars): on the production classpath through `amqp-client`; kept after the exclusion experiment failed, see "Netty decision" in `docs/dependency-review.md`.

## Dashboard toolchain (step F.1 of FRONTEND_PLAN.md, ADR-038)

`frontend/package.json` pins every dependency exactly and `frontend/package-lock.json` (lockfile
version 3) resolves the tree from `https://registry.npmjs.org/` only, with sha512 integrity;
`scripts/check-frontend.py` enforces both and `scripts/check-stack-versions.py` compares the rows
below with `package.json`, the lock file and `.nvmrc`. Admission records are in
[dependency-review.md](dependency-review.md) ("Dashboard toolchain"). Checked against the npm
registry on 2026-12-07. TypeScript and ESLint are the newest versions that the pinned plugins'
peer ranges accept: TypeScript 6 and 7 and ESLint 10 make `npm ls --all` fail.

| Tool | Version | Control |
|---|---:|---|
| npm | 11.21.3 | The npm bundled with Node.js 26.15.1 (`deps/npm` of the `v26.15.1` tag, and `npm --version` in the pinned image); `engines.npm` and `packageManager`. |
| React | 19.3.1 | `react` and `react-dom`, newest 19.x; Next.js 16.5.3 peer range `^18.2.0 \|\| ^19.0.0`. |
| TypeScript | 5.9.3 | Newest 5.x: `typescript-eslint` 8.74.0 accepts `>=4.8.4 <6.1.0`, `openapi-typescript` 7.13.0 `^5.x`. |
| ESLint | 9.39.5 | Newest 9.x (npm marks it "no longer supported"): `eslint-plugin-react`, `eslint-plugin-import` and `eslint-plugin-jsx-a11y` of `eslint-config-next` 16.5.3 accept ESLint 9 at most; development only, never shipped. |
| Playwright | 1.65.2 | `@playwright/test` (development only, never in the image); the end-to-end tests of step F.3 run in `mcr.microsoft.com/playwright:v1.65.2-noble@sha256:d25b33f3d4d72b7cdc149823ebe8ced8df5d9cd2ceb543cfc92e1bfac071d2e5` (`scripts/verify-dashboard-e2e.py`, `PLAYWRIGHT_IMAGE`; multi-platform index resolved 2026-12-07), whose browsers belong to that release, so the image tag must equal the package version. |

## Developer documentation site (step DD.1 of DEVELOPER_DOCS_PLAN.md, ADR-039)

`docs-site/package.json` pins every dependency exactly and `docs-site/package-lock.json` (lockfile
version 3) resolves the tree from `https://registry.npmjs.org/` only, with sha512 integrity;
`scripts/check-docs-site.py` enforces both with the lock-file policy it shares with the dashboard
(`scripts/npm_lock_policy.py`). The site uses the dashboard's versions of Node.js, npm,
TypeScript and Playwright (and the same Playwright image, `docs-site/scripts/e2e-in-container.sh`),
and runs its verification samples offline in the repository's existing Python
(`python:3.13.18-alpine`) and Temurin 25.0.5+8 JDK images, the same Node.js on Alpine 3.25
(`node:26.15.1-alpine3.25@sha256:5f34ae846dc28d3666d2929d94301a3cf79ca946c36f467525ee869dfb171e33`,
whose Alpine packages fix the HIGH findings of the 3.24 image) and the Go image below
(`docs-site/scripts/run-samples.ts`); `scripts/check-stack-versions.py` requires every one of them
to agree with the rows of this document, and `scripts/scan-docs-sample-images.sh` gates them with
Trivy (HIGH/CRITICAL, only the reviewed, expiring exceptions of `docs-site/sample-images.trivyignore.yaml`).
Admission records are in [dependency-review.md](dependency-review.md) ("Developer documentation
site"). Checked against the npm registry and Docker Hub on 2026-12-11; the sample images on
2026-12-12; the DD.2 development tools on 2026-12-13.

| Tool | Version | Control |
|---|---:|---|
| Astro | 7.5.3 | Static site framework under Starlight; newest stable release (2026-12-21); `engines.node >=22.23.4`. Telemetry off in every run (`ASTRO_TELEMETRY_DISABLED=1`). |
| Starlight | 0.43.3 | `@astrojs/starlight`, the documentation theme (D-DD01); newest release (2026-12-11), peers `astro ^7.2.10` and `@astrojs/markdown-remark ^7.3.0` (pinned at 7.4.0). Pre-1.0: every minor update is reviewed on its own. |
| ESLint (docs site) | 10.17.0 | `eslint` with `@eslint/js` 10.0.1, `typescript-eslint` 8.77.0, `eslint-plugin-astro` 3.2.3 and `globals` 17.15.1 (step DD.2, `docs-site/eslint.config.mjs`); development only. The site's own line: the dashboard stays on ESLint 9.39.5 for `eslint-config-next`'s plugins. `engines.node ^20.19.0 \|\| ^22.13.0 \|\| >=24`. |
| Lighthouse | 13.9.1 | `lighthouse` (step DD.2, `docs-site/scripts/lighthouse.ts`), run through its Node API against the Chromium of the Playwright image above, in the `docs-site-e2e` job without network; development only, no browser download, no upload. `engines.node >=22.19`. |
| Wrangler | 4.177.0 | Cloudflare's CLI (MIT OR Apache-2.0), the only dependency of `docs-site/deploy/` (step DD.5), with its own lock file (101 entries from `https://registry.npmjs.org/`, sha512 integrity) and `.nvmrc` (Node.js 26.15.1, npm 11.21.3). Installed only by the deploy jobs of `docs-deploy.yml` with `npm ci --ignore-scripts` (its three install scripts, of `esbuild`, `workerd` and `fsevents`, never run) and called by path from an empty working directory; it uploads the checked tree and runs nothing else. Admission: [dependency-review.md](dependency-review.md), "Developer documentation deploy: Wrangler". `engines.node >=22.19.0`. The same Wrangler, with a lock equal to this one entry for entry, is the only dependency of `marketing-site/deploy/` (step MW.4): the waitlist Worker's local runtime, `wrangler dev --local` (workerd 1.20261217.1, Miniflare 5.20261217.1, esbuild 0.28.2), run in the pinned Playwright image (glibc; workerd ships no musl binary) by `marketing-site/scripts/worker-integration-in-container.sh`; admission: "Marketing waitlist Worker: Wrangler, workerd and Miniflare run locally". |
| Go (docs samples) | 1.27.5 | `golang:1.27.5-alpine3.25@sha256:116c17d8c68fa18fe4d06e6701246279c4640780f2b45d91282fa33b3bc8e3b1` (multi-platform index, resolved 2026-12-12; Alpine 3.25.0, no HIGH or CRITICAL Trivy finding), the toolchain of the Go verification sample; runs with `--network none`, never shipped. |

## Marketing site (step MW.2 of the marketing website plan)

`marketing-site/package.json` pins every dependency exactly, and every entry of
`marketing-site/package-lock.json` equals an entry `docs-site/package-lock.json` already admits
(version, resolved URL and integrity; `marketing-site/scripts/check-lock.ts`). The site therefore
uses the rows above and below: Node.js and npm (`marketing-site/.nvmrc`, `engines`,
`packageManager`), Astro, TypeScript, ESLint (the docs site's line), Lighthouse
and Playwright with the same Playwright image (`marketing-site/scripts/e2e-in-container.sh`).
Its lock-file inventory (`scripts/marketing-site-sbom.sh`) and built-output secret scan
(`scripts/marketing-site-secret-scan.sh`) use the pinned Trivy image. `scripts/check-stack-versions.py`
requires every one of them to agree with these rows. The font subsets are built with Debian 13's
`python3-fonttools` and `python3-brotli` in a digest-pinned Python image
(`marketing-site/tools/fonts/build-fonts.sh`), build-time tools recorded in
[dependency-review.md](dependency-review.md) ("Marketing site").

## Quality and supply-chain tooling

| Tool | Version | Purpose |
|---|---:|---|
| Spotless Gradle plugin | 8.12.0 | Enforce Java formatting in `check`. |
| google-java-format | 2.0.0 | Deterministic Java formatter. Upgraded from 1.37.0 because it is incompatible with the Java 25 toolchain. |
| Testcontainers | 2.0.5 | Integration test containers for PostgreSQL and RabbitMQ. Managed by the Spring Boot 4.1.4 BOM (`org.testcontainers:testcontainers:2.0.5` in `gradle.lockfile`); not pinned separately. |
| OWASP Dependency-Check Gradle plugin | 13.0.0 | SCA scan; fail on CVSS >= 7.0 in the configured audit task. |
| CycloneDX Gradle plugin | 3.6.1 | Generate a resolved dependency SBOM. |
| Trivy | 0.76.2 | Container image and repository secret scan; official image pinned by digest in `scripts/scan-containers.sh` (the CI cache key in `verify.yml` uses the same version) and, with the same digest, in `scripts/frontend-sbom.sh` (the dashboard's lock-file inventory), `scripts/docs-site-sbom.sh` (the documentation site's) and `scripts/docs-site-secret-scan.sh` (the secret scan of the uploaded documentation tree, step DD.5), and in `scripts/marketing-site-sbom.sh` and `scripts/marketing-site-secret-scan.sh` (the marketing site's, step MW.2). |

## Monitoring images (deployment hosts and the Compose observability profile)

Not HookRelay artefacts, but deployed: since ADR-040 they run on every deployment host
(`deploy/compose.prod.yml`) as well as in the local `docker compose --profile observability`
(remediation step R6.3, [observability.md](observability.md)), each pinned by tag and multi-platform
index digest in both files, with the same digests (`scripts/check-stack-versions.py` and its tests),
and scanned on every `Verify` run by `scripts/scan-deploy-images.sh`. Release pages and digests
checked on 2026-12-02 and re-checked on 2026-12-26 (Grafana moved to the 13.3.4 security patch).

| Tool | Version | Control |
|---|---:|---|
| Prometheus | v3.16.0 | `prom/prometheus:v3.16.0@sha256:e04987641b57704f408e31f6373ba4138ecf27cb4a165d24aabb6c38fddd0f06`; v3.17.0 (a minor release, 2026-12-11) is newer and not adopted yet (ADR-040, docs/dependency-review.md). Also supplies `promtool` to CI. |
| Grafana | 13.3.4 | `grafana/grafana:13.3.4@sha256:c6919b5b2ffb5faddc76c9080460a7048ae24b88978458248756841e510121b5`; latest 13.3 patch (2026-12-22), a security release (seven CVEs of 13.3.3). Deployed on every host since ADR-040. |
| Alertmanager | v0.35.1 | `prom/alertmanager:v0.35.1@sha256:4e3d029e69c7f61dd53a2b31a3dc427a2b81736cffca185c0854075e07969e36`; latest stable (re-checked 2026-12-26). Also supplies `amtool` to CI. |

## CI test-harness tools (Compose end-to-end smoke)

Not shipped artefacts: they run only inside `scripts/verify-compose.py --e2e --newman-image`, in
disposable containers on the smoke network with synthetic credentials (remediation step R7.3;
admission in [dependency-review.md](dependency-review.md), "CI test-harness images"). The
receiver image and the Newman image's Node.js base are pinned by tag and multi-platform index
digest; the check above requires the digests and an exact Newman version. The Newman image's
Node.js base must equal the Node.js version CI installs (`verify.yml`). Checked on 2026-12-03.

| Tool | Version | Control |
|---|---:|---|
| Python (smoke receiver) | 3.13.18 | `python:3.13.18-alpine@sha256:758d04216452bb905dc25d2c34792b88c111eb4306b754a4cabb655293fca8a5` in `scripts/verify-compose.py` (`RECEIVER_IMAGE`); runs `scripts/smoke-receiver.py` (standard library only) as a non-root user. |
| Newman | 6.2.3 | Exact version in `postman/newman/package.json` and `package-lock.json` (sha512 integrity for all 147 packages, seven reviewed `overrides`), installed with `npm ci --ignore-scripts` into `node:26.15.1-alpine3.24@sha256:dd6f241b9c59c6b93629e3b597f4581a834bce342b9834a68cd6cb264abe113f` by `postman/newman/Dockerfile` (base moved from 26.15.0 on 2026-12-28). |

## Beta deployment images (remediation step R8.3)

`deploy/compose.prod.yml` and the staging receiver (`deploy/staging-receiver/compose.yml`) pin every
third-party image by tag and multi-platform index digest, resolved with `docker buildx imagetools
inspect` on 2026-12-04; `scripts/check-image-pins.py` requires the digests and this document's check
requires the versions to agree with the rest of the build. The backend image is the release digest
supplied at deploy time ([release-process.md](release-process.md)). Caddy 2.11.9 (2026-11-05) is the
latest stable release; it fixes the FastCGI and `client_auth` advisories of 2.11.8 (HookRelay uses
neither) and is the first line that binds 80/443 through `net.ipv4.ip_unprivileged_port_start`
without a capability, which the non-root edge relies on.

| Tool | Version | Control |
|---|---:|---|
| Caddy | 2.11.9 | `caddy:2.11.9-alpine@sha256:003a97808e781aa9f7e75cc2f43d34d461099031faf5e20faefb9f61126836f0` (Linux-only index of the official image) in `deploy/compose.prod.yml` and `deploy/staging-receiver/compose.yml`. |

The other deployment images, with the versions of the baseline table above:

- `postgres:18.7-alpine@sha256:0115267ab5a509022df9319c77be365cef335adb71556c75f60f5360ee247e71`;
- `rabbitmq:4.4.2-management@sha256:55a4d0c7057da93a9888eaba861745a673c863b6fd161e2bb01f0de4802c1df5`;
- the receiver and egress-probe image, the smoke receiver's
  `python:3.13.18-alpine@sha256:758d04216452bb905dc25d2c34792b88c111eb4306b754a4cabb655293fca8a5`.

## Dashboard identity (step A.1 of docs/AUTH_PLAN.md, ADR-028)

Keycloak runs as the `keycloak` service of `deploy/compose.prod.yml` (and of the local
`docker-compose.yml`), built by `deploy/keycloak/Dockerfile` as an optimized image of the official
image, pinned by tag and multi-platform index digest in both build stages (resolved with `docker
buildx imagetools inspect quay.io/keycloak/keycloak:26.8.4` on 2026-12-26: Keycloak's rebuild
26.8.4-2 of 2026-12-23, linux/amd64, linux/arm64 and linux/ppc64le). 26.8.4 (2026-12-21) is the newest
release (GitHub releases, 2026-12-26); it replaced 26.8.2 as a security upgrade
([dependency-review.md](dependency-review.md), "Image and npm advisories of 2026-12-26"). The
release workflow builds `hookrelay-keycloak`, gates it with Trivy and publishes its digest in
`keycloak-image-digest.txt`. Read the release notes of every version between the pin and the
candidate before a bump ([runbook](runbooks/keycloak-operations.md#upgrade)).

| Tool | Version | Control |
|---|---:|---|
| Keycloak | 26.8.4 | `quay.io/keycloak/keycloak:26.8.4@sha256:d6fa62cdbf02f731d58ecc23d26dc90d3696a7bd839d6452189ad19b454bb165` in both stages of `deploy/keycloak/Dockerfile`; runs its own bundled JVM (Java 21 of the Red Hat UBI 9 base), independent of the backend's Java 25. |

## Azure host packages (remediation step R8.3a)

`deploy/azure/cloud-init.yaml` installs these exact versions on the Azure staging and beta VMs
(Ubuntu 24.04 LTS, `noble`, amd64) from Docker's apt repository `https://download.docker.com/linux/ubuntu`,
after checking that its signing key has the fingerprint `9DC858229FC7DD38854AE2D88D81803C0EBFCD88`
("Docker Release (CE deb)"; the key served by Docker and by keyserver.ubuntu.com agreed on
2026-12-04, and it signs the `noble` `InRelease`). It installs them without recommended packages
and holds them, so neither `apt upgrade` nor unattended upgrades move them; an upgrade is a
reviewed change of this table and of the cloud-init file together ([deploy/azure/README.md](../deploy/azure/README.md#operating)).
`scripts/check-azure-host.py` requires every full version below in the cloud-init file. Versions
checked against the repository's `Packages` index on 2026-12-04: the newest of each package.
Docker Engine 29.10.1 (2026-11-24) fixes two Engine advisories of 29.10.0 and is the version the
R8.3 host policy was verified with.

| Tool | Version | Control |
|---|---:|---|
| Docker Engine | 29.10.1 | `docker-ce` and `docker-ce-cli` `5:29.10.1-1~ubuntu.24.04~noble` |
| containerd | 2.4.2 | `containerd.io` `2.4.2-4~ubuntu.24.04~noble` |
| Docker Compose plugin | 5.8.1 | `docker-compose-plugin` `5.8.1-1~ubuntu.24.04~noble` |

Ubuntu's own packages (including nftables 1.0.9, cloud-init and OpenSSH) are not pinned: they come
from the Ubuntu archive and receive security updates through unattended upgrades.

## Release pipeline (remediation step R8.2)

The release workflow (`.github/workflows/release.yml`, [release-process.md](release-process.md))
builds `backend/Dockerfile` on two Eclipse Temurin base images, each pinned by tag and
multi-platform index digest (resolved with `docker buildx imagetools inspect` on 2026-12-03), and
signs and attests the published image with cosign. `scripts/check-image-pins.py` requires the
digests; this document's check requires the cosign row.

| Tool | Version | Control |
|---|---:|---|
| cosign | 3.1.6 | Installed by `sigstore/cosign-installer@881c63bd87e38389154debd8331404ce7ca8a3ab` (v4.1.4), which verifies the requested release with its checksum-pinned bootstrap cosign. 3.1.6 fixes four cosign advisories of 3.1.5 (the installer's default). Keyless signing through GitHub's OIDC token. |

Base images of `backend/Dockerfile` (the Java row above names their Temurin version):

- build stage: `eclipse-temurin:25.0.5_8-jdk-noble@sha256:3c35c595580ae3342eb34e5832e8e516ded8e767efa4a5fe61b8644d44847b8e`;
- runtime stage: `eclipse-temurin:25.0.5_8-jre-noble@sha256:23481dc33a759b79d62814ceb1ec27a0d1a84da9d7aab0609577427176fbb1b7`.

All Spring framework and third-party runtime dependencies should use the Spring Boot 4.1.4 dependency BOM. Do not add explicit versions to BOM-managed libraries. Versions in this document describe the BOM's selected baseline and should be checked against `./gradlew dependencyInsight` after a trusted dependency resolution.

## Compatibility checks verified

- Spring Boot 4.1.4 supports Java 17 through 27 and supports Gradle 8.14+ (8.x line) or Gradle 9.x. Gradle 8.13 is below Spring Boot's supported Gradle 8 minimum.
- Gradle 9.9.4 supports running on Java 25.
- Gradle 9.9.4 fixes two disclosed Gradle security issues, 9.9.2 four and 9.9.1 three.
- PostgreSQL 18.7 was released on 2026-11-12; the official PostgreSQL 18.7 Alpine image tag is available.
- RabbitMQ 4.4.2 is the current RabbitMQ 4.4.x patch release (read on 2026-12-28).
- Next.js 16.5.3 (published 2026-12-17, npm dist-tag `latest`) is the newest stable release on 2026-12-27; no advisory in the Next.js repository affects it (the newest eight are fixed in 16.5.2). 16.6 canary builds are previews and are not used.
- Node.js 26.15.1 'Lithium' (LTS, 2026-12-17) bundles npm 11.21.3 and contains the fixes of the security releases 26.13.1 and 26.15.0; it is the newest 26.x release (read on 2026-12-28). The Docker Official Image `node:26.15.1-alpine3.24` (Alpine 3.24.4, linux/amd64 and linux/arm64) is pinned by its index digest. Review record: [dependency-review.md](dependency-review.md#nodejs-26151---2026-12-28).

## Important reproducibility notes

1. Never invoke a random system `gradle` executable for project work. Use `./gradlew` / `gradlew.bat` after the Wrapper launchers and JAR have been generated and committed.
2. The archive contains the exact Wrapper properties and a checksum-verifying generator. The launcher scripts/JAR are not included because this build environment cannot execute Gradle or Docker to generate them. From the repository root, run `./backend/generate-wrapper.sh` (Linux/macOS) or `./backend/generate-wrapper.ps1` (Windows) once, then commit the generated Wrapper files.
3. Dependency locking is enabled in the build. The first trusted online dependency resolution must generate and commit lock state. Generate Gradle artifact verification metadata with `--write-verification-metadata sha256`, review it against official publishers, then commit it. Do not treat unreviewed generated checksums as trustworthy.
4. Docker tags are version-pinned but mutable, so every image HookRelay builds from or deploys is pinned by tag and multi-platform index digest: the `FROM` lines of every Dockerfile, every `image:` under `deploy/`, and the Trivy image of `scripts/scan-containers.sh`. `scripts/check-image-pins.py` enforces it in CI (`docker-compose.yml`, the local development stack, is exempt and listed). To refresh a pin, resolve the index digest of the same tag with `docker buildx imagetools inspect <image>:<tag>`, read the image's release notes, replace tag and digest together, and let `Verify` (build, compose smoke, Trivy) pass. Dependabot's `docker` ecosystem for `/backend` proposes tag-and-digest updates weekly; `/deploy` coverage is added with `deploy/compose.prod.yml` (remediation steps R8.3 and R8.7). If a pinned digest disappears from the registry, the build fails closed: re-pin to the tag's current digest only after checking why it changed. Every final backend image is scanned by Trivy (HIGH/CRITICAL fail) in `Verify` and again in `Release` before it is published ([release-process.md](release-process.md)).
5. OWASP Dependency-Check requires a current vulnerability database; an API key (`NVD_API_KEY`) is recommended in CI. An unavailable/stale database means the audit is inconclusive, not clean.

## Official references

- [Spring Boot 4.1 system requirements](https://docs.spring.io/spring-boot/4.1/system-requirements.html)
- [Gradle 9.9.4 release notes](https://docs.gradle.org/9.9.4/release-notes.html)
- [Gradle 9.9.4 compatibility matrix](https://docs.gradle.org/9.9.4/userguide/compatibility.html)
- [Spring Boot 4.1 managed dependency coordinates](https://docs.spring.io/spring-boot/4.1/appendix/dependency-versions/coordinates.html)
- [Gradle distribution checksums](https://github.com/gradle/gradle-distributions/releases/tag/v9.9.4)
- [Eclipse Temurin 25 releases](https://github.com/adoptium/temurin25-binaries/releases)
- [PostgreSQL 18.7 release announcement](https://www.postgresql.org/about/news/postgresql-187-1712-1616-1520-1425-and-19-rc-2-released-3442/)
- [Official PostgreSQL Docker image tags](https://hub.docker.com/_/postgres/tags)
- [RabbitMQ release information](https://www.rabbitmq.com/release-information)
- [pgJDBC current version](https://jdbc.postgresql.org/download/)
- [Next.js releases](https://github.com/vercel/next.js/releases) ([16.5.2](https://github.com/vercel/next.js/releases/tag/v16.5.2), [16.5.3](https://github.com/vercel/next.js/releases/tag/v16.5.3))
- [Node.js 26.15.1 LTS release](https://github.com/nodejs/node/releases/tag/v26.15.1) ([nodejs.org](https://nodejs.org/en/blog/release/v26.15.1), [previous releases](https://nodejs.org/en/about/previous-releases))
- [Spotless Gradle plugin](https://plugins.gradle.org/plugin/com.diffplug.spotless)
- [OWASP Dependency-Check Gradle plugin](https://plugins.gradle.org/plugin/org.owasp.dependencycheck)
- [CycloneDX Gradle plugin](https://plugins.gradle.org/plugin/org.cyclonedx.bom)
- [Spring Boot 4.1.4 release notes](https://github.com/spring-projects/spring-boot/releases/tag/v4.1.4)
- [Spring Boot 4.1 dependency versions](https://docs.spring.io/spring-boot/4.1/appendix/dependency-versions/coordinates.html)
