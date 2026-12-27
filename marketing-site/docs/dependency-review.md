# Marketing site: dependency admission (AGENTS.md section 4.1)

Record for `marketing-site/` (MW.2). Evidence produced on 2026-12-15 on branch `marketing/mw2-site`.
The central `docs/dependency-review.md` is the authoritative register (decision 135); its "Marketing
site" entry points here for the detail.

## npm tree

`package-lock.json` is seeded from `docs-site/package-lock.json` and pruned by `npm install
--ignore-scripts` in the pinned `node:26.15.0-alpine3.24@sha256:5ad993aa…` image (registry
`https://registry.npmjs.org/` only, user configuration disabled). Result: 508 entries, **every one
the exact version, resolved URL and integrity of an entry already admitted in
`docs-site/package-lock.json`**; `scripts/check-lock.ts` enforces that in CI, with the public-registry,
sha512-integrity, licence-allowlist and install-script rules (decision 134).

Direct dependencies, all admitted for docs-site on 2026-12-11 and 2026-12-13 (records in the
central `docs/dependency-review.md`, DD.1, DD.2 and "Site dependencies of 2026-12-27"): `astro` 7.5.3; development: `@astrojs/check`
0.9.12, `typescript` 5.9.3, `@types/node` 26.6.12, `@playwright/test` and `playwright-core` 1.65.2,
`@axe-core/playwright` 4.14.1, `lighthouse` 13.9.1, `eslint` 10.17.0, `@eslint/js` 10.0.1,
`typescript-eslint` 8.77.0, `eslint-plugin-astro` 3.2.3 and `globals` 17.15.1.
`eslint-plugin-astro` runs only in the offline, read-only container (`scripts/run-in-container.sh`),
under the same condition the maintainer set for docs-site (D-DD32).

Evidence (2026-12-15, macOS arm64, Docker Engine 29.9.3): `npm ls --all` exit 0; `npm audit
signatures`: 425 installed packages (linux/arm64, musl) with verified registry signatures, 163 with
provenance attestations; `npm audit`: 0 critical, 0 high, 4 moderate (the `svgo` / `css-select` /
`css-what` advisories already recorded for docs-site, build-time only, reached through Astro);
`node ../frontend/scripts/audit-gate.mjs`: OK with `audit-exceptions.json` `[]`.

## npm override (2026-12-26)

`docs-site` got one npm override on 2026-12-26, `"svgo@4.1.0": {"css-select": "7.0.0"}`, because
`domutils` 3.2.2 has two HIGH advisories (GHSA-42h4-gpjh-8xhf, GHSA-67qx-9g9r-35qr) with no 3.x fix
(central register, "npm override: `svgo` 4.1.0 with `css-select` 7.0.0"). This site reaches the same
package the same way, through `astro` 7.5.1 and `svgo` 4.1.0, and its lock must equal docs-site's, so
`package.json` has the same override and the lock takes docs-site's entries of that subtree.
**Approved by the maintainer on 2026-12-26 (decision 458),** as decision 433 approved docs-site's.

- `scripts/check-lock.ts` now fails when the `overrides` of the two sites differ, so this one cannot
  grow, and it goes when docs-site's goes (with the first `svgo` that resolves a fixed version itself).
- **Exposure:** build-time only. The site does not configure Astro's SVG optimizer, so no build runs
  `svgo`; `test/svgo-override.test.ts` runs it on the site's mark and runs the style inliner, which
  selects elements through `css-select`.
- npm alone would place `boolbase` 2 and `nth-check` 3 at the top of this smaller tree; the lock keeps
  them under `css-select`, where docs-site has them, and npm leaves that placement as it is.
- `node ../frontend/scripts/audit-gate.mjs`: 2 HIGH before, 0 HIGH and 0 CRITICAL after, with
  `audit-exceptions.json` still `[]`.

## Typefaces (new)

| Item | Atkinson Hyperlegible Next | JetBrains Mono |
|---|---|---|
| Identity | `github.com/googlefonts/atkinson-hyperlegible-next`, the upstream of the Braille Institute's family that Google Fonts publishes; file `fonts/variable/AtkinsonHyperlegibleNext[wght].ttf`, version 2.001 | `github.com/JetBrains/JetBrainsMono`, release `v2.304` (2023-01-14), asset `JetBrainsMono-2.304.zip`, file `fonts/variable/JetBrainsMono[wght].ttf` |
| Pin | Commit `7925f50f649b3813257faf2f4c0b381011f434f1` (2025-02-21; the repository has no release tags). Source SHA-256 `5a455d1c…31745` | Release asset SHA-256 `6f6376c6…f7bbf` |
| Provenance | The downloaded file's git blob hash equals the blob of that commit (`92a35755…`), and so does `OFL.txt` (`88955733…`) | The archive's variable font and `OFL.txt` equal the blobs of the `v2.304` tag (`b60e77f5…`, `8bee4148…`). GitHub records no digest for this 2023 asset, so the tag-tree comparison is the evidence |
| Licence | SIL OFL 1.1, no Reserved Font Name | SIL OFL 1.1, no Reserved Font Name |
| Maintainer health | Braille Institute with Applied Design Works; Google Fonts' repository, last change 2025 | JetBrains; v2.304 is the current release |
| Vulnerabilities | Not applicable as code; font files are parsed by the browser's sanitiser (OTS). No advisory found for either file | Same |
| Footprint | Subset: Latin + Latin Extended and the figure operators (`tools/fonts/unicode-ranges.txt`), weights 400–800, `tnum` and `case` kept: 34,540 bytes WOFF2, preloaded | Subset: Latin + Latin Extended, weights 400–600, ligature features dropped: 21,600 bytes WOFF2, not preloaded |
| Budget (MW-D20) | Two files, 56,140 bytes together (budget 100 KB) | |
| Alternatives | IBM Plex Sans and Plex Mono (OFL) remain the fallback of the creative direction; not needed: `tnum` and Latin Extended coverage verified on the subset | |

