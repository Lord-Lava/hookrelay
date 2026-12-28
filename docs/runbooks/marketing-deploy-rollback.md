# Marketing site: deploy, verify and roll back

This runbook covers the marketing site and its waitlist Worker on Cloudflare Workers (step MW.5 of
the marketing website plan; ADR-042): deploying with
[`.github/workflows/marketing-deploy.yml`](../../.github/workflows/marketing-deploy.yml), the
post-deploy check, the first deployment of a Worker, rolling back (by hand on the preview,
automatically on production from MW.6), and keeping every rollback compatible with the applied D1
schema. It uses the shared seven-section schema. The Worker's secrets are in
[marketing-waitlist-secrets.md](marketing-waitlist-secrets.md) and the database restore in
[marketing-waitlist-restore.md](marketing-waitlist-restore.md).

The marketing site is independent of the product: no product component calls it, `release.yml` does
not start its deploy, and it has no host, account or credential in common with the product or the
developer documentation. Nothing here touches the beta or staging hosts.

Names used below:

- the preview Worker `marketing-preview` on `https://marketing-preview.<account subdomain>.workers.dev`
  (its own D1 database `waitlist-preview`, test data only, the capture transport, no real mail);
- the production Worker `marketing` and its database `waitlist`, which do not exist yet: the build refuses
  a production configuration until the site has its own domain, its own Turnstile widget and the reviewed
  texts ([marketing-waitlist-secrets.md](marketing-waitlist-secrets.md), "Set up real mail");
- the GitHub environment `marketing-prod` (required reviewer: the maintainer), which holds the secrets
  `MARKETING_CF_API_TOKEN` (Workers Scripts Edit only) and `MARKETING_CF_ACCOUNT_ID` and the variable
  `MARKETING_PREVIEW_D1_DATABASE_ID`; the repository variable `MARKETING_PREVIEW_ORIGIN`.

The account subdomain, the account ID and the database IDs are never committed. **Never print, paste
or log the token, the account ID or a Worker secret.** Run every `wrangler` command from
`marketing-site/deploy` after `npm ci --ignore-scripts`, with `NPM_CONFIG_USERCONFIG=/dev/null` and
`WRANGLER_SEND_METRICS=false`, logged in to the dedicated marketing account only.

## Trigger

- A change to the marketing site or the Worker merged to `main` and should reach the preview.
- `deploy-preview`, `check-preview`, `deploy-production`, `check-production` or `rollback-production`
  of a "Marketing deploy" run failed.
- The first deployment of the preview (MW.5) or of production (MW.6).
- A planned maintainer procedure: the rollback rehearsal (MW.5 acceptance criterion 2), closing a
  broken preview, a migration before a deploy.
- A report that the preview or production serves something it must not (a real address accepted,
  mail sent, a test credential on production, a secret or token in a page, a log or an artefact).

## Severity

