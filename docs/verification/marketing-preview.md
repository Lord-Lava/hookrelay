# Marketing preview acceptance (MW.5)

The acceptance of the marketing site's private preview on 2026-12-27: the preview Worker
`marketing-preview` with its database `waitlist-preview`. The preview accepts `example.com` addresses
only, captures its mail and sends none. **No production Worker, database, domain or mail was involved:**
`production` was off in every run.

The workflow results are public in the linked runs. The results of the round trip, the rollback, the
restore and the dashboard checks are the maintainer's report of 2026-12-27; their raw output is not in
this repository. Never recorded here: keys, tokens, addresses, account or database identifiers, and the
preview's address.

## 1. Deployments

| Run | Commit | Result |
|---|---|---|
| [52088375098](https://github.com/Lord-Lava/hookrelay/actions/runs/52088375098) (first deployment) | `3951e2f2` | Deployed; the check failed 2 of 68: the sign-up form answered 503, because the Workers runtime refuses `redirect: 'error'`. The log scan could not download the logs. Both fixed by #225 |
| [52095062437](https://github.com/Lord-Lava/hookrelay/actions/runs/52095062437) | `8f07aecb` | **PASS**, 68 of 68 |
| [52103073295](https://github.com/Lord-Lava/hookrelay/actions/runs/52103073295) | `5f318401` | Stopped before the deployment: the output scan took the published sample secrets for real ones. Fixed by #228 |
| [52111895796](https://github.com/Lord-Lava/hookrelay/actions/runs/52111895796) | `4ec4602c` | **PASS**, 69 of 69, on the second attempt; the first stopped at a WebKit test's time limit (raised by #229) |
| [52118803375](https://github.com/Lord-Lava/hookrelay/actions/runs/52118803375) | `3df7f66f` | **PASS**, 69 of 69; the return to the newest version after the rollback rehearsal |

## 2. Acceptance criteria

| # | Criterion | Result | Evidence |
|---|---|---|---|
| 1 | The post-deploy check passes, and so does the round trip | **PASS** | Section 1. `waitlist-preview-roundtrip.ts`: all ten steps passed (health, submit, mail captured, headers, links, confirm, follow-up, one-click unsubscribe, erase, nothing but the ledger remains) |
| 2 | A rollback passes the check, done by someone other than the author | **PASS** | The maintainer rolled back from `4ec4602c` to `8f07aecb`. Health answered `{"status":"ok","schemaCurrent":true,"maintenance":false}` and the post-deploy check passed, 69 of 69 |
| 3 | The restore is rehearsed end to end under maintenance mode, and PRIV-9 holds | **PASS** | Section 3 |
| 4 | The isolation test is green on `main` | **PASS** | `scripts/test_deploy_isolation.py`, part of Verify |
| 5 | The deploy token has Workers Scripts Edit only and exists only in `marketing-prod` | **Confirmed by the maintainer, not inspected** | The maintainer confirmed the token on 2026-12-27. Its permissions and expiry were not read during this acceptance, and whether it can be limited to one script was not recorded. The secret exists in the `marketing-prod` environment |
| 6 | SEC-18 and SEC-21 pass on the preview | **PASS** | The checks of section 1: an `example.com` submission answers 202, another domain 400, and health reports the current schema |

Database: `waitlist-d1-verify.ts --remote` passed all four checks before the migrations. The schema is
version 2 with `min_code_level` 1.

Dashboard: the Worker's log lines held no address, token or path with a token. Only the `workers.dev`
route is enabled, and preview URLs are off.

## 3. Restore rehearsal

| Step | Result |
|---|---|
| Test data | two entries seeded (earliest point 14:22:32Z), both withdrawn (latest point 14:24:48Z) |
| Restore point | 2026-12-27T14:24:45Z, with maintenance mode confirmed on before the export |
| After Time Travel | both entries back as `confirmed`: `restored`, PASS |
| After the reconciliation | the unsubscribed entry `unsubscribed`, the erased entry absent: `reconciled`, PASS |
| Re-opened | health OK; the post-deploy check passed, 69 of 69 |

The first attempt restored to a moment before the test data, because `withdraw` ran 2 seconds after
`seed`. It was undone with its bookmark, reconciled, and repeated with more than a minute between the
two. The restore runbook now says so.

## 4. Not covered

- Everything that needs the final domain or real mail (MW.6), and the production Worker.
- The deploy token's exact permissions and expiry (criterion 5).
