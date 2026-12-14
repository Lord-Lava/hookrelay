# Developer documentation launch record (DD.6)

This is the launch record of the public developer documentation, for step DD.6 of
[DEVELOPER_DOCS_PLAN.md](../DEVELOPER_DOCS_PLAN.md). It is checked against the criteria of the
plan's Section 12 and the launch gate of issue #75.

**DD.6 is a post-release gate of the v0.4.0 milestone.** It is not a requirement before the tag:
v0.4.0 is tagged first, and the milestone is complete only once this record says PASS. Public
documentation is also a prerequisite for onboarding any external customer (D-DD17), so **no external
customer is onboarded before this record says PASS and an independent reviewer has recorded
APPROVE.**

**How the launch happens.** It is a *launch erratum*, not a new release.

- **The change.** A reviewed pull request to `main` changes the one line
  `export const launched = false;` in `docs-site/src/launch.ts` to `export const launched = true;`,
  and fills in this record in the same commit.
- **The dispatch.** That commit is dispatched as `docs_commit` with the release tag.
- **What `docs-deploy.yml`'s guard requires** before any build:
  - the launch line is the only change outside the pages, samples and deploy project;
  - the line `Verdict: PASS` below;
  - all 12 criteria at PASS;
  - the reviewer's line `Independent review: APPROVE by NAME on YYYY-MM-DD`.
- **Gates.** Every gate runs again on that commit.
- **No way back by erratum.** The guard refuses an erratum that sets the launch back to false.
- **What changes.** After the launch, latest is indexable on `https://docs.hook-relay.dev`. Every
  `pages.dev` host and every older version keeps `noindex`.

Verdict: NOT RUN

The three lines that the guard reads are this verdict, the criteria table below and the review
line at the end. Edit them only to record the result. Prepared with step DD.5 on 2026-12-15;
nothing below has been measured on a deployment yet, and `noindex` stays on every host.

## The launch gate

| Item | Required | State |
|---|---|---|
| Issue #75 | The launch waits for the naming decision (#72: the name and brand are provisional). Every brand value stays in `docs-site/src/brand.ts`, so a rebrand is one change plus its rebrand test. | Open: the naming decision is not made |
| v0.4.0 published | DD.4 and DD.5 are merged and v0.4.0 is tagged on DD.5's merge commit. | Not yet |
| The maintainer's setup | The Cloudflare project, the token and `docs-prod` (`~/hookrelay-transfer/dd6-maintainer-actions.md`, A1 to A3). | Not yet |
| Section 12 | Every criterion below is at PASS, with evidence. | Not run |
| Independent review | An independent reviewer records APPROVE (criterion 12). | Not run |

### Dependency chain (no cycle)

1. DD.5 merged.
2. v0.4.0 tagged.
3. "Docs deploy" of v0.4.0: preview, then production, on `pages.dev`.
4. The custom domain and its DNS record, then the Bulk Redirect.
5. The live criteria 1 to 11, the rehearsal (criterion 8) and the independent review (criterion 12).
6. The launch erratum.
7. The v0.4.0 milestone is complete.

Nothing in v0.4.0's tag waits for DD.6, and DD.6 does not wait for itself. Criterion 9 has two
paths, and the maintainer chooses one (`dd6-maintainer-actions.md`, D1):

- **Invitation-only**, with the quickstart saying so. This path depends on nothing else.
- **Self-service sign-up for an external address.** This needs Keycloak's SMTP on the beta, which
  comes after R9.2, then the staging E7 window, then beta SMTP. The R9.2 and Phase 9 requirements are
  unchanged by DD.6.

## Release and deployment under review

| Item | Value |
|---|---|
| Release tag | v0.4.0 (not yet tagged) |
| Docs commit of the first deployment | not yet |
| "Docs deploy" run of the first deployment | not yet |
| Production deployment (Cloudflare) | not yet |
| Release artefact SHA-256 (`docs-site-v0.4.0.tar`) | not yet |
| Upload SHA-256 (`docs-dist.tar`) | not yet |
| Custom domain attached (date) | not yet |
| Bulk Redirect `hookrelay-docs.pages.dev` to `https://docs.hook-relay.dev` (date) | not yet |
| Launch erratum commit and its "Docs deploy" run | not yet |

## Criteria (Section 12)

Each row names its procedure, the evidence slot, the owner and the phase. The phases are:

- "pre-tag ready": the automation exists and was run on the candidate. The live evidence still comes
  after the tag.
- "post-release live": only a deployment or a person produces it.

The last cell of each row is its state, and the guard counts the rows whose state is exactly `PASS`.

