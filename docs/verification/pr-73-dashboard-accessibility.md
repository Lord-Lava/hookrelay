# PR #73 dashboard accessibility verification

**Status on 2026-12-10:** Firefox passed all 98 main Playwright tests. Chromium passed 97 of 98, with a reproducible keyboard regression in the member-removal dialog. The two backend-401 tests passed in a separate run. The Windows Firefox and NVDA pass and the second-person accessibility review are pending.

## Scope and revisions

[PR #73](https://github.com/Lord-Lava/hookrelay/pull/73) implements F.9 of the dashboard plan. It covers WCAG 2.2 AA checks on the dashboard routes through F.7, keyboard navigation, response headers, and the session-expiry warning. The branch's [F.9 verification record](https://github.com/Lord-Lava/hookrelay/blob/a76b9b08eddde28151b82e53155b614d5354f09c/docs/verification/dashboard-accessibility.md) contains the baseline evidence, the absolute-session-limit decision, and the original manual script in section 7. Its earlier successful run had 97 main tests per browser. This follow-up exercised the expanded 98-test suite.

The local images and tests used `bf3f42c9b8e4d8ea1584a4a44876d8bd10b3b5a8` in a detached worktree. The PR head at this update is `a76b9b08eddde28151b82e53155b614d5354f09c`, with the same Git tree as the intervening `531dd719462bee86e9234b062efe3941dd170520`. A diff from the tested commit to the current head found no changes in `frontend/`, `backend/src/`, `backend/Dockerfile`, `docker-compose.yml`, `config/`, `deploy/`, or `scripts/verify-dashboard-e2e.py`. The full trees differ in inherited CI, Gradle build configuration, scripts, and documentation. The local results apply to the tested build and source paths. [PR commits](https://github.com/Lord-Lava/hookrelay/pull/73/commits)

## Local test results

The runs used x86-64 WSL2 and Docker Desktop, Playwright 1.65.2 in the suite's digest-pinned Linux image, real Keycloak 26.8.2, PostgreSQL 18.7, and RabbitMQ 4.4.1. The Playwright browser projects used isolated fixture data.

| Check | Command or method | Result |
| --- | --- | --- |
| Locked frontend install | `npm ci --ignore-scripts --engine-strict=false --no-audit --no-fund` in `frontend/` | Passed on host Node 24.10.0. The engine override applied to this install. The checks below ran in the pinned Node 26.13.0 image. |
| Frontend lint, types, and unit tests | `npm run lint && npm run typecheck && npm test` in the pinned Node 26.13.0 container with networking disabled | Passed. 864 tests, zero failures and zero skips. |
| Frontend dependency and repository checks | `python3 scripts/check-frontend.py --require-installed` | Passed. |
| Container builds | `docker build` from `backend/`, `frontend/`, `deploy/keycloak/`, and `deploy/postgres/` | All four Dockerfiles built successfully. Local tags were `hookrelay-backend:pr73`, `hookrelay-frontend:pr73`, `hookrelay-keycloak:pr73`, and `hookrelay-postgres:pr73`. |
| Production topology smoke | `python3 scripts/verify-compose-prod.py --live` with the four PR images | Passed 27 static rules and 29 live assertions on a disposable Compose stack. |
| Main dashboard Playwright suite | `python3 scripts/verify-dashboard-e2e.py` with the four PR images | Exit 1. 195 of 196 passed in 13.2 minutes. Firefox 98/98, Chromium 97/98, zero errors and zero skips in JUnit. The failure was `givenKeyboardOnly_whenInvitingAcceptingAndManagingAMember_thenSucceeds`. |
| Backend-401 Playwright phase | Same harness with its phase loop restricted to `backend-401` in memory | Exit 0. JUnit recorded one passed case per browser. A fresh sign-in followed by a backend 401 produced the error page without a redirect loop. The separate run's log scan passed across 16 captures. The harness's final generic banner still prints both phases' expected test counts. |
| Full-suite log scan | End of the combined Playwright harness | Pending. The main-phase failure stopped the combined run before the final scan. The separate backend-401 run had no main-phase generated keys to scan. |

The main run emitted 118 Chromium and 105 Firefox axe scan records, plus 15 dialog-contrast measurements in each browser. The emitted scans reported zero violations, with eight incomplete checks across the live-state and snapshot scans. All 30 dialog-contrast measurements completed without violations or incomplete results. The Firefox scan still excludes the large event's data region because Playwright 1.65.2 can crash Firefox on that state. These are results for the scanned states. [F.9 scan coverage](https://github.com/Lord-Lava/hookrelay/blob/a76b9b08eddde28151b82e53155b614d5354f09c/docs/verification/dashboard-accessibility.md#4-axe-coverage-and-the-chromium-only-states)

### Focused Playwright checks

| Check | Result |
| --- | --- |
| Fresh Firefox sign-in on the manual fixture | Passed. Firefox stored the localhost login cookie and reached **Your organizations**. An earlier interactive callback returned `login_expired`; the fresh browser run did not reproduce it. |
| Firefox skip link, landmarks, headings, and table semantics | Passed. Focus moved from the skip link to `main` and then to a control inside it. Named landmarks, one level-one heading with ordered subheadings, delivery table name, header roles, and pagination were present. |
| Firefox form errors and timestamps | Passed. The invitation summary took focus and its error link focused the invalid email field. Member timestamps exposed UTC text, the exact-times toggle worked, and Escape hid the hovered tooltip. |
| Firefox API key and confirmation dialog | Passed. The one-time warning appeared, the key value was absent from live regions, and **Done** removed the warning and produced the status message. The dialog focused **Cancel**, Tab reached **Revoke key**, and Escape returned focus to the trigger. The test-created key was revoked after the check. |
| Firefox reflow and forced-colors emulation | Passed. Deliveries and Audit log fit within a 640 CSS-pixel viewport. With forced colors emulated, the active sidebar item's border differed from other items and the dialog kept a solid edge. |
| Firefox idle warning on a real clock | Passed. With `HOOKRELAY_SESSION_IDLE_SECONDS=300`, the warning appeared 182 seconds after sign-in and focused **Stay signed in**. Enter dismissed the warning and the session remained valid after reload. |
| Chromium repeated Escape and reopen | Failed on iteration 29 of a 30-cycle attempt. A delayed `close` event arrived while the dialog was open again and a second close followed. |

### Chromium reproduction

1. Sign in as the seeded organization owner and open **Members**.
2. Focus **Remove Sample Member 1** and press Enter. **Cancel** should receive focus.
3. Press Escape. Focus should return to **Remove Sample Member 1**.
4. Immediately press Enter. The dialog should reopen and keep focus on **Cancel**.
5. Repeat the cancel and reopen sequence if the first attempt succeeds. The failed test stopped before confirming any removal.

The repository journey failed at the focus assertion immediately after the second Enter. The focused trace captured `keydown Enter` with `dialog.open === false`, then `close` with `dialog.open === true`, and finally `close` with `dialog.open === false`. `ConfirmDialog` handles close events using the current React `open` prop, which is consistent with a stale close event cancelling a newly opened dialog. A fix and a green run of the keyboard regression are pending. [Failing assertion](https://github.com/Lord-Lava/hookrelay/blob/a76b9b08eddde28151b82e53155b614d5354f09c/frontend/e2e/keyboard.spec.ts#L108-L119) · [Close handler](https://github.com/Lord-Lava/hookrelay/blob/a76b9b08eddde28151b82e53155b614d5354f09c/frontend/src/components/ConfirmDialog/ConfirmDialog.tsx#L58-L91)

## Windows Firefox and NVDA checklist

The prepared test stack is the Compose project `hookrelay-pr73-manual`. It was healthy at this update. In Windows Firefox, open [the local dashboard](http://localhost:3001/organizations). The dashboard and Keycloak are published on loopback only. The seeded organization, project, members, deliveries, and audit rows are disposable. Read the synthetic owner login from WSL with `cat /tmp/hookrelay-pr73-manual.S6O7b3/login.txt`. Keep passwords, API key values, and screenshots containing them out of the results.

If Firefox shows **Sign-in expired**, open a fresh private window at the dashboard URL and complete the new sign-in in the same tab. Use `localhost` throughout. A callback URL belongs to the sign-in attempt that created it.

Record the date, Windows version, Firefox version, NVDA version, image revision, and pass or fail for each row. NVDA's Elements List is **NVDA+F7**. In Browse Mode, use **H** for headings, **D** for landmarks, **T** for tables, and the arrow keys to read. **NVDA+Space** switches Browse Mode and Focus Mode. NVDA's Speech Viewer is available from **Tools**.

| # | Action | Expected | Outcome |
| --- | --- | --- | --- |
| 1 | On the organization overview, press Tab, Enter on the skip link, then Tab again. | NVDA announces **Skip to main content** as a link. Focus reaches main and the next Tab reaches a control there. | Pending |
| 2 | Inspect landmarks on the organization overview and on a paged list. | Exactly one banner, **Main** navigation, **Breadcrumb** navigation, and main. A paged list also exposes **Pagination**. | Pending |
| 3 | Inspect headings on the organization and project overviews, Deliveries, a delivery detail, and API keys with `?cursor=x`. | One level-one heading and no skipped level on each page. | Pending |
| 4 | On Invitations, submit the empty form and follow an error-summary link. | **There is a problem** is announced promptly. The link focuses its field, whose label, invalid state, and error can be heard. | Pending |
| 5 | Create a disposable API key. Listen for the warning, then activate **Done**. | The warning is announced. The key is spoken only when navigating to it. **Done** announces once that the key was created and is no longer shown. | Pending |
| 6 | On Members, read a relative time. Hover a timestamp and press Escape, then use **Show exact times in Members**. | The relative time and exact local and UTC times can be read. Individual times are skipped by Tab. Escape hides the tooltip. The toggle changes to **Show relative times in Members**. | Pending |
| 7 | On Deliveries, find the table with **T** and move among cells with **Ctrl+Alt+Arrow**. | NVDA announces the table name and dimensions, and gives the corresponding column and row header context. | Pending |
| 8 | Open **Revoke** on the disposable key. Tab forward and backward, try reading behind the dialog, then press Escape. | NVDA announces the dialog title and effect. Focus starts on **Cancel** and stays within the dialog or browser chrome. Background content is unavailable to the virtual cursor. Escape returns focus to **Revoke**. Revoke the test key at the end. | Pending |
| 9 | Sign out and back in. Leave the dashboard focused and untouched for about three minutes. Wait 30 more seconds before pressing Enter. | NVDA announces the warning and focuses **Stay signed in**. The countdown does not repeat in speech. The extension keeps focus while pending, then the dialog closes and returns focus. | Pending |
| 10 | At actual 200% Firefox zoom in a 1280 px window, inspect Deliveries and Audit log and repeat the heading check. | The page has no sideways scroll. A wide table can scroll within its frame. Heading order is preserved. | Pending |
| 11 | Turn on a Windows Contrast theme and inspect the sidebar, a dialog, badges, banners, and keyboard focus in Firefox. | The current navigation item, dialog edge, status indicators, and focus ring remain visible. | Pending |

## CI and remaining evidence

- The earlier Verify run first stopped at the image job after a Maven Central HTTP 429. The rerun's image job passed. Its `frontend-e2e` job was cancelled during the suite, so that run did not produce a completed browser result. [Earlier Verify run](https://github.com/Lord-Lava/hookrelay/actions/runs/48550260117) · [Cancelled browser job](https://github.com/Lord-Lava/hookrelay/actions/runs/48550260117/job/149179273356)
- The Verify run for `a76b9b0` was in progress when this report was prepared. The expected completed suite has 98 main tests and one backend-401 test per browser. [Verify run for `a76b9b0`](https://github.com/Lord-Lava/hookrelay/actions/runs/48557336414) · [Latest PR checks](https://github.com/Lord-Lava/hookrelay/pull/73/checks)
- A second human reviewer still needs to compare the current PR's verification record with its completed Playwright report and add a dated result. Review both browser projects, the Chromium regression outcome, test and skip counts, the Firefox scan exclusion, and the manual checklist.
- Native Windows zoom, contrast, NVDA speech, and virtual-cursor behavior are pending as recorded above. Safari or WebKit, real device sleep, and a real back/forward-cache restore were outside these runs. The F.9 record also tracks coverage gaps for loading and certain error states, and for F.8 billing routes. [Accepted gaps](https://github.com/Lord-Lava/hookrelay/blob/a76b9b08eddde28151b82e53155b614d5354f09c/docs/verification/dashboard-accessibility.md#8-accepted-gaps)
- This follow-up did not run a standalone-server test suite, a dependency vulnerability scan, or a container vulnerability scan. The branch's earlier results stay scoped to the runs described in its [F.9 verification record](https://github.com/Lord-Lava/hookrelay/blob/a76b9b08eddde28151b82e53155b614d5354f09c/docs/verification/dashboard-accessibility.md#2-commands-and-results).

## Re-run and evidence locations

From the PR worktree root, with the four local images and locked frontend dependencies installed, run the same harness commands used for the local results above.

```bash
python3 scripts/verify-compose-prod.py --live \
  --image hookrelay-backend:pr73 --postgres-image hookrelay-postgres:pr73 \
  --keycloak-image hookrelay-keycloak:pr73 --frontend-image hookrelay-frontend:pr73

python3 scripts/verify-dashboard-e2e.py \
  --image hookrelay-backend:pr73 --postgres-image hookrelay-postgres:pr73 \
  --keycloak-image hookrelay-keycloak:pr73 --frontend-image hookrelay-frontend:pr73
```

The focused checks used `node node_modules/@playwright/test/cli.js test --config /manual/playwright.config.mjs` in the same pinned Playwright image, with the temporary fixture and its credentials mounted locally. These report paths are on the verification workstation and may expire with its temporary files.

| Evidence | Local path |
| --- | --- |
| Main Playwright HTML and JUnit | `html-report/index.html` and `junit.xml` in `/tmp/hookrelay-pr73-verify/frontend/build/reports/playwright/main/` |
| Main console output | `/tmp/pr73-dashboard-e2e.log` |
| Backend-401 HTML and JUnit | `html-report/index.html` and `junit.xml` in `/tmp/pr73-backend-401-report/backend-401/` |
| Backend-401 console output | `/tmp/pr73-backend-401.log` |
| Focused Firefox checks | `/tmp/pr73-playwright-firefox.log` |
| Timed Firefox idle-warning result | `/tmp/pr73-playwright-assisted.log` |
| Chromium close-event trace | `/tmp/pr73-playwright-fast-ready.log` |
| Frontend lint, types, and tests | `/tmp/pr73-frontend-checks.log` |
| Production topology smoke | `/tmp/pr73-prod-smoke.log` |
