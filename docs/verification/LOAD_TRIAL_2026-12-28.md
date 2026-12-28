# Staging load trial of 2026-12-28

The first run of [staging-load-trial.md](../operations/staging-load-trial.md), on staging with v0.4.3.
Every number comes from the operator's report of the session. "Not reported" means that the report does
not give the value.

**Nothing in this file is evidence for a game-day criterion, good or bad** (staging-load-trial.md,
section 3). It gives only the reason for the start decision of the next game day.

**Result.**

- **Part 1 at 20 events per second: passed.** The lower levels were therefore not run in part 1.
- **Start gate (PD-7) at level 20: closed.** One retry gap of 5,366 lay outside its band, so
  `counted_outside` was 1 and `verdict_from_export` was `FAIL`.
- **Part 2 at level 15** had no gap outside. It was run only to learn (section 6, decision 4) and does not
  open the gate.
- The game day does not start on v0.4.3. `R9.2-GD3-C5A-GAPS` is fixed first, in a new release with a new
  trial.
- **The load of the game day is not decided.** The operator proposes 20 events per second once the gate is
  fixed. The maintainer's decision: none yet.

## 1. Session

| Item | Value |
|---|---|
| Release | v0.4.3, `65194f8df59c4786439733ace07385b94a91750b` |
| Procedure documents | `main` at `bd7b7fa8` |
| Session (UTC) | 2026-12-28, 16:36:04 to 20:57:51 |
| Who ran it | the operator's assistant (an agent), with the maintainer's own access. This is an exception to P11, item 3, for this trial only |
| Authorisation | the maintainer, chat message of 2026-12-28T16:35:52Z: "run the load trial with my access, skip today's shutdown on azure if needed" |
| Hosts | `hr-staging` and `hr-staging-receiver`. Clocks within 0.000001 s, leap status normal on both |
| Test data | `gd-owner` and `gd-member`, four new organizations with their projects and keys, five endpoints |
| Acceptance check (staging-deployment.md, section 20) | `DELIVERED`, `SUCCEEDED` with `200`, one ledger line, signature valid |
| Alerts | `HookRelayAlertingHeartbeat` and `HookRelayDeadLetterAge` only; after part 1 back to these two by 18:43:15Z. PD-8's query: `2419\|0` |
| End | every outbox row `PUBLISHED`, no open delivery; hosts locked and deallocated at 20:57:51Z |

**Game day 3's hold level (precondition 11 of the game day),** read on 2026-12-28 at 16:07:36Z:
`samples 120`, `S 1.05`, `H 41`. `H` is above the cap of 20 rows, so the cap would have applied and game
day 3's hold level would have been `S`. This changes no verdict of game day 3.

## 2. Results

Times are UTC on 2026-12-28. Part 1 was not run at level 15, and level 10 was not run at all.

| Item | Level 20 | Level 15 (part 2 only, to learn) | Level 10 |
|---|---|---|---|
| Part 1: start, T0, T1, end | 17:43:16, 18:03:17, 18:18:16 (899 s), 18:38:29. `wait_terminal` reached 0 at 18:42:57, after 264 s, from 8,647 open deliveries | not run | not run |
| Part 1: requests, answers, request errors | 66,000 (33,000 per tenant), all `202`; 0 errors, 0 torn lines | not run | not run |
| Part 1: pool timeouts, most waiting threads, longest wait | 0, 0, 0.0610 s | not run | not run |
| `S`, `H`, hold level (17:48:16 to 18:03:17) | 2.0, 4.0, 4.0 rows | not run | not run |
| Drain to 20 rows, to the hold level (C1), to `S`; bound | 45 s each; bound 101.2 s (`P` 67.5 s) | not run | not run |
| IOPS consumed, steady state: average, highest minute | 24.12 %, 68.0 % (18:01); 16 points | not run | not run |
| IOPS consumed, outage and drain: highest minute, minutes at 95 % or more | 83.0 % (18:20), 0; 38 points | not run | not run |
| Azure, part 1: most write operations per second, queue depth, latency | 458.01, 8.03, 40.80 ms | not run | not run |
| `disk.log`: highest `writes_s`, `write_ms`, `busy_pct` | 569 and 131 (both 18:38:38), 100 (17:59:35) | part 2: 437 (20:37:07), 171 (20:51:14), 71 | not run |
| Commits over 1 second | part 1: 0, and 0 `ShareLock` waits; part 2: 0 | part 2: 0 | not run |
| Checkpoints | part 1: 17:53:45 to 18:07:15 (809.8 s, sync 0.050 s), 18:08:45 to 18:22:15 (809.9 s, sync 0.080 s), 18:23:45 to 18:37:15 (810.3 s, sync 0.416 s), the next from 18:38:45. Part 2: 19:08:45 to 19:22:15, 19:23:45 to 19:37:15, 19:38:45 to 19:43:59 | not reported | not run |
| Part 2: T0, phase b, phase c, `wait_terminal` 0 | 18:54:32, 19:04:32, 19:09:33, 19:49:31 (5,326 open at its start) | 20:00:25, 20:10:25, 20:15:25, 20:54:56 | not run |
| Part 2: requests, answers, request errors | 14,400 (2,400, 3,000 and 9,000), all `202`; 0 errors, 0 torn lines | 11,400 (2,400, 2,250 and 6,750), all `202`; 0 errors | not run |
| Part 2: pool timeouts, most waiting threads, longest wait | 0, 0, 0.0089 s | 0, 0, 0.0073 s | not run |
| Part 2: gaps within, outside, `counted_outside` | 5,365, 1, **1** | 5,362, 0, 0 | not run |
| Part 2: classes | `other` 1; excused and excluded 0 (ceiling 53), no step below its minimum, 0 without a due time, 0 early | none outside | not run |
| Part 2: lateness minimum, p50, p99, maximum; starts over 1 s late | 0.0029 s, 0.1666 s, 0.7795 s, 1.8406 s; 26 | 0.0023 s, 0.1652 s, 0.4834 s, 0.8458 s; 0 | not run |
| Part 2: project starts, most in a UTC second and in a sliding second | 20 (34 seconds with 20 or more), 20 | 20 (22 seconds), 21 | not run |
| Part 2: `verdict_from_export`, V1, V3 | `FAIL`, PASS, PASS | `PASS if V1 and V3 hold`, PASS, PASS | not run |
| Part 2: `LEASE_EXPIRED`, overlaps | 0, 0 | not reported | not run |
| Part 2: tenant B, delivered, p50, p99 | phase a: 5,961 of 5,961, 774.4 ms, 1,835.4 ms; 0 duplicates, 0 invalid signatures | 4,468 of 4,468, 721.1 ms, 1,206.7 ms | not run |
| Part 2: tenant A | 2,364 `DELIVERED`, 22 more after an attempt with `TOTAL_DEADLINE_EXCEEDED` | 2,359 `DELIVERED`, 24 more after such an attempt | not run |
| CPU credits | part 1: 90.57 (17:38) to 102.58 (18:32); part 2: 108.27 to 113.17 or more | 138.62 to 143.94; 164.01 at 20:50 | not run |
| Lowest free memory, host and receiver | part 1: 5,387 and 419 MiB; part 2: 5,427 and 420 MiB | not reported | not run |
| Generators' slice, peak | part 1: 165,040,128 of 201,326,592 bytes | not reported | not run |
| **Result** | **part 1 passed; start gate closed** | no gap outside; does not open the gate | not run |

