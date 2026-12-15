# Developer documentation: deploy, verify and roll back

This runbook covers the developer documentation site on Cloudflare Pages (step DD.5 of
[DEVELOPER_DOCS_PLAN.md](../DEVELOPER_DOCS_PLAN.md), Sections 8.3, 8.4 and 8.6; ADR-039): deploying
a release with [`.github/workflows/docs-deploy.yml`](../../.github/workflows/docs-deploy.yml), the
post-deploy check, rolling back without a rebuild, deleting a deployment that exposed something it
must not, the maintainer's one-time steps (the first deployment, the custom domain and its Bulk
Redirect) and the token's rotation. It uses the shared seven-section schema.

The documentation is independent of the product: no product component loads anything from the
documentation host, `release.yml` does not start the deploy, and the deploy has no job, host or
credential in common with the product's deployment. Nothing here touches the beta host.

Names used below: the Pages project `hookrelay-docs` (`brand.pagesProject` in
`docs-site/src/brand.ts`), its production host `https://hookrelay-docs.pages.dev`, the preview
branch alias `https://release-check.hookrelay-docs.pages.dev`, the custom domain
`https://docs.hook-relay.dev`, and the GitHub environment `docs-prod`, which holds the secrets
`CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID` and the variable `CLOUDFLARE_PAGES_PROJECT`.
**Never print, paste or log the token or the account ID**; every command below reads them from the
environment or from Wrangler's own login, and none echoes them.

## Trigger

- A release was tagged: the maintainer deploys its documentation (Actions, "Docs deploy").
- A documentation erratum for the current release merged to `main` (Q-DD04, PROPOSED): the
  maintainer deploys it with the release tag and the erratum commit.
- `check-preview` or `check-production` of a "Docs deploy" run failed.
- A report that the documentation is wrong, unavailable, or shows something it must not (internal
  material, a secret, a third-party script).
- A planned maintainer procedure: the first deployment, attaching the custom domain, the Bulk
  Redirect, the rollback rehearsal, a token rotation, retiring the project, or a re-host while
  Cloudflare is unavailable.

## Severity