- `critical`: a real address was accepted by the preview, real mail was sent from the preview, a
  Turnstile test credential or a `prev-` key ring reached production, or a run log, artefact or page
  holds a secret or a token: close the Worker now (Actions, "Close a broken Worker"), delete the run's
  logs and artefact (the repository is public, so its run logs are; `scan-output` finds a leak only
  after the logs exist: `gh run delete <run id>`, or the run's "Delete all logs" in the UI), and rotate
  what leaked ([marketing-waitlist-secrets.md](marketing-waitlist-secrets.md)).
- `warning`: `check-production` failed and `rollback-production` did not leave a healthy version;
  production refuses sign-ups until it is fixed.
- `info`: `check-preview` failed (production is unchanged, `deploy-production` needs it), a first
  deployment stopped for its secrets, a planned procedure.

## Diagnosis

The run and its failing step (read-only `gh`; the run ID is an example):

```shell
gh run list --workflow marketing-deploy.yml --limit 5
gh run view 18234567890 --log-failed
```

The health of what the preview serves (no credential; `PREVIEW_ORIGIN` read from a private file):

```shell
read -r PREVIEW_ORIGIN < ~/hookrelay-private/marketing-preview-origin
curl --silent --proto '=https' --max-redirs 0 --user-agent 'marketing-deploy/1 (health probe)' "$PREVIEW_ORIGIN/api/v1/health"; echo
```

`{"status":"ok","schemaCurrent":true,"maintenance":false}` is healthy. `schemaCurrent: false` means the
code cannot run against the applied schema (below its minimum, or contracted past its level);
`maintenance: true` means `MAINTENANCE_MODE=on` or a restore reconciliation in progress. Each failing
job names its cause in an `::error::` line:

| Message | Meaning | Action |
|---|---|---|
| `has no deployment yet: dispatch with first_deployment ...` | the Worker does not exist | "First deployment" |
| `first_deployment is ..., but ... already serves a healthy version` | the input was set by mistake | dispatch again with `first_deployment none` |
| `lacks the secrets ...` / `holds secrets the preview may not hold` | the Worker's secret names are wrong | [marketing-waitlist-secrets.md](marketing-waitlist-secrets.md) |
| `could not be read; nothing was deployed` | Wrangler could not read the serving version | check the token (expiry) and Cloudflare's status, dispatch again |
| `the production configuration is refused` (build): `placeholder_origin_on_production`, a placeholder notice or template, a Turnstile test key | production is not ready | [marketing-waitlist-secrets.md](marketing-waitlist-secrets.md), "Set up real mail" |
| `an unsigned provider event` in a post-deploy check | production runs without its mail provider's event key, or the preview has one | [marketing-waitlist-secrets.md](marketing-waitlist-secrets.md) |
| `the Worker reads the country that Cloudflare reports` in a post-deploy check | the Worker gets no country from Cloudflare, so it refuses every new sign-up (`country-unknown`) | Severity `warning`: withdrawing still works. Look at Cloudflare's status; roll back or fix forward. Accept unknown countries (`unknownCountry` in `src/config/waitlist-countries.json`) only by the maintainer's decision |
| `missing_waitlist_end`, `invalid_waitlist_end` or `end_test_header_on_production` (build, or `config:` in the Worker's log) | the end dates are missing or broken, or production has the preview's test setting | fix `src/config/waitlist-end.json` or the template; the Worker answers 503 until then |
| `invalid_waitlist_countries` or `country_test_header_on_production` (build, or `config:` in the Worker's log) | the country list is broken, or production has the preview's test setting | fix the file or the template; the Worker answers 503 until then |
| `the security.txt contact is not approved yet (MW-Q29)` (build) | the deployment gate (decision 168) | approve the contact first (a separate PR) |
| `rolled back to ... ; no database content was changed` | production was rolled back automatically | "After an automatic rollback" |
| `production no longer serves the version this run deployed` | a deployment, rollback or secret change (such as maintenance mode) came after the deploy | decide by hand; the automatic rollback would undo it |
| `scan-output`: a file and a category | a token shape, key ring, credential or e-mail address in an artefact or log | Severity `critical` |
| `was not healthy against the applied schema ..., so it is no rollback target` | no safe rollback | fix forward |

The versions and the deployment of a Worker, with the maintainer's login (never prints a secret):

```shell
cd marketing-site/deploy
npx --no-install wrangler deployments status --name marketing-preview
npx --no-install wrangler versions list --name marketing-preview
```

## Actions

### Deploy

1. The migrations of the change, if any, are applied to the preview database first
   ([marketing-waitlist-restore.md](marketing-waitlist-restore.md), "Apply the migrations"); never
   while a deploy runs, and only expand migrations without a separate review (see "Schema
   compatibility").
2. Actions, "Marketing deploy", "Run workflow" on `main`: `production` false (MW.5), `first_deployment`
   `none`. Approve `deploy-preview` in the `marketing-prod` environment when it waits.
3. `check-preview` must pass: every route's status, the exact headers and CSP, `noindex`, no
   `Set-Cookie`, health with `schemaCurrent`, an `example.com` submission with Turnstile's dummy token
   answered 202 and another domain 400, the same submission from an unlisted and an unknown country 403, an unsigned mail-provider event 404, and zero CSP violations with the real Turnstile in Chromium.
4. `scan-output` must pass: no artefact, job output or log of the run holds a token shape, a key ring
   or a credential.

### First deployment

A first deployment has no earlier version: nothing can be rolled back after it fails, and the
workflow says so instead of trying.

1. Prerequisites: the security.txt contact approved (MW-Q29, decision 168), the preview migrations
   applied, and the Worker's secrets set ([marketing-waitlist-secrets.md](marketing-waitlist-secrets.md));
   the first `wrangler secret put` creates a placeholder Worker that is not healthy, which is expected.
   For production, follow the order of [marketing-waitlist-production.md](marketing-waitlist-production.md).
2. Dispatch with `first_deployment` `preview` (MW.6: `production` with `production` true). The deploy
   job refuses the input when the Worker already serves a healthy version.
3. If `deploy-preview` stops with `lacks the secrets`, the Worker exists now and fails closed (every
   API route answers 503, the static pages are served): set the secrets, then dispatch again with
   `first_deployment` `none`.
4. If `check-preview` fails, fix forward, or close the preview ("Close a broken Worker").

### Roll back the preview by hand (acceptance criterion 2)

A rollback changes the Worker's code only, never the database. It is safe only to a version that
ran healthy against the schema applied now.

1. Find the version to roll back to: the `deploy-preview` log line "the version served before: ..."
   of the run that deployed the current version, or `wrangler versions list --name marketing-preview`.
2. Check that no migration was applied after that version was deployed (the migration record of the
   PR); with an expand-only history any earlier version of MW.5 or later runs against it.
3. Roll back and confirm:

   ```shell
   cd marketing-site/deploy
   npx --no-install wrangler rollback <version-id> --name marketing-preview --message "rollback rehearsal"
   npx --no-install wrangler deployments status --name marketing-preview
   ```

4. Run the post-deploy check against it with the artefact of the run that built that version (see
   "Verification").

### After an automatic rollback (production, MW.6 onward)

`deploy-production` probes the new version's health (three healthy answers in a row) and rolls back
at once, without a second approval, to the version that served before, but only when that version
answered healthy against the applied schema just before the deploy. When `check-production` fails
later, `rollback-production` waits for the `marketing-prod` approval (GitHub requires it for every job
of the environment), refuses if production no longer serves the version this run deployed (a later
secret change such as `MAINTENANCE_MODE=on` is a new version, and Wrangler's rollback in CI accepts its
"secrets have changed" prompt, which would undo it), rolls back to the recorded version, and checks
that it serves all traffic and answers healthy. Neither ever runs a D1 command. Afterwards: run
"Verification", find the cause, fix forward.

### Close a broken Worker

- Keep it up but refuse every mutating route and the cron: `printf on | npx --no-install wrangler
  secret put MAINTENANCE_MODE --name marketing-preview` (the value is not secret). The static pages
  stay up.
- Take it down (the preview only): `npx --no-install wrangler delete marketing-preview`. The database
  `waitlist-preview` stays; the secrets go with the Worker, so a later deployment is a first
  deployment again.

### Schema compatibility

- No workflow job migrates or rolls back a database; the token has no D1 permission (MW-D25).
- Migrations are expand-only unless a separate reviewed PR contracts the schema. An expand migration
  raises `schema_version.version` and keeps `min_code_level`, so every earlier code version keeps
  running and stays a rollback target. A contract migration also raises `min_code_level` above the
  level of the code it leaves behind, which then answers 503 with `schemaCurrent: false` instead of
  running against tables it does not know, and is no rollback target.
- Never apply a migration while a "Marketing deploy" run is in progress: the rollback target is chosen
  from the health read just before the deploy.

## Verification

- The `marketing-prod` environment (Settings, Environments) still has its protection: the required
  reviewer (the maintainer) and deployment branches `main` only. They, not the workflow's `if:`
  conditions, stop a modified copy of the workflow on another branch from using the token.
- The health answer above is healthy, and `wrangler deployments status` shows the expected version at
  100 %.
- The full post-deploy check, from the repository root, with the artefact of the run (Docker; the
  check sends no credential):

  ```shell
  run=18234567890                                   # the run that built the version now serving
  work=~/hookrelay-private/check-$run
  gh run download "$run" --name marketing-deploy --dir "$work"
  cd marketing-site && npm ci --ignore-scripts
  node scripts/deploy-artefact.ts unpack --archive "$work/marketing-deploy.tar" \
    --sha256 "$(cut -d' ' -f1 "$work/marketing-deploy.tar.sha256")" --out "$work/unpacked"
  MARKETING_DEPLOY_CHECK_DIR="$work/unpacked" scripts/check-deployment-in-container.sh "$work/check.log" \
    --environment preview --origin "$PREVIEW_ORIGIN" --site /artefact/site --config /artefact/wrangler.preview.json --browser
  node scripts/scan-deploy-output.ts "$work/check.log" && tail -1 "$work/check.log"
  ```

  The last line is `{"environment":"preview","checks":N,"failed":0}`.

## Rollback

Every action here is reversible by another deployment: a rollback is undone by dispatching the
workflow again (or `wrangler rollback` to the newer version), maintenance mode by deleting the
`MAINTENANCE_MODE` secret, a deleted preview by a first deployment. A database is never part of a
rollback: data problems follow [marketing-waitlist-restore.md](marketing-waitlist-restore.md).

## Escalation

The maintainer owns the marketing account and decides every production step. A secret or token in a
log, artefact or page is handled under [secret-compromise.md](secret-compromise.md) and
[incident-response.md](incident-response.md). A real address accepted by the preview, or real mail
from it, is a privacy incident: close the preview, erase the entry
([marketing-waitlist-restore.md](marketing-waitlist-restore.md) names the tools) and record it.
Cloudflare outages: there is no failover; the site and API are down together, nothing is lost.
