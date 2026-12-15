# Contributing to HookRelay

## Branching strategy

HookRelay uses **GitHub Flow**: `main` is the default, production-ready branch. All changes enter via pull requests. There is no separate `develop` or `master` branch.

### Long-lived branches

| Branch | Purpose | Protected |
|--------|---------|-----------|
| `main` | Default branch; production-ready state | Yes |

### Short-lived feature branches

Create a branch from `main` for every change:

- `feat/…` — new functionality
- `fix/…` — bug fixes
- `docs/…` — documentation changes
- `chore/…` — build/CI/dependency maintenance
- `refactor/…` — internal code improvements with no behavior change
- `security/…` — security-related fixes

Naming example: `feat/webhook-retry-policy`, `fix/ssrf-dns-mixed-answers`

### Branch lifecycle

1. `git checkout -b feat/my-change main`
2. Implement changes with tests.
3. Run `./gradlew spotlessApply clean check bootJar` from `backend/`.
4. Push the branch: `git push -u origin feat/my-change`
5. Open a pull request targeting `main`.
6. Address review feedback; ensure CI passes on the PR.
7. Maintainer merges the PR with a merge commit (see **Merge method** below).
8. GitHub deletes the head branch automatically after merge (repository setting `deleteBranchOnMerge=true`).

## Pull request requirements

Required checks are as configured in the repository settings, which are not visible from the
checkout; `gh api repos/Lord-Lava/hookrelay/branches/main/protection` shows the current rules to
anyone with access. When R0.1 read them on 2026-11-23 they were:

- **Status checks:** `build`, `dependencies`, and `static-analysis` must all pass, and the branch must be up to date with `main` (`strict: true`).
- **Conversation:** All review conversations must be resolved (`required_conversation_resolution: true`).
- **Administrators included:** the rules apply to administrators (`enforce_admins: true`).
- **No force pushes** or branch deletions on `main` (`allow_force_pushes: false`, `allow_deletions: false`).