- `critical`: a deployment exposes internal material or a secret (on any URL, including a
  per-deployment preview URL): delete the deployments now (Actions, "A deployment that exposed
  something it must not") and follow [secret-compromise.md](secret-compromise.md) for any secret.
- `warning`: `check-production` failed, or production serves the wrong release, headers, CSP or
  `noindex` state: roll back the same day. Customers may read wrong documentation; the product is
  unaffected.
- `info`: `check-preview` failed (production is unchanged, because `deploy-production` needs it),
  Cloudflare is unavailable (the fallback is the release artefact and the contract sources in the
  repository), or a planned procedure.

## Diagnosis

The run and its failing step (read-only `gh`; the run ID is an example):

```shell
gh run list --workflow docs-deploy.yml --limit 5
gh run view 18234567890 --log-failed
```

What production serves now (the tag, the docs commit and the security headers):

```shell
curl -sS https://hookrelay-docs.pages.dev/release.json
curl -sS https://hookrelay-docs.pages.dev/versions.json
curl -sSI https://hookrelay-docs.pages.dev/ | grep -i -E '^(content-security-policy|x-robots-tag|location):'
curl -sSI https://release-check.hookrelay-docs.pages.dev/ | grep -i '^x-robots-tag:'
```

The full post-deploy check from a workstation, against the upload of a run (its `docs-dist`
artifact is kept 90 days; the SHA-256 is in the run's `build` job output and the run summary), from
`docs-site/` (the check needs no credential and no `npm ci`):

```shell
gh run download 18234567890 --name docs-dist --dir /tmp/docs-dist
node scripts/assemble-versions.ts unpack --archive /tmp/docs-dist/docs-dist.tar --sha256 e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855 --out /tmp/docs-site-check
node scripts/check-deployment.ts --production --site /tmp/docs-site-check --tag v0.4.0 --commit 0123456789abcdef0123456789abcdef01234567
```

The project's deployments, with Wrangler from the deploy lock file and the maintainer's own Wrangler
login on the workstation (`wrangler login`; never the CI token), from `docs-site/deploy/`:

```shell
npm ci --ignore-scripts
node_modules/.bin/wrangler pages deployment list --project-name hookrelay-docs --environment production
node_modules/.bin/wrangler pages deployment list --project-name hookrelay-docs --environment preview
```

## Actions

### Before the first deployment (maintainer, once)

Each item is a setting outside the repository; record the date in the table at the end.

1. The Pages project `hookrelay-docs` is a **Direct Upload** project (not Git-integrated), and its
   production branch is `main` (project settings). Direct Upload projects cannot switch to Git
   integration later, which is intended: Cloudflare never builds from the repository.
2. The project has no Functions, no environment variables and no bindings, Web Analytics is off
   for it (Q-DD08: no analytics; the post-deploy check fails on any injected script), and Cloudflare
   Access is not used (D-DD27).
3. The token has exactly "Account · Cloudflare Pages · Edit", on the one account, with an expiry
   date at most 90 days away, and no client IP filter (GitHub-hosted runners have no fixed
   addresses). A dedicated Cloudflare account that holds only this project is recommended (Q-DD02,
   PROPOSED), because the permission is account-wide.
4. The environment `docs-prod`: deployment branches `main` only; the secrets `CLOUDFLARE_API_TOKEN`
   and `CLOUDFLARE_ACCOUNT_ID`; the variable `CLOUDFLARE_PAGES_PROJECT=hookrelay-docs`; **the
   maintainer as the required reviewer** (D-DD26), so every run waits for an approval before
   `deploy-preview` and again before `deploy-production`; "Allow administrators to bypass
   configured protection rules" **off** (it is on by default and would let an administrator skip
   the reviewer). The variable must equal `brand.pagesProject` in `docs-site/src/brand.ts`: the
   deploy step uploads to the variable's project, while the checks and the `pages.dev` rules of
   `_headers` use the brand's, so a difference fails `check-preview` and production is never
   deployed (fail closed, but the preview upload went to the other project).
5. No repository or organisation secret has either name (the names only, never values):
   `gh secret list` and `gh secret list --env docs-prod`.
6. `main` branch protection and the tag rulesets of [release-process.md](../release-process.md)
   are in place.

### Deploy a release

1. The release's tag is on `main` and contains step DD.5 (the guard refuses an earlier tree; v0.4.0
   is the first deployable release), and Verify passed on the tag's push to `main`, including
   `docs-site-quickstart` (the `quickstart-evidence` job reads it).
2. Actions, "Docs deploy", "Run workflow" on `main`: `release_tag` the tag (for example `v0.4.0`),
   `docs_commit` empty, `first_deploy` unticked (the default; it is only for the project's first
   production deployment, below). For an erratum, `docs_commit` is the full SHA of the merged erratum commit on
   `main`; the guard refuses it unless `docs-site/` differs from the tag's only in
   `docs-site/src/content/`, `docs-site/samples/` and `docs-site/deploy/` (the deploy project at the
   erratum commit is never used), and the changelog check refuses any change to the release's own
   changelog. An erratum is still code: MDX pages import components and run at build time, so its
   pull request is reviewed as code.
3. `guard`, `quickstart-evidence`, `gates` and `build` run. Approve `deploy-preview` in the run when
   it waits. `check-preview` then checks `https://release-check.hookrelay-docs.pages.dev`; the
   Wrangler log of `deploy-preview` also names the deployment's own URL.
4. Approve `deploy-production` when it waits. `check-production` checks every origin that
   production serves; `attach-artefact` attaches `docs-site-vX.Y.Z.tar` and its `.sha256` to the
   release and writes the SHA-256 to the run summary.
5. A failed `check-production`: roll back at once (below), then diagnose.

### The first deployment, then the custom domain (maintainer, once)

The normal deploy reads the `versions.json` that production serves, and refuses every answer but
200, the redirect to the docs host and 404. A project with no deployment yet need not answer 404:
on 2026-12-15 `https://hookrelay-docs.pages.dev/versions.json` answered 522 to run 49527738114 while
the project had no deployment (the cause is not confirmed). A public answer is never taken as proof
that nothing is deployed, so the first deployment uses the `first_deploy` input:

- **Inputs.** Actions, "Docs deploy", "Run workflow" on `main`: `release_tag` = `v0.4.0`,
  `docs_commit` **empty** (the guard refuses `first_deploy` with an erratum), `first_deploy`
  **ticked**.