**The gap that closed the gate.** Step 1 of D-04 (10 s, band 5 s to 15 s): the gap was 15.314 s, because the
retry started 1.308 s late. The project had 14 starts in the second before it and 13.0 per second on
average, below the start limit of 20, so the class is `other` and the gap counts.

**What the two levels show.** Level 20 had one gap outside and 26 starts more than 1 s late, level 15 had
none of either. That is one run each: it does not show the cause, and the load is not lowered for this
reason (section 6, decision 4).

## 3. Differences from the documents

1. The maintainer's own Azure sign-in and SSH key were used, as authorised, not a run key and a run
   credential (P11, item 3).
2. No second confirmation was asked for after the preparation: the authorisation covered the whole trial.
3. staging-deployment.md, section 15, put kcadm's configuration into `/opt/keycloak/data/tmp`, which root
   owned with mode 0755, so the sign-in failed. `/tmp/kcadm.config` was used, as in
   [keycloak-operations.md](../runbooks/keycloak-operations.md). The temporary administrator of the failed
   try was deleted through a second one, and both are gone (count 0). *Corrected with this record.*
4. Section 15 created the users without a first and last name, and Keycloak 26.8.4 asked for them at the
   first sign-in ("Update Account Information"). They were added through a temporary administrator.
   *Corrected with this record.*
5. The operator's own wrapper script had an error in its last print line, after all steps. The host's logs
   were collected right afterwards.
6. The receiver's host key was added to the known hosts after its fingerprint had been compared with the one
   that Azure returned on another channel.
7. In the close-out, `deploy.sh --check` ran inside a script piped into `bash -s` and read the rest of it
   from standard input. So the lines after it, among them the container inspection and the held packages,
   did not run (staging-deployment.md, section 21). *Corrected with this record* (staging-deployment.md,
   section 2).
8. The trial started after 12:00 UTC. The 19:00 UTC auto-shutdown was off during the session and is on again.
9. The CPU credits had fallen to 60.62 after the restart. Part 1 waited until they were at 90.57 (17:38Z).
10. The raw files stay on both hosts, in their directories of the trial.

## 4. Open points of the report

These points do not change the result. They are recorded so that nobody reads more into the numbers.

- **The reading of `H` came before the authorisation.** It has the time 16:07:36Z; the authorisation came at
  16:35:52Z and the session started at 16:36:04Z. The report does not say under which access it was made.
- **Two disk values do not fit together.** The highest minute had 83.0 % of the IOPS consumed, which is 415
  of the disk's 500, but the most write operations in a minute were 458.01 per second. The report gives no
  time for the second value and no explanation. Both are below the limit of 95 %, and that limit applies to
  the steady state only.
- **Tenant counts.** Four events per second for 600 s are 2,400 events, but tenant A's numbers add up to 2,386
  (level 20) and 2,383 (level 15). Tenant B's phase a would be 6,000 and 4,500 events; the report has 5,961
  and 4,468. It does not say how the window was cut. All requests were answered `202`, and no delivery was
  open at the end.
- **CPU credits** at the end of part 2 are given without a time ("113.17 or more" at level 20).
- **PD-8's query** counts 2,419 old dead letters. The game day's list of what game day 3 left names about
  1,200, its own; game day 2 left about 1,200 as well.
- **Not reported:** the container inspection and the held packages at the end (difference 7), and whether any
  access was changed or revoked after the session.
