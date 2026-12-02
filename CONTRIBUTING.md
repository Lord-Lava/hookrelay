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
7. Maintainer squash-merges or rebase-merges the PR.
8. GitHub deletes the head branch automatically after merge (repository setting `deleteBranchOnMerge=true`).

## Pull request requirements

Branch protection on `main` (verified 2026-11-23 with
`gh api repos/Lord-Lava/hookrelay/branches/main/protection`) enforces:

- **Status checks:** `build`, `dependencies`, and `static-analysis` must all pass, and the branch must be up to date with `main` (`strict: true`).
- **Conversation:** All review conversations must be resolved (`required_conversation_resolution: true`).
- **Administrators included:** the rules apply to administrators (`enforce_admins: true`).
- **No force pushes** or branch deletions on `main` (`allow_force_pushes: false`, `allow_deletions: false`).

GitHub does **not** enforce approving reviews on `main`: the protection has no `required_pull_request_reviews` block. Reviews are a process rule; the remediation programme below defines when an independent review is mandatory.

PRs should:

- Reference the related issue or design decision in the description.
- Include unit, integration, or contract tests for new behavior.
- Update `docs/architecture.md`, `docs/openapi.yaml`, or ADRs when behavior or contracts change.
- Keep changes focused — one logical change per PR.

## Remediation programme (2026-11)

The production-remediation programme fixes the findings of
[`docs/PRODUCTION_READINESS_AUDIT.md`](docs/PRODUCTION_READINESS_AUDIT.md) in the steps defined by
[`docs/PRODUCTION_REMEDIATION_MASTER_PLAN.md`](docs/PRODUCTION_REMEDIATION_MASTER_PLAN.md)
(decision D-15). These rules apply to every remediation change in addition to the rules above:

- **Baseline tag.** The audited commit `6c3108773f030aad746fcda0ea5cb570148a1c7c` carries the annotated tag `remediation-baseline`. Never move or delete it; compare remediation work against it.
- **Branches.** One branch per step, named `remediation/R<p>.<n>-<slug>` (for example `remediation/R0.1-baseline`), created from the current `main`.
- **One PR per step.** Each step lands as exactly one PR targeting `main`; do not combine steps or split one step across PRs unless the master plan records an approved exception.
- **Commits.** Use Conventional Commits: `type(scope): subject`, with a body that says what changed and why. Do not add AI attribution footers (no "Generated with" lines and no `Co-Authored-By` lines naming an AI tool).
- **Merge method.** Squash-merge remediation PRs, so each step is a single commit on `main`.
- **PR description.** The description carries the step's completion report: what changed and why, the commands run with their real outcomes and test counts, the red-to-green evidence for each fixed defect, checks that did not run (worded as described in [`docs/development/local-environment.md`](docs/development/local-environment.md)), and unresolved items.
- **Independent review for HIGH-RISK steps.** Steps the master plan marks HIGH-RISK (R1.2, R2.1, R3.1, R3.2, R3.3, R4.3, R4.4, R5.1) require an independent review by someone who did not author the change, recorded as a GitHub PR review before merge. This is a process rule: GitHub does not enforce reviews on `main` today.
- **No known Critical/High defect.** Never merge a PR while a known Critical or High defect remains open inside that step's own scope.
- **CI green.** `build`, `dependencies`, and `static-analysis` must pass on the PR; a check that did not run is not a pass.

## Direct commits to main

Direct commits to `main` are prohibited for all users, including administrators. Every change must flow through a PR.

## Repository settings

- Default branch: `main`
- Merge methods enabled: squash, rebase, merge (`squashMergeAllowed`, `rebaseMergeAllowed`, `mergeCommitAllowed` are all `true`)
- Auto-delete head branches after merge: enabled (`deleteBranchOnMerge: true`, verified 2026-11-23 with `gh repo view Lord-Lava/hookrelay --json deleteBranchOnMerge`)
- Tag protection: none (`gh api repos/Lord-Lava/hookrelay/rulesets` returned `[]` on 2026-11-23)

## Security

Do not commit secrets, credentials, API keys, or real customer payloads. Use `.env.example` placeholders only. Report security vulnerabilities through the project's security advisory process, not through public issues or PRs.

## Before your first contribution

1. Fork the repository (if you are an external contributor).
2. Clone your fork: `git clone https://github.com/<your-username>/hookrelay.git`
3. Add the upstream remote: `git remote add upstream https://github.com/Lord-Lava/hookrelay.git`
4. Sync with upstream before starting: `git fetch upstream && git checkout main && git merge upstream/main`