- **What changes.** `build` reads no served `versions.json` and keeps no older version; it still
  stops if any release already has a documentation artefact. In `deploy-preview` and again in
  `deploy-production`, after your approval and before Wrangler uploads, the step "First deploy
  only, check through the Cloudflare API that production has no deployment" makes two read-only
  requests with the `docs-prod` token: the project (`GET /accounts/{account}/pages/projects/{project}`:
  the configured name, production branch `main`, no Git source, no canonical deployment) and all its
  deployments (`GET .../deployments`, unfiltered, so that `result_info.total_count` counts the same
  list: a complete first page, every item of this project, none in `production`; preview
  deployments, such as the run's own preview upload, are ignored). Anything else fails the job
  before the upload: an HTTP error, 429, a network error, an answer that is not the expected JSON, a
  further page, another project or a production deployment. It prints only HTTP statuses and counts.
- **Approvals.** The same two as every run: `deploy-preview`, then `deploy-production`.
- **Afterwards.** Every later run leaves `first_deploy` unticked. Once production has a deployment,
  a run with `first_deploy` ticked fails at its check before any upload.
- **If the check fails.** Read the failing line (a status or a reason, never an answer's body). A
  401 or 403 most likely means the token cannot read the project (it should have Pages Edit, which
  is expected to include reading); a mismatch means
  `CLOUDFLARE_PAGES_PROJECT` or the account is not the expected Direct Upload project. Fix the
  setting, never the check, and dispatch again.

1. Deploy the first deployable release with these inputs. Its `check-production` runs against
   `https://hookrelay-docs.pages.dev` only (the custom domain does not resolve yet) and must pass
   (acceptance criterion 1 of DD.5). Record the run in
   [developer-docs-launch.md](../verification/developer-docs-launch.md).
2. In the project's "Custom domains", add `docs.hook-relay.dev` first (Cloudflare's custom-domain
   guide gives this order; a record without the domain on the project answers with an error).
3. At Name.com, in the DNS of `hook-relay.dev`, add `CNAME docs hookrelay-docs.pages.dev` (TTL
   300). DNS stays at Name.com, out of the token's reach.
4. Wait until the project shows the domain as active with its certificate, then run the post-deploy
   check of the last run from a workstation (Diagnosis); with `--production` it now checks both
   hosts. It must pass on `https://docs.hook-relay.dev` (acceptance criterion 2).
5. The Bulk Redirect of D-DD27: in the account's Bulk Redirects, a list with one entry, source
   `hookrelay-docs.pages.dev`, target `https://docs.hook-relay.dev`, status 301, preserving the
   path and the query string, with subpath matching and **without** "include subdomains" (that
   would also redirect `release-check.hookrelay-docs.pages.dev` and every per-deployment URL that
   `check-preview` reads), and a rule that enables the list. Cloudflare documents this as
   "Redirect *.pages.dev to a custom domain".
6. Check again: `check-deployment.ts --production` now finds the redirect and checks only the
   custom domain (a redirect anywhere else fails), and
   `curl -sSI https://release-check.hookrelay-docs.pages.dev/` still answers 200 with
   `X-Robots-Tag: noindex` (acceptance criterion 8).

`noindex` stays on every host until the launch erratum (after DD.6, which passes with `noindex` on, and
after the naming decision of #72 and #75):
`docs-site/src/launch.ts` sets `launched = false`, so the release builds send `X-Robots-Tag:
noindex` everywhere and Lighthouse skips only its `is-crawlable` audit for them. The `pages.dev`
hosts keep `noindex` after the launch too (`docs-site/src/headers.template`).

### The launch erratum (after DD.6)

The launch removes `noindex` from latest without a new release. It comes after DD.6 has passed
(DD.6 passes with `noindex` on) and after the naming decision (#75, MW-Q20). Steps:

1. **The pull request.** Open a reviewed pull request to `main` whose only change outside the
   pages, samples and deploy project is one line of `docs-site/src/launch.ts`:
   `export const launched = false;` becomes `export const launched = true;`. The rest of the file
   stays byte for byte as in the tag.
2. **The launch record.** In the same commit, `docs/verification/developer-docs-launch.md` must
   say `Verdict: PASS` once, record the naming decision once
   (`Naming decision (#75): DECISION, on YYYY-MM-DD`), have exactly one row for each of the 12
   criteria, all at `PASS`, and have one line `Independent review: APPROVE by NAME on YYYY-MM-DD`.
3. **The dispatch.** Dispatch "Docs deploy" with the release tag and that commit as `docs_commit`.
4. **Approvals.** Approve both deploy jobs as for every run.

The guard refuses any other change to `launch.ts`. Once `main` is launched, it also refuses every
deploy that would serve `launched = false`, whether the tag itself or an earlier erratum. A release
whose `launch.ts` already says `true` needs the same passed record. Afterwards, check:

- `curl -sSI https://docs.hook-relay.dev/ | grep -i robots` prints nothing;
- `curl -sSI https://release-check.hookrelay-docs.pages.dev/ | grep -i robots` still shows `noindex`.

Record both in the launch record's addendum.

Until this run has passed, hold any other `docs-site/` change to `main` outside the pages, samples
and deploy project, Dependabot's included, or launch with the next release instead. Such a change
blocks every erratum of the release, the launch included.

### Roll back production (no rebuild)

Cloudflare promotes a previous successful production deployment without rebuilding. Wrangler 4.173.1
has no rollback command (`wrangler pages deployment` lists, creates, tails and deletes), so the
rollback is made in the dashboard:

1. Workers & Pages, `hookrelay-docs`, Deployments, the production deployment to return to (its
   commit is the docs commit of the release it holds), "Rollback to this deployment".
2. Every version moves together: a deployment holds the latest release and its kept older versions.
3. Run the post-deploy check (Diagnosis) with that deployment's run: its `docs-dist` artifact,
   SHA-256, tag and commit. A target older than the artifact's 90 days has no expectation tree; its
   headers, `noindex` and `release.json` are still checked with the `curl` lines of Diagnosis.
4. Record the rollback in the table at the end.

Cloudflare's API also has a rollback of a Pages deployment (`POST
/client/v4/accounts/ACCOUNT/pages/projects/hookrelay-docs/deployments/DEPLOYMENT/rollback`); check
the call against Cloudflare's API reference before first use. An automatic rollback job is PROPOSED
in the plan only once this interface has been verified, with the deploy jobs' step allowlist.

Rehearsal (acceptance criterion 3 of DD.5): with two production deployments in place (the first
release and a second: an erratum if Q-DD04 is approved by then, otherwise a redeploy of the same
release, which builds the same bytes), roll back to the first, run the check, roll forward to the
second the same way, run the check again, and record both.

### A deployment that exposed something it must not

Rolling back does not help: every deployment keeps its own public URL
(`https://0a1b2c3d.hookrelay-docs.pages.dev`) after a rollback. Delete every deployment that holds
the content:

1. If production serves it, roll back first to a clean deployment (above).
2. List the production and preview deployments (Diagnosis) and note every deployment ID with the
   content (the same docs commit, or every one since the content first appeared).
3. Delete each, from `docs-site/deploy/` with the maintainer's login; `--force` also deletes a
   deployment that a branch alias points at:

   ```shell
   node_modules/.bin/wrangler pages deployment delete 0a1b2c3d-4e5f-6789-abcd-ef0123456789 --project-name hookrelay-docs --force
   ```

4. Confirm that each deleted URL no longer answers with the content, fix the cause on `main`, and
   rotate any exposed secret ([secret-compromise.md](secret-compromise.md)).

Rehearsal (acceptance criterion 3): after a run, delete an older preview deployment (not the one
`release-check` points at) and confirm that its URL no longer serves the site; record it.

### Rotate the deploy token

Every 90 days, and at once after any suspected exposure:

1. Create a token with the same single permission, account and an expiry at most 90 days away.
2. Store it in the environment from standard input, never on the command line:
   `gh secret set CLOUDFLARE_API_TOKEN --env docs-prod` (paste, then end the input).
3. Revoke the previous token in Cloudflare, then run the next deploy (or a redeploy) to prove the
   new one.
4. Record the date (never the token) in the table at the end.

### When production and the release's artefact disagree

The served `versions.json` records the SHA-256 of every kept version's artefact, and every later
build checks the artefacts attached to the releases against it. Two events leave them apart: a
rollback past an erratum (production serves the earlier artefact's SHA-256 while the release holds
the erratum's), and a run whose `attach-artefact` failed after production went live. The next
build that keeps that release then stops with "the artefact's SHA-256 ... differs". Recover in one
of two ways, and record it:

- roll forward: deploy the erratum (or the release) again, so production serves what is attached;
- or re-attach the artefact of the deployment that production serves: download its run's
  `docs-release` artifact (kept 90 days; `gh run download 18234567890 --name docs-release`), check its
  SHA-256 against the served `versions.json`, and attach it with `gh release upload v0.4.0
  docs-site-v0.4.0.tar docs-site-v0.4.0.tar.sha256 --clobber` (a maintainer action with write access).

### Verify at the first deployment

The check encodes what Cloudflare documents; these behaviours are confirmed only by the first real
deployment, and the result is recorded in the table at the end:

- The first deploy's API check: the project answer of a Direct Upload project has no `source` (or
  `null`), `production_branch` `main` and `canonical_deployment` `null` while nothing is in
  production; the deployments list has `result_info.total_count` equal to the number of items while
  the project has at most a first page of deployments, and each item has `project_name` and
  `environment`. If one of these differs, the check fails closed; correct
  the check in a reviewed pull request, never by skipping it.
- Whether pages.dev keeps answering 522 for `versions.json` after the first deployment (the normal
  path then refuses it, and the cause has to be found first).

- Cloudflare adds its own `X-Robots-Tag: noindex` to preview deployments; the check accepts the
  value repeated (`noindex, noindex`) but nothing else.
- Pages redirects `/x.html` to `/x`: the check requests `404.html` only as the answer to a missing
  path, and any other `x.html` at `/x`.
- The `_headers` rules apply to the not-found answer as well (the check requires the headers there).
- Cloudflare adds no `Strict-Transport-Security` or other security header of its own that differs
  from Section 9's (the check requires one value per header).

### When Cloudflare is unavailable

The product is unaffected. The documentation's fallback is the repository (`docs/openapi.yaml`,
`docs/receiving-webhooks.md`) and the release artefact: `gh release download v0.4.0 --pattern
'docs-site-v0.4.0.tar*'`, checked against its `.sha256` and the SHA-256 in the last run's summary.
That artefact is the release's archived copy, built for its `/vX.Y/` prefix; an emergency re-host
serves it under that path (for example `/v0.4/`) on any static host with the headers of its
`_headers` file, or serves a run's `docs-dist` combined tree (90 days) at the root. This is a manual
procedure, not an automatic failover.

### Retire the project

Remove the `docs` CNAME at Name.com **first**, then the custom domain and the Bulk Redirect, and
only then delete the Pages project, so the name never points at a `pages.dev` name that someone else
could claim.

## Verification

- The run's `check-preview` and `check-production` passed, and its summary names the release
  artefact's SHA-256; `versions.json` on production records the same SHA-256 for the latest release.
- `https://hookrelay-docs.pages.dev/release.json` (after the Bulk Redirect:
  `https://docs.hook-relay.dev/release.json`) names the expected tag and docs commit.
- Every host answers `X-Robots-Tag: noindex` until the launch, and every `pages.dev` host after it.
- After a rollback or a deletion: the post-deploy check, or the `curl` lines of Diagnosis, show the
  target deployment's tag and headers; a deleted deployment's URL serves nothing.

## Rollback

- A deploy: roll back production to the previous deployment (Actions).
- A rollback: roll back again, to the deployment that was current before it.
- The custom domain: remove the CNAME at Name.com and the domain from the project; the `pages.dev`
  host keeps serving. The Bulk Redirect: disable its rule.
- A token rotation: the revoked token cannot be restored; create another and store it again.
- A deletion cannot be undone: redeploy the release (Actions, "Deploy a release"), which builds the
  same bytes from the same commit.

## Escalation

- The maintainer owns the site, the Cloudflare account, the token and the DNS at Name.com; there is
  no other operator for the documentation in the beta.
- A leak of internal material or a secret: [incident-response.md](incident-response.md) and
  [secret-compromise.md](secret-compromise.md).
- A Cloudflare platform fault (deployments failing for every project, the dashboard down): the
  Cloudflare status page and Cloudflare support; meanwhile the fallback above.

### Record

| Date (UTC) | Action | Run or deployment | Result |
|---|---|---|---|
| 2026-12-15 | Runbook written (step DD.5); no deployment yet | none | the first deployment, the custom domain, the Bulk Redirect and the rehearsals are pending |
