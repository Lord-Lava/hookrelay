# HookRelay — Public Developer Documentation Plan (Phase DD: docs.hook-relay.dev)

**Plan date:** 2026-12-11 · **Baseline:** `main` @ `1f8cb00b` (no documentation site exists; `docs/` holds the engineering documentation) · **Status:** DRAFT; the maintainer's architecture, content, control and schedule decisions of 2026-12-11 are recorded as D-DD01 to D-DD17, the Cloudflare Pages deployment prerequisites the maintainer configured on 2026-12-11 as D-DD23, and the choice of Pages as D-DD19; D-DD18 is reserved for the maintainer's later choice of the API-reference renderer; every other decision is PROPOSED; Q-DD02 is narrowed by D-DD19 and D-DD23, and the other questions of Section 14 are open · **Nature:** engineering execution plan; it changes no code, no workflow and no package. Implementation starts after release v0.3.0 (D-DD17). Each step is implemented later as one pull request by a coding agent that reads this document, `AGENTS.md` (sections 2, 4, 15 and 16), `docs/FRONTEND_PLAN.md` (whose supply-chain controls this plan reuses) and the files the step names.

**Companion documents.** [`openapi.yaml`](openapi.yaml) and [`receiving-webhooks.md`](receiving-webhooks.md) are the authoritative sources of every public page (D-DD06). [`FRONTEND_PLAN.md`](FRONTEND_PLAN.md) owns the dashboard, whose pages the dashboard tour describes; [`design/dashboard.md`](design/dashboard.md) owns its screens; [`BILLING_PLAN.md`](BILLING_PLAN.md) owns plans, usage and billing, which the documentation describes only after that plan's gate (step DD.7); [`release-process.md`](release-process.md) owns release tags, to which the documentation is aligned (D-DD08); [`../SECURITY.md`](../SECURITY.md) owns the vulnerability-reporting process that the security page points to.

**Conventions.** As `docs/FRONTEND_PLAN.md`: step IDs `DD.n`; PROPOSED marks a value the maintainer has not approved; **VERIFY AT IMPLEMENTATION** marks an external fact this plan could not confirm from an official source on 2026-12-11 (Section 16 lists them); every check is written red first (a fixture that fails before the check exists); one pull request per step; test names follow `givenX_whenY_thenZ` in every language. Commands run from `docs-site/` with the pinned Node.js version unless they name another directory.

---

## Contents

1. Purpose, audience, scope and non-goals
2. Relationship to the release, Phase 9 and the other plans
3. Decision log
4. Glossary
5. Information architecture
6. Single source of truth and drift control
7. Tooling and dependency admission
8. Build, CI, release alignment and hosting
9. Security headers and Content Security Policy
10. Accessibility, performance, internationalisation and SEO
11. Steps DD.1 to DD.7
12. Launch criteria (prerequisite for external customer onboarding)
13. ADR written by this plan
14. Risks and open questions
15. Step summary table
16. External facts: verified and to verify

---

## 1. Purpose, audience, scope and non-goals

### 1.1 Purpose
Publish documentation that lets a developer integrate HookRelay's machine API and receive its webhooks correctly without reading the repository: a quickstart that reaches a verified first delivery in five minutes, the concepts that decide correct receivers (at-least-once delivery, duplicates, retries, replay, limits), tested code samples, a complete API and error reference, and a changelog — every statement derived from the release it describes, never contradicting the contract, and checked in CI.

### 1.2 Audience
1. **Integrating developers** who send events with a project API key (`X-Api-Key`, `POST /v1/events`) and manage endpoints, subscriptions, deliveries and replays through the machine API.
2. **Receiver developers** who implement the endpoint that HookRelay calls: signature verification, replay protection, deduplication by `webhook-id`, fast acknowledgement.
3. **Dashboard users** (owners, admins, developers, viewers of an organization) who create projects, API keys and endpoints and inspect deliveries in `app.hook-relay.dev`; they get task guides, not the console API (Q-DD01).

### 1.3 Scope (Phase DD)
1. `docs-site/`: an Astro Starlight site in this repository with its own pinned toolchain, lock file, CI job, audit gate, SBOM and licence summary (D-DD01, D-DD02).
2. The content of Section 5: Home, Quickstart, Concepts, Guides, API reference, Errors reference, Changelog with the versioning and deprecation policy, Support and security; later the plans and billing pages (DD.7).
3. The drift controls of Section 6: a public-content allowlist, a public OpenAPI projection, a reliability-claims register, executed code samples, link and completeness checks, a forbidden-claims check and a publication scanner.
4. Release-aligned builds (one documentation version per HookRelay release from v0.3.0; D-DD08) and static hosting on Cloudflare at `docs.hook-relay.dev`, deployed and rolled back independently of the product (D-DD03, D-DD04).
5. Accessibility, performance, security-header and CSP gates in CI (D-DD13 to D-DD15) and a launch checklist (Section 12).

### 1.4 Non-goals
- A runtime service: the site is static files only; no server code, no edge functions, no forms, no accounts, no API keys shown or stored, no "try it" requests against the production API (D-DD05).
- Third-party search, analytics, tracking, chat, AI assistants or embedded widgets (D-DD14); search runs in the browser over a static index (Pagefind, Section 7.4).
- Documenting the console API `/v1/console/**` as a public API (PROPOSED, Q-DD01): it serves the dashboard's backend-for-frontend only and Caddy answers 404 for it on the public API host.
- Translations (English only at launch), a marketing site, a blog, a status-page service (Q-DD08), legal pages (Terms, Privacy, Refund; Q-DD10).
- Client SDKs. Samples are self-contained snippets on the platform's standard library, not packages HookRelay publishes.
- Changing product behaviour. Where the documentation finds the contract unclear, the fix is a reviewed change to `docs/openapi.yaml` or `docs/receiving-webhooks.md`, never a page that says something else.

