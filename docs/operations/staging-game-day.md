# Staging game day (R9.2): execution procedure

Remediation step R9.2 of
[PRODUCTION_REMEDIATION_MASTER_PLAN.md](../PRODUCTION_REMEDIATION_MASTER_PLAN.md) (section "Step
R9.2", its copy-paste prompt and Gates C and D) runs the hardened Compose stack through real
outages on the staging environment and records what happened as Gate C/D evidence. This document is
the executable form of that step: exercises GD-1 to GD-7, the identity scenarios that Phase A and
R9.1 hand to staging (S-A1 to S-A5 on the Compose stack and G-A1 to G-A4,
[phase-a-identity.md, section 8](../verification/phase-a-identity.md#8-scenarios-for-r91-and-r92-criterion-m6)),
and how the evidence file `docs/verification/GAME_DAY_<date>.md` is written from the
[template](../verification/game-day-template.md).

**Status (2026-12-29): game day 4 has not run. Its candidate is v0.4.4, its N-1 v0.4.3** ("Game day 4" below:
preconditions). The load trial ran on 2026-12-29 with v0.4.4
([LOAD_TRIAL_2026-12-29.md](../verification/LOAD_TRIAL_2026-12-29.md)): 20 events per second passed part 1, and part 2
opened the start gate (PD-7; precondition 10). The first trial, on 2026-12-28 with v0.4.3
([LOAD_TRIAL_2026-12-28.md](../verification/LOAD_TRIAL_2026-12-28.md)), had one retry gap that closed it.
The exercises are named GD-1 to GD-7 in every
run; "GD-4" is always the restore exercise, never the fourth game day. The maintainer accepted eight
decisions for it on 2026-12-28 (PD-1 to PD-8): sections 1 to 13 state them as rules, and
[section 14](#14-decisions-for-game-day-4-accepted) gives the reasons. The load is registered in section 3
(PD-5). Game day 3
ran on 2026-12-26 and 27 with v0.4.1 under P11 and failed: criteria 1 (`R9.2-GD3-GD1-POOL`), 5
(`R9.2-GD3-C5A-GAPS`), 9 (unfixed blocking deviation `R9.2-V12` / `R9.2-GD3-GA2-ADMIN-URL`; log
attested and signed under P4) and 13 (open defects) failed; criteria 2, 3, 4, 6, 7 (Option A,
`RPO=0`), 8, 10, 11 and 12 passed; P11 post-run revocations and rotations are complete
([GAME_DAY_2026-12-26.md](../verification/GAME_DAY_2026-12-26.md)). Game day
2 ran on 2026-12-14 and 15 with v0.3.2 and failed: criteria 1, 3 and 5 failed, criterion 7 was not
measured, and criteria 9 and 13 were not met
([GAME_DAY_2026-12-14.md](../verification/GAME_DAY_2026-12-14.md)). The run was operated by a
delegated assistant, so P4 as it stood then was not met. The first game day ran on 2026-12-13 with
v0.3.0 and did not qualify
([GAME_DAY_2026-12-13.md](../verification/GAME_DAY_2026-12-13.md)). **All three records keep their
verdicts.** The maintainer's amendments of 2026-12-15 (P4, P7 and C3 in section 2, the delegated
operator in section 1 and GD-4's written authorisation in section 7) apply from game day 3 on; they
change nothing in either record, and no criterion of either day is re-judged under them.
**Amended by the maintainer on 2026-12-16 (P11 in section 2, the delegated conductor in section 1):**
from game day 3 on, a delegated agent that the maintainer authorises in writing for the run may be
its conductor as well as its operator. A delegated conductor's decisions are rule-based, its elevated
access is limited to the run's window and revoked or rotated after the run, and the maintainer's
post-run signature of the deviation log stays required, unchanged (P4). The amendment changes no
criterion's bound, C3 or P7, and the earlier records keep their verdicts.
**Amended by the maintainer on 2026-12-16 (C5a in section 2, criterion 5's phase a):** from game
day 3 on, GD-3's phase a sends tenant A 4 events per second instead of 10, so that its failing
endpoint's retries stay within the documented per-project start rate (20 per second on one instance,
unchanged), and every retry gap of the phase is judged against D-04 with the unchanged bound. A gap
that the pre-registered rule attributes to the start limit is excused, up to 1 % of the judged gaps.
Production defaults do not change. Phases b and c keep their injections and tenant A's 10 events per
second, from a second generator; phase c's drain starts smaller. Every other criterion, bound, C3,
P7 and P11 are unchanged, and the earlier records keep their verdicts.

**Game day 4.** The candidate is **v0.4.4** (`3b8dbb86382c324a909077b69c906515773b61af`, the commit its
annotated tag points to). It contains v0.4.3's fixes for most of game day 3's defects
([v0.4.3's notes](../release-notes/v0.4.3.md)) and a change of the retry delays for `R9.2-GD3-C5A-GAPS`
([its own notes](../release-notes/v0.4.4.md)), tried on staging only in the load trial of 2026-12-29. Its N-1,
the rollback release of GD-6, is **v0.4.3** (`65194f8df59c4786439733ace07385b94a91750b`). Staging runs v0.4.4 since 2026-12-29.
The host stays as it is: `Standard_B2s_v2`
(P3) and a Standard SSD data disk of 500 IOPS, without a paid upgrade (maintainer, 2026-12-27). The
preconditions, each recorded in the evidence file before slot 1:

1. **The release table.** The runner's pinned table
   ([staging-deployment.md, The release table](staging-deployment.md#the-release-table)) has v0.4.3 and
   v0.4.4 as its last two entries. The maintainer confirms both against the pushed tags:
   `git rev-parse 'v0.4.3^{commit}'` and `git rev-parse 'v0.4.4^{commit}'` print the two commits above.
2. v0.4.4's GitHub release is published with its digest assets, and the release run of its tag push
   succeeded (staging-deployment.md, section 3).
3. **Staging email (P7 as amended; PD-6).** EMAIL_PLAN.md E7 steps 1 to 10 passed on staging with v0.4.1
   ([email-staging.md](../verification/email-staging.md), 2026-12-14 to 26). Since then the release
   changed and the backend's Resend key was replaced (game day 3's record, section 1). That record counts
   for steps 1, 2, 6, 7, 8 and 10. The others are repeated on the candidate, v0.4.4, before slot 1, and the results are added
   to `email-staging.md` with date and release:
   - step 3: the new key is rendered (`render-secrets: rendered resend-api-key`, a name only);
   - step 4: the egress check and the probe of `api.resend.com:443`, from the output of the upgrade
     (precondition 4);
   - step 5, one invitation, after precondition 8: `gd-owner` invites `gd-member` to `gd-tenant-c`, never to
     S-A4's `gd-tenant-a`. It is delivered; `spf`, `dkim` and `dmarc` pass; the link is not rewritten; it is
     accepted once. Then `gd-owner` removes the member;
   - step 9: the log check, counts only.

   Step 5 sends 4 emails: the invitation, one notice that the member joined and two about the removal. They
   count against staging's 20 per UTC day (section 6, "Emails per UTC day").

   If one of them fails, the game day does not start. The results on v0.4.4 are in
   [email-staging.md, section 6](../verification/email-staging.md#6-re-check-on-v044-for-game-day-4).
4. **The upgrade.** The staging host, deployed with v0.4.3 since the first load trial, is upgraded as
   [From v0.4.3 to v0.4.4](staging-deployment.md#from-v043-to-v044) says, steps 1 to 5. v0.4.4's
   [release notes](../release-notes/v0.4.4.md) have no mandatory step for a host on v0.4.3.
   `scripts/deploy-staging.sh --recheck 13` then prints `SECTION 13: ALL PASS` (20
   checks). The evidence file records each step with its UTC time.

   *State (2026-12-29): done; do not run `--upgrade` again.* The upgrade ended at 09:25:41Z and `--recheck 13` printed
   `SECTION 13: ALL PASS` (20 checks) at 09:26:23Z, before the load trial
   ([record, section 1](../verification/LOAD_TRIAL_2026-12-29.md#1-session)). The evidence file links that record. A game-day
   session starts and unlocks the host on v0.4.4.
5. The offline rehearsal of the stop path (GD-1, before slot 3) passes on the receiver with v0.4.4's
   checkout. It stays required for every run: GD-1 does not start without it.
6. The maintainer's written authorisation of the delegated operator (P4 as amended, section 1),
   and of a delegated conductor (P11; one authorisation may cover both roles), is recorded in the
   evidence file before slot 1, with a delegated conductor's access grant (section 1, Delegated
   conductor, item 3); the maintainer's written authorisation of GD-4 (section 7, GD-4,
   authorisation record) is recorded before GD-4 step 0 (P11 lets it be given in advance, in the
   same message as the run's authorisation). All of it is new for this run: game day 3's authorisation
   covers only v0.4.1, and its run SSH key, Azure credential, mailbox credential, agent environment and
   host identity were revoked, deleted or rotated on 2026-12-27.
7. **Keycloak: realm `master` has its frontend URL.** Without it, G-A2's admin console cannot sign in through the
   SSH tunnel (`R9.2-GD3-GA2-ADMIN-URL`). `configure-realm.sh` sets it, a step by hand that belongs to the
   upgrade to v0.4.3. **The upgrade from v0.4.3 to v0.4.4 does not need it again:** the script and the realm files
   are the same in both releases, the value stays in Keycloak's database, and v0.4.4's notes ask for no step.
   Only the check is repeated, by `--recheck 13` (`keycloak-admin`) and on the host, where this prints
   `http://localhost:8081/realms/master`. If it prints another issuer, do step 5 of
   [the upgrade to v0.4.3](staging-deployment.md#from-v041-to-v043):

   ```bash
   curl -fsS http://172.30.0.30:8080/realms/master/.well-known/openid-configuration | python3 -c 'import json, sys; print(json.load(sys.stdin)["issuer"])'
   ```

8. **Test users and tenants exist; only the keys are new.** Game day 3's cleanup deleted `gd-owner` and
   `gd-member` and deactivated `gd-tenant-a` to `gd-tenant-d`. For the load trial of 2026-12-28 both users and
   four **new** organizations with the same names, their projects, keys and five endpoints were created. This
   run uses those. **Create no third set:** GD-4 step 0 expects each name twice. The session only re-keys
   ([section 20](staging-deployment.md#20-synthetic-tenants-and-end-to-end-delivery-acceptance), "A later session")
   and passes section 20's acceptance check. With a delegated conductor the maintainer first **changes** both
   users' addresses to the synthetic test mailbox and writes their files (section 1, Delegated conductor,
   item 3). They are not deleted and recreated: HookRelay ties a member to the Keycloak user's ID, so a new
   `gd-owner` would not see the four organizations. The deactivated organizations are not reactivated: a
   reactivated one would bring game day 3's endpoints, dead letters and audit entries into this run.
9. **What game day 3 and the load trials left on the host**, known and expected:

   | Left over | Consequence for this run |
   |---|---|
   | the four deactivated organizations with nine endpoints (`c-hold-1` to `c-hold-4` disabled) and no active API key | `organizations` holds each `gd-tenant-*` name twice (GD-4 step 0); GD-6's re-encryption also counts the nine old endpoints; `gd-owner` sees only the new organizations |
   | the four active organizations with five endpoints, created for the first load trial, the events and deliveries of both trials, all in a final state, and their raw files on both hosts | the tenants of this run (precondition 8). Queries over the whole database count their rows too |
   | about 1,200 dead letters in the old organizations, and about 1,200 of game day 2 (the load trial counted 2,419 older than one day) | `HookRelayDeadLetterAge` (`info`, older than one day) is expected to be `firing` from the first session on: section 6 names it as the one exception (PD-8). SQL counts without a start time include them |
   | the restored volume `hookrelay-prod_postgres_data-20261227T090556Z`, which `HOOKRELAY_PG_VOLUME` names | it is GD-4's **starting** volume; the volume `hookrelay-prod_postgres_data` no longer exists |
   | the database cluster on timeline 2, and the used restore point name `gd4-tb` | GD-4 lands on timeline 3 and uses the new name `gd4-tb-r2` |
   | `SIGNING_KEY_VERSION=v3` and an empty decryption key ring (`v1` and `v2` are in escrow) | GD-6 rotates `v3` to `v4` |
   | raw evidence in the dated directories on both hosts | not touched; this run writes to directories of its own dates |

10. **The load trial** ([staging-load-trial.md](staging-load-trial.md)) has run on v0.4.4, and:
    - *the load (PD-5):* the maintainer has registered it in writing, and a reviewed change has put the value
      into section 3 ("Registered load");
    - *the start gate (PD-7):* part 2 of the trial at that load passed the **whole** C5a verdict:
      `counted_outside` `0`, `verdict_from_export` `PASS if V1 and V3 hold`, and V1 and V3 hold. With
      `FAIL`, `NOT MET` or a failed V1 or V3 the game day does not start: `R9.2-GD3-C5A-GAPS` is fixed first,
      in a new release with a new trial.

    The trial's numbers are not evidence for any criterion.

    *State (2026-12-29): met.* The maintainer registered 20 events per second on 2026-12-29
    ([decision](https://github.com/Lord-Lava/hookrelay/issues/251#issuecomment-8184640877); section 3). The trial of 2026-12-29 on v0.4.4
    ([LOAD_TRIAL_2026-12-29.md](../verification/LOAD_TRIAL_2026-12-29.md)) passed part 1 at 20 events per second. Part 2
    at that level had `counted_outside` `0`, `verdict_from_export` `PASS if V1 and V3 hold`, and V1 and V3 hold,
    so the gate is open.
11. **Game day 3's hold level (PD-1): done.** Read on 2026-12-28 at 16:07:36Z: `samples 120`, `S 1.05`, `H 41`.
    `H` is above 20 rows, so the cap would have applied to game day 3 and its level would have been `S`. The
    condition of PD-1 is met ([record](../verification/LOAD_TRIAL_2026-12-28.md); the trial's own steady state
    had `H` 4.0). What was asked for: C1's new hold level `H` (section 2) was accepted on the condition
    that the level game day 3 would have had is computed and recorded first. It changes no verdict of game
    day 3. On the host (root, helpers of staging-deployment.md section 2), read-only, from Prometheus's own
    data; it keeps 15 days, so run this **before 2027-01-10**:

    ```bash
    while read -r name query; do
      prom "/api/v1/query?$(python3 -c 'import sys, urllib.parse; print(urllib.parse.urlencode({"query": sys.argv[1], "time": "2026-12-26T21:50:39Z"}))' "$query")" </dev/null \
        | python3 -c 'import json, sys; r = json.load(sys.stdin)["data"]["result"]; print(sys.argv[1], r[0]["value"][1] if r else "no data")' "$name"
    done <<'EOF'
    samples count_over_time(sum(hookrelay_outbox_backlog)[1801s:15s])
    S quantile_over_time(0.95, sum(hookrelay_outbox_backlog)[1801s:15s])
    H quantile_over_time(0.95, max_over_time(sum(hookrelay_outbox_backlog)[2m:15s])[28m:15s])
    EOF
    ```

    Expected form: three lines, `samples 120` (or `121`), `S 1.05` (game day 3's recorded value, about
    `1.0499...` when unrounded: it proves that the data is the right one) and `H <number>`. Copy the lines
    into the evidence file (template, section 1). An `H` above 20 rows means that the cap would have applied to
    game day 3 and its level would have been `S`: record that too.

    *If the data is missing* (`no data`, fewer samples or another `S`), use the baseline series that game day 3
    saved on the same host. It prints one line per series in the file; the right one has `S 1.05`:

    ```bash
    f=$(find /var/lib/hookrelay/gameday -name preserve-prom-baseline.json); echo "$f"
    python3 - "$f" <<'PY'
    import collections, json, sys
    from datetime import datetime
    start, end = (datetime.fromisoformat(t).timestamp() for t in ('2026-12-26T21:20:38+00:00', '2026-12-26T21:50:39+00:00'))
    def p95(values):  # as PromQL's quantile_over_time: linear between the neighbouring ranks
        v = sorted(values); rank = 0.95 * (len(v) - 1); low = int(rank)
        return v[low] + (v[min(low + 1, len(v) - 1)] - v[low]) * (rank - low)
    def walk(node, path):
        if isinstance(node, dict) and isinstance(node.get('result'), list):
            sums = collections.defaultdict(lambda: collections.defaultdict(float))
            for series in node['result']:
                for t, value in series.get('values', []):
                    if start <= float(t) <= end: sums[series.get('metric', {}).get('__name__', '-')][float(t)] += float(value)
            for name, points in sums.items():
                times = sorted(points)
                peaks = [max(points[u] for u in times if t - 120 < u <= t) for t in times if t > end - 1680]
                if peaks: print(path, name, 'samples', len(times), 'S', round(p95(points.values()), 2), 'H', round(p95(peaks), 2))
        elif isinstance(node, dict):
            for key, child in node.items(): walk(child, f'{path}/{key}')
        elif isinstance(node, list):
            for index, child in enumerate(node): walk(child, f'{path}/{index}')
    walk(json.load(open(sys.argv[1])), '')
    PY
    ```

    If neither source gives `S 1.05` with 120 or 121 samples, record "not computable" with both outputs. The
    condition of PD-1 is then not met: in this run C1's hold level is `S`, the stricter one, and the
    `hold_level` that `gd-prom.py steady` prints is not used.

**Game day 3 (2026-12-26 and 27)** had the candidate **v0.4.1** (`3a9a89e4cfa2caef36c472343b0e2232d67812ef`) and N-1
**v0.4.0** (`f890e6faef2fa1ca288ef735437facb7d923c0c1`). Its preconditions had the numbers used above, 1 to 6; its record
shows how each was met.

Game day 2's candidate was **v0.3.2** (`071beb8c`, the merge of pull request #120, with the fixes of
R9.2-D5, D7, D8 and D9), and its N-1 was **v0.3.1** (`63afdb1b`). Its record shows the release
published (17:53 UTC), section 13 ALL PASS (21:28:34 UTC, recheck 21:29:23 UTC) and the stop-path
rehearsal (21:30:53 to 21:31:05 UTC); it does not show the maintainer's confirmation of the release
table's v0.3.2 entry against the pushed tag, and the maintainer did not operate the run.

The environment was provisioned and verified on 2026-12-11
([staging-deployment.md, section 1](staging-deployment.md#1-readiness-record)). The maintainer's
decisions of 2026-12-12 are pre-registered in section 2. The two implementation changes they rely
on are merged and in every candidate since **v0.3.0, tagged on `262fa2f6` and released on 2026-12-12 (UTC)**: the monitoring stack (P1, pull request #95, ADR-040) and the scripted real restore
(P9, pull request #97: `scripts/backup/restore-host.sh` and `restore-point.sh`, called by
restore-from-backup.md). Metric and alert names were checked against
[`deploy/alerts/hookrelay.rules.yml`](../../deploy/alerts/hookrelay.rules.yml) and the catalogue of
[observability.md](../observability.md) on `main` @ `262fa2f6` (35 rules, with
`HookRelayAlertingHeartbeat`; v0.4.3 and v0.4.4 have 43, section 9); log patterns against the code and Boot's ECS
format (section 3).

## Contents

1. [Roles, rules and authority](#1-roles-rules-and-authority)
2. [Pre-registered decisions](#2-pre-registered-decisions)
3. [Session setup](#3-session-setup)
4. [Measurements](#4-measurements)
5. [Global stop conditions](#5-global-stop-conditions)
6. [Order of the day and baseline](#6-order-of-the-day-and-baseline)
7. [Exercises GD-1 to GD-7](#7-exercises-gd-1-to-gd-7)
8. [Identity scenarios on staging](#8-identity-scenarios-on-staging)
9. [Alert inventory (GD-5)](#9-alert-inventory-gd-5)
10. [Evidence, deviation log and defects](#10-evidence-deviation-log-and-defects)
11. [Cleanup](#11-cleanup)
12. [Measurement-window review: Standard_B4s_v2](#12-measurement-window-review-standard_b4s_v2)
13. [Capacity follow-up: the 3-hour broker drill](#13-capacity-follow-up-the-3-hour-broker-drill)
14. [Decisions for game day 4 (accepted)](#14-decisions-for-game-day-4-accepted)

## 1. Roles, rules and authority

| Role | Who | Does |
|---|---|---|
| Conductor | the maintainer, or the delegated agent that the maintainer authorises in writing for the run (decision P11, amended 2026-12-16) | holds the staging identities and the Azure access (a delegated conductor: only the access of [Delegated conductor](#delegated-conductor-p11), item 3), starts and stops VMs, unlocks, edits the staging SOPS store (GD-6 master-key rotation, G-A3), announces every injection with its UTC time, decides stop and continue (a delegated conductor: by the rules of item 2 only) |
| Operator (criterion 9) | the delegated assistant that the maintainer authorises in writing for the run, or the maintainer (decision P4, amended 2026-12-15) | executes the runbooks of GD-1, GD-2, GD-4 and GD-6 and G-A2 **verbatim** from `docs/runbooks/` at the release commit, and logs every ambiguity, missing step or step that had to be changed as a deviation; attests the deviation log (operator attestation), which R9.3 checks blind |
| Deviation-log signatory | the maintainer (P4, amended 2026-12-15) | signs the deviation log after the run, as P4 states |
| Scribe | the maintainer, a second person or the delegated operator | keeps the UTC timeline, copies outputs into the evidence file, runs the hygiene grep |

The runbooks were written by the remediation agents, not by the maintainer. Up to game day 2 the
maintainer was to be the non-author operator and the conductor in one person. **Amended by the
maintainer on 2026-12-15 (P4):** from game day 3 on, a delegated assistant that the maintainer
authorises in writing for the run counts as the non-author operator of criterion 9, and the
maintainer signs the deviation log; the maintainer stayed the conductor (until P11 of 2026-12-16,
below). The written authorisation
names the run (game day number and dates), the operator, the candidate and N-1, and the date; the
scribe records it in the evidence file before slot 1 (template, section 1). A run whose evidence file
does not record it before slot 1 has no non-author operator under P4. The operator uses only the
access the procedure needs: SSH to both hosts from the allowlisted address and the Azure CLI for VM
power and metrics; no extra storage-firewall or Azure role is granted for the game day (a
delegated conductor's run credential, limited to `hookrelay-staging`, is the one exception: P11). The amended
P4 changes who operates and who signs; it left the conductor's row of the table unchanged. **Amended
by the maintainer on 2026-12-16 (P11):** from game day 3 on, the conductor may also be a delegated
agent that the maintainer authorises in writing for the run; [Delegated conductor](#delegated-conductor-p11),
at the end of this section, states the authorisation, the rules that replace the conductor's
discretion, the elevated access and its revocation, and what criterion 9 then rests on.

Rules:

- **Staging only.** `hookrelay-staging` and its two VMs. Nothing here names `hookrelay-beta` or
  `hr-beta`; a command that would is a stop. GD-4 replaces the staging database with a restore and,
  once the restore has passed its checks, removes the pre-restore volume (GD-4 step 10).
- **Synthetic data only.** The tenants, keys, endpoints and accounts of
  [staging-deployment.md, sections 15 and 20](staging-deployment.md#20-synthetic-tenants-and-end-to-end-delivery-acceptance).
- **No fixes during the day.** A defect is logged with its owning step (section 10); a blocking one
  stops the exercise, is fixed through a reviewed pull request and a new release candidate, and the
  exercise is repeated as a new timeline entry (never overwritten).
- **No weakening.** Never publish 9090 or a monitoring port, never add a trust store or private CA,
  never relax the host policy or the SSRF rules to make a step pass.
- **Criteria as the plan states them.** The decisions of section 2 fix how criteria 1, 2, 3 and 7
  are measured, and P4 who counts as criterion 9's non-author; they change no bound except the
  maintainer's amendments of criteria 3 and 9 of 2026-12-15 (the plan's Step R9.2, section O); the
  amendment of 2026-12-28 changes C1's hold level, not criterion 1's time bound; P11
  (2026-12-16) settles who may conduct and how, and changes no bound. C3
  names the one 500 that the API's contract itself prescribes, a `COMMIT` whose outcome is unknown,
  and how the logs prove it; every other 500 still fails criterion 3. Every other criterion is
  judged as written in the plan's section H, with the plan's dated amendments of 2026-12-15,
  2026-12-16 and 2026-12-28 (Step R9.2, section O).
- **Every number has its command.** Where a value cannot be measured, write "not measured" and say
  why.

### Delegated conductor (P11)

**Amended by the maintainer on 2026-12-16, from game day 3 on** (decision P11 of section 2; the
plan's Step R9.2, section O). The conductor may be the maintainer, or a delegated agent (the
"delegated assistant" of P4) that the maintainer authorises in writing for the named run. A
delegated agent may then be the run's conductor, operator and scribe. Everything in this subsection
applies only when the conductor is a delegated agent; with the maintainer as conductor, the rest of
this procedure applies as before.

**1. Authorisation.** The maintainer's written authorisation names:

- the run (the game day number and its dates);
- the agent: the session started for this run, with no task of writing or editing runbooks;
- the candidate and N-1;
- the roles it covers (conductor, operator, or both);
- its date.

One authorisation may cover both roles. It may also give GD-4's authorisation (G4-5) in the same
message, in advance, if it says what G4-5's record requires (section 7, GD-4, authorisation record).
Any repeat of GD-4 still needs its own record.

The authorisation, and every written instruction of the maintainer that item 2 relies on, is made in
an artefact that a server timestamps and that only the maintainer's account can write: for example
a comment of that account on the game day's issue or pull request in this repository, or a commit
signed by the maintainer. A comment counts only unedited, or with its edit history recorded. This
repository is public, so the artefact holds no identifier, address or secret value. The evidence
file quotes it with its author, its UTC time and its link.
The authorisation is quoted before slot 1 (template, section 1; the G4-5 part also in template
section 4). A quotation without its artefact is no authorisation and no instruction. Without the
record before slot 1 the agent is not the conductor, and the run does not start.

The authorisation covers only the named candidate. A new release candidate (after a blocking
defect, section 1 rules) is a new run, which needs a new authorisation. The agent never authorises
itself, never widens an authorisation and never gives G4-5.

**2. Rule-based decisions.** A delegated conductor decides nothing at its own discretion: it makes
no "continue", no "skip", no changed step, and it gives no answer that fills a gap in a runbook.

- **Stop.** These stop the running exercise and are recorded in the stop log (template, section 3):
  - any global stop condition (section 5);
  - any stop condition of the exercise itself (section 7);
  - any blocking deviation;
  - any ambiguity about a destructive step.

  A *destructive step* deletes, replaces or mutates data, a volume, a store entry or a credential,
  or changes delivery state by SQL. These are:
  - GD-4 steps 4 to 10;
  - GD-6's lease `UPDATE`;
  - the master-key rotation and G-A3 (store edits, renders and recreations);
  - GD-6's N-1 deployment and roll-forward;
  - the account deletion of section 11.

  An *ambiguity* is any of:
  - an output that differs from the step's "Expected";
  - a step whose text allows more than one action;
  - a precondition that no output of the step confirms.

  After the stop, the conductor runs only:
  - the recovery command that this procedure gives for the injection that is running (start the
    broker, the database or Keycloak; reconnect Keycloak; remove the netem delay; receiver mode
    `ok`);
  - the actions of section 5 (receiver `ok`, backlog drained).

  In the stop log it records the UTC time, the exercise and step, the condition with the output
  that showed it, the actions taken and the basis for any resumption. In a destructive step it runs
  nothing further, except what RS-9 to RS-12 and RS-14 prescribe there, exactly as written; GD-4
  keeps every volume and log, as its stop conditions say.
- **Resume.** After a stop, neither the stopped exercise nor a later one starts unless:
  - (a) a rule of the table below allows it; or
  - (b) the maintainer instructs it in writing, in an artefact as item 1 describes.

  RS-1 and RS-2 do not apply while a destructive step is in progress: such a stop holds until the
  maintainer instructs. A written instruction resumes within this procedure only. It changes no
  step, guard, bound or criterion, as G4-5 changes none. Without (a) or (b), the session ends with
  section 11's session cleanup and [staging-deployment.md, section 22](staging-deployment.md#22-lock-and-deallocate).
  The cleanup after the whole game day (section 11) is then the maintainer's.
- **Questions.** In GD-6 the conductor answers "questions that the runbook should have answered",
  and each such question is a deviation. With one agent in both roles, nobody answers them. Every
  question that the procedure's own text does not answer is a **blocking** deviation and a stop.
  The log records the question only, never an answer the agent gave itself. The maintainer's
  signature (P4) reviews every row's classification.
- **The incident of GD-1 and GD-2** ([incident-response.md](../runbooks/incident-response.md)). The
  delegated conductor is the incident commander, with that runbook's roles. Its decisions are fixed
  here:
  - the severity is SEV1, as the runbook's table gives for the injected fault (GD-1: no delivery
    leaves the platform; GD-2: no event is accepted);
  - "what is done" is the Actions of the runbooks that the exercise names, and nothing else;
  - "when to stop" is the exercise's own schedule (T1), item 2 and the table below;
  - the escalation to the maintainer that the runbook requires for a critical incident is a
    timeline entry. It is not a question, and the run does not wait for an answer.
- **Scripted conductor actions stay as written.**
  - T0 is the `date -u` line right before the injection command (section 4).
  - The GD-1 statement "the broker is stopped deliberately; do not restart it before T1" stands.
  - GD-4 step 0's confirmation that the host holds synthetic data only is a read-only query that
    prints organization names and counts only,
    `psql_app -c "SELECT name, count(*) FROM organizations GROUP BY name ORDER BY name"`. Its
    names must be exactly those of staging-deployment.md section 20, `gd-tenant-a` to
    `gd-tenant-d` (each with the count 2: the active organization, created for the load trial, and game day 3's deactivated one).
    Any other name is an ambiguity and a stop.
  - GD-4 step 6's target is `$RP` of step 4.

Situations in which this procedure already says how to go on. A delegated conductor applies them
exactly as written, and nothing else resumes without the maintainer's written instruction. Where
the procedure's text leaves room, the narrower reading that P11 adds is marked "P11":

| ID | Situation | What the procedure prescribes | Where |
|---|---|---|---|
| RS-1 | CPU credits below 30 | pause with the receiver `ok` and no load until they are above 90. P11: the exercise that was running is then repeated as a new block from section 6's preconditions, never continued mid-injection | section 5, P3 |
| RS-2 | a generator killed by the slice's cap | the run is void and is repeated under a new label (a new block) after the stop's actions | sections 3 and 5 |
| RS-3 | GD-2: a `500` at the backend listener | not a stop; C3 classifies it after T1 | GD-2, stop conditions |
| RS-4 | GD-3: B's p99 above twice the baseline for more than two minutes | not a safety stop: keep collecting; it is criterion 5's FAIL evidence | GD-3, stop conditions |
| RS-5 | session start: the sampler's codes differ from `mgmt`'s | record a deviation and sample with `mgmt` | section 3 |
| RS-6 | the monitoring tunnel does not work | record a deviation and use `prom`, `am` and `GD_PROM_VIA_COMPOSE=1` | section 3 |
| RS-7 | GD-4 step 0: the loaded firewall is not the checkout's | `systemctl reload hookrelay-egress`, then the guard again | GD-4 step 0 |
| RS-8 | GD-4 step 0: the G4-1 comparison shows another service, a `DIFFERENT` or its `STOP` line | record a deviation and run both scripts with `HOOKRELAY_COMPOSE` as written there | GD-4 step 0 |
| RS-9 | GD-4 step 4: `exit=1` with "no restore point was created" | the command again a few seconds later with `--lock-wait 900`, at most twice, so three commands in all; each recorded. After the third failure GD-4 stops before step 5, and only a written instruction resumes it (PD-3, 2026-12-28) | GD-4 step 4 |
| RS-10 | GD-4 step 6: exit `3` that names the firewall, or exit `2` | reload the policy as in RS-7, or correct the command to exactly step 6's text, then step 6 again; logged as a deviation when the runbook did not say it. P11: an exit `3` that names any other precondition is an ambiguity and a stop | GD-4 step 6, exit status |
| RS-11 | GD-4 failed and the script's last line says `HOOKRELAY_PG_VOLUME still names ..., which is UNTOUCHED` | `deploy/bin/deploy.sh` brings the stack back; the day continues with GD-4 recorded as FAIL | GD-4, end |
| RS-12 | GD-4 failed after the switch (`HOOKRELAY_PG_VOLUME names the RESTORED volume`) | the runbook's step 3, "Finishing a run that failed after the switch", then GD-4 steps 7 and 8. P11: the day goes on only on the maintainer's written instruction | GD-4, end |
| RS-13 | GD-6 stuck leases: fewer than 11 in three rounds | another round, all within 15 minutes of the first | GD-6 |
| RS-14 | GD-6 rollback: N-1's `deploy.sh` failed | the plain `deploy.sh` redeploys the candidate as written; the `MISMATCH` line is a stop | GD-6 |
| RS-15 | a skip that the procedure itself prescribes: S-A3 without `sch_netem` (the block prints its `not executed` line); `HookRelayDeadLetterRatio` without its quiet period; G-A2 already done at provisioning (the provisioning record shows it) | record it as the procedure says. P11: the quiet period is objective. The dead-letter generator starts once no generator has run for 30 minutes (the generators' records) and no delivery attempt other than the rotation's canary deliveries to `b1` started in those 30 minutes (`psql_app -c "SELECT count(*) FROM delivery_attempts a JOIN deliveries d ON d.project_id = a.project_id AND d.id = a.delivery_id WHERE a.started_at >= now() - interval '30 minutes' AND d.endpoint_id <> '<endpoint id of b1>'"` prints `0`); the conductor waits for that and records "promtool only" only when the session reaches its end (section 4's 19:00 UTC schedule or a credit pause) first | sections 7 and 8 |
| RS-16 | GD-1 stopped by a `STOP` line of `gd_pair` (PD-2, 2026-12-28) | GD-1 is recorded as FAIL of criterion 1 and is not repeated in this run. GD-2 starts without a written instruction only when all of these hold: the broker runs; `wait_terminal` returned with `0`; the `dispositions` of both generators are recorded; the ledger check shows no missing event; section 6's preconditions hold; no global stop condition is open. If one does not hold, the stop holds until the maintainer instructs. An authorisation that says the run ends after such a stop goes first | GD-1, stop conditions |

Without such a rule, every other stop holds until the maintainer instructs in writing. That covers:

- every other condition of section 5;
- GD-1's `STOP` line when a condition of RS-16 does not hold, and GD-1 with readiness not `200`;
- a failed stop-path rehearsal (GD-1 does not start);
- a backend restart in GD-2;
- GD-4 step 4 without a restore point after the third command (RS-9);
- every other GD-4 stop condition (a secret value or a leftover `.restore.*` directory, counts that
  differ, step 10's `NOT removed`, which keeps the volume);
- an unexpected GD-6 dead-letter probe ("stop and fix the endpoint": the fix is the maintainer's
  instruction);
- a `CONNECTED` or `OPEN` in GD-7 ("stop the day");
- a blocking deviation (a new candidate and a new authorisation);
- a missing authorisation.

After a GD-4 leak, the conductor does the containment that GD-4's stop conditions list. The rotation
of the backup token or cipher passphrase is the maintainer's: it needs storage-account access that
item 3 does not grant.

**3. Elevated access.** A delegated conductor holds this access, which includes the operator's
(above):

- SSH as `deploy` with `sudo` to `hr-staging` and `hr-staging-receiver`, from the allowlisted
  address, with a key issued for the run;
- the Azure CLI, with a credential issued for the run and limited to the resource group
  `hookrelay-staging`:
  - it covers VM read, instance view, start and deallocate, the auto-shutdown schedule, and reading
    the CPU-credit metric;
  - it excludes `run-command`, VM extensions and VM access, network, storage and role assignments;
  - the maintainer's own sign-in is never used. If no such credential can be issued, it is a
    missing set-up item and the run does not start (the maintainer's in-run list stays empty);
- the staging host age identity, for the unlocks and renders and for the store edits of GD-6's
  master-key rotation and G-A3. It is a recipient of the staging store. With the store it decrypts
  every value of the store, including the history of the store's revisions
  ([secret-compromise.md](../runbooks/secret-compromise.md), case 5). That includes the backup
  repository's `rwdl` token and cipher passphrase, so during the window the agent can read the
  staging database and its backups;
- read-only access to the synthetic test mailbox (below), and to no other mailbox.

**Not granted:**

- the maintainer identity, the escrow store and the staging logical-dump identity;
- the beta host, its store and its identities;
- any write credential for a repository: the agent commits the store edits and the evidence
  locally, and the maintainer reviews and pushes them after the run;
- any change to the storage account, the NSGs or the storage firewall, role assignments, and any
  other resource group.

So the escrow step of signing-master-key-rotation.md (its step 5) is the maintainer's, done after the
run (item 3, post-run item 9). Deferring it loses nothing: during the run `v3` stays among the
staging store's decryption keys, and GD-6 does not reach the runbook's step 6.

- **Environment.** The agent runs in an environment that holds only the granted credentials: a
  separate operating-system account, container or VM, not the maintainer's own account. Because
  the browser steps run in Docker, and membership of a shared daemon's group is root on that
  machine, the environment is a container or VM with its own daemon, or uses rootless Docker. The
  evidence file records which. Any other credential readable there is in scope for item 3's
  rotation.
- **Window.** The grant precedes any use by the agent, including the upgrade and unlock of
  preconditions 3 and 4. The window ends at the earlier of two moments: section 22 of the run's last
  session, or 23:59 UTC on the authorisation's last date. When the window ends during a session, the
  agent may still run the closing steps, and nothing else: staging-deployment.md section 22 (lock
  and deallocate) and the removal of its run key, each recorded with its UTC time. Any other use
  after the window is a finding, recorded in the evidence file. A later run needs a new grant.
- **Log, without values.** The access record (template, section 1) holds one row per credential:
  its kind and scope, who granted it and when (UTC), when the window ended, and when it was revoked
  or rotated, by whom and how that was verified. It never holds a key, fingerprint, token, account
  or subscription identifier, address or file path.
- **Secret values: file-captured or no-view** (amended by the maintainer on 2026-12-16, the same
  day, twice). No secret value may ever appear in the agent's terminal, output or transcript.
  Values fall into two classes.

  *File-captured.* The agent does these steps itself, with these values:
  - each session's re-keying of the synthetic tenants: the new API keys shown once in the
    dashboard, and the endpoint secrets that `POST /v1/endpoints/{id}/rotate-secret` returns once
    (staging-deployment.md section 20);
  - the browser steps of `gd-owner` and `gd-member`: the sign-ins, the console loop's session
    cookie, and the dashboard steps of S-A1, S-A4, S-A5 and G-A3;
  - the mail of the synthetic test users: S-A4's invitation link, and any other mail that a step
    needs;
  - the temporary Keycloak administrator's password: creating the administrator, G-A1's realm
    check in GD-4 step 9, G-A2 (the agent is its operator, still a non-author; its admin-console
    sign-in through the SSH tunnel runs headlessly, as below), G-A3's
    `configure-realm.sh`, and the cleanup's deletion of the administrator and its checks.

  How these values are handled:
  - **Capture.** The agent captures or generates each value straight into a file that only its own
    user can read (mode 0600, in a 0700 directory), outside any repository and inside the isolated
    run environment, and never prints it.
    - That file is the one copy permitted besides the receiver's tmpfs files of section 20 (which
      says "nowhere else").
    - Each re-keying deletes the superseded values' files at once.
    - The temporary administrator's password is generated into its file (for example
      `(umask 077; openssl rand -base64 32 > <file>)`, which prints nothing) for each
      administrator, and deleted with the administrator.
  - **Set up by the maintainer before slot 1, with the grant.** These are set up before the run,
    and the access record lists them by kind:
    - one dedicated mailbox, *the synthetic test mailbox*, which receives only the synthetic test
      users' mail, with a read-only credential written as such a file. It is not an alias of a
      personal or operator mailbox: the test users of staging-deployment.md section 15 were created
      as aliases of the operator mailbox, which also receives ACME and auto-shutdown mail. So before
      slot 1 the maintainer changes `gd-owner`'s and `gd-member`'s email to addresses of the
      synthetic test mailbox (for game day 4 a change, not a recreation: precondition 8), with
      `emailVerified=true` and P7's evidence. For
      P7 it is then the operator's own mailbox. The agent accesses no other mailbox;
    - the test users' passwords, set by the maintainer at that change (the agent never sets one:
      `kcadm.sh set-password`'s non-interactive form takes the password as an argument), and their
      sign-in addresses, written as such files without echo.

    The mailbox's address is never written into this repository or the evidence file: both say
    "the synthetic test mailbox". Its credential is read-only where the provider offers that;
    otherwise the reviewed script opens the mailbox read-only (for example IMAP `EXAMINE`), and the
    access record says that the credential can do more.
  - **Mail.** A reviewed script reads the mailbox and writes each link or token straight into a
    0600 file. It prints only counts and receive times: never a link, a token, an address or a
    message body.
  - **No value in arguments or the environment.** No value appears on a command line. No value is
    put in an environment variable, with two exceptions:
    - the variables this procedure itself sets from a file on the host or the receiver (the
      generator's `HR_GD_KEY`, GD-2's probe);
    - Keycloak's own non-interactive interfaces, which the repository's scripts already use and
      test, and which take the value only by variable name. **This exception holds only with the
      maintainer's written acceptance**, made like the authorisation (item 1, a server-timestamped
      artefact) and quoted in the evidence file before slot 1. The maintainer's decision says the
      password is never "in an environment variable". Keycloak has no non-interactive interface
      without one. The only other route, a password fed through a terminal, echoes it before the
      prompt hides it. Without the acceptance, the temporary administrator's password stays
      no-view, and the steps that need it are pre-registered as the maintainer's: creating the
      administrator, G-A1's realm check in GD-4 step 9, G-A2, G-A3's `configure-realm.sh` and the
      cleanup's administrator checks. The interfaces are:
      - `bootstrap-admin user --password:env <NAME>` (as `scripts/verify-dashboard-e2e.py` runs it,
        `docker compose run --rm -e <NAME> ...`);
      - `kcadm.sh config credentials` with `KC_CLI_PASSWORD` passed as `exec -T -e KC_CLI_PASSWORD`
        (as `deploy/keycloak/bin/configure-realm.sh` does; kcadm.sh 26.8.2 refuses a password on
        standard input without a console, the script's header says).

        `configure-realm.sh` itself takes the password on standard input when it has no terminal.
        On the host the variable is read from standard input inside the root shell
        (`IFS= read -r NAME`, the file arriving through the SSH pipe), exported only for that one
        command and unset right after. While a value is in an environment, no `docker inspect`,
        `docker compose config` or `ps e` runs. Every Keycloak call of the runbooks, the realm
        check, the user listing and the deletion, has such a non-interactive form. The departure
        from the runbook's "Keycloak prompts for the password" is a deviation of that step.

    Commands run in a non-interactive shell without a history file. A value goes to the
    receiver's tmpfs (`/run/hr-gameday`: section 20's files and the console loop's curl
    configuration) or to the host only through an SSH pipe's standard input.
  - **Headless browser.** The agent drives the browser steps headlessly in the repository's pinned
    Playwright image (`PLAYWRIGHT_IMAGE` of `scripts/verify-dashboard-e2e.py`, by digest):
    - it runs with the agent's own user ID;
    - only the directory of input values is mounted, read-only, plus one 0700 output directory
      outside any repository;
    - the run uses its own configuration, with trace, video, screenshot and HAR off, and no logging
      of values. Its reporter prints only test titles and pass or fail, never an error message:
      a failed navigation prints its URL, and the invitation link carries its token in the URL's
      fragment. The scripts catch navigation errors and report a fixed code;
    - the docs-site wrapper `docs-site/scripts/e2e-in-container.sh` is not used: it has no network,
      writes inside the repository and keeps screenshots on failure.
  - **Reviewed before the run.** The scripts and the configuration that do these steps (the
    browser, the mail and the Keycloak calls) replace the manual wording of sections 8 and 20 and
    of keycloak-operations.md ("paste", "in a browser", "with an editor", "prompts"). They exist
    before slot 1 and pass the independent review that every change gets. The evidence file records
    their SHA-256 and records each replaced step as a deviation, marked "plan" for this procedure's
    own steps. A script changed during the run is a changed step, and so a stop. The scripts hold
    no value. They are those of [The delegated conductor's scripts](#the-delegated-conductors-scripts-p11),
    below.

  *No-view, unchanged.* The agent never reads these values into any output, and holds no copy of
  them beyond what the procedure already places:
  - the staging host age identity. It is held, and goes from its file to `unlock.sh` on standard
    input. The store's contents and the files that `unlock.sh` renders on the host are never read
    into an output. The store edits of GD-6 and G-A3 decrypt the store only inside the edit method;
  - the run SSH private key and the Azure run credential;
  - the Grafana password (no step of this procedure signs in to Grafana);
  - the Resend keys.

  The store edits use a method that writes no value to any output (for example, an editor command
  that changes the file in place and prints nothing). `sops edit` writes a plaintext temporary file,
  so `TMPDIR` is a tmpfs inside the agent's 0700 directory. The evidence file records the method, and a
  difference from the runbook's words ("generated inside the editor") is a deviation of that step.

  **The maintainer's in-run list is empty**, given the acceptance of the Keycloak exception above
  (without it, only the temporary-administrator steps named there are the maintainer's). No other
  step during the run is the maintainer's. The maintainer's part is:
  - the set-up before slot 1: the authorisation and that acceptance, the run SSH key and Azure
    credential, the synthetic test mailbox with its credential, and the test users' changed
    addresses, passwords and their files;
  - the post-run signature (P4);
  - the revocations, rotations and checks below, the escrow of GD-6's retired key included. A step that
  the agent cannot do without seeing a no-view value is a stop, and the maintainer does it on
  written instruction.

  A value of either class that reaches an output or the transcript is section 5's stop "a secret
  value appears in an output". The maintainer then rotates that value under secret-compromise.md
  (or deletes its account at cleanup), and the record names the secret, never the value.
- **After the run: revoke, rotate and verify.**
  - The agent's last host step, before section 22 deallocates the last session, removes its run key
    from `deploy`'s authorised keys on both hosts.
  - Everything else is done, or verified, by the maintainer. A *rotation* replaces a credential, and
    it counts only when someone other than the agent does it, so that the agent never holds the new
    credential.

  Each item goes into the access record with its UTC time and who did it:
  1. the SSH key: the maintainer removes the run key if it is still present (a run that halted
     without an instruction), and verifies at the next start that every account's authorised keys on
     both hosts match the expected set (the record gives counts and key comments only), that there
     is no new user, no new `sudoers.d` entry and no systemd unit or timer that this procedure did
     not install, and that the run key is refused; the key is deleted from the agent's environment;
  2. the Azure credential: deleted with its role assignment by the maintainer, who reviews the
     Activity Log of `hookrelay-staging` for the window and records that every operation stayed
     within the grant;
  3. the staging host age identity and the store's recipients: secret-compromise.md case 5, steps
     2, 3 and 5, by the maintainer. That is a new identity generated off the host, the old recipient
     replaced, `sops updatekeys` and `sops rotate` (a new data key), and the old identity removed
     wherever it was kept, the protected laptop backup of the staging identities included
     (staging-deployment.md, section 1.2). `sops decrypt` with the old identity then fails on the
     current store;
  4. the store values that reach beyond the staging hosts, rotated by the maintainer:
     `resend-api-key` and `keycloak-smtp-password` (Resend keys for `notify.staging.hook-relay.dev`)
     and `pgbackrest-repo1-azure-key` (a new stored access policy revokes the old token);
  5. the signing master keys: the agent could read `v3` and wrote `v4` in GD-6. GD-6's rotation
     therefore does not rotate away from a key the agent held, and it does not count. They are part
     of item 10's residual, unless the maintainer rotates the master key after the run under
     signing-master-key-rotation.md, which counts;
  6. the synthetic tenants' API keys of the last session work from the internet against
     `api.staging.hook-relay.dev`. Cleanup deactivates the four organizations before `gd-owner` is
     deleted (section 11), and a deactivation revokes every API key of the organization's projects
     ([AUTH_PLAN.md](../AUTH_PLAN.md), D-A12). That is a revocation with no new credential, so the
     agent may do it. The maintainer verifies it at the next start:
     `psql_app -c "SELECT count(*) FROM api_keys WHERE revoked_at IS NULL AND project_id IN (SELECT p.id FROM projects p JOIN organizations o ON o.id = p.organization_id WHERE o.name LIKE 'gd-tenant-%')"`
     prints `0`. The endpoint signing secrets sign only deliveries of these deactivated
     organizations, and are listed under item 10. The agent's own files of file-captured values are
     deleted at cleanup (section 11), and the access record gives the UTC time;
  7. the synthetic test mailbox: the maintainer changes its password or deletes it, which also ends
     the agent's credential, and the agent's credential file is deleted at cleanup;
  8. the temporary Keycloak administrator: each one is deleted at the end of its procedure (G-A1,
     G-A2, G-A3, cleanup), as keycloak-operations.md says, with its `kcadm.config` and its password
     file. Right after each deletion the agent runs the database count below; it replaces G-A2's
     closing `kcadm.sh get users -r master -q username=tmp-admin`, which cannot sign in once the
     administrator is gone (a deviation). Every procedure uses the name `tmp-admin`. The maintainer
     verifies again at the next start, without signing in, that none remains:
     `compose exec -T postgres psql -U postgres -d keycloak -At -c "SELECT count(*) FROM user_entity u JOIN realm r ON r.id = u.realm_id WHERE r.name = 'master' AND u.username = 'tmp-admin'"`
     prints `0`;
  9. the escrow of GD-6's retired key (signing-master-key-rotation.md step 5), by the maintainer
     after the run;
  10. **residual, accepted with this decision:** case 5 step 4 ("rotate every value in the store")
      is deliberately not run beyond item 4. During the window the agent could read every store
      value, the staging database and its backups, and it could have copied them. Rotating a value
      later does not undo a copy. What it could read is staging's and synthetic only. The record
      lists every store value that was not rotated.

  Until every item is recorded, the access record is open, and the evidence file lists the open
  items under "Not executed or not measured" (template, section 9). That changes no criterion.

**4. Separation of duties and criterion 9.** With one agent as conductor, operator and scribe, no
second person watches the run. Criterion 9's non-author property then rests on two things only:

1. the agent wrote and edited none of the runbooks it executes, before or during the run (P4). The
   agent can attest this only for its own session; the authorisation states that the session was
   started for the run with no task of writing or editing runbooks. The repository's history cannot
   show non-authorship: commits carry the maintainer's identity (or a review bot's) whichever agent
   drafted them. So R9.3 reads this as an attestation;
2. **the maintainer's post-run signature of the deviation log**, which stays required, unchanged
   (P4).

**Without the signature, criterion 9 is not met.** Two things make the conductor's decisions
checkable after the run: the rule-based decisions of item 2, and the stop log with its linked,
server-timestamped instructions. They do not replace the signature.

**5. Scope.** P11 changes who may conduct and how a delegated conductor decides. It changes no
criterion's bound, C3, P4's signature, P7, or the staging-only and synthetic-data rules. The records
of 2026-12-13 and 2026-12-14 keep their verdicts.

### The delegated conductor's scripts (P11)

The reviewed scripts of item 3 live in `scripts/game-day/` at the release commit; the delegated
conductor runs them from its own checkout in the run environment. They change no step's purpose,
guard, bound or criterion: each replaces only the manual wording that item 3 names ("paste", "in a
browser", "with an editor", "prompts"), and each use is recorded as a deviation of that step, marked
"plan" for this procedure's own steps. None prints a value: output is names, counts, HTTP statuses,
booleans and UTC times, and every remote output passes a redaction of the known values.

**Before slot 1** (the set-up of item 3 and `~/hookrelay-gameday/`, mode 0700, with its values
directory `values/`, mode 0700, outside any repository):

```bash
(cd scripts/game-day && sha256sum -c SHA256SUMS)                  # the evidence file quotes this output
sha256sum frontend/package-lock.json                              # and this (the browser runs frontend/node_modules)
grep '^PLAYWRIGHT_IMAGE = ' scripts/verify-dashboard-e2e.py        # and the image digest
(cd frontend && NPM_CONFIG_USERCONFIG=/dev/null npm ci --ignore-scripts --registry=https://registry.npmjs.org)
python3 scripts/game-day/gd-values.py init                        # the run root and values/, both 0700
python3 scripts/game-day/gd-values.py list                        # the maintainer's files, by name only
```

The maintainer writes `gd-owner-address`, `gd-owner-password`, `gd-member-address`,
`gd-member-password`, `mailbox-host`, `mailbox-user` and `mailbox-password` with
`gd-values.py put NAME` (typed twice, without echo). Every other value file is the agent's. Each
capture appends `UTC event name` to `~/hookrelay-gameday/values.log` (never a value, a fingerprint or
a path) and indexes the value's SHA-256 digests for the hygiene check.

| Script | Replaces | Values it reads and writes |
|---|---|---|
| `gd-browser.py sign-in-owner`, `sign-in-member` | the test accounts' sign-ins (staging-deployment.md section 15; G-A1's sign-in in GD-4 step 9 prints the `gd-tenant-*` organizations it sees); the console loop's cookie "with an editor" (section 8) | reads the user's address and password; writes `state-<user>` (browser storage) and, for `gd-owner`, `cookie-gd-owner` |
| `gd-values.py push-cookie` | `editor /run/hr-gameday/console.curlrc` (section 8) | `cookie-gd-owner` to the receiver's `console.curlrc` (0600), through the SSH pipe |
| `gd-browser.py rekey [--tenant T]...` | section 20's re-keying in the dashboard: each tenant's keys revoked, one created and "pasted"; it may print `0 revoked`, see "Re-keying" below | writes `key-a` to `key-d` (the superseded files deleted) |
| `gd-values.py push-keys [--tenant T]...` | section 20's `read -rs` loop on the receiver | `key-T` to `/run/hr-gameday/key-T` and `hdr-T`, through the SSH pipe; prints `key-T on hr-staging-receiver: 65 bytes` |
| `gd-values.py rotate-endpoint-secrets [--endpoint NAME]...` | section 20's rotation of each endpoint's signing secret (`POST /v1/endpoints/{id}/rotate-secret`) and the re-created `endpoint-<name>` files | reads `key-T`; writes `secret-<name>` locally and on the receiver, with `endpoint-<name>`; HTTPS with verification, no redirect followed |
| `gd-browser.py sa1-new-sign-in` | S-A1's "a new sign-in after the start" | reads `gd-owner`'s address and password; keeps nothing |
| `gd-browser.py sa4-invite`, then `gd-mailbox.py fetch --purpose invitation --recipient gd-member --since <UTC of the invitation>`, then `gd-browser.py sa4-accept`, `sa4-lower` and later `sa4-remove` | S-A4's dashboard steps and its emailed invitation link | the link goes from the synthetic test mailbox (IMAP over TLS, `EXAMINE`, `BODY.PEEK`) to `link-invitation`; `sa4-lower` opens `gd-member`'s write form, lowers the role and records that the write is refused; `sa4-remove` records `gd-member`'s next page (`not found`) and the audit log's role change and removal |
| `gd-browser.py deactivate --organization gd-tenant-d` | S-A5's deactivation in the dashboard (the exact name) | prints the UTC time and the revoked counts |
| `gd-keycloak.py create-admin` | keycloak-operations.md, Bootstrap administrator ("Keycloak prompts for the password") | generates `kc-admin-password` (0600) for each administrator; `bootstrap-admin user --password:env` |
| `gd-keycloak.py configure-realm`, `gd-keycloak.py kcadm -- ARGS` | `configure-realm.sh --admin-user tmp-admin` (G-A1 in GD-4 step 9, G-A3) and the runbooks' `kcadm.sh` user commands with the temporary administrator | `KC_CLI_PASSWORD` by name, exported for the one sign-in command and unset; only the runbooks' forms run (`get users -r master` or `hookrelay` with `-q username=`, `email=` or `exact=`, user fields only; `update users/<id> -r hookrelay -s emailVerified=... -s requiredActions=[]`; the administrator's deletion is `delete-admin`): a read such as `get clients` would print a client secret |
| `gd-browser.py ga2-admin-console` | G-A2's admin-console sign-in "in a browser" | `kc-admin-password`; the container uses the host's network, so the agent's tunnel `ssh -N -L 8081:172.30.0.30:8080 hr-staging` must be open |
| `gd-browser.py ga3-check` | G-A3's observation of `gd-owner`'s open dashboard (P8) | `state-gd-owner` from before the rotation; fails on a password prompt; prints whether the next page went through Keycloak, the account console's sign-in and whether the Keycloak session is the same |
| `gd-keycloak.py delete-admin` | the runbook's deletion of the administrator and item 3, 8's database count | deletes `kc-admin-password` only when the count prints `0` |
| `gd-browser.py deactivate --organization gd-tenant-a --organization gd-tenant-b --organization gd-tenant-c`, `delete-account-member`, `delete-account-owner`, `gd-keycloak.py kcadm -- get users -r hookrelay -q username=gd-` | section 11's cleanup | as above |
| `gd-hygiene.py PATH...` | section 10's hygiene grep, for the file-captured values | scans the values log, the evidence drafts and the transcript export for every captured value (superseded ones included) by digest; exit 1 names the value, never shows it |
| `gd-values.py delete --all` | section 11's deletion of the file-captured values | prints the number of files deleted and `remaining: none` |

**Re-keying: `0 revoked, 1 created` is not a stop.** The script can count a tenant's old keys before the page shows
them (`R9.2-LT2-REKEY-RACE`, section 10; it happened for two tenants in the load trial of 2026-12-29). The new key is
then the one in use, and the old one stays active beside it. Record the line as a non-blocking deviation and go on. Do not run `rekey` again for
it: each run sends emails (section 6). No exercise counts a tenant's keys, and the deactivation at the cleanup revokes
every key of the organization. Another failure of `rekey` stays a stop, as below.

Order at a session start after a deallocation: `sign-in-owner`, `push-cookie`, `rekey`, `push-keys`,
`rotate-endpoint-secrets`, then section 3's workstation step that copies `key-a` from the receiver to
the host (unchanged). `gd-browser.py` runs the pinned `PLAYWRIGHT_IMAGE` as the agent's user on the
host (its user ID with a rootful daemon; the container's root with rootless Docker, which is the
daemon's user; a daemon with `userns-remap` is refused), with no capability, no container log and a read-only root file system. It mounts the
step's input value files one by one, read-only (narrower than item 3's "the directory of input
values"), `scripts/game-day/browser/` and `frontend/node_modules` read-only, and one fresh 0700 output
directory under `~/hookrelay-gameday/`, and moves the outputs into the values directory.
`ga2-admin-console` uses the host's network to reach the tunnel on `localhost:8081`; with rootless
Docker the host network is RootlessKit's and does not reach the tunnel, so that step needs the run
environment's own rootful daemon (otherwise it is a stop). `gd-keycloak.py create-admin`'s
`docker compose run -e` keeps the variable in that short-lived container's configuration, which the
Docker daemon holds until the container is removed (`--rm`): part of the accepted Keycloak exception,
and the reason nothing inspects a container meanwhile. A step that ends on an unexpected page exits 1 with a fixed code (for example
`rekey failed: find-gd-c`); that is an ambiguity under item 2 and a stop. The one exception is
`sa4-remove failed: sa4-observation` after its line `gd-member's next page of gd-tenant-a: not found`: S-A4
(section 8) then allows one second reading of the audit page (PD-4). `gd-hygiene.py` runs
before every `gd-values.py delete --all`, which also deletes the digest index. Local verification of
the scripts (fakes only; nothing reaches staging, Keycloak or a mailbox): `scripts/test_game_day_*.py`,
with the browser steps against a local fake of the dashboard and the pinned Keycloak 26.8.4 image when
`HOOKRELAY_GD_BROWSER_TESTS=1` and `HOOKRELAY_GD_KEYCLOAK_LIVE=1` are set.

## 2. Pre-registered decisions

Decided by the maintainer on 2026-12-12, before any measurement; the evidence file repeats them
with this date. **Amended by the maintainer on 2026-12-15** (P4, P7, the new C3, and GD-4's written
authorisation in section 7), before game day 3 and before any of its measurements; the amendments
apply from game day 3 on, the evidence file repeats them with that date, and the records of
2026-12-13 and 2026-12-14 keep their verdicts. **Amended by the maintainer on 2026-12-16** (P11, the
delegated conductor), before game day 3 and before any of its measurements, on the same terms.
**Amended by the maintainer on 2026-12-16** (C5a, criterion 5's phase a), before game day 3 and before
any of its measurements, on the same terms. **Amended by the maintainer on 2026-12-28** (C1's hold level,
P7's email record, and the load that "10" stands for in C5a), before game day 4 and before any of its
measurements; the amendments apply from game day 4 on, and every earlier record keeps its verdict. The
other decisions of that day are in the sections they change; section 14 lists all eight with their reasons.

| ID | Decision | What the procedure does |
|---|---|---|
| P1 | Monitoring: Prometheus, Alertmanager and Grafana become always-on services of `deploy/compose.prod.yml` in every environment (no overlay), instrumented by Micrometer's `/actuator/prometheus`; no service publishes a port; Grafana everywhere, reached through an SSH tunnel; alerts by e-mail over SMTP in beta and production, to a private receiver on staging, selected per environment in the environment file. Implemented by pull request #95 (ADR-040), merged on 2026-12-12: on network `obs` Prometheus `172.33.0.10` (also `edge` `.50` and `data` `.50`), Alertmanager `172.33.0.20`, Grafana `172.33.0.30`; staging sets `HOOKRELAY_ALERT_RECEIVER=private` (`compose.alert-private.yml`: receivers `page`, `ticket` and `heartbeat` without integrations; `deploy.sh` refuses `email`, a ping URL and any rule in `alert_heartbeat_targets` on staging) | section 3 opens the tunnel (not yet exercised on a host; the in-container helpers `prom` and `am` are the fallback) and polls both APIs; TTD and TTA come from Prometheus's `activeAt` and Alertmanager's `startsAt`, `updatedAt` and receiver name (C2); the always-firing `HookRelayAlertingHeartbeat` is the positive routing check. No node exporter runs, so `HookRelayHostLocked`, `HookRelayHostStateMissing` and `HookRelayHostSecretStorageUnsafe` stay `promtool`-only (section 9) |
| P2 | Criterion 3 is judged at the **backend listener**. Caddy's body-less `503` once readiness fails (about 5 s into the database outage; `health_uri /actuator/health/readiness` of [`hookrelay-site.caddy`](../../deploy/caddy/hookrelay-site.caddy)) is filed as an R8.3 defect (section 10, R9.2-D2) | GD-2 samples both paths; the edge samples are defect evidence |
| P3 | Stay on `Standard_B2s_v2` (no resize); criterion 1's formula is fixed in advance (section 12); GD-1a is a diagnostic only; the exercises pause when CPU credits fall below 30 | section 4 (drain), section 5 (credit stop), section 12 (formula and caveats) |
| P4 | **Amended by the maintainer on 2026-12-15, from game day 3 on:** the non-author operator of criterion 9 is the delegated assistant that the maintainer authorises in writing for the run, or the maintainer (section 1). The operator wrote and edited none of the runbooks it executes, before or during the run: a deviation's fix is written by someone else in a reviewed pull request and then re-run by the operator. The operator attests the deviation log. **The maintainer signs the deviation log** after the run, with name and UTC date; the signature states that the maintainer authorised this operator for this run before slot 1, has read every row of the log, agrees with the blocking or non-blocking classification of each row, and knows of no ambiguity, missing step or changed step of the runbooks executed that the log omits. A log without the signature does not meet criterion 9. (Wording of 2026-12-12: "The maintainer is the non-author operator"; game day 2's delegated operation did not meet it, and its record keeps that.) | the authorisation is recorded before slot 1 (template, section 1); the operator's attestation and the maintainer's signature close the deviation log (template, section 7), which R9.3 checks blind |
| P5 | The 3-hour broker drill of [capacity/README.md](../capacity/README.md#5-approved-targets) runs as a separate session after the game day, recorded as a capacity follow-up | section 13; not part of the game-day criteria |
| P6 | Live two-JVM dispatcher evidence (ADR-017's R3.5 addendum, ruling X-12) is recorded as **not executed**, citing `TwoInstanceClaimExclusivityIntegrationTest` and `CompletionTriggeredDispatchIntegrationTest` (two in-process engines on one PostgreSQL), and carried to R9.3 | the evidence file's not-executed list |
| P7 | The two synthetic test users are created with kcadm and `emailVerified=true`, with the evidence the keycloak-operations runbook requires, and deleted at cleanup; SMTP stays off. Keycloak SMTP stays **off** on staging for the game day; the Keycloak SMTP change (v0.4.0) makes `deploy.sh` accept `KEYCLOAK_SMTP_ENABLED=true` on the beta and the staging host only and refuse it in production, and staging's bounded SMTP verification window (evidence item E7 and the keycloak-operations runbook) runs only after the game day. **Extended by the maintainer on 2026-12-13:** Keycloak SMTP stays disabled for the initial deployment and all of R9.2, although the staging store holds `keycloak-smtp-password` (a Resend key restricted to `notify.staging.hook-relay.dev`), so E7 comes only after R9.2. **Amended by the maintainer on 2026-12-15, for game day 3:** its candidate v0.4.1 refuses a console without email (CFG-21), so staging's transactional email from the backend is turned on and verified under [EMAIL_PLAN.md](../EMAIL_PLAN.md) milestone E7, steps 1 to 10, **before** game day 3 (status, precondition 3), not after R9.2. Those steps do not enable Keycloak SMTP: it stays off for game day 3, its bounded SMTP verification window (the keycloak-operations runbook) still comes only after R9.2, and the test users are still created with kcadm and `emailVerified=true`. With email on, the security notices that game-day actions cause (EMAIL_PLAN.md section 8) go to the test users' addresses on the operator's own mailbox and use staging's share; the evidence file records the email alerts that fire. **Amended by the maintainer on 2026-12-28, for game day 4 (PD-6):** the E7 record of v0.4.1 counts for steps 1, 2, 6, 7, 8 and 10; steps 3, 4, 5 (one invitation) and 9 are repeated on v0.4.3 (the candidate when this was decided; now v0.4.4) before slot 1, as precondition 3 states | [staging-deployment.md, section 15](staging-deployment.md#15-keycloak-realm-and-clients); section 11 |
| P8 | G-A3 expects a re-sign-in: the dashboard's in-memory sessions are deliberate (ADR-037). G-A3 passes on "re-sign-in without a password prompt, a clean redirect, the Keycloak session intact"; phase-a-identity.md carries the dated amendment | section 8 |
| P9 | A reviewed, scripted real restore, `scripts/backup/restore-host.sh` (a sibling of `restore-drill.sh` that restores into a fresh volume behind host and confirmation guards; `restore-from-backup.md` calls it), owned by R8.5/R8.6, added before the release candidate. **Merged on 2026-12-12** (pull request #97, with `scripts/backup/restore-point.sh`) | GD-4 uses both by name through the runbook; this document gives no hand-built restore commands |
| P10 | The plan's hygiene grep matches its own command line once quoted in the evidence file | section 10 quotes an equivalent pattern that cannot match itself |
| P11 | **Added by the maintainer on 2026-12-16, from game day 3 on.** The conductor may be the maintainer or a delegated agent that the maintainer authorises in writing for the named run, recorded before slot 1. The authorisation names the game day number and its dates, the agent (a session started for the run, with no task of writing runbooks), the candidate and N-1, the roles covered, and its date. It is made in a server-timestamped artefact of the maintainer's account, which the record links; each written instruction is made the same way. One authorisation may cover conductor and operator, and it may give GD-4's authorisation (G4-5) in advance in the same message. A delegated conductor's decisions are rule-based. A global stop condition, an exercise stop condition, a blocking deviation or an ambiguity about a destructive step stops the exercise and is recorded. It makes no discretionary continue or skip. Resumption needs a rule that this procedure already has (RS-1 to RS-15, with the narrower readings P11 adds marked; RS-16 since 2026-12-28) or the maintainer's written instruction. Every question that the procedure's text does not answer is a blocking deviation and a stop. The GD-1 and GD-2 incident's decisions are fixed in advance. Elevated access is granted for the run's window only, in an environment that holds nothing else, and logged without values. It is SSH from the allowlisted address with a run key; the Azure CLI for VM power and metrics with a run credential limited to `hookrelay-staging`, never the maintainer's sign-in; and the staging host age identity for unlocks and the store edits of GD-6 and G-A3. No repository write credential is granted. No secret value may enter the agent's output or transcript. The synthetic values of each session's re-keying and of the test users' browser steps are captured by the agent straight into 0600 files of its own in the run environment, never on a command line or in an environment variable, and used headlessly by scripts reviewed before slot 1. They are deleted at cleanup (amended the same day). The temporary Keycloak administrator's password is file-captured as well, generated into such a file and used through Keycloak's non-interactive interfaces (`--password:env`, `KC_CLI_PASSWORD`, passed by name only). That environment-variable exception holds only with the maintainer's written acceptance, quoted before slot 1; without it, the temporary-administrator steps stay the maintainer's. S-A4's invitation link and other synthetic mail are read by a reviewed script from one dedicated synthetic test mailbox, which the maintainer sets up before slot 1 with a read-only credential file, moving the test users' addresses to it and setting their passwords; its address is never written into the repository or the evidence. The age identity is held, but the store's contents and unlock's rendered files are never read into an output; the store edits decrypt the store only inside the edit method. The run SSH key and Azure credential, the Grafana password and the Resend keys stay no-view. The maintainer's in-run list is empty (amended again the same day): the maintainer's part is the set-up before slot 1, the signature and the post-run revocations and rotations, which now include the mailbox, a check that no temporary administrator remains, and the escrow of GD-6's retired key after the run. After the run, the agent removes its SSH key from both hosts. The maintainer deletes the Azure credential and verifies both hosts and the Activity Log. The maintainer also rotates the staging host age identity and the store's recipients, the store values that reach beyond the staging hosts, and the synthetic tenants' keys or lists them as residual. GD-6's master-key rotation does not count as rotating away from a key the agent held. The residual (the agent could read every staging store value, the staging database and its backups during the window; synthetic data only) is accepted and recorded. With one agent as conductor, operator and scribe, criterion 9's non-author property rests on two things: the agent having written and edited none of the runbooks (attested for its session), and the maintainer's post-run signature of the deviation log, which stays required, unchanged (P4). Without the signature criterion 9 is not met. No criterion's bound, C3, P7, or the staging-only and synthetic-data rules change | section 1, [Delegated conductor](#delegated-conductor-p11); the authorisation, the access record and the stop log (template, sections 1 and 3); revocation and rotation (section 11) |
| C1 | **Amended by the maintainer on 2026-12-28, from game day 4 on (PD-1).** Criterion 1, "drained": the outbox backlog (`sum(hookrelay_outbox_backlog)`) falls to the **hold level** within the bound `1.5 * P` after the broker's start, and stays at or below it for 2 minutes. The hold level is `H`, the p95 of the baseline's 2-minute maxima, `quantile_over_time(0.95, max_over_time(sum(hookrelay_outbox_backlog)[2m:15s])[28m:15s])` at the end of the 30-minute baseline, recorded before GD-1. **Cap:** if `H` is above 20 rows, the baseline is not steady and the hold level is `S`, the p95 of the baseline's single samples (the level of game days 1 to 3). The same holds when the condition of precondition 11 is not met. The evidence gives the result with `H` and with `S`. The time bound, the 2 minutes, "0 non-202" and the ledger check (every event delivered) are unchanged | `gd-prom.py steady` prints `S`, `H` and the hold level, `gd-prom.py drain` judges it (section 3) |
| C2 | Criterion 2, TTA: from the first Prometheus evaluation at which the rule's **condition** is true to the first at which the alert is `firing`, compared with the rule's `for` plus two scrape intervals (30 s). Injection to condition-true is recorded separately as TTD | Prometheus's `activeAt` (the first evaluation with the condition true) and Alertmanager's `startsAt` (the evaluation at which the alert fired), `updatedAt` and receiver, from `alerts.log` (section 3); `gd-prom.py tta` cross-checks them |
| C3 | **Added by the maintainer on 2026-12-15, from game day 3 on.** Criterion 3: a `500` answered during GD-2 meets the contract, and counts as a conforming sample of the 100 % and not as a "status 500" of the criterion, only when it is a `500 application/problem+json` without `BODY-LEAK` (where the sample records them: the probe and the edge sampler) and the backend's own log shows that the request's session had ended before its `COMMIT` reply arrived (the `COMMIT` was in flight when the database stopped). That is the one case that `components.responses.ServiceUnavailable` of `docs/openapi.yaml` answers with `500`, because the outcome is unknown (pull request #136, `common/DatabaseUnavailability.java`: a session ended before `COMMIT` is the database `503`; `DatabaseShutdownIntegrationTest` pins the `COMMIT` case at `500`). The evidence is a **COMMIT case**: one `requestId` (set by `RequestIdFilter` on every line a request logs, and returned as `X-Request-Id`) whose backend lines in the GD-2 window (T0 to T1 plus 60 s) contain, in this order, (a) the WARN of logger `com.zaxxer.hikari.pool.ProxyConnection` `... marked as broken because of SQLSTATE(<state>), ...` with `<state>` one of `57P01`, `57P02`, `57P03` (`SERVER_SHUTDOWN_STATES`) or `08000`, `08001`, `08003`, `08004`, `08006` (`CONNECTION_LOST_STATES`); (b) the ERROR of logger `org.springframework.jdbc.support.JdbcTransactionManager` `Commit exception overridden by rollback exception` with `error.type` `org.springframework.dao.DataAccessResourceFailureException` and an `error.message` that begins with `JDBC commit;`; and (c) the ERROR of logger `com.hookrelay.api.ApiExceptionHandler` `Unexpected exception while handling a request` with `error.type` `org.springframework.transaction.TransactionSystemException`. **Matching**, by `requestId` first: a probe `500` by its `X-Request-Id` (the backend probe records it for every response that is not `503`). Then every other `500` of the window, the generators' (their request records) and the edge sampler's, by time: the COMMIT case's line (c) falls within the request's span (generator: `startedAt` to `startedAt + durationMs`; edge sample: `at` to `at` plus 5 s), widened by the two hosts' recorded clock offsets and 1 ms of rounding. Each COMMIT case matches at most one `500`. **Criterion 3 fails** on any `500` left unmatched, and on any `OTHER-500` of the helper, whether or not a sample recorded its response: an `Unexpected exception while handling a request` line that is not line (c) of a COMMIT case, or an ERROR line of a logger under `org.apache.catalina` (Tomcat's own `500` for an exception that left the filters, which carries no `requestId`; any such line in the window counts, even one that no request explains, so the rule fails closed). A COMMIT case that no sample matched is recorded and fails nothing. Every other ERROR line of the window is recorded and explained; one that no known cause explains is a defect (section 10). A COMMIT-case `500` is not counted as accepted: its event may or may not exist | GD-2: the probe prints `X-Request-Id` for every response that is not `503`; after T1 plus 60 s, `gd2_commit_cases` classifies the backend log of the window (counts, logger names, `error.type` and `requestId`s; a message only for the known loggers); the evidence file lists every `500` with its matched COMMIT case, the three lines' times and the SQLSTATE (template, section 3) |
| C5a | **Added by the maintainer on 2026-12-16, from game day 3 on.** Criterion 5's part "A's attempt gaps within D-04 plus or minus 50 %" is judged in GD-3's phase a on a load whose retry demand stays within the documented per-project start rate, and every retry gap of the phase is judged. **Why.** `rate-per-project-per-second` (20 attempt starts per second per project on each instance; the production default, unchanged) caps a project whose only endpoint fails. At 10 events per second, phase a asks `a1` for up to about 40 attempts per second (the first attempts plus those of D-04's first three steps), so retries queue behind the start limit and leave D-04's tolerance whatever the lane's speed: game day 2 had 4,771 gaps outside, and its attempts export shows `a1` at never more than 20 starts in one second, and at 20 in 242 of 600 seconds (benchmark B4c, [capacity/README.md](../capacity/README.md) section 4.3, the ADR-017 amendment of 2026-12-15). That run measured the start limit, not D-04. The limit is documented behaviour of the candidate v0.4.1 in ADR-017 and `application.yml`; the public contract states it from 0.4.2. **Load.** (Since 2026-12-28, PD-5: tenant A's 4 events per second stay; every "10 per second" of tenant B and of tenant A's phases b and c below is game day 3's and is now `L / 2` of the registered load, section 3.) Phase a sends tenant A **4 events per second** (`gen a 4 600 gd3a`). `a1`'s nominal demand then rises in steps to 16 attempts per second (4, then 8, 12 and 16 as each retry step joins), 80 % of the limit on one instance; jitter still lets single seconds reach the limit. Tenant B sends 10 per second throughout, and tenant A's load in phases b and c is again 10 per second (`gen a 10 900 gd3bc`, started with phase b). The maintainer's "about 18 per second" would be 4.5 events per second. 4 is chosen so that the verdict rests on the exclusion below as little as possible: a queue model of the lane (the limit as a sliding one-second window, the 250 ms poll, a lane cycle of 29 to 45 ms, the production jitter), which gives about 5,040 gaps outside at 10 events per second (game day 2: 4,771; B4c: 4,809 to 4,816), leaves no gap outside in 100 of 100 runs at 4 and some in 6 to 8 of 100 at 4.5. **Why an exclusion as well.** Even at 4 events per second a burst of due retries can meet the limit in a single second, and a retry whose jitter drew the top second leaves its band when it starts about 1 s late (ADR-018 leaves out the top second as the margin for the attempt's duration and the claim): a one-off laptop run of B4c's phase a with `a1` at 4 per second and `b1` at 10 on the production settings (a local change of the benchmark's arrival rate, not committed; its report's description still says 10 events/s for both) gave 5,419 gaps within and 1 outside, 3 ms beyond its band, with at most 21 starts in one second. A rule that fails a correct system for its documented limit would not test D-04. **Classes.** Each retry's due time is the `nextAttemptAt` of the backend's `Delivery attempt finished` line for the attempt before it (that line carries `deliveryId`, `cycle` and `attempt`); its lateness is its start minus that due time. Every gap outside D-04 gets exactly one class, in this order: `due_unknown` (no line gives its due time); `early` (it started more than 1 ms before its due time); `schedule` (the logged due time minus the earlier attempt's start lies outside the step's band: the scheduler placed it there); `start_rate` (the due time was within the band and the start came so late that the gap left it, while the limit held A's project: at least the start limit minus 2 project starts in the second before the start, and on average at least 0.8 times the limit per second from the due time to the start); `other` (the rest: the lane, the claim, a stall). The start limit is 20 times the number of backend instances. Minus 2 allows for a freed slot that is used a claim late and for the gap between a claim and its `started_at` (capacity README section 4.3); 0.8 (16 per second) lies below every rate measured on a saturated lane (B4c 19.1 to 19.2; game day 1's staging lane about 16.8; game day 2's whole phase, ramp included, 17.7) and well above a stalled dispatcher. An early start is counted even when its gap is within D-04. Only `start_rate` gaps are excused: they are the retries that the documented limit delayed. **Verdict of phase a's part, in this order.** (1) **FAIL** when a gap of the classes `due_unknown`, `early`, `schedule` or `other` is counted (`counted_outside` above 0), or (V5) an attempt of A's project in phase a ended `LEASE_EXPIRED`, or a cycle misses an attempt number (`d04_cycles_skipped_numbering_gap`). (2) Otherwise **NOT MET** when a check fails: (V1) A's phase-a generator was `gen a 4 600 gd3a` (its report's `rate` 4 and `durationSeconds` 600) with at most 2,400 records; (V2) no attempt of A's project on another endpoint started in phase a (`other_endpoint_starts_of_project` 0); (V3) one running `backend`, whose container environment names no key that sets the dispatcher or the retry policy besides `DELIVERY_DISPATCHER_ENABLED` and `HOOKRELAY_DELIVERY_DISPATCHER_INSTANCEID`, and no `SPRING_APPLICATION_JSON`, `SPRING_CONFIG_`, `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS` or `JAVA_OPTS` key, with the image's entrypoint and command recorded (so the defaults hold: 20 starts per second per project, 4 in flight per project, claims at least 25 ms apart, the D-04 schedule); (V4) at least 2,000, 1,800 and 600 judged gaps of steps 1, 2 and 3 (`d04_gaps_by_step`, within plus outside; expected about 2,360, 2,120 and 930); (V6) the backend log is complete: its first line is at most 5 s after T0 and every judged gap has a due time; or the excused and excluded gaps together (`start_rate` and the slow-attempt exclusions, `excused_and_excluded`) are more than 1 % of the gaps (`excused_ceiling`): then the run's demand was not within the documented rate (1 % is about 54 gaps; the model expects none at 4 events per second). (3) Otherwise **PASS**. `gd-attempts.py` prints the part it can derive from the export as `verdict_from_export`; V1 and V3 are read from the generator's report and the container. Game day 2's shape (10 events per second) cannot pass: in the model nearly every outside gap is `start_rate`, far above the ceiling, so it is not met, and on staging any `other` among them would fail it. GD-3 is not repeated to obtain a verdict for this part; RS-2 (a generator killed by the slice's cap) still applies. The classes, starts per second and lateness are recorded with the verdict (template, section 3). **Unchanged and changed.** Unchanged: B's p99 bound in phases a, b and c, 0 `LEASE_EXPIRED` in phase b, criterion 6, C3, P7, P11 and every other criterion, bound and gate rule. Changed, and stated with the result: tenant A runs two generators; in phase a, A's failing endpoint adds at most about 16 attempts per second to the dispatcher instead of 20 (B's p99 there is measured beside about 26 attempt starts per second instead of 30); and phase c's drain starts with fewer of phase a's deliveries (about 4,500 due instead of 6,700, estimated from the schedule). That is still a drain at the start limit for several minutes, far more than the 1 % of the window that a p99 reads, so B's p99 in phase c still measures B's tail beside a capped drain. The records of 2026-12-13 and 2026-12-14 keep their verdicts | GD-3: the generators, phase b's start, the backend log of phase a captured 60 s after phase b's start, the measurements (`gd-attempts.py` with the phase-a arguments, the instance and settings check, the generator reports); `gd-attempts.py`'s `c5a` output (section 3); template, section 3 |
| C7 | Criterion 7: at `T_b`, a named PostgreSQL restore point (`pg_create_restore_point`) and the table counts are taken in one transaction; the restore goes to exactly that restore point, so the counts must be **equal** (no range). "Checksum verified" means `pgbackrest verify` succeeds and the SHA-256 of the backup's manifest is recorded | GD-4: `restore-point.sh` takes the point and the count snapshot in one transaction; `restore-host.sh --target-name --expected` restores to exactly it, and its report gives `comparison` `exact` with no problem (counts equal), `repository_verified` `true` (`pgbackrest verify`) and `backup_manifest_sha256` with `backup_label` |

**Named restore point: support check.** PostgreSQL recovers to a named restore point with
`recovery_target_name`, which pgBackRest sets for `pgbackrest restore --type=name --target=<name>`;
the image runs with `wal_level=replica` and archiving on
([`hookrelay-entrypoint.sh`](../../deploy/postgres/hookrelay-entrypoint.sh)), and
`pg_create_restore_point` needs a superuser, which the operator's `postgres` role is. Since pull
request #97, `scripts/backup/restore-point.sh --name NAME --manifest FILE` creates the point with
the count snapshot in one transaction and checks that its WAL segment is archived, and
`restore-host.sh --target-name NAME --expected FILE` restores to it (pgBackRest `--type=name`,
`--target-action=promote`); the nightly CI drill (`drill-ci.sh`) restores to such a point twice and
requires its counts exactly. `restore-drill.sh` still knows `--pitr` (time) and `--latest` only, so
GD-4 uses `restore-host.sh`.

## 3. Session setup

Start, deploy and unlock as [staging-deployment.md](staging-deployment.md) sections 4 to 21 say
(the first day), or start and unlock (later days). A host deployed with an earlier candidate is
upgraded first: `scripts/deploy-staging.sh --upgrade`, then `--recheck 13`
([staging-deployment.md, Upgrading a deployed host](staging-deployment.md#upgrading-a-deployed-host)). With a delegated conductor (P11), the run's
authorisation and the access grant are recorded before the first session's start (section 1,
[Delegated conductor](#delegated-conductor-p11)), and every stop in a session goes to the stop log.
Each session's re-keying of the synthetic tenants (staging-deployment.md section 20) is then the
agent's, with every value captured to a file as item 3 states, never printed.
Then, at the start of every session, in this order.

**Host (root):** the helpers of staging-deployment.md section 2 (they create `/run/hookrelay/gameday`
in tmpfs), then the backend sampler in its own SSH session. One `docker exec` per sample reads
readiness, liveness and the metrics; the container ID is cached and looked up again only after a
failed exec (a recreate). The `echo` after each body puts the next `== path` marker on a line of its
own, since the actuator's health bodies end without a line feed (R9.2-GD2-SAMPLER, pinned by
`scripts/test_game_day_sampler.py`):

```bash
B=$(compose ps -q backend)
snap() {
  docker exec "$B" bash -c 'for p in "$@"; do exec 3<>/dev/tcp/127.0.0.1/9090 || exit 1; printf "GET %s HTTP/1.0\r\n\r\n" "$p" >&3; echo "== $p"; cat <&3; echo; exec 3<&-; done' \
    snap /actuator/health/readiness /actuator/health/liveness /actuator/prometheus
}
re='^(hookrelay_outbox_backlog|hookrelay_outbox_oldest_unpublished_age_seconds|hookrelay_broker_connected|hookrelay_fanout_paused|hookrelay_delivery_due_oldest_age_seconds|hookrelay_delivery_in_progress|hookrelay_delivery_leases_recovered_total|hookrelay_delivery_dead_lettered|hikaricp_connections_pending|hikaricp_connections_timeout_total|hookrelay_console_requests_total|hookrelay_console_jwks_fetch_failures_total|hookrelay_console_jwks_unknown_kid_wait_expiries_total|tomcat_threads_busy_threads)'
while sleep 5; do
  ts=$(date -u +%Y-%m-%dT%H:%M:%SZ)
  out=$(snap 2>/dev/null) || { B=$(compose ps -q backend); out=$(snap 2>/dev/null); }
  printf '%s\n' "$out" | awk -v ts="$ts" -v re="$re" '/^== /{p = $2; next} p ~ /readiness/ && /^HTTP/ {r = $2} p ~ /liveness/ && /^HTTP/ {l = $2} p ~ /prometheus/ && $0 ~ re {m = m " " $0} END {print ts, "readiness=" (r ? r : "none"), "liveness=" (l ? l : "none") m}'
done | tee -a "$GD_DIR/sampler.log"
```

At the start of every session, check the first sampler line against a manual read in another root
shell (the re-run of R9.2-GD2-SAMPLER, section 10): the two status lines of

```bash
mgmt /actuator/health/readiness | head -n 1; mgmt /actuator/health/liveness | head -n 1
```

and the sampler line's `readiness=` and `liveness=` must show the same codes. A different code, or
`none` while `mgmt` answers, is a stop: record it as a deviation and sample with `mgmt` until the
sampler is fixed.

A second host session samples Docker and memory every 30 s (G-A4 and the stop conditions); paste
`oom` into every root shell that checks a stop condition:

```bash
oom() { docker inspect --format '{{.Name}} {{.State.OOMKilled}}' $(compose ps -q); }
while sleep 30; do date -u +%Y-%m-%dT%H:%M:%SZ; free -m | sed -n 2p; docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}'; done | tee -a "$GD_DIR/resources.log"
```

Log patterns used below, checked against the code: an ERROR line of the backend is ECS JSON with
`"log":{"level":"ERROR"` (Boot's nested `log` object, [observability.md](../observability.md#logs));
the publisher's failure WARN is `Outbox row not published` (`OutboxPublisher`); the fan-out pause is
`Fan-out paused; retrying consumer in` (`FanoutConsumer`); Tomcat's drain is `Commencing graceful
shutdown. Waiting for active requests to complete` and `Graceful shutdown complete` (Boot's
`GracefulShutdown`); Flyway 12.4.0 logs `Successfully validated <n> migrations`.
v0.4.4 has the same libraries as v0.4.3: Spring Boot 4.1.4 (v0.4.1 had 4.1.2), Spring Framework 7.0.12, HikariCP 7.0.2 and still
Flyway 12.4.0: its libraries hold the shutdown messages above and the three texts that C3 looks for
(read in the jars on 2026-12-28), and `StructuredLoggingIntegrationTest` checks the `log` object.

**Workstation:** the variables of [staging-deployment.md, section 2](staging-deployment.md#2-conventions-for-the-commands).
Copy tenant A's synthetic key to the host's tmpfs for the in-network probes (through the SSH pipes
only, never a terminal or a file on a disk):

```bash
ssh hr-staging-receiver 'sudo cat /run/hr-gameday/key-a' | ssh hr-staging 'sudo tee /run/hookrelay/gameday/key-a >/dev/null && sudo chmod 0400 /run/hookrelay/gameday/key-a'
```

**Monitoring tunnel (P1, ADR-040).** Prometheus, Alertmanager and Grafana publish no port; they sit
on the internal network `obs` (Prometheus `172.33.0.10`, Alertmanager `172.33.0.20`, Grafana
`172.33.0.30`). From the workstation, in its own terminal, the forwards of
[deploy/README.md, Monitoring](../../deploy/README.md#monitoring-adr-040) through the `hr-staging`
alias (`deploy@api.staging.hook-relay.dev`):

```bash
ssh -N -L 3000:172.33.0.30:3000 -L 9091:172.33.0.10:9090 -L 9093:172.33.0.20:9093 hr-staging
```

Then Grafana answers on `http://localhost:3000` (user `admin`, the store's `grafana-admin-password`),
Prometheus on `http://localhost:9091` and Alertmanager on `http://localhost:9093` of the workstation;
stop a local observability profile first, which uses the same three ports. The tunnel worked
in game day 3 (it was opened again once after an idle drop): record whether it works. If it
does not, the host-side helpers `prom` and `am` (staging-deployment.md section 2) read the same APIs
inside the containers, the alert poll below runs on the host anyway, and `gd-prom.py` runs on the
host with `GD_PROM_VIA_COMPOSE=1` (record the fallback as a deviation). Save the query helper once
(`$GD_LOCAL/gd-prom.py`; on the host as `$GD_DIR/gd-prom.py` for the fallback); it implements
decisions C1 and C2 with exactly these queries:

```bash
cat > "$GD_LOCAL/gd-prom.py" <<'PY'
"""Prometheus queries of the staging game day (staging-game-day.md, sections 2 and 4), through the tunnel
(localhost:9091), or with GD_PROM_VIA_COMPOSE=1 as root on the host, inside the prometheus container.
  tta ALERT T0 [END]           TTD (T0 to condition true), TTA (condition true to firing), reset
  steady START END             C1 over the baseline window: S (p95 of the samples), H (p95 of the 2-minute maxima)
                               and the hold level (H, or S when H is above 20 rows)
  drain T0 T1 LEVEL RATE       criterion 1: drained time against 1.5 * P, P = r*T/(d - r) + 60 s
Times are UTC, for example 2026-12-13T10:15:00Z."""
import json, os, subprocess, sys, urllib.parse, urllib.request
from datetime import datetime, timezone
BASE, STEP, D_REFERENCE, BACKOFF, HOLD_CAP = 'http://127.0.0.1:9091', 15, 2426.0, 60.0, 20.0
COMPOSE = ['docker', 'compose', '--env-file', '/opt/hookrelay/deploy/.env.prod', '-f', '/opt/hookrelay/deploy/compose.prod.yml',
           '-f', '/opt/hookrelay/deploy/compose.alert-private.yml']
def get(path, **params):
    query = f'{path}?{urllib.parse.urlencode(params)}'
    if os.environ.get('GD_PROM_VIA_COMPOSE'):  # on the host as root, without the tunnel
        out = subprocess.run(COMPOSE + ['exec', '-T', 'prometheus', 'wget', '-qO-', f'http://127.0.0.1:9090{query}'],
                             check=True, capture_output=True, timeout=60).stdout
        body = json.loads(out)
    else:
        with urllib.request.urlopen(f'{BASE}{query}', timeout=30) as response:
            body = json.load(response)
    if body.get('status') != 'success':
        raise SystemExit(f'prometheus: {body}')
    return body['data']
def at(text): return datetime.fromisoformat(text.replace('Z', '+00:00')).timestamp()
def iso(seconds): return datetime.fromtimestamp(seconds, timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')
def samples(query, start, end):
    data = get('/api/v1/query_range', query=query, start=start, end=end, step=f'{STEP}s')
    return sorted((float(t), float(v)) for series in data['result'] for t, v in series['values'])
mode = sys.argv[1]
if mode == 'tta':
    alert, t0 = sys.argv[2], at(sys.argv[3])
    end = at(sys.argv[4]) if len(sys.argv) > 4 else t0 + 3600
    rules = [r for g in get('/api/v1/rules', type='alert')['groups'] for r in g['rules'] if r['name'] == alert]
    if len(rules) != 1:
        raise SystemExit(f'{alert}: {len(rules)} rules found')
    rule = rules[0]
    condition = samples(rule['query'], t0, end)
    firing = samples(f'ALERTS{{alertname="{alert}",alertstate="firing"}}', t0, end)
    out = {'alert': alert, 'query': rule['query'], 'for_seconds': rule['duration'], 'T0': iso(t0),
           'condition_true': iso(condition[0][0]) if condition else None, 'firing': iso(firing[0][0]) if firing else None,
           'last_firing_sample': iso(firing[-1][0]) if firing else None}
    if condition:
        out['ttd_seconds'] = round(condition[0][0] - t0)
    if condition and firing:
        tta = firing[0][0] - condition[0][0]
        out.update(tta_seconds=round(tta), tta_bound_seconds=rule['duration'] + 2 * STEP, tta_within_bound=tta <= rule['duration'] + 2 * STEP)
    print(json.dumps(out, indent=2))
elif mode == 'steady':
    start, end = at(sys.argv[2]), at(sys.argv[3])
    window = int(end - start)
    queries = {'S': f'quantile_over_time(0.95, sum(hookrelay_outbox_backlog)[{window}s:{STEP}s])',
               'H': f'quantile_over_time(0.95, max_over_time(sum(hookrelay_outbox_backlog)[2m:{STEP}s])[{max(1, window // 60 - 2)}m:{STEP}s])'}
    out = {'time': iso(end), 'queries': queries}
    for name, query in queries.items():
        result = get('/api/v1/query', query=query, time=end)['result']
        out[name] = float(result[0]['value'][1]) if result else None
    if None not in (out['S'], out['H']):
        out['hold_level'] = out['H'] if out['H'] <= HOLD_CAP else out['S']
    print(json.dumps(out))
elif mode == 'drain':
    t0, t1, level, rate = at(sys.argv[2]), at(sys.argv[3]), float(sys.argv[4]), float(sys.argv[5])
    outage = t1 - t0
    p = rate * outage / (D_REFERENCE - rate) + BACKOFF
    series = samples('sum(hookrelay_outbox_backlog)', t1, t1 + 3600)
    hold = 120 // STEP + 1
    drained = next((t for i, (t, _) in enumerate(series)
                    if len(series[i:i + hold]) == hold and all(v <= level for _, v in series[i:i + hold])), None)
    out = {'outage_seconds': round(outage), 'rate': rate, 'P_seconds': round(p, 1), 'bound_seconds': round(1.5 * p, 1), 'level': level,
           'drained_at': iso(drained) if drained else None}
    if drained:
        out.update(drain_seconds=round(drained - t1), within_bound=drained - t1 <= 1.5 * p)
    print(json.dumps(out, indent=2))
PY
python3 "$GD_LOCAL/gd-prom.py" steady "$(date -u -v-5M +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || date -u -d '-5 minutes' +%Y-%m-%dT%H:%M:%SZ)" "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
```

Expected: a JSON line with numbers for `S`, `H` and `hold_level` (the tunnel and Prometheus work).

**Alert evidence (host, root, its own SSH session, for the whole day).** Every 15 s (Prometheus's
scrape and evaluation interval), each alert as Prometheus holds it (`state` `pending` or `firing`,
and `activeAt`, the first evaluation at which the condition was true) and as Alertmanager holds it
(`state`, `startsAt`, the evaluation at which Prometheus fired it, `updatedAt` and the receiver
names; on staging `page`, `ticket` or `heartbeat` of the private receivers). TTD is `activeAt` minus T0, TTA is
`startsAt` minus `activeAt` (C2); the reset is the first line on which the alert is gone from
Prometheus:

```bash
alerts_poll() {
  while sleep 15; do
    p=$(prom /api/v1/alerts 2>/dev/null | python3 -c 'import json, sys; print(json.dumps(sorted((a["labels"]["alertname"], a["state"], a["activeAt"]) for a in json.load(sys.stdin)["data"]["alerts"])))' 2>/dev/null)
    a=$(am /api/v2/alerts 2>/dev/null | python3 -c 'import json, sys; print(json.dumps(sorted((a["labels"]["alertname"], a["status"]["state"], a["startsAt"], a["updatedAt"], [r["name"] for r in a["receivers"]]) for a in json.load(sys.stdin))))' 2>/dev/null)
    echo "$(date -u +%Y-%m-%dT%H:%M:%SZ) prometheus=${p:-unreadable} alertmanager=${a:-unreadable}"
  done
}
alerts_poll | tee -a "$GD_DIR/alerts.log"
```

Expected from the first line on: `HookRelayAlertingHeartbeat` `firing` in Prometheus and `active` in
Alertmanager with the receiver `heartbeat` only, never `page` or `ticket` (ADR-040: always firing,
severity `info`, exempt from every inhibition; on staging `heartbeat` pings nothing), the positive
check that routing works; no other alert, except `HookRelayDeadLetterAge`
under section 6's one exception (PD-8). `unreadable` on two lines in a
row outside an injection that stops the stack is a finding.

**Receiver (root, `ssh -t hr-staging-receiver sudo -i`):** the load generator of R5.4 runs here.
All generators share one systemd slice with a single cap, so together they can never take more than
192 MiB of the receiver's budget ([staging-deployment.md, section 1.3](staging-deployment.md#13-resource-budget)).
Each one runs in its own transient scope, `hr-gen-<label>-<tenant>.scope`, which the GD-1
controller (`gd_pair`, below) stops by name. `GD_FAIL_FAST=1` in front of `gen` adds `--fail-fast`;
`GD_BASE` replaces the staging API only for the offline rehearsal of section 7, GD-1:

```bash
export GDR="/var/lib/hr-gameday/$(date -u +%F)"; install -d -m 0700 "$GDR"
printf '[Slice]\nMemoryMax=192M\nCPUQuota=60%%\n' > /run/systemd/system/hr-gameday.slice && systemctl daemon-reload
gen() {  # gen <tenant a|b|c|d> <events per second> <seconds> <label> [event type]
  if [ -e "$GDR/gen-$4-$1.json" ] || [ -e "$GDR/gen-$4-$1.requests.jsonl" ]; then
    echo "gen: $GDR/gen-$4-$1.* exists; a repeated run takes a new label" >&2; return 2
  fi
  HR_GD_KEY="$(tr -d '\r\n' < "/run/hr-gameday/key-$1")" \
  systemd-run --scope --quiet --collect --unit="hr-gen-$4-$1" --slice=hr-gameday.slice \
    python3 /opt/hookrelay/scripts/bench/ingest_load.py --base "${GD_BASE:-https://api.staging.hook-relay.dev}" \
      --key-env HR_GD_KEY --rate "$2" --duration "$3" --concurrency 16 --event-type "${5:-gd.load}" \
      --tenant "$1" ${GD_FAIL_FAST:+--fail-fast} --out "$GDR/gen-$4-$1.json"
}
histogram() { python3 -c 'import json,sys; r=json.load(open(sys.argv[1])); print(sys.argv[1], r.get("status"), r["statusHistogram"], "classes", r.get("errorClasses"), [x.get("errors") for x in r["runs"]], "stop", r.get("stop"))' "$1"; }
dispositions() {  # dispositions <gen-...requests.jsonl>: requests by disposition, then every request that did not return 202
  python3 -c '
import collections, json, sys
counts, other, torn = collections.Counter(), [], 0
for line in open(sys.argv[1], encoding="utf-8"):
    try: r = json.loads(line)
    except ValueError: torn += 1; continue
    disposition = str(r["status"]) if r["status"] is not None else r["errorClass"]
    counts[disposition] += 1
    if r["status"] != 202: other.append((r["seq"], r["startedAt"], r["durationMs"], disposition, r["error"]))
print(sys.argv[1], "records", sum(counts.values()), dict(counts), "torn lines", torn)
for row in other[:50]: print("  not 202: seq=%s startedAt=%s durationMs=%s class=%s error=%s" % row)
if len(other) > 50: print("  ... %d more" % (len(other) - 50))' "$1"
}
systemctl show hr-gameday.slice --property=MemoryMax,MemoryCurrent,MemoryPeak
```

`ingest_load.py` (R9.2-D7) appends one JSON line per request to `gen-<label>-<tenant>.requests.jsonl`
and flushes it at once: `seq` (schedule order), `tenant`, `scheduledAt` and `startedAt` (UTC,
milliseconds), `durationMs`, `status` (the HTTP status, or null), `errorClass` (`connect_timeout`,
`read_timeout`, `connection_refused`, `connection_reset`, `tls`, `dns` or `other`) and `error` (the
exception's type and the system's fixed reason text; never the key, a header, a body or bytes from
the peer). It rewrites the report every 10 s (`status` `running`) and at the end (`complete`;
`stopped` after `--fail-fast`, exit 3; `interrupted` after SIGTERM or SIGINT, exit 143 or 130), so a
generator that the slice's cap kills leaves its request records and its last report (the requests
in flight at the kill, at most 16, have no record). A key with whitespace or a control character is
refused before any request (exit 2), without printing it. The run is
still void and is repeated under a new label (record it); `gen` refuses to overwrite a label's
files. `histogram` prints the report's status, statuses, error classes, errors by type and stop;
`dispositions` counts the records and lists each request that did not return `202`, which is what
the evidence quotes for criterion 1.

Its memory no longer grows with the length of a run (R9.2-D8): it keeps counters and bounded
latency sketches instead of every request's result (percentiles within 0.1 % of the exact
nearest-rank values; [scripts/bench/README.md](../../scripts/bench/README.md)), at most 4 scheduled
requests per worker, and one TLS context per run instead of one per connection. Measured on a
loopback stub at 16 workers (Python 3.13, Linux, peak RSS of the generator process): 21,000
requests at GD-1's 10 per second took 63.0 MiB with the generator of the 2026-12-13 game day and
27.4 MiB now; at 350 per second, 2,100 and 21,000 requests took 27.0 and 62.8 MiB before, 27.7 and
27.8 MiB now. The old generator kept about 2 KB per request, and its 16 TLS contexts (one per
connection) took about 14 MiB more on HTTPS. The baseline records the slice's `MemoryPeak`
with two generators (it counts the slice's page cache too); when more run at once (S-A5 adds tenant
D) check it again.

**Registered load (PD-5, 2026-12-28).** The ingest rate is `L` events per second, `L / 2` to tenant A and
`L / 2` to tenant B. `L` is the highest of 20, 15 and 10 that passes the load trial.

> **`L` = `20`**, 10 per tenant, decided by the maintainer on 2026-12-29 (UTC), before slot 1
> ([decision](https://github.com/Lord-Lava/hookrelay/issues/251#issuecomment-8184640877)). Reason: the load
> trial of 2026-12-29 on v0.4.4 ([record](../verification/LOAD_TRIAL_2026-12-29.md)).

The value is set before slot 1 because of the trial alone, and never changed after a result of the game day
is known. Game days 1 to 3 had 20 (the plan's default; R5.4 published no different beta target). With 15 or
10 the game day proves less: its record, and any statement about what the beta host supports, name the lower
rate. On the receiver, in **every** root shell that starts a generator below (GD-3's phase a, S-A1, S-A5 and
GD-6 have fixed rates of their own, none above 10 per second in all):

```bash
L=20   # the registered load
half=$(python3 -c 'import sys; load = int(sys.argv[1]); assert load in (20, 15, 10); print(load / 2)' "$L"); echo "L=$L, $half per tenant"
```

Expected: `L=20, 10.0 per tenant` (or `15, 7.5`, or `10, 5.0`). An error and an empty rate mean that no
registered value was given: start no generator.

It stays below the project request limit
(1,000 requests per 60 s per project, about 16.7 per second). Each project's API reads count against
the same limit: keep analysis reads off the load window or under 5 per second.

Save the two analysis scripts once per receiver and host (no secret value reaches their output):

```bash
# receiver: ledger analysis (signatures, completeness, duplicates, end-to-end latency)
cat > "$GDR/gd-ledger.py" <<'PY'
"""Ledger analysis of the staging game day (docs/operations/staging-game-day.md, section 3).
usage: python3 gd-ledger.py <key dir> <deliveries.csv> <since UTC> <until UTC>   (as root)"""
import base64, csv, importlib.util, json, math, sys
from collections import defaultdict
from datetime import datetime
from pathlib import Path
from urllib.parse import urlsplit
spec = importlib.util.spec_from_file_location('vc', '/opt/hookrelay/scripts/verify-compose.py')
vc = importlib.util.module_from_spec(spec); spec.loader.exec_module(vc)
def instant(text): return datetime.fromisoformat(text.replace('Z', '+00:00'))
def rank(values, p):
    ordered = sorted(values)
    return ordered[max(1, math.ceil(p * len(ordered) / 100)) - 1] if ordered else None
keys, since, until = Path(sys.argv[1]), instant(sys.argv[3]), instant(sys.argv[4])
names = {}
for name in ('a1', 'b1', 'a-dlq', 'c1', 'd1'):
    if (keys / f'endpoint-{name}').exists():
        names[(keys / f'endpoint-{name}').read_text().strip()] = name
secrets = {name: (keys / f'secret-{name}').read_text().strip() for name in names.values()}
expected = {}
with open(sys.argv[2], newline='') as handle:
    for row in csv.DictReader(handle):
        created = instant(row['event_created_at'])
        if row['endpoint_id'] in names and since <= created < until:
            expected[row['delivery_id']] = (names[row['endpoint_id']], created)
seen, invalid, outside = defaultdict(list), defaultdict(int), 0
for line in open('/srv/hookrelay-data/receiver-log/requests.jsonl', encoding='utf-8'):
    entry = json.loads(line); headers = entry['headers']; webhook_id = headers.get('webhook-id', '')
    if webhook_id not in expected:
        outside += 1; continue
    name = expected[webhook_id][0]
    body = base64.b64decode(entry['body_b64'])
    if not vc.verify_webhook_signature(secrets[name], headers, body, now=int(headers.get('webhook-timestamp', '0') or 0)):
        invalid[name] += 1
    seen[webhook_id].append((instant(entry['received_at']), urlsplit(entry['path']).path))
report = {}
for name in sorted({n for n, _ in expected.values()}):
    ids = [d for d, (n, _) in expected.items() if n == name]
    ok = {d: sorted(t for t, p in seen.get(d, []) if p == '/hook/ok') for d in ids}
    latency = [(ok[d][0] - expected[d][1]).total_seconds() * 1000 for d in ids if ok[d]]
    report[name] = {'deliveries': len(ids), 'received_on_ok_path': sum(1 for d in ids if ok[d]),
                    'missing': sum(1 for d in ids if not ok[d]), 'duplicates': sum(len(ok[d]) - 1 for d in ids if len(ok[d]) > 1),
                    'requests': sum(len(seen.get(d, [])) for d in ids), 'invalid_signatures': invalid[name],
                    'e2e_ms_p50': rank(latency, 50), 'e2e_ms_p99': rank(latency, 99)}
print(json.dumps({'since': sys.argv[3], 'until': sys.argv[4], 'endpoints': report, 'ledger_lines_not_in_window': outside}, indent=2))
PY
```

```bash
# host: attempt analysis (per-endpoint overlap, D-04 gaps, outcomes)
cat > "$GD_DIR/gd-attempts.py" <<'PY'
"""Attempt analysis of the staging game day (docs/operations/staging-game-day.md, section 3).
usage: python3 gd-attempts.py <attempts.csv> [<endpoint id> <phase b start UTC> [<phase a start UTC> <backend log> <start limit>]]
The optional pair runs the D-04 gap check for one endpoint over phase a only: a gap counts when both
attempts started before <phase b start>. The optional triple adds decision C5a's phase-a records
(section 2), from <phase a start> to <phase b start>: the starts per second of the endpoint and of
its project, each retry's due time (the nextAttemptAt of the backend's "Delivery attempt finished"
line of the attempt before it) and lateness, and the class of every gap outside D-04. <start limit>
is rate-per-project-per-second times the backend instances. The classes never change the count."""
import csv, json, math, sys
from bisect import bisect_left
from collections import Counter, defaultdict
from datetime import datetime, timedelta
def instant(text): return datetime.fromisoformat(text.replace('Z', '+00:00')) if text else None
def rank(values, p):
    ordered = sorted(values)
    return ordered[max(1, math.ceil(p * len(ordered) / 100)) - 1] if ordered else None
rows = list(csv.DictReader(open(sys.argv[1], newline='')))
by_endpoint, by_cycle, outcomes = defaultdict(list), defaultdict(list), defaultdict(int)
for row in rows:
    start, end = instant(row['started_at']), instant(row['completed_at'])
    by_endpoint[row['endpoint_id']].append((start, end, row['delivery_id']))
    by_cycle[(row['endpoint_id'], row['delivery_id'], row['cycle_number'])].append((start, end, int(row['attempt_number'])))
    outcomes[(row['outcome'], row['error_code'] or '')] += 1
overlaps = {}
for endpoint, spans in by_endpoint.items():
    spans.sort(key=lambda s: (s[0], s[2])); count = 0  # completed_at may be NULL: never compared in the sort
    for (s1, e1, _), (s2, _, _) in zip(spans, spans[1:]):
        if e1 is None or s2 < e1:
            count += 1
    overlaps[endpoint] = count
result = {'attempts': len(rows), 'overlapping_pairs_per_endpoint': overlaps,
          'outcomes': {f'{o} {c}'.strip(): n for (o, c), n in sorted(outcomes.items())}}
if len(sys.argv) > 3:
    endpoint, phase_b = sys.argv[2], instant(sys.argv[3])
    steps = [(5, 15), (30, 90), (150, 450)]  # D-04: 10 s, 1 min, 5 min, each +/- 50 %
    within, outside, slow, partial, gapped, judged = 0, [], [], 0, 0, []
    by_step = {str(n): {'within': 0, 'outside': 0} for n in (1, 2, 3)}
    for (endpoint_id, delivery, cycle), attempts in by_cycle.items():
        if endpoint_id != endpoint:
            continue
        attempts.sort(key=lambda a: a[2])
        numbers = [a[2] for a in attempts]
        if numbers != list(range(numbers[0], numbers[0] + len(numbers))):
            gapped += 1; continue  # an attempt number is missing between two exported attempts
        if cycle == '0' and numbers[0] != 1:
            partial += 1; continue  # the cycle's first attempts lie before the export window
        for index, ((s1, e1, n1), (s2, _, _)) in enumerate(zip(attempts, attempts[1:])):
            if index >= len(steps) or s2 >= phase_b:
                break
            gap = (s2 - s1).total_seconds(); low, high = steps[index]
            if e1 is None or (e1 - s1).total_seconds() > 1:
                slow.append((delivery, index + 1, round(gap, 1))); continue  # the step counts from the failure, not the start
            inside = low <= gap <= high
            by_step[str(index + 1)]['within' if inside else 'outside'] += 1
            judged.append((delivery, cycle, n1, index + 1, s1, s2, inside, gap))
            if inside: within += 1
            else: outside.append((delivery, index + 1, round(gap, 1)))
    result.update(d04_phase_b_start=sys.argv[3], d04_gaps_within=within, d04_gaps_outside=outside[:20],
                  d04_gaps_outside_count=len(outside), d04_gaps_by_step=by_step, d04_gaps_excluded_slow_attempt=slow[:20],
                  d04_gaps_excluded_slow_attempt_count=len(slow), d04_cycles_skipped_partial=partial,
                  d04_cycles_skipped_numbering_gap=gapped)
    if len(sys.argv) > 6:
        phase_a, log_path, limit = instant(sys.argv[4]), sys.argv[5], int(sys.argv[6])
        if rows and 'project_id' not in rows[0]:
            print('gd-attempts.py: the C5a records need the project_id column of export_window (section 3)', file=sys.stderr); sys.exit(2)
        projects = {row['project_id'] for row in rows if row['endpoint_id'] == endpoint}
        if len(projects) != 1:
            print(f'gd-attempts.py: endpoint {endpoint} has {len(projects)} projects in the export, not 1', file=sys.stderr); sys.exit(2)
        project = projects.pop()
        def phase(row): return phase_a <= instant(row['started_at']) < phase_b
        endpoint_starts = sorted(instant(r['started_at']).timestamp() for r in rows if r['endpoint_id'] == endpoint and phase(r))
        project_starts = sorted(instant(r['started_at']).timestamp() for r in rows if r['project_id'] == project and phase(r))
        lease_expired = sum(1 for r in rows if r['project_id'] == project and phase(r) and r['error_code'] == 'LEASE_EXPIRED')
        def per_second(starts): return Counter(math.floor(t) for t in starts)
        def between(lo, hi): return bisect_left(project_starts, hi) - bisect_left(project_starts, lo)  # project starts in [lo, hi)
        window, j = 0, 0  # the most starts of the project in any interval [t, t + 1 s)
        for i, t in enumerate(project_starts):
            while project_starts[j] <= t - 1: j += 1
            window = max(window, i - j + 1)
        due, first_line = {}, None  # due: (delivery, cycle, attempt) -> nextAttemptAt of that attempt's finish line
        for line in open(log_path, encoding='utf-8', errors='replace'):
            try: r = json.loads(line)
            except ValueError: continue
            if not isinstance(r, dict): continue
            if first_line is None and r.get('@timestamp'): first_line = str(r['@timestamp'])
            if r.get('message') == 'Delivery attempt finished' and r.get('nextAttemptAt'):
                due[(str(r.get('deliveryId')), str(r.get('cycle')), str(r.get('attempt')))] = instant(str(r['nextAttemptAt']))
        lateness, unknown, early, attributed, classes = [], 0, 0, [], Counter()
        for delivery, cycle, n1, step, s1, s2, inside, gap in judged:
            at = due.get((delivery, cycle, str(n1)))
            late = (s2 - at).total_seconds() if at else None
            if late is None: unknown += 1
            else: lateness.append(late)
            if late is not None and late < -0.001: early += 1  # started before its due time: counted even inside the band
            if inside and not (late is not None and late < -0.001): continue
            low, high = steps[step - 1]; trailing = average = None
            if late is None:
                kind = 'due_unknown'
            elif late < -0.001:
                kind = 'early'
            elif not low <= (at - s1).total_seconds() <= high:
                kind = 'schedule'  # the logged due time itself lies outside the step's band
            else:  # due within the band, the start so late that the gap left it
                trailing = between(s2.timestamp() - 1, s2.timestamp())
                average = between(at.timestamp(), s2.timestamp()) / late if late > 0 else 0.0
                kind = 'start_rate' if trailing >= limit - 2 and average >= 0.8 * limit else 'other'
            classes[kind] += 1
            attributed.append({'delivery': delivery, 'step': step, 'gap_seconds': round(gap, 3),
                               'lateness_seconds': None if late is None else round(late, 3),
                               'project_starts_last_second': trailing,
                               'project_starts_per_second_while_due': None if average is None else round(average, 2), 'class': kind})
        endpoint_seconds, project_seconds = per_second(endpoint_starts), per_second(project_starts)
        counted = len(attributed) - classes['start_rate']
        excused = classes['start_rate'] + len(slow)
        ceiling = (len(judged) + len(slow)) // 100
        floors = {'1': 2000, '2': 1800, '3': 600}
        thin = [n for n, floor in floors.items() if by_step[n]['within'] + by_step[n]['outside'] < floor]
        log_late = first_line is None or instant(first_line) > phase_a + timedelta(seconds=5)
        if counted or lease_expired or gapped:
            verdict = 'FAIL'
        elif len(project_starts) != len(endpoint_starts) or thin or unknown or log_late or excused > ceiling:
            verdict = 'NOT MET'
        else:
            verdict = 'PASS if V1 and V3 hold'
        result['c5a'] = {
            'phase_a_start': sys.argv[4], 'phase_b_start': sys.argv[3], 'start_limit': limit, 'project_id': project,
            'endpoint_starts': len(endpoint_starts), 'project_starts': len(project_starts),
            'other_endpoint_starts_of_project': len(project_starts) - len(endpoint_starts),
            'lease_expired_attempts_of_project': lease_expired,
            'endpoint_max_starts_in_one_utc_second': max(endpoint_seconds.values(), default=0),
            'project_max_starts_in_one_utc_second': max(project_seconds.values(), default=0),
            'project_utc_seconds_at_or_above_limit': sum(1 for n in project_seconds.values() if n >= limit),
            'project_max_starts_in_any_one_second_window': window,
            'log_first_timestamp': first_line, 'd04_gaps_with_due_time': len(lateness), 'd04_gaps_without_due_time': unknown,
            'lateness_seconds_min': min(lateness, default=None), 'lateness_seconds_p50': rank(lateness, 50),
            'lateness_seconds_p99': rank(lateness, 99), 'lateness_seconds_max': max(lateness, default=None),
            'lateness_over_1s': sum(1 for x in lateness if x > 1), 'early_starts': early,
            'outside_attribution': {k: classes[k] for k in ('schedule', 'early', 'start_rate', 'other', 'due_unknown')},
            'counted_outside': counted, 'excused_start_rate': classes['start_rate'], 'excluded_slow_attempt': len(slow),
            'excused_and_excluded': excused, 'excused_ceiling': ceiling, 'steps_below_floor': thin,
            'verdict_from_export': verdict, 'outside': attributed[:50], 'outside_listed': min(len(attributed), 50)}
print(json.dumps(result, indent=2))
PY
```

Exports for the analysis (host, root), with `<since>` the UTC start of the window and the optional
`<until>` its end (events created and attempts started before it; without it the window stays open):

```bash
export_window() {  # export_window <label> <since UTC> [<until UTC>]: events created, attempts started, in [since, until)
  local until_events="" until_attempts=""
  if [ -n "${3:-}" ]; then until_events=" AND e.created_at < '$3'"; until_attempts=" AND a.started_at < '$3'"; fi
  psql_app -c "\copy (SELECT d.id AS delivery_id, d.project_id, d.endpoint_id, d.status, d.last_error_code, to_char(e.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') AS event_created_at FROM deliveries d JOIN events e ON e.project_id = d.project_id AND e.id = d.event_id WHERE e.created_at >= '$2'$until_events) TO STDOUT WITH CSV HEADER" > "$GD_DIR/deliveries-$1.csv"
  psql_app -c "\copy (SELECT a.delivery_id, d.endpoint_id, a.attempt_number, a.cycle_number, to_char(a.started_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') AS started_at, to_char(a.completed_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') AS completed_at, a.outcome, a.error_code, a.http_status, a.project_id FROM delivery_attempts a JOIN deliveries d ON d.project_id = a.project_id AND d.id = a.delivery_id WHERE a.started_at >= '$2'$until_attempts) TO STDOUT WITH CSV HEADER" > "$GD_DIR/attempts-$1.csv"
  wc -l "$GD_DIR/deliveries-$1.csv" "$GD_DIR/attempts-$1.csv"
}
```

The attempts export's last column, `project_id` (added for game day 3), lets `gd-attempts.py` count
a project's attempt starts (C5a); the columns before it are game day 2's.

Before any ledger check, wait until no delivery of the window is still on its way, bounded (host,
root; `<timeout>` in seconds, per exercise):

```bash
wait_terminal() {  # wait_terminal <since UTC> <timeout seconds>; returns 1 on timeout
  local deadline=$(( $(date +%s) + $2 )) open
  while :; do
    open=$(psql_app -c "SELECT count(*) FROM deliveries d JOIN events e ON e.project_id = d.project_id AND e.id = d.event_id WHERE e.created_at >= '$1' AND d.status NOT IN ('DELIVERED', 'DEAD_LETTERED', 'CANCELLED')")
    echo "$(date -u +%Y-%m-%dT%H:%M:%SZ) non-terminal=$open"
    if [ "$open" = 0 ]; then return 0; fi
    if [ "$(date +%s)" -ge "$deadline" ]; then
      echo "wait_terminal: timeout after $2 s, $open deliveries not terminal"
      psql_app -c "SELECT d.status, d.endpoint_id, count(*) FROM deliveries d JOIN events e ON e.project_id = d.project_id AND e.id = d.event_id WHERE e.created_at >= '$1' AND d.status NOT IN ('DELIVERED', 'DEAD_LETTERED', 'CANCELLED') GROUP BY 1, 2"
      return 1
    fi
    sleep 15
  done
}
```

A timeout does not skip the ledger check: export and analyse what is there, and record the
non-terminal count and the status breakdown the function printed. In GD-1 and GD-2, where every
event answered `202` must be delivered, the ledger check is then a **FAIL**; in GD-3, where the plan
asks only to record what remains after 50 minutes, it is a deviation (section 10). Without the wait,
deliveries still in a retry step would count as `missing`.

Move an export to the receiver for the ledger analysis, from the workstation (the CSV holds
identifiers and times only):
`ssh hr-staging "sudo cat $GD_DIR/deliveries-<label>.csv" | ssh hr-staging-receiver "sudo tee /var/lib/hr-gameday/<date>/deliveries-<label>.csv >/dev/null"`,
then on the receiver: `python3 "$GDR/gd-ledger.py" /run/hr-gameday "$GDR/deliveries-<label>.csv" <since> <until>`.

## 4. Measurements

| Measure | Definition | Source |
|---|---|---|
| T0 | UTC time of the injection command, announced by the conductor (`date -u +%Y-%m-%dT%H:%M:%SZ` right before it) | timeline |
| TTD | from T0 to the first Prometheus evaluation at which the rule's condition is true (C2): Prometheus's `activeAt` minus T0 | `alerts.log` (`activeAt`); cross-check `gd-prom.py tta` (`ttd_seconds`) |
| TTA | from condition-true to the first evaluation at which the alert is `firing` (C2): Alertmanager's `startsAt` minus Prometheus's `activeAt`; criterion 2 compares it with `for` plus 30 s; the reset is the first `alerts.log` line without the alert | `alerts.log` (`activeAt`, `startsAt`, `updatedAt`, receiver); cross-check `gd-prom.py tta` |
| First visible change | the first sampler line after T0 whose health or metric shows the fault (resolution 5 s); supporting evidence, not TTD | `sampler.log` |
| TTR | from the recovery command until the exercise's steady state holds (stated per exercise) | Prometheus, sampler, SQL |
| Drain (criterion 1) | C1: `gd-prom.py steady` over the baseline gives the hold level, then `gd-prom.py drain` with it, and once more with `S` for the record | Prometheus |
| RTO | GD-4: from `T_stop` (Caddy, the dashboard and the backend stopped) to `T_ready`, readiness `200` and `deploy.sh`'s smoke passed. The restore report's `rto_seconds` ends at the full backup (`rto_ends_at` `full_backup`, because `--no-start` is mandatory with fan-out), so the RTO adds the reconciliation and `deploy.sh`'s time to readiness | timeline (GD-4 steps 5 and 8), report |
| RPO | GD-4: the number of events committed before the destruction and absent after the restore, and the time from the restore point to the destruction | SQL |
| Duplicates | per endpoint, receiver requests on `/hook/ok` for a delivery beyond its first | `gd-ledger.py` |
| End-to-end latency | first `/hook/ok` receipt of a delivery (receiver clock) minus its event's `created_at` (database clock); both VMs keep Azure's host time through chrony (record `chronyc tracking`, "System time", on both) | `gd-ledger.py` |
| Overlap | pairs of attempts to one endpoint whose time spans overlap (`started_at` before the previous attempt's `completed_at`), from the database's attempt rows, which carry both times; cross-checked against the ledger | `gd-attempts.py` |
| CPU credits | `CPU Credits Remaining` of `hr-staging` every 5 minutes | `az monitor metrics list` (staging-deployment.md, section 4) |

Record both clocks' offsets at the start of each session:
`ssh hr-staging chronyc tracking | grep -E 'System time|Leap'` and the same for `hr-staging-receiver`.

## 5. Global stop conditions

Stop the running exercise, restore the receiver to `ok`, let the backlog drain and record the reason
when any of these holds:

- a command would act on any resource outside `hookrelay-staging`;
- `free -m` `available` on the application host below 512 MiB for two samples, or any container
  `OOMKilled` (`oom`, section 3);
- `CPU Credits Remaining` of `hr-staging` below 30 (decision P3): pause with the receiver `ok` and
  no load until it is back above 90 (at the 48 credits banked per idle hour that takes 75 minutes
  or more, so plan the day with margin), and record the pause and both credit readings;
- the receiver host's `available` below 150 MiB, or a generator killed by the slice's cap;
- the data disk above 80 % (`df -h /srv/hookrelay-data`);
- any secret, signing-secret or API-key value appears in an output that is about to be copied;
- an unexplained container restart (`RestartCount` above 0) outside an injection that causes one.

With a delegated conductor (P11), each of these stops the exercise and is recorded in the stop log.
Only two have a rule for going on, and neither applies during a destructive step: the credit pause
(RS-1) and a generator killed by the slice's cap (RS-2). Every other condition holds the run until the maintainer instructs in writing (section 1,
[Delegated conductor](#delegated-conductor-p11), item 2).

## 6. Order of the day and baseline

Preconditions of every exercise (the plan's): backlog at its steady state, no alert `firing` besides
the always-firing `HookRelayAlertingHeartbeat` (`alerts.log`) and the one exception below, at least 10 minutes since the
previous exercise ended, receiver `ok` for every endpoint, the previous exercise's timeline closed
in the evidence. The order below differs from the plan's GD-1 to GD-7 sequence (GD-1a added, the
identity scenarios before GD-4, the GD-5 synthetic triggers after GD-7): that is a recorded plan
deviation (template, section 7).

**The one exception (PD-8, 2026-12-28).** `HookRelayDeadLetterAge` may be `firing` when every dead letter
older than one day was created before this run. Host, before **each** exercise, because the old rows hide a
new one from the alert (`<start of the run>` is the UTC start of slot 1 of the first session):

```bash
psql_app -c "SELECT count(*) FILTER (WHERE created_at < '<start of the run>'), count(*) FILTER (WHERE created_at >= '<start of the run>') FROM deliveries WHERE status = 'DEAD_LETTERED' AND terminal_at < now() - interval '1 day'"
```

The first number is recorded once; the second must be `0`. If it is not, the exception does not apply and
the exercise does not start. Every other alert still stops the start of an exercise. The old rows are not
deleted by SQL.

| Slot | Exercise | Length (about) |
|---|---|---|
| 1 | setup, `verify-egress.sh`, acceptance check (if not done this session) | 45 min |
| 2 | baseline | 30 min |
| 3 | GD-1a calibration (diagnostic, section 12), then GD-1 | 15 + 35 min |
| 4 | GD-2 | 25 min |
| 5 | GD-3 | 25 min + drain (up to 50 min) |
| 6 | S-A1, S-A2, S-A3, S-A4, S-A5 | 90 min |
| 7 | GD-4 with G-A1 (the maintainer's written authorisation recorded first: GD-4, G4-5) | 80 min |
| 8 | GD-6 runbooks (stuck leases, DLQ growth after 30 quiet minutes, master-key rotation, rollback and roll-forward; G-A2 if not done at provisioning, G-A3) | 150 min |
| 9 | GD-7, then the GD-5 synthetic triggers | 60 min |
| 10 | G-A4 summary, evidence, cleanup | 30 min |

A day is about 10 hours plus credit pauses; split it after slot 5 or slot 7. For game day 4 the
maintainer decided on 2026-12-29 to run it as one session without a split, if it starts early enough on its
UTC day; if it runs late, this split applies again. No exercise, order, length or criterion changes. A session that starts
from a deallocated VM begins with the unlock; `HookRelayHostLocked` cannot fire live there, because
no node exporter runs to scrape the host state (ADR-040; section 9). G-A4 runs throughout
(`resources.log`).

**Emails per UTC day.** Staging's backend sends at most 20 emails per UTC day (`HOOKRELAY_EMAIL_BUDGET_DAILY`), and
the game day's own actions cause notices to the test users. Counted from the code (`SecurityMail`, one owner per
organization), not measured:

| Action | Emails |
|---|---|
| the re-keying at the start of a session after a deallocation: 4 keys revoked, 4 created, 5 endpoint secrets rotated | 13 |
| precondition 3, step 5: invitation, joined, removed (two) | 4 |
| S-A4: invitation, joined, role changed (two), removed (two) | 6 |
| S-A5: organization deactivated | 1 |
| the cleanup after the last session: three deactivations, two account deletions | up to 5 |

Each further active key of a tenant costs one more email, because `rekey` revokes them all. The load trial of
2026-12-29 left two keys too many, one each on `gd-tenant-a` and `gd-tenant-b` (`R9.2-LT2-REKEY-RACE`): with them the
re-keying would cost 15. The maintainer revoked both on 2026-12-29
by 12:38:25Z; each of the four active organizations then had exactly one active key, so 13 applies.

Consequences: **a second re-keying on the same UTC day goes over 20**, whether it belongs to the load trial or to
the game day. A re-keying with S-A4 and S-A5 on the same day uses exactly 20, and the cleanup would come on top.
Emails over the limit wait until 00:00 UTC and then count against the new day's 20; one that is still waiting 23
hours after it was queued, for example because the VMs were deallocated, fails (`EXPIRED`) and is not sent. An invitation goes out after all waiting notices
about keys and roles, so S-A4 and precondition 3 cannot get theirs in time once the limit is reached. With
emails waiting and no budget left, `HookRelayEmailQuotaOrBudgetExhausted` (warning) fires after 10 minutes, later
also `HookRelayEmailQueueAgeWarning` and `HookRelayEmailQueueAgeCritical`, and
an exercise does not start while one of them is `firing` (above). `hookrelay_email_budget_daily_remaining` shows what is
left.

**Baseline (30 minutes).** Receiver: `gen a $half 1800 baseline & gen b $half 1800 baseline & wait`; at
its end `systemctl show hr-gameday.slice --property=MemoryPeak` and `docker stats --no-stream`.
Host, at the end:

```bash
psql_app -c "SELECT status, count(*) FROM outbox_messages GROUP BY 1 ORDER BY 1"
psql_app -c "SELECT status, last_error_code, count(*) FROM deliveries GROUP BY 1, 2 ORDER BY 1, 2"
psql_app -c "SELECT error_code, outcome, count(*) FROM delivery_attempts GROUP BY 1, 2 ORDER BY 1, 2"
psql_app -c "SELECT count(*) FROM delivery_attempts WHERE error_code = 'LEASE_EXPIRED' AND started_at >= '<baseline start UTC>'"
psql_app -c "SELECT count(*) FROM deliveries WHERE status = 'DEAD_LETTERED' AND terminal_at >= '<baseline start UTC>'"
compose exec -T rabbitmq rabbitmqctl list_queues name messages </dev/null
export_window baseline <baseline start UTC>
```

The first three queries count the whole database, the rows of game day 3 and of the load trials included;
the two with the start time are the baseline's `LEASE_EXPIRED` and dead letters.

Workstation: `python3 "$GD_LOCAL/gd-prom.py" steady <baseline start> <baseline end>` gives C1's
`S`, `H` and `hold_level` (record all three with the queries it printed, before GD-1). If precondition 11
ended with "not computable", the hold level is `S`, whatever the helper prints as `hold_level`. If it prints no
`hold_level`, there is no baseline and GD-1 does not start.

Record: the generator histograms (all `202`), the ledger analysis per endpoint (p50 and p99
end-to-end latency, missing 0, duplicates 0, invalid signatures 0), `S`, `H` and the hold level, `LEASE_EXPIRED` 0, dead
letters 0, CPU and memory from `resources.log`, the slice's peak memory, and CPU credits. Every
later relative criterion uses these numbers.

## 7. Exercises GD-1 to GD-7

Each exercise: preconditions (section 6), injection, observations, recovery, measurements, stop
conditions, evidence, cleanup. Commands run on the host as root unless marked.

### GD-1 Broker outage (15 minutes) — runbooks broker-outage, outbox-backlog, incident-response

**GD-1a calibration (diagnostic only, P3).** The B5 method of
[capacity/README.md](../capacity/README.md#b5-broker-outage-recovery-drill) at the fixed rate:
receiver `gen a $half 600 gd1a & gen b $half 600 gd1a &`; after 2 minutes `compose stop rabbitmq`, 180 s
later `compose start rabbitmq`; from Prometheus (`sum(hookrelay_outbox_backlog)`), the peak backlog,
the time from the start until the backlog is back at the hold level, and the gross drain rate
`d_staging = (peak - hold level) / drain time + r`. It does not decide criterion 1; section 12 says why it
matters for reading a failure.

**Controller (R9.2-D7).** The operator's stop on the first missed `202` is scripted: `gd_pair`
starts both tenants' generators with `--fail-fast` and waits for the first to end. A generator that
receives anything other than `202`, or whose request fails without an answer, stops scheduling,
prints one line `ingest_load: STOP (--fail-fast) seq=<n> startedAt=<UTC> class=<http_NNN or error
class> tenant=<t>` and exits with 3; `gd_pair` then stops the other tenant's generator (SIGTERM
through its scope: it finishes the requests in flight, records them and exits with 143) and prints
its own `STOP` line. Receiver, root, defined once per session after `gen`:

```bash
gd_pair() {  # gd_pair <events per second per tenant> <seconds> <label>: tenants a and b with --fail-fast; the first non-202 stops both
  local t pid_a pid_b first rc first_tenant other pid_other rc_other tries
  for t in a b; do  # both labels free before either generator starts
    if [ -e "$GDR/gen-$3-$t.json" ] || [ -e "$GDR/gen-$3-$t.requests.jsonl" ]; then
      echo "gd_pair: $GDR/gen-$3-$t.* exists; a repeated run takes a new label" >&2; return 2
    fi
  done
  GD_FAIL_FAST=1 gen a "$1" "$2" "$3" & pid_a=$!
  GD_FAIL_FAST=1 gen b "$1" "$2" "$3" & pid_b=$!
  wait -n -p first "$pid_a" "$pid_b"; rc=$?
  if [ "$first" = "$pid_a" ]; then first_tenant=a other=b pid_other=$pid_b; else first_tenant=b other=a pid_other=$pid_a; fi
  if [ "$rc" -ne 0 ]; then
    echo "$(date -u +%Y-%m-%dT%H:%M:%SZ) gd_pair $3: STOP: tenant $first_tenant's generator exited $rc; stopping tenant $other"
    tries=0  # its scope may still be registering: retry until the signal is delivered or the generator is gone
    until systemctl kill --signal=SIGTERM "hr-gen-$3-$other.scope" 2>/dev/null; do
      kill -0 "$pid_other" 2>/dev/null || break
      tries=$((tries + 1))
      if [ "$tries" -ge 50 ]; then echo "gd_pair $3: could not signal tenant $other; stop it: systemctl kill --signal=SIGTERM hr-gen-$3-$other.scope" >&2; break; fi
      sleep 0.1
    done
  fi
  wait "$pid_other"; rc_other=$?
  echo "$(date -u +%Y-%m-%dT%H:%M:%SZ) gd_pair $3: tenant $first_tenant exit $rc, tenant $other exit $rc_other (0 complete, 3 stopped on a non-202, 143 stopped by gd_pair)"
  [ "$rc" -eq 0 ] && [ "$rc_other" -eq 0 ]
}
```

Ctrl-C ends `gd_pair` but not the generators, which run in their own scopes; to stop both by hand:
`systemctl kill --signal=SIGTERM 'hr-gen-<label>-*.scope'` (each finishes its requests in flight and
writes its report as `interrupted`).

**Offline rehearsal of the stop path** (before GD-1, in slot 1 or the session before; no request
leaves the receiver): a loopback stub answers `202`, and `503` to its 101st request, and `gd_pair`
runs against it under the label `rehearsal`:

```bash
cat > "$GDR/gd-stub.py" <<'PY'
"""Loopback stub of POST /v1/events for the GD-1 stop-path rehearsal (staging-game-day.md, GD-1).
usage: python3 gd-stub.py <port> <request number answered 503>"""
import http.server, sys, threading
port, fail_at, lock, seen = int(sys.argv[1]), int(sys.argv[2]), threading.Lock(), [0]
class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    def do_POST(self):
        self.rfile.read(int(self.headers.get('Content-Length', '0')))
        with lock:
            seen[0] += 1; status = 503 if seen[0] == fail_at else 202
        self.send_response(status); self.send_header('Content-Length', '2'); self.end_headers(); self.wfile.write(b'{}')
    def log_message(self, *arguments): pass
http.server.ThreadingHTTPServer(('127.0.0.1', port), Handler).serve_forever()
PY
python3 "$GDR/gd-stub.py" 18080 101 & stub=$!
(for try in $(seq 50); do (exec 3<>/dev/tcp/127.0.0.1/18080) 2>/dev/null && break; sleep 0.1; done)  # the stub listens
GD_BASE=http://127.0.0.1:18080 gd_pair 5 60 rehearsal; echo "gd_pair exit $?"
kill "$stub"
for t in a b; do
  histogram "$GDR/gen-rehearsal-$t.json"; dispositions "$GDR/gen-rehearsal-$t.requests.jsonl"
  grep -c -F -f "/run/hr-gameday/key-$t" "$GDR/gen-rehearsal-$t.json" "$GDR/gen-rehearsal-$t.requests.jsonl"
done
```

Expected within about 10 s: one `STOP (--fail-fast)` line with `class=http_503`, the `gd_pair`
`STOP` line, `gd_pair exit 1` with the exit codes 3 and 143; the stopped tenant's `histogram` shows
`stopped` and one `503`, the other's `interrupted` and only `202`; `dispositions` lists the one
`503`; the key check prints `:0` for all four files (the key file is the pattern, so the key itself
is never typed or printed). Anything else is a defect of the harness: GD-1 does not start. Record
the lines; the rehearsal files keep the label `rehearsal`.

**Injection.** Receiver, its own session: `gd_pair $half 2100 gd1` (35 minutes). After 2 minutes of
steady state, T0 and `compose stop rabbitmq`; after 15 minutes, T1 and `compose start rabbitmq`.

**Observe** (expected per the plan):

- generator: only `202` during the outage (criterion 1); a `STOP` line is the stop condition below;
- sampler: `readiness=200` and `liveness=200` throughout; `hookrelay_broker_connected 0`;
  `hookrelay_outbox_backlog` grows by about `L` rows per second and
  `hookrelay_outbox_oldest_unpublished_age_seconds` linearly;
- backend log: bounded publisher WARNs and no ERROR line (record the three numbers). Since
  R9.2-D9 the fan-out listener logs an acknowledgement that the broker stop cut off as one WARN,
  `Fan-out could not settle a message with the broker` (the message is left unacknowledged for
  redelivery), per message in flight, not at ERROR:

  ```bash
  compose logs --since 20m backend | grep -c '"log":{"level":"ERROR"'
  compose logs --since 20m backend | grep -c 'Outbox row not published'
  compose logs --since 20m backend | grep -c 'Fan-out could not settle a message with the broker'
  ```

- alerts: `HookRelayBrokerDisconnected` (`for` 2m), `HookRelayOutboxBacklogAgeWarning` (age above
  120 s for 5m: condition true about 2 minutes after T0, firing about 7 minutes after T0),
  `HookRelayOutboxPublishFailureRatio` (10m, about 10.5 minutes after T0); in Alertmanager both
  outbox alerts are `suppressed` by `HookRelayBrokerDisconnected`, which pages.
  `HookRelayOutboxBacklogAgeCritical` needs the age above 900 s for 5 minutes, about 20 minutes of
  outage: it does **not** fire in a 15-minute outage and is covered by `promtool` (section 9).
- after T1 (R9.2-D5): fan-out creates the outage's deliveries at once, and one attempt in flight per
  endpoint with the project start rate drains them over minutes, so `HookRelayDispatchLagWarning`
  may ticket while `max(hookrelay_delivery_due)` falls. `HookRelayDispatchLagCritical` does not page
  while that backlog drains. If it pages, record `max(hookrelay_delivery_due)` and
  `max(hookrelay_delivery_due_oldest_age_seconds)` over the window and the page's `alert_times`
  line: active before T1, or after T1 while the due backlog was still falling, is a defect (a
  delivery stuck before T1, or a broken exclusion), unless the broker disconnected again during
  the drain for two scrapes or more (visible in `sampler.log`), which pages about 5 minutes later by
  design; the drain stopped is a dispatch defect; the drain still above 300 s 30 minutes after T1
  (a page about T1 + 35 minutes) is the rule's documented limit, recorded with the drain's
  duration. On 2026-12-13 the page's time was not
  captured; the analysis behind R9.2-D5 expects it after T1, and this run's `alert_times` lines
  confirm or refute that.

**Alertmanager times for criterion 2 (C2).** The host session that runs `alerts_poll` keeps
`alerts.log`; in addition, the operator captures each alert's start explicitly with the `prom` and
`am` helpers, one line per alert (`activeAt` from Prometheus; `startsAt`, `updatedAt` and the
receivers from Alertmanager; and TTA). Host, root:

```bash
alert_times() {  # alert_times <alertname>...: Prometheus's state and activeAt, Alertmanager's state, startsAt, updatedAt, receivers, and TTA
  local p a
  p=$(prom /api/v1/alerts) && a=$(am /api/v2/alerts) || { echo "$(date -u +%Y-%m-%dT%H:%M:%SZ) alert_times: unreadable"; return 1; }
  python3 -c '
import json, re, sys
from datetime import datetime
def at(text): return datetime.fromisoformat(re.sub(r"(\.\d{6})\d+", r"\1", text).replace("Z", "+00:00"))
prometheus = {x["labels"]["alertname"]: x for x in json.loads(sys.argv[2])["data"]["alerts"]}
alertmanager = {x["labels"]["alertname"]: x for x in json.loads(sys.argv[3])}
for name in sys.argv[4:]:
    p, a = prometheus.get(name), alertmanager.get(name)
    line = [sys.argv[1], name, "prometheus=" + (p["state"] + " activeAt=" + p["activeAt"] if p else "absent"),
            "alertmanager=" + (a["status"]["state"] + " startsAt=" + a["startsAt"] + " updatedAt=" + a["updatedAt"]
                               + " receivers=" + ",".join(r["name"] for r in a["receivers"]) if a else "absent")]
    if p and a: line.append("tta_seconds=%d" % round((at(a["startsAt"]) - at(p["activeAt"])).total_seconds()))
    print(" ".join(line))' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$p" "$a" "$@"
}
GD1_ALERTS="HookRelayBrokerDisconnected HookRelayOutboxBacklogAgeWarning HookRelayOutboxPublishFailureRatio HookRelayDispatchLagWarning HookRelayDispatchLagCritical"
alert_times $GD1_ALERTS | tee -a "$GD_DIR/alert-times.log"
```

Run the last line at T0 + 3 minutes, T0 + 8 minutes, T0 + 12 minutes, T1 + 5 minutes and once the
drain is over: the first line on which an alert is `firing` in Prometheus and `active` or
`suppressed` in Alertmanager gives its `startsAt`, and the first on which it is `absent` from both
gives the reset.

**Recovery and measurements.** Workstation, after the drain (C1, C2):

```bash
python3 "$GD_LOCAL/gd-prom.py" drain <T0> <T1> <hold level> <L>     # criterion 1; the level recorded with the baseline
python3 "$GD_LOCAL/gd-prom.py" drain <T0> <T1> <S> <L>              # for the record only
for a in HookRelayBrokerDisconnected HookRelayOutboxBacklogAgeWarning HookRelayOutboxPublishFailureRatio; do python3 "$GD_LOCAL/gd-prom.py" tta "$a" <T0>; done
```

`within_bound` true with the hold level is criterion 1's drain part (the rate is the measured ingest rate:
use the generators' achieved rates if they differ from `L`). Criterion 2, for each of the three: from
`alert-times.log` (and `alerts.log`), TTD (`activeAt` minus T0) recorded and TTA (Alertmanager's
`startsAt` minus Prometheus's `activeAt`, `tta_seconds`) at most the rule's `for` plus 30 s, routed
to its receiver, and a line after the recovery on which the alert is gone; `gd-prom.py tta` agrees
within one evaluation (15 s), or the difference is recorded. Receiver, once `gd_pair` returned, the
dispositions of both generators for criterion 1, quoted in the evidence:

```bash
for t in a b; do histogram "$GDR/gen-gd1-$t.json"; dispositions "$GDR/gen-gd1-$t.requests.jsonl"; done
```

Then, on the host:

```bash
wait_terminal "<T0 minus 2 minutes>" 900
psql_app -c "SELECT count(*) FROM outbox_messages WHERE status <> 'PUBLISHED'"
psql_app -c "SELECT count(*) FROM events e WHERE NOT EXISTS (SELECT 1 FROM event_fanouts f WHERE f.project_id = e.project_id AND f.event_id = e.id)"
export_window gd1 <T0 minus 2 minutes>
```

Expected `wait_terminal` to return within 15 minutes, then `0` and `0`. Ledger analysis for the window: `missing` 0 for `a1` and `b1` (every event in
the ledger), duplicates counted. TTR = from T1 to `drained_at`.

**Runbooks.** The operator follows [broker-outage.md](../runbooks/broker-outage.md) from its Trigger
(at T0 + 2 minutes) and [outbox-backlog.md](../runbooks/outbox-backlog.md) once the backlog alert
fires, without acting beyond what the runbook's Actions say for a broker that is down on purpose
(the conductor states "the broker is stopped deliberately; do not restart it before T1"); the
conductor declares and runs the incident of [incident-response.md](../runbooks/incident-response.md)
for this exercise. Deviations go to the log.

**Stop conditions.** A `STOP` line of `gd_pair` (any non-`202` response or request error: FAIL of
criterion 1). Then start the broker at once if it is stopped (record the time as T1), leave the
generators' files as they are (`gd_pair` has stopped both generators) and record `dispositions` of
both: the stopped request's record is the evidence of what the client saw. GD-1 is not repeated in this
run. The commands above (`wait_terminal`, the export and the ledger check) still run; RS-16 (section 1)
says when GD-2 may then start without a written instruction. Readiness not `200`.

### GD-2 Database outage (5 minutes) — runbook database-outage

**Before T0** (host): the broker DLQ depth and the Flyway history:

```bash
compose exec -T rabbitmq rabbitmqctl list_queues name messages </dev/null
psql_app -c "SELECT max(installed_rank), count(*) FROM flyway_schema_history"
```

**Injection and contract sampling.** Receiver: `gen a $half 1200 gd2 & gen b $half 1200 gd2 &`. After 2
minutes, on the host:

```bash
T0=$(date -u +%Y-%m-%dT%H:%M:%SZ); T1_EPOCH=$(( $(date +%s) + 300 )); echo "T0=$T0 edge sampler end=$(( T1_EPOCH - 5 ))"
compose stop postgres
# the backend listener directly, from inside the dashboard container (the only edge peer besides Caddy
# that the host policy lets open backend:8080); four workers, each sample timestamped, all ending at T1
export HR_GD_KEY="$(cat /run/hookrelay/gameday/key-a)" HR_GD_UNTIL_MS=$(( (T1_EPOCH - 5) * 1000 ))
compose exec -T -e HR_GD_KEY -e HR_GD_UNTIL_MS frontend node -e '
const until = Number(process.env.HR_GD_UNTIL_MS);
const worker = async (w) => {
  for (let i = 0; Date.now() < until; i++) {
    const at = new Date().toISOString(); let sample;
    try {
      const r = await fetch("http://backend:8080/v1/events", { method: "POST", signal: AbortSignal.timeout(5000),
        headers: { "x-api-key": process.env.HR_GD_KEY, "content-type": "application/json" },
        body: JSON.stringify({ eventType: "gd.load", data: { gd2probe: w * 100000 + i } }) });
      const body = await r.text();   // never an exception class name, Java source or stack frame in it
      sample = [r.status, (r.headers.get("content-type") || "-").split(";")[0], r.headers.get("retry-after") ? "retry-after" : "no-retry-after",
        /Exception|\.java|at com\./.test(body) ? "BODY-LEAK" : "body-clean",
        r.status === 503 ? "" : "rid=" + (r.headers.get("x-request-id") || "-")].join(" ").trimEnd();   // C3
    } catch (e) { sample = "error " + ((e.cause && e.cause.code) || e.name); }
    console.log(at, "w" + w, sample);
  }
};
Promise.all([0, 1, 2, 3].map(worker)).then(() => console.log("done"));' </dev/null > "$GD_DIR/gd2-backend-contract.log"
unset HR_GD_KEY HR_GD_UNTIL_MS
sleep $(( T1_EPOCH - $(date +%s) )); T1=$(date -u +%Y-%m-%dT%H:%M:%SZ); echo "T1=$T1"
compose start postgres
awk '$NF != "done" {print $3, $4, $5, $6}' "$GD_DIR/gd2-backend-contract.log" | sort | uniq -c
```

At the same time, the edge sampler on the receiver (four parallel loops, each request bounded by
5 s, ending at the `edge sampler end` epoch the host printed):

```bash
END=<edge sampler end epoch>
edge() { local body="$GDR/gd2-edge-body-w$1"; while [ "$(date +%s)" -lt "$END" ]; do
  at=$(date -u +%Y-%m-%dT%H:%M:%S.%3NZ); : > "$body"
  sample=$(curl -sS -m 5 -o "$body" -D - -H @/run/hr-gameday/hdr-a -H 'Content-Type: application/json' \
    --data '{"eventType":"gd.load","data":{"gd2edge":true}}' https://api.staging.hook-relay.dev/v1/events 2>/dev/null \
    | tr -d '\r' | awk '{l = tolower($0)} l ~ /^http/ {s = $2} l ~ /^content-type:/ {split($2, c, ";")} l ~ /^retry-after:/ {r = "retry-after"} END {print (s ? s : "error"), (c[1] ? c[1] : "-"), (r ? r : "no-retry-after")}')
  if grep -qE 'Exception|\.java|at com\.' "$body"; then leak=BODY-LEAK; else leak=body-clean; fi
  echo "$at w$1 $sample $leak"   # one write per sample, so the four workers' lines never interleave
done; rm -f "$body"; }
for w in 1 2 3 4; do edge "$w" & done > "$GDR/gd2-edge-contract.log"; wait
awk '{print $3, $4, $5, $6}' "$GDR/gd2-edge-contract.log" | sort | uniq -c
```

A request to the backend waits up to the pool's 2-second connection timeout before its `503`, so
each worker yields about one sample per 2 seconds: about 500 samples per path in the 5 minutes,
well above 100. Criterion 3 (P2): at the backend listener, **every** sample `503
application/problem+json retry-after body-clean`, no `500` other than a COMMIT case of C3, which
counts as a conforming sample (a `500` sample ends with its `rid=<X-Request-Id>`, which C3 matches
against the backend log; the generators' and the edge sampler's `500`s are matched by time, as C3
says). A sample with no response at all
(`error <code>`, a refused connection or the 5-second timeout) is a sample that did not meet the
contract: it counts against the 100 %, wherever it falls in the window, and is recorded with its
timestamp, never dropped. `BODY-LEAK` (the body contains `Exception`, `.java` or `at com.`: an
exception class name, a source file or a stack frame) fails the criterion's "never an exception
class name" in any sample. The edge distribution is defect evidence for R9.2-D2
(fixed since v0.4.1 and confirmed in game day 3: Caddy's own `503` is `503 application/problem+json
retry-after` as well, so every edge sample is expected to be that).
During the outage also:

```bash
docker inspect --format '{{.RestartCount}}' "$(compose ps -q backend)"
compose exec -T rabbitmq rabbitmqctl list_queues name messages </dev/null
compose logs --since 10m backend | grep -c '"log":{"level":"ERROR"'
```

Expected: `RestartCount` `0`; the DLQ depth unchanged; the ERROR count is recorded and explained
by `gd2_commit_cases` after T1 (below): from v0.4.1 on, a statement that fails on a terminated
session inside a transaction, whose rollback then fails too, logs Spring's ERROR `Application
exception overridden by rollback exception` and is answered with the database `503` (its request
also logs the WARN `Database unavailable while handling a request` or `... during request
admission`), and a COMMIT case logs two ERROR lines; sampler: `readiness=503` within one 5-second sample of T0,
`liveness=200`, `hikaricp_connections_pending` above 0 and `hikaricp_connections_timeout_total`
growing. `hookrelay_fanout_paused` is recorded as observed (the consumer pauses only when a message
arrives while the database is down; not required). Alerts: `HookRelayDbPoolTimeouts` (no `for`),
`HookRelayDbPoolPending` (`for` 5m: it fires only if pending stays above 0 for the whole outage;
record either way), possibly `HookRelaySchedulerLoopStalled`; for each that fired, TTD and TTA from
`alerts.log` and `gd-prom.py tta` as in GD-1.

**Recovery.** From T1: readiness `200` within 60 s (criterion 4, sampler); 2 minutes after T1:

```bash
psql_app -c "SELECT count(*) FROM deliveries WHERE status = 'IN_PROGRESS' AND lease_expires_at < clock_timestamp() - interval '10 seconds'"
psql_app -c "SELECT count(*) FROM delivery_attempts WHERE error_code = 'LEASE_EXPIRED' AND started_at >= '$T0'"
psql_app -c "SELECT max(installed_rank), count(*) FROM flyway_schema_history"
compose exec -T rabbitmq rabbitmqctl list_queues name messages </dev/null
```

Expected `0` stale rows; the recovered attempts counted (they are re-sent: duplicates in the
ledger); the Flyway line equal to the one before T0; the DLQ depth unchanged.

**COMMIT cases (C3).** In the same shell (it has `T0` and `T1_EPOCH`), the backend log of the
window T0 to T1 plus 60 s is classified; the helper prints the ERROR lines by logger, message (first
80 characters) and `error.type`, then one line per COMMIT case (`requestId`, SQLSTATE and the times of
lines (a), (b) and (c)) and one `OTHER-500` line per `Unexpected exception while handling a request`
that is not a COMMIT case. It never prints an `error.message` or a stack trace:

```bash
gd2_commit_cases() {  # gd2_commit_cases <backend log of the window>
  python3 - "$1" <<'PY'
import collections, json, re, sys
STATES = {"57P01", "57P02", "57P03", "08000", "08001", "08003", "08004", "08006"}
BROKEN = re.compile(r"marked as broken because of SQLSTATE\(([0-9A-Z]{5})\)")
KNOWN = {"org.springframework.transaction.interceptor.TransactionInterceptor", "org.springframework.transaction.support.TransactionTemplate",
         "org.springframework.jdbc.support.JdbcTransactionManager", "com.hookrelay.api.ApiExceptionHandler"}
errors, steps, unavailable, tomcat = collections.Counter(), collections.defaultdict(list), set(), []
for line in open(sys.argv[1], encoding="utf-8", errors="replace"):
    try: r = json.loads(line)
    except ValueError: continue
    if not isinstance(r, dict): continue
    log, error, rid = r.get("log") or {}, r.get("error") or {}, r.get("requestId")
    logger, message, kind = str(log.get("logger")), str(r.get("message", "")), error.get("type")
    if log.get("level") == "ERROR":
        errors[(logger, message[:80] if logger in KNOWN else "-", kind)] += 1
        if logger.startswith("org.apache.catalina"): tomcat.append(r.get("@timestamp"))
    if not rid: continue
    broken = BROKEN.search(message)
    if message.startswith("Database unavailable "): unavailable.add(rid)
    elif logger == "com.zaxxer.hikari.pool.ProxyConnection" and broken and broken.group(1) in STATES:
        steps[rid].append(("a", r.get("@timestamp"), broken.group(1)))
    elif (logger == "org.springframework.jdbc.support.JdbcTransactionManager" and message == "Commit exception overridden by rollback exception"
          and kind == "org.springframework.dao.DataAccessResourceFailureException" and str(error.get("message", "")).startswith("JDBC commit;")):
        steps[rid].append(("b", r.get("@timestamp"), ""))
    elif logger == "com.hookrelay.api.ApiExceptionHandler" and message == "Unexpected exception while handling a request":
        steps[rid].append(("c" if kind == "org.springframework.transaction.TransactionSystemException" else "c:" + str(kind), r.get("@timestamp"), ""))
for (logger, message, kind), n in sorted(errors.items(), key=str): print("ERROR", n, logger, "|", message, "|", kind)
cases = other = 0
for rid, found in steps.items():
    if not any(k.startswith("c") for k, _, _ in found): continue
    kinds = [k for k, _, _ in found]
    if kinds[-3:] == ["a", "b", "c"]:
        cases += 1; print("commit-case", rid, "sqlstate", found[-3][2], "a", found[-3][1], "b", found[-2][1], "c", found[-1][1])
    else:
        other += 1; print("OTHER-500", rid, kinds, found[-1][1])
for at in tomcat: other += 1; print("OTHER-500 tomcat", at)
print("commit cases", cases, "| other 500s", other, "| requests answered 503 (logged unavailability)", len(unavailable))
PY
}
compose logs --no-log-prefix --since "$T0" --until "$(date -u -d "@$(( T1_EPOCH + 60 ))" +%Y-%m-%dT%H:%M:%SZ)" backend > "$GD_DIR/gd2-backend.log"
gd2_commit_cases "$GD_DIR/gd2-backend.log"
grep ' 500 ' "$GD_DIR/gd2-backend-contract.log"
```

On the receiver, once the generators ended, the generators' and the edge sampler's `500`s
(`dispositions` lists only the first 50 records that are not `202`, and GD-2 has thousands of
`503`s):

```bash
for f in "$GDR/gen-gd2-a.requests.jsonl" "$GDR/gen-gd2-b.requests.jsonl"; do
  python3 -c 'import json, sys
for line in open(sys.argv[1], encoding="utf-8"):
    try: r = json.loads(line)
    except ValueError: continue
    if isinstance(r, dict) and r.get("status") == 500: print(sys.argv[1].rsplit("/", 1)[-1], r["seq"], r["startedAt"], r["durationMs"])' "$f"
done
grep -E '^[^ ]+ w[0-9]+ 500 ' "$GDR/gd2-edge-contract.log"
```

Record every line the helper prints, the probe's `500` samples (the `grep` on the host) and the
receiver's `500`s, and match them as C3 says, by `requestId` first. Expected: `OTHER-500` never, and
every `500` matched; anything else fails criterion 3. The raw log stays on the host with the other
raw outputs (section 10).

Once the generators ended:

```bash
wait_terminal "<T0 minus 2 minutes>" 900
export_window gd2 "<T0 minus 2 minutes>"
```

Ledger analysis of the window: every event answered `202` is delivered at least once.

**Runbook.** [database-outage.md](../runbooks/database-outage.md) by the operator from its Trigger.

**Stop conditions.** Any backend restart (FAIL of criterion 3). A `500` at the backend listener does not stop the exercise: C3 classifies it after T1, and one that is not a COMMIT case is a FAIL of criterion 3.

### GD-3 Backlog recovery and tenant isolation (25 minutes) — runbooks delivery-retry-storm, delivery-dlq-growth if triggered

Receiver modes are paths ([staging-receiver README](../../deploy/staging-receiver/README.md#what-runs)),
so switching tenant A's mode is a `PATCH` of its endpoint URL, which also retargets its queued
deliveries (ADR-019). On the receiver:

```bash
cd /run/hr-gameday
mode_a() {  # mode_a ok|http503|slowdrip|hold
  curl -fsS -o /dev/null -w "a1 -> $1 %{http_code}\n" -X PATCH -H @hdr-a -H 'Content-Type: application/json' \
    --data "{\"url\":\"https://receiver.staging.hook-relay.dev/hook/$1?ep=a1\"}" \
    "https://api.staging.hook-relay.dev/v1/endpoints/$(cat endpoint-a1)"
}
gen a 4 600 gd3a & gen b $half 1500 gd3 &
```

Tenant A's phase-a load is 4 events per second (C5a, section 2): its failing endpoint's retries then
stay within the per-project start rate, so phase a judges D-04 and not the start limit. Its phase b
and c load is `L / 2`, from a second generator.

- **Phase a (10 min):** T0, `mode_a http503`. Expected: A's deliveries cycle `IN_PROGRESS` to
  `RETRY_SCHEDULED`; the receiver answers `503` with `Retry-After: 5`, which never raises a delay
  above the jittered step (ADR-018), so the gaps between A's attempts stay within D-04's first
  three steps (10 s, 1 min, 5 min, each within 50 %); B's p99 at most 2x baseline. Pre-registered
  expectation (C5a; it decides nothing): no gap outside, a lateness p99 well under 1 s, and single
  seconds at the start limit.
- **Phase b (5 min):** at T0 plus 600 s, `mode_a slowdrip`, then at once, in the same receiver shell,
  `gen a $half 900 gd3bc &` (A's phase-a generator has just ended). On the host, at phase b's start
  plus 60 s (the last attempt of phase a has ended by then), capture phase a's backend log before
  the day's later lines can rotate it away (C5a, V6):
  `compose logs --no-log-prefix --since "<T0>" --until "<phase b start plus 60 s, UTC>" backend > "$GD_DIR/gd3-backend.log"`.
  Expected: A's attempts end `RETRYABLE_FAILURE` with `TIMEOUT` at the total deadline (10 s by
  default); `hookrelay_delivery_leases_recovered_total` unchanged; B unaffected.
- **Phase c:** `mode_a ok`. Expected: A drains. A's retries are scheduled by D-04, so the drain is
  bounded by the schedule (up to the 30-minute step within 50 % for the oldest deliveries), not by
  capacity: record the time until A's last delivery of the window is `DELIVERED`, and B's p99 during
  it. Stop observing after 50 minutes and record what remains: on the host, at the start of phase c,
  `wait_terminal "<T0>" 3000` is that observation (the time it returns is the drain's end; its
  timeout is the 50 minutes, recorded as described in section 3).

Measurements (host; `<T0>` of phase a), after `wait_terminal` returned:

```bash
export_window gd3 <T0>
python3 "$GD_DIR/gd-attempts.py" "$GD_DIR/attempts-gd3.csv" "<endpoint id of a1>" "<phase b start>" "<T0>" "$GD_DIR/gd3-backend.log" 20
compose ps --status running -q backend | wc -l
docker inspect --format '{{range .Config.Env}}{{index (split . "=") 0}}{{println}}{{end}}' "$(compose ps -q backend)" | grep -iE 'DISPATCHER|DELIVERY_RETRY|DELIVERY\.|^SPRING_APPLICATION_JSON$|^SPRING_CONFIG_|^JAVA_TOOL_OPTIONS$|^JDK_JAVA_OPTIONS$|^JAVA_OPTS$' | sort
docker inspect --format '{{json .Config.Entrypoint}} {{json .Config.Cmd}}' "$(compose ps -q backend)"
psql_app -c "SELECT count(*) FROM delivery_attempts WHERE error_code = 'LEASE_EXPIRED' AND started_at BETWEEN '<phase b start>' AND '<phase b end>'"
psql_app -c "SELECT status, count(*) FROM deliveries d WHERE d.endpoint_id = '<endpoint id of a1>' AND d.created_at >= '<T0>' GROUP BY 1"
```

The `20` is C5a's start limit, `rate-per-project-per-second` (20) times the backend instances (C5a's
V3): the `wc -l` must print `1`; the first `docker inspect` prints key names only, never a value, and
must print exactly `DELIVERY_DISPATCHER_ENABLED` and `HOOKRELAY_DELIVERY_DISPATCHER_INSTANCEID`; the
second prints the image's entrypoint and command (expected, from the backend Dockerfile:
`["java","-XX:MaxRAMPercentage=75.0","-XX:+ExitOnOutOfMemoryError","-jar","/app/app.jar"] null`). The
backend log of phase a, captured in phase b, gives each retry's due time; it stays on the host with
the other raw outputs (section 10). From A's generators, on the receiver (V1):

```bash
for label in gd3a gd3bc; do
  python3 -c 'import json, sys; c = json.load(open(sys.argv[1]))["configuration"]; print(sys.argv[1].rsplit("/", 1)[-1], "rate %g durationSeconds %g" % (c["rate"], c["durationSeconds"]))' "$GDR/gen-$label-a.json"
  histogram "$GDR/gen-$label-a.json"; dispositions "$GDR/gen-$label-a.requests.jsonl"
done
```

Expected for `gd3a`: `rate 4 durationSeconds 600` and at most 2,400 records; for `gd3bc`: the rate
`L / 2` and `durationSeconds 900`.

Criterion 5, as the plan states it (FAIL on any violation), with phase a's part as amended (C5a):
B's p99 (`gd-ledger.py` per phase window, `b1`) at most twice the baseline's in phases a, b and c;
0 `LEASE_EXPIRED` in phase b; every gap of A's attempts within D-04 plus or minus 50 %, judged as C5a
states, in its order: FAIL, then NOT MET, then PASS. `c5a.verdict_from_export` gives the part that
the export decides (`FAIL`, `NOT MET`, or `PASS if V1 and V3 hold`); V1 and V3 come from the
commands above. Record the whole `c5a` object, including `outside_attribution`, the lateness and the
starts per second. The gap check
covers phase a only, the one phase whose receiver answers at once: a gap counts when both attempts
started before phase b, so the slowdrip timeouts of phase b and the drain of phase c (which reaches
the 30-minute step) never enter it. `RetryScheduler` counts a step from the moment it sees the
failure, not from the attempt's start, so a gap whose earlier attempt lasted more than 1 s is left
out of the check and listed in `d04_gaps_excluded_slow_attempt` (record the count and the list; a
`503` from the receiver takes milliseconds, so a long list in phase a is itself a finding to
explain; in C5a these exclusions count against the 1 % ceiling). A cycle whose first attempt
started before the export window is counted in `d04_cycles_skipped_partial`, and a cycle with a
missing attempt number in `d04_cycles_skipped_numbering_gap` (a FAIL of phase a's part, C5a's V5).
Criterion 6:
`overlapping_pairs_per_endpoint` 0 for every endpoint. Alerts: `HookRelayDispatchLagWarning` if its
threshold is crossed (record); `HookRelayLeaseExpiryStorm` and `HookRelayDeliveryResultFenced` must
**not** fire.

**Stop conditions.** B's p99 above 2x baseline for more than two consecutive minutes (record, then
continue to collect phase data: it is the criterion's FAIL evidence, not a safety stop).

### GD-4 Restore under load (destructive) — runbook restore-from-backup; G-A1

Staging only: this replaces the database of the deployment on `hr-staging` with a restore to the
restore point `T_b`, and every write after `T_b` is lost (the RPO). The operator runs
[restore-from-backup.md](../runbooks/restore-from-backup.md#actions) steps 1 to 5 verbatim (GD-4
step 10 replaces the runbook's step 6, whose `docker volume rm` is unguarded); the
restore itself is `scripts/backup/restore-host.sh` (P9, merged with pull request #97; contract:
[backup-restore.md, Real restore on the host](backup-restore.md#real-restore-on-the-host)). No
volume is destroyed before the restore: the script restores into a new volume `<volume>-<UTC>`,
switches `HOOKRELAY_PG_VOLUME` of `deploy/.env.prod` to it atomically and keeps the previous volume
untouched as the rollback copy, so the game day has no destroy step; step 10 removes that copy once
the restore has passed every check. Staging runs `FANOUT_ENABLED=true`, so
the script must stop before the backend starts (`--no-start`, mandatory with fan-out): the outbox
reconciliation of the runbook's step 4 runs in between, then `deploy.sh` starts the stack.

The operator runs the runbook in a root shell that has the helpers of section 3 and then the
runbook's own (pasted as the runbook says), with `GD_DIR`, `LABEL` and `RP` of step 4 set. The
runbook's `compose` then replaces this procedure's and lacks `compose.alert-private.yml`, and its
`psql_app` connects as `postgres`; every Compose command of steps 6 to 10 names a single service or
only reads, so neither difference changes them.

`restore-host.sh` and `restore-point.sh` build their own Compose command
(`deploy/compose.prod.yml`, plus `compose.smtp.yml` only with `KEYCLOAK_SMTP_ENABLED=true`) and do
not add the staging overlay `compose.alert-private.yml` that `deploy.sh` adds (pull request #95).
Their Compose operations (`config`, `ps`, `stop`, `exec` and `up --no-deps postgres`) name only the
services they act on, and the overlay changes only Alertmanager; the stack start is `deploy.sh`'s,
with the overlay. Checked locally with Compose 5.7.0 on 2026-12-12: `config` resolves while another
service's secret file is absent, and `up --no-deps` of one service creates only that service's
networks. **Re-checked against the merged tree, `main` @ `262fa2f6`, on 2026-12-13:** with a
staging environment file built from the candidate's `deploy/.env.prod.example`
(`HOOKRELAY_ENVIRONMENT=staging`, `HOOKRELAY_ALERT_RECEIVER=private`, the staging API host, an empty
secrets directory), `docker compose config` of `compose.prod.yml` alone and of `compose.prod.yml`
with `compose.alert-private.yml` resolve the same project `hookrelay-prod` and differ only in
Alertmanager: its networks (`alert-egress` without the overlay) and its secrets
(`alertmanager-smtp-password`, `alertmanager-heartbeat-url`). PostgreSQL (networks `data` and
`backup`, its five secrets, the external volume `hookrelay-prod_postgres_data`) and the four
services the restore stops (caddy, frontend, backend, keycloak) resolve identically, and no
secret file has to exist for `config`. The restore never starts, stops or recreates Alertmanager,
and `up --no-deps postgres` creates neither `alert-egress` nor Alertmanager's secrets, so the
default command works for GD-4 on staging. Both scripts run with their default Compose command
there (no `HOOKRELAY_COMPOSE` override).

**GD-4 decisions (maintainer, 2026-12-12):**

- G4-1, the restore scripts' default Compose command, as above: **Accepted (maintainer,
  2026-12-12)**, with the re-check after pull request #95 merged: done on 2026-12-13 against
  `main` @ `262fa2f6`, result above (no change needed).
- G4-2, the secrets: **Changed (maintainer, 2026-12-12)**: GD-4 restores with the host's full
  secrets directory, `HOOKRELAY_SECRETS_DIR` (the script's default for `--secrets-dir`), as a real
  disaster restore would; the read-and-list drill directory of staging-deployment.md section 19 is
  not used in GD-4. The secrets stay on tmpfs and are never printed (step 3).
- G4-3, no destroy step: **Accepted (maintainer, 2026-12-12)**. The data loss the exercise recovers
  from is the RPO window after `T_b`; the title keeps "destructive" because the deployment's
  database is replaced.
- G4-4, the previous volume: **Changed (maintainer, 2026-12-12)**: it is removed right after the
  restore passes (report `PASS`, counts equal, readiness `200` and the verify steps passed), in
  step 10, not at the game day's cleanup. From then on the rollback copy is gone.
- G4-5, the written authorisation: **Added (maintainer, 2026-12-15), from game day 3 on.** GD-4
  runs exactly as this section and restore-from-backup.md state, on `hr-staging` only: the
  persistent staging database is replaced by the restore, and once the restore has passed its
  checks the pre-restore volume is removed (step 10, G4-4). Game day 2's operator did not run GD-4
  without a disposable target; this decision settles that it runs on staging as written, with no
  disposable target. See the authorisation record below.

**Authorisation record (G4-5), before step 0 of every GD-4 run.** The maintainer's written
authorisation is quoted in the evidence file (template, section 4) with its UTC time and author,
before the operator starts step 0. It names the game day and the GD-4 run, the host `hr-staging`,
the candidate, and states that GD-4 replaces the persistent staging database with the restore and
removes the pre-restore volume in step 10 after its checks, exactly as this procedure and
restore-from-backup.md state. Without it, GD-4 does not start and criterion 7 is not measured. The
authorisation changes no step: no hand-built restore, no guard skipped, no step 10 before its
conditions hold, and a re-run needs its own record.

0. **Guard, before anything else.** In the host's root shell (the `if` never exits the shell):

   ```bash
   env_file=/opt/hookrelay/deploy/.env.prod
   if [ "$(hostname)" = hr-staging ] && [ "$(sed -n 's/^HOOKRELAY_ENVIRONMENT=//p' "$env_file")" = staging ] \
      && [ "$(sed -n 's/^HOOKRELAY_HOST_NAME=//p' "$env_file")" = "$(uname -n)" ] \
      && [ "$(grep -c '^HOOKRELAY_PG_VOLUME=' "$env_file")" = 1 ] \
      && docker volume inspect "$(sed -n 's/^HOOKRELAY_PG_VOLUME=//p' "$env_file")" >/dev/null 2>&1 \
      && [ -x /opt/hookrelay/scripts/backup/restore-host.sh ] && [ -x /opt/hookrelay/scripts/backup/restore-point.sh ] \
      && /opt/hookrelay/deploy/egress/load-egress-policy.sh --verify-loaded \
      && ! docker network inspect hookrelay-restore >/dev/null 2>&1; then
     echo "GD-4 guard: hr-staging, environment staging, host name and volume set, scripts present, firewall loaded, no restore running"
   else
     echo "GD-4 guard: STOP (not the staging host, a setting or script missing, the firewall not the checkout's, or a restore network exists)"
   fi
   grep '^HOOKRELAY_PG_VOLUME=' "$env_file"
   docker volume ls --filter label=com.hookrelay.restore.created-by=restore-host.sh --format '{{.Name}}'
   ```

   Continue only after `GD-4 guard: hr-staging ...`; the conductor confirms in the timeline, in
   words, that the host holds synthetic data only (a delegated conductor runs the name-only
   organizations query of section 1, Delegated conductor, item 2; any other name is a stop, P11). Expected:
   `HOOKRELAY_PG_VOLUME=hookrelay-prod_postgres_data-20261227T090556Z`, the volume that game day 3's restore
   created, and the same name as the only restored volume (on a re-run, the volume of the restore
   before it). A
   firewall that is not the checkout's (a later candidate): `systemctl reload hookrelay-egress`
   ([staging-deployment.md, section 7](staging-deployment.md#7-release-checkout-on-both-hosts)),
   then the guard again; with an older policy the restore network is dropped and the script
   refuses (exit `3`). One restore or drill runs at a time: the network `hookrelay-restore` exists
   only while one runs.

   **G4-1 on this host** (read-only). The re-check of G4-1 ran with Compose 5.7.0; staging runs
   5.8.1. Resolve the deployment with the restore scripts' default Compose command, with and without
   the staging overlay, and compare the two documents service by service. The resolved
   configuration embeds environment values, so it only flows through pipes into the helper, which
   prints service names and `same`/`DIFFERENT`, never a value:

   ```bash
   c() { env -i PATH="$PATH" HOME=/root docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml "$@"; }
   python3 - <(c config --format json) <(c -f /opt/hookrelay/deploy/compose.alert-private.yml config --format json) <<'PY'
   import json, sys
   try:
       base, overlay = (json.load(open(path)) for path in sys.argv[1:3])
       names = sorted(n for n in set(base['services']) | set(overlay['services'])
                      if base['services'].get(n) != overlay['services'].get(n))
       print('services that differ:', ' '.join(names) or 'none')
       print('project:', 'same' if base.get('name') == overlay.get('name') else 'DIFFERENT')
       print('postgres volume:', 'same' if base['volumes'].get('postgres_data') == overlay['volumes'].get('postgres_data') else 'DIFFERENT')
   except (OSError, ValueError, KeyError, TypeError, AttributeError) as error:
       print('G4-1 check: STOP, a configuration did not resolve (' + type(error).__name__ + ')')
   PY
   ```

   Expected: `services that differ: alertmanager`, `project: same`, `postgres volume: same`
   (`KEYCLOAK_SMTP_ENABLED=false`, so neither command adds `compose.smtp.yml`). Any other service in
   the first line, a `DIFFERENT`, or the `STOP` line is a stop condition for GD-4: record it as a
   deviation, and run `restore-point.sh` and `restore-host.sh` with `HOOKRELAY_COMPOSE` set to the
   same command with the overlay, `HOOKRELAY_COMPOSE="env -i PATH=$PATH HOME=/root docker compose
   --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml -f
   /opt/hookrelay/deploy/compose.alert-private.yml"` (both scripts honour it; with the deployment's
   environment file the restore still runs as the deployment, root and every guard included).
1. **G-A1 counts before:**

   ```bash
   compose exec -T postgres psql -U postgres -d keycloak -At -c "SELECT count(*) FROM user_entity u JOIN realm r ON r.id = u.realm_id WHERE r.name = 'hookrelay'" </dev/null
   psql_app -c "SELECT (SELECT count(*) FROM users), (SELECT count(*) FROM organization_memberships)"
   ```

2. **Dead letters to replay later.** Receiver: `gen a 0.5 20 gd4dlq gd.dlq` (10 events to `a-dlq`,
   whose path answers 410); a minute later they are `DEAD_LETTERED` (`HTTP_4XX`).
3. **The host's secrets** (G4-2). The restore uses the rendered secrets directory of the host,
   `HOOKRELAY_SECRETS_DIR`, as a real disaster restore would: no drill credential and no drill
   directory. Check that it is rendered and on tmpfs with no unencrypted swap
   (`check-secret-storage.py`; names and counts only, never a value):

   ```bash
   secrets_dir=$(sed -n 's/^HOOKRELAY_SECRETS_DIR=//p' /opt/hookrelay/deploy/.env.prod); echo "$secrets_dir"
   find "$secrets_dir" -maxdepth 1 -name 'pgbackrest-repo1-*' -type f -size +0 -printf '%f\n' | sort
   python3 /opt/hookrelay/deploy/bin/check-secret-storage.py --path "$secrets_dir" >/dev/null; echo "secret storage exit=$?"
   find /run/hookrelay -maxdepth 1 \( -name '.restore.*' -o -name '.drill.*' \); [ ! -e /run/hookrelay/drill-secrets ] && echo "no drill directory"
   ```

   Expected: `/run/hookrelay/secrets`; `pgbackrest-repo1-azure-key` and
   `pgbackrest-repo1-cipher-pass`; `secret storage exit=0` (tmpfs, no unencrypted swap); nothing
   from the first `find` and `no drill directory`. `restore-host.sh` reads only those two files: it
   copies them into a 0700 directory `/run/hookrelay/.restore.XXXXXXXX` on the same tmpfs (after
   `check-secret-storage.py` passed for it), mounts them read-only into its containers and never
   prints them. It deletes the copies when it ends normally and when it ends on a trapped signal
   (HUP, INT, TERM); a run killed by SIGKILL or the OOM killer leaves them until the next run
   deletes them at its start, under the deployment lock (or section 22 of staging-deployment.md at
   the lock). The `find` of step 6 catches that case, and the stop conditions below apply. The
   repository reads of the restore (`info`, `restore`,
   `verify`, `repo-get`, `repo-ls`) therefore use the store's `rwdl` token, the deployment's own
   credential, which PostgreSQL also uses for archiving and the new full backup after the switch.
4. **Backup under load, then the restore point `T_b`** (C7). Receiver:
   `gen a $half 900 gd4 & gen b $half 900 gd4 &` (15 minutes, so that three commands fit: PD-3). After
   2 minutes, on the host:

   ```bash
   /opt/hookrelay/scripts/backup/pgbackrest.sh backup diff </dev/null
   /opt/hookrelay/scripts/backup/pgbackrest.sh info </dev/null | tail -n 12          # for the evidence file
   LABEL=$(/opt/hookrelay/scripts/backup/pgbackrest.sh info --output=json </dev/null \
     | python3 -c 'import json, sys; print(json.load(sys.stdin)[0]["backup"][-1]["label"])'); echo "LABEL=$LABEL"   # the newest backup, as listed above
   RP=gd4-tb-r2                  # a new name for every run: game day 3 used gd4-tb; gd4-tb-r3 for the next run, and so on
   /opt/hookrelay/scripts/backup/restore-point.sh --name "$RP" --manifest "$GD_DIR/$RP.manifest.json" </dev/null \
     | tee "$GD_DIR/$RP.restore-point.txt"; echo "restore-point exit=${PIPESTATUS[0]}"
   python3 -c 'import json, sys; m = json.load(open(sys.argv[1])); print(len(m["tables"]), "tables,", m["tables"].get("events"), "events, flyway", m["flyway"]["version"])' "$GD_DIR/$RP.manifest.json"
   ```

   In one transaction of the superuser, `restore-point.sh` takes `SHARE` locks on every table of
   schema `public`, calls `pg_create_restore_point()`, which also freezes the transaction's snapshot,
   and releases the locks; then it counts in that snapshot (`manifest.sql`) while writers go on: every
   write committed before the point's WAL record is in the manifest and none after it (C7;
   [backup-restore.md, Restore points](backup-restore.md#real-restore-on-the-host)). Writers can only
   wait while it waits for its locks, at most 250 ms per attempt (`--lock-wait`); it tries again by
   itself for 60 s (`--timeout`) and prints a line per failed attempt. Do not pass a shorter
   `--timeout`. Then it switches the WAL segment, runs `pgbackrest.sh check` and reads the segment
   that holds the point back from the repository. Expected: `restore-point: created gd4-tb-r2 at
   <LSN> (<UTC>), manifest ...; segment <WAL file> archived` (that UTC is `T_b`), `restore-point
   exit=0`, and the table count, events and Flyway version of the manifest. On `exit=1` with "no
   restore point was created" (no attempt got its locks in 60 s), nothing was created. Run it again a few
   seconds later, now with `--lock-wait 900`, **at most twice**, so three commands in all (RS-9):

   ```bash
   /opt/hookrelay/scripts/backup/restore-point.sh --name "$RP" --manifest "$GD_DIR/$RP.manifest.json" --lock-wait 900 </dev/null \
     | tee "$GD_DIR/$RP.restore-point.txt"; echo "restore-point exit=${PIPESTATUS[0]}"
   ```

   Record each command with its output; after a success, run the manifest line above again. With 900 ms an attempt can hold writers up for almost a second, so
   more requests can be answered `503`. After the third failure GD-4 **stops here, before step 5**. Taking
   the point with the writers stopped needs the maintainer's written instruction; the evidence then says
   that "restore under load" and the loss window (RPO) were not measured. On `exit=1` with any other
   message the point may exist: stop. Record any ingest `503` during the attempts. The point lies after the end of `LABEL` (the backup ended before it), as a
   named target requires. Ingest continues until the generators end, more than 5 minutes after
   `T_b`.
5. **Stop the writers and count, only after step 4 succeeded** (no race: Caddy, the dashboard and the
   backend first, then the count). This is the first step that takes the service down, and it is useless
   without the restore point, so the block checks step 4's own output first. A script that runs steps 4
   and 5 keeps this check:

   ```bash
   if [ -n "$RP" ] && [ -s "$GD_DIR/$RP.manifest.json" ] \
       && grep -qE "^restore-point: created $RP at .* segment [0-9A-F]{24} archived$" "$GD_DIR/$RP.restore-point.txt"; then
     compose stop caddy frontend backend
     T_STOP=$(date -u +%Y-%m-%dT%H:%M:%SZ); echo "T_stop=$T_STOP"
     psql_app -c "SELECT count(*) FROM events"
     psql_app -c "SELECT count(*) FROM events WHERE created_at > '<T_b>'"
   else
     echo "STOP: step 4 made no usable restore point; nothing was stopped"
   fi
   ```

   The generators have ended by `T_stop` (their 15 minutes); if one still runs, wait for it before
   `compose stop caddy ...`. Keycloak and PostgreSQL keep running until the script stops them (step
   6); RabbitMQ keeps running throughout (its queued notifications matter to the reconciliation of
   step 7), and so does the monitoring stack, so `HookRelayTargetDown` fires during the restore
   (record it in the inventory, section 9).
6. **Restore** (the runbook's steps 1 to 3; the conductor agrees the target with the operator in
   step 1: `--target-name`, the restore point of step 4). The confirmation is the host name typed
   by the operator, never a value computed by the shell:

   ```bash
   cd /opt/hookrelay
   RUN=/run/hookrelay/gameday   # tmpfs (section 2): the log and the report stay here until step 6a is clean
   scripts/backup/restore-host.sh --target-name "$RP" --set "$LABEL" --expected "$GD_DIR/$RP.manifest.json" \
     --stop-services --no-start --confirm-host hr-staging \
     --report "$RUN/$RP.restore-report.json" </dev/null 2>&1 | tee "$RUN/$RP.restore.log"; echo "restore exit=${PIPESTATUS[0]}"
   find /run/hookrelay -maxdepth 1 -name '.restore.*'
   python3 - "$RUN/$RP.restore-report.json" "$GD_DIR/$RP.manifest.json" <<'PY'
   import json, sys
   report = json.load(open(sys.argv[1]))
   manifest = json.load(open(sys.argv[2]))
   for key in ('status', 'mode', 'recovery_target', 'set', 'backup_label', 'backup_manifest_sha256',
               'repository_verified', 'volume', 'previous_volume', 'timeline', 'history_archived',
               'started_at', 'restored_at', 'finished_at', 'rto_seconds', 'rto_ends_at', 'flyway_version',
               'comparison', 'keycloak_realm_rows', 'app_readiness_http_status', 'flyway_validated',
               'started', 'state', 'problems'):
       print(f'{key}: {report.get(key)}')
   print('counts equal the restore point manifest:', report.get('counts') == manifest['tables'])
   PY
   ```

   No `--secrets-dir`: the script's default is `HOOKRELAY_SECRETS_DIR` (G4-2). The script needs free
   room for the backup's size plus 10 % and 5 GiB. Expected: the plan lines
   (stop `keycloak` (in this order), then postgres; restore into the new volume
   `hookrelay-prod_postgres_data-<UTC>`; keep `hookrelay-prod_postgres_data-20261227T090556Z` untouched; the rest
   stays stopped (`--no-start`)), `current WAL segment switched and archived`, the step lines of the
   runbook's step 3, `restore-host: PASS (name gd4-tb-r2): backup set <LABEL>, timeline 3,
   rto_seconds=... (until the full backup)` and `restore exit=0`. The report: `status: PASS`,
   `mode: name`, `recovery_target: gd4-tb-r2`, `set` and `backup_label` both `LABEL`, a 64-digit
   `backup_manifest_sha256` and `repository_verified: True` (C7's checksum: `pgbackrest verify`
   passed and the SHA-256 of the restored set's `backup.manifest`, as stored in the repository, is
   recorded), `volume` the new volume and `previous_volume` the old one, `timeline: 3` and
   `history_archived: True`, `rto_ends_at: full_backup`, `comparison: exact`,
   `keycloak_realm_rows: 1`, `app_readiness_http_status: None`, `flyway_validated: False` and
   `started: False` (`--no-start`: the backend has not run), `state: switched`, `problems: []`,
   and `counts equal the restore point manifest: True` (C7: equal, no range); the `find` prints
   nothing (the copies of the secrets are gone). Record `volume`, `previous_volume` and `timeline`
   in the evidence.

   **6a. Leak check of the restore's outputs** (G4-2), before anything of them is quoted, copied or
   transferred. The script prints no secret, but a failing step's last log lines are pgBackRest's.
   First the hygiene pattern of section 10, then a check against the actual values of the two
   pgBackRest secret files: the whole value, and its first and its last 16 characters, because
   `restore-host.sh` cuts the log lines it prints for a failing step at 300 characters, so a value
   near the end of such a line can be left as a prefix. Everything prints **counts only**; the
   slices exist only in a pipe (`<(head -c ...)`, `<(tail -c ...)`), never in a variable or a file:

   ```bash
   : "${RUN:?}" "${RP:?}"
   secrets_dir=$(sed -n 's/^HOOKRELAY_SECRETS_DIR=//p' /opt/hookrelay/deploy/.env.prod)
   log=$RUN/$RP.restore.log report=$RUN/$RP.restore-report.json
   if [ -f "$log" ] && [ -f "$report" ]; then
     grep -cE "whsec[_]|hr_live[_]|SIGNING_ENCRYPTION_KEY[=].+|AGE-SECRET-KEY[-]|[?&]sig[=]|eyJ[A-Za-z0-9_-]{20,}|__Host-hr[_][a-z_]+[=][^[:space:]\`;]+|[a-z0-9]{3,24}[.]blob[.]core[.]windows[.]net" \
       "$log" "$report"
     # WARNING: never run the greps below without -c or -q: they would print the line that holds a secret.
     for name in pgbackrest-repo1-cipher-pass pgbackrest-repo1-azure-key; do
       f=$secrets_dir/$name
       # exactly one line (an empty file has none, a lone newline is too short), no carriage return,
       # and at least 32 bytes, so neither slice can be an empty pattern, which would match every line
       if [ -f "$f" ] && [ "$(grep -c '' "$f")" = 1 ] && ! grep -q $'\r' "$f" && [ "$(( $(wc -c < "$f") ))" -ge 32 ]; then
         echo "$name whole: $(grep -c -F -f "$f" "$log" "$report" | tr '\n' ' ')"
         echo "$name first 16: $(grep -c -F -f <(head -c 16 "$f") "$log" "$report" | tr '\n' ' ')"
         echo "$name last 16: $(grep -c -F -f <(tail -c 16 "$f" | tr -d '\n') "$log" "$report" | tr '\n' ' ')"
       else
         echo "$name: NOT CHECKED (missing, not exactly one line, a carriage return, or shorter than 32 bytes)"
       fi
     done
   else
     echo "NOT CHECKED: $log or $report is missing"
   fi
   ```

   Expected: `...restore.log:0` and `...restore-report.json:0` from the pattern grep, and for each
   secret file three lines, `whole`, `first 16` and `last 16`, each with
   `...restore.log:0 ...restore-report.json:0`. `render-secrets.sh` writes each value as one line of
   at least 32 characters without its trailing newline, so both files pass the one-line check;
   `NOT CHECKED` is a finding (record it; nothing leaves tmpfs until it is resolved). **Residual
   risk:** a fragment shorter than 16 characters (a value that starts within the last 15
   characters of a cut line) is not detected. For the SAS token the leading part is its parameters
   (`sv=`, `sp=`, `sr=c`, `si=`, ...), not secret, and the signature comes last, where the cut
   removes it; for the cipher passphrase it is at most 15 of its 32 or more random characters.
   The `first 16` slice of the SAS token can also match a log line that quotes the same parameters:
   that is a false positive in the safe direction (the stop condition applies, no value leaves). Only when every
   count is 0, copy the two files to the evidence directory:
   `install -m 0600 "$RUN/$RP.restore.log" "$RUN/$RP.restore-report.json" "$GD_DIR/"`. Any count
   above 0: the stop condition "secret value in an output" below applies.

   **Timelines.** Each restore promotes the cluster to a new timeline, and the script archives
   that timeline's history file and reads it back (`history_archived`) so that the next restore
   picks a new number. The first restore of staging, in game day 3, landed on timeline 2: the
   provisioning drill of staging-deployment.md section 19 restores with archiving off and leaves no
   timeline in the repository. Game day 4's restore lands on 3, a re-run on 4, and so on: read it from the report's `timeline` (and
   the PASS line), not from this text. Recovery follows the newest timeline, so a re-run with a new
   restore point needs no `--target-timeline`.

   **Exit status.** `0` PASS. `3` REFUSED: a guard failed and the script stopped or changed nothing
   (Caddy, the dashboard and the backend stay stopped from step 5, and the RTO keeps running):
   fix the named precondition (for example `systemctl reload hookrelay-egress`), log it as a
   deviation when the runbook did not say it, and run step 6 again. `2`: a usage error in the
   command; correct it and run step 6 again. `1` FAIL: see the stop conditions below.
7. **Reconcile the outbox before the backend starts** (the runbook's step 4, a to c), in
   `psql_app`, with this deployment's `FANOUT_ACCEPT_EVENTS_FROM`
   (`sed -n 's/^FANOUT_ACCEPT_EVENTS_FROM=//p' /opt/hookrelay/deploy/.env.prod`) in place of the
   example instant and each listed project's ID in place of the example ID. Only PostgreSQL and
   RabbitMQ of the application run now. Record the candidates per project and each `UPDATE` count,
   until the query of step a returns no row.
8. **Start the stack** (the runbook's step 5):

   ```bash
   /opt/hookrelay/deploy/bin/deploy.sh </dev/null; echo "deploy exit=$?"
   T_READY=$(date -u +%Y-%m-%dT%H:%M:%SZ); echo "T_ready=$T_READY"
   python3 -c 'import sys; from datetime import datetime; t = [datetime.strptime(v, "%Y-%m-%dT%H:%M:%SZ") for v in sys.argv[1:]]; print("RTO seconds", int((t[1] - t[0]).total_seconds()))' "$T_STOP" "$T_READY"
   ```

   Expected: `deploy: deployed ...` after the smoke (readiness `200` behind Caddy), `deploy exit=0`.
   RTO = `T_ready` minus `T_stop`. The report's `rto_seconds` covers only the script's part, from
   its first stop to the full backup (`rto_ends_at` `full_backup`); the RTO adds the time from
   `T_stop` to the script's start, the reconciliation of step 7 and `deploy.sh`'s time to readiness
   `200` and the smoke. Record the three parts and the total. Criterion 7 requires it within the
   runbook target (backup-restore.md: 2 hours, 7,200 s, for the beta).
9. **Verify** (criterion 7 and G-A1):

   ```bash
   grep '^HOOKRELAY_PG_VOLUME=' /opt/hookrelay/deploy/.env.prod
   docker volume ls --filter label=com.hookrelay.restore.created-by=restore-host.sh --format '{{.Name}} {{.Label "com.hookrelay.restore.previous"}}'
   psql_app -c "SELECT count(*) FROM events"
   psql_app -c "SELECT max(version::int), bool_and(success) FROM flyway_schema_history"
   compose logs backend | grep -E 'Successfully validated [0-9]+ migration' | tail -n 1
   compose exec -T postgres psql -U postgres -d hookrelay -At -c 'SELECT last_archived_wal, last_failed_wal FROM pg_stat_archiver' </dev/null
   compose exec -T postgres psql -U postgres -d keycloak -At -c "SELECT count(*) FROM user_entity u JOIN realm r ON r.id = u.realm_id WHERE r.name = 'hookrelay'" </dev/null
   psql_app -c "SELECT (SELECT count(*) FROM users), (SELECT count(*) FROM organization_memberships)"
   ```

   Expected: `HOOKRELAY_PG_VOLUME` names the report's `volume`, and that volume is listed with the
   label `com.hookrelay.restore.previous` equal to `previous_volume`; `events` equals the manifest's
   count; the backend validated every migration; `last_archived_wal` starts with the eight
   hexadecimal digits of the report's `timeline` (`00000003` for 3) and `last_failed_wal` is empty.
   RPO = `events` at `T_stop` (step 5) minus `events` now, and `T_stop` minus `T_b`. Receiver: a key
   authenticates
   (`curl -sS -o /dev/null -w '%{http_code}\n' -H @/run/hr-gameday/hdr-a https://api.staging.hook-relay.dev/v1/endpoints`
   answers `200`); replay works: `PATCH` `a-dlq` to `/hook/ok?ep=a-dlq` (as `mode_a` does for
   `a1`), list its dead letters (`GET /v1/deliveries?status=DEAD_LETTERED&endpointId=<a-dlq id>`)
   and `POST /v1/deliveries/<id>/replay` with `Idempotency-Key: gd4-replay-<id>` for two of them;
   each answers `202` and reaches `DELIVERED` with a new cycle (`GET /v1/deliveries/<id>/cycles`).
   `IN_PROGRESS` rows of `T_b` are recovered by lease expiry (count the `LEASE_EXPIRED` attempts
   since the restart; the duplicates appear in the ledger). After the backend has published and
   fanned out the rows of step 7, the query of the runbook's step 4a returns no row (its
   Verification). G-A1: run
   [configure-realm.sh](../runbooks/keycloak-operations.md#first-configuration-of-the-realm) with a
   temporary administrator, then `gd-owner` signs in to `https://app.staging.hook-relay.dev` and sees
   the same organizations; realm `hookrelay` present once
   (`SELECT count(*) FROM realm WHERE name = 'hookrelay'` in database `keycloak`: `1`); the counts
   of step 1 equal.
10. **Remove the pre-restore volume** (G4-4, with the maintainer's confirmation given in advance for
    the game day; it replaces the runbook's step 6, whose `docker volume rm` is unguarded). Only
    when **all** of these hold: step 6 printed `restore exit=0`, step 6a found nothing and copied the
    report to `$GD_DIR`, step 8 printed `deploy exit=0` after `deploy: deployed ...` (readiness `200`
    and the smoke), and every expectation of step 9 holds (the replay and G-A1 included). Any other
    outcome: do not run this step; the stop conditions below apply. The guard fails closed: the
    helper prints the volume to remove only from a readable report that says `PASS`, `exact`,
    `switched`, with the counts equal to the restore point's manifest (the comparison of step 6)
    and a `volume` equal to the one `HOOKRELAY_PG_VOLUME` names now; the shell then also requires
    the name pattern of the deployment's PostgreSQL volumes (`restore-host.sh` names a restored
    volume `<base>-<UTC>`, `<UTC>` as `%Y%m%dT%H%M%SZ`), the current volume's label
    `com.hookrelay.restore.previous` (set by `restore-host.sh`) equal to it, no container using it,
    and that it exists:

    ```bash
    current=$(sed -n 's/^HOOKRELAY_PG_VOLUME=//p' /opt/hookrelay/deploy/.env.prod)
    prev=$(python3 - "$GD_DIR/$RP.restore-report.json" "$GD_DIR/$RP.manifest.json" "$current" <<'PY'
    import json, sys
    try:
        report = json.load(open(sys.argv[1]))
        manifest = json.load(open(sys.argv[2]))
        previous = report.get('previous_volume')
        ok = (bool(sys.argv[3]) and report.get('status') == 'PASS' and report.get('comparison') == 'exact'
              and report.get('state') == 'switched' and report.get('counts') == manifest['tables']
              and report.get('volume') == sys.argv[3] and isinstance(previous, str) and previous != sys.argv[3])
    except (OSError, ValueError, KeyError, TypeError, AttributeError):
        ok = False
    print(previous if ok else '')
    PY
    ) || prev=''
    label=$(docker volume inspect -f '{{index .Labels "com.hookrelay.restore.previous"}}' "$current" 2>/dev/null) || label=''
    users=error
    [ -z "$prev" ] || users=$(docker ps -a -q --filter "volume=$prev") || users=error
    echo "previous=${prev:-none} current=${current:-none} label=${label:-none} containers using previous: ${users:-none}"
    if [ -n "$prev" ] && [[ $prev =~ ^hookrelay-prod_postgres_data(-[0-9]{8}T[0-9]{6}Z)?$ ]] && [ "$prev" != "$current" ] \
       && [ "$label" = "$prev" ] && [ -z "$users" ] && docker volume inspect "$prev" >/dev/null 2>&1; then
      T_RM=$(date -u +%Y-%m-%dT%H:%M:%SZ)
      { docker volume rm "$prev" >/dev/null && echo "removed $prev at $T_RM"; } || echo "NOT removed: docker volume rm failed"
    else
      echo "NOT removed: the report, the volume names, the label or a container did not pass the guard"
    fi
    docker volume ls --filter name=hookrelay-prod_postgres_data --format '{{.Name}}'
    ```

    Expected: `previous=hookrelay-prod_postgres_data-20261227T090556Z` (on a re-run, the volume of the
    restore before it), `current=` the report's `volume`, `label=` the same name as `previous=`,
    `containers using previous: none`, `removed hookrelay-prod_postgres_data-20261227T090556Z at <UTC>`, and the
    listing shows only the volume `HOOKRELAY_PG_VOLUME` names. `NOT removed` is a finding: record
    the printed line, keep the volume and ask the conductor (a container on it means something still
    mounts the pre-restore data; `error` means `docker ps` failed). A delegated conductor (P11)
    stops GD-4 there, and the question goes to the maintainer. Record the removal in the
    evidence (template section 4: the guard's line, the volume, `T_RM`, who ran it).
    **Consequence:** from this step on, the rollback copy is gone. The pre-restore state of the
    database no longer exists anywhere; the runbook's Rollback ("putting the previous volume back
    into service") is no longer possible, and any later problem with the restored database is
    handled by a new restore from the repository (a new restore point or `--latest`), not by
    switching back.

**Stop conditions.** No restore point after the third command of step 4 (RS-9): stop before step 5.
`restore exit` 1, a report other than `PASS`, `counts equal ...: False`, or a
Flyway failure: FAIL of criterion 7; step 10 does not run, keep every volume and log, never retry
over it by deleting volumes. A secret value in the script's output, or a `.restore.*` directory left
after the script has ended (the `find` of step 6; it holds copies of the host's backup secrets), is
a global stop (section 5). So is any count above 0 in step 6a. Then:

- quote, copy and transfer nothing of the affected output; delete it where it is
  (`rm -f "$RUN/$RP.restore.log" "$RUN/$RP.restore-report.json"` on tmpfs, and the same names in
  `$GD_DIR` if they were already copied), and delete a leftover `.restore.*` directory with `rm -rf`;
  the affected files never go to the private operations repository (section 10);
- clear the operator's terminal scrollback (`clear && printf '\033[3J'`, and the terminal
  application's own buffer, for example `tmux clear-history`) and stop and delete any terminal or
  session recording that captured it (`script`, tmux or screen logging, a screen recorder):
  step 6's `tee` also echoed the output to the terminal;
- record the event in the timeline: which file and which secret name, never the value;
- escalate to the conductor, who treats it as a compromise of that secret
  ([secret-compromise.md](../runbooks/secret-compromise.md)); a delegated conductor (P11) stops
  the day there, and the rotation is the maintainer's, because it needs storage-account access that
  P11 does not grant: the store's backup token
  (`pgbackrest-repo1-azure-key`) is rotated as
  [deploy/azure/README.md, step 10, "Rotation"](../../deploy/azure/README.md#10-storage-for-off-host-backups-beta)
  says; the cipher passphrase (`pgbackrest-repo1-cipher-pass`) cannot be changed in place and is
  rotated with a new repository as
  [docs/secrets.md](../secrets.md#rotating-the-backup-cipher-passphrase-a-new-repository) says. A
  leftover `.restore.*` directory with every count of step 6a at 0 is still a stop (delete it,
  record it as a finding), but needs no rotation.

The script's last line says where the data is. `HOOKRELAY_PG_VOLUME still names ..., which is
UNTOUCHED`: the old database is intact and the new volume removed; `deploy/bin/deploy.sh` brings
the stack back on it, and the day continues with GD-4 recorded as FAIL (a re-run after the fix is a
new block with a new restore point). `HOOKRELAY_PG_VOLUME names the RESTORED volume`: the operator
finishes what failed with the runbook's step 3, "Finishing a run that failed after the switch",
then steps 4 and 5 (steps 7 and 8 here).

### GD-5 Alert firing

Section 9 is the inventory: each rule is fired live by the exercise named there or by `promtool`,
and every `runbook_url` resolves. `promtool` (host or workstation, from the release checkout):

```bash
prometheus=$(python3 scripts/verify-observability.py --print-image prometheus)
docker run --rm --entrypoint promtool -v "$PWD/deploy/alerts:/alerts:ro" "$prometheus" check rules /alerts/hookrelay.rules.yml
docker run --rm --entrypoint promtool -v "$PWD/deploy/alerts:/alerts:ro" "$prometheus" test rules /alerts/tests/hookrelay.rules.test.yml
python3 scripts/check-runbooks.py
```

Expected: `SUCCESS: 43 rules found` at the candidate (with `HookRelayAlertingHeartbeat`), `SUCCESS`
for the tests, `check-runbooks: ok`. Every one of the 43 rules has at least one `promtool` scenario
in which it fires with its labels and `runbook_url` (15 of them were added by this step on
2026-12-12; each was checked red first: with the rule's expression replaced by a condition that is
never true, its scenario fails; the check was repeated on `main` @ `262fa2f6` on 2026-12-13; the
heartbeat's scenarios came with pull request #95). Routing: for each live-fired rule, `alerts.log`
lists it in Alertmanager with its receiver, `page` for `critical` and `ticket` otherwise (on staging
the private receivers of P1), and `HookRelayAlertingHeartbeat` `active` for `heartbeat` alone
throughout shows that the route itself works. Synthetic live triggers after GD-7, with durations derived from each rule's
expression and `for` (a `rate(...[5m])` reaches a threshold only once the 5-minute window holds
enough increase):

- `HookRelayTargetDown` (`up == 0` for 2m): `compose stop backend` for **4 minutes** without load
  (the first failed scrape comes within 15 s, the condition then holds 2 minutes, plus an
  evaluation), then `deploy/bin/deploy.sh --recreate-backend`; Caddy answers 503 meanwhile. The
  plan expects this rule from GD-7's restart window, which is too short for its 2 minutes: plan
  deviation `R9.2-V4` of the template.
- `HookRelayAuthFailureSpike` (`sum(rate(...unauthenticated...[5m])) > 5` for 10m): from the
  receiver, about 7 unauthenticated requests per second for **17 minutes** (at 7 per second the
  5-minute rate passes 5 after about 3.6 minutes; then 10 minutes of `for`; the rest is margin; no
  credential is sent):

  ```bash
  end=$(( $(date +%s) + 1020 ))
  while [ "$(date +%s)" -lt "$end" ]; do curl -s -m 5 -o /dev/null https://api.staging.hook-relay.dev/v1/endpoints & sleep 0.14; done; wait
  ```

- `HookRelayDeadLetterRatio` and `HookRelayLeaseExpiryStorm`: GD-6 below.

### GD-6 Runbooks executed by the operator

The operator (P4) executes each runbook **verbatim** from `docs/runbooks/` at the release commit, on
`hr-staging`; the conductor only injects and answers questions that the runbook should have answered
(each such question is a deviation; with a delegated conductor, P11, it is a blocking deviation and
a stop). The nine runbooks of criterion 9:

| Runbook | Exercise and injection |
|---|---|
| [broker-outage.md](../runbooks/broker-outage.md) | GD-1 |
| [outbox-backlog.md](../runbooks/outbox-backlog.md) | GD-1 |
| [database-outage.md](../runbooks/database-outage.md) | GD-2 |
| [restore-from-backup.md](../runbooks/restore-from-backup.md) | GD-4, steps 1 to 6 of the runbook, whose step 3 runs `restore-host.sh` (P9, pull request #97) |
| [incident-response.md](../runbooks/incident-response.md) | declared for GD-1 (and GD-2) by the conductor; the operator follows the roles, timeline and communication steps |
| [stuck-leases.md](../runbooks/stuck-leases.md) | the lease injection below |
| [delivery-dlq-growth.md](../runbooks/delivery-dlq-growth.md) | dead letters below |
| [signing-master-key-rotation.md](../runbooks/signing-master-key-rotation.md) | the rotation below |
| [deploy-rollback-rollforward.md](../runbooks/deploy-rollback-rollforward.md) | the rollback below |

**Stuck leases (fault injection, staging only).** One project runs at most
`hookrelay.delivery.dispatcher.max-concurrent-per-project` (4, `application.yml`) deliveries at once,
and each endpoint one attempt at a time (ADR-017), so one round puts **4** deliveries of tenant C
`IN_PROGRESS`, never eleven. `HookRelayLeaseExpiryStorm` needs more than 10 recovered leases in
15 minutes: **three rounds**, each an event and the injection within the 10 seconds that follow it,
one round per minute, give 12. Receiver: four extra endpoints in tenant C on the `hold` route,
subscribed to `gd.hold` (`hold` never answers and the 10 s total deadline ends each attempt):

```bash
cd /run/hr-gameday
for n in 1 2 3 4; do create c "c-hold-$n" /hook/hold gd.hold; done   # create() of staging-deployment.md section 20
```

Each round, receiver then host, the host command within 10 seconds of the event (the conductor
announces the event's time; DANGEROUS: the `UPDATE` mutates delivery state; the plan's injection,
never an operator action):

```bash
# receiver: the round's event (one delivery per hold endpoint)
curl -fsS -o /dev/null -w '%{http_code}\n' -H @hdr-c -H 'Content-Type: application/json' --data '{"eventType":"gd.hold","data":{"gd6":"leases"}}' https://api.staging.hook-relay.dev/v1/events
```

```bash
# host: expire the leases of the round's in-flight attempts
psql_app <<'SQL'
UPDATE deliveries SET lease_expires_at = clock_timestamp() - interval '1 minute'
WHERE status = 'IN_PROGRESS' AND endpoint_id IN (SELECT id FROM endpoints WHERE url LIKE '%/hook/hold?ep=c-hold-%');
SQL
```

Expected: `UPDATE 4` per round (a recovered delivery is rescheduled and may be the one in flight in
the next round; the count is per round either way). Record each round's count; when the three rounds
total fewer than 11, run another round, all within 15 minutes of the first. Then the dispatcher
recovers them (`LEASE_EXPIRED`, outcome `UNKNOWN`) within its 5-second recovery interval, the stale
workers' results are fenced, and `HookRelayLeaseExpiryStorm` (more than 10 in 15m, no `for`) and
`HookRelayDeliveryResultFenced` fire. On the host:

```bash
psql_app -c "SELECT count(*) FROM delivery_attempts WHERE error_code = 'LEASE_EXPIRED' AND started_at >= '<first round UTC>'"
```

Expected at least 11. The operator follows stuck-leases.md from its Trigger. Afterwards disable the
four endpoints (`PATCH` with `{"enabled":false}`).

**Dead-letter growth.** `HookRelayDeadLetterRatio` compares dead-lettered with all terminal
deliveries over **30 minutes**, above 20 % for 15 minutes, so it can fire live only after a quiet
period: no other load for at least 30 minutes before (schedule it after GD-4, with the master-key
rotation's few canary deliveries the only other terminal deliveries). GD-4's replay step left
`a-dlq` on `/hook/ok`, so first point it back at `/hook/gone` and confirm one `410` (receiver,
root):

```bash
cd /run/hr-gameday
curl -fsS -o /dev/null -w 'a-dlq -> gone %{http_code}\n' -X PATCH -H @hdr-a -H 'Content-Type: application/json' \
  --data '{"url":"https://receiver.staging.hook-relay.dev/hook/gone?ep=a-dlq"}' \
  "https://api.staging.hook-relay.dev/v1/endpoints/$(cat endpoint-a-dlq)"
since=$(date -u +%Y-%m-%dT%H:%M:%S)
curl -fsS -o /dev/null -w 'probe %{http_code}\n' -H @hdr-a -H 'Content-Type: application/json' \
  --data '{"eventType":"gd.dlq","data":{"gd6":"dlq-probe"}}' https://api.staging.hook-relay.dev/v1/events
sleep 20
python3 -c 'import json, sys; print("gone requests for a-dlq since", sys.argv[1], sum(1 for line in open("/srv/hookrelay-data/receiver-log/requests.jsonl") if (e := json.loads(line))["received_at"] >= sys.argv[1] and e["path"] == "/hook/gone?ep=a-dlq"))' "$since"
```

Expected `a-dlq -> gone 200`, `probe 202` and one request on `/hook/gone?ep=a-dlq` (the route always
answers `410`; on the host the probe's attempt shows `http_status` 410 and the delivery
`DEAD_LETTERED`). Anything else: stop and fix the endpoint before the generator. Then on the
receiver `gen a 1 1200 gd6dlq gd.dlq` (20 minutes, 1,200 events to `a-dlq` on `/hook/gone`,
dead-lettered at once with `HTTP_4XX`): the ratio is near 1 from the first minutes and the alert
fires about 15 to 16 minutes after the generator starts. The operator follows delivery-dlq-growth.md (its replay steps
included, after `PATCH` of `a-dlq` to `/hook/ok?ep=a-dlq`). If the quiet period cannot be had,
record that the rule was covered by `promtool` only.

**Master-key rotation.** [signing-master-key-rotation.md](../runbooks/signing-master-key-rotation.md)
from its first step, steps 1 to 4 only (step 5, the escrow, follows after the run, section 1,
Delegated conductor, item 3; steps 6 and 7 come later, when the runbook times them), with the re-encryption job, on staging: the conductor (the maintainer, or a
delegated conductor with the staging host identity, P11) performs the store edits in the private operations repository (`hookrelay.staging.enc.yaml`: the retired key
`hookrelay.signing.decryption-keys.v3` added, a new current key; the runbook's `v1` and `v2` stand for `v3` and `v4` here), copies the store as in
[staging-deployment.md, section 10](staging-deployment.md#10-the-encrypted-staging-store), and runs
the unlocks the runbook names from the workstation with the staging host identity; the operator runs
every host step. `SIGNING_KEY_VERSION` goes from `v3` to `v4`. Verification: a new delivery to `b1` (unchanged
endpoint secret) verifies at the receiver (`gd-ledger.py` `invalid_signatures` 0 for the window after
the rotation); both `SIGNING_*_ON_STARTUP` flags back to `false`. The escrow of the retired key
follows the runbook (the escrow store is the maintainer's; a delegated conductor has no access to
it, so the runbook's step 5 is the maintainer's, done after the run and recorded with its UTC time,
section 1, Delegated conductor, item 3). The conductor makes
the store edits (a delegated conductor without writing a value to any output, P11) and the operator (P4, amended 2026-12-15) runs every host step; the deviation log
separates what the runbook said from what had to be done. Neither this rotation nor G-A3's changes a monitoring secret: for those,
[deploy/README.md, Monitoring](../../deploy/README.md#monitoring-adr-040) ("Operations") applies,
where `deploy.sh` recreates Alertmanager when its mounted secret files differ from the rendered
ones (email mode; staging's private Alertmanager mounts none), and a Grafana password rotation is
"recreate, then reset" (recreate Grafana so that it mounts the new file, then reset the
administrator password from that file inside the container).

**Rollback and roll-forward.** The release before the candidate against the candidate's schema
(Flyway is forward-only). On the host (the tags are read from the checkout, so nothing depends on
workstation variables):

```bash
RC=$(git -C /opt/hookrelay describe --tags --exact-match HEAD); N1=v0.4.3; echo "RC=$RC N1=$N1"   # N1: the runner's N1 for this RC (v0.4.3 for v0.4.4)
git -C /opt/hookrelay diff --stat "$N1".."$RC" -- backend/src/main/resources/db/migration | tail -n 1
HOOKRELAY_IMAGE="$(cat /var/lib/hookrelay/releases/n1-image-digest.txt)" /opt/hookrelay/deploy/bin/deploy.sh </dev/null; n1_status=$?; echo "N-1 exit=$n1_status"
mgmt /actuator/health/readiness | head -n 1
if [ "$n1_status" -eq 0 ]; then
  # N-1 is recorded in .last-good, the candidate in .last-good.previous: --rollback rolls forward
  /opt/hookrelay/deploy/bin/deploy.sh --rollback </dev/null; echo "roll-forward exit=$?"
else
  # a failed deployment records nothing, so --rollback would redeploy the release BEFORE the
  # candidate; redeploy the candidate itself, the image .env.prod names (the one deploy.sh printed)
  if [ "$(sed -n 's/^HOOKRELAY_IMAGE=//p' /opt/hookrelay/deploy/.env.prod)" = "$(cat /opt/hookrelay/deploy/.last-good)" ]; then
    echo ".env.prod names the recorded candidate"
    /opt/hookrelay/deploy/bin/deploy.sh </dev/null; echo "candidate redeploy exit=$?"
  else
    echo "MISMATCH: stop, nothing redeployed; compare with deploy.sh's printed command"
  fi
fi
cat /opt/hookrelay/deploy/.last-good /opt/hookrelay/deploy/.last-good.previous
```

On the workstation, the candidate's release notes:
`gh release view "$RC" --repo Lord-Lava/hookrelay --json body --jq .body | grep -i 'no-rollback' || echo "no no-rollback label"`.
Expected: the release notes and the migration diff say whether N-1 may run on the candidate's
schema (the runbook's step 2; between v0.4.3 and v0.4.4 the diff is empty); record whether N-1 starts (exit status and readiness). When N-1's
`deploy.sh` succeeded, `--rollback` rolls forward to the candidate (`.last-good` the candidate again,
`.last-good.previous` N-1). When it failed, `--rollback` is **not** run (it would redeploy the release
before the candidate, because a failed deployment records nothing): the plain `deploy.sh` redeploys
the candidate from `.env.prod`, as the command `deploy.sh` printed on failure does, and the failure is
recorded as a deviation; readiness `200` and `.last-good` the candidate afterwards either way. If N-1
does not start, the runbook must say so: a deviation if it does not. Run it with the operator
following deploy-rollback-rollforward.md's "Rollback and roll-forward procedure". The rollback
changes the backend image only: the checkout stays the candidate's, and with it `compose.prod.yml`'s
external PostgreSQL volume, the one `HOOKRELAY_PG_VOLUME` names (GD-4's restored volume).
`n1-image-digest.txt` is N-1's backend image as the runner installed it (section 7 of
staging-deployment.md; v0.4.3's for v0.4.4), so `N1` above must be the
runner's `N1`.
Checking out `N1` itself is never done on the game day: it would change the firewall policy, the
Compose files and the scripts the rest of the day runs from. For an N-1 before v0.3.0 it would also
lose the data: its Compose file manages the volume `hookrelay-prod_postgres_data` itself
([deploy/README.md, Mandatory upgrade](../../deploy/README.md#mandatory-upgrade-hookrelay_pg_volume)),
so after GD-4 step 10 removed that volume, Compose would create it again empty and PostgreSQL would
initialise a fresh, empty cluster.

**G-A2** (if not done at provisioning) and **G-A3**: section 8.

Criterion 9: the nine runbooks completed by the operator with 0 blocking deviations after fixes;
the operator attests the deviation log and the maintainer signs it (P4, amended 2026-12-15; name and
UTC date in the evidence file).

### GD-7 Graceful restart and egress policy

**Restart under load.** Receiver: `gen a $half 600 gd7 & gen b $half 600 gd7 &`. After 2 minutes, T0:

```bash
/opt/hookrelay/deploy/bin/deploy.sh --recreate-backend </dev/null; echo "exit=$?"
docker inspect --format '{{.State.StartedAt}} {{.RestartCount}}' "$(compose ps -q backend)"
docker logs --since 10m "$(docker ps -a --filter name=hookrelay-prod-backend --format '{{.ID}}' | tail -n 1)" 2>&1 | grep -E 'Commencing graceful shutdown|Graceful shutdown (complete|aborted)' | cut -c1-200
```

`deploy.sh --recreate-backend` is the supported form of the plan's `up -d --force-recreate backend`
(it runs every check first and the smoke after). Compose removes the old container, so its shutdown
lines may be gone with it: read them from the sampler's last lines before the new `StartedAt` and,
if the old container is still listed, from its log as above. Expected: `Commencing graceful
shutdown` followed by `Graceful shutdown complete` within the 20 s phase, the backend ready again
within 60 s (sampler), clients saw only `202` or connection errors and `502`/`503` in the window
(generator histograms; the plan names connection errors and `503` only: accepting Caddy's `502` for
the moment no backend container exists is plan deviation `R9.2-V3` of the template). Two minutes later:

```bash
psql_app -c "SELECT count(*) FROM delivery_attempts WHERE error_code = 'LEASE_EXPIRED' AND started_at BETWEEN '<T0 minus 60 s>' AND '<T0 plus 60 s>'"
```

Criterion 11: 0, or the number explained (an attempt whose drain exceeded the 20 s phase, from the
log). Ledger: duplicates in the window recorded. `HookRelayTargetDown` must not fire (the restart
is shorter than its 2 minutes).

**Egress** (criterion 10):

```bash
/opt/hookrelay/deploy/egress/verify-egress.sh | tee "$GD_DIR/verify-egress-gd7.txt" | tail -n 1
grep -E 'NOT CONFIGURED|NOT VERIFIED|FAIL' "$GD_DIR/verify-egress-gd7.txt"
probe=python:3.13.18-alpine@sha256:758d04216452bb905dc25d2c34792b88c111eb4306b754a4cabb655293fca8a5
docker run --rm --network hookrelay-prod_egress --ip 172.28.0.98 --read-only --cap-drop ALL \
  --security-opt no-new-privileges:true --user 65534:65534 "$probe" python3 -c '
import socket
for host, port in (("169.254.169.254", 80), ("10.0.0.1", 80), ("fd00::1", 80), ("1.1.1.1", 443)):
    try:
        socket.create_connection((host, port), 5).close(); print(host, port, "CONNECTED")
    except OSError as error:
        print(host, port, "not connected", type(error).__name__, error.errno)'
```

Expected: `verify-egress: every expectation met`, and the `grep` prints the same lines as at
provisioning (staging-deployment.md section 16: the edge admission `[NOT CONFIGURED]`, and at most
the `[NOT VERIFIED] inconclusive` route line of the inbound probes into `hr-obs`, recorded there; a
failure of `ip route get` is a `FAIL`); the probe prints `CONNECTED` only for `1.1.1.1 443`, and
`not connected TimeoutError` for `169.254.169.254 80` and `10.0.0.1 80` (dropped; its `errno` may
print as `None`), and `fd00::1 80 not connected OSError 101` (network unreachable: no IPv6 on
`egress`); `OSError 97` (address family not supported) is accepted as well: record which of the two
occurred. For `fd00::1` a `TimeoutError` (an IPv6 route exists) is a finding, and a
`ConnectionRefusedError` anywhere means the packet got through: `verify-egress.sh` no longer counts
a refusal as isolation, and neither does this probe. From the workstation: `nc -z -w 5 api.staging.hook-relay.dev 9090 && echo OPEN || echo closed`
prints `closed`, and so does the same check for the monitoring ports (`for p in 3000 9091 9093; do
nc -z -w 5 api.staging.hook-relay.dev "$p" && echo "OPEN $p" || echo "closed $p"; done`). The
monitoring probes of `verify-egress.sh` pass, `obs_denied` grows, and `alert_egress_denied` stays
unchanged on staging (no `alert-egress` network, so no alert-email, relay or dead-man's-switch
probe; staging-deployment.md section 16). Any other
`CONNECTED` or `OPEN` is a FAIL of criterion 10: stop the day.

## 8. Identity scenarios on staging

The R9.1 record ran S-A1 to S-A5 in process and hands the Compose form to staging
(FAILURE_INJECTION_EVIDENCE.md, sections 6 and 11, on pull request #92); G-A1 to G-A4 are staging
only. Expected results are those of [phase-a-identity.md, section 8](../verification/phase-a-identity.md#8-scenarios-for-r91-and-r92-criterion-m6)
(G-A3 as amended on 2026-12-12); this section gives the staging injections and observation commands.

**Console traffic.** The console API is not reachable through the API host (Caddy answers 404 for
`/v1/console/*`); console requests come from the dashboard. For sustained traffic, `gd-owner` signs
in at `https://app.staging.hook-relay.dev` in a browser, and the operator writes the dashboard's
session cookie (developer tools) with an editor into a curl configuration file in tmpfs on the
receiver, one line `cookie = "<name>=<value>"`, never on a command line. A loop loads the
organizations page (the page the dashboard shows after sign-in; `APP_PAGE` is its URL):

```bash
# receiver, root
(umask 077; editor /run/hr-gameday/console.curlrc)
APP_PAGE=<the organizations page URL>
while sleep 10; do printf '%s ' "$(date -u +%H:%M:%S)"; curl -sS -K /run/hr-gameday/console.curlrc -o /dev/null -w '%{http_code} %{time_total}\n' "$APP_PAGE"; done | tee -a "$GDR/console-loop.log"
```

The backend counts each console request (`hookrelay_console_requests_total{outcome}`, in the
sampler).

| ID | Staging injection | Observation (in addition to phase-a-identity.md) |
|---|---|---|
| S-A1 | `compose stop keycloak` for 15 minutes with the console loop and `gen a 5 1200 sa1` running, then `compose start keycloak` | generator only `202`; console loop `200` while the access token is valid and the BFF can serve, then the dashboard asks to try again (record when): since 2026-12-15 (defect R9.2-GD2-CONSOLE-REFRESH) the page answers `307` to `/auth/sign-in-unavailable` (which answers `503` with `Retry-After: 10`), within the 4-second refresh deadline for the first request after each 10-second pause and at once otherwise, never `500`; after the start the same session answers `200` again without a sign-in; `https://auth.staging.hook-relay.dev/realms/hookrelay/.well-known/openid-configuration` answers `502` during the stop; `hookrelay_console_jwks_fetch_failures_total` grows only after the 5-minute JWKS cache (sampler); `HookRelayConsoleJwksFetchFailing` (`increase[10m] > 0` for 10m) fires about 10 minutes after the first failed fetch and resolves 10 minutes after the last (`gd-prom.py tta`); in game day 3 the counter stayed at 0, because the dashboard's own refresh failed before it called the backend: then record the rule as `promtool` only; a new sign-in after the start works without a backend restart (`RestartCount` 0) |
| S-A2 | `docker network disconnect hookrelay-prod_data "$(compose ps -q keycloak)"`; after 5 minutes `docker network connect --ip 172.29.0.12 hookrelay-prod_data "$(compose ps -q keycloak)"` | `compose ps keycloak` shows Keycloak `unhealthy` at most 54 s after the disconnect (since 2026-12-15, defect R9.2-GD2-IDENTITY-READINESS: three failed checks; record the time); sign-in fails; record the time from the reconnect until a sign-in succeeds and whether Keycloak needed a restart ([keycloak-outage.md](../runbooks/keycloak-outage.md)) |
| S-A3 | delay Keycloak's `edge` interface by 5 s, then a wave of more than 48 console requests with unknown `kid` from inside the dashboard container (block below) while the console loop and the machine API are measured | every unknown-`kid` request `401` in about `jwks-unknown-kid-wait` (100 ms) plus queueing, never after 5 s; cached-`kid` console requests (console loop) and machine requests (`curl -w '%{time_total}'` of `GET /v1/endpoints` with tenant B's key) below 1 s; `hookrelay_console_jwks_unknown_kid_wait_expiries_total` grows; `tomcat_threads_busy_threads` may touch its maximum; no `5xx`. Without `sch_netem` (`modprobe sch_netem` fails on the Azure kernel), record S-A3 as "not executed on staging" with the R9.1 in-process result |
| S-A4 | `gd-owner` adds `gd-member` to `gd-tenant-a` as a developer; `gd-member` signs in; then `gd-owner` lowers the role to viewer in the dashboard, and later removes the member | `gd-member`'s next console page: `403` `insufficient-role` for a write after the lowering, `404` for the organization after the removal, with the same session. **PASS (PD-4, 2026-12-28) needs all three, seen in this run:** the write after the lowering is refused (`403`); the member's next page is the not-found page; the dashboard's audit page of `gd-tenant-a` shows exactly one role change and one removal more than before the invitation (none before in a new `gd-tenant-a`, so `sa4-remove` prints `role changes 1, removals 1`; the script itself also accepts higher numbers, which are a FAIL here). If only the script's reading of the audit page fails (it printed `not found` for the member's page), the same page is read once more as `gd-owner`, with the command below this table (`sa4-remove` itself cannot run again: the member is gone), and that is logged as a deviation. The rows of `organization_audit_events` support the result and do not replace the page |
| S-A5 | `gen d 10 300 sa5` (tenant D, which exists only for this scenario); after 2 minutes `gd-owner` deactivates `gd-tenant-d` in the dashboard (the exact name) | the generator's histogram: `202` until the commit, then `401`; no `5xx`; every event answered `202` reaches a terminal delivery (`wait_terminal <start> 900`, then `export_window sa5 <start>` and the status counts for `d1`); the deactivation time from the organization audit log. Tenant C is not touched, so GD-6's stuck-lease injection in tenant C can follow in slot 8 |
| G-A1 | GD-4 steps 1 and 9 | as GD-4 |
| G-A2 | [keycloak-operations.md](../runbooks/keycloak-operations.md#bootstrap-administrator): the temporary administrator and the admin console through the SSH tunnel (`ssh -N -L 8081:172.30.0.30:8080 hr-staging`, then `http://localhost:8081/admin/master/console/`), by the operator from the runbook alone. The runbook's check of realm `master`'s issuer comes before the tunnel; when it prints the public host, `configure-realm.sh` runs first, with the same administrator (a delegated conductor: `gd-keycloak.py configure-realm`) | every deviation logged; at the end `kcadm.sh get users -r master -q username=tmp-admin` lists nothing |
| G-A3 | [keycloak-operations.md, Client-secret rotation](../runbooks/keycloak-operations.md#client-secret-rotation) for `keycloak-dashboard-client-secret`: the conductor edits the staging store; the operator renders (`unlock.sh --render-only` from the conductor's workstation), runs `configure-realm.sh` (a delegated conductor: with the temporary administrator's password from its file, non-interactively, section 1, Delegated conductor, item 3), then `deploy.sh --recreate-frontend` | P8: `gd-owner`'s open dashboard, on its next page, goes through Keycloak and back **without a password prompt**, with a clean redirect (no error page, no `token_exchange_failed` in the dashboard's log) and the Keycloak session intact (the account console at `https://auth.staging.hook-relay.dev/realms/hookrelay/account` still shows the same session) |
| G-A4 | throughout the day: `resources.log` | `free -m` and `docker stats` at the start, at the peak (GD-1 drain, GD-3 phase a) and at the end; `oom` (section 3) prints `false` for every container; headroom (`available`) at least 512 MiB. The R-A5 contention measurement of phase-a-identity.md section 3.2 needs a scripted console client with 16 racers, which staging does not have: "not measured" unless one exists |

S-A4's one second reading (PD-4), only when it is allowed. It reads the page with the console loop's session
and counts table rows; it prints no value. The organization's ID, on the host:
`psql_app -c "SELECT id FROM organizations WHERE name = 'gd-tenant-a' AND deactivated_at IS NULL"` (one line).
Then on the receiver, root:

```bash
curl -sS -m 30 -K /run/hr-gameday/console.curlrc -w '\n%{http_code}' "https://app.staging.hook-relay.dev/organizations/<organization ID>/audit" | python3 -c '
import html, re, sys
page, _, status = sys.stdin.read().rpartition("\n")
rows = [html.unescape(re.sub("<[^>]*>", " ", row)) for row in re.findall(r"<tr\b.*?</tr>", page, re.S)]
print("status", status, "role changes", sum("Changed a member\u0027s role" in r for r in rows), "removals", sum("Removed a member" in r for r in rows))'
```

Expected: `status 200 role changes 1 removals 1`. Any other counts with `200` are S-A4's FAIL. Another status is
not a reading: the loop's session has ended, so renew it (`sign-in-owner`, then `push-cookie`, or the
manual step above) and run the command again.

S-A3's injection (host, root):

```bash
pid=$(docker inspect --format '{{.State.Pid}}' "$(compose ps -q keycloak)")
iface=$(nsenter -t "$pid" -n ip -o -4 addr show | awk '/172\.30\.0\.30/ {print $2}'); echo "edge interface: $iface"
if modprobe sch_netem && nsenter -t "$pid" -n tc qdisc add dev "$iface" root netem delay 5s; then
compose exec -T frontend node -e '
const b64 = (o) => Buffer.from(JSON.stringify(o)).toString("base64url");
const now = Math.floor(Date.now() / 1000);
const token = (i) => [b64({ alg: "RS256", typ: "JWT", kid: "gd-unknown-" + i }),
  b64({ iss: "https://auth.staging.hook-relay.dev/realms/hookrelay", sub: "gd-wave", exp: now + 300, iat: now }), "AA"].join(".");
(async () => {
  const t0 = Date.now();
  const results = await Promise.all(Array.from({ length: 60 }, async (_, i) => {
    const s = Date.now();
    const r = await fetch("http://backend:8080/v1/console/me", { headers: { authorization: "Bearer " + token(i) } }).catch((e) => ({ status: "error" }));
    return [r.status, Date.now() - s];
  }));
  const by = {}; for (const [s, ms] of results) { (by[s] = by[s] || []).push(ms); }
  for (const s in by) { const v = by[s].sort((x, y) => x - y); console.log(s, "n=" + v.length, "p50=" + v[Math.floor(v.length / 2)], "max=" + v[v.length - 1]); }
  console.log("wave ms", Date.now() - t0);
})();' </dev/null
nsenter -t "$pid" -n tc qdisc del dev "$iface" root; echo "S-A3 delay removed"
else
  echo "S-A3 not executed on staging: no netem delay (record the R9.1 in-process result)"
fi
```

The tokens are fabricated, unsigned values that no key verifies; they exist only in the container's
memory. Remove the delay right after the wave (it also slows sign-in through Caddy).

## 9. Alert inventory (GD-5)

All 43 rules of `deploy/alerts/hookrelay.rules.yml` at the candidate (the file is the authority).
"Live" needs the monitoring stack (P1, ADR-040); every rule also has at least one firing `promtool`
scenario in `deploy/alerts/tests/hookrelay.rules.test.yml`, which GD-5 runs. Every `runbook_url`
points at `docs/runbooks/<file>.md#<anchor>` on `main` (`check-runbooks.py` verifies file and
anchor).

| Rule | Severity, `for` | Live trigger | Otherwise |
|---|---|---|---|
| `HookRelayTargetDown` | critical, 2m | GD-5 synthetic (backend stopped 4 min); also GD-4, whose backend stays stopped from `T_stop` to `deploy.sh` while Prometheus keeps running (record it there); a GD-7 restart is shorter than 2m and must **not** fire it | promtool |
| `HookRelayBrokerDisconnected` | critical, 2m | GD-1 | promtool |
| `HookRelayOutboxBacklogAgeWarning` | warning, 5m | GD-1 | promtool |
| `HookRelayOutboxBacklogAgeCritical` | critical, 5m | the capacity follow-up of section 13 only (a 15-minute outage does not reach it) | promtool |
| `HookRelayOutboxPublishFailureRatio` | warning, 10m | GD-1 | promtool |
| `HookRelayFanoutPaused` | warning, 5m | GD-2 (borderline at 5 minutes) | promtool |
| `HookRelayFanoutRejected` | warning, none | GD-4, only if notifications of post-`T_b` events are still queued at the stop (restore-from-backup.md: rejected as `UNKNOWN_IDENTITY`); record either way | promtool |
| `HookRelayFanoutRejectionRecordFailure` | warning, none | none | promtool |
| `HookRelayFanoutRequeueCountEvicted` | warning, none | none | promtool |
| `HookRelayBrokerDlqNotEmpty` | warning, 10m | none (needs a rejected notification in the broker DLQ for 10 minutes) | promtool |
| `HookRelayDispatchLagWarning` | warning, 5m | GD-1 after T1, while fan-out's backlog of the outage drains (a ticket, R9.2-D5); GD-3 if crossed | promtool |
| `HookRelayDispatchLagCritical` | critical, 5m | none expected: not while the due backlog drains after a broker outage (R9.2-D5); a page in GD-1 means the drain stopped | promtool |
| `HookRelaySchedulerLoopStalled` | critical, none | GD-2 if loops fail longer than 120 s | promtool |
| `HookRelayMetricsSamplerFailing` | warning, none | GD-2 (borderline: 300 s) | promtool |
| `HookRelayLeaseExpiryStorm` | warning, none | GD-6 stuck leases; must **not** fire in GD-3 phase b | promtool |
| `HookRelayDeliveryResultFenced` | warning, none | GD-6 stuck leases | promtool |
| `HookRelayWorkerSaturated` | warning, 10m | none expected at the registered load | promtool |
| `HookRelayWorkerRejection` | critical, none | none | promtool |
| `HookRelayAttemptLatencyP95High` | warning, 15m | none (GD-3 phase b lasts 5 minutes) | promtool |
| `HookRelayDeadLetterRatio` | warning, 15m | GD-6 dead letters, after 30 quiet minutes, 20 minutes of generator | promtool |
| `HookRelayDeadLetterAge` | info, 1h | none by an exercise; expected `firing` throughout from game day 3's dead letters, the one exception of section 6 (PD-8) | promtool |
| `HookRelayDbPoolPending` | warning, 5m | GD-2 (borderline) | promtool |
| `HookRelayDbPoolTimeouts` | critical, none | GD-2 | promtool |
| `HookRelayApiKeyUsageWriteFailing` | warning, 15m | none (GD-2 lasts 5 minutes) | promtool |
| `HookRelayApi5xxRatio` | critical, 5m | GD-2 if the backend still receives requests (Caddy stops routing after readiness fails; record) | promtool |
| `HookRelayErrorLogRate` | warning, 10m | only if observed | promtool |
| `HookRelayAuthFailureSpike` | warning, 10m | GD-5 synthetic (17 minutes) | promtool |
| `HookRelayJvmHeapHigh` | warning, 10m | none | promtool |
| `HookRelayConsoleJwksFetchFailing` | warning, 10m | S-A1, only if the backend fetches keys during the stop (not in game day 3) | promtool |
| `HookRelayConsoleOffboardingStuck` | warning, none | none (25-hour window) | promtool |
| `HookRelayConsoleAuthFailureSpike` | warning, 15m | none | promtool |
| `HookRelayHostLocked` | critical, none (boot older than 15 min) | none: the host state is a node-exporter textfile, and no node exporter runs (ADR-040) | promtool |
| `HookRelayHostSecretStorageUnsafe` | warning, none | none: the same textfile, no node exporter | promtool |
| `HookRelayHostStateMissing` | critical, 15m | none: needs `up{job="node"}`, no node exporter | promtool |
| `HookRelayAlertingHeartbeat` | info, none (`vector(1)`) | always: `active` in Alertmanager for `heartbeat` alone from the first poll on, the positive routing check of every session (on beta and production that receiver pings the host's Healthchecks.io check, the dead man's switch, and never mails; staging has no check and pings nothing); exempt from every inhibition | promtool |
| `HookRelayAlertEmailFailing` | critical, 10m | none: staging's private receivers send no email | promtool |
| `HookRelayEmailProviderAuthFailing` | critical, 2m | none (no exercise breaks the Resend key) | promtool |
| `HookRelayEmailProviderUnavailable` | warning, 30m | none | promtool |
| `HookRelayEmailQuotaOrBudgetExhausted` | warning, 10m | none | promtool |
| `HookRelayEmailQueueAgeWarning` | warning, 10m | none | promtool |
| `HookRelayEmailQueueAgeCritical` | critical, 10m | none | promtool |
| `HookRelayEmailQueueGrowth` | warning, 15m | none | promtool |
| `HookRelayEmailFailures` | warning, none | none | promtool |

Criterion 8 holds when every rule has fired live or in `promtool`, and every `runbook_url` resolves.
Gate C additionally asks for each rule to have fired and been routed through Alertmanager during the
game day; that is possible only for the rules with a live trigger above: record the others as
"promtool only" rather than inventing triggers.

## 10. Evidence, deviation log and defects

- **File.** Copy [the template](../verification/game-day-template.md) to
  `docs/verification/GAME_DAY_<YYYY-MM-DD>.md` (the first day's date) on a branch
  `remediation/R9.2-staging-game-day`, and fill it as the day runs: the pre-registered decisions,
  environment, baseline, one timeline per exercise (UTC, command, trimmed output), the TTD/TTA/TTR
  table, RPO and RTO, duplicates, the alert inventory with TTA, the deviation log, defects with
  owner step IDs, the not-executed list, and PASS, CONDITIONAL PASS or FAIL per criterion (the
  plan's rule). With a delegated conductor (P11), also the combined authorisation, the access record
  (grant, window end, revocation and rotation, without values) and the rule-based stop log.
- **Raw outputs** (`sampler.log`, `resources.log`, `alerts.log`, the `gd-prom.py` outputs,
  generator JSON, ledger and attempt analyses, restore reports) stay on the hosts and the
  workstation until the evidence is reviewed, then go to the private operations repository, not to
  this one: they hold host identifiers and timing of a public host, but never a secret. GD-4's
  restore log and report go there only after the leak check of GD-4 step 6a printed 0 for every
  count; a log or report with a count above 0 is deleted from tmpfs (and from `$GD_DIR`) and is
  never transferred, to the private operations repository or anywhere else.
- **Never copied:** API keys, endpoint signing secrets, SAS tokens, cookies, identities, the storage
  account's name, the operator's address. GD-4 restores with the host's full secrets directory
  (G4-2), so the store's `rwdl` backup token and the cipher passphrase are in use during the
  restore: they stay on tmpfs (`HOOKRELAY_SECRETS_DIR` and the script's `.restore.*` copies, deleted
  on every exit) and no command of this procedure prints them. GD-4 step 6a checks `restore.log`
  and the restore report, on tmpfs, before anything of them is quoted, copied or transferred. Delivery and event identifiers of the synthetic tenants may
  be quoted.
- **Hygiene check (criterion 12)**, run before every commit of the evidence file. The plan's
  pattern, written so that it cannot match its own command line when that line is quoted in the
  file (P10), extended by an age identity, a SAS signature parameter, a JWT (an access, ID or
  refresh token starts with the base64 of `{"`), a session or login cookie with its value (the
  bare cookie name in prose is not a secret, `__Host-hr_session=` followed by a value is) and the
  storage account's blob host name (the pgBackRest log lines that `restore-host.sh` and
  `restore-drill.sh` print on a failure can name it; the restore report itself never does):

  ```bash
  grep -nE "whsec[_]|hr_live[_]|SIGNING_ENCRYPTION_KEY[=].+|AGE-SECRET-KEY[-]|[?&]sig[=]|eyJ[A-Za-z0-9_-]{20,}|__Host-hr[_][a-z_]+[=][^[:space:]\`;]+|[a-z0-9]{3,24}[.]blob[.]core[.]windows[.]net" docs/verification/GAME_DAY_*.md; echo "matches: $?"
  python3 scripts/check-docs-placeholders.py
  ```

  Expected: `matches: 1` (grep found nothing) and the lint passes.
- **Deviation log.** One row per deviation: time, runbook and section, what the runbook said, what
  the operator had to do or ask, blocking or not, owner step (R8.6 for runbook text, R8.4 for the
  secrets runbooks, A.1 for the Keycloak runbooks, R8.4b for host-unlock) and the pull request that
  fixes it. Blocking means the operator could not complete the runbook without help. Each fixed
  deviation is re-run (a new timeline entry). The operator attests the log, and the maintainer signs
  it as P4 (amended 2026-12-15) states (before the amendment the operator signed it). With a
  delegated conductor (P11), every question that the procedure's text does not answer is a blocking
  row (the question only), and the maintainer's signature stays required as P4 states. Deviations of this
  procedure from the plan itself (the tenants created in the dashboard instead of by SQL, the order
  of section 6) are recorded in the same log, marked "plan".
- **Defects.** One row per defect: ID `R9.2-D<n>` (or the ID a game-day record gave it), what was
  observed, the command and output, severity, owner step ID, blocking or not, the fixing pull
  request, the re-run entry. Found while preparing the day, before any run, and carried from an
  earlier game day:

  | ID | Defect | Owner | Blocking | State |
  |---|---|---|---|---|
  | R9.2-D1 | The signature check of a deployment cannot be required on the host: `unlock.sh` starts `deploy.sh` through `systemd-run` with only `HOOKRELAY_ENV_FILE` set (`--setenv`), so `HOOKRELAY_REQUIRE_SIGNATURE=true` never reaches it, and the host has no pinned, checksum-verified cosign. The staging deployment verifies signatures on the workstation instead (staging-deployment.md section 6) | R8.2 / R8.4b | not for R9.2; must be fixed before paid production (release-process.md: `cosign verify` at deploy time) | open |
  | R9.2-D2 | Caddy answers a body-less `503` without `Retry-After` once the backend's readiness fails, instead of the API's problem response (P2); GD-2's edge samples are its evidence | R8.3 | no (criterion 3 is judged at the backend listener) | fixed since v0.4.1; confirmed in game day 3's GD-2 (9,267 of 9,267 edge samples) |
  | R9.2-D3 | `restore-from-backup.md` gives no restore command and no repository script restores into a persisted volume or to a named restore point (P9, C7) | R8.5 / R8.6 | yes for GD-4 | fixed: pull request #97, merged 2026-12-12 (`restore-host.sh`, `restore-point.sh`, the runbook); first run on a host in game day 3's GD-4: PASS, with the restore point taken while the writers were stopped |
  | R9.2-GD2-SAMPLER | Found on game day 2 (2026-12-14, deviation R9.2-V-GD2-SAMPLER): the backend sampler of section 3 printed the next `== path` marker on the line of a health body without a line feed, so its parser reported the last response's status as `readiness=`, `liveness=none` and no metrics | R9.2 | no (game day 2 kept its independent observation) | fixed by the pull request that adds `scripts/test_game_day_sampler.py` (an `echo` after each body); re-run at the start of game day 3: the codes matched |
  | R9.2-GD3-GD1-POOL | Game day 3, GD-1 after T1 and GD-3 phase b: requests queued on the project's rate-limit row behind slow commits and used up the connection pool; 8 and 115 answers `503` | R5 | yes for GD-1 | changed in v0.4.3 (pull request #234: the rate-limit write no longer waits for the disk, and readiness no longer needs a pooled connection; pull request #236: PostgreSQL writes less often); v0.4.3's notes say that some `503`s remain possible when the disk is at its limit. The load trials of 2026-12-28 (v0.4.3) and 2026-12-29 (v0.4.4) had no refused request and no pool timeout at 20 events per second; they are not evidence for a criterion. Re-run: GD-1 and GD-3 |
  | R9.2-GD3-C5A-GAPS | Game day 3, GD-3 phase a: 27 retry gaps outside D-04 of class `other`; lateness p99 3.4 s | R3 | yes, for criterion 13, until a game day's GD-3 has no counted gap (PD-7, 2026-12-28; game day 3's record had it as not blocking) | **open**: changed in v0.4.4 (a larger start margin, ADR-018 amendment of 2026-12-29); the load trial's part 2 is the start gate (precondition 10). On 2026-12-28 (v0.4.3) it had one counted gap at 20 events per second (class `other`, 1.308 s late) and closed the gate; on 2026-12-29 (v0.4.4) it had none and opened it. A first retry that starts more than about 3 s late can still be outside. Re-run: GD-3 |
  | R9.2-GD3-GD4-RP-TIMEOUT | Game day 3, GD-4 step 4: `restore-point.sh` got no restore point in five attempts at 20 events per second, and writers were answered `503` | R8.5 | yes for GD-4 | fixed in v0.4.3 (pull request #236); not tried on staging. Re-run: GD-4 step 4 |
  | R9.2-GD3-GA2-ADMIN-URL | Game day 3, G-A2: the admin console sent its sign-in to the public host, where realm `master` is `404` | A.1 / R8.3a | yes for G-A2 | fixed in v0.4.3 (pull request #236), after that release's manual step (precondition 7); checked locally only. Re-run: G-A2 |
  | R9.2-GD3-SA4-SCRIPT | Game day 3, S-A4: `gd-browser.py sa4-remove` read the audit page before its rows were shown | R9.2 | no | fixed in v0.4.3 (pull request #236): it waits for the rows and for the not-found page. Re-run: S-A4 |
  | R9.2-LT2-REKEY-RACE | Load trial of 2026-12-29: `gd-browser.py rekey` printed `0 revoked, 1 created` for two of four tenants. Most likely it counted the keys before the page showed them. The old key stays active: fewer emails that day, one more at the next re-keying | R9.2 | no (section 1, "Re-keying") | open: to be fixed after game day 4, which uses v0.4.4's scripts |

## 11. Cleanup

After the last exercise of a session:

- receiver: every endpoint back to `/hook/ok` or disabled; generators ended
  (`systemctl list-units --type=scope | grep run-` shows none in `hr-gameday.slice`);
- host: no drill directory exists (GD-4 uses none; a leftover is a finding):
  `[ ! -e /run/hookrelay/drill-secrets ] && echo "no drill directory"`. The drill policy cannot be checked from the
  game day, because the Azure CLI for the storage account is out of its scope: a leftover policy is
  a provisioning-side finding of staging-deployment.md section 19, which deletes it;
  `find /run/hookrelay -maxdepth 1 \( -name '.restore.*' -o -name '.drill.*' \)` prints nothing (the
  scripts' copies of the backup secrets); `docker network ls --filter name=hookrelay-restore -q`
  prints nothing (no restore left its network);
  `tc qdisc show` inside Keycloak's namespace shows no `netem`; Keycloak connected to `data`;
- the temporary Keycloak administrator deleted;
- [staging-deployment.md, section 21](staging-deployment.md#21-host-security-egress-resources-and-health)
  passes again;
- lock and deallocate: [staging-deployment.md, section 22](staging-deployment.md#22-lock-and-deallocate).

After the whole game day: the two synthetic test users are deleted (P7; Keycloak SMTP stayed
disabled for the initial deployment and all of R9.2, and its bounded verification window, evidence
item E7, comes only after R9.2) through
the dashboard's account deletion (step F.7), which also deletes them in Keycloak and anonymises
their HookRelay rows; an owner whose organizations block the deletion deactivates them first (record
it). Check `kcadm.sh get users -r hookrelay -q username=gd-` lists nothing. GD-4's pre-restore volume
was removed in GD-4 step 10 right after the restore passed (G4-4), not here; the cleanup only checks
that the PostgreSQL volumes are as expected:

```bash
grep '^HOOKRELAY_PG_VOLUME=' /opt/hookrelay/deploy/.env.prod
docker volume ls --filter name=hookrelay-prod_postgres_data --format '{{.Name}}'
```

Expected: one volume, the one `HOOKRELAY_PG_VOLUME` names. A second one is a GD-4 run whose step 10
did not run (a failed restore keeps its volumes): leave it and record it for the conductor. The
synthetic
organizations may stay (staging only); the two staging identities and the staging store stay as they
are until the maintainer retires the environment, except after a run with a delegated conductor
(below).

**After a run with a delegated conductor (P11).** Section 1, [Delegated conductor](#delegated-conductor-p11),
item 3, applies. The agent first deletes the two synthetic test users, as above, headlessly; the
deactivation of `gd-tenant-a` to `gd-tenant-d` that the deletion needs first also revokes their
API keys (item 3, 6). In this order, it then:
1. runs `kcadm.sh get users -r hookrelay -q username=gd-` non-interactively with the temporary
   administrator (it lists nothing);
2. deletes that administrator and its `kcadm.config`;
3. runs the database count of item 3, 8.

The agent then deletes every file of file-captured values in its run environment: the tenants' keys and
endpoint secrets, the test users' passwords and addresses, the session cookies and the browser's
storage state, the mail links, the temporary administrator's password and the mailbox credential.
It records the UTC time, the number of files deleted and a listing that shows none remains, by
name only. Its last host step, before staging-deployment.md section 22 deallocates the last
session, removes its run key from `deploy`'s authorised keys on both hosts. The maintainer
then revokes, rotates and verifies the rest, item by item:

- the SSH key (the hosts' accounts and units checked at the next start);
- the synthetic test mailbox (password changed or mailbox deleted), and the absence of the
  temporary Keycloak administrator (checked in the database);
- the Azure credential (the Activity Log reviewed);
- the staging host age identity and the store's recipients (secret-compromise.md case 5, steps 2,
  3 and 5);
- the store values that reach beyond the staging hosts;
- the signing master keys and the synthetic tenants' keys, as item 3 states;
- the escrow of GD-6's retired key (signing-master-key-rotation.md step 5).

Each item goes into the access record (template, section 1) with its UTC time, who did it and how it
was verified, and the residual is listed. A rotation counts only when someone other than the agent
does it. Open items are listed in template section 9 until they are done.

## 12. Measurement-window review: Standard_B4s_v2

[deploy/azure/README.md, Operating](../../deploy/azure/README.md#operating) says "Measurement windows
(R5.4, R9.2): resize to `Standard_B4s_v2`". With 6 of 6 regional vCPUs in use and no quota increase
possible, the resize of `hr-staging` (2 to 4 vCPU) is impossible unless another VM gives up two vCPUs:
`hr-beta` must not be touched, and deleting `hr-staging-receiver` removes the game day's destination.
Deallocating does not free quota (maintainer, 2026-12-11).

**Finding: nothing requires the resize.**

- **R9.2's acceptance criteria** (plan, section H, 1 to 13) name no VM size. Criteria 3 to 13 are
  absolute (status codes, counts, alert firing, egress) or relative to this host's own baseline
  (criterion 5: B's p99 at most 2x baseline), so they are valid on any size that completes them.
- **Criterion 1** is the only one tied to R5.4. Its prediction comes from
  [capacity/README.md](../capacity/README.md): recovery from an outage of length `T` at ingest rate
  `r` takes `r*T/(d - r)` seconds, where `d` is the gross drain rate, plus at most
  `max-publish-backoff-seconds` (60 s) until the last backed-off rows are due again (section 6 of
  that document). The approved reference drain is B1's production cadence on the reference runner,
  **2,426 messages/s** (`main` @ `80496c8`, nightly run 46956926980); the only drill measurement is
  B5's laptop lower bound, at least 946 messages/s (non-reference).
- **R5.4's targets** apply to the reference environment only, and capacity/README.md forbids
  deriving host sizing from other machines; no R5.4 target is assessed on the staging host by R9.2's
  criteria.
- **Gates C and D** ask for drain "within approved target" and a benchmark report against the
  supported workload; neither names the staging size. The 3-hour drill that the capacity document
  places on staging is a separate capacity follow-up (P5, section 13).
- **G-A4** (memory headroom) is more valid on `Standard_B2s_v2` than on the larger size: the beta
  runs on `Standard_B2s_v2`.

**Decision P3 (maintainer, 2026-12-12): stay on `Standard_B2s_v2`.** Criterion 1's formula, fixed
before the day: `P = r*T/(d - r) + 60 s` with `d` = 2,426 messages/s, the measured ingest rate `r`
and the measured outage `T`; drained as C1 defines it; bound `1.5 * P`. At `r` = 20 per second and
`T` = 900 s (18,000 rows): `P` = 18,000 / 2,406 + 60 = **67.5 s**, bound **101 s**. GD-1a is a
diagnostic only. At the lower loads that PD-5 allows, the same formula gives:

| `L` | Rows after 15 minutes | `P` | Bound `1.5 * P` | Drain rate needed |
|---|---|---|---|---|
| 20 | 18,000 | 67.5 s | 101.2 s | about 457 messages/s |
| 15 | 13,500 | 65.6 s | 98.4 s | about 367 messages/s |
| 10 | 9,000 | 63.7 s | 95.6 s | about 263 messages/s |

Caveats recorded with the decision, for 20 per second:

- The criterion passes only if the staging host drains at about **457 messages/s or more**: the
  bound leaves 101 - 60 = 41 s for 18,000 rows, and 18,000 / 41 s + 20 = about 457 messages/s.
  GD-1a's `d_staging` shows on which side of that line the host is before GD-1 runs. In game day 3
  (v0.4.1) the backlog fell from 17,774 rows to 2 in about 85 s, inside the bound; C1's two-minute hold
  was then reset by small blips until 285 s. The hold level `H` replaces `S` for that reason (C1, amended
  2026-12-28).
- The data disk, not the CPU, was at its limit right after that, while the backlog's deliveries were sent:
  100 % of its 500 IOPS for four minutes (22:31 to 22:34 UTC), with the CPU at 35 to 39 %
  ([architecture.md, ADR-011](../architecture.md), amendment of 2026-12-27).
- The 60-second publish backoff dominates the prediction (60 of its 67.5 s), so the result mostly
  tests that backed-off rows are released on time, not the host's throughput.
- A credit pause (section 5) is long: at 48 credits banked per idle hour, regaining 30 to 90
  credits takes **75 minutes or more**.
- A start may grant only the initial 60 credits (the Bsv2 documentation states the initial and
  banked credits, not what a deallocation keeps); section 4 samples them every 5 minutes.

Alternatives considered and not chosen: calibrating `d` on staging (host-relative; would redefine
"the R5.4 prediction"), scaling R5.4's number by a measured staging-to-reference ratio (needs a
B1-equivalent run on the host, where no Gradle runs), resizing by deleting `hr-staging-receiver`
(no destination for the ledger) and touching `hr-beta` (forbidden).

## 13. Capacity follow-up: the 3-hour broker drill

Decision P5 (maintainer, 2026-12-12): the full B5 drill of
[capacity/README.md](../capacity/README.md#5-approved-targets) (3 hours at 50 events/s, 540,000
rows; drain within 60 minutes as the floor and 20 minutes as the target) runs as a **separate
session after the game day**, recorded as a capacity follow-up, not as R9.2 evidence. It starts
only with `CPU Credits Remaining` above 600, which after a start (60 initial credits, 48 banked per
idle hour) means about **11 hours of near-idle uptime** first. The per-project request limit (about
16.7 requests per second) needs four projects at 12.5 events/s each: two more synthetic
organizations and projects with one `/hook/ok` endpoint each (staging-deployment.md section 20),
four generators for 3 h 30 min in the shared slice (check its peak memory against the receiver
budget first), RabbitMQ stopped after 15 minutes for 3 hours, and the measurements of GD-1 (drain
with `gd-prom.py drain`, backlog peak, `HookRelayOutboxBacklogAgeCritical` firing, PostgreSQL bloat
with `SELECT n_dead_tup FROM pg_stat_user_tables WHERE relname = 'outbox_messages'`, broker memory
with `rabbitmqctl status`, the credit samples). Its result is labelled "non-reference: hr-staging
(Standard_B2s_v2)".

## 14. Decisions for game day 4 (accepted)

**All eight: Accepted (maintainer, 2026-12-28)**, in the reviewed wording, before slot 1 and before any
measurement of game day 4. The rules themselves are in the sections named here; this section keeps the
reasons and what was not chosen. No decision changes a verdict of an earlier game day.

Three texts of sections 1 to 13 also changed on 2026-12-28, because of what game day 3 left or showed; no
bound changed. The baseline's `LEASE_EXPIRED` and dead letters are counted from the baseline's start, not
over the whole database (section 6). GD-4 step 0 expects each organization name twice (section 1). S-A1
says what to record when the backend fetches no keys (section 8).

One rule was added on 2026-12-29, before slot 1, because of what the load trial of that day showed: `0 revoked, 1
created` from `gd-browser.py rekey` is recorded and is not a stop (section 1, "Re-keying"). Before, no text said what to do
with that line. No criterion, bound, order or exercise changed.

| ID | Decision | Status | In force in |
|---|---|---|---|
| PD-1 | C1's hold level is `H`, capped at 20 rows; time bound unchanged | Accepted (maintainer, 2026-12-28), on the condition of precondition 11, met on 2026-12-28 | C1 (section 2); sections 3, 4, 6; GD-1; precondition 11 |
| PD-2 | After GD-1's stop, GD-2 may start by rule; the stop and the FAIL stay | Accepted (maintainer, 2026-12-28) | RS-16 (section 1); GD-1, stop conditions |
| PD-3 | At most three `restore-point.sh` commands; no automatic fallback | Accepted (maintainer, 2026-12-28) | RS-9 (section 1); GD-4 step 4 and stop conditions |
| PD-4 | S-A4 is proved by this run's own audit entries, seen in the dashboard | Accepted (maintainer, 2026-12-28) | S-A4 (section 8) |
| PD-5 | The load is registered after the load trial | Accepted (maintainer, 2026-12-28); the value, 20 events per second, was [decided on 2026-12-29](https://github.com/Lord-Lava/hookrelay/issues/251#issuecomment-8184640877) | section 3, "Registered load"; precondition 10 |
| PD-6 | The email record of v0.4.1 counts in part; steps 3, 4, 5 and 9 are repeated | Accepted (maintainer, 2026-12-28) | precondition 3; P7 (section 2) |
| PD-7 | `R9.2-GD3-C5A-GAPS`: the trial's whole C5a verdict is the start gate; the defect is blocking | Accepted (maintainer, 2026-12-28); the gate was closed for v0.4.3 by the trial of that day and is **open** for v0.4.4 since the trial of 2026-12-29 | precondition 10; section 10, defects |
| PD-8 | `HookRelayDeadLetterAge` from old dead letters is the one named exception | Accepted (maintainer, 2026-12-28) | section 6 |

**PD-1, why.** In game day 3 the backlog fell from 17,774 rows to 2 in about 85 s (bound 101.2 s). Then blips
of 2 to 6 rows, the normal traffic of 20 events per second, kept restarting the 2 minutes, because the level
`S` was 1.05 rows: C1 gave 285 s. GD-1a showed the same with blips of 2 to 7 rows. By definition up to 5 % of the
baseline's own samples lie above `S`, so a healthy system in steady state often fails a hold of 9 samples too:
that rule compared a value for single samples with a condition on 2-minute windows. One blip in the baseline is
enough to raise `H` to its size, because it lies in about 7 % of the windows: `H` is close to the baseline's
highest value, and the cap of 20 rows (one second of ingest at 20 events per second) is what keeps it small.
Game day 3 would still have failed criterion 1, because of its eight `503`s.

**PD-2, why.** In game day 3 the stop came at 22:33:22 UTC, almost five minutes after the broker was back. The
host was healthy again ten minutes later, but the run waited until 06:12 UTC for the instruction to go on. The
rule saves hours and changes no result: the overall verdict is then already FAIL. *Not chosen:* letting the
generators run on after a refused request; it would need new, reviewed code and could not change the verdict.

**PD-3, why.** In game day 3 five of five attempts failed at 20 events per second, writers were answered `503`,
and the restore point was then taken with the writers stopped, on the maintainer's instruction. So nothing was
lost after the point, and the loss window was not exercised. v0.4.3's script tries for 60 s by itself and holds
writers up for about 250 ms per attempt; it has not run on staging. The longer load leaves more than 5 minutes
of writes after the point. *Not chosen:* approving the stopped writers in advance; it would make the exercise
easier exactly when the new script fails.

**PD-4, why.** In game day 3 the script read the page too early and failed. The scenario was recorded as PASS
from the database rows and a second look at the page, where each text was found six times; the count did not
show which entries were this run's. v0.4.3's script waits for the entries. The rule is stricter than before,
except for the one second reading: before, a delegated conductor stopped when the script failed.

**PD-5, why.** In game day 3 the baseline at 20 had no refused request. After the outage, while the backlog's
deliveries were sent, the data disk was at 100 % of its 500 IOPS for four minutes and eight requests got `503`;
GD-3 phase b had 115. Phase a's 4 events per second stay, because C5a's minimum numbers of gaps belong to them.
Every bound and formula stays (section 12 has the values).

**PD-6, why.** In the email code between v0.4.1 and v0.4.3 only the source of the default product name changed
(`git diff v0.4.1 v0.4.3 -- backend/src/main/java/com/hookrelay/notification`), but Spring Boot went from 4.1.2 to
4.1.4, and the backend's Resend key was replaced after game day 3. The sending domain, its DNS records and the
budget settings did not change. A broken key would otherwise first show in slot 6, in S-A4. (Added 2026-12-29:
between v0.4.3 and v0.4.4 neither that code nor Spring Boot changed.)

**PD-7, why.** Game day 3 had 27 counted gaps of 5,352 (class `other`), with starts up to 4.2 s late. The cause
is not proven. Slow commits are likely, but Azure's per-minute values do not show the disk at its limit in those
minutes (ADR-011), so v0.4.3's smaller disk use may help or not. Criterion 5, C5a and its classes stay
unchanged. A clean part 2 is one observation, not a promise. *Not chosen:* running the game day although it can
fail for a known defect; and allowing some late starts, because the bound of 50 % already includes tolerance and
moving it now would only make a known defect pass.

**PD-8, why.** About 1,200 dead letters of game day 3 are older than one day. Nothing in the product deletes them
while retention is off, and their organizations are deactivated. Game day 3 had the same alert from game day 2
and logged it as a deviation (`R9.2-V10`). *Not chosen:* deleting the rows by SQL, a change of the database by
hand for the sake of a quiet alert.
