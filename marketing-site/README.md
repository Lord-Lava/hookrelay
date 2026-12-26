# Marketing site

The marketing website (MW.2 of the marketing website plan): Astro static output, TypeScript strict,
plain CSS from one token file (`src/styles/tokens.css`, replaced by MW.1's generated tokens), vanilla
custom elements, no third-party request, CSP `script-src 'self'; style-src 'self'; font-src 'self'`
without hashes. Nothing deploys it.

## Rules

- **Brand.** The product name, wordmark text, domain and links live in `src/config/site.ts` only; the
  mark is the one SVG `src/assets/brand/mark.svg` (the favicon is built from it). Both are provisional.
- **Claims.** Reliability statements render a published claim of `docs-site/claims.json` verbatim
  (`ClaimText`). Every other sentence is in a copy module (`src/content/home.ts`) with the claims it
  rests on; `test/copy.test.ts` fails on a factual sentence without a published claim.
- **Listings** are verbatim excerpts of `docs-site/samples/` (`src/content/samples.ts`).
- **Figures** are illustrations of documented behaviour, labelled "Illustrative", never product screens.

## Commands

Run in the pinned Node.js image with the user npm configuration disabled (as docs-site does):

```sh
export NPM_CONFIG_USERCONFIG=/dev/null ASTRO_TELEMETRY_DISABLED=1
npm ci --ignore-scripts
npm run build            # dist/ and the CSP check of every page
npm test                 # unit tests (claims map, contrast, CSP check, headers)
npm run typecheck        # astro check and tsc
npm run contrast         # regenerates docs/contrast.md
npm run preview          # serves dist/ with public/_headers on http://127.0.0.1:4322/
scripts/render-in-container.sh OUT_DIR   # renders 1440 and 390 wide, dark and light (Docker)
tools/fonts/build-fonts.sh               # rebuilds the font subsets from the pinned sources (Docker)
```
