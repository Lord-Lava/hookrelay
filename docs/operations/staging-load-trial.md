# Staging load trial before a game day

A short trial on staging that shows which event rate the small host can carry for a long time. The
maintainer uses it to choose the load of the next game day before that game day starts.

**State (2026-12-29).** The trial has run twice.

- **2026-12-29, v0.4.4** ([LOAD_TRIAL_2026-12-29.md](../verification/LOAD_TRIAL_2026-12-29.md)): level 20 passed part 1,
  and part 2 at level 20 had no retry gap outside, so the start gate (PD-7) is open for v0.4.4. The
  maintainer decided 20 events per second for game day 4 on that day
  ([decision](https://github.com/Lord-Lava/hookrelay/issues/251#issuecomment-8184640877)).
- **2026-12-28, v0.4.3** ([LOAD_TRIAL_2026-12-28.md](../verification/LOAD_TRIAL_2026-12-28.md)): level 20 passed part 1.
  Part 2 at level 20 had one counted retry gap and closed the gate; level 15, run only to learn, had none.
  v0.4.4 has a change for that defect, `R9.2-GD3-C5A-GAPS`.

The text below names v0.4.4 as the candidate. A later candidate needs its own trial.

It uses the environment of [staging-deployment.md](staging-deployment.md), the helpers of
[staging-game-day.md, section 3](staging-game-day.md#3-session-setup), and no new script.

## 1. Purpose

Game day 3 ran on v0.4.1 with 20 events per second (10 for tenant A, 10 for tenant B). After the
broker outage, while the deliveries of the backlog were sent, the data disk was at 100 % of its 500 IOPS
for four minutes, commits took up to 2.2 seconds, and clients got `503`
([record](../verification/GAME_DAY_2026-12-26.md), defects `R9.2-GD3-GD1-POOL` and
`R9.2-GD3-C5A-GAPS`). v0.4.3 changes how the backend and PostgreSQL use the disk, but the saving is an
estimate. The VM and the disk stay as they are (maintainer, 2026-12-27: no paid upgrade).

The trial answers three questions on the game day's candidate:

1. Is 20 events per second sustainable, in steady state and in the drain after a 15-minute broker outage?
2. If not, is 15 or 10?
3. Do retries still start late, and does that depend on the load?

It does not judge any criterion, and it changes nothing by itself: the load of the game day is the
maintainer's decision, registered in
[section 3 of the game day](staging-game-day.md#3-session-setup) (PD-5, accepted on 2026-12-28). Part 2 is also the
start gate of the game day (PD-7, accepted on 2026-12-28).

## 2. Limits

- **Staging only**, `hr-staging` and `hr-staging-receiver`, with the synthetic tenants `gd-tenant-a` and
  `gd-tenant-b`. No real data and no other host.
- **Never above game day 3's registered load:** at most 10 events per second per tenant, at most 20 in
  total, a broker stop of at most 15 minutes, and for the retry part tenant A at 4 events per second with
  the failing receiver mode. No other fault is injected.
- The [global stop conditions](staging-game-day.md#5-global-stop-conditions) of the game day apply. After a
  stop: start RabbitMQ if it is stopped, set the receiver to `ok`, let the backlog drain.
- No setting of the host is changed for the trial. A trial with other settings, another release or
  another disk does not count for the game day.
- The maintainer runs it, or authorises a delegated agent for it in writing. The authorisation of the game
  day does not cover the trial. The access rules of
  [P11, item 3](staging-game-day.md#delegated-conductor-p11) apply to an agent.

## 3. Kept apart from the game day's evidence

- The trial runs in its own session, before the game day's slot 1. The hosts are locked and deallocated
  between the two (staging-deployment.md, section 22), and the game day takes its own baseline.
- Its files have their own directories, and every generator label starts with `lt`:

  ```bash
  export GD_DIR="/var/lib/hookrelay/gameday/load-trial-$(date -u +%F)"; install -d -m 0700 "$GD_DIR"   # hr-staging, root
  export GDR="/var/lib/hr-gameday/load-trial-$(date -u +%F)"; install -d -m 0700 "$GDR"                 # receiver, root
  ```

  The helper block of staging-deployment.md section 2 (host) and the receiver block of the game day's
  section 3 set the game day's own directories: run these two lines right after them, before a sampler
  starts or a script is saved.
- Results go into `docs/verification/LOAD_TRIAL_<YYYY-MM-DD>.md` (table of section 7), never into a
  `GAME_DAY_*.md`. The game day's record only links that file as the reason for its load.
- No trial number is evidence for a criterion, good or bad. The trial creates no dead letters, no endpoint
  and no key that the game day needs. Its events stay in the database; every game-day query and ledger
  window starts later.

## 4. Preparation (about 30 minutes)

1. The upgrade to the candidate is done and its checks passed
   ([staging-deployment.md, From v0.4.3 to v0.4.4](staging-deployment.md#from-v043-to-v044); it needs no Keycloak
   step by hand). The test users and the four active organizations of the trial of 2026-12-28 are used again. They
   are only re-keyed (staging-deployment.md, section 20, "A later session"), and the acceptance check of section
   20 passes. **Create no new user and no new organization:** GD-4 step 0 expects each name exactly twice.
   The re-keying sends 13 of the 20 emails that staging may send per UTC day, so a game-day session that needs a
   re-keying of its own does not fit into the same UTC day
   ([staging-game-day.md, section 6](staging-game-day.md#6-order-of-the-day-and-baseline)).
2. Start before 13:00 UTC, or turn the 19:00 UTC auto-shutdown off for the session (staging-deployment.md,
   section 4). `CPU Credits Remaining` is above 90. No backup job runs and none is due (the timers start
   between 01:30 and 03:30 UTC; `unlock.sh` runs overdue ones first).
3. Host: section 2's helpers of staging-deployment.md, then from section 3 of the game day the backend
   sampler, the Docker and memory sampler, `export_window`, `wait_terminal` and `gd-attempts.py`. Receiver:
   `gen`, `histogram`, `dispositions` and, from GD-3's block, only the line `cd /run/hr-gameday` and the
   function `mode_a` (it reads its files from that directory). Do not paste that block's last line: it
   starts game day generators. Workstation: the monitoring tunnel and
   `gd-prom.py`. The directories are those of section 3 of this document. An agent that sends a block
   through SSH uses `run_block` (staging-deployment.md, section 2), never `bash -s`.
4. Host, one more session: the data disk every 5 seconds. Azure's metrics are averages of one minute and
   hide short peaks:

   ```bash
   dev=$(basename "$(readlink -f "$(findmnt -no SOURCE /srv/hookrelay-data)")"); echo "device $dev"
   disk_sample() {  # reads and writes per second, milliseconds per write, busy time, I/O pressure
     local r1 w1 m1 b1 r2 w2 m2 b2 w
     read -r r1 w1 m1 b1 < <(awk '{print $1, $5, $8, $10}' "/sys/class/block/$dev/stat")
     while sleep 5; do
       read -r r2 w2 m2 b2 < <(awk '{print $1, $5, $8, $10}' "/sys/class/block/$dev/stat")
       w=$(( w2 - w1 ))
       echo "$(date -u +%Y-%m-%dT%H:%M:%SZ) reads_s=$(( (r2 - r1) / 5 )) writes_s=$(( w / 5 )) write_ms=$(( w > 0 ? (m2 - m1) / w : 0 )) busy_pct=$(( (b2 - b1) / 50 )) pressure_$(grep '^some' /proc/pressure/io)"
       r1=$r2 w1=$w2 m1=$m2 b1=$b2
     done
   }
   disk_sample | tee -a "$GD_DIR/disk.log"
   ```

   Expected: a device name such as `sdc` or `sdc1`, then one line every 5 seconds.
5. No alert is `firing` besides `HookRelayAlertingHeartbeat` and, from game day 3's dead letters,
   `HookRelayDeadLetterAge`.

## 5. Steps

**Part 1: steady state, outage and drain (55 minutes per level).** Start with level 20. Go to 15, then to
10, only when the level above failed (section 6). `half` is the rate per tenant: 10, 7.5 or 5.

```bash
# receiver
L=20; half=10
date -u +%Y-%m-%dT%H:%M:%SZ; gen a $half 3300 lt$L & gen b $half 3300 lt$L &
```

| Minute | Step (host) |
|---|---|
| 0 to 20 | steady state. It is longer than one checkpoint interval (15 minutes) on purpose |
| 20 | `date -u +%Y-%m-%dT%H:%M:%SZ; compose stop rabbitmq` (T0) |
| 35 | `date -u +%Y-%m-%dT%H:%M:%SZ; compose start rabbitmq` (T1) |
| 35 to 55 | drain, with the load still running |

The generators run without `--fail-fast`: the trial must count every refused request, not stop at the
first one. After the generators end: `wait_terminal "<start>" 900` on the host. It must return with
`non-terminal=0`; a timeout fails the level, as it would fail GD-1.

**Part 2: retries (15 minutes, then up to 50 minutes of waiting).** Only at the level that passed part 1,
at least 10 minutes after its drain. It is GD-3's phases a and b:

```bash
# receiver, in /run/hr-gameday; L and half as in part 1
T=$(date -u +%Y-%m-%dT%H:%M:%SZ); echo "T0=$T"; mode_a http503; gen a 4 600 ltretrya$L & gen b $half 900 ltretry$L & sleep 600
date -u +%Y-%m-%dT%H:%M:%SZ; mode_a slowdrip; gen a $half 300 ltretryb$L & sleep 300       # the printed time is <phase b start>
date -u +%Y-%m-%dT%H:%M:%SZ; mode_a ok
```

One minute after phase b's start, on the host, keep the backend's log of phase a (`<L>` is the level, so
that a second part 2 overwrites nothing):
`compose logs --no-log-prefix --since "<T0>" --until "<phase b start plus 60 s>" backend > "$GD_DIR/lt<L>-backend.log"`.
At the end: `wait_terminal "<T0>" 3000`.

## 6. Measure and decide

| Value | Command | A level passes when |
|---|---|---|
| Refused requests | receiver: `histogram` and `dispositions` for each generator. A `503` after 2 seconds or more is the pool's timeout | every answer is `202`, no request error, in both parts |
| Connection pool | workstation: the queries below; `sampler.log` shows when | timeouts `0`; no two samples in a row with waiting threads |
| Drain time | `gd-prom.py steady <minute 5> <minute 20>` gives `S`; then `gd-prom.py drain <T0> <T1> 20 <L>` | the backlog falls to 20 rows or less within the printed bound and stays there for 2 minutes. For the record only, run `drain` again with the printed `hold_level` (C1 as amended on 2026-12-28) and with `S` |
| Data disk | workstation: the Azure query below; `disk.log` for the peaks | steady state: average of minutes 5 to 20 at most 70 % of the IOPS, and no minute at 95 % or more. Outage and drain: recorded |
| Slow commits | host: the `grep` of [database-outage.md, Diagnosis](../runbooks/database-outage.md#diagnosis), with `--since` the start | recorded |
| Retry lateness (part 2) | host: `export_window lt<L> "<T0>" "<phase b start>"`, then `python3 "$GD_DIR/gd-attempts.py" "$GD_DIR/attempts-lt<L>.csv" "<endpoint id of a1>" "<phase b start>" "<T0>" "$GD_DIR/lt<L>-backend.log" 20` | judged apart, as the start gate: `counted_outside` `0`, `verdict_from_export` `PASS if V1 and V3 hold`, and V1 and V3 hold (next row). Record also `outside_attribution`, `lateness_seconds_p99`, `lateness_seconds_max` |
| C5a's V1 and V3 (part 2) | the commands of GD-3, [section 7](staging-game-day.md#7-exercises-gd-1-to-gd-7): on the receiver the report of `gen-ltretrya<L>-a.json` (its `rate`, `durationSeconds` and records); on the host the count of running backends, the environment's key names and the image's entrypoint and command | V1: `rate 4 durationSeconds 600`, at most 2,400 records. V3: one backend, exactly the two key names and the entrypoint that GD-3 names |
| CPU credits, memory | staging-deployment.md, section 4; `resources.log`, `oom` | no global stop condition was met |

```bash
# workstation: <end> is the end of the part; 55m its length
q() { curl -fsS -G http://localhost:9091/api/v1/query --data-urlencode "query=$1" --data-urlencode "time=$2"; echo; }
q 'sum(increase(hikaricp_connections_timeout_total[55m]))' <end>
q 'max(max_over_time(hikaricp_connections_pending[55m]))' <end>
q 'max(max_over_time(hikaricp_connections_acquire_seconds_max[55m]))' <end>
az monitor metrics list --resource "$(az vm show -g "$HR_RG" -n hr-staging --query id -o tsv)" \
  --metrics "Data Disk IOPS Consumed Percentage" "Data Disk Write Operations/Sec" "Data Disk Queue Depth" "Data Disk Latency" \
  --aggregation Average --interval PT1M --start-time <start> --end-time <end> --output json \
  | python3 -c 'import json, sys
for m in json.load(sys.stdin)["value"]:
    for t in m["timeseries"]:
        print(m["name"]["value"]); [print(" ", d["timeStamp"], d.get("average")) for d in t["data"]]'
```

The limits in the last column (70 %, 95 %, 20 rows) are the trial's own margins. They are not approved
capacity targets and not criteria.

**Decide:**

1. Level 20 passes part 1: propose 20 events per second, unchanged. Do not run lower levels.
2. Level 20 fails (a refused request in part 2 counts too): wait until the backlog is drained and 10 minutes have passed, then run level 15, and if
   that fails, level 10. The highest level that passes is the proposal. A failed level is not repeated to
   get a pass; only a void run is (a generator killed by the slice's cap, a credit pause), under a new
   label such as `lt20b`.
3. Level 10 fails: no game day. The capacity is then a defect to fix in the software first.
4. **The start gate (PD-7).** The game day may start only when part 2 passed the whole C5a verdict at the load
   that is registered. At a level that failed for another reason (decision 2) its result is only recorded, and
   the next level decides. Otherwise `counted_outside` above 0, `verdict_from_export` `FAIL` or `NOT MET`, or a failed V1 or
   V3 closes the gate: `R9.2-GD3-C5A-GAPS` is then fixed first, in a new release with a new trial. Record the
   value that caused it (C5a names them). Run part 2 once more at the next lower level, only to learn whether
   the load matters; that run does not open the gate, and the load is not lowered for this reason alone.
5. One pass is one observation, not a guarantee. If a level passes only just (one minute close to a limit),
   say so in the proposal.

The maintainer decides the load in writing before slot 1 of the game day, and a reviewed change puts the value
into section 3 of the game day ("Registered load"). After slot 1 the load is not
changed any more, whatever the results are.

## 7. Record and time

| Item | Level 20 | Level 15 | Level 10 |
|---|---|---|---|
| Start, T0, T1, end (UTC) | | | |
| Requests, answers by status, request errors | | | |
| Pool timeouts, most waiting threads, longest wait for a connection | | | |
| `S`, drain time to 20 rows, `H`, hold level, drain time by C1, bound | | | |
| IOPS consumed in steady state: average, highest minute | | | |
| IOPS consumed in outage and drain: highest minute, minutes at 95 % or more | | | |
| Highest `writes_s` and `write_ms` of `disk.log` | | | |
| Commits over 1 second, checkpoints (times) | | | |
| Part 2: judged gaps, `counted_outside`, classes, lateness p99 and max, `verdict_from_export`, V1, V3; gate open or closed | | | |
| Part 2: refused requests, tenant B's p99 (`gd-ledger.py`), optional | | | |
| CPU credits at start and end, lowest free memory | | | |
| Result and proposal | | | |

With it: the release and its commit, the session's times, who ran it, and the maintainer's decision with its
date. The hygiene check of [staging-game-day.md, section 10](staging-game-day.md#10-evidence-deviation-log-and-defects)
applies to the file.

**Time:** about 3 hours when level 20 passes: 30 minutes of preparation, 55 for part 1, 15 of pause, 15 for
part 2, up to 50 until the last retry is done, and 15 to collect the values. Each lower level adds about 70
minutes. These are the durations of the steps. The session of 2026-12-28 took from 16:36 to 20:57 UTC, with a
wait for CPU credits and part 2 at level 15. On 2026-12-29 the load ran from 09:29 to 11:32 UTC.

**Close:** receiver `ok`, generators ended, then the checks of
[staging-game-day.md, section 11](staging-game-day.md#11-cleanup) for the end of a session, and
staging-deployment.md, section 22. The tenants and test users stay for the game day; its first session
re-keys them (staging-deployment.md, section 20).