The `Verify` workflow keeps these three check names. Since the CI speed-up of 2026-12 `build` is an
aggregator job: it passes only when the dependency warm-up (`gradle-dependencies`), the
repository checks (`checks`), the three test shards
(`test-shard-1` to `test-shard-3`, with `e2eTest` in the third), the application SBOM (`sbom`), the image builds (`images`), the
smoke tests, topology checks and scans of those images (`image-smoke`, `image-topology`,
`image-scans`), the dashboard jobs (`frontend`, the per-browser `frontend-e2e` jobs) and
`static-analysis-typescript` all succeeded and the shards ran every test
class exactly once
([`docs/testing.md`](docs/testing.md), "Required checks and the build job"). The protection
therefore needs no change. A pull request that changes only Markdown files which no build, test or
scanner reads (for example `README.md` or `docs/testing.md`, but not `docs/runbooks/`,
`docs/receiving-webhooks.md` or `docs/observability.md`) runs only the documentation checks and the
script tests; the other jobs are skipped by their conditions and `build`, `dependencies` and
`static-analysis` still report success ([`docs/testing.md`](docs/testing.md),
"Documentation-only pull requests"). A pull request that changes only `frontend/`, `docs-site/` and
such Markdown skips the backend test shards, and one that changes only `docs-site/` and such
Markdown also skips the dashboard job and `frontend-e2e`, `image-smoke` and `image-topology`; `build`
still requires every other job ([`docs/testing.md`](docs/testing.md), "Dashboard-only and
documentation-site-only pull requests"). Pushes to `main`, scheduled runs and releases always run
every job.

On that date the protection had no `required_pull_request_reviews` block, so GitHub did not
enforce approving reviews on `main`. Reviews are a process rule; the remediation programme below
defines when an independent review is mandatory (ruling X-22). R8.7 added `.github/CODEOWNERS`; the
code-owner requirement below is a repository setting that still has to be switched on.

PRs should:

- Reference the related issue or design decision in the description.
- Include unit, integration, or contract tests for new behavior.
- Update `docs/architecture.md`, `docs/openapi.yaml`, or ADRs when behavior or contracts change.
- Keep changes focused — one logical change per PR.

### Pull request checklist

- [ ] Tests for the new behaviour, named `givenX_whenY_thenZ` (AGENTS.md section 12), and red-to-green evidence for every fixed defect.
- [ ] `./gradlew spotlessApply clean check bootJar` passed locally (from `backend/`), or the description says which part did not run and why.
- [ ] The description is a verification record under [`docs/VERIFICATION_POLICY.md`](docs/VERIFICATION_POLICY.md): commit, date, environment, exact commands with exit status, `test` and `e2eTest` counts from the JUnit XML, the CI run URL, and an explicit NOT VERIFIED list. Whenever the run has the `junit-xml-shard-1` to `junit-xml-shard-3` artifacts, the reviewer compares the counts with them (the shards together run what `test` runs; `e2eTest` is in shard 3's); the reviewer also compares every behaviour claim with the command that exercised it. A documentation-only pull request runs no shard and has no such artifacts ([`docs/testing.md`](docs/testing.md), "Documentation-only pull requests"): its record says that no test ran in CI, and the reviewer checks that the change really is documentation only. A reviewer who wants the full run anyway starts Verify on the branch by hand (Actions, Verify, "Run workflow", or `gh workflow run verify.yml --ref <branch>`): a `workflow_dispatch` run executes every job and uploads the artifacts.
- [ ] README, `docs/architecture.md` (ADRs), `docs/openapi.yaml` and the runbooks describe the merged behaviour; anything not yet implemented is labelled with the step that will deliver it.
- [ ] No secrets, workstation paths, template tokens, AI-generation markers or attribution footers.

## Remediation programme (2026-11)

The production-remediation programme fixes the findings of
[`docs/PRODUCTION_READINESS_AUDIT.md`](docs/PRODUCTION_READINESS_AUDIT.md) in the steps defined by
[`docs/PRODUCTION_REMEDIATION_MASTER_PLAN.md`](docs/PRODUCTION_REMEDIATION_MASTER_PLAN.md)
(decision D-15). These rules apply to every remediation change in addition to the rules above:

- **Baseline tag.** The audited commit `6c3108773f030aad746fcda0ea5cb570148a1c7c` carries the annotated tag `remediation-baseline`. Never move or delete it; compare remediation work against it.
- **Branches.** One branch per step, named `remediation/R<p>.<n>-<slug>` (for example `remediation/R0.1-baseline`), created from the current `main`.
- **One PR per step.** Each step lands as exactly one PR targeting `main`; do not combine steps or split one step across PRs unless the master plan records an approved exception.
- **Approved exceptions.** Ruling X-16 split R5.1 into R5.1a and R5.1b. In practice the steps have landed in cumulative PRs: #26 (`remediation/production-hardening`, R0.1 to R4.4), #32 (`remediation/phase-5`) and #34 (`remediation/phase-6`). From Phase 6 on, the maintainer decided on 2026-12-02 to use one branch per phase, `remediation/phase<N>`, on which each step adds its own Conventional Commits that name the step; the phase lands as one PR.
- **Commits.** Use Conventional Commits: `type(scope): subject`, with a body that says what changed and why and, for remediation work, names the step (`R<p>.<n>`). Do not add AI attribution footers (no "Generated with" lines and no `Co-Authored-By` lines naming an AI tool).
- **Merge method.** Phase PRs are merged with a merge commit, not squashed (maintainer decision of 2026-12-03, which replaces D-15's squash-merge for the one-branch-per-phase workflow). The cumulative PRs #26, #32 and #34 were merged the same way. A merge commit keeps every step's commits on `main`, so each step stays reviewable and revertible on its own; a squash-merge would fold several steps into one commit. Every commit of a phase branch must therefore compile on its own (`./gradlew compileJava compileTestJava`).
- **PR description.** The description carries the step's completion report: what changed and why, the commands run with their real outcomes and test counts, the red-to-green evidence for each fixed defect, checks that did not run (worded as described in [`docs/development/local-environment.md`](docs/development/local-environment.md)), and unresolved items. It follows [`docs/VERIFICATION_POLICY.md`](docs/VERIFICATION_POLICY.md).
- **Independent review for HIGH-RISK steps.** Steps the master plan marks HIGH-RISK (R1.2, R2.1, R3.1, R3.2, R3.3, R4.3, R4.4, R5.1; ruling X-05) require an independent review by someone who did not author the change, recorded as a GitHub PR review before merge. This is a process rule: on 2026-11-23 GitHub did not enforce reviews on `main`.
- **Architecture decisions.** ADRs are appended to [`docs/architecture.md`](docs/architecture.md), the single ADR file (ruling X-15). ADR-014 to ADR-025 are reserved for their owning steps; amend an ADR with a dated section instead of rewriting it.
- **No known Critical/High defect.** Never merge a PR while a known Critical or High defect remains open inside that step's own scope.
- **CI green.** `build`, `dependencies`, and `static-analysis` must pass on the PR; a check that did not run is not a pass.

## Direct commits to main

Do not commit directly to `main`, administrators included: every change flows through a PR. The protection R0.1 read on 2026-11-23 applied its required checks to administrators as well (`enforce_admins: true`); check the repository settings for the current rules.

## Repository settings

- Default branch: `main`
- Merge methods enabled: squash, rebase, merge (`squashMergeAllowed`, `rebaseMergeAllowed`, `mergeCommitAllowed` are all `true`)
- Auto-delete head branches after merge: enabled (`deleteBranchOnMerge: true`, verified 2026-11-23 with `gh repo view Lord-Lava/hookrelay --json deleteBranchOnMerge`)
- Tag protection (verified 2026-12-05 with `gh api repos/Lord-Lava/hookrelay/rulesets`): ruleset
  `release-tag-creation` (active) restricts creating `refs/tags/v*` to repository administrators,
  and ruleset `release-tag-immutability` (active, no bypass) blocks updating, force-pushing and
  deleting `refs/tags/v*`, so a published release tag can never be moved (docs/release-process.md).

## Operator settings (not enforceable from the repository contents)

These GitHub settings belong to the maintainer; the repository files only prepare them, and the
state was not verified in remediation step R8.7:

- Branch protection on `main`: require pull request reviews with **Require review from Code Owners**
  (uses `.github/CODEOWNERS`), keep the required status checks above, and add the new
  `osv-lockfile` job to them.
- **Private vulnerability reporting** (Settings, Code security), which [SECURITY.md](SECURITY.md) relies on.
- Licence: proprietary, all rights reserved (decided by the maintainer on 2026-12-05; [LICENSE](LICENSE),
  SPDX `LicenseRef-HookRelay-Proprietary`). External contributions are not accepted until a
  contributor agreement exists; there is therefore no DCO.

Dependency updates follow [docs/dependency-update-procedure.md](docs/dependency-update-procedure.md).

## Security

Do not commit secrets, credentials, API keys, or real customer payloads. Use `.env.example` placeholders only. Report security vulnerabilities privately as described in [SECURITY.md](SECURITY.md), not through public issues or PRs.

## Before your first contribution

1. Fork the repository (if you are an external contributor).
2. Clone your fork: `git clone https://github.com/<your-username>/hookrelay.git`
3. Add the upstream remote: `git remote add upstream https://github.com/Lord-Lava/hookrelay.git`
4. Sync with upstream before starting: `git fetch upstream && git checkout main && git merge upstream/main`
