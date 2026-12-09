# HookRelay dashboard

The customer dashboard and its backend-for-frontend (BFF): a Next.js App Router application in
TypeScript strict mode. The plan is [docs/FRONTEND_PLAN.md](../docs/FRONTEND_PLAN.md); the toolchain
and supply-chain decision is ADR-038 in [docs/architecture.md](../docs/architecture.md); the rules
are [AGENTS.md](../AGENTS.md) section 15. Step F.1 is the scaffold: `GET /healthz`, the lint,
type-check, test, audit, licence and inventory gates, and CI. Step F.2 adds sign-in, server-side
sessions, the CSRF and CSP defences and the backend client (ADR-037; see "Sign-in and sessions"
below). Step F.3 adds the container image, the beta deployment and the Playwright suite (see
"Container image" and "End-to-end tests" below); the product pages follow from F.4, designed in
[docs/design/dashboard.md](../docs/design/dashboard.md) (APPROVED 2026-12-09: shell, tokens, components, copy).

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
npm run test:standalone          # after the build: the standalone server against a fake realm and console API
npm run start                    # serves the build on port 3000; GET /healthz answers 200 "ok"
npm run dev                      # development server on http://127.0.0.1:3001 (Grafana uses 3000)
npm run gen:api                  # regenerate src/server/backend/types.gen.ts from ../docs/openapi.yaml
node scripts/audit-gate.mjs      # npm audit: fails on HIGH/CRITICAL without a valid exception
mkdir -p build/reports && ../scripts/frontend-sbom.sh   # lock-file inventory (CycloneDX, Docker)
python3 ../scripts/check-frontend.py --summary          # lock-file policy, source bans, licences
```

`npm run start` prints that `next start` does not use the standalone output; it still serves the
build. The image of step F.3 runs `node .next/standalone/server.js`. `npm run test:standalone`
starts that server (`test/standalone/standalone-server.check.ts`) with the fake realm of
`test/support/fake-oidc.ts` and the fake console API of `test/support/fake-console.ts`, signs in,
opens the protected placeholder `/auth-check`, and checks the backend-401 loop breaker and the 502
of an unreachable token endpoint on the real build, where every bundle has its own copy of
`src/server` (unit tests load one module graph only).

## Sign-in and sessions

The Next.js server is the dashboard's backend-for-frontend (BFF, ADR-037 in
[docs/architecture.md](../docs/architecture.md); the token flow is section 5.4 of
[docs/AUTH_PLAN.md](../docs/AUTH_PLAN.md)). Tokens never reach the browser:

1. `GET /auth/login?returnTo=` creates a login transaction (`state`, `nonce` and a PKCE verifier,
   32 random bytes each; single use, 10 minutes, at most 10 pending per client address and 10,000
   in all, the oldest evicted first), sets `__Host-hr_login` and
   redirects to Keycloak's authorization endpoint (`response_type=code`, S256 challenge,
   `scope=openid email profile`). `returnTo` must be a same-origin path outside `/auth`
   (`src/server/security/return-to.ts`); anything else becomes `/organizations`. Sign-in starts are
   limited to 30 per minute per client address. `HEAD /auth/login` answers 405 and creates nothing
   (Next.js would otherwise run the GET handler for it).
2. Keycloak's sign-in pages run on the sign-in host; HookRelay never sees the password.
3. `GET /auth/callback` consumes the transaction, compares `state`, exchanges the code at the
   **internal** token endpoint with `client_secret_basic` and the verifier, checks the ID token's
   signature (JWKS), `iss`, `aud`, `nonce` and `exp`, deletes any session named by an incoming
   cookie and creates a new one under a new 256-bit ID (`__Host-hr_session`: HttpOnly, Secure,
   SameSite=Lax, Path=/, no Max-Age).
4. Sessions live in process memory (`src/server/session/store.ts`): at most 10 per Keycloak
   subject (a new sign-in beyond that evicts the subject's own least recently used session) and at
   most `HOOKRELAY_SESSION_MAX_ENTRIES` in all (the least recently used is evicted), idle and
   absolute timeouts, keyed by the SHA-256 of the cookie value. A restart signs everyone out of the BFF; the next request signs in again through
   Keycloak's SSO session without a password prompt.
5. Every Server Component and Server Action reads the session through `src/server/dal/session.ts`
   (`verifySession`, `getCurrentUser`), which refreshes the access token when it expires within 30
   seconds, once per session at a time (Keycloak rotates refresh tokens and refuses a reused one).
   `dal/session.ts` only adapts Next.js (`headers()`, `cookies()`, `redirect()`); the decisions are
   in `src/server/dal/render.ts`, which is unit-tested.
   The backend client (`src/server/backend/client.ts`) sends `Authorization: Bearer` and
   `X-Request-Id` to `HOOKRELAY_BACKEND_INTERNAL_URL`, never a cookie, and validates every answer
   with zod.
6. A backend 401 ends the session: the render deletes the store entry and redirects to
   `/auth/session-ended`, which clears the cookie and signs in again once; when that new session
   also gets a 401 (for example an account being deleted), it shows "We could not open your
   dashboard" instead of looping through Keycloak. If Keycloak's token endpoint cannot be reached
   during the callback, the page "Sign-in is unavailable" answers 502.
7. `POST /auth/logout` (a plain HTML form, so it works without JavaScript) deletes the session,
   clears the session, login and invitation cookies and redirects to Keycloak's end-session
   endpoint with `id_token_hint` and `post_logout_redirect_uri=<origin>/signed-out`.

`src/proxy.ts` runs before every route except `/_next/static`, `/_next/image` and `/favicon.ico`:
it refuses every POST, PUT, PATCH and DELETE whose `Origin` is missing, `null` or not exactly
`HOOKRELAY_DASHBOARD_ORIGIN` (403 "Forbidden"), sets a fresh nonce Content-Security-Policy on the
request and the response, sends any path outside the public list of
`src/server/security/public-paths.ts` without a session cookie to sign-in, and adds
`Referrer-Policy: same-origin`, `nosniff`, a closed Permissions-Policy, cross-origin isolation and
`Cache-Control: no-store`. The state-changing endpoints are `POST /auth/logout` and, in bounded
ways, the two GET handlers `/auth/callback` (bound to the login transaction) and
`/auth/session-ended` (it never touches a live session); there is no Server Action yet.

Logs are one JSON line per BFF request and OIDC step on stdout (`bff_request`), plus `bff_stats`
every 60 seconds (live sessions, login transactions, refresh failures). They never contain
cookies, tokens, `code`, `state`, `nonce`, query strings or bodies (`src/server/log.ts`).

### Configuration

Read by `src/server/config.ts` and validated once by `register()` in `src/instrumentation.ts` when
the server starts; an invalid configuration logs the variable names (never the values) and stops
the process with status 1. `next build` needs none of them. FRONTEND_PLAN section 8 is the
reference.

| Variable | Example | Rule |
|---|---|---|
| `HOOKRELAY_DASHBOARD_ORIGIN` | `https://app.example.in` (local `http://localhost:3001`) | exact origin; `http://` only for `localhost` or `127.0.0.1` with a port, otherwise `https://` with a dotted host |
| `HOOKRELAY_BACKEND_INTERNAL_URL` | `http://backend:8080` | origin of an internal host (no dot) |
| `HOOKRELAY_OIDC_ISSUER` | `https://auth.example.in/realms/hookrelay` | the same localhost rule; path exactly `/realms/hookrelay` |
| `HOOKRELAY_OIDC_INTERNAL_BASE_URL` | `http://keycloak-edge:8080` | origin of an internal host (no dot) |
| `HOOKRELAY_OIDC_CLIENT_ID` | `hookrelay-dashboard` | |
| `HOOKRELAY_OIDC_CLIENT_SECRET_FILE` | `/run/secrets/keycloak-dashboard-client-secret` | a readable file of at most 256 bytes; never an environment value |
| `HOOKRELAY_SESSION_IDLE_SECONDS` | `1800` (default) | 300 to 7,200 |
| `HOOKRELAY_SESSION_ABSOLUTE_SECONDS` | `43200` (default) | 3,600 to 86,400 |
| `HOOKRELAY_SESSION_MAX_ENTRIES` | `10000` (default) | 100 to 25,000; the bound fits the image's 384 MiB heap (`SESSION_MAX_ENTRIES_LIMIT` in `src/server/config.ts`), so raise it only with the heap limit |
| `HOOKRELAY_BACKEND_TIMEOUT_MS` | `5000` (default) | 500 to 30,000 |

