# Marketing site

The marketing website (MW.2 of the marketing website plan): Astro static output, TypeScript strict,
plain CSS from one token file (`src/styles/tokens.css`, replaced by MW.1's generated tokens),
vanilla custom elements, no third-party request, and the CSP `script-src 'self'; style-src 'self';
font-src 'self'` without hashes or `unsafe-*`. Every page is `noindex`. Nothing deploys it (MW.5).

## Routes

`/`, `/how-it-works/`, `/playground/`, `/security/`, `/early-access/` (the waitlist page; every call to
action leads to `/early-access/#waitlist`; its form is visibly disabled and sends nothing until MW.4),
`/design-partners/`, `/faq/`, `/privacy/` and `/terms/` (status pages, not legal documents), `/404`,
`/robots.txt`, `/third-party-notices.txt`. Routes live in `src/config/site.ts`.

## Rules

- **Brand.** The product name, wordmark text, domain and links live in `src/config/site.ts` only (the
  seam MW.1 generates from `brand/brand.json`); the mark is the one SVG `src/assets/brand/mark.svg`,
  and the favicon is built from it. Both are provisional.
- **Contract.** Claims, samples and test vectors are read from `contract/`, a byte-for-byte copy of
  the files of the release tag in `contract-ref.json` (`MARKETING_CONTRACT_REF`, now `v0.3.2`).
  `node scripts/sync-contract.ts` rewrites it from the tag; `--check` compares it with the tag (CI);
  `--verify-manifest` checks the recorded SHA-256 sums offline.
- **Claims.** Reliability statements render a published claim verbatim (`ClaimText`). Every other
  string is an entry of a copy module (`src/content/*.ts`) that names the claims it rests on;
  `scripts/check-copy.ts` fails when a built page shows any text outside that registry, SVG labels,
  captions, metadata and attributes included.
- **Programme statements** (access, invitations, the beta, prices, design-partner terms) are the
  maintainer's decided sentences in `programme-statements.json` (decision MW-Q32), rendered only
  through `ProgrammeText`; `scripts/check-programme.ts` fails on any such wording elsewhere.
- **Forbidden phrases** (plan A.3.2) are checked over every built page, its stylesheets and scripts
  (`scripts/check-forbidden.ts`, `scripts/check-assets.ts`) and over the copy registry itself
  (`test/registry.test.ts`).
- **Ledger.** `ledger.json` maps every FORBIDDEN and QUALIFIED row of the claims ledger to the rules,
  claims or programme statements that enforce it and gives every page its rows (or `utility`);
  `allowed-phrases.json` registers honest negatives verbatim. `scripts/check-ledger.ts` checks both.
- **Listings** are verbatim excerpts of the contract's documentation samples; long lines scroll.
  `scripts/check-code.ts` fails unless every listing names its contract file (`data-source`) and
  shows contiguous lines of it, or is an allowlisted, labelled illustration (`data-illustrative`)
  with its exact lines; the copy button's text (`data-copy`) is checked on its own against the same
  file and the shown lines.
- **Glyphs.** `scripts/check-glyphs.ts` fails when a page shows a character the self-hosted font
  subsets do not map (`tools/fonts/coverage.txt`).
- **Publication scan.** `scripts/check-publication.ts` covers every COPY-4 category (internal paths,
  ADR, step and decision identifiers, internal hosts, IP literals, secret shapes, unpublished email
  addresses, provider and region names outside `/privacy`) in every built file, with fixtures per
  category; `../scripts/marketing-site-secret-scan.sh dist` runs Trivy's secret scanner as well.
- **Metadata.** `/.well-known/security.txt`, Open Graph tags with one shared image (`scripts/og.ts`,
  rendered in the pinned Playwright image; `npm run gates` checks it against its recorded inputs
  and SHA-256, without a browser), JSON-LD limited to Organization, WebSite and BreadcrumbList, robots.txt and the
  noindex meta, and the preview form (`method="dialog"`, so it can never send what is typed):
  `scripts/check-metadata.ts`.
- **Layout.** Every width breakpoint is a container query in rem on the body, so enlarged text moves
  the layout to its narrower arrangement as a narrower window does. The e2e layout tests check eight
  widths (320 to 1440 px) at the default size, with 200 % text and with Firefox's reader text size
  doubled, and browser zoom of 200 and 400 %. They fail on page overflow, on content clipped on
  either axis and on scrolling regions that are not named and focusable.
- **Deployment.** Local builds and CI use the placeholder origin `https://marketing-site.invalid`.
  Any preview or production deployment (MW.5) must run `npm run check:deployment` before it uploads
  `dist/`. That gate fails on a placeholder or reserved origin or contact, and while
  `securityTxt.contactApproved` in `src/config/site.ts` is false. The maintainer sets it once the
  reporting route is decided (decisions 168 and 173).
- **Rebrand.** `npm run rebrand` builds a sentinel-brand copy and fails on any old spelling in it.
- **Simulation** (MW.3). `src/sim/` is a pure TypeScript delivery engine (no DOM, network or clock;
  seeded) that runs the policy of `src/sim/policy.generated.json`. `node scripts/gen-sim-policy.ts`
  generates that file from `contract/` (the retry, transport and replay settings of the released
  `application.yml`, the state machine and error codes of `docs/openapi.yaml`, and the claims) and
  fails unless the configuration and the published claims agree; `--check` (in `npm run gates`)
  fails when the committed file differs. Figure 1's animation is the engine's run of S1,
  choreographed at build time (`src/sim/choreography.ts`); `npm run gates`
  (`scripts/check-figure.ts`) fails if the built drawing and the run disagree. `scripts/record-in-container.sh OUT_DIR scripts/record-hero.ts` records the hero.
  The backend sources the engine ports are tripwires of `contract-ref.json` (hash only), pinned in
  `src/sim/ported-sources.json`; `tools/sim-parity/generate.sh` (JDK 25 and git) regenerates the
  parity vectors of `src/sim/parity/` from the backend's own `RetryScheduler` at the tag.
- **Delivery simulator** (`/playground/`; `Simulator.astro`, `src/scripts/simulator.ts`, the model
  `src/sim/playground.ts`, `src/sim/narrate.ts` and `src/sim/event-input.ts`): the twelve scenarios
  run through the same engine, deterministic (each scenario has its seed; an action never changes the
  run before its moment), offline and without storage. Its words are in `src/content/simulator.ts`.
  The event editor takes at most 16 KiB and 32 levels of nesting, refuses what the contract refuses
  and what the engine does not compare as the backend does, and never says the live API would accept
  an event. The instrument appears only once its script runs; the page's scenario list describes
  every scenario without it. Its script loads only on `/playground/` (budget 15 KB compressed).
- **Motion** (MW.3, authorisation section 10). Every moving component follows the page's motion
  controller (`src/scripts/motion.ts`); pages with motion pass `motion` to `Base`, which shows the
  page-level "Pause animations" toggle (`<motion-control>`, `aria-pressed`) in the header and the
  phone menu. Precedence, the same for every component and tested in `e2e/motion.spec.ts`:
  1. reduced motion (read live): no autoplay, no tweening, static states, discrete steps only;
  2. the page-level pause: running animations stop and nothing autoplays; a component's own Play
     is honoured for that component and survives a hidden tab or scrolling; pausing the page again
     stops it; releasing the pause resumes what it (or a hidden tab or scrolling meanwhile)
     stopped, and a pause that suppressed a one-time autoplay uses it up;
  3. a component's own Pause: only its own Play resumes it;
  4. hidden tab and off screen: automatic pause and resume, never against 1 to 3.
  CSS animations (decoration only, never needed to reveal content: a paused one stays on its first
  keyframe) pause, and the shared `--hr-duration-*` tokens are zero, through
  `html[data-motion-paused]` (`src/styles/base.css`, `src/styles/tokens.css`). The choice lasts
  as long as the page. `/how-it-works/` shows Figure 1 statically, without its script.
- **Signature lab** (`/playground/#signature-lab`; `SignatureLab.astro`, `src/scripts/signature-lab.ts`, the
  pure check `src/scripts/signature-verify.ts`): WebCrypto verification of every published vector of the receiver
  contract, read from `contract/`; its words are in `src/content/lab.ts` and its preset values are inline code
  checked by `check-code.ts`. It stores, logs and sends nothing, and its controls appear only once its script runs.
  Its verdict settles in over the shared duration tokens, which reduced motion and the page-level pause set to
  zero; its script loads only on `/playground/` (budget 6 KB compressed).
- **Visual regression** (MW.3, decision 172; `e2e/visual.spec.ts`, baselines in `e2e/visual/`).
  `scripts/visual-in-container.sh` (`npm run visual`, and a step of the CI e2e job) compares frozen
  renders with the committed baselines in Chromium of the pinned Playwright image, always for
  linux/amd64 (the CI runner's platform; Docker emulates it on Apple silicon).
  - **Under reduced motion** (the hero's transcript opens, nothing tweens): every page in both
    themes at 1440 and 390 px; the homepage's first screen at 1280 and 1024 px and the whole
    homepage at 768 px; Figure 1 at rest, at each step and with its technical details, on desktop
    and phone; four simulator presets at their final step; the signature lab accepted and after a
    tampered body; the homepage and `/playground/` without JavaScript.
  - **With motion allowed** (what most visitors see: the transcript closed): the whole homepage at
    1440 and 390 px and Figure 1's final frame, in both themes (`home-motion-*`,
    `hero-final-motion-*`). The hero's autoplay is kept from starting through its own eligibility
    check (the test reports two logical processors), and each capture first asserts that the
    figure is at rest, its autoplay unused and its transcript closed.
  - **Determinism:** a fixed clock, device pixel ratio 1, the self-hosted fonts loaded, no running
    animation before a capture, seeded runs and discrete steps; never an in-flight frame. The
    sticky header is made static (through the CSSOM) for element captures so it is not painted
    over them.
  - **Difference policy:** a pixel counts as changed when its colour moves by more than 0.02 in
    YIQ space, and an image fails at one such pixel (`maxDiffPixels: 0`); pixelmatch leaves out
    anti-aliased pixels. Repeated runs were pixel-identical (also natively on arm64), so there is
    no allowance to absorb noise. If a CI runner's rasteriser ever differs, give the affected
    capture its own allowance, with the measured value and the reason written beside it; never
    raise the global one.
  - **Self-tests:** a 1 px change of one spacing token failed 69 of the 71 captures; a shift of 12
    in one channel of the dark accent failed 10 of 12, which Playwright's default threshold (0.2)
    let pass. A localised shape change, square controls (`--hr-radius-control` from 4 px to 0 px),
    failed all 71 captures; the smallest differences were 4 pixels (the header's controls on
    the text pages), so the 25-pixel allowance tried first would have let 31 captures pass.
  - **Known blind spot:** a change confined to anti-aliased edges can pass. With the control radius
    at 3 px instead of 4 px, only 17 of 71 captures failed (the playground, the signature lab, the
    light simulator presets and Figure 1's steps); the text pages and the homepage passed. Review
    such changes by eye.
  - **Changing a baseline:** never to make a failure pass. When a change is intended, run
    `scripts/visual-in-container.sh --update-snapshots=changed`, inspect every rewritten image
    (a failed run leaves expected, actual and diff images in `build/visual/test-results/`) and
    commit the new baselines in the same pull request, listed in its description for review. CI
    never writes baselines (`updateSnapshots: 'none'`; a missing baseline fails).
  - On macOS, pass a Linux x86-64 tree in `MARKETING_VISUAL_NODE_MODULES` (installed as the
    Commands section describes, with `--cpu=x64`).
  - Not covered yet: scroll storytelling (not built), Turnstile and the live form (MW.4), real
    dashboard screenshots (MW.7).
- **Figures** illustrate documented behaviour, are labelled "Illustrative" and are never product
  screens. The homepage shows a technical figure (Figure 4, a delivery record) where the dashboard
  capture will go in MW.7; dashboard captures are dark-first (decision 105).

## CI

Verify calls `.github/workflows/marketing-site-gates.yml` (read-only, no secrets) on every full run
and for changes to the site's copy or its shared inputs (`scripts/classify-changes.py`,
`marketing_site`), and the required `build` check needs it, except when Verify runs under Release.

## Dependency updates

The site admits no package of its own: every entry of `package-lock.json` must equal the entry
docs-site has admitted (decisions 134 and 175; `scripts/check-lock.ts`, in `npm run gates`). A
change to `docs-site/package-lock.json`, including a Dependabot update, therefore changes this lock
in the same pull request:

1. Update `docs-site/` and review the change as `docs/dependency-review.md` requires.
2. Make the same change here with the pinned Node.js and `NPM_CONFIG_USERCONFIG=/dev/null`. For a
   direct dependency, make the same `package.json` edit and run `npm install --ignore-scripts`. For
   a transitive one (a lock-only update), run `npm update --ignore-scripts <package>`. Either way the
   shared entries must end with the same version, resolved URL and integrity as docs-site's.
3. Run `npm run gates`. A failure names each entry and the version docs-site has.

A Dependabot pull request for docs-site alone fails the required `build` check on lock parity until
this lock follows; push the marketing change to the same branch. A Dependabot pull request for
`/marketing-site` alone fails in the same way until docs-site has admitted the same entries; close
it, or let it follow the docs-site update. Do not relax the check.

## Commands

Run with the pinned Node.js 26.15.0 and the user npm configuration disabled (as docs-site does):

```sh
export NPM_CONFIG_USERCONFIG=/dev/null ASTRO_TELEMETRY_DISABLED=1
npm ci --ignore-scripts
npm run build                 # dist/ and the CSP check of every page
npm run typecheck             # astro check and tsc
npm run gates                 # copy, forbidden, programme, code, glyphs, publication, metadata, ledger, links, CSP, lock, manifest
npm run rebrand               # the rebrand rehearsal (a sentinel-brand build)
npm run check:deployment      # the deploy gate: fails on a placeholder origin or contact, or an unapproved contact
npm run preview               # serves dist/ with public/_headers and gzip on http://127.0.0.1:4322/
scripts/run-in-container.sh lint test     # ESLint and the unit tests, offline, read-only (Docker)
scripts/e2e-in-container.sh               # Playwright: Chromium, Firefox, WebKit (Docker)
scripts/visual-in-container.sh            # visual regression against e2e/visual/ (Docker, linux/amd64)
scripts/lighthouse-in-container.sh        # Lighthouse self-test, then every page (Docker)
scripts/render-in-container.sh OUT_DIR    # review renders, both themes, four widths and 200 % text (Docker)
scripts/record-in-container.sh OUT_DIR    # review screen recordings (Docker)
tools/fonts/build-fonts.sh                # rebuilds the font subsets, offline second stage, reproducible (Docker)
scripts/og-in-container.sh [--check]      # renders (or checks) the Open Graph image (Docker)
../scripts/marketing-site-secret-scan.sh dist   # Trivy secret scan of the build (Docker)
../scripts/marketing-site-sbom.sh               # CycloneDX lock-file inventory (Docker)
node scripts/contrast-report.ts           # regenerates docs/contrast.md
```

The container scripts need an installed tree for Linux with glibc. On macOS install one beside the
host's tree and pass it in, as docs-site's README describes:

```sh
mkdir -p build/linux-tree && cp package.json package-lock.json .npmrc build/linux-tree/
(cd build/linux-tree && npm ci --ignore-scripts --os=linux --cpu=arm64 --libc=glibc --engine-strict=false)
export MARKETING_CONTAINER_NODE_MODULES="$PWD/build/linux-tree/node_modules"
```

ESLint's Astro plugin runs only in that offline container (the docs-site condition D-DD32 applies).
Records: `docs/dependency-review.md` (admission), `docs/contrast.md` (contrast of both themes).
