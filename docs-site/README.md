# Developer documentation site

The public developer documentation: a static [Astro Starlight](https://starlight.astro.build/) site
built from this repository (plan: [`docs/DEVELOPER_DOCS_PLAN.md`](../docs/DEVELOPER_DOCS_PLAN.md),
decision record: ADR-039 in [`docs/architecture.md`](../docs/architecture.md)). Step DD.1 builds and
checks it in CI, step DD.2 adds the API reference, step DD.3 the concepts, guides and the tested
quickstart, and step DD.4 the errors reference by status, the changelog, the versioning and
deprecation policy, the support page and the release-aligned builds with their older versions;
step DD.5 the deploy to Cloudflare Pages ([Deploy](#deploy)). It is not deployed yet, and every
host sends `noindex` until the launch (DD.6).

## Commands

Run from `docs-site/` with Node.js 26.15.0 and its npm 11.21.3 (`.nvmrc`, `engines`, `engine-strict`),
always with the user-level npm configuration disabled so only `https://registry.npmjs.org/` is used:

```sh
export NPM_CONFIG_USERCONFIG=/dev/null ASTRO_TELEMETRY_DISABLED=1
npm ci --ignore-scripts      # the locked tree; lifecycle scripts never run
scripts/run-in-container.sh lint test   # brand check, content lint, ESLint (no warning) and the
                                        # unit tests, offline in the pinned image, as CI runs them
npm run typecheck            # astro check and tsc
npm run projection           # build/public-openapi.json from docs/openapi.yaml
npm run build                # dist/, llms.txt (indexable builds only), third-party notices, CSP
                             # hashes and _headers
npm run gates                # allowlist, claims, completeness, request samples, quickstart, changelog,
                             # future references, llms.txt, publication scanner, CSP
npm run rebrand-test         # a second build with a sentinel brand; no old-brand spelling may remain
DOCS_RELEASE_TAG=vX.Y.Z DOCS_COMMIT=<sha> DOCS_BUILD_DATE=<ISO UTC> scripts/build-release.sh
                             # a release's whole build: archived copy, latest, gates, combined tree, tars
npm run samples              # every sample in its pinned toolchain image, offline (Docker)
npm run e2e                  # Playwright in the pinned image: axe, CSP, keyboard, budget (Docker)
npm run lighthouse           # Lighthouse scores and budget on every page, same image (Docker)
python3 ../scripts/check-docs-site-links.py
python3 ../scripts/check-docs-site.py --summary
node ../frontend/scripts/audit-gate.mjs
../scripts/docs-site-sbom.sh
../scripts/scan-docs-sample-images.sh   # Trivy gate of the sample toolchain images (Docker)
```

`npm run dev` serves a development preview on `127.0.0.1`. The CI jobs are in
[`.github/workflows/docs-site-gates.yml`](../.github/workflows/docs-site-gates.yml).

### Checks in a container

Run the lint step and the unit tests with `scripts/run-in-container.sh lint test`, not with
`npm run lint` and `npm test` on the host: ESLint's Astro plugin has a single maintainer and no
security policy, and the maintainer approved it on 2026-12-14 as an AGENTS.md section 2.1 exception
on condition that it runs only in this container (`docs/dependency-review.md`, D-DD32). It runs only
in the digest-pinned Playwright image, as CI runs it: without network access, with a read-only root
file system, and with the repository and the installed tree mounted read-only, so nothing it runs
can write code that your host would execute later. Each run first probes that isolation and stops if
a write succeeds (`scripts/run-in-container.sh --self-test` runs the probe alone). `npm run lint` and
`npm test` stop on the host with a message that names this command: they need the marker that only
the container sets (`scripts/require-container.ts`). That guard does not cover an editor's ESLint
integration, which would load the plugin on your host: keep it off for `docs-site/`. The scripts run
on the image's Node.js 26.14.0, not the pinned 26.15.0. The script needs an installed tree for Linux
with glibc on your machine's architecture. On Linux (glibc) that is the `npm ci` above; elsewhere,
install one in a separate directory and pass it in:

```sh
mkdir -p build/linux-tree && cp package.json package-lock.json .npmrc build/linux-tree/
(cd build/linux-tree && npm ci --ignore-scripts --os=linux --cpu=arm64 --libc=glibc --engine-strict=false)
DOCS_CONTAINER_NODE_MODULES="$PWD/build/linux-tree/node_modules" scripts/run-in-container.sh lint test
```

(`--cpu=x64` on Intel machines; `--engine-strict=false` only because the host's Node.js may differ
from the pinned one; the host's npm only installs, with lifecycle scripts off.)

### Scripted quickstart and live request samples

`scripts/verify-docs-quickstart.py` (from the repository root, with Docker and a JDK's `keytool`)
starts the dashboard harness's end-to-end stack with the images you name, then a fresh account
follows the built quickstart page (steps 1 to 6 within 60 seconds, the page's own commands, the
signature verified) and every request sample runs in its pinned toolchain image and must get the
status its operation documents. Build the site first (`npm run projection && npm run build`):

```sh
python3 scripts/verify-docs-quickstart.py [--image IMAGE] [--postgres-image IMAGE] \
  [--keycloak-image IMAGE] [--frontend-image IMAGE] [--node-modules DIR] [--skip-samples]
```

The image options default to the `:local` tags that Verify's images job builds; `--node-modules`
names a tree for Linux with glibc (see above) when `docs-site/node_modules` is not one. The run
generates every secret it uses, never contacts a deployed system, removes the stack with its
volumes, scans every container log for the run's secrets and writes redacted reports to
`build/quickstart/`. CI runs it in Verify's `docs-site-quickstart` job on every push to `main`, on
every pull request that changes more than documentation, and on a documentation-only pull request
that touches the quickstart page, the samples, the contract or the run
(`scripts/classify-changes.py`); Nightly runs it every night on images built from source, with
the tour screenshots.

### Dashboard tour screenshots

The images of `src/assets/dashboard-tour/` (the dashboard tour guide, and the reuse planned for the
marketing site) are generated, never edited by hand. One command recreates all eight:

```sh
python3 scripts/verify-docs-quickstart.py --screenshots-only [--screenshot-dir DIR] [the options above]
```

It seeds a synthetic organization with fixed names and times (Northwind Retail, the user
`dana.fischer@example.test`, endpoints on `receiver.example.com`, API keys whose secrets are never
shown), captures the dashboard's main region in its default dark theme (no theme cookie; the capture
asserts it) with the browser clock frozen at the data set's time in UTC and en-GB, reduces each
image to at most 64 colours without metadata, and writes them to `--screenshot-dir` (default
`src/assets/dashboard-tour/`). Identifiers that the API assigns (endpoint, event and delivery IDs)
differ between runs. The run fails when an image is over 200 KB or the eight together are over
120 KB: the tour page loads the first image with the page, within the 150 KB first-load budget, and
the others when a reader opens them. Review the images, then commit them; regenerate them after a
dashboard change they show, and after a rebrand, since the dashboard's pixels show the brand and no
text check can read them. `--screenshot-set marketing` captures the marketing site's screens instead
(`marketing-site/README.md`, "Dashboard screenshots").

## Rules

- **Brand.** The product name, its hosts, the repository and the site title live in
  [`src/brand.ts`](src/brand.ts) only. That module is generated from the repository's brand
  registry ([`brand/brand.json`](../brand/README.md), the single source for every surface) by
  `python3 scripts/build-brand.py`: edit the registry, never the module (CI fails on a hand edit).
  Pages use `{brand.productName}` (MDX) and claims use
  `{productName}` tokens; `scripts/check-brand.ts` fails the lint step on the name anywhere else.
  Its patterns come from the brand module itself (the current name, short name and domain, and the
  spelling of `brand.contractSources`), so they follow a rebrand: every spelling in any letter case
  with or without separators (markup such as `<wbr>` or an empty element, emphasis markers and HTML
  entities count as separators), and, case-sensitively, the canonical joined forms inside
  identifiers (camelCase and PascalCase compounds). Wire contracts (the API key
  prefix, the problem-type URN namespace, the `whsec_` prefix, the `webhook-*` headers and the
  `WWW-Authenticate` realms) are spelled in `wireContract` and are never rewritten. Text derived
  from the contract sources goes through `applyBrand()`, which maps the name and domain the contract
  files use (`brand.contractSources`) to the current brand and keeps every wire contract verbatim.
  `npm run rebrand-test` proves it end to end: it runs every step of `npm run build` on a copy of
  the site with a sentinel brand and fails when the output (`_headers`, the third-party notices and
  Pagefind's data unpacked included) still names the old brand.
- **API reference.** The reference pages are generated from the public projection of
  `docs/openapi.yaml` (`scripts/public-openapi.ts`, which fails on any console path, `x-` key,
  internal reference or other server) by `src/reference/model.ts`, which the pages under
  `src/pages/api/`, the sidebar and the completeness and request checks all read. Pages use
  Starlight's components and `src/components/reference/` only: no renderer package, no request to
  another origin, no request button (D-DD18). An operation's route is
  `/api/<tag>/<operationId in kebab case>/`, and its five request samples are
  `samples/curl/<kebab>.sh`, `samples/node/requests/<kebab>.mjs`,
  `samples/python/requests/<snake>.py`, `samples/go/requests/<snake>.go` and
  `samples/java/requests/<Pascal>.java`, which read `API_BASE`, `API_KEY` and the path parameters
  from environment variables, and the samples of operations that take an `Idempotency-Key` also
  `IDEMPOTENCY_KEY` (the client's own stable ID; they stop when it is not set). A new operation in the contract fails the gates until its samples
  exist and are listed in `public-sources.json`.
- **Public content.** Every page, every published repository file, every route and every output of
  the build is listed in [`public-sources.json`](public-sources.json); the build reads repository
  files only through `scripts/lib/sources.ts`, which refuses anything else.
- **Guarantees.** A reliability or limit statement appears only through `<Claim id="…" />`, which
  renders [`claims.json`](claims.json); each claim cites the contract text and backend tests that
  back it. Forbidden promises ("exactly once" delivery, "guaranteed delivery", "real-time", an SLA)
  fail the build unless the whole sentence is a registered negative statement. The lint step's
  guarantee-vocabulary rule (`scripts/lib/guarantees.ts`) fails on guarantee terms in a page's prose
  outside a claim: at least once, exactly once, guarantees, durability, ordering, retries,
  `Retry-After` handling ("honoured"), timeouts and deadlines, quotas, and any number with a unit of
  time, size or count, a percentage or a port. Headings, the frontmatter, code, link text and
  component attributes are not prose; write a header name such as `Retry-After` as code. When a page
  needs a new guarantee, add a claim with its contract pointer and tests, then use it.
- **Lifecycle and error codes.** The lifecycle page's diagram and table, and the troubleshooting
  guide's table, are generated from the `DeliveryStatus` and `DeliveryErrorCode` schemas of the public
  projection (`src/reference/lifecycle.ts`). Each error code needs a written remedy in
  [`remedies.json`](remedies.json), and a remedy for a code the contract does not have fails the
  build; remedies say what to do and state no guarantee (the same rule checks them).
- **Samples.** `samples/<language>/` holds complete files; pages include them verbatim with
  `<Sample path="…" />`, and `npm run samples` runs them against the known-answer vectors of
  `docs/receiving-webhooks.md` section 8, read from that file at run time, each container with no
  network, a read-only root, no capabilities and no-new-privileges. The toolchain images
  (`TOOLCHAIN_IMAGES` of `scripts/run-samples.ts`) are pinned by digest and gated by
  `../scripts/scan-docs-sample-images.sh` (Trivy HIGH/CRITICAL); a finding that no current image
  fixes needs a reviewed, version-scoped and expiring entry in
  [`sample-images.trivyignore.yaml`](sample-images.trivyignore.yaml) and its record in
  `docs/dependency-review.md` ("Sample toolchain images"). Samples teach customers, so they model
  safe handling: the receivers log request data only as JSON strings with everything outside
  printable ASCII escaped (`forLog` and `for_log`, byte-identical), and `npm run samples` also
  runs each receiver on its container's loopback with signed requests and checks its log (one
  line per delivery, no forged line, no raw control character). Request samples are checked
  statically against the projection (`scripts/check-requests.ts`: operation, headers, path and
  query parameters, body) and compiled or parsed in their toolchains by `npm run samples`.
- **Markup in checks.** Checks that read built HTML remove markup with `scripts/lib/html.ts`, a
  scanner that throws on malformed markup (an unclosed or nested `<`), so no tag survives into the
  text they compare, and the check names the page; character references are decoded only
  afterwards, in one pass (`decodeEntities`).
- **Scripts and styles.** No `is:inline` script, no `set:html`, no third-party script, font,
  analytics or search service. Inline scripts and style attributes that Starlight emits are hashed
  into the Content-Security-Policy header; `csp-inline.json` is the reviewed set, so a change to it
  is reviewed like code (`node scripts/csp.ts --write-expected`, then review the diff). The header
  policy itself is data in `scripts/lib/headers-policy.ts`: the build check, the local server and
  the e2e suite require every directive's sources and every header's value to equal it exactly.
- **Publication scanner.** `scripts/scan-dist.ts` classifies each built bundle by the module graph
  that the build records (`build/reports/bundle-modules.json`): a bundle with any first-party module
  gets every content rule (internal paths, private addresses, e-mail addresses, ADR and plan
  references), as do the pages and the site's own source (`src/**`, `astro.config.mjs`); only
  bundles made entirely of third-party packages get the narrower secret rules. `public/` may hold
  only `favicon.svg` (`scripts/check-allowlist.ts`), so no first-party file can take a third-party
  file's name in `dist/`.
- **llms.txt.** `scripts/llms-txt.ts` (decision MW-Q30, the llms.txt proposal v2.1 of
  llmstxt.org) generates the site's `llms.txt` after `astro build`: the H1 and the summary are the
  registry's site title and description (`src/brand.ts`), and the file lists are the sidebar's pages
  that `public-sources.json` publishes in the build's release, each with its built title, meta
  description and canonical URL; the quickstart and the API reference, authentication, signature,
  retry, idempotency and replay pages come first (`PRIORITY_ROUTES`). It writes `dist/llms.txt` only
  when `release.json` says the build is indexable (the latest release after the launch,
  `src/launch.ts`), so no build before DD.6, no preview and no archived copy has one.
  `node scripts/llms-txt.ts --check` (in `npm run gates`) refuses an index in a build that is not
  indexable and a missing or stale one in a build that is, and validates on every build the index
  the launch would publish: the format, links only to built, published pages on the docs origin
  whose paths name nothing internal or unpublished, the forbidden-claims list and the publication
  scanner's rules. `--preview FILE` writes that index elsewhere; the rebrand test scans it under the
  sentinel brand. A published index also passes the link check (`scripts/check-docs-site-links.py`),
  the Trivy secret scan and the post-deploy check, which requests every page it lists.
- **Lint and Lighthouse.** ESLint (`eslint.config.mjs`: the recommended rules of ESLint,
  typescript-eslint and `eslint-plugin-astro`, plus the plugin's `no-set-html-directive` and
  `no-unsafe-inline-scripts`) allows no warning and no unused disable directive. The content lint
  bans `set:html` and `is:inline` in every `.astro` file too, and the type check fails on unused
  locals and parameters, so those rules hold without the plugin.
  `npm run lighthouse` needs `npm run build` first; it runs a self-test whose over-budget page
  must fail, then audits every route in mobile emulation: each needs 95 in every category and must
  stay within the byte budget of `scripts/lib/lighthouse-budget.ts` (reports in `build/lighthouse/`,
  never uploaded).
- **Releases.** `DOCS_RELEASE_TAG=vX.Y.Z` builds the documentation of a release (contract sources
  at that tag with `DOCS_CONTRACT_REF`); without it every build is an unreleased preview with a
  banner and `noindex`. `release.json` names the tag, the docs commit (`DOCS_COMMIT`), the build
  date (`DOCS_BUILD_DATE`, the commit's date, so a build is reproducible), whether it is an archived
  copy and its prefix, and the SHA-256 of the contract sources.
- **Content of a release.** A page's frontmatter `since: X.Y.Z` names the first release it
  documents and `until: X.Y.Z` the first release without what it documents; `<Since version="X.Y.Z">`
  (and `until`) does the same for a part of a page (`src/release-filter.ts`). A release build keeps
  exactly the content with `since <= R < until`; a preview keeps every `since` and drops every
  `until`. The docs loader, the sidebar and the checks apply the same rule, so a page outside the
  range is neither built nor expected. A Markdown heading inside `<Since>` fails the content lint
  (the table of contents would keep it): use an HTML heading. A claim whose contract text arrives in
  a later release carries `since` in `claims.json` and is used only inside `<Since>`; the claims
  check skips its evidence for earlier releases and fails if their build shows it. A release build
  also fails when a page names an operation, path, schema, field, error code or enum value that the
  docs commit's contract has and the release's does not, and when a page names an operation, a
  `/v1/` path or a reference page that the release's own contract does not have
  (`scripts/check-release-refs.ts`).
- **Changelog.** Every release tag from v0.3.1 needs `src/content/docs/changelog/vX.Y.Z.md`, or
  `vX.Y.Z.mdx` when it uses a component such as `<Claim>` (Markdown renders none, and
  `scripts/check-claims.ts` refuses one in a `.md` page), written
  in the pull request that prepares the release (a release build fails without it; a preview, which
  every pull request runs, only warns, so product work is never blocked), with `title`, `release`, `since` and `slug` naming
  the release, `contractVersion` equal to that tag's `info.version`, and only the sections Added,
  Changed, Deprecated, Removed, Fixed and Security, once each and in that order
  (`scripts/check-changelog.ts`, which reads the tags from git: CI checks out the whole history). An
  entry for the next release can be written before the tag; earlier releases' builds leave it out.
  The changelog page lists the entries that the build keeps. A release build keeps no entry of a
  version that was never tagged, and an erratum must not change the changelog.
- **Errors reference.** The errors page lists every error status that a public operation answers
  with, with the operations, their conditions and the contract's example details
  (`src/reference/errors.ts`), and what a client should do about each status: the written text of
  `remedies.json`'s `statusActions`, which needs an entry for every such status and none for another
  (the same vocabulary rule as the remedies). It also shows every delivery error code with its remedy.
- **Contacts.** The support address and the vulnerability-report form are `contacts` in
  `src/brand.ts`; the allowlist admits exactly those two links, and the scanner exactly that address.
- **Older versions.** `DOCS_ARCHIVE=1` builds a release's archived copy, served under `/vX.Y/` of
  its minor line, with a "not the latest release" banner, `noindex` and canonical links to the latest
  documentation (`src/route-data.ts`; `scripts/archive-links.ts` prefixes the links Astro's `base`
  does not reach and drops the sitemap and `robots.txt`). The archived copy, packed as a
  deterministic tar (`scripts/lib/tar.ts`), is the release's artefact. `scripts/assemble-versions.ts`
  builds the combined tree: the latest release at the root and the newest documented patch of each of
  the two previous minor lines under its prefix, each from its artefact, checked against its
  `.sha256` file and against the served `versions.json`, which also decides which older versions are
  kept and refuses a release older than its latest; a combined `_headers` gives each older
  version its own policy and `noindex`; `versions.json` lists every version with its artefact's
  SHA-256, and each version has its own `release.json`. It refuses server code or configuration
  (`_worker.js`, `_routes.json`, `_redirects`, `functions/`, `wrangler.*`, `.npmrc`) and symbolic links.

## Deploy

Only the maintainer deploys, by dispatching [`.github/workflows/docs-deploy.yml`](../.github/workflows/docs-deploy.yml)
on `main` with a release tag (and, for an erratum, the erratum's commit); the runbook is
[`docs/runbooks/docs-site-deploy-rollback.md`](../docs/runbooks/docs-site-deploy-rollback.md). The
run checks its inputs, requires the scripted quickstart's evidence from Verify, runs the gates,
builds the release with `scripts/build-release.sh` (the only place repository code runs, without any
secret), scans the combined tree for secrets (`../scripts/docs-site-secret-scan.sh`), uploads it to
the preview branch `release-check`, checks it there, then, after a second approval, to production,
checks that, and attaches the release artefact to the GitHub release.

- `deploy/` holds the deploy jobs' Wrangler, its own lock file, `.npmrc` and `.nvmrc`: those jobs
  install nothing else and run nothing from the repository (`scripts/test_docs_deploy_isolation.py`).
- `scripts/check-deployment.ts` is the post-deploy check: every file of the upload requested from a
  host without following redirects, the same bytes (so no injected script), the headers that the
  upload's `_headers` sets for that host and path, Section 9's policy invariants, `noindex` on every
  `pages.dev` host and on every host before the launch, the served `release.json` and
  `versions.json`, and an `llms.txt` only in an indexable upload, listing only its own pages on the
  docs origin. `--preview release-check`, `--production` (the `pages.dev` host, the custom domain
  once it answers, only the custom domain once `pages.dev` redirects there) or `--origin`.
- `src/launch.ts` holds `launched = false`; DD.6 changes it. Until then release builds send
  `noindex` everywhere and Lighthouse skips only `is-crawlable` for them; the `pages.dev` rules of
  `src/headers.template` keep `noindex` there after the launch too.

## Adding a dependency

Follow AGENTS.md section 4.1 and the dashboard's procedure: exact version, `npm install
--save-exact --ignore-scripts`, review the lock-file diff (only `https://registry.npmjs.org/`
resolved URLs, sha512 integrity, no install script, licences on the allowlist of
`scripts/check-docs-site.py`), and add an admission row to `docs/dependency-review.md`
(`scripts/check-dependency-records.py` requires one per direct dependency and version).

## Development on a TLS-intercepting network

Where a proxy re-signs TLS and containers do not trust it, fetch packages on the host and run every
build and check in the pinned image offline: `npm ci --ignore-scripts --engine-strict=false
--os=linux --cpu=<host architecture> --libc=musl` on the host (the only relaxation, on that host
only), then `docker run --rm --network none -v "$PWD/..:/repo" -w /repo/docs-site
node:26.15.0-alpine3.24@sha256:5ad993aa6dbdfde1ee44f2e9d3cfba127e9985815965d4269b7ade77b54a8392 npm run build`
(and the other commands above). CI on GitHub installs directly with `engine-strict`.
