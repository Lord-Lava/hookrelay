# HookRelay dashboard

The customer dashboard and its backend-for-frontend (BFF): a Next.js App Router application in
TypeScript strict mode. The plan is [docs/FRONTEND_PLAN.md](../docs/FRONTEND_PLAN.md); the toolchain
and supply-chain decision is ADR-038 in [docs/architecture.md](../docs/architecture.md); the rules
are [AGENTS.md](../AGENTS.md) section 15. Step F.1 is the scaffold: a placeholder page, `GET /healthz`,
the lint, type-check, test, audit, licence and inventory gates, and CI. Sign-in arrives in step F.2,
the container image in F.3.

## Toolchain

| Tool | Version | Pinned in |
|---|---|---|
| Node.js | 26.13.0 (LTS) | `.nvmrc`, `package.json` `engines.node` |
| npm | 11.20.0 (bundled with Node.js 26.13.0) | `engines.npm`, `packageManager` |
| Next.js | 16.5.0 | `dependencies`; `eslint-config-next` 16.5.0 must equal it |
| React | 19.3.1 | `react`, `react-dom` |
| TypeScript | 5.9.3 | `devDependencies` |
| ESLint | 9.39.5 | `devDependencies` |

`scripts/check-stack-versions.py` compares these with [docs/stack-versions.md](../docs/stack-versions.md);
every direct dependency has an admission row in
[docs/dependency-review.md](../docs/dependency-review.md) ("Dashboard toolchain").
`.npmrc` sets `engine-strict=true`, so npm refuses any other Node.js or npm version, and
`registry=https://registry.npmjs.org/`, which overrides a user-level registry or mirror.

## Commands

Run from `frontend/` with the pinned Node.js (CI: the `frontend` job of `.github/workflows/verify.yml`).

```bash
npm ci --ignore-scripts          # install exactly the lock file; lifecycle scripts never run
npm ls --all                     # must exit 0: no invalid, missing or extraneous package, no unmet peer
npm run lint                     # eslint-config-next plus the project rules, no warning allowed
npm run typecheck                # tsc --noEmit (strict and the extra flags of tsconfig.json)
npm test                         # node --test with coverage, test/**/*.test.ts
npm run build                    # next build (Turbopack), output: standalone
npm run start                    # serves the build on port 3000; GET /healthz answers 200 "ok"
npm run dev                      # development server on http://127.0.0.1:3001 (Grafana uses 3000)
npm run gen:api                  # regenerate src/server/backend/types.gen.ts from ../docs/openapi.yaml
node scripts/audit-gate.mjs      # npm audit: fails on HIGH/CRITICAL without a valid exception
mkdir -p build/reports && ../scripts/frontend-sbom.sh   # lock-file inventory (CycloneDX, Docker)
python3 ../scripts/check-frontend.py --summary          # lock-file policy, source bans, licences
```

`npm run start` prints that `next start` does not use the standalone output; it still serves the
build. The image of step F.3 runs `node .next/standalone/server.js`.

## Rules (AGENTS.md section 15)

- TypeScript strict with `noUncheckedIndexedAccess`, `exactOptionalPropertyTypes`,
  `noPropertyAccessFromIndexSignature`, `verbatimModuleSyntax` and `erasableSyntaxOnly`. No `any`
  (`unknown` and validated schemas at trust boundaries).
- No token, secret or API key in the browser: no `NEXT_PUBLIC_` variable is read anywhere, the
  dashboard never holds a project API key (`X-Api-Key`), and every module under `src/server/`
  imports `server-only`. A `'use client'` module may not import `#server/...` or a relative path
  into `src/server/` (ESLint rule `hookrelay/no-server-import-in-client`).
- Backend data is rendered as text: `dangerouslySetInnerHTML` is forbidden (ESLint and
  `scripts/check-frontend.py`). Authorization is enforced by the backend; hiding a control is not
  authorization.
- Testable modules (`src/lib`, `src/server/session`, `src/server/oidc`, `src/server/security`,
  `src/server/backend`) take clock, `fetch`, configuration and randomness as parameters and never
  import `next/*`; they are unit-tested with `node --test`.
- Imports use the subpath prefixes of `package.json` `imports` (`#server/...`, `#lib/...`,
  `#components/...`) with explicit `.ts` extensions, so `tsc`, Next.js and Node.js resolve them the
  same way. Tests run with `--conditions=react-server` because `server-only` throws outside it.
- One package manager (npm) and one lock file. Exact versions only, no `overrides`, no
  `legacy-peer-deps` or `force`, packages from `https://registry.npmjs.org/` only, sha512 integrity
  for every entry, no package with an install script unless reviewed.
- `next.config.ts` has no `experimental` key, and image optimisation is off.
- Test names follow `givenX_whenY_thenZ`, with Given, When and Then comments.

