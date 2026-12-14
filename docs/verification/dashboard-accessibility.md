# Dashboard accessibility and hardening (step F.9): verification record

Step F.9 of [`docs/FRONTEND_PLAN.md`](../FRONTEND_PLAN.md) checks the dashboard against WCAG 2.2 AA
on every route, locks in regression tests for the security headers and for accessibility, and adds
the session-expiry warning. This record follows
[`docs/VERIFICATION_POLICY.md`](../VERIFICATION_POLICY.md): every result names the command or test
that produced it, against the commit below, and everything that did not run is listed under
[NOT VERIFIED](#11-not-verified). It is not a conformance claim: the design's checklist
([`docs/design/dashboard.md`](../design/dashboard.md), section G) is the list of items, and each is
marked passed with its test or accepted as a gap with an owner and a date. A formal third-party
audit is out of scope (plan decision Q-F12). The record covers the step after its three independent
reviews (session and idle security, accessibility, tests and documentation; no Blocker or High) and
after the external review of its pull request (#73), whose findings were fixed as new commits, as
was a defect reported after that review (a confirmation dialog's late close event in Chromium); a
second (Firefox's content-process crash during a live route scan in CI) is mitigated, its
confirmation by CI runs pending. An independent review of those fix commits found more, which were
fixed as new commits too (section 10), among them the same Firefox crash on main, now mitigated
for every spec. The coordinator rebased the
branch onto F.7 with its CodeRabbit fixes and then onto the head of F.7's pull request (#71), which
contains main; every slow check below ran on the resulting tree. The pull request's own local runs
before these fixes are recorded in [`pr-73-dashboard-accessibility.md`](pr-73-dashboard-accessibility.md).

## 1. Record

| Field | Value |
|---|---|
| Step | F.9 of [`FRONTEND_PLAN.md`](../FRONTEND_PLAN.md), branch `feature/dashboard-f9`, on the head of F.7's pull request #71 (F.7 with its review fixes, which contains main) |
| Commit verified | The F.9 tree described here, named by its content and not by hash (the commits are applied again onto the pull request's head, which changes their hashes): the 45 F.9 commits on #71's head; then the pull request's own record of its local runs, which was the pull request's head before any fix; then the 15 fix commits of the #73 review and the two later defects; then the 11 commits of the independent review of those fixes, two of them for defects that this run's first two attempts found (section 9). The commit that records this run changes documentation only (this file, `pr-73-dashboard-accessibility.md`, `docs/architecture.md`, the plan's F.9 record); every command below ran on the tree before it |
| Date | 2026-12-10 (UTC) |
| Environment | macOS 27.2.1 (Darwin 27.2.0, arm64); Docker Engine 29.9.3 (Docker Desktop); Python 3.14.7; OpenJDK 25.0.2 (Homebrew build) and Gradle 9.9.3 (the committed Wrapper) for the host `bootJar`; Node.js 26.13.0 and npm 11.20.0 in the pinned `node:26.13.0-alpine3.24` image for the frontend checks; host Node.js 24.12.0 for the audit gate and `npm audit signatures`; Playwright 1.65.2 in `mcr.microsoft.com/playwright:v1.65.2-noble@sha256:d25b33f3d4d72b7cdc149823ebe8ced8df5d9cd2ceb543cfc92e1bfac071d2e5` (the image `scripts/verify-dashboard-e2e.py` pins), Chromium and Firefox; axe-core 4.14.1 through `@axe-core/playwright` |
| Images | Built locally from the verified tree as in F.4 to F.7, tag `:f9`: the backend's runtime stage around a host `bootJar` (a local substitute for `docker build backend`, which cannot download Gradle dependencies through this workstation's TLS-intercepting proxy), PostgreSQL from `deploy/postgres`, Keycloak from `deploy/keycloak`, the dashboard through the F.4 local substitute of `frontend/Dockerfile` (offline npm cache, no `apk upgrade`) |
| CI run | None for this tree: this work pushes nothing (pushing needs the maintainer's authorization). The pull request's CI run 48558675283, on the tree before these fixes, failed only Firefox's every-route scan with the page crash of section 4, and main's CI run 48557313244 only a live Firefox scan of `operations-accessibility.spec.ts` with the same crash |



## 2. Commands and results

The frontend commands ran in the pinned Node.js image without network (`--network none`), with
`NPM_CONFIG_USERCONFIG=/dev/null` and the worktree mounted; the other commands ran from the
repository root unless a directory is named.

| Command | Exit | Result |
|---|---|---|
| `npm ls --all` (frontend, Node.js image) | 0 | 932 lines, no missing, invalid or extraneous package |
| `npm run lint` (frontend, Node.js image) | 0 | ESLint with `--max-warnings=0`: no finding |
| `npm run typecheck` (frontend, Node.js image) | 0 | `tsc --noEmit`: no error |
| `npm test` (frontend, Node.js image) | 0 | 912 tests in 143 suites, 912 passed, 0 failed, 0 cancelled, 0 skipped, 0 todo |
| `npm run build` (frontend, Node.js image) | 0 | Next.js 16.5.0 production build, compiled successfully |
| `npm run test:standalone` (frontend, Node.js image, after the build) | 0 | 12 tests in 2 suites, 12 passed, 0 failed, 0 skipped (the reviews added the aged session's page render and extension, the Server Action answer's headers and the 500 page's headers; the review of the fixes made the aged session's extension prove its own touch) |
| `node scripts/audit-gate.mjs` (frontend, host) | not run again | On the tree before the review of the fix commits, whose `package.json` and `package-lock.json` this tree keeps unchanged: npm audit: 0 info, 0 low, 0 moderate, 0 high, 0 critical; 0 HIGH/CRITICAL findings without a valid exception, 0 exception problems |
| `npm audit signatures --registry=https://registry.npmjs.org/` (frontend, host) | not run again | On the tree before the review of the fix commits, with the same lock file: 386 packages with verified registry signatures, 99 with verified attestations |
| `python3 scripts/check-frontend.py --require-installed` | 0 | 0 frontend supply-chain violations; F.9 changes neither `package.json` nor `package-lock.json`, and every `resolved` URL of the lock file starts with `https://registry.npmjs.org/` |
| `python3 scripts/verify-dashboard-e2e.py --image hookrelay-review:f9 --postgres-image hookrelay-postgres:f9 --keycloak-image hookrelay-keycloak:f9 --frontend-image hookrelay-frontend:f9 --report-dir frontend/build/reports/playwright` | 0 | The run on the tree described here, after two failed runs on the same batch, each of whose causes was fixed in its own commit (section 9). Main phase: 101 tests in each browser, JUnit 202 tests, 0 failures, 0 errors, 0 skipped; backend-401 phase: 1 test in each browser, JUnit 2 tests, 0 failures, 0 errors, 0 skipped; 118 axe scans in Chromium and 118 in Firefox, every Firefox scan a copy (section 4), each with an empty violation list (no violation of any impact); 16 of them with one incomplete check each: the open organization switcher, the deliveries filters and the drawer at 375 px in both browsers, and in Firefox's copies also the drawer at 375 px on a project page, a time's tooltip at 320 px and eight dialogs (the members role-change and leave dialogs, two revoke dialogs, the endpoint's disable, rotate and delete dialogs and the replay dialog), which a copy shows in the flow over the page and whose contrast is measured separately; 30 dialog-contrast measurements (15 per browser), each with no violation and nothing incomplete; none of the 210 secrets the tests created was in any of the 17 log captures, as written or encoded; no JWS-shaped string in the run's output or either JUnit report |
| `python3 scripts/verify-compose-prod.py --live --image hookrelay-review:f9 --postgres-image hookrelay-postgres:f9 --keycloak-image hookrelay-keycloak:f9 --frontend-image hookrelay-frontend:f9` | not run again | On the tree before the review of the fix commits, with that tree's images: 27 of 27 static rules and 29 of 29 live assertions passed with the same images, among them `live-dashboard-edge`, `live-frontend-hardening` and `live-no-secrets-in-logs`; `Production topology live smoke passed.` |
| `python3 -m unittest discover -s scripts -p 'test_*.py'` | 0 | 927 tests, `OK` (`test_verify_dashboard_e2e.py` expects 101 and 1 tests per browser and the counts in `frontend/README.md` and `docs/architecture.md`); run again after the record commit, with the same result |
| `python3 scripts/check-<name>.py` for every check except `check-frontend-sbom.py` and `check-beta-host.py`: `check-azure-host`, `check-config-hygiene`, `check-dependency-records`, `check-docs-placeholders`, `check-frontend`, `check-image-pins`, `check-keycloak-realm`, `check-runbooks`, `check-stack-versions`, `check-suppression-expiry`, `check-test-shards` | 0 | every check passed; `check-docs-placeholders.py`: 0 documentation findings (run again after the record commit) |

**Follow-up of 2026-12-11 (the skip link's Tab while the page loads, the idle tests' answer
rewriting, and the independent review of those fixes).** Run on that branch's tree, with images
built from it as above (the backend and dashboard images by the same local substitutes). The
frontend commands ran in the pinned `node:26.15.0-alpine3.24` image without network.

| Command | Exit | Result |
|---|---|---|
| `npm run lint`, `npm run typecheck` (frontend, Node.js image) | 0 | no finding, no error |
| `npm test` (frontend, Node.js image) | 0 | 939 tests in 146 suites, 939 passed, 0 failed, 0 skipped; `AppShell/pending-content.ts` 100 % lines, branches and functions |
| `python3 -m unittest scripts.test_verify_dashboard_e2e` | 0 | 53 tests, `OK` (103 and 1 tests per browser) |
| `python3 scripts/verify-dashboard-e2e.py --check-shards` | 0 | 15 spec files, 103 main and 1 backend-401 tests, each in exactly one of 2 shards |
| `python3 scripts/verify-dashboard-e2e.py` (both browsers) | 1 | Not a test failure: the Docker daemon apparently restarted during the run (indirect evidence: other services' long-running containers restarted at the same time) and killed the Playwright container (exit 137) after 103 Chromium and 80 Firefox main-phase tests had passed, none failed; the harness removed the stack |
| `python3 scripts/verify-dashboard-e2e.py --project firefox` | 0 | main phase 103 tests, backend-401 phase 1, 0 failures, errors or skips; no created secret in any of the 17 log captures |
| `python3 scripts/verify-dashboard-e2e.py --project chromium` | 0 | main phase 103 tests, backend-401 phase 1, 0 failures, errors or skips; no created secret in any of the 17 log captures |
| Second independent review, focused `keyboard.spec.ts` and `idle.spec.ts` runs (both browsers; the reviewer's runs) | 1, 1, 0 | Red before the fix: with the Tab handler a no-op, the deterministic skeleton test failed at its first `expect(main).toBeFocused()` (focus not on `main`) in both browsers, and with `pageshow` resuming on every event the bfcache test failed with a fourth read. With `HOLD_LIMIT_MS = 5_000` the skeleton test failed at the 1 s limit (`expect(footerLink).toBeFocused()`). Unmutated: 54 of 54 passed |

Before the review, the same tree without its fixes passed the whole suite in both browsers in one
run (102 main and 1 backend-401 tests per browser). The red runs of the skip-link test were made
with a focused copy of the suite holding only that test: the 30-round loop failed on an image of
main in Firefox, with one round on the footer, and passed on the fixed image in both browsers.
Not run for this follow-up: `verify-compose-prod.py --live`, the npm audit gate, and image or
dependency scans.

Unit mutation runs (cheap red-green checks of the review fixes, the source restored after each):
removing `IdleMonitor`'s epoch check of an extension's answer failed
`givenExtendInFlightAtWake_whenStaleExtendAnswersInsideWindow_thenDiscarded` and the watchdog test;
removing the epoch check of a failed read failed
`givenReadInFlightAtWake_whenStaleReadFails_thenDialogStaysClosed`; keeping the countdown on resume
failed `givenArmedCountdown_whenWatchdogWakes_thenCountdownStopped`; removing the watchdog's late-tick
condition failed `givenBothClocksCountedThroughSleep_whenWatchdogTicksLate_thenWake`; binding the
countdown to `Date.now()` in `browserClocks` failed both browser-clock tests; recalculating the
minutes on every answer failed `givenWarningShown_whenMinutesPass_thenTextNotUpdatedLive`; removing the
automatic retry failed five tests; a tie between the deadlines going to the idle limit failed
`givenIdleAndAbsoluteDeadlinesEqual_whenDeadlineRead_thenAbsoluteLimit`; and skipping the extension's
verification failed three tests of `test/idle-deadline.test.ts`, among them
`givenAccessTokenDue_whenExtended_thenSessionVerifiedWithARefreshGrant`. The heading-level source test
failed on the API keys page before its fix.

The fixes of the #73 review were checked the same way: without the silent retry of a failed
warning-time read, 2 tests of `test/idle-session.test.ts` failed; with the old two-minute backoff
cap, 1; without the retry of a failed read after a wake, 3; with an `online` handler that does
nothing, 1; without the measurement after the font swap, 1 test of `test/truncation.test.ts`; a
page template added to the app tree without an `everyRoute` entry failed `test/route-coverage.test.ts`;
and with a close rule that ignores whether the dialog is shown again, 2 tests of
`test/confirm-dialog-close.test.ts`. Two browser probes against the built standalone server (fake
OIDC and console, outside the suite) showed the defects and their fixes in both engines: with the
`autofocus` attribute suppressed, focus passed through "Sign out" before "Stay signed in" when the
warning opened, and never with it; and before the close-event fix, five rounds of Escape and at once
Enter on a removal dialog left it closed every time in Chromium (Firefox kept it open), while after
the fix both browsers kept it open in all five.

So were the fixes of the independent review of those commits. Tooltips: placing from an empty box
failed 2 of the 7 tests of `test/tooltip-placement.test.ts`, no placement when the box changes
failed 2, and the old placement (both) 3. ConfirmDialog: swapping the close rule's two arguments in
`handleDialogClose` failed the browser-close test, ignoring whether the dialog is shown again the
stale-close test, the earlier rule 3 tests, and a ConfirmDialog.tsx that passes the arguments the
other way round the source test. The idle warning: without the `online` listener 1 test of
`test/idle-warning-wiring.test.ts` failed, without the close handling 4, without the dialog shown
again during the extension 2, without the stale-close check 1, judging a close by the view instead
of the dialog the component showed the rendered-but-not-yet-shown test, and an IdleWarning.tsx
without `onClose` the source test; in `test/idle-session.test.ts`, removing the silent retry's
20-second margin, the `#failing` reset of an answer, and a retry cap of the whole warning window
each failed exactly its new test. The e2e guards: a spec that constructs axe itself, a Firefox
scan of the live document and an empty copy-project set each failed one test of
`test/e2e-axe-guard.test.ts`, and the idle test's old focus recorder failed the leak guard. On the
build, with `extendIdleDeadline`'s touch skipped, the aged-session standalone check failed (the
extension's answer stayed where the read before it found the deadline).

## 3. Checklist results (design section G, plan F.9 H)

"Both browsers" means the Chromium and Firefox projects of the e2e suite in the run of section 2.
axe runs the rules tagged `wcag2a`, `wcag2aa`, `wcag21a`, `wcag21aa` and `wcag22aa`
(`e2e/support.ts`, `AXE_TAGS`) and fails a test on any serious or critical violation. Every scan
also checks the headings (exactly one visible h1 outside dialogs, no skipped level), and a scan
with an open dialog also measures the dialog's colour contrast (section 4).

| Item | Result | Evidence |
|---|---|---|
| Skip link | Passed | `keyboard.spec.ts` `givenKeyboardOnly_whenCreatingTheFirstOrganization_thenSucceeds`: the first Tab focuses "Skip to main content", it is in the viewport, Enter moves focus to `main` and the next Tab lands on the page's first field; axe `bypass` (wcag2a) on every route in both browsers. **2026-12-11:** the maintainer's Firefox run found the Tab right after the skip link on the footer in about one fresh load in twelve, while the page was still behind its loading skeleton; fixed (design D.1), with `givenPageBehindItsLoadingSkeleton_whenSkipLinkActivatedAndTabPressed_thenTabWaitsForThePageOrItsTimeLimit` (the wait, a second Tab, a header before the skeleton, the 1 s limit) and `givenFreshlyLoadedOrganizationOverview_whenSkipLinkActivatedAndTabPressedAtOnce_thenFirstControlInMainFocused` (10 fresh loads per browser; [`pr-73-dashboard-accessibility.md`](pr-73-dashboard-accessibility.md#maintainers-browser-run-of-2026-12-11)). Known limit: a Tab before the shell hydrates is the browser's own and can still reach the footer; both tests start their key sequences once the shell is bound |
| Landmarks | Passed, with a gap | The journeys find the sidebar's `navigation` "Main" by role in both browsers, and the skip link's target is `main`. Gap: axe's `landmark-*` and `region` rules are tagged best-practice and are outside the run's tags, so no automated rule checks landmark uniqueness (owner: maintainer, 2026-12-10; step 2 of the screen-reader pass, section 7) |
| One `h1`, ordered headings | Passed | Every axe scan in both browsers checks the rendered headings (`expectHeadingStructure` of `e2e/support.ts`), the problem states and the Firefox snapshots included. Fixed in F.9 (review A2): the API keys page and the organization overview showed an in-page problem's title as a second h1; `test/problem-headings.test.ts` now requires `headingLevel={2}` of every in-page `PageProblemView` |
| Every control labelled | Passed | axe `label`, `button-name`, `select-name`, `link-name` (WCAG tags) on every route and state of section 4 in both browsers |
| Errors announced, focus to summary | Passed, with a gap | `a11y.spec.ts` `givenOrganizationAndAccountStatesAfterAnAction_…` and `givenProjectAndOperationsStatesAfterAnAction_…`: after each refused submission the error summary ("There is a problem") or the result has focus, then the state is scanned; the F.4 to F.7 journeys assert the error summaries and the `role="status"` texts; `test/live-regions.test.ts` checks that no stylesheet hides an empty live region. Gap: the checkout status of F.8 does not exist yet (owner: maintainer, with step F.8) |
| Visible focus | Passed | Every element Tab reaches in the twelve keyboard journeys must have the design's outline of at least 2 px (`e2e/keyboard.ts`, `expectVisibleFocus`), in both browsers, and so must every control the page focuses itself (a dialog's Cancel, a form's first field, "Close navigation"; `expectFocusRing`). Result messages the page focuses (`tabindex="-1"` status regions) are not controls and carry no ring by design (D.17). Fixed in F.9: while the picker button inside a `datetime-local` field has focus, Chromium matches neither `:focus` nor `:focus-visible` on the field, which now keeps the ring through `:focus-within` |
| Focus order | Passed | The twelve keyboard journeys complete with Tab and Shift+Tab only, the sidebar before `main`; the dialogs move focus in (Cancel, "Stay signed in" or "Close" focused) and restore it to the trigger or to the result's status |
| Keyboard-only journeys | Passed for F.4 to F.7, gap for F.8 | `keyboard.spec.ts`, in both browsers: first organization; invitation, acceptance, role change and removal; rename, organization switcher, navigation drawer and sign-out; project, API key creation, its secret's Copy and revocation; endpoint creation, subscription, disable and enable; delivery filters, replay and the event's data region; audit filter and its "Show exact times", whose change a polite live region announces ("Exact times shown", "Exact times hidden"); deactivation; account deletion; and, added by the review (A9), revoking an invitation and leaving the organization; editing, unsubscribing, rotating and deleting an endpoint; paging the endpoint list. Gap: F.8's billing journeys (owner: maintainer, with step F.8) |
| Tables | Passed | Every table is `DataTable` (`<caption>`, `<th scope="col">`, row headers `<th scope="row">`); the journeys find each table by the name its caption gives it (`Members`, `Endpoints`, `Deliveries, newest first`, `Changes, newest first`); axe `th-has-data-cells` and `td-headers-attr` (wcag2a) on every list route in both browsers |
| No information by colour alone | Passed, with a gap | `test/labels.test.ts`: every invitation, delivery, attempt, cycle, endpoint and API key status has a text label; the deliveries journeys read the statuses as text ("Dead-lettered", "Delivered"); the "Show exact times" button says its state in words ("Show relative times" once pressed); axe `link-in-text-block` (wcag2a). Gap: badges and banners in a real forced-colours theme are reviewed manually (owner: maintainer, 2026-12-10; step 11 of section 7) **2026-12-14 (dark-first, section 13):** every state badge also carries a glyph shape (design D.7), checked in both themes by `e2e/theme.spec.ts` and `test/labels.test.ts`; the forced-colours review of the glyphs is part of the open manual step 11 |
| Contrast | Passed | axe `color-contrast` (wcag2aa) on every route and state of section 4 in both browsers; the F.9 scans emulate reduced motion, so the 120 ms colour transitions are measured at their final colours. Inside an open dialog the live scan may leave the text unmeasured (`incomplete`, the top layer overlaps everything), so since the review (A3) every scan with an open dialog copies the dialog alone into a fresh page and requires `color-contrast` to pass there with nothing incomplete (`expectDialogContrastMeasured`): the confirmation dialogs and the idle warning's five forms in both browsers. Before that fix no scan had measured contrast inside a dialog **2026-12-14 (dark-first, section 13):** the palette changed; axe `color-contrast` now runs on every route in dark (the default, this suite) and in light, system-light and system-dark (`e2e/theme.spec.ts`), in both browsers, and `test/tokens.test.ts` recomputes the 83 pairs of design C.3 for both themes |
| Reflow at 320 CSS px | Passed | `a11y.spec.ts`: no page-level horizontal scroll at 320 × 640 on every scanned document, in both browsers (`expectNoPageScroll`); the F.6 and F.7 specs keep the table-width checks; a time's tooltip at 320 px fits inside the viewport (review A7: it wraps, is at most 20rem or the viewport minus 2rem wide, and is placed with fixed coordinates inside the viewport), and so does a truncated value's tooltip in a list's first row (`givenLongAndShortDestinationsInTheDeliveriesList_…`). Correction: the A7 fix first covered the time's tooltip only; a truncated value's tooltip stayed absolutely positioned inside the table's scroll region until the #73 review's fix gave both the same placement (`useFixedTooltip`) |
| 200 % zoom | Passed, with a gap | `a11y.spec.ts`: no page-level horizontal scroll at 640 CSS px (1280 px at 200 %) on every scanned document, in both browsers. Gap: real browser zoom (rather than a 640 px viewport) is part of the manual pass (owner: maintainer, 2026-12-10; step 10 of section 7) |
| Reduced motion | Passed | `a11y.spec.ts` `givenReducedMotionAndForcedColours_whenShellRendered_thenNoTransitionAndFocusRingKept`: with `no-preference` the button transition is 120 ms, with `reduce` it is 0 s, and scrolling is not smooth, in both browsers |
| Dialogs trap and restore focus | Passed | The dialogs are native modal `<dialog>` elements: the page behind them is inert, and Tab moves between the dialog's controls and the browser's own interface (a native dialog lets Tab leave for the browser's toolbar, never for the page). `idle.spec.ts` `givenIdleSession_whenWarningShown_thenExtendKeepsSession`: Shift+Tab and Tab move between the warning's two buttons, a programmatic focus on the page behind returns to "Stay signed in", and focus returns to the previously focused skip link when it closes; focus goes straight to "Stay signed in" when the warning opens, never through "Sign out" (its `autofocus`, design D.20); while "Stay signed in" runs, focus stays on its `aria-disabled` button (review A8, `givenIdleWarning_whenScannedWithAxe_…`), and Escape then leaves the dialog open (`givenIdleWarning_whenEscapePressed_…`); `keyboard.spec.ts`: the confirmation dialogs focus Cancel, Escape closes them and focus returns to the trigger, and Escape followed at once by Enter opens the removal dialog again, three times in a row (fixed after the #73 review: a late close event of the earlier opening had cancelled the new dialog in Chromium); the drawer moves focus to "Close navigation" and back to "Open navigation" |
| Time limits warn | Passed, with the exception of section 6 | `idle.spec.ts` (13 tests) and the unit tests of section 5, in both browsers. The absolute session limit cannot be extended; the maintainer's essential-exception decision is section 6 |
| Content on hover or focus (1.4.13) | Passed | `organizations.spec.ts` `givenMembersPageInKolkata_whenJoinedTimeHovered_thenIcuTooltipStaysOnTheTooltipAndEscapeHidesIt` (a time's tooltip on hover stays while the pointer moves onto it, and Escape hides it); `a11y.spec.ts` `givenLongAndShortDestinationsInTheDeliveriesList_whenMeasuredFocusedAndEscaped_thenOnlyTheCutValueIsATabStopAndItsTooltipStaysInView` (on a real list, only the cut value is a Tab stop with a description, the measurement follows its column's width, and Tab at 320 px opens its tooltip inside the viewport, which Escape hides with focus staying, through the real component) and `givenTruncatedTextStylesheet_whenWrapperMarkedDismissed_thenCascadeHidesTheFocusShownTooltip` (the CSS cascade alone, in both engines); `test/tooltip-placement.test.ts` (a tooltip the stylesheet hides while its component shows it is not placed from its empty box, and is placed again when it shows). Fixed in F.9: the rule that shows a tooltip on `:focus-visible` outranked the dismissed rule, so Escape did not hide a tooltip opened by focus; a browser probe against the earlier stylesheet showed the tooltip still visible after Escape in Chromium and Firefox. The review (T6) found that the Firefox journey had passed before the fix; the #73 review (15) found that the stylesheet test rebuilt the component's Escape handling, so the real-list test now proves the behaviour and the stylesheet test is named as the cascade check it is |
| Target size (2.5.8) | Passed | axe `target-size` (wcag22aa) on every route and state of section 4 in both browsers |
| Forced colours | Passed, with a gap | `a11y.spec.ts` `givenReducedMotionAndForcedColours_…`, with forced colours emulated in both browsers: the focused button keeps an outline of at least 2 px; exactly one sidebar item (the current one) has a visible bar, every other item's bar is the page colour; the navigation drawer has a solid 1 px edge that differs from the page colour. Fixed in F.9 (review A4): forced colours painted every item's transparent bar, so the current item lost its own; the items now use `Canvas` and the current one `Highlight`, and the dialogs and the drawer have a transparent 1 px border that forced colours paint. Gap: a real forced-colours theme (badges, banners, icons) is reviewed manually (owner: maintainer, 2026-12-10; step 11 of section 7) **2026-12-14:** the glyphs use `currentColor`; the manual forced-colours check (section 7, step 11) has to be repeated in both themes |

## 4. axe coverage and the Chromium-only states

Every page route of plan section 6 that exists before F.8 is scanned in a freshly loaded document
with seeded data, in both browsers (`e2e/routes.ts`, 19 documents: organizations, onboarding, the
organization's overview, settings, members, invitations, audit log and new project, the project's
overview, settings, API keys, endpoints, an endpoint, deliveries, a delivery and an event, the
account page, a not-found page, and the incomplete invitation link), then the signed-in invitation
page, two permission pages, `/signed-out`, the expired sign-in, the loop breaker, `/verify-email`
and the unverified account page. The review (A9) added
`givenMenusDialogsTooltipAndProblemViews_whenScannedWithAxe_thenNoSeriousOrCriticalViolations`: the
open organization switcher and account menu, a time's hover tooltip at 320 px, the in-page problem
of a broken page link on the API keys, endpoints, deliveries and event pages, the members
role-change dialog and the leave dialog. The idle warning is scanned in five forms (idle limit,
absolute limit, "Staying signed in…", a failed extension, the could-not-check dialog).

Before F.9 (on F.7's tree), these 13 states were scanned in Chromium only, because Playwright
1.65.2's Firefox crashes its content process when a full axe scan follows typing or a Server
Action's re-render in the same document:

1. organization settings with an error summary;
2. invitations with the one-time link;
3. a new project with an error summary;
4. API keys with the form open;
5. API keys with the one-time secret;
6. endpoints with the form open;
7. endpoints with the one-time signing secret;
8. an endpoint with the rotated secret;
9. a delivery after a replay;
10. the account page with a mistyped phrase;
11. the account page with the sole owner's refusal;
12. organization settings with a wrong name typed;
13. the deactivated organization.

One more state was scanned in Firefox only in part: the event above 64 KiB, whose data region is
excluded in Firefox (a crash in CI run 48387584654).

After F.9, all 13 states are scanned in Firefox too, and every other Firefox scan as well: Chromium
scans every document live, and Firefox scans a copy of the same DOM served at the page's own URL in
a fresh page of the same browser context (`e2e/snapshot.ts`: every field's current value written
into the markup, scripts removed, so the page's own stylesheets apply). The decision is made once,
in `expectNoSeriousAxeViolations` of `e2e/support.ts`, the one entry point of every spec's scans:
in Firefox it measures an open dialog's contrast while the live page shows it, then scans the copy
(its label ends in "(snapshot)"), and leaves the live page as it was, so the test goes on there. No
spec constructs axe itself, and `test/e2e-axe-guard.test.ts` fails if one does or if the entry point
stops copying in Firefox. The F.4 to F.7 specs' own Chromium-only guards of the typed states are
removed, so those states are now scanned in both browsers; the event above 64 KiB keeps its Firefox
exclusion (section 8). No other route or state is excluded, and no scan is retried. In the run of
section 2 all 118 Firefox scans were copies, 13 more than before (the formerly Chromium-only states
of the F.4 to F.7 specs), and Chromium's 118 were live.

The copies first covered only `a11y.spec.ts` and the idle warning: the 13 states, and after the
pull request's CI run 48558675283 crashed Firefox's content process during the live scan of the
endpoint page, the every-route documents and the permission, signed-out, expired sign-in,
loop-breaker and unverified pages. The same intermittent crash then failed main's CI run
48557313244 in `operations-accessibility.spec.ts`, whose scans were still live in Firefox, which
moved the decision into the shared scan. The reflow is still measured on the live page before a
copy is made.

A copy is not the live document: it has no script, no focus and no `:focus-visible` state; a
native `<dialog>` keeps its `open` attribute but not the top layer (its contrast is measured
separately, section 3); and the serialization drops shadow DOM, Next.js's route announcer
(`next-route-announcer`, whose live region announces soft navigations) included, so a copy cannot
show whether that announcer is accessible. It is also served by Playwright's `route.fulfill` with
its content type only, without the Content-Security-Policy or any other response header of the
live page (`serveOnce` in `e2e/snapshot.ts`), so a style the policy blocks on the live page would
still apply in the copy, and the copy's contrast would be measured with it. The policy is checked
on the live documents instead: the dedicated axe tests (those of `a11y.spec.ts` and of the F.4 to
F.7 specs) record every `securitypolicyviolation` of their live pages, before each copy is made
(`recordCspViolations` of `e2e/support.ts`), and require none; the scans inside other tests, the
idle warning's among them, record none, and the header specs check every response's policy. Contrast, names, roles, headings and structure are
what a copy checks.

## 5. The session-expiry warning (criterion M.3)

The e2e stack's server clock cannot be moved, so `e2e/idle-actions.ts` runs the two actions for
real and rewrites the duration in their answers (a wire form the standalone check proves on the
build). The e2e tests therefore prove the browser half (timing, discarding, the dialog) against
answers the test controls, and the server half only where the real answer passes through; the
unit tests on a real BFF with a test clock and the standalone checks on the built server prove the
server half.

| Behaviour | Browser half (e2e, both browsers) | Server half |
|---|---|---|
| The earlier of the idle and absolute expiries, as a server-calculated duration | `idle.spec.ts` `givenIdleDeadlineBeyondAbsoluteExpiry_whenWarningDue_thenWarnAtAbsoluteDeadline` (copy and timing from rewritten answers) | `test/session-store.test.ts` (`givenPeek_whenDeadlineRead_thenLastSeenUnchanged`, `givenDeadlineEqualToNow_whenRead_thenSessionEnded`, `givenTouchNearAbsoluteDeadline_whenDeadlineRead_thenAbsoluteLimitAndNotPostponed`, `givenIdleAndAbsoluteDeadlinesEqual_whenDeadlineRead_thenAbsoluteLimit`); `test/idle-deadline.test.ts` (8 tests on a real BFF with a test clock) |
| Reading the deadline never touches the session | the first read's real answer runs down from sign-in in `givenIdleSession_whenWarningShown_thenExtendKeepsSession` | `givenPeek_whenDeadlineRead_thenLastSeenUnchanged` (the store's last activity and LRU order unchanged); the standalone check `givenSignedIn_whenIdleDeadlineReadThenExtended_thenReadLeavesTheSessionAndExtendTouchesIt` (no deadline moved, no console call, no token refresh) |
| Extending touches the session and verifies it | `givenIdleSession_whenWarningShown_thenExtendKeepsSession`: the real extension's answer is the full idle timeout and later than the first read's (review S4); `givenIdleWarning_whenEscapePressed_thenOneExtensionMovesTheDeadlineAndDialogStaysOpenWhilePending`: Escape at the idle limit sends exactly one extension, which moves the real deadline, and a second Escape while it runs leaves the dialog open | the standalone check `givenSessionOlderThanTheThrottle_whenPageRenderedAndExtended_thenEachMovesTheDeadline` (a session aged 61 seconds: the read shows the minute gone and a dashboard page render gives it back; 5 seconds later, inside the throttle the render restarted, a read shows those seconds gone and the extension that follows gives them back, which only its own touch can: with the touch skipped in a mutated build the extension's answer stayed where that read had found the deadline); `givenAccessTokenDue_whenExtended_thenSessionVerifiedWithARefreshGrant` |
| Extending is an Origin-checked Server Action that cannot postpone the absolute expiry | `givenAbsoluteTimeoutReached_whenExtendClicked_thenSignedOut` (an ended session at "Stay signed in"); `givenIdleDeadlineBeyondAbsoluteExpiry_…` (the dialog stays with the absolute copy) | standalone `givenIdleActions_whenPostedCrossOriginOrForAnUnknownSession_thenForbiddenOrEnded` (cross-origin 403); `test/idle-deadline.test.ts` (six minutes left before and after an extension near the absolute deadline) |
| A monotonic browser countdown; browser clock skew changes nothing | `givenBrowserClockOneHourAhead_whenSessionActive_thenNoRedirectLoopAndWarningOnServerDuration`, `givenBrowserClockOneHourBehind_whenSessionExpires_thenWarningAndServerConfirmedRedirect`, `givenLocalCountdownZeroAndPositiveServerDuration_whenRechecked_thenRearmedWithoutRedirect`, `givenClientNavigationWithinIdleWindow_whenWarningDue_thenNoDialog` (its server half, that a render past the throttle moves the deadline, is the standalone check of the row above) | `test/idle-session.test.ts` (50 tests with independently moved monotonic and wall clocks; `givenDateNowJumpsDuringRead_whenAnswered_thenScheduleUnmoved` pins the countdown to `performance.now()` through `browserClocks`, review S3) |
| On `visibilitychange`, persisted `pageshow` and a watchdog wake, stale answers are discarded and the dialog stays closed until the post-resume check | `givenFrozenPerformanceNowAcrossSimulatedSleep_whenVisibilityChangesToVisible_thenDialogHiddenUntilPostResumeDeadlineAndExpiredRedirects`, `givenBfcacheRestore_whenPageshowPersistedFires_thenStaleDeadlineDiscardedAndFreshDeadlineChecked`, `givenVisibleTabSleepWithoutVisibilityOrPageshowEvents_whenWallClockJumpsPastDeadline_thenWatchdogDetectsWakeHidesDialogAndRedirectsOnExpiredCheck`, each holding a pre-resume answer and releasing it after the resume | `test/idle-session.test.ts`: the review's (S1, S2) `givenExtendInFlightAtWake_whenStaleExtendAnswersInsideWindow_thenDiscarded`, `givenReadInFlightAtWake_whenStaleReadFails_thenDialogStaysClosed`, `givenArmedCountdown_whenWatchdogWakes_thenCountdownStopped`, `givenBothClocksCountedThroughSleep_whenWatchdogTicksLate_thenWake` |
| A failed check never ends the session and the server is asked again | the could-not-check dialog in `givenIdleWarning_whenScannedWithAxe_…` (a failed read after a wake is tried once more after 3 seconds before it shows); `givenCouldNotCheckDialog_whenEscapePressed_thenHiddenAndAutomaticRetriesGoOn` (Escape closes it, and the automatic retries go on without opening it again) | `givenUnconfirmedDismissed_whenAutomaticRetriesReachTheServer_thenWarningShownAgain`, `givenRepeatedFailures_whenRetried_thenBackoffDoublesUpToTheCap` (review A1: 30 seconds, doubling up to 100 seconds, the warning window less the 20 seconds WCAG 2.2.1 asks to leave, #73 review 4, `givenRetriesBackedOffToTheirLongestWait_whenTheConnectionReturnsJustAfterAFailedRetry_thenTheWarningLeavesTwentySeconds`, also once the dialog is closed); `givenWarningCheckFailsOnce_whenRetriedSilently_thenServerDurationAndNoFalseWarning`, `givenWarningCheckUnreachableTwice_whenLocalEstimateStands_thenWarningFromEstimate` (#73 review 3) and `givenWarningCheckFailingTooLateForASilentRetry_whenFailed_thenWarningFromEstimateAtOnce`; `givenResumeCheckFailsOnce_whenRetriedAfterAMoment_thenNoCouldNotCheckDialog`; `givenFailedChecks_whenBrowserComesOnline_thenAskedAtOnceAndBackoffReset`, `givenNoFailedCheck_whenBrowserComesOnline_thenNothingAsked` and `givenFailedCheckThenAnAnswer_whenBrowserComesOnline_thenNothingAsked`; the component's `online`, wake and close-event wiring in `test/idle-warning-wiring.test.ts` |
| Red first | Not made against the parent commit's image (it has no idle warning to fail on) | The unit analogues and the review's mutation runs (section 2) |

## 6. WCAG 2.2.1 and the absolute session limit: essential exception

**Decision (maintainer, 2026-12-10):** keep the absolute session limit (default 12 hours,
`HOOKRELAY_SESSION_ABSOLUTE_SECONDS`, at least one hour) without an extension, as the "essential"
exception of WCAG 2.2.1 (Timing Adjustable), and record it here.

- **Why the bounded lifetime is a security control.** The dashboard's session gives access to an
  organization's API keys, endpoint signing secrets, deliveries and members. A session that could
  be extended for ever would let a stolen or forgotten session cookie (a shared computer, a
  compromised device) act indefinitely, and would keep a signed-in browser authorized after a
  membership, a password or a Keycloak session has changed elsewhere. The absolute limit bounds
  every session, whatever its activity, so that the user signs in again through Keycloak at least
  once per limit (ADR-037; FRONTEND_PLAN F.2 H.4). Extending it would remove the control, so the
  time limit is essential to the activity in the sense of WCAG 2.2.1.
- **The warning.** Two minutes before the absolute limit the dialog says "Your session reaches its
  maximum length in 2 minutes. Sign in again to continue." with "Sign out now" and "Close"
  (`IdleWarning`, design D.20); the idle limit, which "Stay signed in" extends, has its own warning.
  Both are announced as a modal dialog with focus moved in (section 3).
- **Signing in again restores the user's place.** When the session ends, the browser goes to
  `/auth/session-ended?returnTo=<the page's path and query>` (`sessionEndedUrl`), which starts a
  sign-in with that `returnTo`; after it, the user lands on the same page (F.2 H.9). The URL is
  unit-tested (`givenPageWithQuery_whenSessionEnds_thenReturnToEncoded` of
  `test/idle-session.test.ts`), the loop breaker and the return path are F.2's
  (`test/session-ended.test.ts`, `test/return-to.test.ts`), and the e2e test
  `givenAbsoluteTimeoutReached_whenExtendClicked_thenSignedOut` shows the browser sent to
  `/auth/session-ended`. Unsaved form input of that page is lost, which the two-minute warning gives
  time to avoid.
- **The alternative considered: a limit of at least 20 hours.** WCAG 2.2.1 also exempts a time
  limit longer than 20 hours, and `HOOKRELAY_SESSION_ABSOLUTE_SECONDS` accepts up to 86,400 seconds
  (24 hours), so a deployment could meet the criterion without the exception by setting it to at
  least 72,000 seconds. The maintainer kept 12 hours: it halves the time a stolen or forgotten
  session cookie stays usable, makes every user sign in through Keycloak again at least once per
  working day, and matches the realm's SSO session maximum (`ssoSessionMaxLifespan` 43,200 seconds
  in `deploy/keycloak/realm/hookrelay-realm.json`), past which the refresh grant that verifies an
  extension fails, so a longer dashboard limit would also need a longer Keycloak session. The
  decision stays 12 hours, as the security exception above.
- **Owner and review.** Owner: the maintainer. Review date: 2027-06-10, or earlier if the session
  limits or the warning change.

## 7. Manual checks: PENDING

**Screen-reader pass: PENDING, owned by the maintainer.** An agent cannot operate VoiceOver or
NVDA, so no screen-reader result exists for this commit. Script (VoiceOver with Safari on macOS;
the reviewer's script of the F.9 accessibility review, adapted to this commit's UI), on the e2e
stack or a local stack with test users:

- **Setup.** Safari → Settings → Advanced → "Press Tab to highlight each item on a webpage". System
  Settings → Keyboard → "Keyboard navigation" on. VoiceOver Utility → Verbosity → Hints on. Start
  VoiceOver with Cmd+F5; "VO" is Control+Option. Record the macOS, Safari and VoiceOver versions
  and the commit.

1. **Skip link.** On an organization page, Tab once: "Skip to main content, link". Enter, then Tab:
   the first control in main. FAIL otherwise.
2. **Landmarks.** VO+U, Landmarks: exactly one each of banner, "Main" navigation, "Breadcrumb"
   navigation and main, plus "Pagination" on paged lists. FAIL on a duplicate or a missing one.
3. **Headings.** VO+U, Headings, on the organization overview, a project, Deliveries, a delivery,
   and API keys with `?cursor=x`: exactly one level 1, and no skipped level.
4. **Errors.** On Invitations, submit an empty "Create invitation": "There is a problem…" is read
   at once. VO+Right reads each error link; activating one moves to its field, which reads its
   label, "invalid data" and the error.
5. **One-time secret.** Create an API key: the warning is read. "Done": "API key … created. The key
   is no longer shown." is read once. FAIL if the secret is spoken without navigating to it.
6. **Timestamps.** On Members, read a "… ago" time with VO+Right: the relative time, then the exact
   local and UTC time in parentheses. The times are not Tab stops; "Show exact times in Members"
   (Tab) switches the list's times to exact local and UTC text, "Exact times shown" is announced,
   and its name becomes "Show relative times"; pressed again, "Exact times hidden". With the
   pointer on a time, its tooltip shows; Escape hides it.
7. **Tables.** On Deliveries, VO+Cmd+T: "Deliveries, newest first, table, N rows, M columns".
   VO+Shift+Down, then VO+arrows: the column and row headers are read.
8. **Confirmation dialog.** "Revoke" on a key: the title, "web dialog", the effect sentence, focus
   on "Cancel". Tab cycles "Cancel" and "Revoke key"; one stop in the toolbar is acceptable.
   Escape closes it and returns to the Revoke button; Enter at once opens it again with focus on
   "Cancel". FAIL if the page behind is readable with VO+arrows while it is open.
9. **Idle warning.** On a test stack with `HOOKRELAY_SESSION_IDLE_SECONDS=300`, sign in and wait
   about three minutes: "Your session is about to end, web dialog", the body, focus on "Stay signed
   in". No speech for 30 seconds without input. Enter (or Escape, which also stays signed in):
   "Staying signed in…" keeps focus, then the dialog closes and focus returns to where it was.
10. **Zoom.** At 200 % zoom in a 1280 px window, Deliveries and Audit log have no page-level
    sideways scroll (tables scroll in their frame), and step 3 still works.
11. **Forced colours.** macOS has none: use a Windows Contrast theme in Edge or Firefox, or Chrome
    DevTools' forced-colors emulation. FAIL if the current sidebar item cannot be told apart, a
    dialog has no visible edge, or a badge, banner or focus ring disappears.

Record each step's outcome, with the versions and the commit, as a dated addendum below this record.
The same eleven steps for NVDA with Firefox on Windows are the checklist of
[`pr-73-dashboard-accessibility.md`](pr-73-dashboard-accessibility.md); either pass, or both, may
stand as the manual screen-reader pass.

**Addendum, 2026-12-11.** The maintainer ran the eleven steps in Firefox 159.0 with Playwright
1.65.2 against the local seeded stack with a five-minute idle session, on main at commit fdef78b4,
with no screen-reader results. Steps 2 to 9 passed in the browser. Step 10 passed as a 640 CSS px reflow
surrogate, and step 11 with emulated forced colours. Step 1 found the Tab after the skip link on the
footer on some fresh loads, which is fixed. The results, the cause and the fix are in
[`pr-73-dashboard-accessibility.md`](pr-73-dashboard-accessibility.md#maintainers-browser-run-of-2026-12-11).
The fix holds a Tab from `main` for at most 1 s and only once the shell has hydrated; a Tab before
that is the browser's own (a known limit, design D.1). Native 200 % zoom, a real Windows Contrast
theme, screen-reader speech and the virtual cursor remain PENDING.

**Accessibility review by a second person: PENDING, owned by the maintainer.** The plan's review by
a second person is the maintainer's; the three independent F.9 reviews (agents) are not it. The
reviewer reads this record against the Playwright report of the run in section 2 and adds the
outcome as a dated addendum.

## 8. Accepted gaps

| Gap | Owner | Date | Condition to close it |
|---|---|---|---|
| F.8's billing and usage routes, their keyboard journeys and the checkout status's live region are not covered (F.8 does not exist yet) | maintainer | 2026-12-10 | step F.8 adds them to `e2e/routes.ts`, `a11y.spec.ts` and `keyboard.spec.ts` |
| `app/error.tsx` and `app/global-error.tsx` are not scanned: the stack offers no way to make a render throw without a fault injected into the image (their 500 response's headers are checked by the standalone check `givenMalformedConsoleAnswer_whenPageRendered_thenServerErrorPageWithSecurityHeaders`) | maintainer | 2026-12-10 | a test-only fault route, or the screen-reader pass with a stopped backend |
| The in-page "Something went wrong" and the 429 and 503 waits are not scanned: the e2e stack's console never answers them on demand (the broken page link's problem is scanned on four pages; the organization and project overviews have no page link to break) | maintainer | 2026-12-10 | a fault switch in the e2e stack's backend, or the manual pass |
| The loading states are not scanned: links do not prefetch and the console answers at once, so no test can hold a page in its `loading.tsx` state deterministically. Their content is fixed: the known title as the h1 (`test/loading-states.test.ts`, fixed in F.9 for design D.18), decorative blocks hidden from assistive technology, and a visually hidden "Loading…" status | maintainer | 2026-12-10 | a test hook that delays the console, or the manual pass |
| The event above 64 KiB keeps its data region excluded from the Firefox scan (Playwright 1.65.2's content-process crash) | maintainer | 2026-12-10 | a Playwright release whose Firefox scans it without crashing |
| Real bfcache restores and real device sleep are not exercised: the tests dispatch `pageshow` with `persisted` and freeze `performance.now()` with Playwright's clock | maintainer | 2026-12-10 | the manual pass on a laptop that sleeps with the dashboard open |
| WebKit (Safari) is not a project of the suite | maintainer | 2026-12-10 | adding a WebKit project, or the VoiceOver and Safari pass of section 7 |
| Landmark rules and the manual forced-colours and 200 % zoom checks (section 3) | maintainer | 2026-12-10 | the screen-reader pass of section 7 |

Decision Q-D8 (every list timestamp a Tab stop) is no longer a gap: the review (A10) found a full
list's times between the keyboard user and the pager, so F.9 refined it (design section I): list
times are not Tab stops, screen readers read their exact time from visually hidden text, and each
list has one "Show exact times" button; a `TruncatedText` value is a Tab stop only when it is cut.
The paging journey reaches "Next page" past 20 rows.

## 9. Earlier e2e runs on this branch

None of these is evidence for this record; each ran on a tree that was later rebased.

- On the first F.9 tree (before the review): three runs, the first two failed (13 and 5 failures in
  182 main-phase tests, fixed in test commits and in the two component fixes of section 3), the
  third passed (91 main-phase tests in each browser).
- On the tree based on F.7 before its CodeRabbit fixes, after the review fixes: the first run
  failed 2 of 192 main-phase tests (the backend-401 phase did not run): `givenIdleWarning_whenScannedWithAxe_…` in both browsers counted
  one failed request where the test, newly, fails two (the extension and the read); after the
  count's correction the second run passed (96 main-phase tests in each browser).
- On the tree based on F.7 with its CodeRabbit fixes, with F.7's added e2e test: the run then
  recorded in section 2 passed (97 main-phase tests in each browser).
- The maintainer's local runs on the pull request before the #73 fixes:
  [`pr-73-dashboard-accessibility.md`](pr-73-dashboard-accessibility.md) (Chromium failed the member
  removal journey on the late close event).
- On the tree described here before the two later defects were fixed (the #73 review's fixes
  only): the run failed 4 of 202 main-phase tests (the backend-401 phase did not run): two of the
  new tests in both browsers, the truncation test waiting for a delivery status the API does not
  have (`SUCCEEDED` instead of `DELIVERED`) and the Escape test on "could not check" expecting one
  recorded closing where the dialog recorder, which reads `open` when its callback runs, records a
  close and reopen within one task as two openings; both tests were corrected in their own commit.
- On the tree before the independent review of the fix commits: the run then recorded in section
  2 passed (101 main-phase tests in each browser; 118 axe scans in Chromium and 105 in Firefox, 46
  of them copies).
- On the tree described here, with the review's fixes: the first run failed 1 of 202 main-phase
  tests (the backend-401 phase did not run): in Chromium the extension test ended while its
  reloaded page's first idle read was still in the test's route handler, and the closing context
  disposed the fetched response under it; the test now waits for that answer. The second run failed
  1 of 202: in Chromium the resume test recorded two extra openings of the idle warning, because a
  close event of the opening before the wake arrived after the post-wake answer had rendered the
  warning but before the effect had shown the dialog, and the new close handling took it for the
  browser's own close and started an extension; the handler now judges a close by the dialog the
  component showed. The third run, after both fixes and with the dashboard image rebuilt, is the
  run of section 2.
- CI on the pull request, rebased onto `main` with the sharded e2e jobs of #77 (run
  [48618016162](https://github.com/Lord-Lava/hookrelay/actions/runs/48618016162)): three of the four
  browser-and-shard jobs passed; Chromium shard 2 failed 1 of 66 main-phase tests (its backend-401
  phase did not run). `givenOperationsPages_whenScannedWithAxe_…` found axe's serious
  `document-title` on "endpoints with the one-time signing secret": the scan taken straight after
  the endpoint was created through a Server Action caught the document without its `<title>`.
  The action's `refresh()` probably re-rendered the head while the scan ran (Next.js renders the
  title inside a Suspense boundary); the same scan passed earlier in the same CI job, in Firefox,
  and in the three local runs. The shared scan entry point now waits until the document has a title
  before scanning, as a boolean so no page text is printed; a page that never gets one still fails
  there. The CI run after this fix is the evidence for it.

## 10. Review findings

The three F.9 reviews' findings and their outcome. The fixes are the branch's review-fix commits,
which follow the commit that recorded the F.9 implementation's first verification.

| Finding | Outcome |
|---|---|
| A1 no retry after "could not check" | FIXED: automatic retries from 30 seconds doubling to two minutes, also once the dialog is closed |
| A2 two h1 on problem states | FIXED: `headingLevel={2}`, the source test, and the heading check on every axe scan |
| A3 dialog contrast never measured | FIXED: the dialog-only copy and `expectDialogContrastMeasured`; the Contrast row corrected |
| A4 forced colours | FIXED: `Canvas`/`Highlight` bars, transparent dialog and drawer edges, the e2e check of both |
| A6 screen-reader script | FIXED: section 7 |
| A7 tooltip cut off at 320 px | FIXED: wrapping, fixed placement inside the viewport, the e2e check |
| A8 idle dialog focus and announcements | FIXED: `aria-disabled` while pending; the dialog closes and opens again when its form changes |
| A9 coverage gaps | FIXED in part: the scans and journeys listed in sections 3 and 4, the D.18 titles of the loading states; not done: the loading states', the unexpected error's and the 429/503 waits' scans (section 8, not reachable on the e2e stack) |
| A10 Tab stops in long lists | FIXED: Q-D8 refined (design section I, the plan's F.9 record); the optional "Skip to pagination" link was not added, since the paging journey reaches the pager within the journeys' 120 presses |
| A11 record wording | FIXED: sections 3 and 4 |
| Optional copy ("you may need to sign in again"; the end as a clock time) | REJECTED for this step: design D.20 has no copy for these states and its copy rules are the maintainer's; recorded for the design's next revision |
| S1/T2 stale-answer and countdown tests | FIXED: the release inside the window and the three tests |
| S2 the watchdog's late tick | FIXED: `givenBothClocksCountedThroughSleep_whenWatchdogTicksLate_thenWake` |
| S3/T4 the countdown's clock | FIXED: `browserClocks` and its tests |
| S4/T3 e2e proves the browser half | FIXED: the e2e assertion, the standalone check of an aged session, section 5 |
| S5/T9 header and third-party gaps | FIXED: section 2's run and the standalone checks; the forbidden page and the unverified `/verify-email` in `a11y.spec.ts` |
| T1 evidence for a tree that no longer exists | FIXED: this record and `docs/architecture.md` cite the rebased tree |
| T5 survivors | FIXED: the minutes, tie and verification mutations are killed; the singular, Escape at the idle limit and on the could-not-check dialog are tested |
| T6 the Escape fix guarded in Chromium only | FIXED: the direct stylesheet test in both engines |
| T7 documentation inaccuracies | FIXED: the counts, the environment's Gradle version, the plan's Firefox wording; section 2 lists the Python suite and the checks |
| T8 `waitForIdleRead` on network idle | FIXED: it waits for the dialog's `data-deadline-read="done"` |
| WCAG 2.2.1 and the absolute limit | RECORDED: section 6, the maintainer's decision |

The external review of the pull request (#73), on its earlier head, and the two defects reported
after it; each fix is its own commit.

| Finding | Outcome |
|---|---|
| 1 a stale base | FIXED by the coordinator's rebase onto #71's head; verified by section 2's run on that tree |
| 2 truncation tested only on hand-built markup | FIXED: the real-list test; at 320 px the table keeps its minimum width, so the viewport does not change the measurement (the test says so), and the column's width, the measurement's real input, flips it both ways; the measurement's unit tests |
| 3 a failed warning-time read warned from the local estimate | FIXED: one silent retry after 7.5 seconds while more than 20 seconds would be left; the estimate only when that fails too |
| 4 the backoff could leave too little time; no `online` handling; a wake read's first failure | FIXED: the cap is the warning window less 20 seconds, `online` asks at once and resets the backoff, a failed wake read is tried once more after 3 seconds |
| 5 a truncated value's tooltip still absolutely positioned | FIXED: the shared `useFixedTooltip`, the first-row case at 320 px, the A7 correction in section 3 |
| 6 no measurement after the font swap | FIXED: measured again on `document.fonts.ready` and `loadingdone` |
| 7 the every-route list kept by hand | FIXED: built from the page templates; a unit test compares them with the app tree |
| 8 Escape on the idle warning untested end to end | FIXED: the two e2e tests of section 5 |
| 9 the navigation test's server half | FIXED: the standalone check renders a page past the throttle; the e2e test names it |
| 10 the re-arm not asserted | FIXED: the unit test asserts the next check's due time |
| 11 focus through "Sign out" when the warning opens | FIXED: the native `autofocus` on the dialog's choice before `showModal()`; the extension e2e test records every focus |
| 12 the proxy's redirect to sign-in without a header check | FIXED: in `headers-all-routes.spec.ts` |
| 13 an unused option and repeated heading checks | FIXED: removed |
| 14 garbled base descriptions, the unit count, stale notes | FIXED: this record, the plan, `e2e/keyboard.ts`, the README |
| 15 the stylesheet test rebuilt Escape | FIXED: reduced to the cascade check and named so (section 3) |
| 16 the exact-times switch silent for screen readers | FIXED: a polite live region beside the button; the audit keyboard journey asserts both announcements (not the page's status region, which takes focus and exists on few pages) |
| 17 the 20-hour alternative | RECORDED: section 6; the decision stays 12 hours |
| A confirmation dialog's late close event (Chromium) | FIXED: a close event delivered while the dialog is shown again is ignored; unit tests and three Escape-then-Enter rounds in the keyboard journey |
| Firefox's page crash during a live route scan (CI) | MITIGATED, confirmation by CI runs pending: Firefox scans those documents as copies (section 4); nothing excluded or retried; it passed locally before and after, so only CI runs can show the crash gone |

The independent review of those fix commits, and the defect its verification found; each fix is
its own commit.

| Finding | Outcome |
|---|---|
| M1 the aged-session check passed without the extension's touch | FIXED: a read 5 seconds after the render and the extension compared with it; red on a build with the touch skipped (section 5) |
| L1 a tooltip placed from an empty box while the stylesheet hid it | FIXED: no placement from an empty box, placement again when the tooltip's box changes, `data-placed` only once placed (`placement.ts`, `test/tooltip-placement.test.ts`) |
| L2 ConfirmDialog's wiring untested, a duplicate test; the idle warning without a close handler | FIXED: the effect and close handler driven on a fake dialog, the duplicate replaced, a source test of the binding; the idle warning follows ConfirmDialog's rule, a browser's own close counting as closing the warning |
| L3 idle-monitor gaps (the retry margin, the end of a failure, the `online` wiring, a constant-only test, a stale comment) | FIXED: three behavioural tests, the wiring tests, the comment |
| L4 documentation (the e2e count, the commit order, the NVDA idle step, the copies' headers, the Firefox status, the counts) | FIXED: sections 1, 2, 4 and 10, `docs/architecture.md`, `pr-73-dashboard-accessibility.md`, `e2e/snapshot.ts` |
| L5 the focus recorder recorded element text | FIXED: fixed labels under a fixed message; the leak guard flags a recorder of page text |
| L6 live Firefox scans outside `a11y.spec.ts` (the same crash on main, CI run 48557313244) | MITIGATED, confirmation by CI runs pending: every Firefox scan runs on a copy in the one shared scan, the specs' Firefox guards removed, `test/e2e-axe-guard.test.ts` |
| The idle warning's close rule misread a late close event (found by the second e2e run) | FIXED: judged by the dialog the component showed; a regression test |

## 11. NOT VERIFIED

- The manual screen-reader pass (VoiceOver with Safari, or NVDA with Firefox): not done, PENDING
  with the maintainer (section 7).
- The accessibility review by a second person: not done, PENDING with the maintainer (section 7).
- Real browser zoom at 200 %, a real forced-colours theme, real bfcache restores and real device
  sleep: emulated only (sections 3 and 8); the maintainer's browser run of 2026-12-11 also covered
  zoom and forced colours by surrogates only (section 7).
- WebKit and Safari: not run.
- `app/error.tsx` and `app/global-error.tsx`, the in-page unexpected error and 429/503 waits, the
  loading states: not scanned (section 8).
- F.8's routes and journeys: not implemented yet.
- CI: no GitHub Actions run covers this tree (this work pushes nothing).
- The red-first e2e runs against the parent commit's image: not made; the unit mutation runs of
  section 2 stand in for them.
- Image vulnerability scans (Trivy) and the OWASP dependency check: not run for this step.
- `verify-compose-prod.py --live`, the npm audit gate and `npm audit signatures`: not run again for
  this tree; their results in section 2 are the earlier tree's (its lock file is this tree's).

## 12. Later fix: list tables and their time text (2026-12-11)

Main's Verify run 48651153833 failed only Chromium's
`givenLongEndpointUrlAndEventType_whenOperationsPagesOpenedAt320_thenNoPageLevelHorizontalScroll`:
the deliveries table at 1024 px measured 934 px against its 928 px limit (designed 768 px plus
160 px). Cause: before hydration a list time shows the server's exact UTC text ("10 Dec 2026,
21:38:55 UTC", 152 to 188 px at 14 px Inter in Chromium depending on its digits), where the hydrated
list shows "just now" (54 px); the width check sometimes ran before hydration. Measured on main's
tree with a check that withholds the page's script files: the deliveries table at 1024 px 937 px
with the server's text and 813 px hydrated (Created column 212 and 88 px), the audit log at 320 px
1103 px and 972 px (its limit 992 px, so 140 of its 160 px slack were already used with "just
now").

Fix: a list time in relative mode has one width whatever its text (12ch, 14ch for a future time,
tabular figures; design D.13), the server's text on two lines. Two cases keep their text's width:
a time inside running text (`inline`, such as an API key's "Revoked … by …"), and every time of a
list with "Show exact times" on, which shows the full exact text the user asked for. The width
check's slack grows by the 54 px the stable time adds over "just now" (160 to 214 px). New check
(`expectTableWidthIndependentOfTimeText` in `e2e/support.ts`): the page again with its scripts
withheld keeps the server's text, and its table must be as wide as the live page's; on main's tree
it failed for both lists (by 124 and 131 px).

| Command | Exit | Result |
|---|---|---|
| `npm ls --all`, `npm run lint`, `npm run typecheck`, `npm test`, `npm run build`, `npm run test:standalone` (frontend, pinned `node:26.15.0-alpine3.24` image, no network) | 0 | 932 lines; no lint finding; no type error; 913 of 913 tests passed; build compiled; 12 of 12 standalone tests passed |
| `python3 scripts/verify-dashboard-e2e.py --shard 2` with images built from the fixed tree (both browsers) | 0 | 66 main-phase and 1 backend-401 test in each browser, JUnit 132 and 2 tests, 0 failures, errors or skips; no secret in any log. Widths, live and with the server's text: deliveries at 1024 px 865 and 865 px (Chromium), 861 and 861 px (Firefox); audit log at 320 px 1020 and 1020 px (Chromium), 997 and 997 px (Firefox) |
| `python3 scripts/verify-dashboard-e2e.py --shard 1` with the same images (both browsers) | 0 | 35 main-phase tests in each browser, JUnit 70 tests, 0 failures, errors or skips; no secret in any log |
| `python3 -m unittest scripts.test_verify_dashboard_e2e` | 0 | 52 tests, `OK` |

Not verified: CI (nothing was pushed). The other lists, whose times also take the fixed width, have
no width check of their own; their pages ran in the suite's existing tests only.

After the independent review of this fix (2026-12-11): main's Verify run 48668934286 and PR #82's run
48668983211 failed the same check at 768 px (935 against 928 px), so the time-text check now runs at
768 and 1024 px (not 1280 px, where the region is wider than the table); it waits for the web fonts
on both pages, requires the same number of timestamps on both, and compares every column within a
pixel. Recorded, not changed:

- **Vertical shift before hydration (accepted, design D.13).** The two-line server text makes rows
  taller until hydration, as the review measured: a row with only a time 56 px before and 44 px
  after, a row with "Next <time>" 76 px and 56 px, so a 50-row audit page moves the content below the
  list up by about 600 px at hydration. A one-line server text would bring the horizontal widening
  back, and two lines' height reserved in every state would waste a line in every row. A shorter
  one-line server text is possible but changes the no-JavaScript text of design F.4 and was not
  measured.
- **"Next <time>"** in the deliveries' status cell keeps the fixed width and is now top-aligned, so
  "Next" sits on the date line before hydration. The API keys' status column uses the `inline`
  time ("Revoked … by …"), which can still widen it until hydration; that list has no width check.
- **Copying and assistive technology before hydration:** copying the two-line server text gives
  "28 Sept 2026,", a line break and "23:59:59 UTC" in Chromium and one line with a space in Firefox
  (measured with Playwright's browsers on the component's markup); the `time` element keeps its
  `dateTime` attribute and its accessible text ("28 Sept 2026, 23:59:59 UTC") in both.
- **Tooltip hover area:** the tooltip appears over the whole 12ch box of a list time, also where
  its text is shorter.

| Command | Exit | Result |
|---|---|---|
| `npm ls --all`, `npm run lint`, `npm run typecheck`, `npm test`, `npm run build`, `npm run test:standalone` (frontend, pinned `node:26.15.0-alpine3.24` image, no network) | 0 | 932 lines; no lint finding; no type error; 913 of 913 tests passed; build compiled; 12 of 12 standalone tests passed |
| `python3 scripts/verify-dashboard-e2e.py` (both shards, both browsers) with images built from the tree after the review fixes | 0 | 101 main-phase and 1 backend-401 test in each browser, JUnit 202 and 2 tests, 0 failures, errors or skips; no secret in any of the 17 log captures. Widths, live and with the server's text, equal in every column: deliveries at 768 and at 1024 px 865 px (Chromium) and 861 px (Firefox); audit log at 320 px 1020 px (Chromium) and 997 px (Firefox) |
| `python3 scripts/verify-dashboard-e2e.py --check-shards` | 0 | 15 spec files in 2 shards (101 main, 1 backend-401 tests) |
| `python3 -m unittest scripts.test_verify_dashboard_e2e` | 0 | 52 tests, `OK` |

## 13. Dark-first themes (2026-12-14)

Maintainer decisions #70 and #71 make the dashboard dark-first, with a Dark, Light or System choice
([`FRONTEND_PLAN.md`](../FRONTEND_PLAN.md) §1.3, D-F16; design sections C, D.7 and E.20). axe now
runs in **both themes**: `a11y.spec.ts` scans every route in dark, the default for every visitor,
and `e2e/theme.spec.ts` scans every route again in light, in system with an emulated light
preference and in system with an emulated dark preference, each with the account menu open, the
replay dialog (its contrast measured on a copy in that theme) and the signed-out page, in Chromium
and Firefox, with the same rules and the same Firefox copy scan as the rest of the suite (section 4).
Each scan first checks that the document shows the theme it names (`data-theme`, the page colour
and `color-scheme`). The design's contrast record (C.3, 83 pairs, both themes) is recomputed from
`tokens.css` by `test/tokens.test.ts`; the lowest ratios are 6.78:1 for dark text, 5.23:1 for
light text, 8.15:1 and 5.97:1 for the focus ring, 3.68:1 and 3.46:1 for control borders.

The theme suite also proves: the choice by keyboard alone (one Tab stop on the checked radio
button, an arrow key to Light, no change before Save, a reload that does not restore an unsaved
choice, Save by Enter), the choice kept across a reload, another page, a changed device preference
and sign-out; the plain form without JavaScript (System saved, then the emulated preference
followed); System following an emulated `prefers-color-scheme` without a reload while Dark and
Light ignore it; an invalid cookie shown as dark; and a glyph beside the text of every state badge
in both themes.

| Command | Exit | Result |
|---|---|---|
| `npm ls --all`, `npm run lint`, `npm run typecheck`, `npm test`, `npm run build`, `npm run test:standalone` (frontend, pinned `node:26.15.0-alpine3.24` image) | 0 | 927 lines; no lint finding; no type error; 995 of 995 tests passed; build compiled; 17 of 17 standalone tests passed |
| `python3 scripts/verify-dashboard-e2e.py --project chromium --shard 2`, then `--project firefox --shard 2`, `--project chromium --shard 1` and `--project firefox --shard 1`, with images built from the dark-first tree after the review fixes | 0 (each) | 108 main-phase and 1 backend-401 test in each browser, 0 failures, errors or skips; 184 full axe scans per browser, each with an empty violation list (66 of them in light, system-light or system-dark), and 18 dialog-contrast measurements per browser with no violation and nothing incomplete; no secret in any log capture |
| the same shard 2 runs after the re-review's last fix (a log line of the theme route's GET and wording) | 0 (each) | 67 main-phase and 1 backend-401 test in each browser, 0 failures; the 66 theme-mode scans clean in both browsers |
| `python3 scripts/verify-dashboard-e2e.py --check-shards` | 0 | 16 spec files in 2 shards (108 main, 1 backend-401 tests); `theme.spec.ts` runs in shard 2 |

Not verified: CI (nothing was pushed); a screen reader in either theme; the manual forced-colours
check in both themes (section 7, step 11, still open); WebKit.