| # | Criterion | Procedure and evidence slot | Owner | Phase | State |
|---|---|---|---|---|---|
| 1 | Every gate of Section 8.2 is green on the deployed release, and all of them are required checks of `docs-deploy.yml`. | Procedure: the launch run's `gates` job (`docs-site`, `docs-site-samples`, `docs-site-e2e`, `docs-site-deploy-tools`) and `build`, which `deploy-preview` and `deploy-production` need (`scripts/test_docs_deploy_isolation.py`). Evidence: the run ID and the jobs' conclusions. | maintainer | pre-tag ready; post-release live | Pending (deployment) |
| 2 | The site documents the newest release, its `release.json` names that tag, and latest has no unreleased content. | Procedure: `curl -sS https://docs.hook-relay.dev/release.json`; the newest `v*` tag; the run's future-reference and changelog checks. Evidence: the `release.json` body. | maintainer | post-release live | Pending (deployment) |
| 3 | The quickstart meets Section 5.3: the scripted run is green, and the manual timed sessions are within the target. | Procedure: the Verify run named by `quickstart-evidence`, and three timed sessions on the sheet below (median at most 5 minutes, none above 8). Evidence: the run ID and the three sheets. | maintainer; participants who did not write the page | scripted: pre-tag ready; sessions: post-release live | Pending (manual) |
| 4 | axe is clean on every page in both browsers, and the manual accessibility review is done, with its gaps owned and dated (not a conformance claim). | Procedure: the run's `docs-site-e2e` report, and the manual review sheet below. Evidence: the report and the sheet, with each gap's owner and date. | maintainer; reviewer of the sheet | automated: pre-tag ready; manual: post-release live | Pending (manual) |
| 5 | No CSP violation on any page; the live header and CSP check passed on the `pages.dev` URL before the custom domain was attached, and passes on `https://docs.hook-relay.dev`; no third-party request from any page; no analytics. | Procedure: the e2e CSP and foreign-request checks; the first run's `check-production` on `pages.dev`; the post-deploy check on the custom domain after it is attached and again after the launch erratum; the project's settings. Evidence: the runs and the check outputs. | maintainer | post-release live | Pending (deployment) |
| 6 | The publication scanner, allowlist, forbidden-claims and claims-register checks pass on the deployed build, and Trivy's secret scan finds nothing. | Procedure: the run's `build` job, whose `npm run gates` and combined-tree checks run in `scripts/build-release.sh`, and `scripts/docs-site-secret-scan.sh build/release`. Evidence: the job's log lines. | maintainer | pre-tag ready; post-release live | Pending (deployment) |
| 7 | The performance budget is met. | Procedure: the run's Lighthouse summary (every page at least 95 in each category, the byte budget, the retry count). Evidence: the run's `docs-site-e2e` artifact. | maintainer | pre-tag ready; post-release live | Pending (deployment) |
| 8 | The deploy and rollback runbook was executed once, a rollback rehearsal, by someone other than its author. | Procedure: the rehearsal script below. Evidence: who ran it, when, the deployment IDs and the check outputs, also in the runbook's record table. | an operator who did not write the runbook | post-release live | Pending (manual) |
| 9 | Self-service sign-up works end to end for an external address (Keycloak SMTP, `docs/AUTH_PLAN.md` Q-A03), or the maintainer decides that onboarding is invitation-only and the quickstart says so. | Procedure: the maintainer's decision (D1). Then either the sign-up test with an external address, or the quickstart's sentence on invitation-only onboarding. Evidence: the decision, and the test or the page. | maintainer | post-release live | Pending (maintainer) |
| 10 | The support and security contacts on the site are live and monitored (Q-DD09), and GitHub private vulnerability reporting, which `SECURITY.md` names, is enabled. | Procedure: a test message to `support@` the brand domain, answered; `gh api repos/Lord-Lava/hookrelay/private-vulnerability-reporting` returning `{"enabled": true}`. It returned `false` on 2026-12-11 and again on 2026-12-15. Evidence: the dates and the output. | maintainer | can be done before the tag | Pending (maintainer) |
| 11 | `docs.hook-relay.dev` serves the deployed release over HTTPS with a valid certificate, and the credential-isolation test of Section 8.6 is green on `main`. | Procedure: the certificate's issuer and expiry; the post-deploy check; Verify's `checks` job on `main`. Evidence: the issuer, the expiry and the run ID. | maintainer | post-release live | Pending (deployment) |
| 12 | An independent reviewer records APPROVE on this record. | Procedure: the review line at the end. Evidence: the reviewer's name and date. | independent reviewer | post-release live | Pending |

## Results available before the tag (v0.4.0 candidate, 2026-12-15)

These results come from the candidate build: the branch `docs-site/dd5` at `788c277c`, which is
DD.4 plus DD.5 on `main` `d3d64a0e`, built as an unreleased preview on macOS arm64 with the pinned
images. They show that the automation of criteria 1, 3 to 7 and 11 runs. They are not the live
evidence of those criteria.