## Adding or updating a dependency

1. Check the package against AGENTS.md section 4.1: identity and repository, maintainers and
   release activity, support for Node.js 26, advisories (OSV, GitHub Advisory Database), licence
   (against the allowlist of `scripts/check-frontend.py` and the proprietary [LICENSE](../LICENSE)),
   install scripts, peer ranges and the transitive packages it adds. Prefer the platform (`fetch`,
   `Intl`, Web APIs) and the packages already admitted.
2. Install the exact version from the public registry: `npm install --ignore-scripts <name>@<x.y.z>`
   (add `--save-dev` for a tool). `.npmrc` saves the exact version.
3. Review the whole `package-lock.json` diff: every new entry, its `resolved` URL, `integrity`,
   `license` and `hasInstallScript`.
4. Run `npm ls --all`, the commands above, `node scripts/audit-gate.mjs` and
   `python3 ../scripts/check-frontend.py --summary`.
5. Add the admission row to [docs/dependency-review.md](../docs/dependency-review.md) ("Direct
   dependencies"; `scripts/check-dependency-records.py` requires the exact version) and, for Node.js,
   npm, Next.js, React, TypeScript or ESLint, the row of [docs/stack-versions.md](../docs/stack-versions.md).

Dependabot proposes updates weekly (`.github/dependabot.yml`); each proposal follows steps 3 to 5.

## Audit exceptions

`audit-exceptions.json` is normally `[]`. An entry exempts one advisory for one package at one
exact version, with every field required:

```json
[
  {
    "advisory": "GHSA-xxxx-xxxx-xxxx",
    "package": "example-package",
    "version": "1.2.3",
    "reason": "why the vulnerable code is not reachable here",
    "compensatingControls": "what limits the impact meanwhile",
    "owner": "the person responsible",
    "reviewBy": "2027-01-15",
    "expires": "2027-02-01"
  }
]
```

`expires` must lie between today and 90 days ahead and `reviewBy` must not be after it (AGENTS.md
section 4.5); an expired or malformed entry fails both `scripts/audit-gate.mjs` and
`scripts/check-frontend.py`. An exception needs the maintainer's approval in the pull request that
adds it.

## Development on a TLS-intercepting network

Some networks intercept TLS, so a container cannot reach the npm registry, and the pinned Node.js
may not be installable on the workstation. Then install on the host and run everything else in the
pinned image, offline. Always disable the user-level npm configuration, so that the project's
`.npmrc` registry applies:

```bash
cd frontend
# Install the locked tree on the host for the container's platform (linux, musl). Use --cpu=x64 on
# an Intel or AMD host. Only the engine check is relaxed, because the host's Node.js is not 26.13.0.
NPM_CONFIG_USERCONFIG=/dev/null npm ci --ignore-scripts --engine-strict=false \
  --os=linux --cpu=arm64 --libc=musl

# Run a command in the pinned Node.js 26.13.0 image without network (the repository root is
# mounted because gen:api reads ../docs/openapi.yaml).
node_image='node:26.13.0-alpine3.24@sha256:8996bb5821d62a8fd9bb27c1cb07462f3fdce6e47d640c6a881ead0b064ce216'
docker run --rm --network none --user "$(id -u):$(id -g)" -e HOME=/tmp -e NEXT_TELEMETRY_DISABLED=1 \
  -v "$(git rev-parse --show-toplevel):/repo" -w /repo/frontend "$node_image" \
  sh -c 'npm ls --all && npm run lint && npm run typecheck && npm test && npm run build'
```

To create or change the lock file, run `NPM_CONFIG_USERCONFIG=/dev/null npm install
--package-lock-only --ignore-scripts --engine-strict=false` on the host, then install as above.
The host-only commands (`node scripts/audit-gate.mjs`, `npm audit signatures`,
`../scripts/frontend-sbom.sh`) work with the same `node_modules`, because they read the lock file
or package metadata only; run them with `NPM_CONFIG_USERCONFIG=/dev/null` too. GitHub Actions uses
Node.js 26.13.0 directly with `engine-strict`, so CI stays the authority for the version checks.

## Layout

See FRONTEND_PLAN section 5.2. In step F.1:

- `src/app/` — `layout.tsx`, `page.tsx` (placeholder heading), `healthz/route.ts` (200 `ok`,
  `text/plain`, `Cache-Control: no-store`);
- `src/lib/` — `format.ts` (paise to rupees without floating point, UTC instants), `plain-text.ts`;
- `src/server/` — `health.ts` and `backend/types.gen.ts` (generated, committed);
- `test/` — `node:test` unit tests; `scripts/audit-gate.mjs`; `audit-exceptions.json`.
