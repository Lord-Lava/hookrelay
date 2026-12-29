# Game day evidence template (R9.2)

Copy this file to `docs/verification/GAME_DAY_<YYYY-MM-DD>.md` (the first day's UTC date) and fill
every `<...>` as the day runs. The procedure is
[staging-game-day.md](../operations/staging-game-day.md); the environment is
[staging-deployment.md](../operations/staging-deployment.md). Keep the section order: R9.3 re-checks
this record blind. Every number has the command that produced it; a value that could not be measured
says "not measured" and why. Never paste an API key, an endpoint signing secret, a SAS token, a
cookie, an identity, the storage account's name or the operator's address.

## 1. Environment

| Item | Value |
|---|---|
| Dates and sessions (UTC) | `<date, start-end per session>` |
| Conductor, operator (non-author), scribe | conductor: `<the maintainer, or the delegated agent the maintainer authorised (P11, amended 2026-12-16)>`; operator (non-author, P4 as amended 2026-12-15; the runbooks were written by the remediation agents): `<the delegated assistant the maintainer authorised, or the maintainer>`; scribe `<name>` |
| Authorisation (P4; P11 for a delegated conductor), recorded before slot 1 | `<the maintainer's written authorisation, quoted: the run (game day number and dates), the agent (the session started for the run, with no task of writing runbooks), the roles it covers (conductor, operator, or both), the candidate and N-1, its date; whether it also gives GD-4's authorisation G4-5 in advance (then quoted in section 4 as well); its author, UTC time and the link to its server-timestamped artefact (P11)>` |
| Release candidate | `<v0.4.4>` at `<commit, expected 3b8dbb86382c324a909077b69c906515773b61af>` (`git rev-parse 'v0.4.4^{commit}'`, equal to the runner's release table); Release run `<run id>`; N-1 `<v0.4.3>` at `<commit, expected 65194f8d>`; the upgrade's steps with their UTC times, `--recheck 13` `<20 checks, ALL PASS>` |
| Staging email (P7 as amended 2026-12-15) | EMAIL_PLAN.md E7 steps 1 to 10 recorded in `docs/verification/email-staging.md`: `<date, the release it ran on, the result of each step; for v0.4.4 (PD-6): steps 1, 2, 6, 7, 8 and 10 from the record of v0.4.1; steps 3, 4, 5 (one invitation to gd-tenant-c) and 9 repeated on v0.4.4, each with its UTC time and result>` |
| Preparation after an earlier run | realm `master`'s issuer (set by v0.4.3's manual step, only checked here) `<http://localhost:8081/realms/master>`; the test users' addresses changed `<UTC>`, the active organizations re-keyed `<UTC>`, no third set created; what the earlier run left (staging-game-day.md, preconditions 7 to 9) `<as listed, or the differences>` |
| Load and decisions | registered load `<events per second, per tenant>`, decided by the maintainer on `<date>` after the load trial `<link to its record; no trial number is evidence here>`; the start gate (PD-7): the trial's part 2 at that load `<counted_outside 0; verdict_from_export PASS if V1 and V3 hold; V1 and V3 hold>`; PD-1 to PD-8 accepted by the maintainer on 2026-12-28 (staging-game-day.md section 14) |
| Game day 3's hold level (PD-1, precondition 11), recorded before slot 1 | `<the lines samples, S (1.05) and H, with the source: Prometheus or the saved file; or "not computable", and then C1 is judged with S>`; `<UTC, by whom>` |
| Images (from the release assets) | backend `<ghcr.io/lord-lava/hookrelay@sha256:...>`, PostgreSQL `<...>`, Keycloak `<...>`, dashboard `<...>`; N-1 backend `<...>` |
| Signatures | `cosign verify` and `verify-attestation` results (staging-deployment.md section 6): `<six ok lines>` |
| SBOM, Trivy, Dependency-Check of the candidate | `<links to the release assets and the Verify run>` |
| Hosts | `hr-staging` (`Standard_B2s_v2`), `hr-staging-receiver` (`Standard_B2ts_v2`), resource group `hookrelay-staging`, `centralindia` zone 2; Docker `<version>`, Compose `<version>`, kernel `<uname -r>` |
| Clock offsets | `chronyc tracking` "System time": staging `<...>`, receiver `<...>` |
| Profile and switches | `SPRING_PROFILES_ACTIVE=prod`; the `ports` and `SPRING_PROFILES_ACTIVE` lines of `docker compose ... config`: `<...>`; fan-out, dispatcher and console `true`, retention `false` |
| Monitoring stack | Prometheus `172.33.0.10`, Alertmanager `172.33.0.20`, Grafana `172.33.0.30` of `deploy/compose.prod.yml` at the candidate (P1, pull request #95, ADR-040, merged in `262fa2f6`); `HOOKRELAY_ALERT_RECEIVER=private` with `compose.alert-private.yml` (receivers `page`, `ticket` and `heartbeat`, no integration; no `alertmanager-heartbeat-url`, no rule in `alert_heartbeat_targets`); SSH tunnel `-L 3000:172.33.0.30:3000 -L 9091:172.33.0.10:9090 -L 9093:172.33.0.20:9093` worked `<yes, or no and the fallback used>`; `HookRelayAlertingHeartbeat` active for `heartbeat` alone at the session start `<UTC>`; deploy smoke line `<...>`; `verify-egress.sh` `[NOT VERIFIED] inconclusive` route lines for `hr-obs` `<none, or the lines>` |
| Restore scripts | `scripts/backup/restore-host.sh` and `restore-point.sh` at the candidate (P9, pull request #97, merge commit `4548a12c`), run by restore-from-backup.md, step 3, with `--secrets-dir` left at its default `HOOKRELAY_SECRETS_DIR` (G4-2) and the secret-storage check of GD-4 step 3 `<exit 0>`; `.env.prod` keys `<count>` equal to the candidate's `.env.prod.example` (`same keys`), `HOOKRELAY_HOST_NAME=hr-staging`, `HOOKRELAY_PG_VOLUME` `<name before GD-4, expected hookrelay-prod_postgres_data-20261227T090556Z>`; loaded firewall the checkout's (`load-egress-policy.sh --verify-loaded`) `<...>`; `verify-egress.sh` restore-network probe `<blocked, restore_denied +n>` |
| Generators' slice | `MemoryMax=192M`; baseline `MemoryPeak` `<...>` |

**Access record (P11, a delegated conductor only; staging-game-day.md section 1, Delegated
conductor, item 3).** The grant is recorded before slot 1, and the revocation or rotation after the
run. Never write a key, fingerprint, token, account or subscription identifier, address or file path
here. A rotation counts only when someone other than the agent did it.

| Access | Kind and scope | Granted (UTC, by whom) | Window ended (UTC) | Revoked or rotated (UTC, by whom, how verified) |
|---|---|---|---|---|
| Agent environment | `<separate OS account, container or VM; its own Docker daemon or rootless Docker; it holds only the granted credentials>` | | | |
| SSH to both hosts from the allowlisted address | a key issued for the run | `<...>` | `<...>` | `<removed by the agent before the last deallocation (UTC); verified by the maintainer at the next start: authorised keys per account (counts and comments only), no new user, no new sudoers.d entry or unit, run key refused>` |
| Azure CLI: VM read, instance view, start, deallocate, auto-shutdown, CPU-credit metric; `hookrelay-staging` only; no run-command, extensions, VM access, network, storage or roles | `<a credential issued for the run; never the maintainer's sign-in (without one the run does not start)>` | `<...>` | `<...>` | `<credential and role assignment deleted by the maintainer; Activity Log of the window reviewed: every operation within the grant>` |
| Staging host age identity and the store's recipients | unlocks, renders, the store edits of GD-6 and G-A3 | `<...>` | `<...>` | `<secret-compromise.md case 5 steps 2, 3 and 5 by the maintainer, the laptop backup included; decryption with the old identity fails>` |
| Store values that reach beyond the staging hosts | `resend-api-key`, `keycloak-smtp-password`, `pgbackrest-repo1-azure-key` | held through the identity | | `<rotated by the maintainer, each with its UTC time>` |
| Signing master keys `<v3>` and `<v4>` | held through the identity (`<v4>` written by the agent in GD-6, so GD-6's rotation does not count) | | | `<rotated by the maintainer after the run, or residual>` |
| Synthetic tenants' API keys and endpoint signing secrets of the last session | held on the receiver's tmpfs and in the agent's 0600 files | | | `<keys revoked by the organizations' deactivation at cleanup (UTC, by the agent); verified by the maintainer: the api_keys count prints 0; endpoint secrets residual>` |
| Residual (accepted with P11) | during the window the agent could read every staging store value, the staging database and its backups; synthetic data only; case 5 step 4 not run beyond the rows above | | | `<the store values not rotated, by name>` |
| File-captured values (P11, amended 2026-12-16): tenants' API keys, endpoint secrets, test users' passwords and sign-in addresses, mail links (S-A4's invitation), session cookies and browser storage state, the temporary Keycloak administrator's password | `<kinds and count of files; mode 0600, outside any repository, in the run environment (no path); who wrote each (the agent, or the maintainer before slot 1 for the passwords and addresses); the Keycloak interfaces used (--password:env, KC_CLI_PASSWORD by name) and the maintainer's written acceptance of that exception (quoted, with its link; without it these steps were the maintainer's); the Playwright image digest, its configuration (trace, video, screenshot, HAR off) and the SHA-256 of the reviewed browser, mail and Keycloak scripts>` | `<UTC of each capture; superseded files deleted at each re-keying>` | | `<deleted by the agent at cleanup (UTC), with a name-only listing showing none remains>` |
| The synthetic test mailbox (never its address) and its read-only credential | `<set up by the maintainer before slot 1, not an alias of a personal or operator mailbox; the test users' addresses moved to it (emailVerified=true, P7's evidence) and their passwords set then; read-only at the provider, or opened read-only by the reviewed script (and the credential can do more)>` | `<...>` | `<...>` | `<password changed or mailbox deleted by the maintainer (UTC); credential file deleted by the agent at cleanup (UTC)>` |
| Temporary Keycloak administrator | `<each one created (UTC) and deleted at the end of its procedure or at cleanup (UTC), each followed by the agent's database count 0>` | | | `<the maintainer's database count of master-realm tmp-admin users at the next start: 0 (UTC)>` |
| Escrow of GD-6's retired key (signing-master-key-rotation.md step 5) | after the run, by the maintainer | | | `<UTC>` |
| Store edits (GD-6, G-A3) and no-view values (age identity, with the store's contents never read beyond unlock's render on the host; the run SSH key and Azure credential; the Grafana password; the Resend keys) | `<the method used; that no value of either class reached an output or the transcript; maintainer's in-run actions: none (any step done on written instruction, with its link)>` | | | |

**Pre-registered decisions (maintainer, 2026-12-12, amended 2026-12-15: P4, P7, C3 and G4-5, and
2026-12-16: P11 and C5a, and 2026-12-28: C1, P7 and PD-1 to PD-8; staging-game-day.md sections 2 and 14),
before any measurement:**

- P1 monitoring in the standard stack (pull request #95, ADR-040), private alert receiver on
  staging; P2 criterion 3 judged at
  the backend listener, Caddy's body-less 503 filed as R9.2-D2; P3 `Standard_B2s_v2`, no resize,
  credit pause below 30, GD-1a diagnostic only; P4 (amended by the maintainer on 2026-12-15) the
  non-author operator is the delegated assistant the maintainer authorises in writing for the run,
  or the maintainer; the operator attests the deviation log and the maintainer signs it;
  P5 the 3-hour drill is a separate capacity follow-up; P6 two-JVM evidence not executed (integration
  tests cited), carried to R9.3; P7 the test users created with kcadm and `emailVerified=true`,
  deleted at cleanup (Keycloak SMTP disabled for the initial deployment and all of R9.2, extended
  by the maintainer on 2026-12-13; its bounded verification window, E7, only after R9.2; amended
  by the maintainer on 2026-12-15: staging's backend email under EMAIL_PLAN.md milestone E7, steps
  1 to 10, before game day 3, while Keycloak SMTP stays off and its own window stays after R9.2);
  P8 G-A3 judged as re-sign-in without a password prompt, clean redirect,
  Keycloak session intact; P9 the scripted real restore `restore-host.sh` with `restore-point.sh`
  (pull request #97); P11 (added by the maintainer on 2026-12-16) the conductor may be the
  maintainer or a delegated agent authorised in writing for the run (one authorisation may cover
  both roles and give G4-5 in advance); a delegated conductor decides by rule only (any stop condition, blocking deviation or ambiguity
  about a destructive step stops the exercise; resumption only by a rule RS-1 to RS-16 or the
  maintainer's written instruction in a server-timestamped artefact; a question the procedure does
  not answer is a blocking deviation); elevated access for the run's window only, logged without
  values, revoked or rotated after the run; criterion 9 then rests on the agent's non-authorship and
  the maintainer's post-run signature, which stays required (P4).
- GD-4 decisions (staging-game-day.md, GD-4): G4-1 the restore scripts' default Compose command,
  Accepted (maintainer, 2026-12-12), re-checked against the merged pull request #95 on 2026-12-13
  (`main` @ `262fa2f6`: only Alertmanager differs) and on the host in GD-4 step 0
  (`services that differ: <alertmanager>`); G4-2 the host's full
  secrets directory `HOOKRELAY_SECRETS_DIR`, no drill directory, Changed (maintainer, 2026-12-12);
  G4-3 no destroy step, Accepted (maintainer, 2026-12-12); G4-4 the pre-restore volume removed
  right after the restore passes (GD-4 step 10), Changed (maintainer, 2026-12-12); G4-5 GD-4 runs
  on staging exactly as written, with the maintainer's written authorisation recorded before step 0,
  Added (maintainer, 2026-12-15).
- C1 (amended by the maintainer on 2026-12-28) drained: `sum(hookrelay_outbox_backlog)` at or below the
  hold level within `1.5 * P` and staying there for 2 minutes, `P = r*T/(d - r) + 60 s`, `d` = 2,426
  messages/s. The hold level is `H`, the p95 of the baseline's 2-minute maxima, or `S`, the p95 of its
  samples, when `H` is above 20 rows or precondition 11 is not met.
- C2 TTA: condition-true to firing, against `for` + 30 s; TTD: injection to condition-true. Evidence:
  Prometheus's `activeAt`, Alertmanager's `startsAt`, `updatedAt` and receiver (`alerts.log`).
- C7 restore to the named restore point `<gd4-tb-r2>` (a new name for every run), taken by `restore-point.sh` with the counts in one
  transaction; `restore-host.sh --target-name --expected`; counts equal (the report's `comparison`
  `exact`, no problem); checksum = `pgbackrest verify` (`repository_verified` `true`) plus the
  recorded SHA-256 of the backup manifest (`backup_manifest_sha256`).
- C3 (added by the maintainer on 2026-12-15) a GD-2 `500` meets the contract, as a conforming
  sample, only as a COMMIT case: a `500 application/problem+json` without `BODY-LEAK` (where the
  sample records them) whose
  `requestId` has, in order, Hikari's `marked as broken because of SQLSTATE(<state>)` (a
  server-shutdown or lost-connection state), `JdbcTransactionManager`'s `Commit exception overridden
  by rollback exception` (`JDBC commit;`) and `ApiExceptionHandler`'s `Unexpected exception while
  handling a request` (`TransactionSystemException`), matched by `X-Request-Id` (probe) first, then
  by time (generators, edge sampler). An unmatched `500` or an `OTHER-500` of the helper fails
  criterion 3.
- C5a (added by the maintainer on 2026-12-16) GD-3's phase a sends tenant A 4 events per second
  (`gen a 4 600 gd3a`; phases b and c `L / 2` of the registered load, `gen a $half 900 gd3bc`), so `a1`'s nominal retry demand
  stays at 16 attempts per second, within the start limit of 20 per second per project on one
  instance (production defaults unchanged). Every phase-a gap is judged against D-04 with the
  unchanged bound; each outside gap is classed from its due time (`nextAttemptAt` of the backend's
  `Delivery attempt finished` line) as `due_unknown`, `early`, `schedule`, `start_rate` or `other`,
  and only `start_rate` is excused. In this order: FAIL on any other outside gap, an early start, a
  `LEASE_EXPIRED` attempt of A's project in phase a or a missing attempt number (V5); NOT MET when
  a check fails (V1 the generator, V2 no other endpoint of A's project, V3 one instance on the
  default dispatcher and retry settings, V4 at least 2,000, 1,800 and 600 judged gaps of steps 1 to
  3, V6 a complete backend log) or when the excused and excluded gaps exceed 1 % of the gaps;
  otherwise PASS.

| Decision record | Value |
|---|---|
| Registered load `L` (PD-5) | `<20, 15 or 10>` events per second, `<L / 2>` per tenant |
| Baseline `S`, `H` and hold level (C1), recorded before GD-1, and their queries | `<S, H, hold level: H, or S when H is above 20 rows>` |
| GD-1 `r`, `T`, `P`, bound | `<...>` |
| GD-1a `d_staging` (diagnostic) | `<...>` |
| GD-4 restore point name, LSN, `T_b` and WAL segment (the `restore-point:` line), backup label `LABEL` | `<...>` |

## 2. Baseline (30 minutes, `<start>` to `<end>`)

| Measure | Tenant A | Tenant B | Command |
|---|---|---|---|
| Generator statuses | `<{"202": n}>` | `<...>` | `histogram gen-baseline-<t>.json` |
| End-to-end p50 / p99 (ms) | `<...>` | `<...>` | `gd-ledger.py` |
| Missing, duplicates, invalid signatures | `<0, 0, 0>` | `<...>` | `gd-ledger.py` |
| Steady-state outbox backlog | `<rows>` | | `sampler.log` |
| `LEASE_EXPIRED` attempts, dead letters | `<0, 0>` | | SQL of section 6 |
| CPU, memory (peak) | `<...>` | | `resources.log` |
| CPU credits at start and end | `<...>` | | `az monitor metrics list` |

## 3. Exercises

Repeat this block per exercise and per re-run (a re-run is a new block; nothing is overwritten).

### GD-<n> <title> (run <k>)

- Preconditions checked at `<UTC>`: backlog `<...>`, alerts `<none firing besides HookRelayAlertingHeartbeat and, under section 6's exception, HookRelayDeadLetterAge>`,
  the exception's query `<old dead letters, 0>`, cooldown `<minutes>`.
- Timeline:

  | UTC | Actor | Command or observation | Output (trimmed) |
  |---|---|---|---|
  | `<T0>` | conductor | `<injection command>` | `<...>` |

- Measurements:

  | Measure | Value | Bound | Result | Source |
  |---|---|---|---|---|
  | TTD per rule (T0 to condition true) | `<rule: s>` | | | `gd-prom.py tta` |
  | TTA per rule (condition true to firing) | `<rule: s>` | `for + 30 s` | | `gd-prom.py tta` |
  | First visible change | `<s>` | | | `sampler.log` line `<...>` |
  | TTR | `<s>` | | | |

- GD-2 only, C3 COMMIT cases (`gd2_commit_cases` and the match): every `500` with its source (probe
  `rid=`, or generator `seq` and `startedAt`), its matched `requestId`, the SQLSTATE and the UTC times
  of lines (a), (b) and (c): `<none, or one row per 500>`; `OTHER-500` lines `<none>`; unmatched
  `500`s `<none>`; COMMIT cases no sample matched `<none, or the list>`; ERROR lines by logger,
  message and `error.type` `<the helper's counts>`.
- GD-3 only, C5a (phase a, `gd-attempts.py` with the phase-a arguments): generators `<gd3a: rate
  4, durationSeconds 600, records n, statuses; gd3bc: rate L / 2, durationSeconds 900, records n,
  statuses; B gd3: ...>`; backend instances `<1>`; environment key names
  `<DELIVERY_DISPATCHER_ENABLED, HOOKRELAY_DELIVERY_DISPATCHER_INSTANCEID only>`; entrypoint and
  command `<...>`; backend log captured at `<UTC>`, first line `<log_first_timestamp>`;
  `d04_gaps_by_step` `<within and outside per step>` against the floors 2,000, 1,800 and 600;
  `other_endpoint_starts_of_project` `<0>`; `lease_expired_attempts_of_project` `<0>`;
  `d04_cycles_skipped_numbering_gap` `<0>`; `a1` and project starts `<endpoint_starts,
  project_starts>`, most in one UTC second `<endpoint, project>`, most in any one-second window
  `<n>`, UTC seconds at or above the limit `<n>`; lateness min, p50, p99 and max `<s>`, over 1 s
  `<n>`, early starts `<n>`, gaps without a due time `<n>`; `outside_attribution` `<due_unknown,
  early, schedule, start_rate, other>`; `counted_outside` `<0>`; `excused_and_excluded` `<n>` of
  `excused_ceiling` `<n>`; each outside gap `<delivery, step, gap, lateness, project starts in the
  last second and per second while due, class; or none>`; `verdict_from_export` `<...>`; phase a's
  part `<PASS / FAIL / NOT MET, with the rule that decided it>`.
- Runbooks executed by the operator: `<list>`; deviations: `<IDs>`.
- Result for the criteria of this exercise: `<PASS/FAIL with the evidence line>`.

### Rule-based stop log (P11, a delegated conductor only)

One row per stop, in time order, across all exercises (staging-game-day.md section 1, Delegated
conductor, item 2). A resumption names its rule (RS-1 to RS-16) or quotes the maintainer's written
instruction with its author, UTC time and the link to its server-timestamped artefact; without
either, the run did not resume.

| UTC | Exercise, step | Condition (section 5 item, exercise stop condition, blocking deviation, or ambiguity about a destructive step) and the output that showed it | Actions taken (recovery command, section 5 actions) | Resumption basis | Resumed (UTC, new block) |
|---|---|---|---|---|---|
| `<...>` | `<...>` | `<...>` | `<...>` | `<RS-n; or the instruction, quoted, with its link; or none>` | `<...; or not resumed>` |

## 4. RPO, RTO and duplicates

| Item | Value | Command |
|---|---|---|
| GD-4 written authorisation (G4-5), recorded before step 0 | `<the maintainer's text, quoted, its author and UTC time; or none, and GD-4 not run>` | GD-4, authorisation record |
| GD-4 backup label, restore point and `T_b`, `T_stop` | `<...>` | GD-4 steps 4 and 5 |
| Restore exit and report `status`, `mode`, `recovery_target` | `<0, PASS, name, gd4-tb-r2>` | GD-4 step 6 |
| Report `set` and `backup_label` (both `LABEL`) | `<...>` | GD-4 step 6 |
| Report `repository_verified` (`pgbackrest verify`), `backup_manifest_sha256` | `<true, sha256>` | GD-4 step 6 |
| Report `comparison`, `problems`, counts equal the restore point's manifest | `<exact, [], True>` | GD-4 step 6 |
| Report `volume`, `previous_volume` | `<new volume (hookrelay-prod_postgres_data-UTC), previous volume>` | GD-4 steps 6 and 9 |
| Report `timeline`, `history_archived`; `last_archived_wal` of the new timeline | `<3, true, 00000003...>` | GD-4 steps 6 and 9 |
| Report `started_at`, `restored_at`, `finished_at`, `rto_seconds`, `rto_ends_at`, `state` | `<..., full_backup, switched>` | GD-4 step 6 |
| `.restore.*` leftover check after the restore (the `find` of step 6) | `<nothing, or the finding>` | GD-4 step 6 |
| Restore log and report hygiene: pattern grep counts (`restore.log`, `restore-report.json`) | `<0, 0>` | GD-4 step 6a |
| Restore log and report: value-free counts per secret file (`pgbackrest-repo1-cipher-pass`, `pgbackrest-repo1-azure-key`), whole value, first 16 and last 16 characters | `<all 0; or NOT CHECKED and why>` | GD-4 step 6a |
| Outbox reconciliation: candidates per project, `UPDATE` counts | `<...>` | GD-4 step 7 |
| `deploy.sh` after the restore, `T_ready` | `<exit 0, UTC>` | GD-4 step 8 |
| RTO (`T_stop` to `T_ready`: before the script, the script's `rto_seconds`, reconciliation and `deploy.sh`) | `<s = s + s + s>` against 7,200 s | GD-4 steps 5 to 8 |
| `restore-point.sh` commands (RS-9, at most three) | `<number, --lock-wait of each, output; ingest 503s during them>` | GD-4 step 4 |
| RPO: events lost, and `T_stop - T_b` | `<n events, s; or, when the point was taken with the writers stopped on a written instruction: "restore under load" and the loss window not measured>` | GD-4 steps 4, 5 and 9 |
| Pre-restore volume removed (G4-4): the four conditions held, the guard's line, `removed <volume> at <T_RM>`; from then on no rollback copy exists | `<volume, T_RM, by whom; or NOT removed and why>` | GD-4 step 10 |
| Duplicates per exercise and endpoint | `<...>` | `gd-ledger.py` |

## 5. Alert inventory

Copy the table of staging-game-day.md section 9 and add, per rule: fired live (UTC) or in
`promtool`, `activeAt` and TTD, `startsAt` and TTA, `updatedAt`, back to inactive (UTC), routed receiver
(Alertmanager), `runbook_url` resolves.

## 6. Identity scenarios

| ID | Run (UTC) | Observed | Expected (phase-a-identity.md section 8) | Result |
|---|---|---|---|---|
| S-A1 to S-A5, G-A1 to G-A4 | `<...>` | `<...; S-A4 (PD-4): 403 after the lowering, the not-found page, and role changes and removals on the audit page before and after: exactly one more of each>` | `<...>` | `<...>` |

## 7. Deviation log (attested by the operator, signed by the maintainer)

| ID | UTC | Runbook, section | Runbook says | Operator had to | Blocking | Owner step | Fix PR | Re-run |
|---|---|---|---|---|---|---|---|---|
| `R9.2-V1` | (preparation) | plan, Step R9.2 F.2 | tenants A and B provisioned by SQL | tenants created in the dashboard with the console API (README: SQL is break-glass only) | no | plan | | |
| `R9.2-V2` | (preparation) | plan, Step R9.2 F.4 | GD-1 to GD-7 in order | GD-1a added; S-A1 to S-A5 before GD-4; GD-5's synthetic triggers after GD-7 (staging-game-day.md section 6) | no | plan | | |
| `R9.2-V3` | (preparation) | plan, Step R9.2 F.4, GD-7 | clients see only connection errors or `503` during the restart window | `502` accepted as well: while the backend container is replaced, Caddy answers `502` for a request it cannot hand to any backend (connection refused) and `503` once the readiness check fails; both are the proxy's answer for a backend that is briefly absent, not an application error (staging-game-day.md, GD-7) | no | plan | | |
| `R9.2-V4` | (preparation) | plan, Step R9.2 F.4, GD-5 | `HookRelayTargetDown` fired live by GD-7's restart window | fired by a synthetic trigger after GD-7 (`compose stop backend` for 4 minutes): the rule needs `up == 0` for 2 minutes, and GD-7's graceful restart is ready again within 60 s, so it cannot fire there and must not (staging-game-day.md, sections 7 GD-5 and 9) | no | plan | | |
| `R9.2-V<n>` | | | | | | | | |

Operator attestation: `<operator>`, `<UTC date>`: this log records every ambiguity, missing step and
changed step of the runbooks I executed in this run. With a delegated conductor (P11), also: in this
session, started for this run with no task of writing runbooks, I wrote and edited none of these
runbooks; every question that the procedure's text did not answer is a blocking row of this log;
and the stop log (section 3) lists every stop and the basis of every resumption.

Maintainer signature (P4, amended 2026-12-15): I authorised this operator for this run before slot
1, have read every row of this log, agree with each row's blocking or non-blocking classification,
and know of no ambiguity, missing step or changed step of the runbooks executed that it omits.
`<name>`, `<UTC date>`.

## 8. Defects

| ID | Observed (command, output) | Severity | Owner step | Blocking | Fix PR | Re-run |
|---|---|---|---|---|---|---|
| `R9.2-D1` | `unlock.sh` passes only `HOOKRELAY_ENV_FILE` to `deploy.sh` (`systemd-run --setenv`), so `HOOKRELAY_REQUIRE_SIGNATURE` cannot be set; no pinned cosign on the host (found in preparation) | medium | R8.2 / R8.4b | no for R9.2; before paid production | | |
| `R9.2-D2` | Caddy's body-less 503 without `Retry-After` once readiness fails; fixed since v0.4.1, confirmed in game day 3 (GD-2 edge samples of this run: `<distribution>`) | resolved | R8.3 | no (P2) | merged before v0.4.1 | `<GD-2>` |
| `R9.2-D3` | no scripted real restore and no named-target restore (found in preparation) | high for GD-4 | R8.5 / R8.6 | yes for GD-4 | #97 (merged 2026-12-12) | game day 3 (PASS, writers stopped for the restore point); `<GD-4 run>` |
| `R9.2-GD3-GD1-POOL` | `503`s when slow commits used up the connection pool (game day 3, GD-1 and GD-3) | high | R5 | yes for GD-1 | #234, #236 (v0.4.3) | `<GD-1, GD-3>` |
| `R9.2-GD3-C5A-GAPS` | retry gaps outside D-04 of class `other` (game day 3, GD-3 phase a) | high | R3 | yes, until a GD-3 has no counted gap (PD-7) | changed in v0.4.4; the load trial of 2026-12-29 had no gap outside (not evidence) | `<GD-3>` |
| `R9.2-GD3-GD4-RP-TIMEOUT` | no restore point under load (game day 3, GD-4 step 4) | medium | R8.5 | yes for GD-4 | #236 (v0.4.3) | `<GD-4 step 4>` |
| `R9.2-GD3-GA2-ADMIN-URL` | the admin console could not sign in through the SSH tunnel (game day 3, G-A2) | medium | A.1 / R8.3a | yes for G-A2 | #236 (v0.4.3), with v0.4.3's manual Keycloak step | `<G-A2>` |
| `R9.2-GD3-SA4-SCRIPT` | the S-A4 script read the audit page too early (game day 3) | low | R9.2 | no | #236 (v0.4.3) | `<S-A4>` |
| `R9.2-LT2-REKEY-RACE` | `gd-browser.py rekey` can print `0 revoked, 1 created` although an old key is active (load trial of 2026-12-29); in this run: `<the four lines>` | low | R9.2 | no (staging-game-day.md, section 1, "Re-keying") | open: after game day 4 | |
| `R9.2-D<n>` | | | | | | |

## 9. Not executed or not measured

| Item | Why | Owner |
|---|---|---|
| Live two-JVM dispatcher evidence (P6) | `compose.prod.yml` runs one backend; the cross-instance guarantees are covered by `TwoInstanceClaimExclusivityIntegrationTest` and `CompletionTriggeredDispatchIntegrationTest` | R9.3 |
| The 3-hour broker drill (P5) | a separate capacity follow-up session | capacity follow-up |
| Revocation and rotation after a run with a delegated conductor (P11), items still open | `<none, or each open item of the access record (section 1)>` | maintainer |
| `<...>` | | |

## 10. Criteria (plan, Step R9.2, section H)

| # | Criterion | Result | Evidence |
|---|---|---|---|
| 1 | GD-1 durability (0 non-202, readiness up, drained as C1, amended on 2026-12-28, within `1.5 * P`, every event in the ledger) | | `<drain with the hold level; for the record, drain with S>` |
| 2 | GD-1 detection (TTA as C2 within `for` + 2 scrapes, reset after drain) | | |
| 3 | GD-2 contract (100 % of at least 100 samples 503 problem+json with Retry-After, 0 status 500 other than a C3 COMMIT case, RestartCount 0; at the backend listener, P2) | | `<the C3 COMMIT cases and their matches>` |
| 4 | GD-2 recovery (readiness within 60 s, 0 stale IN_PROGRESS after 2 min, DLQ unchanged) | | |
| 5 | GD-3 isolation (B p99 at most 2x baseline in a, b, c; 0 LEASE_EXPIRED in b; A's gaps within D-04 plus or minus 50 %, phase a as amended on 2026-12-16, C5a) | | |
| 6 | GD-3 ordering (0 overlapping requests per endpoint) | | |
| 7 | GD-4 restore (exit 0, checksum as C7: `repository_verified` and `backup_manifest_sha256`; counts equal the restore point's: `comparison` `exact`; Flyway, keys, replay, RTO including `deploy.sh`, RPO) | | |
| 8 | GD-5 alerts (every rule fired live or in promtool; every runbook_url resolves) | | |
| 9 | GD-6 runbooks (nine, by a non-author as P4 amended, 0 blocking deviations after fixes; log attested by the operator and signed by the maintainer; with a delegated conductor, P11, the non-author property rests on the agent's non-authorship and the maintainer's signature: not met without it) | | |
| 10 | GD-7 egress (metadata, RFC 1918 and ULA refused; public 443 allowed; 9090 closed outside) | | |
| 11 | GD-7 drain (restart-attributed LEASE_EXPIRED 0 or explained) | | |
| 12 | Hygiene (the grep of staging-game-day.md section 10 finds nothing) | | `<command and "matches: 1">` |
| 13 | Defects (all filed with owner step IDs; blocking ones fixed and re-run) | | |

**Overall:** `<PASS | CONDITIONAL PASS | FAIL>` under the plan's rule (PASS: 1 to 13; CONDITIONAL
PASS: 1 to 7 and 10 to 12, and at most two non-blocking deviations under 8, 9 and 13 fixed in
open, linked pull requests with a dated re-run; FAIL: any 500 under the database outage other
than a C3 COMMIT case, any missing event after the broker's recovery, any successful egress probe, a failed restore, or a
runbook a non-author could not complete).

Gate C/D link text for the orchestrator: `<one paragraph>`.