### Local run against the local Keycloak

The local Compose stack serves Keycloak at `http://localhost:8180` with the realm file
`config/keycloak/hookrelay-realm.local.json` (redirects to `http://localhost:3001`) and the backend
at `http://localhost:8080` (root [README.md](../README.md), "Local Keycloak"). Keycloak generates the
dashboard client's secret on import; read it once with a temporary administrator
([docs/runbooks/keycloak-operations.md](../docs/runbooks/keycloak-operations.md)) into a file outside
the repository, and create a test user there.

```bash
docker compose up -d keycloak backend postgres rabbitmq
cd frontend
HOOKRELAY_DASHBOARD_ORIGIN=http://localhost:3001 \
HOOKRELAY_BACKEND_INTERNAL_URL=http://localhost:8080 \
HOOKRELAY_OIDC_ISSUER=http://localhost:8180/realms/hookrelay \
HOOKRELAY_OIDC_INTERNAL_BASE_URL=http://localhost:8180 \
HOOKRELAY_OIDC_CLIENT_ID=hookrelay-dashboard \
HOOKRELAY_OIDC_CLIENT_SECRET_FILE="$HOME/.config/hookrelay/dashboard-client-secret" \
npm run dev
```

Open `http://localhost:3001` in **Chromium or Firefox**: they treat `localhost` as a secure
context and accept the `Secure` `__Host-` cookies over `http://`; Safari does not, so use one of
those browsers or the end-to-end stack of step F.3 at `https://app.localhost`. In development
(`next dev`), the policy adds `'unsafe-eval'` to `script-src` and allows inline styles (React's
debugging information needs them); `upgrade-insecure-requests` is sent only for an `https://`
dashboard origin.

