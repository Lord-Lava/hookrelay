# HookRelay dashboard image (step F.3 of docs/FRONTEND_PLAN.md, ADR-038 amendment): the Next.js
# standalone server of the dashboard and its backend-for-frontend, run by Node.js alone as the
# image's non-root user on a read-only root filesystem (deploy/compose.prod.yml, service frontend).
#
#   docker build -t hookrelay-frontend:local frontend
#
# The build context is frontend/, and frontend/.dockerignore admits only the files copied below, so
# no .env file, node_modules or test reaches the build (scripts/test_frontend_build_context.sh).
# src/server/backend/types.gen.ts is committed (CI checks its freshness), so the build reads nothing
# outside frontend/. Both stages use the Node.js base of postman/newman/Dockerfile, pinned by tag and
# multi-platform index digest (scripts/check-image-pins.py); Dependabot proposes both together.
FROM node:26.15.1-alpine3.24@sha256:dd6f241b9c59c6b93629e3b597f4581a834bce342b9834a68cd6cb264abe113f AS build
ENV NEXT_TELEMETRY_DISABLED=1
WORKDIR /app
COPY package.json package-lock.json .npmrc ./
# Exactly the locked tree from https://registry.npmjs.org/ (.npmrc); npm verifies every tarball
# against its lock-file integrity, and no lifecycle script runs. engine-strict makes it refuse any
# other Node.js or npm version.
RUN npm ci --ignore-scripts --no-audit --no-fund
COPY next.config.ts tsconfig.json ./
COPY scripts/third-party-notices.mjs ./scripts/
COPY src ./src
COPY public ./public
# next.config.ts keeps sharp and its @img/* binaries (libvips is LGPL-3.0-or-later) out of the
# standalone output (FRONTEND_PLAN section 12); the build fails if a change ever traces them again.
RUN npm run build \
 && for traced in sharp @img; do \
      if [ -e ".next/standalone/node_modules/$traced" ]; then \
        echo "node_modules/$traced was traced into .next/standalone (FRONTEND_PLAN F.3 H.1)" >&2; exit 1; \
      fi; \
    done
# The licence notices of every runtime package and of the Inter font, with their full licence texts
# (F.4 review, U1): the minified bundles drop the packages' notices, so the image carries this file
# and serves it at /third-party-notices. The script fails the build when a shipped package has no
# licence file and no reviewed source.
RUN node scripts/third-party-notices.mjs --out THIRD-PARTY-NOTICES.txt

FROM node:26.15.1-alpine3.24@sha256:dd6f241b9c59c6b93629e3b597f4581a834bce342b9834a68cd6cb264abe113f
# The release workflow passes the tag without its leading v and the commit; other builds keep the
# package version and an empty revision, so an unlabelled image is visible.
ARG APP_VERSION=0.0.0
ARG VCS_REF=
LABEL org.opencontainers.image.title="hookrelay-dashboard" \
      org.opencontainers.image.description="HookRelay dashboard and backend-for-frontend (Next.js standalone server)" \
      org.opencontainers.image.source="https://github.com/Lord-Lava/hookrelay" \
      org.opencontainers.image.licenses="LicenseRef-HookRelay-Proprietary" \
      org.opencontainers.image.revision="${VCS_REF}" \
      org.opencontainers.image.version="${APP_VERSION}"
# The pinned base predates Alpine's fixes for CVE-2026-140044, CVE-2026-38754 and CVE-2026-124747
# (busybox) and CVE-2026-107494 and CVE-2026-124709 (OpenSSL), which Trivy reported from 2026-12-03 on
# (postman/newman/Dockerfile): the minimum versions make the build fail instead of shipping an
# unfixed package. The server runs on node alone, so the npm CLI and its bundled dependencies,
# which carried the base's other HIGH findings, are removed.
RUN apk add --no-cache --upgrade 'busybox>=1.37.0-r35' 'busybox-binsh>=1.37.0-r35' \
      'ssl_client>=1.37.0-r35' 'libcrypto3>=3.5.10-r0' 'libssl3>=3.5.10-r0' \
 && rm -rf /usr/local/lib/node_modules/npm /usr/local/bin/npm /usr/local/bin/npx
WORKDIR /app
# Owned by root and not writable by the server's user. The standalone output holds server.js, the
# traced node_modules (next, react, react-dom, @next/env, @swc/helpers, styled-jsx, client-only)
# and the server bundles; Next.js serves .next/static and public/ only from these paths, and the
# /third-party-notices route reads THIRD-PARTY-NOTICES.txt from the server's directory.
COPY --from=build /app/.next/standalone ./
COPY --from=build /app/.next/static ./.next/static
COPY --from=build /app/public ./public
COPY --from=build /app/THIRD-PARTY-NOTICES.txt ./THIRD-PARTY-NOTICES.txt
USER node
# The heap stays below the 512 MiB container limit of deploy/compose.prod.yml. The session store's
# largest size (SESSION_MAX_ENTRIES_LIMIT in src/server/config.ts) was measured against this heap.
ENV NODE_ENV=production \
    PORT=3000 \
    HOSTNAME=0.0.0.0 \
    NODE_OPTIONS=--max-old-space-size=384 \
    NEXT_TELEMETRY_DISABLED=1
EXPOSE 3000
# GET /healthz on the loopback listener with Node's fetch (no curl or wget in the image); it reads
# no session and calls no other service, so the backend or Keycloak being down never marks the
# dashboard unhealthy.
HEALTHCHECK --interval=15s --timeout=3s --start-period=30s --start-interval=2s --retries=3 \
  CMD ["node", "-e", "fetch('http://127.0.0.1:3000/healthz', {signal: AbortSignal.timeout(2500)}).then((response) => process.exit(response.status === 200 ? 0 : 1), () => process.exit(1))"]
CMD ["node", "server.js"]
