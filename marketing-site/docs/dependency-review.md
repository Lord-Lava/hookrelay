# Marketing site: dependency admission (AGENTS.md section 4.1)

Record for `marketing-site/` (MW.2). Evidence produced on 2026-12-15 on branch `marketing/mw2-site`.
Stage 2 adds the remaining records (ESLint, axe, Lighthouse) and moves this file's content to
`docs/dependency-review.md` with the docs-site records, if the maintainer prefers one register.

## npm tree

`package-lock.json` was seeded from `docs-site/package-lock.json` and pruned by `npm install
--ignore-scripts` in the pinned `node:26.15.0-alpine3.24@sha256:5ad993aa…` image (registry
`https://registry.npmjs.org/` only, user configuration disabled). Result: 347 entries, **every one
the exact version, resolved URL and integrity of an entry already admitted in
`docs-site/package-lock.json`** (checked by comparing the two lock files). Direct dependencies:
`astro` 7.5.1, `@astrojs/check` 0.9.12, `typescript` 5.9.3, `@types/node` 26.6.12,
`@playwright/test` 1.65.2, `playwright-core` 1.65.2, all admitted for docs-site on 2026-12-11 (records
in `docs/dependency-review.md`). No new npm package is admitted by this step. Not yet run here:
`npm audit`, `npm audit signatures` and the lock policy of `scripts/npm_lock_policy.py` (Stage 2 CI).

## Typefaces (new)

| Item | Atkinson Hyperlegible Next | JetBrains Mono |
|---|---|---|
| Identity | `github.com/googlefonts/atkinson-hyperlegible-next`, the upstream of the Braille Institute's family that Google Fonts publishes; file `fonts/variable/AtkinsonHyperlegibleNext[wght].ttf`, version 2.001 | `github.com/JetBrains/JetBrainsMono`, release `v2.304` (2023-01-14), asset `JetBrainsMono-2.304.zip`, file `fonts/variable/JetBrainsMono[wght].ttf` |
| Pin | Commit `7925f50f649b3813257faf2f4c0b381011f434f1` (2025-02-21; the repository has no release tags). Source SHA-256 `5a455d1c…31745` | Release asset SHA-256 `6f6376c6…f7bbf` |
| Provenance | The downloaded file's git blob hash equals the blob of that commit (`92a35755…`), and so does `OFL.txt` (`88955733…`) | The archive's variable font and `OFL.txt` equal the blobs of the `v2.304` tag (`b60e77f5…`, `8bee4148…`). GitHub records no digest for this 2023 asset, so the tag-tree comparison is the evidence |
| Licence | SIL OFL 1.1, no Reserved Font Name | SIL OFL 1.1, no Reserved Font Name |
| Maintainer health | Braille Institute with Applied Design Works; Google Fonts' repository, last change 2025 | JetBrains; v2.304 is the current release |
| Vulnerabilities | Not applicable as code; font files are parsed by the browser's sanitiser (OTS). No advisory found for either file | Same |
| Footprint | Subset: Latin + Latin Extended, weights 400–800, `tnum` and `case` kept: 34,192 bytes WOFF2, preloaded | Subset: Latin + Latin Extended, weights 400–600, ligature features dropped: 21,560 bytes WOFF2, not preloaded |
| Budget (MW-D20) | Two files, 55,752 bytes together (budget 100 KB) | |
| Alternatives | IBM Plex Sans and Plex Mono (OFL) remain the fallback of the creative direction; not needed: `tnum` and Latin Extended coverage verified on the subset | |

**Build tools (not shipped).** `tools/fonts/build-fonts.sh` verifies the SHA-256 of each source
(`tools/fonts/SOURCES`) and subsets in the digest-pinned `python:3.13-slim` image
(`sha256:168d3a5d…`) with Debian 13's signed packages `python3-fonttools` 4.57.0-1+deb13u1 and
`python3-brotli` 1.1.0-2+deb13u1 (PyPI's file host is not reachable from the build workstation; the
Debian archive is, with its own signatures). Output sums: `public/fonts/SHA256SUMS`. Notices:
`public/third-party-notices.txt` (served), licence texts in `legal/fonts/`.
