# Developer documentation launch record (DD.6)

The launch record of the public developer documentation: step DD.6 of
[DEVELOPER_DOCS_PLAN.md](../DEVELOPER_DOCS_PLAN.md), against the criteria of its Section 12 and the
launch gate of issue #75. Public documentation is a prerequisite for onboarding any external customer
(D-DD17): **no external customer is onboarded before this record says PASS and an independent
reviewer has recorded APPROVE.**

**Status: NOT RUN. This is the template prepared with step DD.5 (2026-12-15); nothing below has been
measured yet, and `noindex` stays on every host.** DD.6 fills it in against one deployed release,
removes `noindex` from latest (`docs-site/src/launch.ts`: `launched = true`, a reviewed pull request),
deploys that change, and re-runs the post-deploy check on `https://docs.hook-relay.dev`.

## The launch gate

| Item | Required | State |
|---|---|---|
| Issue #75 | `noindex` stays on every host until this record passes, and the launch waits for the naming decision (#72: the name and brand are provisional; every brand value stays in `docs-site/src/brand.ts`, so a rebrand is one change and its rebrand test). | open: the naming decision is not made |
| Section 12 | Every criterion below PASS, with evidence. | not run |
| Independent review | An independent reviewer records APPROVE on this record (criterion 12). | not run |

## Release and deployment under review

| Item | Value |
|---|---|
| Release tag | not yet (the first deployable release is v0.3.3, the first whose `docs-site/` has step DD.5) |
| Docs commit | not yet |
| "Docs deploy" run | not yet |
| Production deployment (Cloudflare) | not yet |
| Release artefact SHA-256 (`docs-site-vX.Y.Z.tar`) | not yet |
| Upload SHA-256 (`docs-dist.tar`) | not yet |
| Custom domain attached (date) | not yet |
| Bulk Redirect `hookrelay-docs.pages.dev` to `https://docs.hook-relay.dev` (date) | not yet |

## Criteria (Section 12)

Each row names the evidence that DD.6 records. "Pending (manual)" marks the three records that only a
person can produce: the timed quickstart sessions, the manual accessibility review and the rollback
rehearsal. "Pending (deployment)" marks what needs the real deployments of DD.5's acceptance criteria
1 to 3 and 6 to 8.

