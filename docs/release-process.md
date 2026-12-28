# Release process

Remediation step R8.2 (audit B.2 "Supply chain and CI"). This document describes how a HookRelay
release is cut, what it contains, how a deployment consumes it, and which checks stand between a
commit and a published image. The workflow is `.github/workflows/release.yml`; the image is built
from `backend/Dockerfile`.

**Status (2026-12-03):** the workflow exists but has not run on GitHub yet. Nothing has been
published to GHCR and no release tag exists. The first run must be a maintainer-triggered dry run
(see [Dry run](#dry-run)).

## What a release is

A release is an annotated SemVer tag `vX.Y.Z` (no leading zeros, no suffix) on a commit of `main`
whose `Verify` run is green. Pushing the tag starts the `Release` workflow:

0. **`release-notes` job** (`contents: read` only): `scripts/check-release-notes.sh` refuses a tag
   that is not `vX.Y.Z` or has no usable release notes ([Release notes](#release-notes)). `verify`
   needs it, so such a tag fails within a minute, before any gate or build runs.
1. **`verify` job** (only after `release-notes` passed): the whole of `verify.yml`, called as a reusable workflow on the tagged commit
   (build, unit/integration/e2e tests, docs, stack-version, configuration and image-pin checks,
   compose smoke with Newman, observability checks, Trivy, OWASP Dependency-Check, CodeQL, the
   dashboard's Playwright suite). The
   gates run in parallel jobs after a dependency warm-up (`gradle-dependencies`; then `checks`,
   `test-shard-1` to `test-shard-3`, `images`, `frontend`, `static-analysis-typescript`,
   `dependencies`, `osv-lockfile`, `static-analysis`; after `images`, `image-smoke`,
   `image-topology`, `image-scans` and the `frontend-e2e` jobs (one per browser) in parallel on the
   images `images` built; `build` requires
   all of its parts), and the documentation-only path filter applies to pull requests only, so a
   release runs every gate. The `images` job's images are test builds; the `release` job below
   builds the release images again from source. `release.yml` only calls `verify.yml` and needs its
   result, so it follows this layout without a change of its own.
2. **`release` job** (only after `verify` passed):
   1. resolves the coordinates and, before the release build, refuses a tag that is not `vX.Y.Z`,
      a tag without usable release notes (the same script again, a second guard), or a tag whose
      commit is not on `main`;
   2. builds `ghcr.io/lord-lava/hookrelay:vX.Y.Z` from source with
      `--build-arg APP_VERSION=X.Y.Z --build-arg VCS_REF=<commit>` (strict Gradle dependency
      verification inside the build stage) and checks the version label. The release build takes
      no Gradle cache and no dependency seed: its build stage resolves every dependency online from
      an empty Gradle home ([Caches](testing.md#caches)), and `scripts/docker-build-ci.sh` retries
      only a build that Gradle's dependency resolution failed with HTTP 429 (five attempts, at most
      825 s of waiting, never after a dependency verification failure; a 429 that outlasts them is
      [re-run](#re-running-a-release)). The release's own `verify` run builds its
      test images seeded from the tag's or `main`'s Gradle cache entry, so its Postman, Playwright
      and Trivy evidence is about those images; this job rebuilds the backend image unseeded and
      runs its own Trivy gate and compose smoke (steps 3 and 4) on it, and it never loads or
      retags an image that `verify` built;
   3. **Trivy gate**: `HOOKRELAY_IMAGE=<image> scripts/scan-containers.sh`, which fails on any
      HIGH or CRITICAL vulnerability, any secret in the tracked files, or a scanner error, and
      writes the image SBOM. Nothing is pushed before this step passes;
   4. **compose smoke of the exact artefact**: `scripts/verify-compose.py --image <image>
      --expect-revision <commit> --e2e` (image contract, healthy container under a read-only root
      filesystem, then the end-to-end delivery assertions);
   5. builds the dashboard image `ghcr.io/lord-lava/hookrelay-frontend:vX.Y.Z` from `frontend/`
      with the same build arguments (step F.3), runs the same Trivy gate on it without an ignore
      file (`HOOKRELAY_SCAN_REPORT_NAME=frontend`), checks its image SBOM with
      `scripts/check-frontend-sbom.py`, and smoke-runs it (user 1000, read-only root, no network,
      healthy, `GET /healthz` answers `ok`, the root file system not writable); then
      `npm ci --ignore-scripts` and `scripts/frontend-sbom.sh` write the dashboard's lock-file
      inventory;
   6. generates the application SBOM with `./gradlew cyclonedxBom -PappVersion=X.Y.Z`;
   7. pushes `vX.Y.Z` and `sha-<first 12 characters of the commit>` and records the digest; pushes
      the dashboard image the same way, checks that the registry digest resolves to the scanned
      image ID, and writes `frontend-image-digest.txt`;
   8. signs both images by digest with keyless cosign and attests the application SBOM to the
      backend image and the dashboard's checked image SBOM to the dashboard image
      (`--type cyclonedx`), then verifies all four with the identity a deployment will require;
   9. creates the GitHub Release with the assets below; its body is the tag's
      `docs/release-notes/vX.Y.Z.md` followed by GitHub's generated notes (the merged pull
      requests).

The `release` job holds `contents: write`, `packages: write` and `id-token: write`; every other
job keeps `contents: read` (the called `verify` jobs additionally get what `verify.yml` already
requests for CodeQL). Every action is pinned by commit SHA with a version comment.

## Release artefacts

| Artefact | Where | Content |
|---|---|---|
| Image | `ghcr.io/lord-lava/hookrelay:vX.Y.Z` and `:sha-<12>` | the backend image; deploy it by digest, never by tag |
| `image-digest.txt` | GitHub Release asset | `ghcr.io/lord-lava/hookrelay@sha256:<digest>`, the reference a deployment uses |
| `postgres-image-digest.txt` | GitHub Release asset | `ghcr.io/lord-lava/hookrelay-postgres@sha256:<digest>` (PostgreSQL with pgBackRest, step R8.5; Trivy-gated and signed like the application image), the `HOOKRELAY_POSTGRES_IMAGE` of a deployment |
| `keycloak-image-digest.txt` | GitHub Release asset | `ghcr.io/lord-lava/hookrelay-keycloak@sha256:<digest>` (the optimized build of the pinned Keycloak image from `deploy/keycloak/Dockerfile`, step A.1; Trivy-gated with its reviewed, expiring exceptions (`deploy/keycloak/trivyignore.yaml`) and signed like the application image), the `KEYCLOAK_IMAGE` of a deployment |
| `hookrelay-keycloak-image-X.Y.Z.cdx.json`, `trivy-keycloak-X.Y.Z.json` | GitHub Release assets | the Keycloak image's CycloneDX inventory and the HIGH/CRITICAL report its gate evaluated |
| `hookrelay-api-X.Y.Z.cdx.json` | GitHub Release asset; cosign attestation on the image | CycloneDX 1.6 SBOM of the resolved Gradle dependencies (`backend/build/reports/cyclonedx/application.cdx.json`). It also lists build- and test-scope libraries; those carry the property `cdx:maven:package:test` = `true` and are not in the image |
| `hookrelay-image-X.Y.Z.cdx.json` | GitHub Release asset | CycloneDX inventory of the image as built (Ubuntu packages, the JRE, the application's jars), produced by Trivy |
| `trivy-image-X.Y.Z.json` | GitHub Release asset | the HIGH/CRITICAL vulnerability report the gate evaluated |
| `frontend-image-digest.txt` | GitHub Release asset | `ghcr.io/lord-lava/hookrelay-frontend@sha256:<digest>` (the dashboard, step F.3; Trivy-gated without exceptions and signed like the application image), the `HOOKRELAY_FRONTEND_IMAGE` of a deployment |
| `hookrelay-frontend-image-X.Y.Z.cdx.json` | GitHub Release asset; cosign attestation on the dashboard image | the dashboard image's CycloneDX SBOM from its Trivy scan, passed by `scripts/check-frontend-sbom.py` (no `sharp`, `@img/*`, `@next/swc-*` or Playwright package; a `next` and an operating-system component) |
| `trivy-frontend-X.Y.Z.json` | GitHub Release asset | the HIGH/CRITICAL report the dashboard image's gate evaluated |
| `hookrelay-frontend-lockfile-inventory-X.Y.Z.cdx.json` | GitHub Release asset, **not attested** | the dashboard's lock-file dependency inventory (`scripts/frontend-sbom.sh`): all platforms, optional and dev-optional entries included; it does not describe the image |
| Signature | GHCR, Rekor transparency log | keyless cosign signature of the digest; the certificate names this repository's `release.yml` at the tag |

The workflow also uploads the assets and `backend/build/reports/` as the run artifact
`release-assets-and-reports` (30 days), including for dry runs. Verify and Release include
`postgres-scan-image-id.txt` next to the PostgreSQL scan reports. Release confirms that the
registry digest resolves to the scanned image ID before making `postgres-image-digest.txt`
available for deployment, and does the same for the Keycloak image and `keycloak-image-digest.txt`
and for the dashboard image and `frontend-image-digest.txt`.

No artefact carries a source offer, licence notices for the images' operating-system packages or
their sources. Whether a GHCR package is made public is the maintainer's decision; the
source-availability review of
[dependency-review.md](dependency-review.md#hookrelays-own-licence--2026-12-05) must be complete,
with any materials it requires, before a package is made public or shared outside the project.

## Cutting a release (operator)

1. Commit the release notes `docs/release-notes/vX.Y.Z.md` to `main` ([Release notes](#release-notes))
   and confirm that `Verify` is green on the `main` commit to release. In the same pull request, write
   the developer documentation's changelog entry `docs-site/src/content/docs/changelog/vX.Y.Z.md`
   (`.mdx` when it uses `<Claim>`)
   ([Developer documentation](#developer-documentation)); its `contractVersion` is the release's
   `info.version` of `docs/openapi.yaml`.
2. Create and push an annotated tag on that commit (this is the outward action that publishes):

   ```bash
   git tag -a v0.2.0 -m "HookRelay v0.2.0" <commit on main>
   git push origin v0.2.0
   ```

3. Watch the `Release` run. If any step fails before the push, nothing is published: fix the cause
   on `main` and release the next patch version. The one exception is a run whose only failure is
   a dependency repository's HTTP 429 in the release image build: it is re-run on the same tag
   ([Re-running a release](#re-running-a-release)). Never move, delete or re-push a released tag;
   a bad release is superseded by a new version and handled by redeploying the previous digest
   ([deploy-rollback-rollforward.md](runbooks/deploy-rollback-rollforward.md), remediation step
   R8.6).
4. Once the GitHub Release exists, add the release's line to the [release log](#release-log) in a
   documentation pull request to `main`.

### Re-running a release

Accepted by the maintainer on 2026-12-15 (decision 78). The release image build resolves every
dependency online from an empty Gradle home ([Caches](testing.md#caches)), so a dependency
repository (Maven Central, for v0.3.1) can rate-limit it, and `scripts/docker-build-ci.sh` retries
only that: five attempts, the waits doubling from 60 s to a cap of 240 s, each up to a quarter off
either way (at most 825 s in all). A 429 that outlasts the retries is transient and external; a new
patch version would only renumber the same commit. Such a run is therefore re-run, its failed jobs
only, on the same tag and commit. A re-run starts the failed jobs again on the commit and workflow
file of the original run; the jobs that passed, `verify` among them, keep their results. Nothing
moves, deletes or re-pushes the tag, and the rule "fix the cause on `main` and release the next
patch version" holds for every other failure. The checks below apply to the run's last attempt, so a
re-run that fails with the same 429 can be re-run again on the same terms, and one that fails in any
other way falls under that rule.

Before re-running, the operator checks all three, from the run's last attempt:

1. **Only the image build failed.** The only job that did not pass or was not skipped is
   `release`, and its only such step is "Build the release image from source with strict
   dependency verification", which failed; no other job or step failed, was cancelled or timed
   out.
2. **The log shows only the 429 pattern.** The failed step's log holds the script's last line
   "Gradle's dependency resolution in the image build still received HTTP 429 on attempt 5 of 5",
   and no line reports a dependency verification failure ("Dependency verification failed" or
   "failed verification"; the script never retries those, and they are not transient).
3. **Nothing was pushed or published, and the tag has not moved.** The steps that push the images,
   sign them and create the GitHub Release did not run (`skipped`), the tag has no GitHub Release,
   and the tag still points at the run's commit (a re-run builds the run's commit, while
   `gh release create` attaches the release to wherever the tag points now).

```bash
run=<run id>; tag=vX.Y.Z
# 1. Every job and step that neither passed nor was skipped: only the release job's image build.
gh run view "$run" --json jobs --jq '.jobs[] | select(.conclusion != "success" and .conclusion != "skipped")
  | {job: .name, conclusion,
     steps: [.steps[] | select(.conclusion != "success" and .conclusion != "skipped") | [.name, .conclusion]]}'
# 2. The 429 pattern: the first count is 1, the second 0 (grep -c exits 1 on a count of 0).
gh run view "$run" --log-failed > "release-$run-failed.log"
grep -c "still received HTTP 429 on attempt 5 of 5" "release-$run-failed.log"
grep -cE 'Dependency verification failed|failed verification' "release-$run-failed.log" || true
# 3. Nothing published: every publication step skipped, no GitHub Release for the tag, and the
#    tag still on the run's commit (the two hashes are equal).
gh run view "$run" --json jobs --jq '.jobs[] | select(.name == "release") | .steps[]
  | select(.name | test("^(Push|Install cosign|Sign|Create the GitHub Release)")) | [.name, .conclusion]'
gh release view "$tag"   # fails: release not found
gh run view "$run" --json headSha --jq .headSha; git ls-remote origin "refs/tags/$tag^{}" | cut -f1
# Then re-run the failed jobs only; the tag stays where it is.
gh run rerun "$run" --failed
```

GitHub allows a re-run up to 30 days after the run started. The operator records the re-run in
the release's line of the [release log](#release-log): the failed attempt, its failure and the
attempt that published.

### Release log

One line per published release, from v0.3.1 (decision 78) on; earlier releases are on the
repository's Releases page. "Published" is the GitHub Release's publication time, and "Attempt" is
the attempt of the Release run that published it.

| Release | Commit | Published (UTC) | Release run | Attempt | Re-run |
|---|---|---|---|---|---|
| v0.3.1 | `63afdb1b` | 2026-12-13T22:57:43Z | [49172199334](https://github.com/Lord-Lava/hookrelay/actions/runs/49172199334) | 2 | Attempt 1 failed in the `release` job's image build only: Maven Central answered HTTP 429 on all three attempts of the script then in force (waits of 24 s and 69 s); nothing was pushed or published. Attempt 2 (`gh run rerun 49172199334 --failed`, the `release` job only) passed; the tag did not move. Made before this rule; decision 78 records it as the first re-run |
| v0.3.2 | `071beb8c` | 2026-12-14T17:53:28Z | [49348730873](https://github.com/Lord-Lava/hookrelay/actions/runs/49348730873) | 1 | none |
| v0.4.0 | `f890e6fa` | 2026-12-15T09:11:41Z | [49501074674](https://github.com/Lord-Lava/hookrelay/actions/runs/49501074674) | 1 | none |
| v0.4.1 | `3a9a89e4` | 2026-12-15T23:09:05Z | [49667202552](https://github.com/Lord-Lava/hookrelay/actions/runs/49667202552) | 1 | none |
| v0.4.2 | `bc62781c` | 2026-12-26T14:25:09Z | [51958325853](https://github.com/Lord-Lava/hookrelay/actions/runs/51958325853) | 1 | none |
| v0.4.3 | `65194f8d` | 2026-12-28T07:54:14Z | [52248267008](https://github.com/Lord-Lava/hookrelay/actions/runs/52248267008) | 1 | none |
| v0.4.4 | `TAG_COMMIT_MISSING_V044` | PUBLICATION_TIME_MISSING_V044 | [RUN_ID_MISSING_V044](https://github.com/Lord-Lava/hookrelay/actions/runs/RUN_ID_MISSING_V044) | ATTEMPT_MISSING_V044 | RERUN_MISSING_V044 |

Tags should be protected by a repository ruleset (only maintainers may create `v*` tags; no
update or deletion). That is a repository setting and an operator task; it is not configured yet.

## Release notes

Every release tag `vX.Y.Z` has a committed, non-empty `docs/release-notes/vX.Y.Z.md` on `main`
without the placeholder marker `**Placeholder` (text still to be written). The `Release`
workflow's first job, `release-notes`, checks it with `scripts/check-release-notes.sh` before
`verify` starts, so no gate, build or publication runs for a tag without usable notes; the
`release` job runs the same script again before its build. A dry run of a tag fails the same way;
a dry run on a branch needs none. When it creates the GitHub Release it passes the file with `--generate-notes
--notes-file`, so GitHub puts the file in front of the generated list of merged pull requests.
(`gh release create` sends the file as the release body with `generate_release_notes: true`, and
GitHub's "Create a release" API prepends a given body to the generated notes.) Nobody edits the
release body by hand.

The file starts with `## Mandatory upgrade steps`: the steps an operator must do before
`deploy.sh` of that release deploys (a new secret, setting or `egress.conf` entry; deploy/README.md,
Upgrades, has the full procedure), or the single line "None." The text is the release body, so it
uses plain file references, not relative links. A pull request that adds an upgrade step adds it
to the notes file of the next release, creating the file if needed, so the steps are written and
reviewed with the change itself. Text that depends on work not merged yet starts with
`**Placeholder`; the release refuses the file until that text is final. Only the newest notes file
may hold a placeholder, and only one that says when it is removed (`**Placeholder, to remove once
...`); the notes of a released tag and every earlier file are final (decision 61, confirmed by the
maintainer, 2026-12-14; `scripts/test_release_workflow.py` checks the committed files).

Requiring the file for every tag is Accepted (maintainer, 2026-12-12): it is the simpler and more
robust rule. The alternative, requiring it only
when the release changes an upgrade-relevant file since the previous tag (`deploy/.env.prod.example`,
`deploy/egress/egress.conf.example`, the secret names of `render-secrets.sh`), depends on the
previous tag and on a list of files that can go stale, and a patch release without upgrade steps
costs one line either way.

| Release | Notes | Mandatory upgrade steps |
|---|---|---|
| v0.3.0 | [docs/release-notes/v0.3.0.md](release-notes/v0.3.0.md) | PostgreSQL's external data volume (`HOOKRELAY_PG_VOLUME`, `HOOKRELAY_HOST_NAME`; the scripted restore); the dashboard's first deployment (`HOOKRELAY_FRONTEND_IMAGE`, `frontend-image-digest.txt`, `HOOKRELAY_CONSOLE_ENABLED=true`); on-host monitoring (ADR-040): secrets, `egress.conf`, settings, the Healthchecks.io checks |
| v0.3.1 | [docs/release-notes/v0.3.1.md](release-notes/v0.3.1.md) | before the checkout, confirm in `sops edit` that `alertmanager-heartbeat-url` ends with the check's UUID or slug; deploy with `unlock.sh` (it renders the derived secret `alertmanager-heartbeat-fail-url` of decision 47); then prove the alert-email failure signal once on the beta host |
| v0.3.2 | [docs/release-notes/v0.3.2.md](release-notes/v0.3.2.md) | None. |
| v0.4.0 | [docs/release-notes/v0.4.0.md](release-notes/v0.4.0.md) | reload the firewall right after the checkout (Keycloak's SMTP chain admits TCP 465 alone); transactional email (ADR-041): `HOOKRELAY_EMAIL_ENABLED` right after the checkout; on a console host `true`, after the E7 step 0 stop gate on alert-email hosts (needs the v0.3.x release with decision 47's `/fail` signal, v0.3.1), the verified sending domain (DNS) and the backend's own Resend key, with the `HOOKRELAY_EMAIL_*` sender and budget settings (the beta 40 and 1,000) and `resend-api-key` added only once v0.4.0 is checked out; Keycloak's SMTP through Resend stays off until the operator enables it (the beta and staging only, after staging's verification window and the beta's `/fail` proof) |
| v0.4.1 | [docs/release-notes/v0.4.1.md](release-notes/v0.4.1.md) | None, unless a host sets a `hookrelay.delivery.retry.schedule` step below 2 s: raise it to at least 2 s before deploying |
| v0.4.2 | [docs/release-notes/v0.4.2.md](release-notes/v0.4.2.md) | take a logical dump of database `keycloak` before `deploy.sh`: Keycloak 26.8.4 changes its schema, so a rollback to v0.4.1's Keycloak needs the dump restored |
| v0.4.3 | [docs/release-notes/v0.4.3.md](release-notes/v0.4.3.md) | before `deploy.sh`: install the changed Docker drop-in and run `systemctl daemon-reload`; after it, on a host with the dashboard: one run of `configure-realm.sh` with a temporary administrator (Keycloak stops for a short time); a host on v0.4.1 also needs v0.4.2's step |
| v0.4.4 | [docs/release-notes/v0.4.4.md](release-notes/v0.4.4.md) | None for a host on v0.4.3; a host on v0.4.2 also needs v0.4.3's two steps, a host on v0.4.1 v0.4.2's as well |

## Developer documentation

Every release from v0.3.1 has a developer documentation build (`docs-site/`,
[DEVELOPER_DOCS_PLAN.md](DEVELOPER_DOCS_PLAN.md) Section 8.3, step DD.4): the pages of the tag,
built against the tag's `docs/openapi.yaml` and `docs/receiving-webhooks.md`, with content marked
`since` a later release left out. Its changelog check needs an entry
`docs-site/src/content/docs/changelog/vX.Y.Z.md` (or `.mdx`) for every documented tag, with the sections Added,
Changed, Deprecated, Removed, Fixed and Security; an entry for the next release can be written
before the tag with `since` set to it, and it stays out of every earlier release's build. The
documentation gates never block a product release: `verify.yml` skips them when Release calls it
(D-DD25), and `release.yml` neither builds nor deploys the documentation. On pull requests and on
`main`, the gates build an unreleased preview, whose changelog check only warns about a tag without
its entry, so a missing entry never blocks product work either; the documentation's own release
build of that tag fails. An erratum never changes the changelog (Section 8.3), so a tag without its
entry is not documented, and the next release documents both.


## v0.4.0 milestone

v0.4.0 ships the transactional email (#105), Keycloak's SMTP through Resend (#118), the delivery
wire details (#125), the dark-first dashboard (#124) and the developer documentation's builds and
deploy (DD.4 and DD.5).

**The order of the merges.** #123, then #125, then #124, then DD.4, then DD.5. The tag goes on DD.5's
merge commit.

**What the milestone needs.** The **tag** waits only for the pre-tag items. The **milestone** is
complete after the post-release items, ending with DD.6's PASS ([DEVELOPER_DOCS_PLAN.md](DEVELOPER_DOCS_PLAN.md),
step DD.6). DD.6 passes with `noindex` still on. Nothing here waits for itself:

1. DD.5 is merged.
2. v0.4.0 is tagged.
3. The documentation is deployed to `pages.dev`.
4. The custom domain is attached.
5. If the DD.6 preparation pull request merged after the tag, its merge commit is deployed as a
   content erratum, so that the quickstart says onboarding is invitation-only (criterion 9).
6. DD.6's criteria and its independent review are done, with `noindex` on.
7. DD.6 records PASS: the milestone is complete.
8. Later, and outside the milestone: after the naming decision (#75, MW-Q20), the launch erratum
   removes `noindex`.

Criterion 9 is met by invitation-only onboarding, so DD.6 does not wait for Keycloak's SMTP on the
beta. Self-service sign-up is a later change, once that SMTP is on. The Phase 9 and R9.2
requirements are unchanged.

### Pre-tag

- Every pull request above is merged in that order, and Verify passed on `main` at DD.5's merge commit.
- The tag preparation of this document: the notes file (`scripts/check-release-notes.sh v0.4.0`)
  and the changelog entry `docs-site/src/content/docs/changelog/v0.4.0.md`.
- In parallel, and not blocking the tag, the maintainer's setup for the documentation
  (`dd6-maintainer-actions.md`, part A):
  - the Cloudflare project and token;
  - `docs-prod`, with its required reviewer and with "Allow administrators to bypass" off;
  - private vulnerability reporting;
  - the support mailbox;
  - the support decision (Q-DD09);
  - the people for the timed sessions, the accessibility review and the rollback rehearsal.

### Tag

`git tag v0.4.0` on DD.5's merge commit, as above. `release.yml` needs no Cloudflare credential or
variable: the documentation deploy is `workflow_dispatch` only.

### Post-release

1. **The documentation deploy.** After Verify's push run of the tagged commit has passed, the maintainer dispatches "Docs deploy" with
   `release_tag` = `v0.4.0`.
   - They approve `deploy-preview`, then `deploy-production`, and the post-deploy checks pass on
     `pages.dev`.
   - The release artefact is then attached to the release
     ([docs-site-deploy-rollback.md](runbooks/docs-site-deploy-rollback.md)).
2. **The custom domain.**
   - The maintainer attaches `docs.hook-relay.dev` to the project and adds its CNAME at Name.com.
   - The post-deploy check passes on `https://docs.hook-relay.dev`.
   - Then the maintainer adds the Bulk Redirect without subdomains.
3. **The invitation-only sentence, if needed.** If the DD.6 preparation pull request merged after
   the tag, the maintainer dispatches "Docs deploy" with `release_tag` = `v0.4.0` and its merge
   commit as `docs_commit`. It is a content erratum: the quickstart now says that accounts are
   enabled by invitation. It is also the rollback rehearsal's second deployment, and the rehearsal
   ends with production back on it.
4. **DD.6's criteria.** Fill them in `docs/verification/developer-docs-launch.md`, measured on
   `https://docs.hook-relay.dev` with `noindex` on:
   - the timed quickstart sessions;
   - the manual accessibility review;
   - criteria 9 and 10;
   - the certificate;
   - the rollback and deletion rehearsal, by someone other than the runbook's author.
5. **The independent review** of the launch record: APPROVE.
6. **The milestone is complete** when DD.6 records PASS with that APPROVE. Only then may external
   customers be onboarded (D-DD17), by invitation.

### After the milestone: the launch erratum

It waits for the naming decision (#75, MW-Q20), and it is not part of DD.6.

- **The pull request.** A reviewed pull request changes only `launched = false` to `true` in
  `docs-site/src/launch.ts`, and fills in the record's `Naming decision (#75)` line in the same
  commit.
- **The dispatch.** It is dispatched with `release_tag` = `v0.4.0` and `docs_commit` = that commit.
  Every gate runs again. Afterwards latest is indexable on the custom domain, and `pages.dev` stays
  `noindex`.
- **Another `docs-site/` change in between.** Any change to `main` in `docs-site/` outside the
  pages, samples and deploy project, Dependabot's included, blocks every erratum of v0.4.0, the
  launch erratum included. Either hold such changes until the launch erratum has run, or launch with
  the next release instead. A release whose `launch.ts` says `true` deploys only with a launch record
  that passes the same checks.

## Dry run

A manual run defaults to `dry_run: true`. It builds the image, runs the Trivy gate, the compose
smoke and the SBOM generation, and skips the push, the signature, the attestation and the GitHub
Release; the skipped steps show as skipped and the run summary says so. On a branch the version is
`0.0.0-dryrun.<first 12 characters of the commit>`. A run with `dry_run: false` publishes only
from a `vX.Y.Z` tag on `main`; on a branch it fails before building.

```bash
gh workflow run release.yml --ref <branch> -f dry_run=true
```

## Image contract

`backend/Dockerfile` and `scripts/verify-compose.py` (assertion `image-contract`) agree on:

- **Base images** pinned by tag and multi-platform index digest
  ([stack-versions.md](stack-versions.md), note 4).
- **User** `10001:app`; no root process.
- **Labels** `org.opencontainers.image.source`, `.revision` (the commit; empty when built without
  `VCS_REF`, which the smoke rejects), `.version`, `.title`, `.description`.
- **Ports**: 8080 is the public API listener; 9090 is the private management listener
  (ADR-022). 9090 must never be published to a public interface (R8.3 enforces it in `deploy/`).
- **HEALTHCHECK**: `GET /actuator/health/liveness` on `127.0.0.1:9090` with bash's `/dev/tcp` (no
  extra package; nothing is written, so it works on a read-only root filesystem as the non-root
  user). Interval 15 s, timeout 3 s, start period 90 s with a 2 s start interval (Docker Engine 25
  or later), 3 retries. Liveness has no dependency, so a database or broker outage does not mark the
  container unhealthy. It never probes the public listener (guarantee G15). A deployment that
  changes `management.server.port` must override the healthcheck.

Docker does not restart an unhealthy container by itself, and Compose's `restart:` policy reacts to
the process exiting, not to health. The health status is consumed by `depends_on: condition:
service_healthy`, `docker compose up --wait` and operators; readiness (`/actuator/health/readiness`)
is for the reverse proxy (R8.3). Kubernetes ignores `HEALTHCHECK` (deferred, D-13).

Inspect a built image:

```bash
docker image inspect --format '{{json .Config.Healthcheck}} {{.Config.User}} {{json .Config.Labels}}' <image>
```

## Consuming a release (deployments)

A deployment names the image by digest only, taken from `image-digest.txt`:

```bash
HOOKRELAY_IMAGE=ghcr.io/lord-lava/hookrelay@sha256:<digest>
python3 scripts/check-image-pins.py --reference "$HOOKRELAY_IMAGE"
```

Check out the release in `/opt/hookrelay` first and reload the host firewall from it
(`systemctl reload hookrelay-egress`; [Upgrades](../deploy/README.md#upgrades)): `deploy.sh`
refuses to deploy while the loaded policy's digest differs from the checkout's
`deploy/egress/hookrelay-egress.nft`, because new firewall rules apply only after the reload.

A release that adds a secret, a setting or an `egress.conf` entry lists the mandatory upgrade steps
in its release notes ([Release notes](#release-notes), at the top of the GitHub release body) and in
[deploy/README.md, Upgrades](../deploy/README.md#upgrades); `deploy.sh` refuses until they are done.
The first such release is v0.3.0 ([its notes](release-notes/v0.3.0.md)): the external PostgreSQL
volume of the scripted restore (below); the dashboard's `HOOKRELAY_FRONTEND_IMAGE` and its asset;
and on-host monitoring (ADR-040), with the secrets `grafana-admin-password` and, on the beta host
and in production, `alertmanager-smtp-password` and `alertmanager-heartbeat-url`, the
`HOOKRELAY_ALERT_*` settings, and in `egress.conf` the SMTP relay's port and
`HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true`.

For PostgreSQL, set `HOOKRELAY_POSTGRES_IMAGE` from `postgres-image-digest.txt` and install that
asset on the host as described in [the deployment procedure](../deploy/README.md#provisioning-order).
`deploy.sh` rejects a missing asset or a different PostgreSQL image reference before pulling images.
Keycloak (step A.1) follows the same rule: `KEYCLOAK_IMAGE` from `keycloak-image-digest.txt`, the
asset installed as `deploy/keycloak-image-digest.txt`, and `deploy.sh` refuses a different
reference. So does the dashboard (step F.3): `HOOKRELAY_FRONTEND_IMAGE` from
`frontend-image-digest.txt`, installed as `deploy/frontend-image-digest.txt`.

**Mandatory upgrade, the release with the scripted restore** (v0.3.0; accepted by the maintainer on
2026-12-12): `deploy/compose.prod.yml` mounts PostgreSQL's data directory as the external volume
that `HOOKRELAY_PG_VOLUME` names. Right after checking that release out, a host deployed earlier adds
`HOOKRELAY_PG_VOLUME=hookrelay-prod_postgres_data` (the volume Compose created) and
`HOOKRELAY_HOST_NAME=<uname -n>` to `deploy/.env.prod`, then runs `deploy.sh`, which refuses
without the setting or without the volume. Going back to an earlier release needs both lines
removed first ([deploy/README.md, Mandatory upgrade](../deploy/README.md#mandatory-upgrade-hookrelay_pg_volume)).

`deploy/compose.prod.yml` (remediation step R8.3) reads the backend reference as `image: ${HOOKRELAY_IMAGE:?...}`,
a required variable without a default, like `HOOKRELAY_POSTGRES_IMAGE` and
`HOOKRELAY_FRONTEND_IMAGE`. Every third-party `image:` under `deploy/` must be a literal
`<name>:<tag>@sha256:<digest>`. Before a deployment that requires signatures, verify the signature
and the SBOM attestation of both HookRelay images (`deploy.sh` does this for `HOOKRELAY_IMAGE` and
`HOOKRELAY_FRONTEND_IMAGE` when `HOOKRELAY_REQUIRE_SIGNATURE=true`; the commands below show the
backend image):

```bash
cosign verify \
  --certificate-identity-regexp '^https://github\.com/Lord-Lava/hookrelay/\.github/workflows/release\.yml@refs/tags/v[0-9]+\.[0-9]+\.[0-9]+$' \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com \
  "$HOOKRELAY_IMAGE"
cosign verify-attestation --type cyclonedx \
  --certificate-identity-regexp '^https://github\.com/Lord-Lava/hookrelay/\.github/workflows/release\.yml@refs/tags/v[0-9]+\.[0-9]+\.[0-9]+$' \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com \
  "$HOOKRELAY_IMAGE"
```

## Rules per environment

| Environment | Image source | Additional rule |
|---|---|---|
| Local development | built from source (`docker build backend`) or the host jar | none |
| Internal test (CI) | `hookrelay-review:local`, built by `Verify` with `VCS_REF` | compose smoke and Trivy on every run |
| Private beta | only GHCR digests from a tagged release | `HOOKRELAY_IMAGE` checked with `--reference`; rollback by the previous digest |
| Paid production | as private beta | `cosign verify` and `cosign verify-attestation` at deploy time, failing the deployment |
| Business-critical | as paid production | nightly Trivy rescan of the deployed digest; a registry mirror so a registry outage does not block a rollback |

## Scan scope

- **Gated**: the backend image, on every `Verify` run and again in `Release` before publication
  (HIGH/CRITICAL, scanner errors fail; a database that cannot be downloaded is "not verified", not
  clean). The repository's tracked files are scanned for secrets in the same script. After each
  gate, `scripts/trivy-summary.py` prints one log line per unsuppressed finding (image, target,
  advisory, severity, package, installed -> fixed version; for a secret only its rule ID and file
  path) and the number of suppressed ones, so a failed job names its finding without the report
  artifact; a report the scanner did not write fails the scan as not verified. The backend
  image is always scanned with ignore files disabled: the script refuses
  `HOOKRELAY_TRIVY_IGNORE_FILE` for a HookRelay image. The one exception is `hookrelay-postgres`
  (the official Debian PostgreSQL base plus pgBackRest): `Verify` and `Release` scan it with the
  reviewed, expiring `deploy/postgres/trivyignore.yaml`, which lists only base-package advisories
  that Debian has not fixed; packages with a fix are upgraded in its Dockerfile. The Keycloak image
  `hookrelay-keycloak` (step A.1, the official Keycloak image after `kc.sh build`) is the second
  exception: `Verify` (`hookrelay-keycloak:local`) and `Release` (before the push) scan it with the
  reviewed, expiring `deploy/keycloak/trivyignore.yaml`, which lists only advisories that no
  Keycloak digest fixes yet. The image has no package manager, so a fix arrives as a newer Keycloak
  digest (Dependabot watches `/deploy/keycloak`); the pull request that takes it deletes the
  entries it makes obsolete. The first scan was CI run 47678878411 (5 HIGH findings, approved
  2026-12-06, [dependency-review.md](dependency-review.md#keycloak-2682-quayiokeycloakkeycloak-new)).
  The dashboard image `hookrelay-frontend` (step F.3) is a HookRelay image and has no ignore file:
  `Verify` scans `hookrelay-frontend:local` and `Release` the release build, both with
  `HOOKRELAY_SCAN_REPORT_NAME=frontend` (`trivy-frontend.json`, `trivy-frontend-sbom.cdx.json`).
- **Images HookRelay deploys but does not build**: every digest-pinned image of
  `deploy/compose.prod.yml` and `deploy/staging-receiver/compose.yml` (Caddy, RabbitMQ and the
  staging receiver's `python:3.13.18-alpine`), scanned on every `Verify` run by
  `scripts/scan-deploy-images.sh` (remediation step R8.3), which runs this script with the same
  threshold for each (`HOOKRELAY_IMAGE=<reference> HOOKRELAY_SCAN_REPORT_NAME=deploy-<image>
  HOOKRELAY_TRIVY_IGNORE_FILE=deploy/trivyignore.yaml`; reports `trivy-deploy-<image>.json`, with
  the suppressed findings). Their fixes come from upstream, so a finding that is not fixed upstream
  yet needs a time-boxed exception in `deploy/trivyignore.yaml` that names the advisory, the exact
  component version (and the binary for language packages), the reason it is not exploitable, the
  owner and the expiry date (AGENTS.md section 4.5), recorded in `dependency-review.md`.
  **Current state (2026-12-09):** Caddy carries HIGH findings (Alpine 3.24.4 base packages,
  go-jose and x/net) and Python carries HIGH findings in pip's vendored packages that their latest
  digests do not fix; `deploy/trivyignore.yaml` holds the exceptions the maintainer approved on
  2026-12-05 ([dependency-review.md](dependency-review.md#scan-results-and-exceptions-2026-12-04)). The
  database image `hookrelay-postgres` is built by this repository and gated in `Verify` and
  `Release` with its own approved ignore file, `deploy/postgres/trivyignore.yaml`. RabbitMQ has one
  reviewed glibc exception since 2026-12-09 (`CVE-2026-136270`), and the Python image moved to a
  rebuilt Alpine 3.25 digest that day
  ([dependency-review.md](dependency-review.md#image-security-remediation--2026-12-09-cve-2026-136270-and-python-base-refresh)).
  On 2026-12-11 the Caddy binary's klauspost/compress v1.20.1 gained a HIGH zstd-decoder advisory
  (`CVE-2026-116591`) with no Caddy release to fix it; its short-lived exception was approved by the
  maintainer on 2026-12-11
  ([dependency-review.md](dependency-review.md#caddy-zstd-advisory--2026-12-11-cve-2026-116591)).
  Since ADR-040 (2026-12-12) Prometheus, Alertmanager and Grafana are services of
  `compose.prod.yml`, so the same script scans them. Their exceptions (x/net in the Prometheus
  and Alertmanager binaries, OpenFGA and the disabled Tempo plugin in Grafana) were approved by the
  maintainer on 2026-12-12
  ([dependency-review.md](dependency-review.md#monitoring-images-on-the-deployment-hosts-2026-12-12-adr-040)).
- **CI test-tool image, gated in `Verify`**: the Newman image built from `postman/newman/Dockerfile`
  (CodeRabbit PR #35 X1), with the same HIGH/CRITICAL threshold and its own reviewed, expiring
  ignore file `postman/newman/trivyignore.yaml`, passed as a tool-image argument
  (`scripts/scan-containers.sh hookrelay-newman:ci=postman/newman/trivyignore.yaml`; record in
  [dependency-review.md](dependency-review.md)). It is never deployed or released. The smoke
  receiver's `python:3.13.18-alpine` is scanned as a deploy image (the staging receiver uses the
  same pinned image).

## Not verified yet

- The workflow has not run on GitHub: no dry run, no published image, signature, attestation or
  release (each needs a push and maintainer authorization). This includes the dashboard image's
  steps of step F.3; its smoke step was rehearsed locally on a local build.
- The dashboard image's Trivy gate has not run: locally the vulnerability database cannot be
  downloaded (the image SBOM was generated and passed `check-frontend-sbom.py`), and locally the
  image is built with a substitute that reads npm from a host cache and leaves out the `apk`
  minimum-version upgrade, which this workstation's proxy blocks; CI builds the committed
  Dockerfile.
- The release-notes gate is tested by running the `release-notes` job's and the coordinates step's
  own scripts (`scripts/test_release_workflow.py`); the job order is read from the workflow, not
  observed on GitHub; the body that GitHub builds from the file and the generated
  notes is taken from the `gh` source and GitHub's API reference and has not been observed on a
  release yet.
- Tag protection is not configured.
- Locally, `docker build backend` cannot download Gradle behind the development proxy and Trivy
  cannot download its databases, so the local evidence uses the Dockerfile's runtime stage on a
  host-built jar; CI builds the real Dockerfile and runs Trivy. The deploy-image scans of
  2026-12-04 ran locally with a database fetched on the host and checked against its OCI digest
  (`dependency-review.md`); the backend image was not scanned locally.
