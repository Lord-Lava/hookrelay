# HookRelay dashboard

The customer dashboard and its backend-for-frontend (BFF): a Next.js App Router application in
TypeScript strict mode. The plan is [docs/FRONTEND_PLAN.md](../docs/FRONTEND_PLAN.md); the toolchain
and supply-chain decision is ADR-038 in [docs/architecture.md](../docs/architecture.md); the rules
are [AGENTS.md](../AGENTS.md) section 15. Step F.1 is the scaffold: `GET /healthz`, the lint,
type-check, test, audit, licence and inventory gates, and CI. Step F.2 adds sign-in, server-side
sessions, the CSRF and CSP defences and the backend client (ADR-037; see "Sign-in and sessions"
below). Step F.3 adds the container image, the beta deployment and the Playwright suite (see
"Container image" and "End-to-end tests" below). Step F.4 adds the shell and the organization
pages (see "Pages" below), designed in [docs/design/dashboard.md](../docs/design/dashboard.md)
(APPROVED 2026-12-09: shell, tokens, components, copy). Step F.5 adds projects and API keys: the
projects panel of the overview, project creation and settings, and the API keys page with the
secret shown once. Step F.6 adds the operational pages: endpoints and their subscriptions (the
signing secret shown once), the deliveries with filters and dead letters, a delivery's attempts,
cycles and replay, and the event page with its data as text with every digit (see "Operational
pages" below).

## Toolchain

| Tool | Version | Pinned in |
|---|---|---|
| Node.js | 26.15.0 (LTS) | `.nvmrc`, `package.json` `engines.node` |
| npm | 11.21.3 (bundled with Node.js 26.15.0) | `engines.npm`, `packageManager` |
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
opens the protected page `/onboarding`, and checks the backend-401 loop breaker and the 502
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
   If Keycloak cannot refresh an access token that has expired (unreachable, slower than the
   4-second refresh deadline, or answering 5xx), the session is kept and a page or Server Action
   redirects to `/auth/sign-in-unavailable` (the invitation page shows its sign-in step instead), which answers 503 with `Retry-After: 10` and "Try again" and
   changes no session or cookie; for 10 seconds after such a failure no refresh is tried, so pages
   answer at once, and once Keycloak answers again the next page refreshes the kept session without
   a new sign-in (game day 2026-12-14, S-A1).
7. `POST /auth/logout` (a plain HTML form, so it works without JavaScript) deletes the session,
   clears the session, login and invitation cookies and redirects to Keycloak's end-session
   endpoint with `id_token_hint` and `post_logout_redirect_uri=<origin>/signed-out`.
8. Two minutes before the earlier of the idle and absolute timeouts, every dashboard page shows the
   time-limit warning (`IdleWarning`, step F.9, design D.20): "Stay signed in" at the idle limit,
   "Sign out now" and "Close" at the absolute limit, which nothing can move. The dashboard layout
   passes the remaining time the server computes; the browser counts it down on
   `performance.now()` and asks the read-only `getIdleDeadline()` Server Action again (it peeks at
   the store: no touch, no token refresh) at hydration, two minutes before the end, at zero, after
   `visibilitychange` to visible, after a persisted `pageshow` and when a 15-second watchdog sees
   its own wall clock run ahead of its monotonic clock (a sleep); it never compares the browser's
   clock with the server's. Only the server's "ended" sends the browser to `/auth/session-ended`;
   a failed check shows "Try again", and the server is asked again on its own after 30 seconds,
   backing off to two minutes, also once that dialog is closed. "Stay signed in" calls
   `extendSession()`, which verifies the session and touches it without the 60-second throttle.

`src/proxy.ts` runs before every route except `/_next/static`, `/_next/image` and `/favicon.ico`:
it refuses every POST, PUT, PATCH and DELETE whose `Origin` is missing, `null` or not exactly
`HOOKRELAY_DASHBOARD_ORIGIN` (403 "Forbidden"), sets a fresh nonce Content-Security-Policy on the
request and the response, sends any path outside the public list of
`src/server/security/public-paths.ts` without a session cookie to sign-in, and adds
`Referrer-Policy: same-origin`, `nosniff`, a closed Permissions-Policy, cross-origin isolation and
`Cache-Control: no-store`. The state-changing endpoints are `POST /auth/logout`,
`POST /invitations/stash`, `POST /account/theme` (the theme preference cookie, decision D-F16 of
the plan; Origin-checked again in the handler), the Server Actions of the pages below (each verifies the session again
and validates its input) and, in bounded ways, the two GET handlers `/auth/callback` (bound to the
login transaction) and `/auth/session-ended` (it never touches a live session).

Logs are one JSON line per BFF request, Server Action and OIDC step on stdout (`bff_request`),
plus `bff_stats` every 60 seconds (live sessions, login transactions, invitation stash entries,
refresh failures) and `bff_request_error` for each server error Next.js captures (the request ID
and the digest that the error page shows as its reference, from `onRequestError` in
`src/instrumentation.ts`; never the error's message). They never contain cookies, tokens,
invitation tokens, `code`, `state`, `nonce`, query strings or bodies (`src/server/log.ts`).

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
| `HOOKRELAY_KEYCLOAK_ACCOUNT_URL` | `https://auth.example.in/realms/hookrelay/account` (local `http://localhost:8180/realms/hookrelay/account`) | the same localhost rule, in serialized form without query, fragment or credentials, and below `HOOKRELAY_OIDC_ISSUER` (`<issuer>/...`); the account page's only link to Keycloak's account console (F.7) |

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
HOOKRELAY_KEYCLOAK_ACCOUNT_URL=http://localhost:8180/realms/hookrelay/account \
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

## Pages

The routes of steps F.4, F.5 and F.7 (FRONTEND_PLAN section 6; wireframes E.1 to E.12, E.19 and
E.20 of [docs/design/dashboard.md](../docs/design/dashboard.md); the F.6 pages are in "Operational
pages" below). The dashboard requires JavaScript: with it off, a page below the shell shows only its
loading skeleton, because Next.js streams the page into a boundary that the client reveals; the
sign-out form and the public pages work without it. Every dashboard page renders per request behind the session; organization and
project IDs come only from validated UUID path segments, and any other organization's ID or
project is "Page not found". Project URLs have no organization segment: the shell takes the
organization from the project's `organizationId`, read from the console API with the project. Controls a role cannot use are not rendered
(`src/server/permissions.ts` mirrors AUTH_PLAN section 6.2 for display only); the backend still
decides, and its 403 reads "You do not have permission".

| Route | Content | Role |
|---|---|---|
| `/` | redirect: `/organizations` with a session cookie, else sign-in | — |
| `/verify-email` | the verification hint, "Sign in again", "Use a different account" and "Delete account" (to `/account`); every other dashboard path except `/account` redirects here while the email is unverified | session, unverified |
| `/account` | the profile (name, email and whether it is verified), the link to Keycloak's account console for the password, two-factor authentication and sessions (the configured `HOOKRELAY_KEYCLOAK_ACCOUNT_URL`), and the danger zone: type "delete my account" to delete the account. A sole owner gets the list of organizations that need another owner first (linked to their members pages) and stays signed in; a deletion ends the dashboard's session and goes to `/signed-out`, through Keycloak's end-session endpoint when Keycloak's own deletion is still pending (202), so its SSO session ends too, and also when no answer arrived within the deletion's own 30 s deadline: the deletion may have been committed, so `/signed-out` then says it may still be completing. An unverified user sees the profile and the deletion only, without the organization navigation | session (unverified allowed) |
| `/onboarding` | create an organization (the creator becomes its owner); `/organizations` sends a user without memberships here | session |
| `/organizations` | the user's organizations (bounded, at most 100) | session |
| `/organizations/[organizationId]` | name, the user's role, the projects with their environment (F.5; "New project" for owners and admins) and the sections; usage arrives with F.8 | every member |
| `…/projects/new` | create a project: a name (1 to 120 characters) and an environment chosen deliberately (the select preselects none; it never changes) | owner, admin |
| `…/settings` | rename; for owners, the danger zone: type the organization's name to deactivate it (every API key and open invitation revoked at once, queued deliveries still complete; the page then shows what was revoked and the organization's pages answer "Page not found") | owner, admin; deactivate: owner |
| `…/members` | keyset pages of 50 (`limit` always sent, "Next page" carries the cursor unchanged, "First page"; the browser's Back returns), role changes and removal within the rank rule, leaving | every member; changes: owner, admin |
| `…/invitations` | invite by address and role (the accept link is shown once), open invitations as keyset pages of 50, revoke | owner, admin |
| `…/audit` | the audit log: keyset pages of 50, newest first ("Next page", "First page"), filtered by project (the choices from `GET …/projects`; an ID field above 100 projects; an invalid value is a field error and sends no request); actor (email, "Deleted user", "HookRelay" or "Operator"), action, the API's details as text, the request ID and the target, long values cut with an ellipsis | owner, admin |
| `/projects/[projectId]` | the project's name, environment and ID, the endpoints panel (the first offset page) and the five most recent dead letters (F.6), and the way to its API keys | every member |
| `/projects/[projectId]/settings` | rename; the environment and the ID | owner, admin |
| `/projects/[projectId]/api-keys` | keyset pages of 50 (active keys; "Show revoked keys" adds `includeRevoked=true`): name, the public prefix `hr_live_<prefix>_…`, created by ("Operator" for an operator's key), last used (accurate to about a minute) and status; "Create key" shows the new secret once ("Store this key now; it cannot be shown again"); revoking asks first | every member; create and revoke: owner, admin, developer |
| `/invitations/accept#token=…` | public: the page's script reads the token from the fragment, removes it from the address bar at once, posts it to `/invitations/stash` and signs in; then "Join this organization?" accepts it with a Server Action | public, then session |
| `/signed-out` | the post-logout page | public |

`POST /invitations/stash` keeps the token on the server across the sign-in redirect
(`src/server/invitations/stash.ts`): the Origin check and the sign-in bucket of `/auth/login`, a
JSON body of at most 1 KiB with a well-formed token, at most 10,000 entries for 15 minutes, named
by the `__Host-hr_invite` cookie and used once. The 1 KiB limit holds at the edge: Next.js reads a
body for `proxy.ts` before the handler runs, so Caddy answers 413 to a larger stash body
(`deploy/caddy/dashboard-site.caddy`); the handler's own bounds are the second layer.

A new API key's secret exists only in its Server Action's result and the form's state: the action
takes the form data only (no earlier result goes back to the server), the BFF never logs or stores
it, the response is `Cache-Control: no-store` like every response of the proxy, and Done, leaving
the page or a reload discards it. The project of every project action comes from the page's path.

Lowering a role, removing a member, leaving, revoking an invitation and revoking an API key ask in
a modal dialog first (decision D-UI6: Cancel focused, focus trapped and returned); results appear in
a status region above the list. Deleting the account and deactivating an organization ask for a
typed confirmation instead (design D.11): the Server Action compares the text before any call
(`src/server/offboarding-forms.ts`, after stripping what Java's `String.strip()` strips, as the
backend strips `confirmName`; the organization's name is sent as typed), and the backend checks
again (`X-Confirm-Delete`, `confirmName`). Account deletion reads the session's ID token only to
build the one end-session redirect of a pending deletion; it is never logged and never reaches the
page. That redirect is a GET to Keycloak's end-session endpoint with `id_token_hint`, as
`/auth/logout` does it (OIDC RP-Initiated Logout allows it): the token is visible in the browser's
own network and redirect records only, and neither Caddy (its access log drops `Location` and
`X-Action-Redirect` on every host) nor Keycloak logs it. A POST form would need a nonce'd
auto-submitting page under the CSP for little gain (F.7 security review S2, decided by the
maintainers). After a deletion, the user's other dashboard sessions end at their next console call,
which the backend answers 401; until then another tab may still show pages from the browser's
router cache (Back and Forward), but nothing new is fetched, because every render and action makes
a console call (review S3). Timestamps show the exact UTC time from the server and switch to relative text with
a local-time tooltip in the browser (`src/components/RelativeTime`). Styles are CSS Modules over
the design tokens (design section C): the brand registry's colours and font stacks in the
generated `src/styles/tokens.generated.css` (`python3 scripts/build-brand.py` writes it; never edit
it) and the dashboard's own density, radii, motion and shadows in `src/styles/tokens.css`; the
typefaces are the registry's self-hosted Atkinson Hyperlegible Next and JetBrains Mono
(`src/styles/fonts.css`, files and checksums in `src/styles/fonts/`); icons are `lucide-react`. There is no inline
style anywhere: the production CSP refuses them, and ESLint forbids `style` props and `<style>`.
Links never prefetch (`src/components/Link`): a prefetch from a public page would follow the
proxy's redirect into `/auth/login`.

## Operational pages

Step F.6 (FRONTEND_PLAN section 6 and F.6; wireframes E.10 and E.13 to E.18 of
[docs/design/dashboard.md](../docs/design/dashboard.md)). Every ID comes from a validated UUID
path segment; another project's endpoint, delivery or event is "Page not found". Endpoint URLs,
destinations, event types, error codes and header values are text, never links (an endpoint's link
targets its own page and only shows its URL).

| Route | Content | Role |
|---|---|---|
| `/projects/[projectId]/endpoints` | offset pages of 20 (`page` and `size` always sent, "Page N of M" from `total`, "Previous page" and "Next page"; a page past the last links to the last page); "New endpoint" creates one with an `https://` URL (the backend validates it: scheme, port 443, address policy) and an optional description, and shows its signing secret once ("Store this signing secret now; it cannot be shown again") | every member; create: owner, admin, developer |
| `…/endpoints/[endpointId]` | state, URL, ID and times; details (URL, description); enable, or disable after a confirmation; subscriptions as offset pages of 50 (subscribe with an event type of the console's pattern, unsubscribe without a dialog); rotate the signing secret after a confirmation (the new one shown once); delete in the danger zone (back to the list with "Endpoint deleted. Queued deliveries to it were cancelled.") | every member; changes: owner, admin, developer |
| `/projects/[projectId]/deliveries` | filters (status, "Dead-lettered" being the dead-letter view; endpoint, from `GET …/endpoints?page=0&size=100`, an ID field above 100 endpoints; created from and before as `datetime-local` in the browser's time zone, sent as UTC ISO instants) in a GET form; keyset pages of 20 with "Next page" and "First page" | every member |
| `…/deliveries/[deliveryId]` | state, destination, event, endpoint, cycle, attempts, the last error code with its legend, times; attempts and cycles as keyset pages of 50 (`attemptsCursor`, `cyclesCursor`); replay for a dead-lettered delivery | every member; replay: owner, admin, developer |
| `/projects/[projectId]/events/[eventId]` | type, ID, acceptance time, idempotency key, the data as text, the event's deliveries as keyset pages of 20 | every member |

**Paging.** Keyset lists send `limit` on every request (deliveries and event deliveries 20, attempts
and cycles 50) and pass the opaque cursor back unchanged with the filters it is bound to; there are
no totals. Offset lists send `page` and `size` (endpoints 20, subscriptions 50). Every paging and
filter value of a page's URL is validated before any request (`src/lib/paging.ts`,
`src/lib/delivery-filters.ts`: integers in range, the status enum, a UUID, an ISO-8601 instant
with a zone, a cursor of at most 128 `[A-Za-z0-9_-]`); an invalid one is a field error or "This page
link is no longer valid", never a request. The request builders always write the explicit values
(`test/paging.test.ts`, `test/project-resources-dal.test.ts`).

**Replay.** The form carries a hidden `idempotencyKey`, a UUID generated when the page renders, and
an optional reason of at most 160 characters; "Replay delivery" asks first. The Server Action sends
`Idempotency-Key`; 202 is "Replay started: cycle N", 200 (the same key and reason again, for example
a double submission) "This replay was already started: cycle N", 409 the backend's sentence (with
"Open the endpoint" when it is disabled), 429 "Too many replays for this project. Try again in N
seconds."

**Event data.** The DAL reads the event as text and parses it with `JSON.parse` and a reviver that
returns `JSON.rawJSON(context.source)` for every number (`src/lib/json-source.ts`; Node.js 26.15.0
supports source text access), so `JSON.stringify(value, null, 2)` prints each number with its
original digits (`0.10`, `1E+400` and `-0` stay as written; PostgreSQL stores the data as
`numeric`, so an exponent comes back in plain notation). Indentation is bounded: deeply nested data
indents quadratically (256 KiB nested 500 deep would become about 131 MB), so the text is indented
only while it stays within 4 MiB and is otherwise the compact form, which the page says
("Shown without indentation"). `JsonText` renders that text as the text child of `<pre><code>`: no
`dangerouslySetInnerHTML`, no Markdown, no highlighting. The page sends the browser at most the
first 64 KiB; above that it shows "Show all", which fetches the whole text from
`GET /projects/{projectId}/events/{eventId}/data`, and "Download JSON", a link to the same route
with `?download=1` (`Content-Disposition: attachment`). The route reads the event again through the
DAL with the session's access token, so the backend scopes it to the project like the page; it
answers 401 without a live session, the console's 403 and 404, `no-store`, `nosniff` and
`application/json; charset=utf-8` (`src/server/event-data.ts`).

**One-time signing secrets.** As the API keys of F.5: the secret is only in the Server Action's
result and the panel's state (`OneTimeSecret`, outside every live region, focus on its warning,
discarded on Done and when the page is left), never logged (`src/server/dal/endpoint-actions.ts`
keeps the decisions and is tested with the real logger) and never in a URL or storage.

## Container image

`Dockerfile` (step F.3, ADR-038 amendment) builds the standalone server in two stages on the pinned
`node:26.15.0-alpine3.24` base:

```bash
docker build -t hookrelay-frontend:local frontend        # from the repository root
docker image inspect --format '{{.Config.User}} {{json .Config.Healthcheck.Test}}' hookrelay-frontend:local
```

- The build context is this directory, and `.dockerignore` denies everything but `package.json`,
  `package-lock.json`, `.npmrc`, `next.config.ts`, `tsconfig.json`,
  `scripts/third-party-notices.mjs`, `src/` and `public/`: a local
  `.env*` file, `node_modules`, `.next`, the tests and the reports never reach the build
  (`../scripts/test_frontend_build_context.sh` proves it). Add a file to both lists when the build
  needs it.
- The build fails if `sharp` or `@img` is traced into `.next/standalone`; the runtime stage holds
  only the standalone server, `.next/static`, `public/` and `THIRD-PARTY-NOTICES.txt`, without the
  npm CLI, and raises the Alpine packages Trivy reported to their fixed versions.
- `scripts/third-party-notices.mjs` writes `THIRD-PARTY-NOTICES.txt` in the build stage: the full
  licence text of every runtime package and of both typefaces, served at the public route
  `/third-party-notices` and linked as "Third-party notices" at the foot of every page. The build
  fails when a shipped package has no licence file (and no reviewed source in the script);
  `../scripts/check-frontend.py` rule 11 checks that it covers every runtime lock entry (run it
  after `npm ci`; without `node_modules` the rule reports "not checked").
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
  changes), the root entry's `engines` in `package-lock.json` (which no checker compares), `node-version` in `../.github/workflows/verify.yml`, the Node.js rows of `AGENTS.md`
  and `../docs/stack-versions.md`, and the admission record in `../docs/dependency-review.md`. The
  pinned image in the offline command below is documentation and is refreshed by hand.

## End-to-end tests

`e2e/` holds the Playwright suite (111 tests, each in Chromium and Firefox). `auth.spec.ts` and
`security-headers.spec.ts` (step F.3, moved to the real pages in F.4): sign-in through Keycloak's
own pages to `/organizations` or `/onboarding`, sign-out with and without
JavaScript, the session cookie's attributes, no token in browser storage, session fixation, the
Origin check on sign-out from a same-site origin (`https://app.localhost:8443`, whose forged POST
carries the session cookie) and from a cross-site one (`https://evil.localhost`), the back button,
the CSP blocking an injected script, the response headers, the API host's 404 for the console path, both of the
brand registry's typefaces served from the dashboard's origin and loaded (MW-Q24), the loop breaker
with a backend that answers 401, and Caddy's access log without the callback's code and state.
`organizations.spec.ts` and `invitations.spec.ts` (step F.4): onboarding, a viewer without role
controls, an admin's crafted "owner" refused by the backend, sixty members paged in order, the
timestamp tooltip, no page-level horizontal scroll at 320 CSS px, `/verify-email` for an address Keycloak no longer marks verified, axe scans (no
serious or critical violation), an invitation accepted in a second browser with a second user (the
token in no request URL), the email mismatch, the fragment removed from the address bar, the accept
page's script under the CSP, and Server Action posts with `Origin: null` from a sandboxed frame and
with the signed-in session cookie, both refused with 403. axe scans, in both browsers, onboarding,
the overview, the organizations list, the pristine settings page, the members page and an invalid
members page link, the empty invitations page, the revoke dialog, not found, the drawer at 375 px,
the accept page (incomplete link; signed in at "Join this organization?"; after an email mismatch;
after the link was used), `/verify-email` and the signed-out page. The settings page with its
error summary and the invitations page with the one-time link were scanned in Chromium only until
F.9: Playwright 1.65.2's Firefox crashed its content process whenever a scan followed typing in the
same document. Every Firefox scan now runs on a copy of the document (F.9, below). The verify-email test shortens the
dashboard client's access-token lifespan in Keycloak for its own duration (and restores it), so the
next render refreshes the token that carries the new `email_verified`.
`api-keys.spec.ts` (step F.5): a developer's key shown once and accepted by the machine API at
`https://api.localhost/v1/events` (202, `Idempotent-Replayed: false`), each secret in exactly one
HTTP response body of the browser's network log (the Server Action's, `no-store`), in no response or
request header (`Set-Cookie`, `Location`, `Cookie` and the rest, read with `allHeaders()`) and in no
request URL or body, with every request finished before each navigation and the test failing on
anything it could not read;
nothing of it after a reload or a return; a revoked key refused with 401 at once; a viewer without
create or revoke controls whose crafted creation call gets the backend's 403; the project form
without an environment and a key name over 80 characters; no page-level horizontal scroll at 320 CSS
px with a 120-character project name and an 80-character key name, neither with a break
opportunity; and axe scans of the F.5 pages. axe scans, in both browsers, the overview without and
with a project, the new project form, the project overview and settings, the API keys page empty,
with one key and with a revoked key, the revoke dialog and the drawer at 375 px on a project page.
Three states were scanned in Chromium only until F.9: the new project form with its error summary,
the API keys page with the key form open, and with the one-time secret. Playwright 1.65.2's Firefox
crashed its content process when a scan followed typing into, or focusing, a form field in the same
document (2026-12-09); every Firefox scan now runs on a copy of the document (F.9, below).
`endpoints.spec.ts`, `deliveries.spec.ts` and `operations-accessibility.spec.ts` (step F.6, helpers
in `operations.ts`; `network-log.ts` holds the network log that F.5 and F.6 share): a developer's
endpoint whose signing secret is shown once, in exactly one HTTP response (the Server Action's,
`no-store`) and in no live region, then subscribed; twenty-five endpoints as two offset pages with
the total and the link from beyond the last page; event data and an endpoint description with
`<script>`, `<img onerror>`, `javascript:` and Markdown payloads rendered inert (no element in the
data's `code`, nothing run, no dialog, no CSP violation); a forty-digit number and `1499.10` shown
digit for digit; a payload above 64 KiB shown in part (its tail in neither the page's HTML nor its
RSC payload), then in full from the data route, and downloaded with the same text; a dead letter replayed (202, "Replay started: cycle 1", a new cycle), the
replay form submitted twice at once (two requests with one key, one new cycle, "This replay was
already started"), a disabled endpoint's 409 with the way to the endpoint and the reason kept for
the retry, a reason over 160 characters refused with a focused error summary, no replay control for a
delivered delivery or a viewer (who sees the endpoint pages without controls); fifty deliveries
paged once each in the backend's order, "Next page" by keyboard returning the view to the list, and
a broken page link (limit out of range, malformed or 129-character cursor) answered with "This page
link is no longer valid" and "First page"; no page-level horizontal scroll at 320 CSS px with a URL
and an event type at the contract's maximum (2048 and 128 characters, cut with an ellipsis in the
lists, whose tables stay near their designed width), nor at 768, 1024 and 1280 px, where the
filters' disclosure button is hidden; the deliveries table at 768 and 1024 px is as wide, column by
column, with the server's time text before hydration as with relative times (the endpoints list is
not compared); and axe scans of every F.6 page
and dialog (disable, rotate, delete, replay). Four states were scanned in Chromium only until F.9,
which scans every Firefox state as a copy of the document (below): the
endpoint form with a typed URL and the one-time signing secret after it (F.4's and F.5's crash of
Firefox's content process when axe meets typing), and the rotated signing secret and the delivery
after a replay: Firefox also crashed when axe met the re-render of a Server Action, first after a
scanned confirm dialog in the same document and then, with the rotation started in a fresh
document, at the scan of the rotated secret. One region is scanned in Chromium only: on the page
of an event above 64 KiB, Firefox's scan leaves out the data region (`pre[role="region"]` "Event
data", 64 KiB of text), because Firefox crashed in that scan of a freshly loaded page in CI (run
48387584654); the rest of that page, its note, "Show all" and "Download JSON" are scanned in
Firefox, and the small event's data region is scanned in both browsers. Every scan starts once the
page's requests are done and two frames are painted. The rotation and the replay start in a fresh
document; every other page and dialog is scanned in full in both browsers. The events, endpoints and deliveries come from the machine API
with an API key the test created in the dashboard, as a customer's service would make them; the
behaviour each test names is checked in the dashboard.
`account.spec.ts`, `deactivation.spec.ts` and `audit.spec.ts` (step F.7, helpers in
`offboarding.ts`; every destructive test deletes only users created for it): a member deletes the
account from the account menu's page and its credentials no longer sign in; a deletion that
Keycloak's admin API answers 503 for once (the stack's fault proxy, below) is pending, and the
end-session redirect leaves the user in Keycloak without a session, the ID token in no response body
and in no request but that one redirect, and a later visit at Keycloak's sign-in form; a sole owner
gets the list of organizations (one of them with a 110-character unbroken name, no page-level
horizontal scroll at 320 px) and stays signed in; a mistyped phrase and a request with the field
removed change nothing; an unverified user reaches the page from `/verify-email`; the account
console link is the configured URL; a wrong organization name changes nothing, the exact one
revokes the organization's API key at once (401) and its pages answer "Page not found"; an admin's
crafted deactivation, replayed from the owner's captured request with the admin's session, gets
the backend's 403, and an owner's crafted deactivation without the field, or replayed after a
rename, is refused with the organization still active; both deletions clear the session, login and
invitation cookies; an admin reads the audit log newest first and by project, an invalid project
value is a field error; the harness's seeded audit log (below) pages by 50 with the filter kept by
both links, shows the system and operator actors, keeps its widest row inside the table's region at
1280 and 320 px (at 320 px as wide with the server's time text before hydration), keeps an unlisted
project selected, and offers the first page for a broken page link; the member's deletion shows
"Deleted user" in the owner's audit log; a developer gets the
permission page. axe scans every new page and state in both browsers; those reached by typing in
the document (the sole owner's refusal, the mistyped phrase, the wrong organization name and the
deactivated organization) were scanned in Chromium only until F.9, because typing then scanning
crashed Playwright 1.65.2's Firefox.
Assertions on a token, secret, log, page or network answer go through `e2e/leak-safe.ts`, whose
failure messages never quote the value (F.7 tests review T9; `test/e2e-leak-guard.test.ts` keeps
the suite that way), and the harness prints Playwright's output and rewrites its JUnit report
without anything of the form of a token or secret.
`idle.spec.ts`, `a11y.spec.ts`, `keyboard.spec.ts` and `headers-all-routes.spec.ts` (step F.9;
helpers in `idle-actions.ts`, `keyboard.ts`, `routes.ts` and `snapshot.ts`): the session's
time-limit warning with Playwright's fake clock (`page.clock`) for the browser and the test's own
clock for the server: the built image's clock cannot be moved, so the idle warning's two Server
Actions run for real and the test rewrites the duration in their answers
(`test/support/idle-wire.ts` holds their form, which the standalone check proves on the build) or
lets the real answer through. Only documents loaded after the rewriting starts are rewritten (an
init script marks their requests with a header that is removed before the server sees them), and
the tests also wait for the sign-in page's own read to be answered before leaving it, so no
earlier document's read takes a planned answer (main's Verify run 48668934286); where the server must say "ended", the BFF session really ends (its
cookie signed out from a separate request context). Covered: the warning at two minutes and "Stay
signed in" (focus trapped and returned, the next load needs no sign-in), an ended session at "Stay
signed in" (signed out to Keycloak's form), soft navigations that keep the dialog closed, the
warning at the absolute limit and an extension that cannot pass it, a browser clock an hour ahead
or behind, a zero recheck that re-arms, a simulated sleep with `performance.now()` frozen followed
by `visibilitychange`, a synthetic persisted `pageshow`, and a sleep that only the wall-clock
watchdog sees, each discarding the answer of a request from before; axe on the dialog's three
forms. Every route of FRONTEND_PLAN section 6 (before F.8) is scanned with axe in a fresh document
in both browsers, with one `h1`, no skipped heading level and no page-level horizontal scroll at 320
and 640 CSS px; `/verify-email` and the unverified `/account`, the signed-in invitation page, the
forbidden page, the signed-out page and the route handlers' sign-in-expired and loop-breaker pages
too. Every axe scan of the suite runs live in Chromium and, in Firefox, on a copy of the same DOM
(every field's value kept, scripts removed) in a fresh page of the same browser context:
`expectNoSeriousAxeViolations` of `support.ts` decides it for every spec, and
`test/e2e-axe-guard.test.ts` keeps every scan going through it. Playwright 1.65.2's Firefox crashes
its content process, intermittently, during axe's analysis of a live document: after typing or a
Server Action, and in CI also on freshly loaded pages. The states that F.4 to F.7 scanned in
Chromium only are scanned in both browsers that way; the event above 64 KiB keeps its Firefox
exclusion. Reduced motion removes the 120 ms colour transitions, and forced colours
keep the focus ring where the browser emulates them. One keyboard-only test per journey of F.4 to
F.7 (onboarding with the skip link; inviting, accepting, lowering a role and removing a member; the
rename, the switcher and the drawer; a project, its rename and an API key's revocation; an
endpoint's creation, subscription, disabling and enabling; filtering deliveries, a replay and the
event's data region; the audit filter and its "Show exact times" button; deactivation; account
deletion) moves only with Tab and acts only with Enter, Space, typing and Escape, and fails when any
element Tab reaches lacks the focus ring. The skip link followed by Tab while the page is held
behind a loading skeleton (made in the document, since links do not prefetch and a held navigation
keeps the previous page) waits on main and reaches the breadcrumb's first link once the page is
shown, reaches the footer on a second Tab or at the 1 s limit (Playwright's clock), and does not wait
when the page's header precedes the skeleton; ten fresh loads with the skip link and an immediate
Tab must each reach the breadcrumb's first link (2026-12-11, design D.1). Each of these key
sequences starts once the shell is bound (`data-pending-content-focus`), because a Tab before the
shell hydrates is the browser's own. The security headers (the full nonce CSP with a fresh nonce,
`frame-ancestors 'none'`, `nosniff`, `Referrer-Policy: same-origin`, the Permissions-Policy, COOP,
CORP, HSTS, `no-store`, no Server or Via) of every page route, the public pages, the route
handlers and the proxy's 403; and no request outside the dashboard's origin while every
non-billing route loads (the browser's network log).
Playwright launches Chromium with `--disable-back-forward-cache`, so no e2e test uses the real
back-forward cache: the idle tests dispatch a persisted `pageshow` themselves, and Firefox's
behaviour with these `no-store` pages is not verified. `OneTimeSecret` discards its value in a
synchronous commit on `pagehide` and again on a `pageshow` from the cache;
`test/one-time-secret.test.ts` proves those listeners, not a browser's cache.

They run against the beta topology (`deploy/compose.prod.yml` with `deploy/compose.smoke.yml`:
Caddy's internal CA at `https://app.localhost`, `https://auth.localhost`, `https://api.localhost`)
and the real Keycloak, never against `next dev`. The monitoring services run as on a host, with
Alertmanager's private receivers (`deploy/compose.alert-private.yml`, rendered as `deploy.sh` does
before `up`), so the run sends no alert email and pings no dead man's switch. The browsers come from the digest-pinned
Playwright image, whose version must equal `@playwright/test` in the lock file; never run
`npx playwright install`. From the repository root, after building the images and running
`npm ci --ignore-scripts` here:

```bash
python3 scripts/verify-dashboard-e2e.py --image hookrelay-review:local   --postgres-image hookrelay-postgres:local --keycloak-image hookrelay-keycloak:local   --frontend-image hookrelay-frontend:local
```

The script starts the stack with generated secrets and the R7.3 webhook receiver
(`scripts/smoke-receiver.py` over HTTPS on 443 as `receiver.smoke.test`, on an internal network with
a free /24 of the globally routable `11.111.0.0/16`, trusted by the backend through the JVM's
standard trust-store properties with a run's ephemeral CA, as `scripts/verify-compose.py --e2e`
does; the backend runs the dispatcher; nothing in HookRelay is relaxed) and the Keycloak admin fault
proxy (`scripts/keycloak-admin-fault-proxy.py` on the edge network, between the backend's Keycloak
admin client and Keycloak: it forwards every request and answers 503 only to the first lookup of
each `deletionPending` test user, so `DELETE /v1/console/me` answers 202 for that user; the
offboarding job's interval is an hour, so it does not complete the deletion during the run),
creates a temporary Keycloak administrator,
runs `configure-realm.sh`, mirrors Caddy's log into a file the tests read, and runs Playwright in
Caddy's network namespace, with a hosts file that maps the `*.localhost` names to Caddy for the
test runner's own HTTP client (`global-setup.ts` creates a set of users per browser project
through Keycloak's admin API; before the tests the script inserts each project's paging
organization of 59 members and an invitation for its paging user with `psql`, because the console's
invitation quota of 30 per hour rules out building it through the API, and each project's audit
paging organization: 60 events, among them a system and an operator actor and the contract's widest
row, and an admin invitation for its `auditPaging` user). Every test of both
browsers comes from one address, so `support.ts` waits out the dashboard's sign-in limit (30
starts per minute, shared by `/auth/login` and `/invitations/stash`) and tries again, and the
null-Origin frame test grants Chromium's `local-network-access` permission to its attacker page
(Chromium keeps a public page's frame from reaching the local stack; in production both sites are
public). A second phase recreates the backend with a mismatched audience and runs only the tests tagged
`@backend-401`. A phase passes only when every selected browser project ran every test of the phase
(the count of test declarations in `e2e/*.spec.ts`: 110 and 1 per browser) without a failure, error or
skip. It captures the log of every container, the R7.3 receiver's and the fault proxy's included, before the backend is
recreated (the recreate discards the main phase's backend log) and again at the end, plus the
receiver's request log files, and scans them for the generated secrets, passwords and tokens and
for every API key and signing secret the tests created (they append each to a state file,
`HOOKRELAY_E2E_SECRETS_FILE`), as written, percent-encoded and form-encoded, removes each Playwright container (also after a timeout) and the stack, and
fails when the stack cannot be removed. Reports: `build/reports/playwright/<phase>/` (HTML report,
JUnit, screenshots of failures, the axe summaries) and `evidence.txt` (memory, image size, the
headers of `/organizations`); `--report-dir` is deleted first, so it must lie below `build/` or the temporary
directory. `--project chromium` or `--project firefox` runs one browser (both by default); `--shard N`
runs only shard `N`'s `*.spec.ts` files from `e2e-shards.txt` (and skips the `backend-401` phase when
none of those files declares `@backend-401`), while `--check-shards` validates that every `e2e/*.spec.ts`
file belongs to exactly one shard without Docker. Keep each spec file whole in one shard because
intra-file tests share per-file users, daily organization quotas and sequential state (such as
`auditPaging`'s seeded invitation in `e2e/audit.spec.ts`), whereas separate CI shards never share a
stack. Whenever `--project` or `--shard` narrows the run, the
Playwright run, its expected-test count and its JUnit suites check apply to that selection, while
the paging seed and Keycloak test users still cover both projects (global setup requires both), and
the log scan always checks the captured stack and receiver logs against every generated secret,
created API key or signing secret, paging token and test-user password across both projects. CI runs
it in the `frontend-e2e` matrix of `.github/workflows/verify.yml` (`browser` × `shard`), each with
`--project`, `--shard` and its own stack.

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
  `src/server/backend`, `src/server/invitations`, `src/server/dal/render.ts`, the DAL modules
  `organizations.ts`, `members.ts`, `invitations.ts`, `endpoints.ts`, `subscriptions.ts`,
  `deliveries.ts`, `events.ts` and `endpoint-actions.ts`, `src/server/permissions.ts`, `forms.ts`,
  `operations-forms.ts`, `shell.ts` and `errors.ts`) take clock, `fetch`,
  configuration and randomness as parameters and never import `next/*`; they are unit-tested with
  `node --test`.
- Never test an error with `instanceof` of a BFF class. Next.js evaluates a server module once per
  bundle (instrumentation, each route handler, each page), and the process's Bff is built from the
  instrumentation bundle's copy, so a route handler or page holds a different copy of the class.
  Use the guard that the class's module exports (`isSessionEndedError`, `isBackendError`,
  `isOidcGrantError`, `isConfigError`); they read a brand that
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
- No inline style: no `style` prop and no `<style>` element (ESLint `react/forbid-dom-props`,
  `react/forbid-component-props`, `react/forbid-elements`); the production CSP allows styles from
  `'self'` and the nonce only, while `next dev` allows inline styles, so a mistake would only show
  in the built image. Component CSS uses only `--hr-*` tokens.
- Components (`src/components/`) import nothing from `#server/*`; they get display data as props.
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
# an Intel or AMD host. Only the engine check is relaxed, because the host's Node.js is not 26.15.0.
NPM_CONFIG_USERCONFIG=/dev/null npm ci --ignore-scripts --engine-strict=false \
  --os=linux --cpu=arm64 --libc=musl

# Run a command in the pinned Node.js 26.15.0 image without network (the repository root is
# mounted because gen:api reads ../docs/openapi.yaml).
node_image='node:26.15.0-alpine3.24@sha256:5ad993aa6dbdfde1ee44f2e9d3cfba127e9985815965d4269b7ade77b54a8392'
docker run --rm --network none --user "$(id -u):$(id -g)" -e HOME=/tmp -e NEXT_TELEMETRY_DISABLED=1 \
  -v "$(git rev-parse --show-toplevel):/repo" -w /repo/frontend "$node_image" \
  sh -c 'npm ls --all && npm run lint && npm run typecheck && npm test && npm run build && npm run test:standalone'
```

To create or change the lock file, run `NPM_CONFIG_USERCONFIG=/dev/null npm install
--package-lock-only --ignore-scripts --engine-strict=false` on the host, then install as above.
The host-only commands (`node scripts/audit-gate.mjs`, `npm audit signatures`,
`../scripts/frontend-sbom.sh`) work with the same `node_modules`, because they read the lock file
or package metadata only; run them with `NPM_CONFIG_USERCONFIG=/dev/null` too. GitHub Actions uses
Node.js 26.15.0 directly with `engine-strict`, so CI stays the authority for the version checks.

## Layout

See FRONTEND_PLAN section 5.2. After step F.9:

- `src/proxy.ts` — Origin check, nonce CSP, public-path allowlist, security headers;
- `src/instrumentation.ts` — configuration check and housekeeping at server start;
- `src/app/` — `layout.tsx` (dynamic rendering, tokens, styles, font), `page.tsx` (redirect),
  `signed-out/page.tsx`, `not-found.tsx`, `error.tsx`, `global-error.tsx`,
  `auth/{login,callback,logout,session-ended,sign-in-unavailable}/route.ts`, `invitations/stash/route.ts`,
  `invitations/accept/` (page and Server Action), `(dashboard)/layout.tsx` (session gate, the
  verify-email redirect and the idle warning; its Server Actions in `(dashboard)/actions/`, F.9), `(dashboard)/{verify-email,onboarding,organizations,projects}/` with the
  organization and project layouts, pages and Server Actions (`actions.ts` next to each page; the
  project's `endpoints/`, `deliveries/` and `events/` pages and the overview's `overview-panels.tsx`
  of F.6; `account/` with its own layout, which picks the shell, from F.7), `healthz/route.ts`;
- `src/components/` — one folder per component of design section D, with its CSS Module;
- `src/styles/` — `tokens.generated.css` (generated from the brand registry), `tokens.css`,
  `fonts.css`, `globals.css` and `fonts/` (the registry's typefaces, OFL licences, checksums);
- `src/server/` — `config.ts`, `log.ts`, `bff.ts` (the process's stores and clients),
  `errors.ts` (error kinds that survive separate module instances),
  `session/` (store, cookies, verification and refresh, and `idle.ts`, the idle warning's read and
  extension, from F.9), `oidc/` (client, login transactions,
  route handlers), `security/` (Origin check, `returnTo`, CSP and headers, public paths, the
  sign-in rate limit, forwarded request headers), `backend/` (client, problems, zod schemas,
  generated types), `dal/` (`render.ts` decisions, `session.ts` and `pages.ts` Next.js adapters,
  `current-user.ts` DTO, `organizations.ts`, `members.ts`, `invitations.ts`, `projects.ts`,
  `apiKeys.ts`, `project-pages.ts`, and from F.6 `endpoints.ts`, `subscriptions.ts`,
  `deliveries.ts`, `events.ts`, `endpoint-actions.ts`, `resource-pages.ts`, and from F.7 `account.ts`,
  `account-actions.ts`, `organization-actions.ts`, `audit.ts`), `backend/project-resource-schemas.ts`
  (the A.6 DTOs), `invitations/stash.ts`, `permissions.ts`, `forms.ts`,
  `project-forms.ts` (zod validation of the project and key forms), `operations-forms.ts` (the
  endpoint, subscription and replay forms, the replay outcomes), `offboarding-forms.ts` (the typed
  confirmations of F.7), `shell.ts`;
- `src/components/ExactTimes/` — the "Show exact times" button above every list (F.9: list
  timestamps are not Tab stops, decision Q-D8 as refined in F.9);
- `src/lib/` — `format.ts`, `plain-text.ts`, `html-page.ts` (the route handlers' error pages),
  `time.ts`, `roles.ts`, `labels.ts`, `invitation-token.ts`, `form-state.ts`, `environments.ts`,
  `api-key-form-state.ts`, and from F.6 `paging.ts` (H.1), `delivery-filters.ts`, `json-source.ts`
  (H.3), `event-types.ts`, `operations-form-state.ts`, and from F.7 `typed-confirmation.ts`,
  `offboarding-form-state.ts`, `audit-filters.ts`, and from F.9 `idle-session.ts` (the idle
  warning's timing);
- `test/` — `node:test` unit tests, with `test/support/fake-oidc.ts` (a fake realm with RS256
  tokens, JWKS, PKCE and rotating refresh tokens), `test/support/fake-console.ts` (a fake console
  API) and `test/support/second-bundle.ts` (a second instance of `src/server`);
  `test/support/idle-wire.ts` (the idle warning's answer as it travels, F.9);
  `test/standalone/` (checks of the built server); `scripts/audit-gate.mjs`; `audit-exceptions.json`;
- `Dockerfile`, `.dockerignore`, `public/favicon.ico` — the image (F.3);
- `e2e/` — `auth.spec.ts`, `security-headers.spec.ts`, `organizations.spec.ts`,
  `invitations.spec.ts`, `api-keys.spec.ts`, `endpoints.spec.ts`, `deliveries.spec.ts`,
  `operations-accessibility.spec.ts`, `operations.ts` (the machine API, the receiver and the dead
  letters of the F.6 journeys), `account.spec.ts`, `deactivation.spec.ts`, `audit.spec.ts`,
  `offboarding.ts` (the captured Server Action of the F.7 crafted calls, the cleared-cookie checks),
  `a11y.spec.ts`, `keyboard.spec.ts`, `headers-all-routes.spec.ts`, `idle.spec.ts` and their
  helpers `routes.ts` (every route with seeded data),
  `keyboard.ts` (Tab journeys with the focus-ring check), `idle-actions.ts` (the idle answers'
  rewriting and the test's server clock), `snapshot.ts` (the static copy of a page that the
  Firefox scans and the dialog-contrast scan load) and `headers.ts` (the security headers of a
  response) from F.9,
  `network-log.ts`, `secret-forms.ts`, `leak-safe.ts` (assertions that never quote a secret),
  `mailbox.ts` (the accept link of an invitation email in the fake email provider's mailbox),
  `support.ts` (hosts, users, sign-in, invitation, project, API key and axe steps, the table-width
  check, the created secrets for the log scan, the CSP violation recorder), `global-setup.ts` (Keycloak test users per browser project);
  `playwright.config.ts` (Chromium and Firefox, `*.localhost` mapped to Caddy).
