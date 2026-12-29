# Staging load trial of 2026-12-29

The second run of [staging-load-trial.md](../operations/staging-load-trial.md), on staging with v0.4.4, which was
upgraded from v0.4.3 earlier in the same session. Every number comes from the operator's report of the session.

**Nothing in this file is evidence for a game-day criterion, good or bad** (staging-load-trial.md,
section 3). It gives only the reason for the start decision and the load of game day 4.

**Result.**

- **Part 1 at 20 events per second: passed.** Levels 15 and 10 were therefore not run.
- **Start gate (PD-7) at level 20: open.** All 5,445 judged retry gaps lay within their bands: `counted_outside` 0,
  `verdict_from_export` `PASS if V1 and V3 hold`, V1 and V3 PASS.
- **The load of game day 4: 20 events per second,** 10 for each tenant, as the operator proposed. Decided by the
  maintainer on 2026-12-29 (UTC), before slot 1 ([decision](https://github.com/Lord-Lava/hookrelay/issues/251#issuecomment-8184640877))
  and registered in [staging-game-day.md, section 3](../operations/staging-game-day.md#3-session-setup).
- **Not done in this session:** the move of `gd-owner` and `gd-member` to the synthetic test mailbox, and email
  step 5. The maintainer did both later that day, after the trial
  ([email record, section 6](email-staging.md)).

## 1. Session

| Item | Value |
|---|---|
| Release | v0.4.4, `3b8dbb86382c324a909077b69c906515773b61af` (N-1 v0.4.3, `65194f8df59c4786439733ace07385b94a91750b`) |
| Procedure documents | `main` at `b3f1dbf02d9d87df1c848091bb7ea42ac263e81f` |
| Session (UTC) | 2026-12-29, 07:41:05 to 11:35:58 |
| Who ran it | the operator's assistant (an agent), with the maintainer's own access. This is an exception to P11, item 3, for this upgrade and trial only |
| Authorisation | the maintainer, chat message of 2026-12-29T07:40:45Z: "Do the upgrade and the load trial in this document today, with my access. This exception to P11, item 3, is for this upgrade and trial only. Use only the existing users and organizations." It confirms both release commits of the first row and approves in advance the upgrade questions that match the document. A second message of 09:20:30Z: "finish everything end to end no need to wait for me on anything do whats appropriate" |
| Upgrade from v0.4.3 to v0.4.4 | dump of Keycloak's database `keycloak-20261229T085642Z` (259,729 bytes); Docker drop-in loaded (`2min 30s`); `verify-egress: every expectation met`; section 13 `ALL PASS` (19 checks, 09:25:39Z), `--recheck 13` `ALL PASS` (20 checks, 09:26:23Z); RabbitMQ 4.4.2; Keycloak's two temporary directories `uid=1000,gid=0,mode=0700`. Going back was not needed |
| Hosts | `hr-staging` (`Standard_B2s_v2`) and `hr-staging-receiver` (`Standard_B2ts_v2`). Clocks at 08:51Z 0.000002240 s and 0.000000593 s fast, leap status normal on both |
| Test data | the existing users, the four active organizations (each name twice: one active, one deactivated) and five endpoints. New keys once, 09:26:46Z to 09:27:02Z, and five new endpoint secrets by 09:27:26Z. Count of `tmp-admin`: 0 |
| Acceptance check (staging-deployment.md, section 20) | `DELIVERED`, one attempt `SUCCEEDED` with `200`, one ledger line, signature valid |
| Emails | budget of the day 20 before the new keys, 9 after them and at the end. Backend log counts (email step 9): 0, 0 and 0 |
| Alerts | start: `HookRelayAlertingHeartbeat` firing, `HookRelayDeadLetterAge` pending (PD-8's query: `2419\|0`). In part 1 `HookRelayDispatchLagWarning` fired at 10:11:23Z and cleared at 10:26:33Z. End: the first two only |
| End | 80,400 deliveries since 09:29:00Z, all `DELIVERED`; 579,358 outbox rows, all `PUBLISHED`; no generator or sampler running; hosts locked and deallocated at 11:35:58Z; the 19:00 UTC auto-shutdown stayed on |

Game day 3's hold level (precondition 11 of the game day) was read on 2026-12-28 and not again.

## 2. Results

Times are UTC on 2026-12-29. Only level 20 ran.

| Item | Level 20 |
|---|---|
| Part 1: start, T0, T1, end | 09:29:35, 09:49:37, 10:04:35 (898 s; the container started at 10:04:36.796), 10:24:35. `wait_terminal` reached 0 at 10:26:10, from 2,142 open deliveries at 10:24:53 |
| Part 1: requests, answers, request errors | 66,000 (33,000 per tenant), all `202`; 0 errors, 0 torn lines |
| Part 1: pool timeouts, most waiting threads, longest wait | 0, 0 (one sample of the sampler had 1, at 10:00:00), 0.0601 s |
| `S`, `H`, hold level (09:34:35 to 09:49:35) | 1.05, 4.0, 4.0 rows |
| Drain to 20 rows, to the hold level (C1), to `S`; bound | 45 s each (10:05:20); bound 101.2 s (`P` 67.5 s) |
| IOPS consumed, steady state: average, highest minute | 25.39 %, 34.00 %; 14 points, 0 minutes at 95 % or more |
| IOPS consumed, outage and drain: highest minute, minutes at 95 % or more | 59.00 % (10:21 and 10:22), 0; 32 points |
| Azure, part 1: most write operations per second, queue depth, latency | 464.33 (10:07), 9.47 (10:22), 22.912 ms (09:36) |
| `disk.log`: highest `writes_s`, `write_ms`, `busy_pct` | part 1: 550 (10:05:55), 102 (09:36:22), 100 (10:20:51). Part 2: 407 (10:51:44), 80 (11:31:12), 100 (10:47:08) |
| Commits over 1 second | part 1: 0; part 2: 0 |
| Other statements over 1 second | part 1: the trial's own `SELECT count(*)`, 1,118.323 ms (10:24:53). Part 2: one claim query (`WITH heads AS`), 1,210.228 ms (10:51:10.783), and the trial's own `SELECT count(*)`, 1,025.602 ms (10:51:37.986) |
| Checkpoints | part 1: 09:31:34 to 09:45:04 (809.4 s, sync 0.213 s), 09:46:34 to 10:00:04 (809.7 s, sync 0.049 s), 10:01:34 to 10:15:04 (810.1 s, sync 0.149 s), 10:16:34 to 10:30:04 (809.8 s, sync 0.009 s). Part 2: 10:46:34 to 11:00:04 (809.6 s, sync 0.010 s), 11:01:34 to 11:15:04 (809.7 s, sync 0.006 s), 11:16:34 to 11:21:17 (282.8 s, sync 0.005 s), the next from 11:31:34 |
| Part 2: T0, phase b, phase c, `wait_terminal` 0 | 10:36:32, 10:46:33, 10:51:33, 11:31:37. Backend log of phase a: 10:36:32 to 10:47:33, 23,999 lines |
| Part 2: requests, answers, request errors | 14,400 (2,400, 9,000 and 3,000), all `202`; 0 errors, 0 torn lines |
| Part 2: pool timeouts, most waiting threads, longest wait | 0, 0, 0.0179 s |
| Part 2: gaps within, outside, `counted_outside` | 5,445 (step 1: 2,359, step 2: 2,128, step 3: 958), 0, **0** |
| Part 2: classes | 0 in each; excused and excluded 0 (ceiling 54), no step below its minimum, 0 without a due time, 0 early, 0 partial, 0 numbering gaps |
| Part 2: lateness minimum, p50, p99, maximum; starts over 1 s late | 0.0023 s, 0.1752 s, 0.7228 s, 1.0976 s; 10 |
| Part 2: gaps of step 1 (band 5 to 15 s): minimum, p50, p99, maximum | 5.013 s, 9.047 s, 12.392 s, 12.921 s (2.079 s below the limit) |
| Part 2: gaps of step 2 (band 30 to 90 s) | 30.013 s, 56.182 s, 85.128 s, 85.287 s (4.713 s below) |
| Part 2: gaps of step 3 (band 150 to 450 s) | 150.052 s, 259.223 s, 438.084 s, 445.482 s (4.518 s below) |
| Part 2: project starts, most in a UTC second and in a sliding second | 20 (29 seconds with 20 or more), 21 |
| Part 2: `verdict_from_export`, V1, V3 | `PASS if V1 and V3 hold`, PASS (rate 4, 600 s, 2,400 records), PASS (one backend) |
| Part 2: `LEASE_EXPIRED`, overlaps | 0, 0 |
| Part 2: tenant B, delivered, p50, p99 | phase a: 5,990 of 5,990, 763.4 ms, 1,216.8 ms. Phase b: 3,000 of 3,000, 845.1 ms, 2,133.4 ms. Phase c: 10 of 10, 819.7 ms, 1,048.4 ms. 0 missing, 0 duplicates, 0 invalid signatures |
| Part 2: tenant A | 5,400 `DELIVERED` (phase a 2,396, phase b 2,984, phase c 20), 30 of them after an attempt with `TOTAL_DEADLINE_EXCEEDED`. Receiver ledger: 7,842 requests answered `503`, 5,370 on the normal path, 30 on the slow one |
| CPU credits | part 1: 132.94 (09:29) to 146.69 (10:23); part 2: 153.47 (10:36) to 175.42 (11:26). Part 2's highest 5 minutes of IOPS consumed: 42.2 % (10:46) |
| Lowest available memory, host and receiver | part 1: 5,388 and 417 MiB; part 2: 5,360 and 422 MiB |
| Generators' slice, peak | part 1: 135,716,864, part 2: 139,759,616 of 201,326,592 bytes |
| **Result** | **part 1 passed; start gate open** |

**Compared with the trial of 2026-12-28 on v0.4.3** ([record](LOAD_TRIAL_2026-12-28.md)), at the same level: that
trial had one gap outside, 26 starts more than 1 s late and a highest lateness of 1.8406 s; this one had none,
10 and 1.0976 s. v0.4.4 changes how long a retry waits, not how punctually it starts, and each release had one run.
So the difference in lateness proves nothing about the release. What the change adds is room: 1.308 s late, as the
gap of 2026-12-28 was, now stays inside the band.

**Close-out** (11:32Z, before the lock): only SSH and Caddy listened; the egress policy verified, 60 counters;
`deploy.sh --check` valid; all 9 containers running without a restart, read-only, without capabilities, not as
root; 5,449 MiB available, no swap; the system disk 54 % and the data disk 8 % full; readiness and liveness
`200`. Held packages: `containerd.io`, `docker-ce`, `docker-ce-cli`, `docker-compose-plugin`. No drill directory,
no restore file and no restore network; one PostgreSQL volume, that of 2026-12-27.

## 3. Differences from the documents

1. The maintainer's own Azure sign-in and SSH key were used, as authorised, not a run key and a run
   credential (P11, item 3).
2. The operator's own wrapper stopped the upgrade script at 09:01Z: it took the output line
   `render-secrets: rendered postgres-superuser-password` for a password question. The deployment on the host
   ran on by itself and finished at 09:02:24Z. After the maintainer's second message the operator started
   `--upgrade` again, and it finished at 09:25:41Z with every check passed.
3. The test users were not moved to the synthetic mailbox before the new keys were made, and email step 5 did not
   run (staging-game-day.md, preconditions 3 and 8). Both stay with the maintainer.
4. `gd-browser.py rekey` printed `0 revoked, 1 created` for `gd-tenant-a` and `gd-tenant-b`, and `1 revoked, 1
   created` for the other two. The database showed two active keys each for `a` and `b`. The step was not
   repeated, because it sends emails; the new keys were used. **Most likely cause:** the script counts the page's
   "Revoke" buttons as soon as the heading is visible and does not wait for the table's rows, so it can count 0
   (`rekey` in `scripts/game-day/browser/gd-steps.spec.ts`, read, not reproduced). Defect
   `R9.2-LT2-REKEY-RACE` in staging-game-day.md, section 10.
5. The operator's own controller script stopped with an error right after it had started RabbitMQ (10:04:35).
   The run on staging was not interrupted; the operator watched the drain again from 10:04:56.
6. The tenants' counts are cut by each event's creation time, from the start of a phase up to, but not
   including, its end. They add up: tenant A 2,396 + 2,984 + 20 = 5,400, tenant B 5,990 + 3,000 + 10 = 9,000.
   `gd-ledger.py` counts the receiver's normal path only, so tenant A's 30 deliveries on the slow path appear there
   as `missing`; the database has all 5,400 as `DELIVERED`.
7. The four files of the test users were kept on the operator's workstation until the maintainer has moved the
   users. All other values of the session were deleted.
8. The raw files stay on both hosts, in their directories of the trial.

## 4. Open points of the report

These points do not change the result. They are recorded so that nobody reads more into the numbers.

- **The room of step 1 is limited.** Its first retry waits 5 to 12 s, so a retry that starts more than about 3 s
  late can still miss the band. Game day 3 had a start 4.2 s late.
- **One run.** One pass at level 20 is one observation, not a guarantee (staging-load-trial.md, section 6,
  decision 5).
- **Two disk values do not fit together,** as on 2026-12-28. The highest minute had 59.00 % of the IOPS consumed,
  which is 295 of the disk's 500, but the most write operations per second were 464.33 (10:07). `disk.log` also
  shows moments of 5 seconds at `busy_pct` 100 in both parts. The report gives no explanation. The limit of 95 %
  applies to the IOPS consumed in the steady state only, whose highest minute was 34.00 %.
- **The steady state has 14 points** of the IOPS metric, two fewer than on 2026-12-28. The report does not say
  why.
- **`HookRelayDispatchLagWarning`** fired for about 15 minutes in part 1 after the outage. The report names no
  cause. The outbox was drained after 45 s, but the deliveries of the outage start at no more than 20 per second
  and project while new ones keep arriving, so a longer wait is expected. That is an inference, not a
  measurement.
