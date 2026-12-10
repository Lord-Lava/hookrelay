#!/usr/bin/env bash
# Usage: scripts/test_frontend_build_context.sh (from any directory; needs Docker)
# Proves the dashboard image's build-context exclusion itself (step F.3 of docs/FRONTEND_PLAN.md, J):
# frontend/.dockerignore denies everything and admits only the files frontend/Dockerfile copies. The
# released image would not contain a local file even without it (it copies only .next/standalone,
# .next/static and public), but Next.js reads .env files at build time and copies them into
# .next/standalone, so the context must never carry one. The script plants frontend/.env.local (a
# dummy value) and frontend/node_modules/.probe, builds a probe image from the same context with a
# Dockerfile on standard input (with -f -, Docker reads .dockerignore from the context root,
# frontend/), and fails when the probe finds a planted file, node_modules, the tests or the
# end-to-end suite in the context, or misses an admitted file. It removes what it planted and the
# probe image, and refuses to run when frontend/.env.local already exists (it never touches a
# developer's file). Run by the images job of .github/workflows/verify.yml.
set -euo pipefail
cd "$(dirname "$0")/.."
# The base of frontend/Dockerfile, read from it, so a Dependabot refresh of the base changes the
# Dockerfile alone (PR #53 review, DEPLOY 2): both stages must build from the same Node.js Alpine
# reference pinned by index digest.
bases=$(sed -nE 's/^FROM[[:space:]]+([^[:space:]]+).*$/\1/p' frontend/Dockerfile)
base=$(printf '%s\n' "$bases" | sort -u)
if [ "$(printf '%s\n' "$bases" | grep -c .)" -ne 2 ] || [ "$(printf '%s\n' "$base" | grep -c .)" -ne 1 ] ||
	! printf '%s\n' "$base" | grep -Eqx 'node:[0-9]+\.[0-9]+\.[0-9]+-alpine[0-9.]*@sha256:[0-9a-f]{64}'; then
	echo "test_frontend_build_context: frontend/Dockerfile must have two stages FROM one digest-pinned node:<version>-alpine base; found: ${bases//$'\n'/ }" >&2
	exit 2
fi
if [ -e frontend/.env.local ]; then
	echo "test_frontend_build_context: frontend/.env.local exists; move it away first (this script never overwrites it)" >&2
	exit 2
fi
created_modules=false
[ -d frontend/node_modules ] || created_modules=true
probe_id=$(mktemp)
cleanup() {
	rm -f frontend/.env.local frontend/node_modules/.probe
	if $created_modules; then rmdir frontend/node_modules 2>/dev/null || true; fi
	if [ -s "$probe_id" ]; then docker image rm --force "$(cat "$probe_id")" >/dev/null 2>&1 || true; fi
	rm -f "$probe_id"
}
trap cleanup EXIT
printf 'HOOKRELAY_PROBE=dummy-value-never-used\n' > frontend/.env.local
mkdir -p frontend/node_modules
: > frontend/node_modules/.probe
printf '%s\n' "FROM $base" 'COPY . /context' \
	'RUN set -e; for excluded in .env.local node_modules e2e test .next build Dockerfile .dockerignore README.md eslint.config.mjs scripts/audit-gate.mjs; do if [ -e "/context/$excluded" ]; then echo "excluded from the build context but present: $excluded" >&2; exit 1; fi; done; for admitted in package.json package-lock.json .npmrc next.config.ts tsconfig.json scripts/third-party-notices.mjs src/proxy.ts src/app/layout.tsx public/favicon.ico; do if [ ! -e "/context/$admitted" ]; then echo "admitted to the build context but missing: $admitted" >&2; exit 1; fi; done; echo "build context: only the admitted files"' |
	docker build --no-cache --progress=plain --iidfile "$probe_id" -f - frontend
echo "test_frontend_build_context: frontend/.dockerignore keeps .env.local, node_modules, the tests and the end-to-end suite out of the build context"
