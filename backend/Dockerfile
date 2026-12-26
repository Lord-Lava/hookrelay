# Build with the repository-pinned Gradle Wrapper and Java 25 LTS.
# Base images are pinned by tag (readability, Dependabot) and by multi-platform index digest
# (immutability); scripts/check-image-pins.py rejects a FROM line without the digest. Refresh both
# together (docs/stack-versions.md, note 4; docs/release-process.md).
#
# Optional dependency seed. By default an empty stage, so `docker build backend` (a developer's
# build, the release build and the nightly drill) resolves every dependency online from an empty
# Gradle home as before. Verify's images job replaces it with --build-context gradle-seed=<dir>,
# where <dir>/modules-2 is a copy of the Gradle module cache that the job restored (downloaded
# modules and their metadata, no lock files; scripts/gradle-seed.sh, docs/testing.md "Caches").
# Gradle checks every artifact file it resolves (jars, POMs, Gradle module files) against
# gradle/verification-metadata.xml whether it came from the network or from the seed, so a tampered
# file fails the build; anything missing from the seed is downloaded. Only modules-2 is taken: no
# build cache, transform or compiled-script output, so the jar below is still built here from source.
FROM scratch AS gradle-seed

FROM eclipse-temurin:25.0.5_8-jdk-noble@sha256:3c35c595580ae3342eb34e5832e8e516ded8e767efa4a5fe61b8644d44847b8e AS build
# Release version: the release workflow passes the tag without its leading v; every other build
# keeps the development version (build.gradle.kts validates the value).
ARG APP_VERSION=0.1.0-SNAPSHOT
RUN groupadd --system gradle && useradd --system --create-home --gid gradle gradle && mkdir /workspace && chown gradle:gradle /workspace
WORKDIR /workspace
USER gradle:gradle

COPY --chown=gradle:gradle gradlew ./gradlew
COPY --chown=gradle:gradle gradle ./gradle
COPY --chown=gradle:gradle settings.gradle.kts build.gradle.kts gradle.properties gradle.lockfile settings-gradle.lockfile buildscript-gradle.lockfile ./
RUN ./gradlew --no-daemon --version
# Copies the seed's modules-2, when there is one, into the build user's Gradle home (the documented
# way to reuse a dependency cache: https://docs.gradle.org/9.9.3/userguide/dependency_caching.html,
# "Copying and reusing the cache"; *.lock and gc.properties are never taken). A seed holding anything
# but regular files and directories (a symlink, for example) fails the build before anything is copied.
RUN --mount=type=bind,from=gradle-seed,target=/tmp/gradle-seed \
    set -eu; \
    if [ -e /tmp/gradle-seed/modules-2 ] || [ -L /tmp/gradle-seed/modules-2 ]; then \
        odd=$(find /tmp/gradle-seed/modules-2 ! -type f ! -type d -print -quit); \
        if [ -n "$odd" ]; then echo "gradle-seed: $odd is not a regular file or directory; refusing the seed" >&2; exit 1; fi; \
    fi; \
    if [ -d /tmp/gradle-seed/modules-2 ]; then \
        mkdir -p "$HOME/.gradle/caches/modules-2"; \
        cp -R /tmp/gradle-seed/modules-2/. "$HOME/.gradle/caches/modules-2/"; \
        find "$HOME/.gradle/caches/modules-2" \( -name '*.lock' -o -name gc.properties \) -type f -delete; \
        echo "gradle-seed: $(find "$HOME/.gradle/caches/modules-2" -type f | wc -l) files copied"; \
    else \
        echo "gradle-seed: none; every dependency is downloaded"; \
    fi; \
    ./gradlew --no-daemon dependencies

COPY --chown=gradle:gradle src ./src
# CI runs clean check with access to Docker before building this image.
# Packaging does not require a privileged Docker socket inside the builder.
RUN ./gradlew --no-daemon bootJar -PappVersion="${APP_VERSION}"