| Check | Result |
|---|---|
| Gates (`npm run gates`: allowlist, claims, completeness, requests, quickstart, changelog, future references, publication scanner, CSP) and the rebrand test | All 0 violations, 51 pages |
| Internal links | 0 broken in 51 pages |
| e2e (Playwright, Chromium and Firefox) | 416 passed. They cover, on every page: axe in the light and dark themes; no foreign request, no CSP violation and the headers applied; reflow at 320 CSS pixels with reduced motion; the first-load budget. They also cover the skip link, keyboard search, language tabs with the arrow keys and the copy buttons. |
| Lighthouse (mobile emulation, every page) | 51 of 51 pass: performance at least 0.99, accessibility 1, best practices 0.96, SEO 1, with `is-crawlable` skipped because the preview is `noindex`. 0 retries. |
| Release build (the v0.3.2 tag from the DD.5 branch, `noindex` before the launch) | e2e 408 passed; Lighthouse 50 of 50 |
| Trivy secret scan of the build (`scripts/docs-site-secret-scan.sh docs-site/dist`) | 0 findings |
| Credential-isolation, guard and step tests (`scripts/test_docs_deploy_*.py`) | All pass, also with GNU tar in the Ubuntu-based Playwright image |
| Not automated | Forced colours, 200 % zoom, screen readers and the timed sessions: the manual sheets below |

## Sheet: timed quickstart session (criterion 3; one per participant, at least three)

The target is from Section 5.3 (PROPOSED): a median of at most 5 minutes, measured from the first
signed-in dashboard page to a verified signature; no attempt above 8 minutes; at most six steps and
four copy-and-paste commands. A failure of the target blocks the launch.

| Item | Record |
|---|---|
| Date (UTC), release, docs commit | |
| Participant (did not write the page), experience level | |
| Browser and operating system | |
| Fresh account, created before the clock starts | yes / no |
| Receiver reachable over public HTTPS before the clock starts (URL host only) | |
| Step 1, create a project: time and problems | |
| Step 2, create an API key and copy it once: time and problems | |
| Step 3, register the endpoint, subscribe to `order.created`, copy the `whsec_` secret: time and problems | |
| Step 4, `POST /v1/events` with `curl`: time and problems | |
| Step 5, see `DELIVERED` with its attempt: time and problems | |
| Step 6, run the verification sample: time and problems | |
| Total (start to verified signature), and within 5 or 8 minutes | |
| Copy-and-paste commands used (at most four) | |
| What was unclear, and the fix (page and pull request) | |

## Sheet: manual accessibility review (criterion 4)

The target is WCAG 2.2 AA. This review is not a conformance claim. Run it on
`https://docs.hook-relay.dev` after the first deployment. Record every gap with an owner and a date.

| Area | Pages | Check | Result and gaps (owner, date) |
|---|---|---|---|
| Keyboard only | the home page, the quickstart, a guide with language tabs, an API reference page, the errors reference, the changelog, search | The skip link; the header search opens and returns results; the sidebar, table of contents, tabs (arrow keys) and copy buttons work; the focus is always visible; there is no keyboard trap; the theme switch and the version links work | |
| Screen reader 1 (for example NVDA with Firefox on Windows) | same | Landmarks and headings make sense; the tabs are announced with their labelled panels; the copy buttons are labelled; search results are announced; tables have headers | |
| Screen reader 2 (for example VoiceOver with Safari on macOS) | same | As above | |
| Zoom 200 % and reflow at 320 CSS pixels | same | No loss of content or function, and no horizontal scroll except in code blocks (reflow is also automated) | |
| Forced colours (Windows high contrast) | same | Text, focus indicators, borders of tabs and buttons and the code blocks stay visible | |
| Both themes | same | Contrast as computed in DD.1 (text 4.5:1, large text and UI components 3:1); the dark theme is checked too (axe automated) | |
| Reduced motion | same | No animation that ignores `prefers-reduced-motion` | |

## Script: rollback rehearsal for an operator who did not write the runbook (criterion 8)

Follow [docs-site-deploy-rollback.md](../runbooks/docs-site-deploy-rollback.md). This script only
puts its steps in order. Never paste the token anywhere.

1. **Before.**
   - Production holds the first deployment of v0.4.0.
   - Note its deployment ID: Pages, Deployments, the one marked production.
   - Note the run ID of the "Docs deploy" run that made it.
2. **Second deployment.** Dispatch "Docs deploy" again with `release_tag` = `v0.4.0`. The maintainer
   approves both jobs. It builds the same bytes, so `attach-artefact` reports "already attached".
   Note the new deployment ID.
3. **Roll back.** In the dashboard, open the first deployment and choose "Rollback to this
   deployment".
4. **Check.** From `docs-site/`, download the first run's `docs-dist`, unpack it and run
   `node scripts/check-deployment.ts --production` with that run's tag and commit (runbook,
   "Diagnosis"). It must print 0 problems.
5. **Roll forward.** Do the same to return to the second deployment, then check again.
6. **Deletion.** Delete an older preview deployment that `release-check` does not point at:
   `wrangler pages deployment delete ID --project-name hookrelay-docs`, from `docs-site/deploy/` with
   your own login. Confirm that its URL no longer serves the site.
7. **Record.** Write who, the date, the IDs and the outputs in the runbook's record table and in
   criterion 8 above.

## Independent review

Independent review: not yet

| Reviewer | Date | Verdict | Notes |
|---|---|---|---|
| not yet | | | |
