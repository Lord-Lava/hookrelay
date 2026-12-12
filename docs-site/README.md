# Developer documentation site

The public developer documentation: a static [Astro Starlight](https://starlight.astro.build/) site
built from this repository (plan: [`docs/DEVELOPER_DOCS_PLAN.md`](../docs/DEVELOPER_DOCS_PLAN.md),
decision record: ADR-039 in [`docs/architecture.md`](../docs/architecture.md)). Step DD.1 builds and
checks it in CI; nothing deploys it yet (deployment is step DD.5).

## Commands

Run from `docs-site/` with Node.js 26.15.0 and its npm 11.21.3 (`.nvmrc`, `engines`, `engine-strict`),
always with the user-level npm configuration disabled so only `https://registry.npmjs.org/` is used:

```sh
export NPM_CONFIG_USERCONFIG=/dev/null ASTRO_TELEMETRY_DISABLED=1
npm ci --ignore-scripts      # the locked tree; lifecycle scripts never run
npm run lint                 # brand check (D-DD29) and content lint
npm run typecheck            # astro check and tsc
npm test                     # unit tests of every check, with their red-first fixtures
npm run projection           # build/public-openapi.json from docs/openapi.yaml
npm run build                # dist/, third-party notices, CSP hashes and _headers
npm run gates                # allowlist, claims, completeness, publication scanner, CSP
npm run samples              # every sample in its pinned toolchain image, offline (Docker)
npm run e2e                  # Playwright in the pinned image: axe, CSP, keyboard, budget (Docker)
python3 ../scripts/check-docs-site-links.py
python3 ../scripts/check-docs-site.py --summary
node ../frontend/scripts/audit-gate.mjs
../scripts/docs-site-sbom.sh
```

`npm run dev` serves a development preview on `127.0.0.1`. The CI jobs are in
[`.github/workflows/docs-site-gates.yml`](../.github/workflows/docs-site-gates.yml).

## Rules

- **Brand.** The product name, its hosts, the repository and the site title live in
  [`src/brand.ts`](src/brand.ts) only. Pages use `{brand.productName}` (MDX) and claims use
  `{productName}` tokens; `scripts/check-brand.ts` fails the lint step on the name anywhere else.
  Wire contracts (the API key prefix, the problem-type URN namespace, the `whsec_` prefix and the
  `webhook-*` headers) are spelled in `wireContract` and are never rewritten. Text derived from the
  contract sources goes through `applyBrand()`, which maps the name and domain the contract files
  use (`brand.contractSources`) to the current brand and keeps every wire contract verbatim.
- **Public content.** Every page, every published repository file, every route and every output of
  the build is listed in [`public-sources.json`](public-sources.json); the build reads repository
  files only through `scripts/lib/sources.ts`, which refuses anything else.
- **Guarantees.** A reliability or limit statement appears only through `<Claim id="…" />`, which
  renders [`claims.json`](claims.json); each claim cites the contract text and backend tests that
  back it. Forbidden promises ("exactly once" delivery, "guaranteed delivery", "real-time", an SLA)
  fail the build unless the whole sentence is a registered negative statement.
- **Samples.** `samples/<language>/` holds complete files; pages include them verbatim with
  `<Sample path="…" />`, and `npm run samples` runs them against the known-answer vectors of
  `docs/receiving-webhooks.md` section 8, read from that file at run time.
- **Scripts and styles.** No `is:inline` script, no `set:html`, no third-party script, font,
  analytics or search service. Inline scripts and style attributes that Starlight emits are hashed
  into the Content-Security-Policy header; `csp-inline.json` is the reviewed set, so a change to it
  is reviewed like code (`node scripts/csp.ts --write-expected`, then review the diff).
- **Releases.** `DOCS_RELEASE_TAG=vX.Y.Z` builds the documentation of a release (contract sources
  at that tag with `DOCS_CONTRACT_REF`); without it every build is an unreleased preview with a
  banner and `noindex`.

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