| # | Criterion | Evidence to record | State |
|---|---|---|---|
| 1 | Every gate of Section 8.2 is green on the deployed release, and all of them are required checks of `docs-deploy.yml`. | The run's `gates` job (the reusable `docs-site-gates.yml` on the docs commit with the release's contract: `docs-site`, `docs-site-samples`, `docs-site-e2e`) and `build` (which re-runs every gate in `scripts/build-release.sh`); `build` needs `gates`, and both deploy jobs need `build` (`scripts/test_docs_deploy_isolation.py`, rule 5). | Pending (deployment) |
| 2 | The site documents the newest release, its `release.json` names that tag, and latest has no unreleased content. | `https://docs.hook-relay.dev/release.json` (tag, docs commit, `preview: false`); the newest `v*` tag of the repository; the build's release filter and the future-reference check (`check-release-refs.ts`) in the run; the changelog check. | Pending (deployment) |
| 3 | The quickstart meets Section 5.3: the scripted run is green and the manual timed sessions are within the target. | Scripted: the Verify run of the docs commit whose `docs-site-quickstart` job passed (the run's `quickstart-evidence` job names it). Manual: each timed session (date, participant who did not write the quickstart, browser, time per step, total against the target, problems found and their fixes). | Scripted: pending (deployment). Timed sessions: **pending (manual)** |
| 4 | axe is clean on every page in both browsers, and the manual accessibility review is done with its gaps owned and dated (not a conformance claim). | Automated: the run's `docs-site-e2e` report (Chromium and Firefox, every page, both themes). Manual: the review of Section 10 (screen reader in two browser and assistive-technology pairs, keyboard only, zoom and reflow), each gap with an owner and a date, in the style of [dashboard-accessibility.md](dashboard-accessibility.md). | Automated: pending (deployment). Manual review: **pending (manual)** |
| 5 | No CSP violation on any page; the live header and CSP check passed on the `pages.dev` URL before the custom domain was attached and passes on `https://docs.hook-relay.dev`; no third-party request from any page; no analytics. | The e2e job's CSP-violation and foreign-request checks; the first run's `check-production` on `https://hookrelay-docs.pages.dev` (DD.5 acceptance criterion 1); the post-deploy check on `https://docs.hook-relay.dev` after the custom domain (criterion 2) and again after the `noindex` change; the project's settings (Web Analytics off, no Functions), recorded in the runbook. | Pending (deployment) |
| 6 | The publication scanner, allowlist, forbidden-claims and claims-register checks pass on the deployed build, and Trivy's secret scan of the tree finds nothing. | The run's `build` job: `npm run gates` and the combined-tree checks of `scripts/build-release.sh`, and `scripts/docs-site-secret-scan.sh` over the uploaded tree (report `docs-site/build/reports/trivy-docs-site-secrets.json`). | Pending (deployment) |
| 7 | The performance budget is met. | The run's `docs-site-e2e` Lighthouse summary (every page at least 95 in each category, the byte budget, the retry count). | Pending (deployment) |
| 8 | The deploy and rollback runbook was executed once, a rollback rehearsal, by someone other than its author. | [docs-site-deploy-rollback.md](../runbooks/docs-site-deploy-rollback.md): with two production deployments, the rollback to the first and the roll-forward, each followed by the post-deploy check; the deletion of an older preview deployment; who ran it (not the runbook's author) and when, in the runbook's record table (DD.5 acceptance criterion 3). | **Pending (manual)** |
| 9 | Self-service sign-up works end to end for an external address (Keycloak SMTP enabled, `docs/AUTH_PLAN.md` Q-A03), or the maintainer decides that onboarding is invitation-only and the quickstart says so. | The sign-up test with an external address (date, result), or the maintainer's recorded decision and the quickstart's wording. | Pending (maintainer) |
| 10 | The support and security contacts on the site are live and monitored (Q-DD09), and GitHub private vulnerability reporting, which `SECURITY.md` names, is enabled. | A test message to the support address on the brand domain (`brand.ts` `contacts.support`) answered from the monitored mailbox; `gh api repos/Lord-Lava/hookrelay/private-vulnerability-reporting` returning `{"enabled": true}` (it returned `false` on 2026-12-11 and again on 2026-12-15). | Pending (maintainer) |
| 11 | `docs.hook-relay.dev` serves the deployed release over HTTPS with a valid certificate, and the credential-isolation test of Section 8.6 is green on `main`. | The certificate (issuer, expiry) of `docs.hook-relay.dev`; the post-deploy check on it; the `checks` job of Verify on `main` with `scripts/test_docs_deploy_isolation.py`. | Pending (deployment) |
| 12 | An independent reviewer records APPROVE on this record. | The reviewer, the date and the verdict below. | Pending |

## DD.5 acceptance criteria that need real deployments

DD.5 implemented the workflow, the check and the runbook, but its acceptance criteria 1 to 3 (and 6
to 8) can only be met by the maintainer's first deployments; they are recorded here as they happen.

| DD.5 criterion | What to record | State |
|---|---|---|
| 1. The first deployment passes the post-deploy check on the `pages.dev` URL, with `noindex`, before the custom domain is attached. | Run, deployment, the `check-production` log. | Pending (deployment) |
| 2. After the custom domain and its DNS record, the same check passes on `https://docs.hook-relay.dev`. | Date, the check's output. | Pending (deployment) |
| 3. A rollback to the first of two production deployments, without a rebuild, passes the check; the deletion step is rehearsed on a preview deployment. | See criterion 8. | **Pending (manual)** |
| 6. The release artefact is attached to its GitHub release, and its SHA-256 is in the run summary and the served `versions.json`. | The release's assets, the run summary, `versions.json`. | Pending (deployment) |
| 7. `docs-prod` has the required reviewer, and a run waits for an approval before each deploy job. | The environment's protection rules; the two approvals in the run. | Pending (maintainer) |
| 8. The Bulk Redirect sends `hookrelay-docs.pages.dev` to `https://docs.hook-relay.dev`, while a per-deployment preview URL still answers with `noindex`. | The redirect's answer; a preview URL's headers. | Pending (deployment) |

## The `noindex` change

| Step | Record |
|---|---|
| The pull request that sets `launched = true` in `docs-site/src/launch.ts` (merged after #72 and every row above) | not yet |
| The deploy of that commit (an erratum of the release, or the next release) | not yet |
| The post-deploy check on `https://docs.hook-relay.dev` (latest without `noindex`, older versions and every `pages.dev` host still with it) and Lighthouse's `is-crawlable` audit no longer skipped | not yet |

## Independent review

| Reviewer | Date | Verdict | Notes |
|---|---|---|---|
| not yet | | | |