**Build tools (not shipped).** `tools/fonts/build-fonts.sh` verifies the SHA-256 of each source
(`tools/fonts/SOURCES`) and subsets in the digest-pinned `python:3.13-slim` image
(`sha256:168d3a5d…`) with Debian 13's signed packages `python3-fonttools` 4.57.0-1+deb13u1 and
`python3-brotli` 1.1.0-2+deb13u1 (PyPI's file host is not reachable from the build workstation; the
Debian archive is, with its own signatures). apt downloads the packages and verifies the signed
archive metadata in one container; a second container with no network installs them from that
download and subsets, with `SOURCE_DATE_EPOCH` fixed, so two runs give identical files (checked on
2026-12-15: two consecutive runs, equal SHA-256). Output sums: `public/fonts/SHA256SUMS`; code points
each subset maps: `tools/fonts/coverage.txt`, which `scripts/check-glyphs.ts` compares with every page. Notices:
`public/third-party-notices.txt` (served), licence texts in `legal/fonts/`.

## Waitlist Worker (MW.4, 2026-12-16)

The authoritative record is the central `docs/dependency-review.md`, "Marketing waitlist Worker:
Wrangler, workerd and Miniflare run locally" (with the Turnstile service record of ADR-042's
exception A). In short:

- **The Worker bundle has no npm dependency** (SEC-12). `worker/src/` imports only its own modules,
  the site's configuration `src/config/site.ts` (with its generated `brand.ts`) and the generated `worker/src/legal.generated.ts`
  (`worker/test/bundle.test.ts`); the platform interfaces it uses are written out in
  `worker/src/platform.ts` instead of a types package. The integration suite measures the bundle
  Wrangler builds (`wrangler deploy --dry-run`): at most 50 KB, no `node_modules` input.
- **The site's tree is unchanged.** The Worker's unit tests run with the site's existing `node --test`
  and Node.js's built-in `node:sqlite` (MW-D11); the YAML subset of `worker/openapi.yaml` is read by a
  small reader in the tests, not a package.
- **`deploy/`** is a second project with Wrangler only. Its lock equals `docs-site/deploy`'s entry for
  entry (`scripts/check-lock.ts`, `deployProblems`), so DD.5's review and its update of 2026-12-27 (101 entries) apply;
  MW.4's delta is that workerd, Miniflare and esbuild now run (locally and in CI, never against
  Cloudflare). workerd's platform binary works without its install script: measured offline in the
  pinned Playwright image (linux/arm64), `workerd --version` and a `wrangler dev --local` D1 query.
- **Commands** (TLS-intercepting workstation; CI installs directly): fill a cache on the host with
  `npm ci --ignore-scripts --os=linux --cpu=<arch> --libc=glibc --cache DIR` in a copy of `deploy/`,
  then `npm ci --offline --cache DIR --ignore-scripts` in the pinned `node:26.15.0-alpine3.24` image,
  `NPM_CONFIG_USERCONFIG=/dev/null` and `--registry=https://registry.npmjs.org` throughout.

## Resend (a run-time service, MW.6, 2026-12-27)

| Item | Record |
|---|---|
| Identity | Resend, `https://api.resend.com/emails`, called by the production Worker only (`worker/src/resend.ts`). No package: Resend's and Svix's libraries are not used, and the signature check is about 20 lines on WebCrypto |
| Use | The one mail provider of the waitlist, by the maintainer's decision of 2026-12-27 (ADR-042, amendment). The product uses it too (ADR-041) |
| Terms | The acceptable use policy (last updated 2026-12-09) asks for recipients who opted in, a valid address and company name in bulk mail, an unsubscribe honoured within 7 days, under 4 % bounces and under 0.08 % complaints, and forbids several accounts that avoid a limit. Its pricing page allows a newsletter through the send endpoint when both unsubscribe headers are there |
| Data role | It gets each recipient's address and the whole mail with its links, keeps them 30 days, and stores account data in the United States in every sending region. The privacy notice must say so (MW.8) |
| Limits of the free plan | 100 mails a UTC day and 3,000 a month for the whole account, received mail included; 3 domains; 1 webhook endpoint; 10 requests a second |
| Credentials | An API key with sending access for one domain, and the webhook's signing secret; both Worker secrets on production only |
| Not verified | Everything that needs an account: the real answers, DKIM over the unsubscribe headers, the events' real shape, and the terms for a second team |

Read on 2026-12-27: `resend.com/docs` (send-email, errors, rate-limit, idempotency-keys, webhooks and their
events, verify-webhooks-requests, retries-and-replays, account-quotas-and-limits, domains, dmarc, tracking,
regions, email-suppressions), `resend.com/legal/acceptable-use`, `resend.com/pricing`,
`docs.svix.com/receiving/verifying-payloads/how-manual`, and Cloudflare's limits of Workers and D1.
