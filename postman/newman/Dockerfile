# Newman for the CI Compose smoke (remediation step R7.3). A test tool, not a shipped artefact:
# it runs only in scripts/verify-compose.py --newman-image, in a disposable container on the
# smoke network, with synthetic credentials. Admission record: docs/dependency-review.md.
# Node.js is the version CI pins for the runner (verify.yml); both stages use the same base image,
# pinned by index digest.
FROM node:26.15.1-alpine3.24@sha256:dd6f241b9c59c6b93629e3b597f4581a834bce342b9834a68cd6cb264abe113f AS install
WORKDIR /opt/newman
COPY package.json package-lock.json ./
# Installs exactly the locked tree; npm verifies every tarball against its lock-file integrity.
# No lifecycle scripts run; no audit or fund calls; nothing is cached in the image.
RUN npm ci --ignore-scripts --omit=dev --no-audit --no-fund --registry=https://registry.npmjs.org/ \
 && npm cache clean --force

FROM node:26.15.1-alpine3.24@sha256:dd6f241b9c59c6b93629e3b597f4581a834bce342b9834a68cd6cb264abe113f
# The pinned base predates Alpine's fixes for CVE-2026-140044, CVE-2026-38754 and CVE-2026-124747
# (busybox) and CVE-2026-107494 and CVE-2026-124709 (OpenSSL), reported by Trivy from 2026-12-03 on. The minimum versions make the build
# fail instead of shipping an unfixed package. Newman runs on node alone, so the runtime image
# drops the npm CLI and its bundled dependencies (tar, undici, brace-expansion findings).
RUN apk add --no-cache --upgrade 'busybox>=1.37.0-r35' 'busybox-binsh>=1.37.0-r35' \
      'ssl_client>=1.37.0-r35' 'libcrypto3>=3.5.10-r0' 'libssl3>=3.5.10-r0' \
 && rm -rf /usr/local/lib/node_modules/npm /usr/local/bin/npm /usr/local/bin/npx
COPY --from=install /opt/newman /opt/newman
USER node
WORKDIR /etc/newman
ENTRYPOINT ["node", "/opt/newman/node_modules/newman/bin/newman.js"]