### Local run in Compose

The root `docker-compose.yml` has an opt-in `frontend` service (profile `dashboard`) that builds
this directory's image and serves it on `http://localhost:3001`, with the same local Keycloak,
backend and secret file as above (`HOOKRELAY_DASHBOARD_CLIENT_SECRET_FILE`, default
`~/.config/hookrelay/dashboard-client-secret`):

```bash
docker compose --profile dashboard up -d --build
```

It runs read-only without capabilities, like the beta's service. Step F.3 checked it with
`docker compose config` only; the end-to-end stack below is the tested path.

## Container image

`Dockerfile` (step F.3, ADR-038 amendment) builds the standalone server in two stages on the pinned
`node:26.13.0-alpine3.24` base:

```bash
docker build -t hookrelay-frontend:local frontend        # from the repository root
docker image inspect --format '{{.Config.User}} {{json .Config.Healthcheck.Test}}' hookrelay-frontend:local
```

- The build context is this directory, and `.dockerignore` denies everything but `package.json`,
  `package-lock.json`, `.npmrc`, `next.config.ts`, `tsconfig.json`, `src/` and `public/`: a local
  `.env*` file, `node_modules`, `.next`, the tests and the reports never reach the build
  (`../scripts/test_frontend_build_context.sh` proves it). Add a file to both lists when the build
  needs it.
- The build fails if `sharp` or `@img` is traced into `.next/standalone`; the runtime stage holds
  only the standalone server, `.next/static` and `public/`, without the npm CLI, and raises the
  Alpine packages Trivy reported to their fixed versions.
