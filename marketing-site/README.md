# Marketing site

The marketing website (MW.2 of the marketing website plan): Astro static output, TypeScript strict,
plain CSS from one token file (`src/styles/tokens.css`, to be replaced by the registry's `brand/generated/tokens.css`),
vanilla custom elements, no third-party request except Cloudflare Turnstile on `/early-access/` (once the
visitor focuses the form), and the CSP `script-src 'self'; style-src 'self'; font-src 'self'` without hashes
or `unsafe-*`; only `/early-access/` also allows Turnstile's origin. Every page is `noindex`. Nothing deploys it (MW.5).

## Routes

`/`, `/how-it-works/`, `/playground/`, `/security/`, `/early-access/` (the waitlist page; every call to
action leads to `/early-access/#waitlist`; its form posts to the waitlist Worker, below),
`/design-partners/`, `/faq/`, `/privacy/` and `/terms/` (status pages, not legal documents), the
waitlist utility pages `/waitlist/check-email/`, `/confirm/` and `/manage/`, `/404`, `/robots.txt`,
`/third-party-notices.txt`, and `/llms.txt` only once indexing is on (below). Routes live in `src/config/site.ts`.

## Rules

- **Brand.** The product name, wordmark text, domain, repository, site origin and indexing flag live in
  `src/config/brand.ts` only, which `scripts/build-brand.py` generates from `brand/brand.json`
  (`brand/README.md`); `src/config/site.ts` re-exports it and holds the routes and links; the mark is the one SVG `src/assets/brand/mark.svg`,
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
- **What the pages load.** While a policy of `public/_headers` allows another host, `scripts/check-csp.ts`
  fails on the usual wordings of "nothing loads from another server", unless the same sentence names that
  host's owner as the exception (the privacy page does).
- **Glyphs.** `scripts/check-glyphs.ts` fails when a page shows a character the self-hosted font
  subsets do not map (`tools/fonts/coverage.txt`).
- **Publication scan.** `scripts/check-publication.ts` covers every COPY-4 category (internal paths,
  ADR, step and decision identifiers, internal hosts, IP literals, secret shapes, unpublished email
  addresses, provider and region names outside `/privacy`) in every built file, with fixtures per
  category; `../scripts/marketing-site-secret-scan.sh dist` runs Trivy's secret scanner as well.
- **Metadata.** `/.well-known/security.txt`, Open Graph tags with one shared image (`scripts/og.ts`,
  rendered in the pinned Playwright image; `npm run gates` checks it against its recorded inputs
  and SHA-256, without a browser), JSON-LD limited to Organization, WebSite and BreadcrumbList, robots.txt, the
  indexing state (the noindex robots meta of every page, written by `src/layouts/Base.astro` from
  `indexing.marketing`, and the `X-Robots-Tag` of the static `public/_headers` must both be present
  while the flag is off and both absent while it is on), and the preview form (`method="dialog"`,
  so it can never send what is typed): `scripts/check-metadata.ts`.
- **Layout.** Every width breakpoint is a container query in rem on the body, so enlarged text moves
  the layout to its narrower arrangement as a narrower window does. The e2e layout tests check eight
  widths (320 to 1440 px) at the default size, with 200 % text and with Firefox's reader text size
  doubled, and browser zoom of 200 and 400 %. They fail on page overflow, on content clipped on
  either axis and on scrolling regions that are not named and focusable.
- **What the e2e suite fixes** (`playwright.config.ts`). Its server sends the headers of
  `public/_headers`, with two exceptions: the CSP without `upgrade-insecure-requests` (plain HTTP), and,
  for WebKit only, no `Cross-Origin-Opener-Policy`. With that header WebKit moves the first navigation of
  every new page to another process, and now and then Playwright 1.65.2's WebKit
  cancels it and `page.goto` waits for its whole timeout on a blank page. The option is
  `--webkit-without-opener-policy` of `scripts/serve.ts`; when Playwright is upgraded, try the suite
  without it, and the axe scans that `e2e/waitlist.spec.ts` leaves out in Firefox. The hero autoplays only on a machine that draws smooth frames, so the tests of its
  playback give it a fixed core count and frame clock (`e2e/autoplay.ts`).
- **Deployment.** Local builds and CI use the placeholder origin `https://marketing-site.invalid`.
  Any preview or production deployment (MW.5) must run `npm run check:deployment` before it uploads
  `dist/`. That gate fails on a placeholder or reserved origin or contact, and while
  `securityTxt.contactApproved` in `src/config/site.ts` is false (decisions 168 and 173). It is true
  since the maintainer decided the reporting route (below).
- **Security reports** (MW-Q29, decision 490). `/security/#reporting` says how to report a
  vulnerability, as `SECURITY.md` does, and links to the repository's private vulnerability reporting
  form. The address comes from the brand registry (`external.securityReport` in `src/config/site.ts`)
  and is the only link that leaves the site: `scripts/check-links.ts` allows exactly the addresses of
  `external`. The Contact of `security.txt` is that section, so the file names no other host.
- **llms.txt** (decision MW-Q30; the llms.txt proposal v2.1 of llmstxt.org). `scripts/llms-txt.ts`
  generates the index after `astro build`: the H1 is the product name, the summary the home page's
  description, and the file lists are the primary navigation and the private-beta pages
  (`LISTED_SECTIONS`), each with its built title, meta description and URL; every other route has
  its reason in `UNLISTED_ROUTES` (the home page, and the privacy notice and terms until the MW.8
  legal text is published; the launch change lists them or records why not), and a new route fails the unit tests until it is in one of the two. The build writes
  `dist/llms.txt` only while `indexing.marketing` in `brand/brand.json` is true (MW-D22; false
  until the launch), never with the `.invalid` origin, and never while a built page or `_headers`
  still says noindex: the flag drops the noindex meta, and the launch change removes the header from
  `public/_headers` in the same commit. Nor is it written before a post-deploy check proves every
  listed URL publicly accessible: `POST_DEPLOY_CHECK` in `scripts/llms-txt.ts` stays null, and the
  build and gate refuse indexing, until MW.5 adds a deploy check that requests every URL of the
  published `llms.txt` and expects 200, and names that script there. That is a tripwire, not a
  proof: the build only requires the named script to exist and to import `parseIndex` from
  `scripts/llms-txt.ts`, and the review of the MW.5 change confirms that it requests every URL. `node scripts/llms-txt.ts --check` (in `npm run gates`) refuses an index while indexing
  is off and a missing or stale one while it is on, and validates on every build the index the
  launch would publish: the format, links only to built, listed pages on the site's origin whose
  paths name nothing internal or unpublished, the forbidden list, the publication scanner and the
  brand-host rule. A published index is also covered by `check-publication`, `check-links` and the
  Trivy secret scan; `npm run rebrand` scans the would-be index (`--preview FILE`) under the
  sentinel brand.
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
  - **Capture set** (decision 320: the whole page only where it earns its size; 82 PNG baselines,
    about 7.9 MB). Under reduced motion (the hero's transcript opens, nothing tweens):
    - the whole homepage at 1440 px in both themes, the only whole-page capture: every section's
      desktop composition, Figure 1's final frame, the signing listing and the footer;
    - the first screen of every page at 390 px and of every other page at 1440 px, in both themes;
      the homepage's first screen at 1280, 1024 and 768 px in the dark theme (layout does not
      depend on the theme);
    - the header with the current page marked (1440 px) and the open menu and the footer at 390 px,
      in both themes; on the homepage at 390 px, the signing listing's code tabs and Figure 4;
    - Figure 1 at each step (its stage and controls) and with its technical details, and its narrow
      composition at 390 px; the first chapter of `/how-it-works/` beside its "On this page" index;
    - on `/playground/`: the scenario list (its heading and first three items); the simulator, one
      scenario per family of the twelve at its final step: mixed outcomes (both themes; also at
      390 px), retry exhaustion, an idempotency conflict and a replay that fails again; Figure 3
      (the retry timeline) in both themes and at 390 px; the signature-lab section accepted (the
      whole section with the known-answer vectors and the OpenSSL listing in the dark theme, the
      lab's check panel in the light theme and at 390 px) and rejected after a tampered body;
    - the waitlist form at rest at 390 px.
  - **With motion allowed** (what most visitors see): Figure 1 at rest with its transcript closed,
    at 1440 and 390 px in both themes (`hero-motion-*`); the rest of the homepage is the same as
    under reduced motion, shifted by the transcript's height. The hero's autoplay is kept from
    starting through its own eligibility check (the test reports two logical processors), and each
    capture first asserts that the figure is at rest, its autoplay unused and its transcript closed.
  - **Without JavaScript** (dark, 1440 px): the parts that render differently, the header (no
    theme control), Figure 1's static figure, the signing samples stacked instead of tabs (down to
    the second) and the lab's static method.
  - **Design tokens** (`tokens-dark.json`, `tokens-light.json`): every `--hr-*` custom property the
    style sheets define on `:root`, with its computed value in each theme, and the computed colour,
    border, radius and type of the main roles (page, header, navigation, hero text, buttons,
    Figure 1, section heading and lead, listing, footer). The comparison is exact, so it catches
    what a screenshot at threshold 0.02 can miss: a small colour shift, an anti-aliased radius
    change, or a role moved to another token. The "system" theme must resolve exactly as the
    explicit theme it follows, and `tokens-motion.json` holds the durations and easings with motion
    allowed (under reduced motion they read 0 s).
  - **Determinism:** a fixed clock, device pixel ratio 1, the self-hosted fonts loaded, no running
    animation before a capture, seeded runs and discrete steps; never an in-flight frame. The waitlist
    form's country list and end dates are replaced by samples, so a change of them changes no baseline. The
    sticky header is made static (through the CSSOM) for element captures so it is not painted
    over them. Two consecutive comparison runs of the committed set passed with no differing pixel.
  - **Difference policy:** a pixel counts as changed when its colour moves by more than 0.02 in
    YIQ space, and an image fails at one such pixel (`maxDiffPixels: 0`); pixelmatch leaves out
    anti-aliased pixels. Repeated runs were pixel-identical (the first set also natively on arm64),
    so there is no general allowance to absorb noise. If a CI runner's rasteriser differs, give the
    affected capture its own allowance, with the measured value and the reason written beside it;
    never raise the global one. One has it: the first screen of `/early-access/` at 1440 px allows 2
    pixels, because the corners of the form's card differed by 1 on some runners (2026-12-28). The
    token snapshots allow no difference at all.
  - **Self-tests** (on the committed set, decision rows 315 and 316): square controls
    (`--hr-radius-control` from 4 px to 0 px) failed 71 of the 82 screenshots, with differences from
    4 pixels (the header captures); the 11 that passed show no control (the footers, Figure 3,
    Figure 4, the scenario list, the first `/how-it-works/` chapter and the no-JavaScript figure,
    samples and lab). A radius of 3 px failed only 11 screenshots (Figure 1's steps, the open dark
    menu, the lab with JavaScript and the light simulator capture). Both token snapshots failed on
    both. A secondary-text colour 4 lower in each channel in the dark theme (`#bdb8ac` to `#b9b4a8`)
    passed all 82 screenshots and failed the dark token snapshot. A layout change outside the
    tokens, the hero category's margin from `--hr-space-4` to `--hr-space-3`, failed 12 screenshots
    (every homepage capture that shows the hero's text, the open menus and, by 1 pixel, Figure 1 at
    390 px) and no token check. A light value changed only in the "system" block failed only the
    system-theme check, and `--hr-duration-base` at 210 ms instead of 200 ms only the motion-token
    snapshot. On the first, larger capture set (decision 297), Playwright's default threshold of 0.2
    let a shift of 12 in one channel of the dark accent pass; at 0.02 it failed.
  - **Blind spots:** review these by eye.
    - Below the first screen, the pages other than the homepage are pixel-checked only in the
      sections listed above: the later chapters of `/how-it-works/`, the sections of `/security/`,
      the FAQ answers, the privacy and terms text and the playground's later scenario items rely
      on the same components in other captures, the token snapshots and the e2e reflow, axe and
      copy gates. So do the homepage's sections at 390 and 768 px other than those listed.
    - A change confined to anti-aliased edges, or a colour shift under the threshold (about 5 per
      channel on a grey), passes the screenshots. Through a token or a pinned role the token
      snapshots catch it; a literal value in a component, or another element moved to a nearby
      token, is not caught.
    - Interaction states (hover, focus, pressed), open FAQ items, the other code tabs, the other
      scenarios and intermediate simulator steps, the lab's other edits, the light theme of the
      detail layer, of the other scenario families and of the rejected lab, and the no-JavaScript
      parts in the light theme or at 390 px have no baseline; the e2e suite checks their
      behaviour, not their pixels.
    - Words are the copy gates' job.
  - **Changing a baseline:** never to make a failure pass. When a change is intended, run
    `scripts/visual-in-container.sh --update-snapshots=changed`, inspect every rewritten image or
    token snapshot (a failed run leaves expected, actual and diff files in
    `build/visual/test-results/`) and commit the new baselines in the same pull request, listed in
    its description for review. CI never writes baselines (`updateSnapshots: 'none'`; a missing
    baseline fails). Keep the set small: prefer an element or first-screen capture to a new whole
    page.
  - On macOS, pass a Linux x86-64 tree in `MARKETING_VISUAL_NODE_MODULES` (installed as the
    Commands section describes, with `--cpu=x64`).
  - Not covered yet: scroll storytelling (not built), Turnstile and the live form (MW.4), and the
    dashboard section, which is switched off (below) and has no baseline until its captures are published.
- **Figures** illustrate documented behaviour, are labelled "Illustrative" and are never product
  screens. The homepage's Figure 4 is a technical figure of a delivery record, not a capture.

## Dashboard screenshots

The homepage has a section with real captures of the dashboard ("A dashboard for the people who run
it."), **switched off** by the one flag of `src/config/screenshots.ts`, because the captures show the
product name and the name is not final. While it is off, the build leaves the section out completely
(`astro.config.mjs` puts an empty component in its place), so the site is byte for byte the one without it.

**Capture.** From the repository root, with Docker, a JDK's `keytool`, the four images and the
documentation site's installed tree (`docs-site/README.md`, "Scripted quickstart", names the options):

```sh
python3 scripts/verify-docs-quickstart.py --screenshots-only --screenshot-set marketing
```

It is the documentation tour's command with a second set: the same stack, synthetic organization, frozen
clock and image reduction. It adds deliveries that the product itself retries, dead-letters and replays
on its default schedule, so a run takes about four minutes. SQL then moves the times to the frozen day,
and inserts the API keys and the audit log's rows; do not place the audit log before the console itself
makes its rows. `screenshots/captures.json` lists the
screens. Each is captured in both themes, at 1440 x 900 and 390 x 844, at 2x and reduced to 1x (64
colours, at most 200 KB; the largest is about 95 KB). Nothing is masked: the run stops when a page holds
a value of a real one's shape (`docs-site/e2e-quickstart/synthetic.ts`). The images and `manifest.json`
go to `build/screenshots/`, which is never committed.

**Never fabricated.** The manifest records each image's screen, theme, viewport, size, SHA-256 and the
measured places of the callouts' elements, the browser, the commit, the release and a hash of what the
dashboard shows of the brand registry (its name module and design tokens). The build stops, and
`scripts/check-screenshots.ts` fails, when an image is missing, edited, unknown or stale, when a desktop
capture lacks a callout's element, when a page's title names another product, or when the name or the
tokens changed since: capture again, or switch the
section off. The gate also refuses a capture of an unreleased dashboard: the release is recorded only when
the dashboard's and the backend's sources equal the newest release tag and both images carry this
checkout's commit (build them with `--build-arg VCS_REF="$(git rev-parse HEAD)"`). Captions are generated from the manifest.

**Tests.** `npm run screenshots:test` builds a copy with the switch on and striped fixture images, runs
every gate on it and proves that an edited image and another brand do not build.
`scripts/e2e-in-container.sh --config playwright.screenshots.config.ts` then checks that copy in the
three browsers. To look at a real run, use `node scripts/screenshots-test.ts --captures build/screenshots`
and `node scripts/serve.ts --dist build/screenshots-on/marketing-site/dist`.

**Drift.** The workflow "Marketing screenshots" (started by hand; not a required check) captures again,
uploads the images and fails when a screen's content, the name or the tokens changed. It compares the
page outlines without identifiers and numbers, since those differ on every run; pixels are for a person.

**Publishing** (after the name is final), in one reviewed pull request:

1. On a checkout of the release, capture and look at every image.
2. Copy `manifest.json` and the images of the screens in `src/content/console-tour.ts` to
   `screenshots/`. The other captures may stay out: only placed images are checked and published.
3. Compare each alt text and callout with its image, and set the flag to true.
4. Update the first test of `test/screenshots.test.ts` and the homepage's visual baselines.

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
it, or let it follow the docs-site update. Do not relax the check. The `overrides`
of `package.json` follow the same rule: they equal docs-site's.

## Commands

Run with the pinned Node.js 26.15.1 and the user npm configuration disabled (as docs-site does):

```sh
export NPM_CONFIG_USERCONFIG=/dev/null ASTRO_TELEMETRY_DISABLED=1
npm ci --ignore-scripts
npm run build                 # dist/ (llms.txt only while indexing is on) and the CSP check of every page
npm run typecheck             # astro check and tsc
npm run gates                 # copy, forbidden, programme, code, glyphs, llms.txt, publication, metadata, ledger, links, CSP, lock, manifest, secrets
npm run screenshots:test      # the build with the dashboard screenshots switched on (fixture images)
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

## Waitlist Worker (MW.4)

The waitlist API (`/api/v1/waitlist/*`, contract `worker/openapi.yaml`) is a Cloudflare Worker in
`worker/` with D1 (`worker/migrations/`, reviewed snapshot `worker/schema.snapshot.sql`), following
ADR-042 and plan Section 11. It runs locally only: `wrangler dev --local` on workerd and local D1, no
account, login or API call. MW.5 adds the preview and production configuration and the deploy
("Preview deployment (MW.5)" below).

- **No runtime npm dependency.** The Worker uses Web APIs only (WebCrypto, Streams); the bundle check
  rejects any npm module and a gzip size above 50 KB. Wrangler, workerd and Miniflare come from the
  separate tree in `deploy/` (its own lock, `npm ci --ignore-scripts`; every entry must equal the entry
  `docs-site/deploy/` admitted, `scripts/check-lock.ts`; records in `docs/dependency-review.md`).
- **Data.** Addresses are stored only as AES-256-GCM ciphertext bound to their row (AAD) and as keyed
  HMAC hashes; key rings are JSON objects of versioned keys (`dev-`, `prev-`, `prod-` prefixes) with a
  current `*_KEY_ID`. Retention periods are vars (`wrangler.local.json`); the daily cron deletes what
  has ended, so an unsubscribed entry (1 day) is gone in less than two. Mail goes through an outbox to a `MailTransport`: the capture transport on the preview and
  locally, Resend's HTTPS API on production ("Real mail (MW.6)" below).
- **Copy.** The consent text, the statement of the form's required box and the mail templates are versioned in
  `legal/` and generated into `worker/src/legal.generated.ts` (`node scripts/gen-waitlist-legal.ts`, checked by
  `npm run gates`). The current ones are placeholders; the maintainer accepts the final texts in MW.8.
- **Design-partner choice.** The box on `/confirm/` always starts empty, because the page does not know an
  earlier choice. A ticked box records the interest; an empty one changes nothing: the page leaves the
  field out, and the Worker treats `false` like an absent field. The `follow_up_saved` consent event
  records the purposes that hold after saving. When the form is sent again before the confirmation, the
  latest form that queued a confirmation mail decides. `/manage/` takes back this choice alone, with the optional
  answers ("Stop design-partner contact"); the entry stays, and a restore cannot bring the choice back
  (`worker/src/choices.ts`).
- **Countries.** `src/config/waitlist-countries.json` lists whose sign-ups are taken, and what an unknown
  country gets. It is the one place to change: the page, the build (`scripts/check-countries.ts`), the Worker and the tests
  follow it. The Worker checks the first submission only and stores nothing of a refused one
  (`worker/src/country.ts`). It is no proof: a VPN gets around it, and a traveller can be refused. On the preview
  and locally (`COUNTRY_TEST_HEADER=on`) the header `X-Waitlist-Test-Country` names a country for a test;
  production refuses the setting.
- **End.** `src/config/waitlist-end.json` holds the last sign-up and the day by which everything is deleted; the
  page, the build and the Worker (`worker/src/end.ts`) follow it. Afterwards sign-ups get 410, no mail leaves,
  the daily cleanup empties every table that knows a person (never while an entry contradicts the dates), and links are
  answered also without the database. The
  preview and local Workers never end by themselves (`END_TEST_HEADER=on`): a request names a time in
  `X-Waitlist-Test-Time`. No test depends on the day it runs. What is deleted by hand:
  `docs/runbooks/marketing-waitlist-shutdown.md`.
- **Challenge.** Turnstile sits behind a `ChallengeVerifier`; locally a stub verifier accepts
  `stub-pass-*` tokens and is refused in production. The challenge script loads only after the reader
  focuses the form, and only `/early-access/` has it in its CSP (`public/_headers`).
- **Brand.** The sender and production origin come from `brand/brand.json` through the
  generated `src/config/brand.ts`.

```sh
node --test "worker/test/**/*.test.ts"               # the Worker suite on node:sqlite (inside npm test)
(cd deploy && npm ci --ignore-scripts)                # the Wrangler tree (Linux glibc tree on macOS: MARKETING_DEPLOY_NODE_MODULES)
scripts/worker-integration-in-container.sh           # workerd: migrations, bundle, routes, round trip, tools, cron, restore (Docker)
node tools/waitlist-status.ts --keys FILE             # maintainer tools: status, send, erase, revoke, export, restore,
node tools/waitlist-preview-roundtrip.ts --keys FILE --origin URL   # and the capture round trip
```

The tools refuse a keys file inside the work tree and never print a key, token or address.

## Real mail (MW.6): built, not in use

Production sends through Resend (`worker/src/resend.ts`; ADR-042, amendment of 2026-12-27). Nothing is set
up: no account, no domain, no DNS record, no mail sent. The operator's list is in
`docs/runbooks/marketing-waitlist-secrets.md`, "Set up real mail".

| Setting | Kind | Value |
|---|---|---|
| `MAIL_TRANSPORT` | var | `capture` on the preview and locally, `resend` on production; anything else is refused |
| `BUDGET_SEND_24_HOURS` | var | mails in 24 hours, rolling: 20, which is also the most with real mail |
| `BUDGET_SEND_31_DAYS` | var | mails in 31 days, rolling: 500; at most 1,000 with real mail |
| `BUDGET_PREFIX_MAIL_DAY` | var | confirmation mails for one network in a day: 5 on production (at most a quarter of the daily budget), 30 elsewhere |
| `SEND_CONFIRM_RESERVED_PERCENT` | var | the share of both that only confirmation mail may use: 25 |
| `RESEND_API_KEY`, `PROVIDER_EVENTS_KEY` | secret | the provider's API key and its webhook's signing secret; production only |
| `MAIL_SENDER_NAME`, `MAIL_POSTAL_ADDRESS`, `MAIL_REPLY_TO` | secret | who sends the mail, that sender's postal address, and where answers go; production only, no default |
| `RESEND_BASE_URL` | var | only for a local Worker with a fake provider on `http://127.0.0.1:<port>`; refused elsewhere |

- **Failures.** A refused mail fails; an unknown outcome is tried again with the same idempotency key; a
  refusal of every mail (rate, quota, credentials) stops the outbox until the provider's `Retry-After`.
  A mail waits at most 36 hours (confirmation) or 14 days (update) for its first call. After it the outbox
  tries for 23 hours at most, and never past that waiting time. In the day after an outage up to twice the daily budget can leave.
  The cron's log line counts each (`sent`, `retry`, `failed`, `deferred`, `held_rate`, `held_quota`,
  `held_credentials`).
- **Bounces and complaints.** `POST /api/v1/provider-events` takes the provider's signed events and
  suppresses the address; it answers 404 where no provider is configured.
- **DNS.** `node tools/waitlist-mail-dns.ts --domain DOMAIN --records FILE` checks the records mail needs;
  with `--resolve` it asks the public DNS instead.
- **Tests.** `worker/test/resend.test.ts` and `provider-events.test.ts` on Node.js, and the workerd suite
  with `scripts/lib/fake-mail-provider.ts` on loopback. No test can reach the real provider.

## Preview deployment (MW.5)

`.github/workflows/marketing-deploy.yml` (dispatch on `main` only) deploys the site and the Worker to
the preview Worker `marketing-preview` on `workers.dev`, with its own D1 database `waitlist-preview`,
test data only (`example.com` addresses), the capture transport and Cloudflare's Turnstile test keys.
A preview build (the deploy sets `MARKETING_SITE_ORIGIN`) shows the "Preview: working name, not for
distribution" banner on every page (MW-D23).
The production Worker does not exist yet: the build refuses a production configuration until the site has
its own domain, its own Turnstile widget and the final
texts, accepted by the maintainer.
Runbooks: `docs/runbooks/marketing-deploy-rollback.md`, `marketing-waitlist-secrets.md`,
`marketing-waitlist-restore.md`, `marketing-waitlist-production.md`.

- **Configuration.** `worker/wrangler.template.json` is the reviewed template; `scripts/wrangler-config.ts`
  renders one environment and refuses any key outside its allowlist, a preview bound to another
  database, production with `workers_dev` or `preview_urls`, `prev-` keys or a test credential on
  production, invocation logs, secrets in vars and anything the Worker's own configuration check
  refuses. No account id, database id or `workers.dev` subdomain is committed: the deploy fills the
  database id from the `marketing-prod` environment, and the preview origin is the repository variable
  `MARKETING_PREVIEW_ORIGIN`.
- **Artefact.** `scripts/deploy-artefact.ts` packs the built site, the Worker bundle and the rendered
  configurations into one deterministic tar with its SHA-256; `scripts/scan-deploy-output.ts` scans it,
  every check log and, at the end of the run, every artefact, job output and job log for token shapes,
  key rings and credentials.
- **Checks.** `scripts/check-deployment.ts` (in the pinned Playwright image,
  `scripts/check-deployment-in-container.sh`) checks every route's status and exact headers and CSP,
  `noindex`, no `Set-Cookie`, the health with `schemaCurrent`, the key-version prefix and the capture
  ring, an `example.com` submission with Turnstile's dummy token on the preview, the country rule, and zero CSP
  violations with the real Turnstile in Chromium.
- **Schema and rollback.** Migration 0002 adds `schema_version.min_code_level` (a contract migration
  raises it, so older code refuses the schema instead of running against it) and the restore lock
  (a failed reconciliation keeps the Worker closed). No workflow job runs D1; the maintainer applies
  migrations (preview first) and production rolls back automatically only to a version that answered
  healthy against the applied schema just before the deploy.
- **Maintainer tools.** `tools/waitlist-keygen.ts` writes the `prev-` or `prod-` key rings to 0600 files outside
  the work tree; `tools/waitlist-d1-verify.ts` checks the two D1 behaviours the tools depend on;
  `tools/waitlist-restore-drill.ts` seeds, withdraws and verifies the restore rehearsal's test data.
  With `--remote` alone, every tool is refused for any database but `waitlist-preview` with the id in
  `MARKETING_PREVIEW_D1_DATABASE_ID`.
- **The tools on production (MW.6): built, closed.** `--environment production --remote` opens the database
  `waitlist` with the id in `MARKETING_PRODUCTION_D1_DATABASE_ID` and `prod-` keys, once the site has its
  domain, texts and widget; every remote use first asks Cloudflare which database the id is. Everything that changes or exports data is a dry run until `--execute` and a
  phrase typed at the terminal (`tools/waitlist/approval.ts`). The round trip and the restore drill refuse
  production. The tests run the tools in a copy of the site with a stand-in for Wrangler
  (`test/production-site.ts`). Runbook: `docs/runbooks/marketing-waitlist-production.md`.

```sh
node scripts/wrangler-config.ts --environment preview --out FILE --site-origin URL   # render (deploy form)
node scripts/deploy-artefact.ts build --out build/deploy --preview-origin URL        # after npm run build
node scripts/scan-deploy-output.ts build/deploy                                     # no token, key or credential
node tools/waitlist-d1-verify.ts --config FILE --persist-to DIR                     # D1 behaviour (local; --remote: the preview)
```
