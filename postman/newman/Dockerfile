# Newman for the CI Compose smoke (remediation step R7.3). A test tool, not a shipped artefact:
# it runs only in scripts/verify-compose.py --newman-image, in a disposable container on the
# smoke network, with synthetic credentials. Admission record: docs/dependency-review.md.
# Node.js is the version CI pins for the runner (verify.yml); the image is pinned by index digest.
FROM node:26.13.0-alpine3.24@sha256:8996bb5821d62a8fd9bb27c1cb07462f3fdce6e47d640c6a881ead0b064ce216
WORKDIR /opt/newman
COPY package.json package-lock.json ./
# Installs exactly the locked tree; npm verifies every tarball against its lock-file integrity.
# No lifecycle scripts run; no audit or fund calls; nothing is cached in the image.
RUN npm ci --ignore-scripts --omit=dev --no-audit --no-fund --registry=https://registry.npmjs.org/ \
 && npm cache clean --force
USER node
WORKDIR /etc/newman
ENTRYPOINT ["node", "/opt/newman/node_modules/newman/bin/newman.js"]