- It runs as `node` (uid 1000) on port 3000 with `NODE_OPTIONS=--max-old-space-size=384`, and its
  health check fetches `/healthz` with `node` (no shell tool needed). The standalone server writes
  nothing at run time, so a read-only root file system with a small `/tmp` is enough.
- CI scans it with Trivy (`HOOKRELAY_SCAN_REPORT_NAME=frontend`, no ignore file) and checks its image
  SBOM with `../scripts/check-frontend-sbom.py`; the release signs it and attests that SBOM
  ([docs/release-process.md](../docs/release-process.md)). The beta service is `frontend` in
  [deploy/compose.prod.yml](../deploy/compose.prod.yml) ([deploy/README.md](../deploy/README.md#dashboard-step-f3)).
- Base updates: Dependabot's docker group `node-base` (`.github/dependabot.yml`) updates the
  `node` base of this `Dockerfile` and of `../postman/newman/Dockerfile` in one pull request, and
  `../scripts/test_frontend_build_context.sh` reads the base from this `Dockerfile` (both stages
  must name the same digest-pinned reference), so a digest refresh needs no other change. A new
  Node.js version (a tag change) is a reviewed upgrade (AGENTS.md 2.1) and still needs manual edits
  on that pull request, which `../scripts/check-stack-versions.py` enforces: `.nvmrc`,
  `package.json` `engines.node` (and `engines.npm` and `packageManager` when the bundled npm
  changes), `node-version` in `../.github/workflows/verify.yml`, the Node.js rows of `AGENTS.md`
  and `../docs/stack-versions.md`, and the admission record in `../docs/dependency-review.md`. The
  pinned image in the offline command below is documentation and is refreshed by hand.

## End-to-end tests

`e2e/` holds the Playwright suite (14 tests, each in Chromium and Firefox): sign-in through
Keycloak's own pages to the protected placeholder `/auth-check`, sign-out with and without
JavaScript, the session cookie's attributes, no token in browser storage, session fixation, the
Origin check on sign-out from a same-site origin (`https://app.localhost:8443`, whose forged POST
carries the session cookie) and from a cross-site one (`https://evil.localhost`), the back button,
the CSP blocking an injected script, the response headers, the API host's 404 for the console path, the loop breaker
with a backend that answers 401, and Caddy's access log without the callback's code and state.

They run against the beta topology (`deploy/compose.prod.yml` with `deploy/compose.smoke.yml`:
Caddy's internal CA at `https://app.localhost`, `https://auth.localhost`, `https://api.localhost`)
and the real Keycloak, never against `next dev`. The browsers come from the digest-pinned
Playwright image, whose version must equal `@playwright/test` in the lock file; never run
`npx playwright install`. From the repository root, after building the images and running
`npm ci --ignore-scripts` here:

```bash
python3 scripts/verify-dashboard-e2e.py --image hookrelay-review:local   --postgres-image hookrelay-postgres:local --keycloak-image hookrelay-keycloak:local   --frontend-image hookrelay-frontend:local
```

The script starts the stack with generated secrets, creates a temporary Keycloak administrator,
runs `configure-realm.sh`, mirrors Caddy's log into a file the tests read, and runs Playwright in
Caddy's network namespace (`global-setup.ts` creates two users through Keycloak's admin API). A
second phase recreates the backend with a mismatched audience and runs only the tests tagged
`@backend-401`. A phase passes only when both browser projects ran every test of the phase (the
count of test declarations in `e2e/*.spec.ts`: 13 and 1 per browser) without a failure, error or
skip. It captures every container log before the backend is recreated (the recreate discards the
main phase's backend log) and again at the end, scans both captures for the generated secrets,
passwords and tokens, removes each Playwright container (also after a timeout) and the stack, and
fails when the stack cannot be removed. Reports: `build/reports/playwright/<phase>/` (HTML report,
JUnit, screenshots of failures) and `evidence.txt` (memory, image size, the headers of
`/auth-check`); `--report-dir` is deleted first, so it must lie below `build/` or the temporary
directory. CI runs it in the `frontend-e2e` job of `.github/workflows/verify.yml`.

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
  `src/server/backend`, `src/server/dal/render.ts`, `src/server/errors.ts`) take clock, `fetch`,
  configuration and randomness as parameters and never import `next/*`; they are unit-tested with
  `node --test`.
- Never test an error with `instanceof` of a BFF class. Next.js evaluates a server module once per
  bundle (instrumentation, each route handler, each page), and the process's Bff is built from the
  instrumentation bundle's copy, so a route handler or page holds a different copy of the class.
  Use the guard that the class's module exports (`isSessionEndedError`, `isBackendError`,
  `isOidcGrantError`, `isRefreshUnavailableError`, `isConfigError`); they read a brand that
  `src/server/errors.ts` puts on every error. ESLint forbids `instanceof` with these classes, and a
  new error class gets a kind in `ERROR_KINDS` and in the rule of `eslint.config.mjs`.
  `test/cross-bundle.test.ts` reproduces the bundles with Node module hooks
  (`test/support/second-bundle.ts`).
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
  sh -c 'npm ls --all && npm run lint && npm run typecheck && npm test && npm run build && npm run test:standalone'
```

To create or change the lock file, run `NPM_CONFIG_USERCONFIG=/dev/null npm install
--package-lock-only --ignore-scripts --engine-strict=false` on the host, then install as above.
The host-only commands (`node scripts/audit-gate.mjs`, `npm audit signatures`,
`../scripts/frontend-sbom.sh`) work with the same `node_modules`, because they read the lock file
or package metadata only; run them with `NPM_CONFIG_USERCONFIG=/dev/null` too. GitHub Actions uses
Node.js 26.13.0 directly with `engine-strict`, so CI stays the authority for the version checks.

## Layout

See FRONTEND_PLAN section 5.2. After step F.3:

- `src/proxy.ts` — Origin check, nonce CSP, public-path allowlist, security headers;
- `src/instrumentation.ts` — configuration check and housekeeping at server start;
- `src/app/` — `layout.tsx` (dynamic rendering), `page.tsx` (redirect), `signed-out/page.tsx`,
  `auth/{login,callback,logout,session-ended}/route.ts`, `(dashboard)/layout.tsx` (the
  authenticated shell, placeholder until F.4), `(dashboard)/auth-check/page.tsx` (a protected
  placeholder for the standalone check and F.3's e2e tests; F.4 deletes it), `healthz/route.ts`;
- `src/server/` — `config.ts`, `log.ts`, `bff.ts` (the process's stores and clients),
  `errors.ts` (error kinds that survive separate module instances),
  `session/` (store, cookies, verification and refresh), `oidc/` (client, login transactions,
  route handlers), `security/` (Origin check, `returnTo`, CSP and headers, public paths, the
  sign-in rate limit, forwarded request headers), `backend/` (client, problems, zod schemas,
  generated types), `dal/` (`render.ts` decisions, `session.ts` Next.js adapter, `current-user.ts`
  DTO);
- `src/lib/` — `format.ts`, `plain-text.ts`, `html-page.ts` (the route handlers' error pages);
- `test/` — `node:test` unit tests, with `test/support/fake-oidc.ts` (a fake realm with RS256
  tokens, JWKS, PKCE and rotating refresh tokens), `test/support/fake-console.ts` (a fake console
  API) and `test/support/second-bundle.ts` (a second instance of `src/server`);
  `test/standalone/` (checks of the built server); `scripts/audit-gate.mjs`; `audit-exceptions.json`;
- `Dockerfile`, `.dockerignore`, `public/favicon.ico` — the image (F.3);
- `e2e/` — `auth.spec.ts`, `security-headers.spec.ts`, `support.ts` (hosts, users, sign-in and
  sign-out steps, the CSP violation recorder), `global-setup.ts` (Keycloak test users);
  `playwright.config.ts` (Chromium and Firefox, `*.localhost` mapped to Caddy).