# Minimal pinned Temurin JRE runtime; no compiler or Gradle in the final image.
FROM eclipse-temurin:25.0.5_8-jre-noble@sha256:23481dc33a759b79d62814ceb1ec27a0d1a84da9d7aab0609577427176fbb1b7
ARG APP_VERSION=0.1.0-SNAPSHOT
# The commit the image is built from; the release workflow and CI pass it. Left empty otherwise,
# so an unlabelled image is visible instead of carrying a guessed revision.
ARG VCS_REF=
LABEL org.opencontainers.image.title="hookrelay-api" \
      org.opencontainers.image.description="HookRelay multi-tenant webhook delivery API" \
      org.opencontainers.image.source="https://github.com/Lord-Lava/hookrelay" \
      org.opencontainers.image.licenses="LicenseRef-HookRelay-Proprietary" \
      org.opencontainers.image.revision="${VCS_REF}" \
      org.opencontainers.image.version="${APP_VERSION}"
# Ubuntu security fixes newer than the pinned Temurin JRE 25.0.5+8 Noble base (Trivy on
# hookrelay-api): glibc (libc6, libc-bin, locales; CVE-2026-136270 / USN-9730-1) and shadow (login,
# passwd; CVE-2026-150246, CI run 50794762077). The floors make the build fail rather than ship an
# unfixed package.
RUN set -eux; \
    export DEBIAN_FRONTEND=noninteractive; \
    apt-get update; \
    apt-get install -y --no-install-recommends --only-upgrade libc-bin libc6 locales login passwd; \
    for floor in libc-bin=2.39-0ubuntu8.13 libc6=2.39-0ubuntu8.13 locales=2.39-0ubuntu8.13 \
        login=1:4.13+dfsg1-4ubuntu3.4 passwd=1:4.13+dfsg1-4ubuntu3.4; do \
        installed=$(dpkg-query -W -f='${Version}' "${floor%%=*}"); \
        dpkg --compare-versions "$installed" ge "${floor#*=}" || { echo "${floor%%=*} $installed is below ${floor#*=}" >&2; exit 1; }; \
    done; \
    rm -rf /var/lib/apt/lists/*
RUN groupadd --system app && useradd --system --uid 10001 --create-home --gid app appuser
WORKDIR /app
COPY --from=build /workspace/build/libs/hookrelay-api-${APP_VERSION}.jar app.jar
USER 10001:app
# The private management listener (health, Prometheus, info; ADR-022) binds to loopback by default.
# Inside a container it must listen on the container's network so that the platform's probes and a
# scraper on the private network can reach it. Never publish 9090 beyond that network.
ENV MANAGEMENT_SERVER_ADDRESS=0.0.0.0
# 8080 is the public API listener. 9090 is the private management listener: it is reachable only on
# the private container network and must never be published to a public interface
# (remediation step R8.3 enforces that in deploy/).
EXPOSE 8080 9090
# Liveness of the private management listener (livenessState and ping; no dependency, so a database
# or broker outage never marks the container unhealthy). It never probes the public listener
# (guarantee G15). bash's /dev/tcp needs no extra package and writes nothing, so it works as the
# non-root user on a read-only root filesystem. An HTTP/1.0 request makes the server close the
# connection after the status line and body; Docker kills a probe that exceeds --timeout. During
# the start period it probes every 2 s (--start-interval, Docker Engine 25 or later), so Compose's
# depends_on: service_healthy and up --wait see a healthy backend soon after start-up.
# A deployment that moves management.server.port must override this healthcheck.
HEALTHCHECK --interval=15s --timeout=3s --start-period=90s --start-interval=2s --retries=3 \
  CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/9090 && printf 'GET /actuator/health/liveness HTTP/1.0\\r\\nHost: localhost\\r\\n\\r\\n' >&3 && head -n 1 <&3 | tr -d '\\r' | grep -Eq '^HTTP/1\\.[01] 200( |$)'"]
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/app.jar"]
