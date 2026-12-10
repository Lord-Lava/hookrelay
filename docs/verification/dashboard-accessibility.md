# Dashboard accessibility and hardening (step F.9): verification record

Step F.9 of [`docs/FRONTEND_PLAN.md`](../FRONTEND_PLAN.md) checks the dashboard against WCAG 2.2 AA
on every route, locks in regression tests for the security headers and for accessibility, and adds
the session-expiry warning. This record follows
[`docs/VERIFICATION_POLICY.md`](../VERIFICATION_POLICY.md): every result names the command or test
that produced it, against the commit below, and everything that did not run is listed under
[NOT VERIFIED](#9-not-verified). It is not a conformance claim: the design's checklist
([`docs/design/dashboard.md`](../design/dashboard.md), section G) is the list of items, and each is
marked passed with its test or accepted as a gap with an owner and a date. A formal third-party
audit is out of scope (plan decision Q-F12).

## 1. Record

| Field | Value |
|---|---|
| Step | F.9 of [`FRONTEND_PLAN.md`](../FRONTEND_PLAN.md), branch `feature/dashboard-f9`, on F.7's `e600a3d` |
| Commit verified | `0b3a81e84536f644fdc6c070227ddd6e21700b43` (`0b3a81e`), the last commit that changed code or tests. The commits after it change documentation only (the plan's F.9 record, this file, `docs/architecture.md`); the Python suite and the repository checks of section 2 ran on the final commit, because some of them read those documents |
| Date | 2026-12-10 (UTC) |
| Environment | macOS 27.2.1 (Darwin 27.2.0, arm64); Docker Engine 29.9.3 (Docker Desktop); Python 3.14.7; OpenJDK 25.0.2 (Homebrew build) for the host `bootJar`; Node.js 26.13.0 and npm 11.20.0 in the pinned `node:26.13.0-alpine3.24` image for the frontend checks; host Node.js 24.12.0 for the audit gate and `npm audit signatures`; Playwright 1.65.2 in `mcr.microsoft.com/playwright:v1.65.2-noble@sha256:d25b33f3d4d72b7cdc149823ebe8ced8df5d9cd2ceb543cfc92e1bfac071d2e5` (the image `scripts/verify-dashboard-e2e.py` pins), Chromium and Firefox; axe-core 4.14.1 through `@axe-core/playwright` |
| Images | Built locally from the verified tree as in F.4 to F.7, tag `:f9`: the backend's runtime stage around a host `bootJar` (a local substitute for `docker build backend`, which cannot download Gradle dependencies through this workstation's TLS-intercepting proxy), PostgreSQL from `deploy/postgres`, Keycloak from `deploy/keycloak`, the dashboard through the F.4 local substitute of `frontend/Dockerfile` (offline npm cache, no `apk upgrade`) |
| CI run | None. The branch is not pushed (pushing needs the maintainer's authorization), so no GitHub Actions run covers this commit |

## 2. Commands and results

The frontend commands ran in the pinned Node.js image without network (`--network none`), with
`NPM_CONFIG_USERCONFIG=/dev/null` and the worktree mounted; the other commands ran from the
repository root unless a directory is named.

| Command | Exit | Result |
|---|---|---|
| `npm ls --all` (frontend, Node.js image) | 0 | 932 lines, no missing, invalid or extraneous package |
| `npm run lint` (frontend, Node.js image) | 0 | ESLint with `--max-warnings=0`: no finding |
| `npm run typecheck` (frontend, Node.js image) | 0 | `tsc --noEmit`: no error |
| `npm test` (frontend, Node.js image) | 0 | 825 tests in 126 suites, 825 passed, 0 failed, 0 cancelled, 0 skipped, 0 todo |
| `npm run build` (frontend, Node.js image) | 0 | Next.js 16.5.0 production build, compiled successfully |
| `npm run test:standalone` (frontend, Node.js image, after the build) | 0 | 9 tests in 2 suites, 9 passed, 0 failed, 0 skipped |
| `node scripts/audit-gate.mjs` (frontend, host) | 0 | npm audit: 0 info, 0 low, 0 moderate, 0 high, 0 critical; 0 HIGH/CRITICAL findings without a valid exception, 0 exception problems |
| `npm audit signatures` (frontend, host) | 0 | 386 packages with verified registry signatures, 99 with verified attestations |
| `python3 scripts/check-frontend.py --require-installed` | 0 | 0 frontend supply-chain violations; `package.json` and `package-lock.json` are unchanged since `e600a3d`, and every `resolved` URL of the lock file starts with `https://registry.npmjs.org/` |
| `python3 scripts/verify-dashboard-e2e.py --image hookrelay-review:f9 --postgres-image hookrelay-postgres:f9 --keycloak-image hookrelay-keycloak:f9 --frontend-image hookrelay-frontend:f9 --report-dir frontend/build/reports/playwright` | 0 | Third run (section 8 lists the first two). Main phase: 91 tests in each browser, JUnit 182 tests, 0 failures, 0 errors, 0 skipped; backend-401 phase: 1 test in each browser, JUnit 2 tests, 0 failures, 0 errors, 0 skipped; none of the 150 secrets the tests created was in any of the 17 log captures, as written or encoded; 106 axe scans in Chromium and 93 in Firefox, each with an empty violation list (no violation of any impact); no JWS-shaped string in the run's output or either JUnit report |
| `python3 scripts/verify-compose-prod.py --live --image hookrelay-review:f9 --postgres-image hookrelay-postgres:f9 --keycloak-image hookrelay-keycloak:f9 --frontend-image hookrelay-frontend:f9` | 0 | 27 of 27 static rules and 29 of 29 live assertions passed with the same images, among them `live-dashboard-edge` (the dashboard's headers at the edge), `live-frontend-hardening` and `live-no-secrets-in-logs`; `Production topology live smoke passed.` |

The Python suite and the repository checks are listed with their results in the step's completion
report and in `docs/architecture.md`; they do not test accessibility.

## 3. Checklist results (design section G, plan F.9 H)

"Both browsers" means the Chromium and Firefox projects of the e2e suite in the run of section 2.
axe runs the rules tagged `wcag2a`, `wcag2aa`, `wcag21a`, `wcag21aa` and `wcag22aa`
(`e2e/support.ts`, `AXE_TAGS`) and fails a test on any serious or critical violation; in the
verified run no scan reported a violation of any impact.

| Item | Result | Evidence |
|---|---|---|
| Skip link | Passed | `keyboard.spec.ts` `givenKeyboardOnly_whenCreatingTheFirstOrganization_thenSucceeds`: the first Tab focuses "Skip to main content", it is in the viewport, Enter moves focus to `main` and the next Tab lands on the page's first field; axe `bypass` (wcag2a) on every route in both browsers |
| Landmarks | Passed, with a gap | The journeys find the sidebar's `navigation` "Main" by role in both browsers, and the skip link's target is `main`. Gap: axe's `landmark-*` and `region` rules are tagged best-practice and are outside the run's tags, so no automated rule checks landmark uniqueness (owner: maintainer, 2026-12-10; covered by the screen-reader pass of section 6) |
| One `h1`, ordered headings | Passed | `a11y.spec.ts` `givenEveryRoute_whenScannedWithAxe_thenNoSeriousOrCriticalViolations` and `givenUnverifiedEmail_whenVerifyEmailAndAccountOpened_thenNoSeriousOrCriticalViolations`: exactly one visible `h1` and no skipped level on every scanned document, in both browsers (axe's `page-has-heading-one` and `heading-order` are best-practice rules, so the test checks the rendered headings itself) |
| Every control labelled | Passed | axe `label`, `button-name`, `select-name`, `link-name` (WCAG tags) on every route and state of section 4 in both browsers |
| Errors announced, focus to summary | Passed, with a gap | `a11y.spec.ts` `givenOrganizationAndAccountStatesAfterAnAction_…` and `givenProjectAndOperationsStatesAfterAnAction_…`: after each refused submission the error summary ("There is a problem") or the result has focus, then the state is scanned; the F.4 to F.7 journeys assert the error summaries and the `role="status"` texts; `test/live-regions.test.ts` checks that no stylesheet hides an empty live region. Gap: the checkout status of F.8 does not exist yet (owner: maintainer, with step F.8) |
| Visible focus | Passed | Every element Tab reaches in the nine keyboard journeys must have the design's outline of at least 2 px (`e2e/keyboard.ts`, `expectVisibleFocus`), in both browsers. Fixed in F.9 (`31910b6`): while the picker button inside a `datetime-local` field has focus, Chromium matches neither `:focus` nor `:focus-visible` on the field, which then showed only the browser's small ring around the icon; the field now keeps the ring through `:focus-within`, and the deliveries journey tabs through both date fields |
| Focus order | Passed | The nine keyboard journeys complete with Tab and Shift+Tab only, the sidebar before `main`; the dialogs move focus in (Cancel, "Stay signed in" or "Close" focused) and restore it to the trigger or to the result's status |
| Keyboard-only journeys | Passed for F.4 to F.7, gap for F.8 | `keyboard.spec.ts`, one test per journey, in both browsers: first organization; invitation, acceptance, role change and removal; rename, organization switcher and navigation drawer; project, API key creation and revocation; endpoint creation, subscription, disable and enable; delivery filters, replay and the event's data region; audit filter and a timestamp's tooltip; deactivation; account deletion. Gap: F.8's billing journeys (owner: maintainer, with step F.8) |
| Tables | Passed | Every table is `DataTable` (`<caption>`, `<th scope="col">`, row headers `<th scope="row">`); the journeys find each table by the name its caption gives it (`Members`, `Endpoints`, `Deliveries, newest first`, `Changes, newest first`); axe `th-has-data-cells` and `td-headers-attr` (wcag2a) on every list route in both browsers |
| No information by colour alone | Passed, with a gap | `test/labels.test.ts`: every invitation, delivery, attempt, cycle, endpoint and API key status has a text label; the deliveries journeys read the statuses as text ("Dead-lettered", "Delivered"); axe `link-in-text-block` (wcag2a). Gap: the visual review of badges and banners in forced-colours mode is manual (owner: maintainer, 2026-12-10; section 6) |
| Contrast | Passed | axe `color-contrast` (wcag2aa) on every route and state of section 4 in both browsers; the F.9 scans emulate reduced motion, so the 120 ms colour transitions are measured at their final colours |
| Reflow at 320 CSS px | Passed | `a11y.spec.ts`: no page-level horizontal scroll at 320 × 640 on every scanned document, in both browsers (`expectNoPageScroll`); the F.6 and F.7 specs keep the table-width checks |
| 200 % zoom | Passed, with a gap | `a11y.spec.ts`: no page-level horizontal scroll at 640 CSS px (1280 px at 200 %) on every scanned document, in both browsers. Gap: real browser zoom (rather than a 640 px viewport) is part of the manual pass (owner: maintainer, 2026-12-10; section 6) |
| Reduced motion | Passed | `a11y.spec.ts` `givenReducedMotionAndForcedColours_whenShellRendered_thenNoTransitionAndFocusRingKept`: with `no-preference` the button transition is 120 ms, with `reduce` it is 0 s, and scrolling is not smooth, in both browsers |
| Dialogs trap and restore focus | Passed | `idle.spec.ts` `givenIdleSession_whenWarningShown_thenExtendKeepsSession`: Tab and Shift+Tab stay inside the warning, a programmatic focus outside it returns to "Stay signed in", and focus returns to the previously focused skip link when it closes; `keyboard.spec.ts`: the confirmation dialogs focus Cancel, Escape closes them and focus returns to the trigger; the drawer moves focus to "Close navigation" and back to "Open navigation" |
| Time limits warn | Passed | `idle.spec.ts` (11 tests) and the unit tests of section 5, in both browsers |
| Content on hover or focus (1.4.13) | Passed | `organizations.spec.ts` `givenMembersPageInKolkata_whenJoinedTimeHovered_thenIcuTooltipStaysOnTheTooltipAndEscapeHidesIt` (hover); `keyboard.spec.ts` audit and endpoints journeys (focus: the tooltip shows, Escape hides it, focus stays). Fixed in F.9 (`e1abd91`): the rule that shows a timestamp's or a truncated value's tooltip on `:focus-visible` outranked the dismissed rule, so Escape did not hide a tooltip opened by keyboard focus; a browser probe against the previous stylesheet showed the tooltip still visible after Escape in both engines, and the journeys failed on it in Chromium before the fix |
| Target size (2.5.8) | Passed | axe `target-size` (wcag22aa) on every route and state of section 4 in both browsers |
| Forced colours | Passed, with a gap | `a11y.spec.ts` `givenReducedMotionAndForcedColours_…`: with forced colours emulated (the JUnit report records "emulated and checked" for both browsers) the focused button keeps an outline of at least 2 px. Gap: badges, banners and icons in a real forced-colours theme are reviewed manually (owner: maintainer, 2026-12-10; section 6) |

## 4. axe coverage and the Chromium-only states

Every page route of plan section 6 that exists before F.8 is scanned in a freshly loaded document
with seeded data, in both browsers (`e2e/routes.ts`, 19 documents: organizations, onboarding, the
organization's overview, settings, members, invitations, audit log and new project, the project's
overview, settings, API keys, endpoints, an endpoint, deliveries, a delivery and an event, the
account page, a not-found page, and the incomplete invitation link), then the signed-in invitation
page, a permission page, `/signed-out`, the expired sign-in, the loop breaker, `/verify-email` and
the unverified account page. The idle warning is scanned in its three forms (`idle.spec.ts`
`givenIdleWarning_whenScannedWithAxe_thenNoSeriousOrCriticalViolations`).

Before F.9 (on `e600a3d`), these 13 states were scanned in Chromium only, because Playwright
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

After F.9, all 13 states are scanned in Firefox too: `e2e/axe-states.ts` scans them live in
Chromium and, in Firefox, as a snapshot of the same DOM served at the page's own URL in a fresh
document (every field's current value written into the markup, scripts removed, so the page's own
stylesheets apply). The verified run's Firefox log lists all 13 snapshot scans and the idle
warning's three, each without a violation. The F.4 to F.7 specs keep their own Chromium-only scans
unchanged. The event above 64 KiB keeps its Firefox exclusion (section 7).

A snapshot is not the live document: it has no script, no focus and no `:focus-visible` state, and
a native `<dialog>` keeps its `open` attribute but not the top layer. Contrast, names, roles and
structure are what it checks.

## 5. The session-expiry warning (criterion M.3)

| Behaviour | Evidence |
|---|---|
| The earlier of the idle and absolute expiries, as a server-calculated duration | `test/session-store.test.ts` (`givenPeek_whenDeadlineRead_thenLastSeenUnchanged`, `givenDeadlineEqualToNow_whenRead_thenSessionEnded`, `givenTouchNearAbsoluteDeadline_whenDeadlineRead_thenAbsoluteLimitAndNotPostponed`); `test/idle-deadline.test.ts` (7 tests on a real BFF with a test clock) |
| Reading the deadline never touches the session | `givenPeek_whenDeadlineRead_thenLastSeenUnchanged` (unit, the store's last activity and LRU order unchanged); the standalone check `givenSignedIn_whenIdleDeadlineReadThenExtended_thenReadLeavesTheSessionAndExtendTouchesIt` against the built server (no deadline moved, no console call, no token refresh) |
| Extending is an Origin-checked Server Action that cannot postpone the absolute expiry | standalone check `givenIdleActions_whenPostedCrossOriginOrForAnUnknownSession_thenForbiddenOrEnded` (cross-origin 403); `test/idle-deadline.test.ts` (six minutes left before and after an extension near the absolute deadline); `idle.spec.ts` `givenIdleDeadlineBeyondAbsoluteExpiry_whenWarningDue_thenWarnAtAbsoluteDeadline` and `givenAbsoluteTimeoutReached_whenExtendClicked_thenSignedOut` |
| A monotonic browser countdown; browser clock skew changes nothing | `idle.spec.ts` `givenBrowserClockOneHourAhead_whenSessionActive_thenNoRedirectLoopAndWarningOnServerDuration`, `givenBrowserClockOneHourBehind_whenSessionExpires_thenWarningAndServerConfirmedRedirect`, `givenLocalCountdownZeroAndPositiveServerDuration_whenRechecked_thenRearmedWithoutRedirect`, `givenClientNavigationWithinIdleWindow_whenWarningDue_thenNoDialog`; the unit tests of `test/idle-session.test.ts` (28 tests with independently moved monotonic and wall clocks) |
| On `visibilitychange`, persisted `pageshow` and a watchdog wake, stale answers are discarded and the dialog stays closed until the post-resume check | `idle.spec.ts` `givenFrozenPerformanceNowAcrossSimulatedSleep_whenVisibilityChangesToVisible_thenDialogHiddenUntilPostResumeDeadlineAndExpiredRedirects`, `givenBfcacheRestore_whenPageshowPersistedFires_thenStaleDeadlineDiscardedAndFreshDeadlineChecked`, `givenVisibleTabSleepWithoutVisibilityOrPageshowEvents_whenWallClockJumpsPastDeadline_thenWatchdogDetectsWakeHidesDialogAndRedirectsOnExpiredCheck`, each holding a pre-resume answer and releasing it after the resume |
| Red first | The e2e red-first runs were not made against the parent commit's image (it has no idle warning to fail on). Their unit analogues were: removing `IdleMonitor`'s epoch guard made the frozen-sleep and bfcache unit tests fail, and disabling its drift watchdog made the watchdog, wall-clock-set-back and post-wake unit tests fail; the source was restored before the verified run. No mutation was made for the skew tests |

The e2e stack's server clock cannot be moved, so `e2e/idle-actions.ts` runs the two actions for
real and rewrites the duration in their answers (a wire form the standalone check proves on the
build); where the server must answer "ended", the BFF session is ended for real. The plan's F.9
implementation record describes this.

## 6. Manual checks: PENDING

**Screen-reader pass: PENDING, owned by the maintainer.** An agent cannot operate NVDA or
VoiceOver, so no screen-reader result exists for this commit. Script (NVDA with Firefox on
Windows, or VoiceOver with Safari on macOS), on the e2e stack or the beta host with a test user:

1. Sign in, then press Tab once: "Skip to main content" is announced; Enter moves the reading
   position to the page's heading.
2. List the landmarks (NVDA: D; VoiceOver rotor: Landmarks): banner, navigation "Main",
   navigation "Breadcrumb", main, and on list pages navigation "Pagination"; each exactly once.
3. List the headings (NVDA: H; rotor: Headings) on the organization overview, a project, the
   deliveries list and a delivery: one level 1 heading, then levels 2 and 3 in order.
4. On the invitations page, submit the form empty: the error summary is read and focused, each link
   moves to its field, and the field reads its label, its error and its invalid state.
5. Create an API key: the one-time secret's warning is read; after "Done" the status "API key …
   created. The key is no longer shown." is read once, and the secret is never read from a live
   region.
6. Open a list with timestamps (members, deliveries, audit log): Tab to a time; its relative text
   and its exact time (the description) are read; Escape hides the tooltip and focus stays.
7. Open a table (deliveries): the caption is read as the table's name; moving between cells reads
   the column and row headers.
8. Open a confirmation dialog (revoke a key, remove a member): its title and description are read,
   Cancel is focused, Tab stays inside, Escape closes it and focus returns to the trigger.
9. Leave a page open until two minutes before the idle limit (or shorten the idle timeout on a
   test stack): the warning is announced with its title and text, "Stay signed in" is focused,
   and after it focus returns to where it was.
10. Switch the operating system to a forced-colours theme (Windows High Contrast, or macOS
    "Increase contrast"): badges, banners, icons and the focus ring stay visible; then zoom the
    browser to 200 % at 1280 px and repeat step 3 without horizontal scrolling.

Record the assistive technology, browser, operating system and versions, the commit, and each
step's outcome as an addendum below this record.

**Accessibility review by a second person: PENDING, owned by the maintainer.** The plan's
review by a second person has not taken place; the reviewer reads this record against the
Playwright report of the run in section 2 and adds the outcome as a dated addendum.

## 7. Accepted gaps

| Gap | Owner | Date | Condition to close it |
|---|---|---|---|
| F.8's billing and usage routes, their keyboard journeys and the checkout status's live region are not covered (F.8 does not exist yet) | maintainer | 2026-12-10 | step F.8 adds them to `e2e/routes.ts`, `a11y.spec.ts` and `keyboard.spec.ts` |
| `app/error.tsx` and `app/global-error.tsx` are not scanned: the stack offers no way to make a render throw without a fault injected into the image | maintainer | 2026-12-10 | a test-only fault route, or the screen-reader pass with a stopped backend |
| The event above 64 KiB keeps its data region excluded from the Firefox scan (Playwright 1.65.2's content-process crash) | maintainer | 2026-12-10 | a Playwright release whose Firefox scans it without crashing |
| Real bfcache restores and real device sleep are not exercised: the tests dispatch `pageshow` with `persisted` and freeze `performance.now()` with Playwright's clock | maintainer | 2026-12-10 | the manual pass on a laptop that sleeps with the dashboard open |
| WebKit (Safari) is not a project of the suite | maintainer | 2026-12-10 | adding a WebKit project, or the VoiceOver and Safari pass of section 6 |
| The effect of decision Q-D8 (every list timestamp is a Tab stop) on the number of Tab presses in long lists is not measured; the journeys allow up to 120 presses to one control | maintainer | 2026-12-10 | the second-person review decides whether lists need a skip mechanism |
| Landmark rules and the manual forced-colours and 200 % zoom checks (section 3) | maintainer | 2026-12-10 | the screen-reader pass of section 6 |

## 8. Earlier e2e runs on this branch

The verified run is the third. The first two ran on earlier commits of the branch and failed; their
failures were fixed by the commits between them:

- First run: 13 failures in 182 main-phase tests (the backend-401 phase did not run). The idle
  warning's hydration read, a Server Action POST to the page's own URL, was caught by tests that
  capture, await or count the page's own action and by two network logs whose bodies it left
  unreadable; the event data route answers `application/json`, not text; the keyboard helper
  tabbed while a route's streamed segment was still hidden (it is revealed only once input
  pauses) and held a stale element handle; a status the page focused itself failed the focus-ring
  check. Fixed in `83c968b`, `e86526f`, `a74bbaa` and `43b69e3` (tests only).
- Second run: 5 failures in 182 main-phase tests (the backend-401 phase did not run). Two were
  product gaps, fixed in `31910b6` (the date field's focus ring) and `e1abd91` (Escape on a
  focus-opened tooltip); three were Playwright 1.65.2's Firefox not wrapping Tab past the last
  element, fixed in `0b3a81e` (Shift+Tab to a control before the focus).

## 9. NOT VERIFIED

- The manual screen-reader pass (NVDA with Firefox or VoiceOver with Safari): not done, PENDING
  with the maintainer (section 6).
- The accessibility review by a second person: not done, PENDING with the maintainer (section 6).
- Real browser zoom at 200 %, a real forced-colours theme, real bfcache restores and real device
  sleep: emulated only (sections 3 and 7).
- WebKit and Safari: not run.
- `app/error.tsx` and `app/global-error.tsx`: not scanned.
- F.8's routes and journeys: not implemented yet.
- CI: no GitHub Actions run covers this commit (the branch is not pushed).
- The red-first e2e runs against the parent commit's image: not made; the unit mutation runs of
  section 5 stand in for them, and no mutation covered the skew tests.
- Image vulnerability scans (Trivy) and the OWASP dependency check: not run for this step.