### 1.5 What must never be published
The repository is public (GitHub reports `Lord-Lava/hookrelay` as public on 2026-12-11), so the rule is not secrecy of the engineering files; it is that the documentation site never republishes, links to or promises anything outside the public allowlist (D-DD12):
- internal runbooks, operations logs, verification records, audits, remediation, product and billing plans, ADR rationale, dependency reviews (`docs/runbooks/`, `docs/operations/`, `docs/verification/`, `docs/*_PLAN*.md`, `docs/architecture.md`, `docs/PRODUCTION_READINESS_AUDIT.md`, `docs/code-and-stack-audit-*.md`, `docs/dependency-review.md`);
- secrets of any kind, including real-looking API keys and signing secrets: samples use the placeholders of Section 6.5 and the published test vectors K1 and K2 only;
- internal host names and addresses (the beta host's names and IP, Azure resource names, container networks, `localhost` ports of the operator stack), management ports, operator switches and configuration keys that customers cannot set;
- customer data, real payloads, real organization, project, endpoint or event identifiers, screenshots of any non-synthetic environment;
- workstation paths, temporary paths, personal email addresses (only the published contact addresses of Q-DD09 are allowed).

---

## 2. Relationship to the release, Phase 9 and the other plans

| Item | Rule |
|---|---|
| Release v0.3.0 | DD.1 starts after v0.3.0 is tagged (D-DD17). v0.3.0 is the first release the documentation describes; it predates `docs-site/`, so its documentation is built from a reviewed `main` commit of `docs-site/` against the contract files of the `v0.3.0` tag (Section 8.3). |
| Phase 9 (R9.1 to R9.3) | Not disturbed: this plan's pull request changes no code, test, workflow or Phase 9 file, and no DD step changes backend behaviour. Two steps touch backend-tested files: DD.1 edits the examples of `docs/receiving-webhooks.md` section 9 (an input of `ReceivingWebhooksDocumentationTest`), and DD.2 edits `docs/openapi.yaml` descriptions, examples and `operationId`s and may update `OpenApiContractTest`; both follow the R9.3 snapshot rule below. DD steps that touch shared files (`.github/workflows/verify.yml`, `.github/dependabot.yml`, `scripts/check-stack-versions.py`, `scripts/check-docs-placeholders.py`, `scripts/classify-changes.py`) merge after any open Phase 9 pull request that touches the same file, and rebase onto it. DD.1's edit of `docs/receiving-webhooks.md` and DD.2's edits of `docs/openapi.yaml` wait until R9.3 has fixed its audit snapshot, or are announced to the auditor (Q-DD12). |
| `docs/openapi.yaml` | Authoritative (D-DD06). DD.2 removes internal references from its descriptions (moving the rationale into YAML comments), adds an `operationId` and a resource tag to each machine operation, replaces the real-looking example API key and the public address in the endpoint URL examples with documented placeholders, and adds a `DeliveryStatus` schema with the legal transitions; these are contract-text changes proven by `OpenApiContractTest` and need no new API behaviour. |
| `docs/receiving-webhooks.md` | Authoritative receiver contract (D-DD06). It is an input of the Gradle test task (`ReceivingWebhooksDocumentationTest`), so a change to it already runs the full CI. DD.1 adds a test seam to its section 9 examples (an explicit `now`), so they can be executed against the known-answer vectors. |
| `docs/FRONTEND_PLAN.md` | The supply-chain controls of F.1 (exact versions, `npm ci --ignore-scripts`, lock-file policy, audit gate with expiring exceptions, licence allowlist, Trivy inventory SBOM, CodeQL) apply to `docs-site/` unchanged (D-DD02); DD.1 extracts the shared lock-file policy of `scripts/check-frontend.py` into a module both projects use (the second use case that AGENTS.md section 6 asks for). |
| `docs/BILLING_PLAN.md` | Plans and billing pages are DD.7, after the Phase B gate (B.8); USD pages after B.9. The public documentation is a prerequisite for external customer onboarding (D-DD17), recorded in that plan's Section 2 table. |
| ADR | ADR-039 (Section 13), the next free number: ADR-028 to ADR-038 are fixed by the three product plans (`docs/AUTH_PLAN.md` Section 11) and ADR-033 to ADR-036 are reserved for the billing steps. |
| Independent review | Every DD step gets an independent review whose real findings are fixed with red-first regression tests before hand-over (D-DD16); DD.5 (hosting and deploy credentials) and DD.6 (launch) need a security-focused review. |

---

## 3. Decision log

| ID | Date | Source | Decision |
|---|---|---|---|
| D-DD01 | 2026-12-11 | maintainer | Framework: **Astro Starlight**. The dependency admission of AGENTS.md section 4.1 is still recorded (Section 7.2): version, licence, Node.js 26.15.0 compatibility, maintainers, security policy, verified from official sources with dates; facts not confirmed are VERIFY AT IMPLEMENTATION. |
| D-DD02 | 2026-12-11 | maintainer | Location: a separate **`docs-site/`** directory in this repository with its own lock file, pinned Node.js and npm, its own CI job, SBOM, audit gate and licence summary, on the terms of `frontend/` (ADR-038). |
| D-DD03 | 2026-12-11 | maintainer | Domain: **`docs.hook-relay.dev`**. DNS is maintainer-owned; no step changes DNS, every DNS change is a maintainer action recorded in the step's evidence. The maintainer attaches the custom domain and creates its DNS record after the first successful deployment to the project's `*.pages.dev` URL (D-DD23, Section 8.4). |
| D-DD04 | 2026-12-11 | maintainer | Hosting: **independent static hosting on Cloudflare**, with no runtime dependency on the beta VM in either direction. Section 8.4 covers the build upload, the least-privilege token, immutable deployments, independent deployment and rollback without rebuilding, headers and CSP through the host's headers file, no Cloudflare Web Analytics or third-party scripts without approval, and the behaviour when Cloudflare is down. The product (Pages or Workers static assets) is verified from Cloudflare's documentation (Q-DD02). |
| D-DD05 | 2026-12-11 | maintainer | API reference: **evaluate Scalar and starlight-openapi** through the dependency-admission process with the criteria and decision rule of Section 7.3; each must render `docs/openapi.yaml` statically, without runtime fetches to third parties and without "try it" requests to production by default. The final pick is made by the evaluation in the first implementation step (DD.1) and recorded as D-DD18. |
| D-DD06 | 2026-12-11 | maintainer | Authoritative sources: **`docs/openapi.yaml` and `docs/receiving-webhooks.md`**. Public pages derive from them, never contradict them, and CI checks the drift (Section 6). |
| D-DD07 | 2026-12-11 | maintainer | Design and developer-experience references: **Stripe, Razorpay, Svix and Resend** documentation; the patterns borrowed are listed in Section 5.11, and no text is copied. |
| D-DD08 | 2026-12-11 | maintainer | **Release-aligned documentation** from v0.3.0: each release tag builds its documentation; "latest" is the newest release; unreleased behaviour never appears as current. The site has a changelog and a deprecation policy (Section 5.8). |
| D-DD09 | 2026-12-11 | maintainer | **Tested multilingual samples**: at least curl, Node.js/TypeScript, Python, Go and Java; PHP, Ruby and C# are candidates (Q-DD05). Every signature-verification sample runs in CI against the known-answer vectors of `docs/receiving-webhooks.md` section 8; request samples are checked against the OpenAPI contract; each language's toolchain is pinned. |
| D-DD10 | 2026-12-11 | maintainer | **Five-minute quickstart** with a measurable target, tested by a scripted end-to-end run in CI against an ephemeral stack and by a timed manual check before launch (Section 5.3). |
| D-DD11 | 2026-12-11 | maintainer | **Explicit reliability guarantees**: at-least-once delivery (never "exactly once"), duplicates, ordering (its absence), the retry schedule, `Retry-After` handling (never early), timeouts, limits, replay, and the meaning of `202`. Each claim cites the code, test or document that backs it (claims register, Section 6.4), and CI fails on forbidden claims such as "exactly once" or "guaranteed delivery". |
| D-DD12 | 2026-12-11 | maintainer | **Public-content allowlisting**: only explicitly listed sources and pages are published; the build fails on anything else, on internal paths, host names, temporary paths, email addresses or secrets (scanner), and on links into internal documentation (Section 6.2, 6.8). |
| D-DD13 | 2026-12-11 | maintainer | **Accessibility**: WCAG 2.2 AA target; axe in CI on every page in two browsers; keyboard and contrast checks; a manual review before launch. Not a conformance claim. |
| D-DD14 | 2026-12-11 | maintainer | **Security**: CSP and security headers; no inline scripts beyond what Starlight requires (measured, Section 9); pinned versions, lock file, audit gate, SBOM, licence review and grouped Dependabot updates; secret scanning; no credentials in samples (placeholders only). |
| D-DD15 | 2026-12-11 | maintainer | **CI gates**, all required before any deployment: lint, type check, build, link check, allowlist, sample tests, OpenAPI drift, forbidden claims, axe, Lighthouse and performance budget, SBOM, audit (Section 8.2). |
| D-DD16 | 2026-12-11 | maintainer | **Same engineering standards** as the backend and the dashboard: an independent review per step, red-before-fix tests for every check, a documented completion report (AGENTS.md section 16), and nothing claimed as verified that was not run. |
| D-DD17 | 2026-12-11 | maintainer | **Schedule**: implementation starts after v0.3.0. Public documentation is a **prerequisite for external customer onboarding** (Section 12); recorded with minimal edits in `README.md` and `docs/BILLING_PLAN.md`. Phase 9 is not disturbed. |
| D-DD19 | 2026-12-11 | maintainer (product: the Pages project `hookrelay-docs` configured, D-DD23); plan, PROPOSED (DNS method) | Cloudflare **Pages with Direct Upload**, instead of Workers static assets. PROPOSED for the DNS record: a `CNAME` for `docs.hook-relay.dev` at the current DNS provider, because Workers Custom Domains need the whole `hook-relay.dev` zone on Cloudflare (moving the nameservers that also serve `api.`, `auth.` and `app.`), while Pages accepts a subdomain by `CNAME` without moving the zone (both verified 2026-12-11, Section 16). Q-DD02. |
| D-DD20 | 2026-12-11 | plan, PROPOSED | Deploy with `wrangler` installed from its own reviewed lock file (`docs-site/deploy/package-lock.json`, `npm ci --ignore-scripts`), run by a SHA-pinned workflow; not `cloudflare/wrangler-action`, which installs a Wrangler version from npm at run time outside any lock file (its README, verified 2026-12-11). Q-DD03. |
| D-DD21 | 2026-12-11 | plan, PROPOSED | The public API reference covers the machine API and the `webhooks.eventDelivered` request only, from a generated public projection of `docs/openapi.yaml` (Section 6.3). Q-DD01. |
| D-DD22 | 2026-12-11 | plan, PROPOSED | Search is Starlight's built-in Pagefind (static index, client-side); Algolia DocSearch and other hosted search are not used. |
| D-DD23 | 2026-12-11 | maintainer (done) | Cloudflare Pages deployment prerequisites configured by the maintainer: GitHub environment **`docs-prod`** with the allowed deployment branch **`main`**; environment secrets **`CLOUDFLARE_API_TOKEN`** and **`CLOUDFLARE_ACCOUNT_ID`**; environment variable **`CLOUDFLARE_PAGES_PROJECT=hookrelay-docs`**; target custom domain **`docs.hook-relay.dev`**. The custom domain and its DNS record are completed by the maintainer after the first successful deployment: the first deployment targets the project's `*.pages.dev` URL, and the security-header and CSP checks must pass there before the domain is attached (Section 8.4, DD.5). Deployment credentials are reachable only from the deploy job (Section 8.6). The plan records no token value and no scope detail beyond Section 8.4. |

D-DD18 is reserved for the API-reference renderer that DD.1's evaluation selects.

---

## 4. Glossary

| Term | Meaning |
|---|---|
| Allowlist | `docs-site/public-sources.json`: every content file, every repository file the build reads and every route the build may emit (Section 6.2). |
| Claims register | `docs-site/claims.json`: every reliability or limit statement the site makes, its exact wording or value, and the code, test or contract location that backs it (Section 6.4). |
| Contract sources | `docs/openapi.yaml` and `docs/receiving-webhooks.md` at the release tag being documented. |
| Docs build | One static build of `docs-site/` for one release tag: input = (the `docs-site/` tree at commit C, release tag R), output = `dist/` plus `release.json` (Section 8.3). |
| Deployment | One immutable upload of a docs build to Cloudflare; promoting or rolling back changes which deployment serves `docs.hook-relay.dev`. |
| Machine API | The project-scoped `/v1/**` routes authenticated with `X-Api-Key` (19 operations in `docs/openapi.yaml` version 0.2.0 on 2026-12-11, against 40 console operations). |
| Public projection | `docs-site/build/public-openapi.json`: the contract with console routes, console security scheme, internal extensions and unreferenced components removed and the public server set (Section 6.3). |
| Sample | A complete, runnable source file under `docs-site/samples/<language>/` that a page includes verbatim and CI executes. |

---

## 5. Information architecture

### 5.1 Site map

| Section | Pages (initial) | Source of truth | Step |
|---|---|---|---|
| Home | product summary, three entry cards (Send events, Receive webhooks, Use the dashboard), latest-release banner, links to quickstart, reference and changelog | written; release metadata from `release.json` | DD.1 |
| Quickstart | create a project → create an API key → register an endpoint and subscribe it → send an event → see the delivery → verify the signature | written; every value from the contract sources; commands are samples | DD.1 (draft), DD.3 (tested end to end) |
| Concepts | projects and API keys; environments; endpoints and subscriptions; event types; idempotency; delivery lifecycle and states; retries, backoff and `Retry-After`; at-least-once delivery and duplicates; ordering; replay; dead letters; rate limits and quotas; payload and header limits; timeouts; endpoint URL rules (SSRF) | contract sources; claims register | DD.1 (the receiver concepts: signatures, replay protection, retries and duplicates), DD.3 (the rest) |
| Guides | verify signatures (curl/OpenSSL, Node.js/TypeScript, Python, Go, Java); rotate a signing secret; build an idempotent receiver; test locally; dashboard tour; troubleshoot deliveries | `receiving-webhooks.md`; `openapi.yaml`; `design/dashboard.md` for screen names | DD.1 (signatures), DD.3 (others) |
| API reference | one page per machine operation, grouped by resource (events, endpoints, subscriptions, deliveries, replay; the resource tags that DD.2 adds, because the machine operations have none today), plus the webhook request; authentication, errors, pagination, idempotency and request IDs as reference introductions | public projection | DD.2 |
| Errors reference | machine-API problem responses by status (fixed `title` and `detail` sentences), delivery error codes (`DeliveryErrorCode` table) with field, retry behaviour and remedy | public projection; `DeliveryErrorCodeContractTest` keeps the table honest | DD.4 |
| Changelog | one entry per release from v0.3.0: added, changed, deprecated, removed, fixed, security; contract version | the reviewed changelog file of the tag; `info.version` of the contract | DD.4 |
| Versioning and deprecation | API versioning (`/v1`), contract version, pre-1.0 rules, deprecation notice period, documentation versions kept | this plan, Section 5.8; maintainer decision Q-DD06 | DD.4 |
| Support and security | how to get help, the vulnerability-reporting route of `SECURITY.md`, supported versions | `SECURITY.md` | DD.4 |
| Plans and billing | plans, included usage, overage, caps and `429` reasons, trial | `docs/BILLING_PLAN.md` after its gate, and the billing schemas of the contract | DD.7 (after B.8) |

Navigation: a left sidebar per section, a right-hand table of contents, a header search box and version selector, "Edit" links disabled (they would point into the repository's internals), previous/next links. Every page shows the release it documents.

### 5.2 Home
Product-led (Razorpay pattern, Section 5.11): states in two sentences what HookRelay does and what it promises (at-least-once delivery with signed requests; never "exactly once"), then three task cards. No marketing claims, no metrics, no customer logos.

### 5.3 Quickstart (five minutes)
**Path.** Signed in to the dashboard: (1) create a project; (2) create an API key and copy it once; (3) register an HTTPS endpoint and subscribe it to `order.created` (the dashboard shows the `whsec_` secret once); (4) send `POST /v1/events` with `curl`; (5) open the delivery in the dashboard and see `DELIVERED` with its attempt; (6) run the verification sample against the received request. A receiver sample (Node.js and Python, standard library) that logs and verifies the request is provided, because HookRelay delivers only to public HTTPS endpoints on port 443 (`docs/receiving-webhooks.md` section 1).

**Target (PROPOSED).** Median at most 5 minutes from the first signed-in dashboard page to a verified signature, measured for three people who did not write the page, each on a fresh account with a receiver reachable over public HTTPS before the clock starts; no attempt above 8 minutes; at most six steps and four copy-and-paste commands. The scripted run (below) must finish its steps 1 to 6 within 60 seconds of machine time.

**Scripted test (DD.3).** A CI job builds the ephemeral stack of the dashboard end-to-end harness (`scripts/verify-dashboard-e2e.py`: Keycloak, backend, PostgreSQL, RabbitMQ, the dashboard) together with the TLS receiver of `scripts/verify-compose.py --e2e` (the smoke receiver `scripts/smoke-receiver.py`), and a Playwright script performs steps 1 to 3 in the dashboard; steps 4 to 6 run the page's own commands, extracted from the built page (not retyped), with the placeholders replaced by the run's values. The test fails when a command on the page differs from the one executed, a step fails, or the time budget is exceeded. Both harnesses keep the production SSRF and TLS rules unchanged: the receiver sits on a globally routable /24 of 11.111.0.0/16 shadowed only inside the disposable Docker network, with an ephemeral CA for its certificate (`scripts/verify-compose.py` and `scripts/verify-dashboard-e2e.py`, which already starts `scripts/smoke-receiver.py`); the page itself never mentions the harness.

**Manual check (DD.6).** The timed sessions above, recorded with date, release, browser and durations in the launch record; a failure of the target blocks launch.

**Dependencies.** Sign-up ends at email verification while Keycloak's SMTP is deferred (`docs/AUTH_PLAN.md` Q-A03; the realm sets `registrationAllowed` and `verifyEmail`), so a self-service quickstart for external developers needs SMTP first (Section 12, criterion 9).

### 5.4 Concepts
Each concept page states the rule, the numbers (from the claims register), the failure behaviour and what the receiver or sender must do. Content outline, all values as of the contract on 2026-12-11 and re-read from the tag at build time:
- **Projects and API keys.** The project comes from the key, never from the request; a raw key (`hr_live_…`) is shown once and only its hash is stored; rotation and revocation in the dashboard.
- **Environments.** A project has one environment (`development`, `staging`, `production`; schema `Environment`); use one project per environment. There is no separate test mode or sandbox, and every key has the `hr_live_` prefix: the page must say so plainly.
- **Endpoints and subscriptions.** HTTPS only, port 443, public addresses only, no credentials or fragment in the URL; subscriptions per event type; enable and disable; secret rotation.
- **Event types and payloads.** The envelope (`eventId`, `eventType`, `createdAt`, `data`), exact numbers, size limits (264 KiB request body, 256 KiB of serialized event data, delivered body limit).
- **Idempotency.** `Idempotency-Key` scoped to the project and honoured for at least 30 days; same content replays the original with `Idempotent-Replayed: true`; different content returns 409; replay keys are scoped to the delivery.
- **What `202 Accepted` means.** The event and its publish intent are committed durably; it does not mean that any endpoint has been called.
- **Delivery lifecycle and states.** `PENDING`, `IN_PROGRESS`, `RETRY_SCHEDULED`, `DELIVERED`, `DEAD_LETTERED`, `CANCELLED` (today inline enums of the `status` query parameter and of `Delivery.status`; the transitions exist only in the backend's `DeliveryStatus.canTransitionTo`), cycles and attempts, which codes are terminal; a state diagram generated from the `DeliveryStatus` schema that DD.2 adds to the contract with the transitions in its description, kept equal to `canTransitionTo` by a backend test that DD.2 adds, not drawn by hand.
- **Retries, backoff and `Retry-After`.** Policy v2: 8 attempts within a 24-hour cycle at the published intervals with jitter; retryable and permanent outcomes from the error-code table; `Retry-After` up to 1 hour honoured; the claim "never earlier than `Retry-After` asks" is published only when a test on `main` proves it (Section 6.4).
- **At-least-once delivery and duplicates.** The same `webhook-id` on every copy; deduplicate by it; never "exactly once".
- **Ordering.** Not guaranteed; order by `createdAt` and your own state.
- **Replay and dead letters.** A dead-lettered delivery can be replayed into a new cycle; replay quota; idempotent repeat returns 200; the RabbitMQ dead-letter queue is not a customer concept and is not mentioned.
- **Rate limits and quotas.** Project request quota (default 1000 per 60 s) and replay quota (default 10 per 60 s), `429` with `Retry-After`; "defaults that the deployment may change" is stated as such.
- **Timeouts.** 3 s TCP connect, 3 s TLS handshake, 5 s response; acknowledge first, process later; 8 KiB of the response kept as a preview.
- **Endpoint URL rules (SSRF).** Which addresses and ports are refused, that DNS is re-checked at delivery time, that redirects are never followed and a `3xx` is a permanent failure. The page describes the rules, not the implementation.

### 5.5 Guides
- **Verify signatures** in curl/OpenSSL, Node.js/TypeScript, Python, Go and Java (Svix pattern, Section 5.11): raw body, standard-alphabet secret decoding, the legacy URL-safe secret note, constant-time comparison, timestamp tolerance of 300 s, a space-separated signature list; each sample is the executed file of Section 6.5. A note that Standard Webhooks libraries can verify HookRelay's standard-format secrets (`docs/receiving-webhooks.md` section 10) without recommending a specific third-party package (Q-DD11).
- **Rotate a signing secret** with overlap on the receiver.
- **Build an idempotent receiver**: deduplication store keyed by `webhook-id`, acknowledge-then-process, out-of-order handling.
- **Test locally**: run the receiver sample, expose it through a public HTTPS tunnel of the developer's choice (no product is named or endorsed unless Q-DD07 decides otherwise), use the known-answer vectors offline.
- **Dashboard tour**: the screens of `docs/design/dashboard.md` that a user meets (organization overview, projects, API keys, endpoints, deliveries, delivery detail, replay, audit log), with screenshots generated by Playwright from the seeded end-to-end stack only (synthetic data, fixed clock), never from the beta host.
- **Troubleshoot deliveries**: from error code to cause and remedy, generated from the error-code table plus written remedies keyed by code.

### 5.6 API reference
Generated from the public projection (Section 6.3) by the renderer chosen in DD.1 (Section 7.3). Introductions as Stripe's reference has them (Section 5.11): authentication with `X-Api-Key`, errors (RFC 9457 problem documents, `X-Request-Id`), pagination (offset pages for endpoints and subscriptions, keyset pages with opaque cursors for deliveries, attempts and cycles), idempotent requests, request IDs, limits, versioning. Each operation page shows request and response examples from the contract and curl plus the four language samples of Section 6.5.

### 5.7 Errors reference
Machine-API problems use `type: about:blank` with fixed `title` and `detail` sentences (the typed `urn:hookrelay:problem:*` types are console-only today); the page lists every status of every public operation with its documented detail sentences and what the client should do. The delivery error codes are the rows of `components.schemas.DeliveryErrorCode` (code, fields, retried, meaning) with a written remedy per code; the page states that the list is not an enum and that unknown codes must be accepted and displayed.

### 5.8 Changelog, versioning and deprecation (PROPOSED, Q-DD06)
- **Changelog**: one entry per release tag from v0.3.0, with the contract version (`info.version`), in the sections added, changed, deprecated, removed, fixed, security; written and reviewed as a file per tag in the pull request that prepares the release (the GitHub release's generated notes are not a source); an entry never describes a later release.
- **API versioning**: the path version `/v1` changes only for breaking changes after general availability; before it, the contract's minor version rises with every path or schema change (`README.md`, "API overview").
- **Deprecation policy**: a deprecated operation, field, header or error code is marked in the contract (`deprecated: true` or the description), announced in the changelog, and kept for at least 90 days after the announcement before general availability and at least 6 months after it (PROPOSED values); removal is a changelog entry of the release that removes it.
- **Documentation versions**: "latest" (the newest release) at the site root; the newest patch of each of the last three minor lines under `/v0.N/` with a "not the latest release" banner and a canonical link to latest (PROPOSED).

### 5.9 Support and security
How to get help (Q-DD09), the private vulnerability-reporting route and response targets of `SECURITY.md` (linked to the public `SECURITY.md` file, the only repository file the site links to besides the licence), the supported-versions rule, and what not to send (no real customer data, no live credentials).

### 5.10 Plans and billing (later)
After `docs/BILLING_PLAN.md` B.8 (INR) and B.9 (USD): plans and included usage, overage and spend caps, the `429` reasons `USAGE_CAP`, `SPEND_CAP` and `OUTSTANDING_BALANCE` with their remedies, the trial, invoices and statements as the dashboard shows them; prices only from the plan catalogue of the release. Razorpay's international activation needs Terms, Privacy, Refund and Shipping pages on the website (`docs/BILLING_PLAN.md` Section 5); whether the docs site hosts them is Q-DD10.

### 5.11 Design and developer-experience references (D-DD07)
Patterns borrowed (observed on 2026-12-11 on each site's documentation home; no text copied):
- **Stripe** (https://docs.stripe.com/, https://docs.stripe.com/api): a task-oriented home with quickstarts by goal; a two-pane API reference whose introductions (authentication, errors, idempotent requests, pagination, request IDs, versioning) precede the resources; a code sample with its response next to the prose. Not borrowed: account-aware test keys in the page (the site has no accounts).
- **Razorpay** (https://razorpay.com/docs/home/): a product-led home that routes by product and task to guides and the API reference; an `llms.txt` index of the documentation (Q-DD13). Not borrowed: the hosted platform's assistant and interactive playground.
- **Svix** (https://docs.svix.com/): a separate "consuming webhooks" track for receivers; verification shown in many languages and frameworks; dedicated pages for retries, idempotency and replaying messages; Standard Webhooks compatibility stated up front.
- **Resend** (https://resend.com/docs/introduction): a one-screen introduction with a short prerequisites list and one quickstart per language; short pages with one task each.

---

## 6. Single source of truth and drift control

### 6.1 Source map

| Public content | Source | Drift control |
|---|---|---|
| Operation pages, schemas, examples, webhook request | `docs/openapi.yaml` (tag R) through the public projection | generated at build time; completeness check (6.7) |
| Problem statuses and detail sentences | responses of the public operations | generated; completeness check |
| Delivery error codes | `components.schemas.DeliveryErrorCode` | generated table; written remedies keyed by code fail the build when a key is unknown or a code lacks a remedy; `DeliveryErrorCodeContractTest` already keeps the table equal to the backend's codes |
| Headers, signing algorithm, secret format, timeouts, retries, replay protection | `docs/receiving-webhooks.md` (tag R) | claims register (6.4) and executed samples (6.5) |
| Known-answer vectors | `docs/receiving-webhooks.md` section 8 | the sample runner reads the vectors from that file; `ReceivingWebhooksDocumentationTest` and `HmacSha256WebhookSignerTest` already pin them to the signer |
| Limits and quotas | `info.description` and operation descriptions of the contract | claims register with a contract pointer |
| Delivery states | the `status` enums of the contract today; the `DeliveryStatus` schema from DD.2 | generated list and diagram; DD.2's backend test keeps the schema's transitions equal to `DeliveryStatus.canTransitionTo` |
| Dashboard screen names | `docs/design/dashboard.md` and the dashboard's copy | screenshots generated from the e2e stack; names checked against the page headings the Playwright run reads |
| Changelog | `docs-site/src/content/docs/changelog/vX.Y.Z.md`, written and reviewed in the pull request that prepares the release (the GitHub release's notes are generated by `--generate-notes` and are not a reviewed source) | entry required for every documented tag; `release.json` names the tag |

### 6.2 Public-content allowlist (D-DD12)
`docs-site/public-sources.json` lists: every page under `docs-site/src/content/docs/` with its route; the repository files whose content may be published (exactly `docs/openapi.yaml`, `docs/receiving-webhooks.md`, `SECURITY.md`, the samples and the per-release changelog files); separately, the check-only inputs that the checks read but whose content is never published (the backend test tree of R for the claims register, `docs/design/dashboard.md` for screen names); and the external link hosts allowed. The check (`docs-site/scripts/check-allowlist.ts`, red-first fixtures in `docs-site/test/`) fails when: a content file is not listed; a listed file is missing; the built route set differs from the listed set (an extra or a missing page); the build reads a repository file outside the published list (the integration resolves every import through one loader that refuses unlisted paths; the check-only inputs are read by the checks, never by the build); a page links to a repository path other than `SECURITY.md` and `LICENSE` (in particular any link into `docs/` on GitHub); or an external link goes to a host outside the list.

### 6.3 Public OpenAPI projection
`docs-site/scripts/public-openapi.ts` (Node, with the `yaml` package that Starlight already brings, admitted as a direct dependency) reads the tag's `docs/openapi.yaml` and writes `build/public-openapi.json`: it drops every path under `/v1/console/`, the `console` tag, the `consoleBearer` scheme, every `x-` extension, every component no longer referenced, and replaces `servers` (today `http://localhost:8080`) with `https://api.hook-relay.dev`. Then it fails when the projection still contains an internal reference: today the file mentions `docs/AUTH_PLAN.md` 6 times, ADR numbers 9 times, `docs/` paths 11 times (overlapping: they include the `docs/AUTH_PLAN.md` mentions) and decision IDs such as `D-A16` (whole-file counts of 2026-12-11). DD.2 moves those references into YAML comments, which the projection never sees, so the description text is customer-facing; it also adds an `operationId` to each machine operation (none has one today; only the 18 console mirrors do) so page slugs and anchors are stable. Both are text changes checked by `OpenApiContractTest` (VERIFY AT IMPLEMENTATION that it compares no description text that would need an update).

### 6.4 Reliability claims register and forbidden claims (D-DD11)
`docs-site/claims.json`: one entry per guarantee or limit, with an `id`, the exact sentence or value, its `evidence` (a contract pointer such as `receiving-webhooks.md#7` or `openapi.yaml#/info/description`, and where one exists a backend test class, for example `EventIngestionIntegrationTest`, `RetrySchedulerTest`, `RetryPolicyBindingTest`, `DeliveryReplayHttpIntegrationTest`, `HmacSha256WebhookSignerTest`, `HttpSecurityIntegrationTest`, `DefaultSsrfUrlValidatorTest`), and the pages that use it. Pages state guarantees only through a `<Claim id="…" />` component that renders the register's text, so a guarantee cannot be reworded on one page. The check fails when: a cited test class does not exist under `backend/src/test/` of the tag; a contract pointer does not resolve; a numeric value differs from the number in the cited contract text (timeouts, attempt count, cycle length, quotas, size limits, tolerance, retention); or a claim has no evidence. A claim whose evidence is pending is not published: "`Retry-After` is never undercut" waits for a test on `main` that proves it (the Phase 9 failure-injection run, R9.1, examines retry timing; nothing it finds may be documented as fixed before its fix is on `main`).

The forbidden-claims check scans the source Markdown and the built text for: "exactly once", "exactly-once", "guaranteed delivery", "guarantees delivery", "never lose", "never lost", "no data loss", "100% delivery", "100% uptime", "in order" and "ordered delivery" applied to deliveries, "real-time", "instant delivery", "SLA" and "uptime guarantee" (no SLA exists), and the vague claims AGENTS.md section 16 forbids ("production-ready", "fully secure", "secure" as an unqualified property of HookRelay, "zero vulnerabilities", "vulnerability-free"), case-insensitive. A match fails the build unless the whole sentence is a negative statement listed verbatim in the register (for example "HookRelay does not deliver exactly once: a delivery can arrive more than once."); fixtures prove both directions.

### 6.5 Code samples (D-DD09)
- **Layout.** `docs-site/samples/<language>/` holds complete files: `verify` (one function `verify(secret, id, timestamp, rawBody, signatureHeader, nowSeconds)` per language; the published form takes the clock as a parameter with a documented default of the system clock), `receiver` (Node.js and Python), and request samples (send an event, create an endpoint, list deliveries, replay). Pages include the files verbatim (an import of the raw file), so the page shows exactly the tested code.
- **Verification tests.** For every language: vectors A and B with K1 accept; the K2 standard and legacy secrets give the K2 signature; a tampered body, a wrong secret, a timestamp 301 s off, a header without `v1,` and a list with one valid item among invalid ones behave as `docs/receiving-webhooks.md` sections 5 and 6 require. The runner reads the vectors from section 8 of the tag's `receiving-webhooks.md`, not from a copy. The examples of `receiving-webhooks.md` section 9 are extracted from the file and run by the same harness (after DD.1 gives them the `now` parameter), so the contract's own examples are executed too.
- **Request tests.** Static: each curl and language request sample is parsed into method, path, headers and body, and must match an operation of the public projection with its declared headers (`X-Api-Key`, `Idempotency-Key`, `Content-Type`), path parameters and an example-valid body. Live (DD.3): the same samples run against the ephemeral stack and must get the status the page states.
- **Toolchains (PROPOSED pins, VERIFY AT IMPLEMENTATION digests).** curl and OpenSSL from a digest-pinned image; Node.js 26.15.0 (the repository's existing `node:26.15.0-alpine3.24` pin); Python 3.13.18 (the repository's existing `python:3.13.18-alpine` pin of the smoke receiver); Java 25 (the existing Temurin 25.0.5+8 pin); Go from a new digest-pinned `golang` image of the newest stable release (go1.27.5 on 2026-12-11), recorded in `docs/stack-versions.md` and `scripts/check-stack-versions.py`. Samples use the standard library only (no third-party package in any sample), run offline (`--network none`), and each image is Trivy-scanned like the repository's other images.
- **Placeholders.** API keys appear only as one documented placeholder of the `hr_live_` format, defined once in `claims.json` (its exact spelling is fixed in DD.1 so that the docs lint and the scanner both accept it), signing secrets only as the published test vectors K1 and K2 or `whsec_<your secret>`, identifiers only as the contract's examples once DD.2 has replaced its real-looking key example and its public-address URL examples (`https://8.8.8.8/hook` today), hosts only `api.hook-relay.dev`, `app.hook-relay.dev` and `receiver.example.com`.

### 6.6 Link checking
Internal links and anchors: a standard-library Python check over the built HTML (`scripts/check-docs-site-links.py`, next to `scripts/check-docs-placeholders.py`) fails on a link to a route or fragment that does not exist; Starlight's own link validation (`starlight-links-validator`, PROPOSED admission) is an alternative recorded in DD.1. External links: the allowlisted hosts only, checked by the nightly workflow (not on every pull request, so an external outage does not block a merge), with a report instead of a failure for transient errors.

### 6.7 Reference completeness
The build fails when: an operation (method and path) of the public projection has no page or no curl sample; the webhook request has no page; a response status of a public operation is missing from the errors reference; a `DeliveryErrorCode` row is missing, or a remedy is keyed by a code not in the table; a delivery status value of the contract is missing from the lifecycle page; a schema referenced by a public operation is not rendered. The check reads the built pages, not the source, so a renderer change cannot hide a gap.

### 6.8 Publication scanner and secret scan
`docs-site/scripts/scan-dist.ts` over `dist/` (and over the sources) fails on: paths of internal documentation (`docs/runbooks`, `docs/operations`, `docs/verification`, `_PLAN`, `architecture.md`, audit file names); workstation and temporary paths (`/Users/`, `/home/`, `/tmp/`, drive letters); host names outside the allowlist (in particular `cloudapp.azure.com`, `hr-beta`, `localhost` outside the local-testing guide, `.internal`, the container names of `deploy/compose.prod.yml`); IPv4 and IPv6 literals outside the documentation ranges (192.0.2.0/24, 198.51.100.0/24, 203.0.113.0/24, 2001:db8::/32) and outside the SSRF page's examples; email addresses other than the published contacts; secret-shaped strings (API keys other than the placeholder, `whsec_` values other than K1 and K2, PEM blocks, JWT-shaped tokens, cloud key patterns); template residue (the patterns of the docs lint's `mustache` and `todo-marker` rules). The repository's Trivy secret scan of tracked files already covers `docs-site/`; the deploy job also runs Trivy's secret scanner over `dist/` before upload.

### 6.9 Change classification
`docs-site/**` is not documentation-only for `scripts/classify-changes.py` (Markdown next to code), so a change runs the full Verify workflow. DD.1 adds a narrower class (PROPOSED): a pull request that changes only `docs-site/src/content/**` and `docs-site/samples/**` runs the documentation checks and the `docs-site` jobs but skips the backend and dashboard jobs; a change to `docs/openapi.yaml` or `docs/receiving-webhooks.md` keeps the full run and adds the `docs-site` jobs, because both are site inputs.

---

## 7. Tooling and dependency admission

Versions below were read from the public npm registry on 2026-12-11 (https://registry.npmjs.org/<package>); every pin is chosen again and recorded in `docs/dependency-review.md` by the step that adds it. Every package: advisories in OSV and the GitHub Advisory Database, install scripts (`hasInstallScript` in the lock file), maintainers, peer ranges (`npm ls --all` clean), licence against the allowlist and the proprietary [LICENSE](../LICENSE).

### 7.1 Options compared

| Option | Kind | Version on 2026-12-11 | Licence | Node.js | Assessment |
|---|---|---|---|---|---|
| **Astro Starlight** | static documentation theme on Astro | `@astrojs/starlight` 0.43.3 (published 2026-12-11), peer `astro ^7.2.10`; `astro` 7.5.0 (2026-12-10) | MIT | Astro: "v22.23.4 or higher. Odd-numbered versions like v23 are not supported" (docs.astro.build, read 2026-12-11); `engines.node >=22.23.4`; Node.js 26.15.0 is an even, LTS release in that range | **Chosen (D-DD01).** Static output, built-in Pagefind search, MDX, accessible defaults, small client JavaScript. Pre-1.0 (0.x): a minor version may break, so every upgrade is a reviewed PR. |
| Docusaurus | React static site generator | `@docusaurus/core` 3.10.2 (2026-07-10), peers React 18 or 19 | MIT | `engines.node >=20.0` | Mature, versioning built in; heavier React runtime on every page; search usually Algolia. Not chosen. |
| Nextra | Next.js-based documentation theme | `nextra` 4.6.1 (2025-12-04, the newest release on 2026-12-11), peer `next >=14` | MIT | `engines.node >=18` | No release for a year; ties the docs to Next.js's server-oriented build. Not chosen. |
| Hosted products (Mintlify, GitBook) | documentation SaaS | — | proprietary services | — | **Rejected as a class**: content, search and rendering run on a vendor platform with its own scripts, analytics and AI features; the lock-file, SBOM, audit, CSP and allowlist controls of this plan cannot apply. (Razorpay's and Resend's documentation pages are served by Mintlify: Razorpay's page source names `mintlify.com/docs.json` and Resend's loads `mintlify-assets`, read 2026-12-11.) |

### 7.2 Starlight admission evidence (D-DD01)

| Item | Evidence (2026-12-11) |
|---|---|
| Identity | npm `@astrojs/starlight`, repository https://github.com/withastro/starlight (not archived, last push 2026-12-11); `astro`, repository https://github.com/withastro/astro |
| Version | `@astrojs/starlight` 0.43.3; `astro` 7.5.0; Starlight peers `astro ^7.2.10` and `@astrojs/markdown-remark ^7.3.0` |
| Licence | MIT for both packages (npm metadata; `withastro/astro` `LICENSE` file: "MIT License") |
| Node.js 26.15.0 | inside Astro's documented and declared range (above); Node.js 26.15.0 is "'Lithium' (LTS)", published 2026-12-09 (GitHub release of `nodejs/node`); the repository pins npm 11.21.3, which satisfies Astro's `engines.npm >=9.6.5`. **VERIFY AT IMPLEMENTATION** with `npm ci` under `engine-strict` and a full build on 26.15.0 |
| Maintainers | npm maintainers of both packages: `fredkschott`, `matthewp` (the Astro core team) |
| Security policy | `withastro/astro` has `SECURITY.md`: private GitHub security advisories, response within 3 working days, 90-day disclosure; `withastro/starlight` has no `SECURITY.md` of its own, the organisation's default policy file exists (`withastro/.github`). **VERIFY AT IMPLEMENTATION** that the organisation policy covers Starlight |
| Advisories | OSV (api.osv.dev): no advisory affects `astro` 7.5.0 or `@astrojs/starlight` 0.43.3; `astro` has 31 advisories in total, the newest published 2026-11-13, most concerning server rendering and the development server, which a static build does not ship (review each at implementation) |
| Transitive footprint | Starlight: 26 dependencies including `pagefind`, `@astrojs/mdx`, `@astrojs/sitemap`, `astro-expressive-code`, `i18next`, `yaml`; Astro: about 50 dependencies including `vite`, `rolldown`, `shiki`, `zod`, `@astrojs/telemetry`, `am-i-vibing`, optional `sharp`. Native binaries arrive as optional platform packages (Pagefind, `satteri`, `rolldown`; `sharp`'s `@img/sharp-libvips-*` are LGPL-3.0-or-later). Count and review the full lock file in DD.1 |
| Install scripts | none on `@astrojs/starlight`, `astro`, `pagefind` or `sharp` latest; `esbuild` (if resolved) declares `postinstall`; with `--ignore-scripts` the platform package must still work (**VERIFY AT IMPLEMENTATION**) |
| Telemetry | Astro collects anonymous telemetry unless disabled: `ASTRO_TELEMETRY_DISABLED=1` (https://astro.build/telemetry/) is set in every CI job and documented for developers |
| Images | `sharp` is optional; DD.1 configures Astro's passthrough (no-op) image service and checks whether `sharp` still resolves into the lock file; if it does, it is build-time only and never shipped (the `dist/` output holds no Node module), recorded like the dashboard's `@img/sharp-*` exception |

### 7.3 API-reference renderer evaluation (D-DD05)
Candidates (npm, 2026-12-11):
- **starlight-openapi** 0.27.2 (2026-12-04), MIT, maintainer `hideoo`, repository https://github.com/HiDeoo/starlight-openapi (not archived; no security policy file, no advisories); peers `astro >=7.0.2`, `@astrojs/starlight >=0.41.0`; dependencies `@readme/openapi-parser` (MIT), `httpsnippet` (MIT), `url-template` (BSD-3-Clause), `github-slugger` (ISC). Generates Starlight pages from the specification at build time, supports OpenAPI 3.1 and webhooks (its documentation, read 2026-12-11).
- **Scalar**: `@scalar/api-reference` 1.88.0 (2026-12-10), MIT, `engines.node >=22`, 27 dependencies (Vue, `@scalar/api-client`, `@scalar/agent-chat` and others); the Astro integration `@scalar/astro` 0.4.48 (peer `astro ^4 … ^7`). Its README and source show that `@scalar/astro` and `@scalar/client-side-rendering` load the reference bundle from `https://cdn.jsdelivr.net/npm/@scalar/api-reference` by default (unversioned) and render it in the browser; the configuration documents a "Test Request" client (`hideTestRequestButton`), a request proxy (`proxyUrl`), an AI "Agent" that uploads the OpenAPI document on the first message (disabled with `agent: { disabled: true }`), optional MCP integration and telemetry that is off unless an analytics plugin is loaded. Security policy: `SECURITY.md` asks for reports to a support email address; no advisories in OSV.

**Criteria** (each pass or fail, measured on the real `docs/openapi.yaml` projection in DD.1):
1. Renders the public projection completely (every operation, schema, example, the `webhooks` request, `oneOf`/`allOf` used by the contract) as static HTML at build time; the content is in the HTML without JavaScript (indexable by Pagefind, readable with scripts off).
2. No request to any third-party origin at build or run time (a Playwright run with every non-same-origin request blocked and recorded; the CDN default of Scalar must be replaced by a self-hosted bundle from the locked package, or Scalar fails this criterion).
3. No "try it" or test-request button by default, no proxy, no AI or MCP feature, no telemetry, configurable in committed configuration.
4. Works under the CSP of Section 9 without `'unsafe-eval'`, `'unsafe-inline'` for scripts or `'strict-dynamic'`.
5. axe clean in Chromium and Firefox on the reference pages; keyboard operable; contrast per Section 10.
6. Stable, human-readable URLs per operation (from `operationId`) and anchors per schema.
7. Supply chain: exact versions, clean `npm ls --all`, no install script, licences on the allowlist, no advisory; the number of packages and the shipped JavaScript bytes added.
8. Fits Starlight's navigation, search and theme without a second design system.
9. Maintainer health and security response (AGENTS.md sections 2.1 and 4.1): more than one active maintainer or an organisation behind the project, a published security policy or contact, and a credible advisory history. starlight-openapi has one maintainer and no security policy file, so choosing it needs a documented exception approved by the maintainer (owner, compensating controls such as a pinned version, review of every update and the fallback below, and a review date).

**Decision rule.** A candidate that fails any of criteria 1 to 4 is rejected. A candidate that fails criterion 9 is acceptable only with the documented exception of criterion 9. If both remain, choose the one that adds fewer shipped bytes and fewer packages; on a tie, starlight-openapi (no second UI framework), subject to its criterion 9 exception. If neither passes, DD.2 renders the reference with Starlight components from the projection (no renderer dependency). The evaluation record (commands, measurements, screenshots of the rendered reference) goes into `docs/dependency-review.md`, and the result is recorded as D-DD18 by the maintainer before DD.2 starts.

### 7.4 Other tools

| Tool | Use | Version on 2026-12-11 | Licence | Notes |
|---|---|---|---|---|
| Pagefind | static search index and UI, through Starlight | `pagefind` 1.6.0 (2026-11-01) | MIT | platform binaries as optional packages; the browser needs `'wasm-unsafe-eval'` in `script-src` (Pagefind PR #1098 refers to it; **VERIFY AT IMPLEMENTATION** with the CSP test) |
| Playwright and axe | accessibility and e2e tests | `@playwright/test` 1.65.2 and `@axe-core/playwright` 4.14.1 pinned in `frontend/` (1.66.0 is the npm latest on 2026-12-11) | Apache-2.0; MPL-2.0 (dev only, accepted for the dashboard by Q-F09) | reuse the repository's pinned Playwright image and versions; one Playwright version in the repository |
| Lighthouse CI | performance budget and best-practice audits | `@lhci/cli` 0.17.0, `lighthouse` 13.8.0 (2026-12-09) | Apache-2.0 | dev only; runs against the built site served locally, never uploads results (no temporary public storage target); admission in DD.1, or a pinned image |
| Link checker | internal links | — | — | standard-library Python script (Section 6.6); no dependency |
| Wrangler | Cloudflare deploy CLI | `wrangler` 4.173.1 (2026-12-10), `engines.node >=22.19.0` | MIT OR Apache-2.0 | deploy-only lock file (D-DD20); its dependency `workerd` declares `postinstall`; whether `wrangler pages deploy` works with `--ignore-scripts` is **VERIFY AT IMPLEMENTATION** |
| starlight-versions | optional versioned sidebars | 0.10.2 (2026-10-30), MIT | — | not planned: versions are built from tags instead (Section 8.3) |

### 7.5 Supply-chain rules for `docs-site/` (as `frontend/`)
Node.js 26.15.0 and npm 11.21.3 pinned in `.nvmrc`, `engines` and `packageManager`; `.npmrc` with `registry=https://registry.npmjs.org/`, `engine-strict=true`, `ignore-scripts=true`, `save-exact=true`, `audit-level=high`, `fund=false`; developers and CI run npm with `NPM_CONFIG_USERCONFIG=/dev/null` so a user-level registry or mirror can never apply; no other registry or mirror is ever used. One `package-lock.json` (version 3) with only `https://registry.npmjs.org/` `resolved` URLs and `sha512` integrity; exact versions; no `overrides`, `legacy-peer-deps` or `force`; `npm ci --ignore-scripts`; `npm audit signatures`; `npm ls --all` clean; the audit gate with owned, expiring exceptions (`docs-site/audit-exceptions.json`, the format of `frontend/audit-exceptions.json`); the licence allowlist with separate runtime and development lists and a `--summary` report; the lock-file dependency inventory SBOM from the repository's digest-pinned Trivy; a third-party notices file for the JavaScript and CSS that the built site ships, generated from the build's module graph (**VERIFY AT IMPLEMENTATION** how to list the packages bundled into `dist/` from Astro's and Vite's build output); CodeQL `javascript-typescript` over `docs-site/`; Dependabot for `/docs-site` and `/docs-site/deploy` with routine minor and patch updates grouped and Astro, Starlight, the renderer and Wrangler kept as separate, individually reviewed updates (Renovate stays not adopted, `docs/dependency-update-procedure.md`). `docs/stack-versions.md` gains rows for the new pins (Astro, Starlight, Go image) and `scripts/check-stack-versions.py` learns to read `docs-site/` like `frontend/`.

---

## 8. Build, CI, release alignment and hosting

### 8.1 Layout of `docs-site/` (DD.1)
`README.md` (commands, rules, adding a dependency, deploy and rollback summary), `.nvmrc`, `.npmrc`, `package.json`, `package-lock.json`, `audit-exceptions.json`, `astro.config.mjs` (static output, `site: 'https://docs.hook-relay.dev'`, passthrough images, no integrations beyond the admitted ones), `tsconfig.json` (strict, as the dashboard), `src/content/docs/**` (pages), `src/components/` (`Claim`, `Sample`, `ReleaseBanner`), `samples/<language>/**`, `public-sources.json`, `claims.json`, `scripts/` (projection, allowlist, claims, completeness, scanner, CSP hashing, headers generation; TypeScript with `erasableSyntaxOnly`, type-checked with the site and run by Node's type stripping, as the dashboard's tests are), `test/` (red-first fixtures for every check, Node's test runner), `e2e/` (Playwright: axe, CSP violations, keyboard, quickstart), `deploy/` (`package.json` and lock file for Wrangler only, `headers.template`).

### 8.2 CI (D-DD15)
New jobs in a reusable workflow `.github/workflows/docs-site-gates.yml` (below), SHA-pinned actions, `permissions: contents: read`, `ASTRO_TELEMETRY_DISABLED=1`, no npm cache:
- **`docs-site`**: setup-node from `docs-site/.nvmrc` → `npm ci --ignore-scripts` → `npm audit signatures` → `npm ls --all` → lint (ESLint and the Astro checker) → type check → unit tests of every check → public projection → build (for the newest release tag and for `main` as an unreleased preview that is never deployed) → allowlist → claims register → forbidden claims → completeness → internal link check → publication scanner → CSP hash generation and header file check → audit gate → SBOM (Trivy inventory) → licence summary and lock-file policy → upload `docs-site/build/reports/`.
- **`docs-site-samples`**: the sample runner in each pinned toolchain image, offline; static request-sample checks against the projection.
- **`docs-site-e2e`**: the built site served locally with the production header file applied by a local static server that honours the same rules (PROPOSED: a small Node script over `dist/` that applies `_headers`; Cloudflare's own behaviour is checked after deployment in DD.5), Playwright in Chromium and Firefox: axe on every page, a `securitypolicyviolation` listener on every page, keyboard journeys (skip link, search, navigation, code-copy buttons, version selector), reduced motion and 200 % zoom; Lighthouse with the budget of Section 10.
- **`docs-site-quickstart`** (DD.3): the scripted quickstart against the ephemeral stack (Section 5.3), on pull requests that touch the quickstart, the samples or a contract source, and nightly.
- CodeQL: the existing `static-analysis-typescript` job already analyses the whole repository (it has no path filter), so `docs-site/` is covered; the narrower change class of Section 6.9 must keep that job.

The jobs above live in a reusable workflow `docs-site-gates.yml` (inputs: docs commit C and release tag R, `permissions: contents: read`) that `verify.yml` calls on pull requests and pushes to `main` and that `docs-deploy.yml` calls again on (C, R) before any upload. All of them are required: as required status checks of pull requests (branch protection, a maintainer setting) and as the deploy job's `needs`, including `docs-site-quickstart`, which on pull requests runs only when its inputs change but always runs inside `docs-deploy.yml`.

### 8.3 Release-aligned builds (D-DD08)
- **Input of a docs build** = (`docs-site/` at commit C, release tag R). The contract sources are always read from R (`git show R:docs/openapi.yaml`, `git show R:docs/receiving-webhooks.md`, the backend test tree of R for the claims check). For tags that contain `docs-site/` (the first release after DD.1), C = R. For v0.3.x, which predate `docs-site/`, C is a reviewed `main` commit named in the deploy request (Q-DD04).
- **Unreleased content never appears as current.** Pages and sections carry `since: 0.N.0` (and `until:` for removed features) in frontmatter or a `<Since>` wrapper; a build for R drops content whose `since` is newer than R and fails if any page refers to an operation, field or error code absent from R's projection. `main` builds a preview with a visible "unreleased" banner and `noindex`, kept as a CI artefact only.
- **Latest and older versions.** The deploy job builds latest (the newest tag) at `/` and the kept older lines under `/v0.N/` (Section 5.8), each from its own (C, R), into one output with a `release.json` per version (tag, docs commit, build date, SHA-256 of the contract sources used). Each deployment is therefore self-contained; promoting or rolling back changes all versions together.
- **Errata between releases (PROPOSED, Q-DD04).** A documentation correction for the current release is built from a branch `docs-errata/vX.Y.Z` cut from the tag, whose diff against the tag may touch only `docs-site/src/content/**` and `docs-site/samples/**`; the same gates run, still against R's contract sources; the changelog is not changed by an erratum.
- **Release artefact.** After a successful upload, a separate job of `docs-deploy.yml`, the only one with `contents: write`, attaches the deployed build of R (a zip of `dist/` and its `release.json`) to R's existing GitHub release with `gh release upload`, so a copy of every release's documentation exists outside Cloudflare. `release.yml` is not changed, so a documentation failure can never block a product release.

### 8.4 Hosting on Cloudflare (D-DD04)
- **Product.** Cloudflare's documentation states "For new static sites and full-stack applications, start with Cloudflare Workers" (Pages documentation, read 2026-12-11), and both Pages and Workers static assets support `_headers` files and rollbacks (migration guide's compatibility matrix). Workers Custom Domains require "an active Cloudflare zone", while a Pages project accepts a subdomain through a `CNAME` record at the existing DNS provider ("If you are deploying to a subdomain, it is not necessary for your site to be a Cloudflare zone"). `hook-relay.dev` is served by Name.com's nameservers and `docs.hook-relay.dev` does not exist (DNS-over-HTTPS lookups, 2026-12-11). Hence D-DD19: **Pages with Direct Upload** (the project `hookrelay-docs`, configured by the maintainer, D-DD23) and, PROPOSED, a `CNAME docs.hook-relay.dev → <project>.pages.dev` that the maintainer adds with the project's custom domain **after the first successful deployment**; Workers static assets only if the maintainer moves the zone (Q-DD02).
- **First deployment, then the custom domain.** The first deployment targets the project's production `*.pages.dev` URL (expected `https://hookrelay-docs.pages.dev`; the post-deploy check takes the URL that Wrangler reports, **VERIFY AT IMPLEMENTATION**). The post-deploy check (status of every route, the headers and CSP of Section 9, `X-Robots-Tag: noindex` on the `pages.dev` host, no injected script, the served `release.json`) must pass on that URL before anything else happens. Then the maintainer attaches `docs.hook-relay.dev` to the project and creates its DNS record, in the order Cloudflare's custom-domain guide gives; the same check then runs against `https://docs.hook-relay.dev`, and must pass again, before DD.6 can start. Direct Upload projects cannot switch to Git integration later (Cloudflare documentation), which is intended: Cloudflare never builds from the repository.
- **Upload.** `docs-deploy.yml` (new workflow) has only a `workflow_dispatch` trigger with the inputs `release_tag` (R) and, for releases that predate `docs-site/`, `docs_commit` (C, default R). A release event cannot start it: `release.yml` creates the GitHub release with `GITHUB_TOKEN`, and events caused by that token start no other workflow. So the maintainer dispatches it on `main` after each release, or `release.yml`'s last step dispatches it with `--ref main` (GitHub documents that "`workflow_dispatch` and `repository_dispatch` events always create workflow runs", the exception to that rule; read 2026-12-11). A guard job refuses the run unless it is a dispatch on `refs/heads/main` of this repository (a dispatch runs the workflow file of the chosen ref, so only `main`'s copy of the workflow can run), R is a `vX.Y.Z` tag whose commit is on `main`, and C is a commit on `main`. The gates (`docs-site-gates.yml`) and a build job then build (C, R) without any environment or secret and upload `dist/` as an artifact of this run; only then does the deploy job, the only job with `environment: docs-prod`, install `docs-site/deploy/` with `npm ci --ignore-scripts`, download that artifact of the same run and run `npm exec --no -- wrangler pages deploy dist --project-name "$CLOUDFLARE_PAGES_PROJECT" --branch main --commit-hash <C>` (D-DD20; `--no` stops npm from downloading a Wrangler that the lock file did not install; `main` is the Pages project's production branch, **VERIFY AT IMPLEMENTATION** against the project settings). The environment `docs-prod` (D-DD23) allows deployments from `main` only, holds the secrets `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID` (the names Wrangler reads) and the variable `CLOUDFLARE_PAGES_PROJECT=hookrelay-docs`; a required reviewer (the maintainer; "prevent self-review" once a second reviewer exists) is recommended. Section 8.6 states the isolation rules and their test.
- **Least-privilege token.** One account API token with exactly the permission "Account · Cloudflare Pages · Edit" (Cloudflare's Direct Upload with CI guide, read 2026-12-11), restricted to the one account and given an expiry date, stored only as the `docs-prod` environment secret `CLOUDFLARE_API_TOKEN` (the account ID as `CLOUDFLARE_ACCOUNT_ID`); no client IP filter, because GitHub-hosted runners have no fixed addresses. No zone, DNS, Workers, R2 or user permissions; DNS stays at Name.com, outside the token's reach. The Pages Edit permission is account-wide and may also allow changing project settings and custom domains or deleting deployments (**VERIFY AT IMPLEMENTATION**), so the plan recommends a dedicated Cloudflare account that holds only this project (Q-DD02); the custom domain is configured once by the maintainer. Rotation: every 90 days and after any suspected exposure, recorded in the deploy runbook (the runbook records dates, never the token or its value). Whether a narrower per-project scope exists is **VERIFY AT IMPLEMENTATION**.
- **Immutable deployments, independent deployment and rollback.** Every upload is a new immutable deployment; the product's deployment and the documentation's are independent (no shared job, host or credential; a failed docs deploy never blocks a product release and vice versa). Rollback promotes a previous production deployment without rebuilding (Cloudflare Pages rollbacks: any successful, undeleted production deployment is a target; deployments older than 30 days are deleted except the 100 most recent and the current one). The runbook `docs/runbooks/docs-site-deploy-rollback.md` (DD.5) covers deploy, verify, roll back in the dashboard or with Wrangler, and redeploying a release's attached artefact when the target was deleted. Retiring the project: the maintainer removes the `docs` `CNAME` at Name.com before deleting the Pages project, so the name never points at a `pages.dev` name that someone else could claim.
- **Preview URLs.** Each Pages deployment also has a public `<hash>.<project>.pages.dev` URL. Only release builds are ever uploaded (no preview deployments of branches); `_headers` adds `X-Robots-Tag: noindex` on `*.pages.dev` hosts (the pattern Cloudflare documents for `workers.dev`), and the canonical links point to `docs.hook-relay.dev`.
- **Headers and CSP** through the `_headers` file generated into `dist/` (Section 9); limits verified 2026-12-11: at most 100 rules, 2,000 characters per line.
- **No analytics.** Cloudflare Web Analytics (and any beacon or third-party script) is not enabled; the project's settings are recorded in the deploy runbook and checked after each deployment by a request that asserts no injected script in the served HTML. Aggregate request counts from Cloudflare's dashboard are the only traffic data (Q-DD08).
- **When Cloudflare is down.** The product is unaffected (no product component loads anything from the docs host; the dashboard links to it only by hyperlink). The documentation is unavailable at `docs.hook-relay.dev`; the fallback is the release's documentation artefact on GitHub and the contract sources (`docs/openapi.yaml`, `docs/receiving-webhooks.md`) in the public repository; an emergency re-host on other static hosting from that artefact is a documented manual procedure, not an automatic failover (Q-DD02).

### 8.5 Alternatives considered for hosting
- **Caddy on the existing beta host** behind `docs.hook-relay.dev` with the edge-hardening snippet (`deploy/caddy/snippets/edge-hardening.caddy`): reuses reviewed TLS, headers and logging, but couples the documentation to the beta VM (deallocated between operator sessions, single host, maintenance windows) and puts public static traffic on the API's host; rejected by D-DD04.
- **GitHub Pages**: no lock-step with release tags beyond a branch, GitHub Pages offers no custom response headers (CSP header, HSTS options, `frame-ancestors`; **VERIFY AT IMPLEMENTATION** if it is reconsidered), so Section 9 cannot be met; not chosen.


### 8.6 Credential isolation (D-DD23)
Deployment credentials are never reachable from pull-request verification:
- Only the deploy job of `.github/workflows/docs-deploy.yml` declares `environment: docs-prod`. GitHub makes environment secrets available only "to workflow jobs that reference the environment", and the environment's deployment-branch rule is matched against the run's `GITHUB_REF` (GitHub's deployments-and-environments reference, read 2026-12-11), so a job on any ref other than `main` cannot obtain them.
- `docs-deploy.yml` is triggered only by `workflow_dispatch`: never by `pull_request`, `pull_request_target`, `push`, `workflow_run`, `workflow_call`, `release` or `schedule`. It runs only from the workflow file on `main`, and it never checks out a pull request's head or merge ref: every checkout is R or C after the guard has proved both are on `main`, with `persist-credentials: false`.
- Every job has its own minimal `permissions` under a top-level `permissions: {}`: `contents: read` for the guard, gates, build, deploy and live-check jobs; `contents: write` only for the job that attaches the artefact to the GitHub release, which has no environment and no Cloudflare secret.
- The secrets are passed only to the one Wrangler step, as step-level `env`; no job uses `secrets: inherit`; the build that executes repository code (Astro, plugins, checks) runs in a job without the environment, so no repository build code ever runs where the token is present; the deploy job runs only the locked Wrangler on the downloaded files.
- The gates workflow (`docs-site-gates.yml`) that pull requests run through `verify.yml` has no `environment`, references no secret and needs none; `verify.yml` calls it without a `secrets` key.
- Artifacts from pull-request runs are never deployed: the deploy job downloads only the artifact that the build job of the same run uploaded (no `run-id`, `github-token` or `repository` input on the download step), and that build ran from `main`'s workflow file on commits that are on `main`.
- The repository and the organisation hold no secret named `CLOUDFLARE_API_TOKEN` or `CLOUDFLARE_ACCOUNT_ID` outside the environment; the maintainer confirms it from the names that `gh secret list` prints (never values) in DD.5's evidence.

Trigger and conditions, exactly (DD.5 implements them; the skeleton omits steps):

```yaml
on:
  workflow_dispatch:
    inputs:
      release_tag: { description: 'Release tag vX.Y.Z to document', required: true, type: string }
      docs_commit: { description: 'docs-site commit on main, only for releases before docs-site/', required: false, type: string }
permissions: {}
concurrency:
  group: docs-deploy
  cancel-in-progress: false
jobs:
  guard:
    if: github.event_name == 'workflow_dispatch' && github.ref == 'refs/heads/main' && github.repository == 'Lord-Lava/hookrelay'
    permissions: { contents: read }
  gates:
    needs: guard
    uses: ./.github/workflows/docs-site-gates.yml
    permissions: { contents: read }
  build:
    needs: [guard, gates]
    permissions: { contents: read }
  deploy:
    needs: build
    if: github.event_name == 'workflow_dispatch' && github.ref == 'refs/heads/main' && github.repository == 'Lord-Lava/hookrelay'
    environment: docs-prod
    permissions: { contents: read }
    # The Wrangler step only:
    #   env:
    #     CLOUDFLARE_API_TOKEN: ${{ secrets.CLOUDFLARE_API_TOKEN }}
    #     CLOUDFLARE_ACCOUNT_ID: ${{ secrets.CLOUDFLARE_ACCOUNT_ID }}
    #     CLOUDFLARE_PAGES_PROJECT: ${{ vars.CLOUDFLARE_PAGES_PROJECT }}
  live-check:
    needs: deploy
    permissions: { contents: read }
  attach-artefact:
    needs: live-check
    permissions: { contents: write }
```

**CI check.** `scripts/test_docs_deploy_isolation.py` (DD.5; standard library, the line reader of `scripts/test_ci_cache_workflows.py`; each assertion red first with a violating fixture) asserts over every file of `.github/workflows/`: the strings `docs-prod`, `CLOUDFLARE_API_TOKEN`, `CLOUDFLARE_ACCOUNT_ID` and `CLOUDFLARE_PAGES_PROJECT` occur in `docs-deploy.yml` only; `docs-deploy.yml`'s `on:` holds exactly `workflow_dispatch`; it has `permissions: {}` at the top and a `permissions` block in every job, with `contents: write` only in `attach-artefact`; exactly one job declares an `environment`, its value is `docs-prod`, its `if:` is the exact string above and it needs `build`; the secret names appear only in the `env` of one step of that job; no `secrets: inherit` in the file; the download step has no `run-id`, `github-token` or `repository` input; no checkout uses `github.event.pull_request`, `github.head_ref` or a ref other than the guard's outputs, and every checkout sets `persist-credentials: false`; `docs-site-gates.yml` has no `environment` and no `secrets.` reference; `verify.yml`'s call of it has no `secrets` key; every `uses:` is pinned by a full commit SHA. The test runs in the `checks` job of `verify.yml` with the other `scripts/` tests, so a pull request that breaks the isolation fails before it can merge.

---

## 9. Security headers and Content Security Policy

Headers on every response (generated `_headers`, PROPOSED values, checked by an e2e test locally and by a live request after each deployment):
- `Content-Security-Policy: default-src 'none'; script-src 'self' 'wasm-unsafe-eval' <hashes>; style-src 'self' <hashes or the documented exception>; img-src 'self' data:; font-src 'self'; connect-src 'self'; manifest-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'; object-src 'none'; upgrade-insecure-requests`
- `Strict-Transport-Security: max-age=31536000; includeSubDomains` (as the API site; `.dev` is HSTS-preloaded); `X-Content-Type-Options: nosniff`; `Referrer-Policy: no-referrer` (the site has no forms and needs no `Origin`, unlike the dashboard); `Permissions-Policy` denying camera, microphone, geolocation, payment and USB; `Cross-Origin-Opener-Policy: same-origin`; `Cross-Origin-Resource-Policy: same-origin`; `X-Frame-Options: DENY` for older browsers; `Cache-Control` immutable for hashed assets and revalidating for HTML.

**Inline scripts (D-DD14).** Astro's `security.csp` (stable since `astro@6.0.0`, configuration reference read 2026-12-11) hashes the scripts and styles that Astro processes and bundles and emits the policy as a `<meta>` element; it does not hash `<script is:inline>` bodies (withastro/astro issue #18915, closed 2026-12-01 as "triage: unable to fix", labelled "has workaround"); the proposal to support them (withastro/roadmap #1447, opened 2026-10-13) is still open. Starlight uses inline scripts (for example the theme provider, search shortcut and sidebar state; **VERIFY AT IMPLEMENTATION** by listing them from the real build). Plan: no `'unsafe-inline'` for scripts; a post-build step hashes every inline `<script>` in `dist/**/*.html`, fails if the set of distinct hashes exceeds what fits on one `_headers` line (2,000 characters) or changes without a reviewed update of the expected set, and writes them into the header policy (`frame-ancestors` needs the header, a `<meta>` policy cannot carry it). Inline `style` attributes (for example from Expressive Code) are measured too; hashes allow them only together with `'unsafe-hashes'`. If they cannot be removed with `build.inlineStylesheets: 'never'` and component overrides, the documented, reviewed exception is `'unsafe-hashes'` with their measured hashes, or `style-src 'unsafe-inline'` when they do not fit on the line, limited to styles (no script exception) and recorded in ADR-039. Astro's `security.csp` also writes a `<meta>` policy, and a resource must satisfy every policy that applies, so the header is the only policy (PROPOSED: Astro's meta policy is not emitted; the post-build step hashes Astro's bundled inline code as well) or the meta policy is generated identical to the header's. `'strict-dynamic'` is not used (Astro issue #18607 records that it blocked Astro's own bundled scripts before its fix on 2026-11-03). The e2e job fails on any `securitypolicyviolation` event on any page in either browser.

---

## 10. Accessibility, performance, internationalisation and SEO

- **Accessibility (D-DD13).** Target WCAG 2.2 AA; not a conformance claim. The approach of `docs/verification/dashboard-accessibility.md`: axe (`@axe-core/playwright`) on every built page in Chromium and Firefox, freshly loaded and in light and dark themes; keyboard journeys (skip link, header search, sidebar, table of contents, tabs of language samples, copy buttons, version selector), visible focus, no keyboard trap; contrast of the theme's colours computed and recorded (text 4.5:1, large text and UI components 3:1) with the method of `docs/design/dashboard.md` section C.5; reflow at 320 CSS pixels and 200 % zoom; `prefers-reduced-motion`; language samples in tabs keep each sample a labelled region. A manual review before launch (screen reader in two browser and assistive-technology pairs, keyboard only, zoom), recorded with its gaps, owners and dates; a third-party audit is optional (Q-DD14).
- **Performance budget (PROPOSED).** Per content page at most 150 KB transferred (compressed) on first load excluding the search index chunks fetched on demand, at most 40 KB of compressed JavaScript, no web fonts (system font stack), no image above 200 KB; Lighthouse (mobile emulation) performance at least 95, accessibility, best practices and SEO at least 95 (Lighthouse scores are a regression signal, not WCAG evidence); the budget fails the `docs-site-e2e` job.
- **Internationalisation.** English only (British spelling, as the repository); strings of components kept in one module so that Starlight's i18n can be enabled later without restructuring; dates in ISO 8601 UTC; numbers with units.
- **SEO basics.** Canonical URLs to latest, a sitemap of latest only (`@astrojs/sitemap`, a Starlight dependency), `robots.txt` that allows latest (it is not a protection: the allowlist and the scanner are what keep internal material off the site), `noindex` on older versions and on `*.pages.dev`, descriptive titles and meta descriptions per page, Open Graph tags without third-party images, `llms.txt` only if Q-DD13 approves it.

---

## 11. Steps DD.1 to DD.7

Headings per step: Objective, Scope and files, Acceptance criteria, Tests, Review. Every step ends with the completion report of AGENTS.md section 16 (commands actually run, results, what was not verified) and, where its result is evidence for launch, a record under `docs/verification/` following `docs/VERIFICATION_POLICY.md`.

### Step DD.1 — Skeleton, supply chain, drift checks, receiving-webhooks content and the renderer evaluation
**Effort:** M · **Risk:** MEDIUM · **Independent review:** required (supply chain and checks) · **ADR:** ADR-039 · **Starts:** after v0.3.0 is tagged

- **Objective.** A minimal Starlight site that builds in CI under every gate of Section 8.2 except the quickstart run, with the Home page, a draft Quickstart, the signature-verification guide and the receiving-webhooks concept pages derived from `docs/receiving-webhooks.md`, executed samples in the five languages, and the recorded evaluation of Scalar and starlight-openapi.
- **Scope and files.** `docs-site/**` (Section 8.1); the shared lock-file policy module extracted from `scripts/check-frontend.py` (behaviour of the dashboard's check unchanged, proven by its existing tests) and `scripts/check-docs-site.py`; `scripts/check-docs-site-links.py`; `scripts/docs-site-sbom.sh` (or a parameter of `scripts/frontend-sbom.sh`) with its Trivy reference kept equal by `scripts/check-stack-versions.py`; `.github/workflows/docs-site-gates.yml` with the jobs `docs-site`, `docs-site-samples` and `docs-site-e2e`, called from `.github/workflows/verify.yml`; `.github/dependabot.yml`; `scripts/classify-changes.py` (Section 6.9) and its tests; `scripts/check-docs-placeholders.py` scope (`docs-site/README.md` and `docs-site/src/content/**/*.md`); `docs/stack-versions.md` rows; `docs/dependency-review.md` admission records and the renderer evaluation; the `now` parameter of the examples in `docs/receiving-webhooks.md` section 9 (keeping `ReceivingWebhooksDocumentationTest` green); `docs/architecture.md` ADR-039.
- **Acceptance criteria.** 1. Every gate of the `docs-site`, `docs-site-samples` and `docs-site-e2e` jobs passes in CI and locally; `npm ls --all` clean; no install script runs. 2. Each check fails on its fixture (allowlist, scanner, forbidden claims, claims register, projection internal references, links, completeness stubs, licence, audit exception) and passes on the repository. 3. Verification samples pass the vector tests in all five toolchains, and the extracted section 9 examples pass too. 4. No request leaves the origin in the e2e run; no CSP violation; axe clean in both browsers. 5. The evaluation record exists with measurements for criteria 1 to 9 of Section 7.3, and the maintainer has recorded D-DD18. 6. Nothing is deployed.
- **Tests.** Node: `givenUnlistedContentFile_whenAllowlistChecked_thenFails`, `givenLinkIntoInternalDocs_whenAllowlistChecked_thenFails`, `givenExactlyOnceClaim_whenClaimsChecked_thenFails`, `givenRegisteredNegativeSentence_whenClaimsChecked_thenPasses`, `givenClaimCitingMissingTest_whenClaimsChecked_thenFails`, `givenClaimValueDifferentFromContract_whenClaimsChecked_thenFails`, `givenConsolePathInProjection_whenProjected_thenRemoved`, `givenAdrReferenceInDescription_whenProjected_thenFails`, `givenWorkstationPathInDist_whenScanned_thenFails`, `givenRealLookingApiKey_whenScanned_thenFails`, `givenPublishedTestVector_whenScanned_thenPasses`; per language: `givenVectorA_whenVerified_thenAccepted`, `givenTamperedBody_whenVerified_thenRejected`, `givenTimestamp301SecondsOld_whenVerified_thenRejected`, `givenLegacyUrlSafeSecret_whenVerified_thenSameSignature`; Python: `test_givenDocsSiteChangeOnly_whenClassified_thenDocsSiteJobsOnly`.
- **Review.** Independent: supply chain (lock file, licences, install scripts), check correctness with mutation of fixtures, sample correctness against the receiver contract.

### Step DD.2 — API reference from the public projection
**Effort:** M · **Risk:** MEDIUM · **Independent review:** required (contract changes) · **Depends on:** DD.1, D-DD18, R9.3's audit snapshot or the auditor informed (Q-DD12)

- **Objective.** A complete machine-API and webhook reference rendered statically by the chosen renderer, with request samples in curl and four languages.
- **Scope and files.** `docs/openapi.yaml`: internal references moved to comments, `operationId` on every machine operation, public examples reviewed; `OpenApiContractTest` updates if it compares these texts; the renderer configuration; the reference introductions (authentication, errors, pagination, idempotency, request IDs, limits, versioning); request samples and their static checks; the completeness check of Section 6.7 for operations and schemas.
- **Acceptance criteria.** 1. The projection contains no console path, no internal reference and the public server only. 2. Every public operation and the webhook request have a page with curl and language samples; the completeness check passes and fails on a removed page fixture. 3. `./gradlew --no-daemon clean check` passes with the contract changes (contract tests included). 4. All DD.1 gates still pass.
- **Tests.** `givenOperationWithoutPage_whenCompletenessChecked_thenFails`, `givenSampleWithUndeclaredHeader_whenRequestChecked_thenFails`, `givenSampleForUnknownPath_whenRequestChecked_thenFails`; the backend's existing contract tests.
- **Review.** Independent: contract wording (nothing promised that the contract does not state), renderer configuration (no third-party request, no try-it).

### Step DD.3 — Concepts, guides and the tested quickstart
**Effort:** L · **Risk:** MEDIUM · **Independent review:** required (claims) · **Depends on:** DD.2

- **Objective.** The concept pages and guides of Sections 5.4 and 5.5 with every guarantee through the claims register, the dashboard tour with generated screenshots, and the quickstart proven end to end in CI.
- **Scope and files.** Content pages; `claims.json` complete; Playwright screenshot generation from the seeded e2e stack with a fixed clock; the `docs-site-quickstart` job; live execution of request samples against the ephemeral stack.
- **Acceptance criteria.** 1. Every reliability statement on the site comes from the register, with evidence that resolves at the documented tag. 2. The scripted quickstart passes within its budget in CI and fails when a page command is altered (fixture). 3. Screenshots show only the seeded synthetic data set of the e2e stack (that data set is the control; no image is edited by hand) and are regenerated by one command. 4. Forbidden-claims and scanner checks pass on all new pages.
- **Tests.** `givenQuickstartCommandChanged_whenScriptedRun_thenFails`, `givenRequestSample_whenRunAgainstStack_thenStatusAsDocumented`, `givenGuaranteeOutsideClaimComponent_whenChecked_thenFails` (a lint rule that flags guarantee vocabulary outside `<Claim>`).
- **Review.** Independent: every claim against code and tests (reliability), receiver guidance against `receiving-webhooks.md`.

### Step DD.4 — Errors reference, changelog, versioning, support, release-aligned builds
**Effort:** M · **Risk:** LOW · **Independent review:** recommended · **Depends on:** DD.3

- **Objective.** The errors reference and remedies, the changelog from v0.3.0, the versioning and deprecation policy (after Q-DD06), the support and security page, and builds per release tag with `since`/`until` filtering and older versions.
- **Scope and files.** Generated error pages and remedies keyed by code; `src/content/docs/changelog/**`; the version-build orchestration of Section 8.3; `release.json`.
- **Acceptance criteria.** 1. Completeness passes for statuses, error codes and states; a remedy for an unknown code fails. 2. A build for an older tag omits content `since` a newer release, and a page referring to an operation absent from that tag fails. 3. The changelog has an entry per documented tag. 4. The combined build of latest and the kept older versions contains one `release.json` per version, naming its tag and docs commit.
- **Tests.** `givenContentSinceNewerRelease_whenBuiltForOlderTag_thenOmitted`, `givenPageReferencingFutureOperation_whenBuiltForOlderTag_thenFails`, `givenErrorCodeWithoutRemedy_whenChecked_thenFails`.
- **Review.** Recommended (documentation and release mechanics).

### Step DD.5 — Hosting, headers, deploy and rollback
**Effort:** M · **Risk:** HIGH · **Independent review:** required (security: credentials, headers, CSP) · **Depends on:** DD.4; maintainer actions done on 2026-12-11: Cloudflare account and Pages project `hookrelay-docs`, token, environment `docs-prod` with its secrets and variable (D-DD23); maintainer actions after the first successful deployment: custom domain `docs.hook-relay.dev` and its DNS record (D-DD03)

- **Objective.** Deploy the documentation of the newest release from CI, first to the project's `*.pages.dev` URL and, after the maintainer has attached the custom domain, at `docs.hook-relay.dev`, with the headers of Section 9, the credential isolation of Section 8.6, an immutable deployment per release and a tested rollback, while the site stays `noindex` until launch (DD.6).
- **Scope and files.** `.github/workflows/docs-deploy.yml`; `docs-site/deploy/` lock file; generated `_headers`; `docs/runbooks/docs-site-deploy-rollback.md` (with the runbook index and counts that `scripts/check-runbooks.py` and the README keep); `scripts/test_docs_deploy_isolation.py` (Section 8.6); a post-deploy check script that requests every route from a given origin (the `pages.dev` URL first, the custom domain afterwards) and asserts status, headers, CSP, absence of injected scripts and the served `release.json`; the artefact-upload job of Section 8.3.
- **Acceptance criteria.** 1. The first deployment of the newest release passes the post-deploy check, security headers and CSP included, on the project's `pages.dev` URL (with `noindex`) before the custom domain is attached. 2. After the maintainer has attached `docs.hook-relay.dev` and created its DNS record, the same check passes on `https://docs.hook-relay.dev`. 3. A rollback to the previous deployment, without a rebuild, passes the post-deploy check and is recorded. 4. The token has only the Pages permission and lives only in the `docs-prod` environment secret; no secret value appears in logs (masked) or in the repository; `scripts/test_docs_deploy_isolation.py` passes and fails on each violating fixture. 5. Deploy and rollback are independent of `release.yml` and of the beta host. 6. The release artefact of the deployed tag is attached to its GitHub release.
- **Tests.** Workflow structure tests in `scripts/` (as `scripts/test_ci_cache_workflows.py` does for the CI cache workflows): the isolation assertions of Section 8.6, and that the deploy job needs the DD gates and the build, deploys only a release tag on `main`, pins every action by SHA and installs Wrangler only from the deploy lock file; header-template tests (every rule under 2,000 characters, at most 100 rules).
- **Review.** Independent security review of the token scope, the credential isolation and workflow triggers, the header policy and the CSP exception, if any.

### Step DD.6 — Launch checklist
**Effort:** S · **Risk:** MEDIUM · **Independent review:** required (gate) · **Depends on:** DD.5 and Section 12

- **Objective.** Run the launch criteria of Section 12, record them in `docs/verification/developer-docs-launch.md`, remove `noindex` from latest and announce the site.
- **Acceptance criteria.** Section 12 fully passed, or the maintainer records an explicit exception per open item with owner and date; an independent reviewer records APPROVE.

### Step DD.7 — Plans and billing pages (later)
**Effort:** S · **Risk:** LOW · **Independent review:** recommended · **Depends on:** `docs/BILLING_PLAN.md` B.8 gate (INR), B.9 for USD; Q-DD10 for legal pages

- **Objective.** The pages of Section 5.10 from the release that contains the billing features, with the `429` reasons in the errors reference and the plan catalogue's values through the claims register; no price on a page that the release's catalogue does not contain.

---

## 12. Launch criteria (prerequisite for external customer onboarding)

Public documentation is a prerequisite for onboarding any external customer (D-DD17): no external customer is onboarded before DD.6 records PASS (or the maintainer records an exception per open criterion). Criteria:
1. Every gate of Section 8.2 is green on the deployed release, and all of them are required checks of `docs-deploy.yml`.
2. The site documents the newest release, and its `release.json` names that tag; no unreleased content in latest.
3. The quickstart meets the target of Section 5.3: scripted run green, manual timed sessions within the target.
4. axe clean on every page in both browsers; the manual accessibility review done with its gaps owned and dated (not a conformance claim).
5. No CSP violation on any page; the live header and CSP check passed on the `pages.dev` URL before the custom domain was attached and passes on `https://docs.hook-relay.dev`; no third-party request from any page; no analytics.
6. The publication scanner, allowlist, forbidden-claims and claims-register checks pass on the deployed build; Trivy's secret scan of `dist/` finds nothing.
7. The performance budget is met.
8. The deploy and rollback runbook was executed once (a rollback rehearsal) by someone other than its author.
9. Self-service sign-up works end to end for an external address (Keycloak SMTP enabled, `docs/AUTH_PLAN.md` Q-A03), or the maintainer decides that onboarding is invitation-only and the quickstart says so.
10. Support and security contacts on the site are live and monitored (Q-DD09).
11. `docs.hook-relay.dev` serves the deployed release over HTTPS with a valid certificate, and the credential-isolation test of Section 8.6 is green on `main`.
12. An independent reviewer records APPROVE on the launch record.

---

## 13. ADR written by this plan

| ADR | Title | Step |
|---|---|---|
| ADR-039 | Public developer documentation — static Starlight site, contract-derived content, release-aligned builds, independent static hosting | DD.1 (amended by DD.5 for hosting and the CSP) |

Draft text (DD.1 appends it to `docs/architecture.md`):

> **ADR-039: Public developer documentation**
>
> *Context.* Customers need documentation that is correct for the release they use, that never promises more than the product does (at-least-once delivery, never exactly once), and that does not expose engineering material, secrets or internal hosts. The repository already holds the authoritative contract (`docs/openapi.yaml`) and receiver contract (`docs/receiving-webhooks.md`), and the dashboard's supply-chain controls (ADR-038).
>
> *Decision.* A static Astro Starlight site in `docs-site/` with its own pinned toolchain and the controls of ADR-038; pages derive from the contract sources of the documented release tag through a public OpenAPI projection, a reliability-claims register with cited evidence, executed samples against the known-answer vectors, and allowlist, completeness, forbidden-claims and publication checks; one documentation build per release tag, latest at the root; static hosting on Cloudflare at `docs.hook-relay.dev`, deployed from CI with a single-permission token in a protected environment, immutable deployments and rollback without rebuild; strict security headers with hashed inline scripts and no third-party scripts, analytics or search services.
>
> *Consequences.* A change to the contract can fail the documentation build, which is intended; Starlight minor upgrades (0.x) and Astro upgrades are individually reviewed; inline-script hashes must be refreshed when Starlight changes them; the documentation is unavailable when Cloudflare is, with the release artefact on GitHub as the fallback.

---

## 14. Risks and open questions

| # | Question | Recommendation | Needed by |
|---|---|---|---|
| Q-DD01 | Does the API reference show the console API (`/v1/console/**`) or only the machine API? | **Machine API and the webhook request only** (D-DD21): the console API is BFF-only, refused on the public host, and its contract may change with the dashboard; dashboard users get task guides. | DD.2 |
| Q-DD02 | Remaining hosting questions. The product is decided (Pages, project `hookrelay-docs`, D-DD19 and D-DD23) and the custom domain follows the first deployment (D-DD23). Open: the DNS record's form (a `CNAME` at Name.com, or the zone moved to Cloudflare), whether the Cloudflare account holds only this project, and a manual emergency re-host procedure. | **A `CNAME` at Name.com**: no change to the nameservers that serve `api.`, `auth.` and `app.`. **A dedicated account** that holds only this project, so the account-wide Pages token reaches nothing else. Yes to a documented manual re-host from the release artefact, no automatic failover. | DD.5 |
| Q-DD03 | Deploy mechanism: Wrangler from a reviewed lock file, or `cloudflare/wrangler-action`? (The configured secret names `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID` suit both, so D-DD23 does not decide it.) | **Wrangler from `docs-site/deploy/package-lock.json`** (D-DD20); the action installs Wrangler at run time outside a lock file. | DD.5 |
| Q-DD04 | v0.3.x documentation built from a reviewed `main` commit of `docs-site/` against the tag's contract sources; errata branches `docs-errata/vX.Y.Z` for corrections between releases. Acceptable? | **Yes to both**, with the diff restriction of Section 8.3 for errata. | DD.4 |
| Q-DD05 | Sample languages beyond curl, Node.js/TypeScript, Python, Go and Java. | **The five at launch**; add PHP, Ruby or C# when a customer asks, each with its pinned toolchain and the same vector tests. | DD.1 |
| Q-DD06 | Deprecation notice periods and versions kept. | **90 days before general availability, 6 months after; the last three minor lines kept** (Section 5.8). | DD.4 |
| Q-DD07 | May the local-testing guide name a tunnelling product? | **No product named**; describe the requirement (public HTTPS on port 443) and let the developer choose. | DD.3 |
| Q-DD08 | Analytics and a status page. | **No analytics of any kind** (D-DD04 forbids scripts without approval; Cloudflare's aggregate request counts suffice); no status page at launch, a static "known issues" note on the support page if needed. | DD.5 |
| Q-DD09 | Public support and security contacts (an address or a form) and who monitors them. | A dedicated support address on `hook-relay.dev` monitored by the maintainer; security reports through GitHub private vulnerability reporting as `SECURITY.md` states, which needs that repository setting switched on. | DD.4 |
| Q-DD10 | Do Terms, Privacy, Refund and Shipping pages (needed for Razorpay's international activation) live on the docs site? | **No**: legal pages are the business's website, owned outside engineering; the docs site links to them once they exist. Legal content is not decided by this plan. | DD.7 |
| Q-DD11 | Licence of the documentation content and samples; may the site recommend Standard Webhooks libraries? | Prose all rights reserved under the project's proprietary licence; **samples under a permissive licence (for example MIT-0)** so customers can copy them, for the maintainer's legal review; mention Standard Webhooks compatibility without recommending a package. | DD.1 |
| Q-DD12 | DD.2 edits descriptions of `docs/openapi.yaml`: after R9.3's audit snapshot, or during it with the auditor informed? | **After R9.3's snapshot** if R9.3 is still running when DD.2 is ready. | DD.2 |
| Q-DD13 | Publish an `llms.txt` index (as Razorpay and Resend do)? | **Not at launch**; reconsider with the content licence (Q-DD11). | DD.6 |
| Q-DD14 | External accessibility audit. | Optional, before paid launch, as the dashboard's Q-F12. | after DD.6 |

Risks: R-DD1 the documentation states more than the product guarantees (mitigation: claims register with evidence at the tag, forbidden-claims check, independent claim review in DD.3); R-DD2 an internal path, host or secret is published (allowlist, scanner, Trivy secret scan, review); R-DD3 supply-chain compromise of the npm tree, which is larger than the dashboard's (lock-file policy, no install scripts, audit, licences, SBOM, grouped but reviewed updates, minimal plugins); R-DD4 Starlight's inline scripts force a weaker CSP (post-build hashing, measured exception for styles only, roadmap #1447 tracked); R-DD5 the five-minute target is missed because a receiver needs public HTTPS (receiver sample, honest prerequisites, the timed sessions decide); R-DD6 the Cloudflare token leaks (single permission, protected environment, expiry, rotation, no DNS rights); R-DD7 Cloudflare outage (product unaffected, release artefact fallback); R-DD8 documentation drifts from releases (tag-sourced builds, `since` filtering, completeness checks); R-DD9 work on shared CI files collides with Phase 9 (merge order of Section 2).

---

## 15. Step summary table

| ID | Title | Risk | Independent review | Depends on | Gate |
|---|---|---|---|---|---|
| DD.1 | Skeleton, supply chain, drift checks, receiver content, renderer evaluation | MEDIUM | required | v0.3.0 tagged | — |
| DD.2 | API reference from the public projection | MEDIUM | required | DD.1, D-DD18, Q-DD12 | — |
| DD.3 | Concepts, guides, tested quickstart | MEDIUM | required | DD.2 | — |
| DD.4 | Errors, changelog, versioning, support, release-aligned builds | LOW | recommended | DD.3 | — |
| DD.5 | Hosting, headers, deploy and rollback | HIGH | required (security) | DD.4, maintainer's Cloudflare and DNS actions | — |
| DD.6 | Launch checklist | MEDIUM | required | DD.5 | external customer onboarding (Section 12) |
| DD.7 | Plans and billing pages | LOW | recommended | `docs/BILLING_PLAN.md` B.8 (B.9 for USD) | paid launch |

---

## 16. External facts: verified and to verify

Verified on 2026-12-11 (registry metadata through `curl` of https://registry.npmjs.org/<package>; web pages fetched from the official site):
- `@astrojs/starlight` 0.43.3 published 2026-12-11, MIT, peers `astro ^7.2.10` and `@astrojs/markdown-remark ^7.3.0`, maintainers `fredkschott` and `matthewp`, no install script — https://registry.npmjs.org/@astrojs/starlight
- `astro` 7.5.0 published 2026-12-10, MIT, `engines` `node >=22.23.4`, `npm >=9.6.5`, dependency `@astrojs/telemetry`, optional `sharp` — https://registry.npmjs.org/astro
- Astro prerequisites: "Node.js - v22.23.4 or higher. Odd-numbered versions like v23 are not supported." — https://docs.astro.build/en/install-and-setup/
- Astro telemetry is disabled by `ASTRO_TELEMETRY_DISABLED=1` or `astro telemetry disable` — https://astro.build/telemetry/, https://docs.astro.build/en/reference/cli-reference/
- `security.csp` added in `astro@6.0.0`, limitations for external scripts and styles and for `<ClientRouter />` — https://docs.astro.build/en/reference/configuration-reference/
- `<script is:inline>` bodies not hashed into `script-src`: closed 2026-12-01, labels "has workaround", "triage: unable to fix" — https://github.com/withastro/astro/issues/18915; "Improved inline script support" open since 2026-10-13 — https://github.com/withastro/roadmap/issues/1447; `strictDynamic` blocked bundled scripts, closed 2026-11-03 "fix verified" — https://github.com/withastro/astro/issues/18607
- Starlight search is Pagefind with no configuration — https://starlight.astro.build/guides/site-search/
- Astro security policy (private advisories, 3 working days, 90-day disclosure) — https://github.com/withastro/astro/blob/main/SECURITY.md; Starlight has no `SECURITY.md`, the organisation `withastro/.github` has one (GitHub API, 2026-12-11)
- OSV: no advisory affects `astro` 7.5.0, `@astrojs/starlight` 0.43.3, `starlight-openapi` 0.27.2, `@scalar/api-reference` 1.88.0, `redoc` 3.3.0 or `pagefind` 1.6.0; `astro` has 31 advisories in total (newest 2026-11-13) — https://api.osv.dev/v1/query
- Node.js v26.15.0 "'Lithium' (LTS)" published 2026-12-09; v26.14.0 updated npm to 11.21.3 — https://github.com/nodejs/node/releases/tag/v26.15.0, https://github.com/nodejs/node/releases/tag/v26.14.0
- `starlight-openapi` 0.27.2 (2026-12-04), MIT, maintainer `hideoo`, peers `astro >=7.0.2`, `@astrojs/starlight >=0.41.0`; generates pages from OpenAPI 3.0/3.1 including webhooks — https://registry.npmjs.org/starlight-openapi, https://starlight-openapi.vercel.app/getting-started/
- `@scalar/api-reference` 1.88.0 (2026-12-10), MIT, `engines.node >=22`; `@scalar/astro` 0.4.48; `@scalar/client-side-rendering` `DEFAULT_CDN = 'https://cdn.jsdelivr.net/npm/@scalar/api-reference'` (package source); Agent uploads the OpenAPI document on first message and is disabled with `agent: { disabled: true }`; `hideTestRequestButton`, `proxyUrl`, `telemetry` (no tracking unless the analytics plugin is loaded), `withDefaultFonts` deprecated (system fonts) — https://github.com/scalar/scalar/blob/main/documentation/configuration.md, https://github.com/scalar/scalar/blob/main/SECURITY.md
- `@docusaurus/core` 3.10.2 (2026-07-10, `node >=20.0`), `nextra` 4.6.1 (2025-12-04, newest), `redoc` 3.3.0 (2026-12-02), `pagefind` 1.6.0 (2026-11-01), `wrangler` 4.173.1 (2026-12-10, MIT OR Apache-2.0, `node >=22.19.0`), `workerd` with `postinstall`, `@lhci/cli` 0.17.0, `lighthouse` 13.8.0, `@playwright/test` 1.66.0 latest, `@axe-core/playwright` 4.14.1 (MPL-2.0), `starlight-versions` 0.10.2, `starlight-links-validator` 0.27.2 — https://registry.npmjs.org/
- Cloudflare: "For new static sites and full-stack applications, start with Cloudflare Workers" — https://developers.cloudflare.com/pages/; `_headers` and rollbacks supported on both products — https://developers.cloudflare.com/workers/static-assets/migration-guides/migrate-from-pages/; `_headers`: 100 rules, 2,000 characters per line — https://developers.cloudflare.com/pages/configuration/headers/, https://developers.cloudflare.com/workers/static-assets/headers/; Pages rollbacks (deployments older than 30 days deleted except the 100 most recent and the current) — https://developers.cloudflare.com/pages/configuration/rollbacks/; Workers rollbacks to the 100 most recent versions — https://developers.cloudflare.com/workers/versions-and-deployments/rollbacks/; Workers Custom Domains need an active Cloudflare zone — https://developers.cloudflare.com/workers/configuration/routing/custom-domains/; Pages subdomain by `CNAME` without a Cloudflare zone — https://developers.cloudflare.com/pages/configuration/custom-domains/; Direct Upload with `wrangler pages deploy`, no later switch to Git integration — https://developers.cloudflare.com/pages/get-started/direct-upload/; CI token "Account, Cloudflare Pages, Edit" — https://developers.cloudflare.com/pages/how-to/use-direct-upload-with-continuous-integration/; Workers CI token template "Edit Cloudflare Workers" — https://developers.cloudflare.com/workers/ci-cd/external-cicd/github-actions/
- GitHub: "events triggered by the `GITHUB_TOKEN` will not create a new workflow run", except that "`workflow_dispatch` and `repository_dispatch` events always create workflow runs" — https://docs.github.com/en/actions/concepts/security/github_token
- GitHub environments: "Secrets stored in an environment are only available to workflow jobs that reference the environment"; the deployment branch rule "is matched against the `GITHUB_REF` of the workflow run" — https://docs.github.com/en/actions/reference/workflows-and-actions/deployments-and-environments
- Wrangler in CI reads `CLOUDFLARE_ACCOUNT_ID` and `CLOUDFLARE_API_TOKEN` — https://developers.cloudflare.com/workers/ci-cd/external-cicd/github-actions/
- `cloudflare/wrangler-action` v4.1.3 (2026-09-24) installs a Wrangler version from npm when none is installed (`wranglerVersion` accepts ranges and `latest`) — https://github.com/cloudflare/wrangler-action
- DNS (DNS-over-HTTPS, https://dns.google/resolve): `hook-relay.dev` nameservers `ns1fkl`, `ns2dfg`, `ns3dgj`, `ns4dls.name.com`; no CAA record; `docs.hook-relay.dev` NXDOMAIN
- Go: newest stable go1.27.5 — https://go.dev/dl/?mode=json
- Reference sites' structure (Section 5.11) — https://docs.stripe.com/, https://docs.stripe.com/api, https://razorpay.com/docs/home/, https://docs.svix.com/, https://docs.svix.com/receiving/verifying-payloads/how, https://resend.com/docs/introduction
- Repository (2026-12-11, `main` @ `1f8cb00b`): `docs/openapi.yaml` version 0.2.0 with 59 operations (19 machine, 40 console), `operationId` on the 18 console mirrors only, `servers` `http://localhost:8080`, internal references counted in Section 6.3; machine problems `about:blank`; delivery status values as inline enums (no `DeliveryStatus` schema); `registrationAllowed` and `verifyEmail` in `deploy/keycloak/realm/hookrelay-realm.json`; the repository is public (GitHub API)

VERIFY AT IMPLEMENTATION (thing to check → where):
- `npm ci --ignore-scripts` with `engine-strict` and a full Starlight build on Node.js 26.15.0 and npm 11.21.3, and whether any resolved package (esbuild, `workerd`) needs its install script → DD.1 build
- Whether Starlight is covered by the `withastro` organisation's security policy → https://github.com/withastro/.github
- The list of Starlight's inline scripts and inline styles in the real build, the number of distinct hashes, and whether `build.inlineStylesheets: 'never'` removes the inline styles → DD.1 build and the CSP e2e test
- Pagefind's need for `'wasm-unsafe-eval'` → https://pagefind.app/docs/ and the CSP e2e test (DD.1)
- Whether `sharp` resolves with the passthrough image service → DD.1 lock file
- How to list the packages bundled into `dist/` for the third-party notices → Astro and Vite build output (DD.1)
- starlight-openapi's and Scalar's rendering of the real projection under criteria 1 to 9 → DD.1 evaluation
- Whether `OpenApiContractTest` compares description text changed by DD.2 → the test source (DD.2)
- Whether `wrangler pages deploy` works with `--ignore-scripts`, and whether a Pages token can be narrowed to one project → Wrangler and Cloudflare API token documentation (DD.5)
- The production `pages.dev` host of the project `hookrelay-docs` and its production branch name, from the project's settings and Wrangler's output → DD.5
- Pages remains a supported product for Direct Upload (not only migration guidance) at implementation time → https://developers.cloudflare.com/pages/ (DD.5)
- Cloudflare's edge certificate issuance for `docs.hook-relay.dev` by `CNAME` (no CAA record today; re-check before DD.5) → https://developers.cloudflare.com/pages/configuration/custom-domains/
- Digests of the curl/OpenSSL and Go images, and their Trivy scans → DD.1
