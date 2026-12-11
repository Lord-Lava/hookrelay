# PR #73 dashboard accessibility verification

**Status on 2026-12-10:** the member-removal dialog's Chromium regression that the maintainer's local run found is fixed, and a later run of the whole suite on the fixed tree passed in both browsers: 101 main Playwright tests and one backend-401 test per browser, with no failure, error or skip (the [F.9 verification record](dashboard-accessibility.md#2-commands-and-results), section 2). The Firefox crash of CI's every-route scan is mitigated by scanning every document as a copy in Firefox; whether that removes the crash in CI is pending until CI runs cover the fixed tree. The Windows Firefox and NVDA pass and the second-person accessibility review are pending.

**Update on 2026-12-11:** the maintainer ran the checklist below in Firefox on main (section [Maintainer's browser run of 2026-12-11](#maintainers-browser-run-of-2026-12-11)). Items 2 to 9 passed in the browser, item 10 passed as a 640 CSS px reflow surrogate and item 11 with emulated forced colours. Item 1 found a focus-order defect: the Tab after the skip link sometimes reached the footer instead of the page's first control. It is fixed. Native 200 % zoom, a Windows Contrast theme, NVDA speech and virtual cursor, and the second-person review are still pending.

## Scope and revisions

[PR #73](https://github.com/Lord-Lava/hookrelay/pull/73) implements F.9 of the dashboard plan. It covers WCAG 2.2 AA checks on the dashboard routes through F.7, keyboard navigation, response headers, and the session-expiry warning. The branch's [F.9 verification record](dashboard-accessibility.md) contains the evidence for the current tree, the absolute-session-limit decision, and the VoiceOver and Safari script in section 7; the NVDA checklist below is its Windows counterpart.

This record has two parts. The maintainer's local runs, in the next section, used the pull request's tree before the fixes of its review: an earlier F.9 build whose `frontend/`, `backend/src/`, `backend/Dockerfile`, `docker-compose.yml`, `config/`, `deploy/` and `scripts/verify-dashboard-e2e.py` matched that head, with the 98-test suite. The fixes of the pull request's review and of the two defects below were then added as new commits, and the F.9 verification record describes the run on that tree. Commits are named by their content here, not by hash, because they are applied again onto the pull request's head. [PR commits](https://github.com/Lord-Lava/hookrelay/pull/73/commits)

## Local test results before the fixes

The runs used x86-64 WSL2 and Docker Desktop, Playwright 1.65.2 in the suite's digest-pinned Linux image, real Keycloak 26.8.2, PostgreSQL 18.7, and RabbitMQ 4.4.1. The Playwright browser projects used isolated fixture data.

| Check | Command or method | Result |
| --- | --- | --- |
| Locked frontend install | `npm ci --ignore-scripts --engine-strict=false --no-audit --no-fund` in `frontend/` | Passed on host Node 24.10.0. The engine override applied to this install. The checks below ran in the pinned Node 26.13.0 image. |
| Frontend lint, types, and unit tests | `npm run lint && npm run typecheck && npm test` in the pinned Node 26.13.0 container with networking disabled | Passed. 864 tests, zero failures and zero skips. |
| Frontend dependency and repository checks | `python3 scripts/check-frontend.py --require-installed` | Passed. |
| Container builds | `docker build` from `backend/`, `frontend/`, `deploy/keycloak/`, and `deploy/postgres/` | All four Dockerfiles built successfully, tagged `:pr73` locally. |
| Production topology smoke | `python3 scripts/verify-compose-prod.py --live` with the four PR images | Passed 27 static rules and 29 live assertions on a disposable Compose stack. |
| Main dashboard Playwright suite | `python3 scripts/verify-dashboard-e2e.py` with the four PR images | Exit 1. 195 of 196 passed in 13.2 minutes. Firefox 98/98, Chromium 97/98, zero errors and zero skips in JUnit. The failure was `givenKeyboardOnly_whenInvitingAcceptingAndManagingAMember_thenSucceeds`. |
| Backend-401 Playwright phase | Same harness with its phase loop restricted to `backend-401` in memory | Exit 0. JUnit recorded one passed case per browser. A fresh sign-in followed by a backend 401 produced the error page without a redirect loop. The separate run's log scan passed across 16 captures. The harness's final generic banner still prints both phases' expected test counts. |
| Full-suite log scan | End of the combined Playwright harness | Not reached in this run: the main-phase failure stopped the combined run before the final scan, and the separate backend-401 run had no main-phase generated keys to scan. The run on the fixed tree passed it (the F.9 record, section 2). |

The main run emitted 118 Chromium and 105 Firefox axe scan records, plus 15 dialog-contrast measurements in each browser. The emitted scans reported zero violations, with eight incomplete checks across the live-state and snapshot scans. All 30 dialog-contrast measurements completed without violations or incomplete results. The Firefox scan still excludes the large event's data region because Playwright 1.65.2 can crash Firefox on that state. These are results for the scanned states. [F.9 scan coverage](dashboard-accessibility.md#4-axe-coverage-and-the-chromium-only-states)

### Focused Playwright checks

| Check | Result |
| --- | --- |
| Fresh Firefox sign-in on the manual fixture | Passed. Firefox stored the localhost login cookie and reached **Your organizations**. An earlier interactive callback returned `login_expired`; the fresh browser run did not reproduce it. |
| Firefox skip link, landmarks, headings, and table semantics | Passed. Focus moved from the skip link to `main` and then to a control inside it. Named landmarks, one level-one heading with ordered subheadings, delivery table name, header roles, and pagination were present. |
| Firefox form errors and timestamps | Passed. The invitation summary took focus and its error link focused the invalid email field. Member timestamps exposed UTC text, the exact-times toggle worked, and Escape hid the hovered tooltip. |
| Firefox API key and confirmation dialog | Passed. The one-time warning appeared, the key value was absent from live regions, and **Done** removed the warning and produced the status message. The dialog focused **Cancel**, Tab reached **Revoke key**, and Escape returned focus to the trigger. The test-created key was revoked after the check. |
| Firefox reflow and forced-colors emulation | Passed. Deliveries and Audit log fit within a 640 CSS-pixel viewport. With forced colors emulated, the active sidebar item's border differed from other items and the dialog kept a solid edge. |
| Firefox idle warning on a real clock | Passed. With `HOOKRELAY_SESSION_IDLE_SECONDS=300`, the warning appeared 182 seconds after sign-in and focused **Stay signed in**. Enter dismissed the warning and the session remained valid after reload. |
| Chromium repeated Escape and reopen | Failed on iteration 29 of a 30-cycle attempt. A delayed `close` event arrived while the dialog was open again and a second close followed. Fixed since (next section). |

### Chromium regression and its fix

1. Sign in as the seeded organization owner and open **Members**.
2. Focus **Remove Sample Member 1** and press Enter. **Cancel** should receive focus.
3. Press Escape. Focus should return to **Remove Sample Member 1**.
4. Immediately press Enter. The dialog should reopen and keep focus on **Cancel**.
5. Repeat the cancel and reopen sequence if the first attempt succeeds. The failed test stopped before confirming any removal.

The repository journey failed at the focus assertion immediately after the second Enter. The focused trace captured `keydown Enter` with `dialog.open === false`, then `close` with `dialog.open === true`, and finally `close` with `dialog.open === false`: the close event queued by the Escape was delivered after the dialog had opened again, and `ConfirmDialog`, which read its current `open` prop, took it for a close the browser made on its own and cancelled the new dialog.

**Fix.** A close event delivered while the dialog is shown again belongs to the earlier opening and is ignored; a close the browser makes while the dialog should stay open is still reported as a cancel (`frontend/src/components/ConfirmDialog/close-event.ts`, unit-tested in `frontend/test/confirm-dialog-close.test.ts`). The member journey of `keyboard.spec.ts` now presses Escape and at once Enter three times in a row, and the dialog must be open with **Cancel** focused after each round. A browser probe against the built server showed the defect before the fix (five rounds, the dialog closed every time in Chromium, open in Firefox) and both browsers keeping it open after it; the suite's run on the fixed tree passed the journey in both browsers.

## Firefox crash in CI's every-route scan

The pull request's CI run 48558675283 failed only `[firefox] a11y.spec.ts givenEveryRoute_whenScannedWithAxe…` with `frame.evaluate: Page crashed` during the live axe scan of the endpoint page. It passed locally in both browsers: it is Playwright 1.65.2's intermittent Firefox content-process crash, which F.9 already avoided for the states after typing by scanning a copy of the DOM in a fresh document. Firefox first scanned the every-route documents and the permission, signed-out, expired sign-in, loop-breaker and unverified pages that way too; when the same crash failed main's CI run 48557313244 in `operations-accessibility.spec.ts`, whose scans were still live in Firefox, the decision moved into the suite's one scan helper (`expectNoSeriousAxeViolations` of `frontend/e2e/support.ts`), so every Firefox scan of every spec runs on a copy, guarded by `frontend/test/e2e-axe-guard.test.ts`. Chromium scans everything live, the reflow is measured on the live page first, no route or state is excluded beyond the large event's data region, and no scan is retried. This is a mitigation: the crash is intermittent and never occurred locally, so only CI runs on the fixed tree can confirm it. [F.9 scan coverage](dashboard-accessibility.md#4-axe-coverage-and-the-chromium-only-states)

## Windows Firefox and NVDA checklist

Use a disposable local test stack (the production Compose topology with seeded test data: an organization, a project, members, deliveries and audit rows) with the dashboard and Keycloak published on loopback only, and open the dashboard's `/organizations` page in Windows Firefox. Sign in as the synthetic owner whose login the stack's setup wrote on the verification workstation; never commit that login, and keep passwords, API key values, and screenshots containing them out of the results.

If Firefox shows **Sign-in expired**, open a fresh private window at the dashboard URL and complete the new sign-in in the same tab. Use `localhost` throughout. A callback URL belongs to the sign-in attempt that created it.

Record the date, Windows version, Firefox version, NVDA version, the tree verified (described in words), and pass or fail for each row. NVDA's Elements List is **NVDA+F7**. In Browse Mode, use **H** for headings, **D** for landmarks, **T** for tables, and the arrow keys to read. **NVDA+Space** switches Browse Mode and Focus Mode. NVDA's Speech Viewer is available from **Tools**. The eleven rows match the eleven steps of the VoiceOver and Safari script in section 7 of the F.9 record.

| # | Action | Expected | Outcome |
| --- | --- | --- | --- |
| 1 | On the organization overview, press Tab, Enter on the skip link, then Tab again. | NVDA announces **Skip to main content** as a link. Focus reaches main and the next Tab reaches a control there. | Browser: failed on 2026-12-11 (the next Tab sometimes reached the footer), fixed since; NVDA: pending |
| 2 | Inspect landmarks on the organization overview and on a paged list. | Exactly one banner, **Main** navigation, **Breadcrumb** navigation, and main. A paged list also exposes **Pagination**. | Browser: passed on 2026-12-11; NVDA: pending |
| 3 | Inspect headings on the organization and project overviews, Deliveries, a delivery detail, and API keys with `?cursor=x`. | One level-one heading and no skipped level on each page. | Browser: passed on 2026-12-11; NVDA: pending |
| 4 | On Invitations, submit the empty form and follow an error-summary link. | **There is a problem** is announced promptly. The link focuses its field, whose label, invalid state, and error can be heard. | Browser: passed on 2026-12-11; NVDA: pending |
| 5 | Create a disposable API key. Listen for the warning, then activate **Done**. | The warning is announced. The key is spoken only when navigating to it. **Done** announces once that the key was created and is no longer shown. | Browser: passed on 2026-12-11; NVDA: pending |
| 6 | On Members, read a relative time. Hover a timestamp and press Escape, then use **Show exact times in Members**, twice. | The relative time and exact local and UTC times can be read. Individual times are skipped by Tab. Escape hides the tooltip. The toggle announces **Exact times shown** and changes to **Show relative times in Members**; pressed again, it announces **Exact times hidden**. | Browser: passed on 2026-12-11; NVDA: pending |
| 7 | On Deliveries, find the table with **T** and move among cells with **Ctrl+Alt+Arrow**. | NVDA announces the table name and dimensions, and gives the corresponding column and row header context. | Browser: passed on 2026-12-11; NVDA: pending |
| 8 | Open **Revoke** on the disposable key. Tab forward and backward, try reading behind the dialog, then press Escape, and at once Enter. | NVDA announces the dialog title and effect. Focus starts on **Cancel** and stays within the dialog or browser chrome. Background content is unavailable to the virtual cursor. Escape returns focus to **Revoke**, and Enter opens the dialog again with focus on **Cancel**. Revoke the test key at the end. | Browser: passed on 2026-12-11; NVDA: pending |
| 9 | On a test stack running with `HOOKRELAY_SESSION_IDLE_SECONDS=300` (as step 9 of the VoiceOver script), sign out and back in. Leave the dashboard focused and untouched for about three minutes. Wait 30 more seconds before pressing Enter (or Escape, which also stays signed in). | NVDA announces the warning and focuses **Stay signed in**. The countdown does not repeat in speech. The extension keeps focus while pending, then the dialog closes and returns focus. | Browser: passed on 2026-12-11; NVDA: pending |
| 10 | At actual 200% Firefox zoom in a 1280 px window, inspect Deliveries and Audit log and repeat the heading check. | The page has no sideways scroll. A wide table can scroll within its frame. Heading order is preserved. | Pending (a 640 CSS px reflow surrogate passed on 2026-12-11) |
| 11 | Turn on a Windows Contrast theme and inspect the sidebar, a dialog, badges, banners, and keyboard focus in Firefox. | The current navigation item, dialog edge, status indicators, and focus ring remain visible. | Pending (emulated forced colours passed on 2026-12-11) |

## Maintainer's browser run of 2026-12-11

The maintainer ran the eleven checks of the checklist above in Firefox 159.0 with Playwright 1.65.2; the repeated Escape and Enter cycles of item 8 ran in Playwright's Chromium, as the maintainer reported them. The run recorded no screen-reader results. The stack was the local seeded stack (the production Compose topology with seeded test data) with a five-minute idle session (`HOOKRELAY_SESSION_IDLE_SECONDS=300`). The dashboard was main at commit fdef78b4. Results are for that revision and these checks only.

| # | Check | Result |
| --- | --- | --- |
| 1 | Skip link, then Tab | **Failed, fixed since.** The maintainer opened **Accessibility test organization** directly and pressed Tab, which focused **Skip to main content**. Enter left the address ending in `#main` with focus on `main`. The Tab right after it should reach the breadcrumb's **Organizations** link, the first control in main. Sometimes it reached **Third-party notices** instead, the footer link and the last control in main. A focused trace missed in 1 of 12 attempts with an immediate Tab and in 0 of 12 with a 200 ms pause before it, with the focus sequence skip link, `main`, **Third-party notices**. |
| 2 | Landmarks | Passed in the browser. |
| 3 | Headings | Passed in the browser. |
| 4 | Form errors | Passed in the browser. |
| 5 | One-time API key | Passed in the browser. |
| 6 | Timestamps | Passed in the browser. |
| 7 | Deliveries table | Passed in the browser. |
| 8 | Confirmation dialog | Passed in Firefox, and 30 cycles of Escape followed at once by Enter passed in Chromium (the browser of the earlier regression). |
| 9 | Idle warning | Passed in the browser. The warning appeared after about 180 seconds, kept focus while its request ran, and returned focus when it closed. |
| 10 | 200 % zoom | Passed as a surrogate only: Deliveries and Audit log reflowed at 640 CSS px. Automation could not set Firefox's native 200 % zoom, which stays pending. |
| 11 | Forced colours | Passed with emulated forced colours. A native Windows Contrast theme stays pending. |

**Item 1, cause and fix.** A probe loaded the organization overview 30 times per browser against the e2e stack and pressed Tab, Enter and Tab with no pause. It recorded the page's events and when the page's content entered `main`. Firefox missed 2 of 30, and in both misses the content entered `main` about 300 ms after Firefox's first frame, after the Tab. In every hit it entered in that first frame. `main` was never replaced, and the hash change removed nothing from it.

The page arrives one console call after the shell, behind its loading skeleton (`loading.tsx`). React's streaming runtime reveals a Suspense boundary that completes after the first paint no sooner than 300 ms after that paint. So when Firefox painted between the shell and the page, the page stayed hidden for those 300 ms although it had been received. In that window `main` held no control but the footer. A later probe saw the same late reveal once in Chromium.

The fix is in the shell (design D.1). A plain Tab on `main` itself, while a loading skeleton is in it and the browser's next stop would leave the page's content, waits for the page and then focuses the page's first control. The wait lasts at most 1 s; then the first control in `main` is focused, where Chromium and Firefox would have sent the Tab (the footer while the skeleton stays). It also ends as soon as a control of the page comes before a skeleton that remains. A second Tab during the wait or Shift+Tab is the browser's own at once, focus that moved elsewhere meanwhile stays where it is, and with a control of the page before the skeleton nothing waits. With the page shown, Tab is always the browser's own. The skip link, its target and what it announces are unchanged. Known limit: the binding exists only once the shell has hydrated, so a Tab before that is the browser's own and can still reach the footer.

With the fix, the same probe missed in 0 of 40 rounds in each browser, one round in each through the wait. In `keyboard.spec.ts`, one test holds the page behind a skeleton in the document and proves the wait, a second Tab, a header before the skeleton, and the 1 s limit (Playwright's clock). Another loads the overview 10 times with the skip link and an immediate Tab, each round once the shell is bound, and every round must reach the breadcrumb's first link. The first version of that loop (30 rounds) failed on the unfixed image in Firefox (one round reached the footer) and passed with the fix. The suite's runs on this tree are recorded in section 2 of the [F.9 record](dashboard-accessibility.md#2-commands-and-results). The fix is verified by the e2e suite only; the manual re-check of item 1 belongs to the NVDA pass.

**Still pending:** native Firefox 200 % zoom, a Windows Contrast theme, NVDA speech and virtual cursor (the NVDA column of every row above), and the second-person review.

## CI and remaining evidence

- The earlier Verify run first stopped at the image job after a Maven Central HTTP 429. The rerun's image job passed. Its `frontend-e2e` job was cancelled during the suite, so that run did not produce a completed browser result. [Earlier Verify run](https://github.com/Lord-Lava/hookrelay/actions/runs/48550260117) · [Cancelled browser job](https://github.com/Lord-Lava/hookrelay/actions/runs/48550260117/job/149179273356)
- The Verify run 48558675283, on the tree before the fixes, failed only Firefox's every-route scan with the page crash described above. No CI run covers the fixed tree yet; its suite has 101 main tests and one backend-401 test per browser. [Latest PR checks](https://github.com/Lord-Lava/hookrelay/pull/73/checks)
- A second human reviewer still needs to compare the current PR's verification record with its completed Playwright report and add a dated result. Review both browser projects, the fixed Chromium regression, test and skip counts, the Firefox copies and the Firefox scan exclusion, and the manual checklist.
- Native Windows zoom, contrast, NVDA speech, and virtual-cursor behavior are pending as recorded above (the maintainer's browser run of 2026-12-11 covered their surrogates only). Safari or WebKit, real device sleep, and a real back/forward-cache restore were outside these runs. The F.9 record also tracks coverage gaps for loading and certain error states, and for F.8 billing routes. [Accepted gaps](dashboard-accessibility.md#8-accepted-gaps)
- The maintainer's runs did not include the standalone-server test suite, a dependency vulnerability scan, or a container vulnerability scan. The runs on the fixed tree included the standalone-server tests, and the run before the independent review of the fixes the npm audit gate and the registry signature audit (the lock file is unchanged since); container vulnerability scans and the OWASP dependency check were not run for this step ([F.9 record, section 11](dashboard-accessibility.md#11-not-verified)).

## Re-run and evidence

From the PR worktree root, with the four local images and locked frontend dependencies installed, run the same harness commands used for the local results above.

```bash
python3 scripts/verify-compose-prod.py --live \
  --image hookrelay-backend:pr73 --postgres-image hookrelay-postgres:pr73 \
  --keycloak-image hookrelay-keycloak:pr73 --frontend-image hookrelay-frontend:pr73

python3 scripts/verify-dashboard-e2e.py \
  --image hookrelay-backend:pr73 --postgres-image hookrelay-postgres:pr73 \
  --keycloak-image hookrelay-keycloak:pr73 --frontend-image hookrelay-frontend:pr73
```

The focused checks ran the Playwright test runner in the same pinned Playwright image with a separate configuration and a temporary fixture whose credentials were mounted from the verification workstation, never committed. The evidence of these runs stays on that workstation and is not part of the repository: the main and backend-401 phases' HTML reports and JUnit files and their console output, the focused Firefox checks, the timed Firefox idle-warning result, the Chromium close-event trace, the frontend checks and the production topology smoke. Each may expire with the workstation's temporary files; the results above are what they showed.
