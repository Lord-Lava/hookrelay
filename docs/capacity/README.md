# Capacity benchmarks and approved targets

Remediation steps R5.4 (audit H-12, H-03, section J P0-3 and P1-8, section K) and R5.4b (findings
F1 to F5 of R5.4, maintainer decisions of 2026-12-02). This document is the procedure for
measuring HookRelay's throughput-critical paths, the targets they are measured against, and the
recorded results.

> **The targets in section 5 are APPROVED.** On 2026-12-02 the HookRelay maintainer approved the
> targets and defaults that R5.4 had proposed (approval owner per ruling X-16: the maintainer for
> engineering, with product sign-off). Every target applies to the **reference environment**
> (section 2): the GitHub-hosted `ubuntu-24.04` runner of the nightly `bench` job. Only the
> lenient **floors** gate automation.
>
> **Reference results (B1, B2, B4) are recorded for `main` at `80496c8`** (section 4.0, nightly run `46956926980`); every target on the `bench` suite is met on the reference environment. The earlier laptop recordings (sections 4.1 and 4.2) are non-reference: they show that the procedure works, where the structural limits are and what R5.4b changed, and no host sizing may be derived from them. B3 and B5 have non-reference laptop measurements only.

## 1. What is measured

| ID | Path | Harness | Fixed dataset | Automated gate (floor) |
|---|---|---|---|---|
| B1 | Outbox drain, one instance | `OutboxDrainBenchmark` (PostgreSQL and RabbitMQ in Testcontainers) | 10,000 due PENDING rows, 1 KiB payloads, no consumer, on the production cadence (the scheduled round); 100,000 rows on the production cadence (R5.4b); variants: 10,000 rows with polls back to back at batch size 25, 100 and 500; 100,000 rows back to back | median drain of 10,000 rows on the production cadence <= 60 s |
| B2 | Outbox claim plan at scale | `ClaimPlanBenchmark` (PostgreSQL) | 300,000 due rows (the audit's dataset); 20 `EXPLAIN (ANALYZE, BUFFERS)` per run, custom and generic plan | no Sort node, no Seq Scan of `outbox_messages`, 0 temp written blocks, Index Scan of `idx_outbox_pending_due` |
| B3 | HTTP ingest, one instance | `scripts/bench/ingest_load.py` against a disposable Compose stack | open loop, 1 KiB `data`, unique `Idempotency-Key` per request, 60 s per run | none in CI; the operator checks the floor in section 5 |
| B4 | Dispatch throughput and slow-tenant isolation | `DispatchThroughputBenchmark` (PostgreSQL, loopback TLS receiver, the R3.5 engine harness running the production loop `dispatchRound`) | 10 projects x 100 endpoints, receiver answers `200` after 20 ms; 10,000 due deliveries; isolation: 1,000 deliveries arriving at 40/s while one endpoint answers after 10 s; contention: 4,000 deliveries, two engines | median >= 50 deliveries/s; other tenants' median p99 claim-to-attempt latency <= 2 s |
| B4c | The lane of one hot endpoint (staging game day 2, PR-4) | `HotEndpointLaneBenchmark` (PostgreSQL, loopback TLS receiver, the same engine harness and production loop, the production retry schedule) | two projects with one endpoint each: `a1` answers `503` with `Retry-After: 5` at once, `b1` answers `204`; lane: 4,000 `a1` deliveries due at once while `b1` receives 10/s for 20 s; phase a: both at 10 events/s for 600 s, and once with `a1` at 4 events/s, the rate of game day decision C5a; each on the production settings and on others (section 4.3) | none (no approved target); every run asserts no engine failure, no overlapping attempts of one endpoint and explained receiver repeats |
| B5 | Broker-outage recovery drill | manual, disposable Compose stack | ingest at 50 events/s, RabbitMQ stopped for 10 minutes (recorded runs: 180 s) | none (manual) |

B1, B2, B4 and B4c are JUnit classes tagged `bench` (`Tags.BENCH`). `./gradlew check` never runs them;
`./gradlew bench` runs only them (section 3). The harness's own unit tests run in `check`.

## 2. Method

- **Reference environment.** The targets of section 5 apply to the GitHub-hosted `ubuntu-24.04`
  runner of the nightly `bench` job (`.github/workflows/nightly.yml`, scheduled and manual
  dispatch only), with the Temurin JDK and the container images that job pins. A result from any
  other machine is labelled `non-reference: <machine>` and never compared with a target as if it
  were the reference; its value is the comparison with other results of the same machine (before
  and after a change). Shared runners are noisy, which is why only the lenient floors fail the job.
- **Run plan.** Every benchmark runs one warm-up, whose result is discarded, and then three
  measured runs. The **median** of the three is the reported value; the result file also records
  every run, the minimum, the maximum and the spread. Warm-ups use the same workload, except B1's
  100,000-row benchmarks and B4's throughput and contention benchmarks, whose warm-ups use 10,000
  rows and 1,000 deliveries; the result file says which.
- **Percentiles** are nearest-rank: the smallest observed sample such that at least p % of the
  samples are at most that value. No interpolation, so every percentile is an observed sample,
  except in B3's generator (`scripts/bench/ingest_load.py`), which since game day R9.2-D8 keeps no
  per-request samples in memory: it reports the nearest rank of a logarithmic sketch, within 0.1 %
  of the observed sample (0 ms for values up to 0.001 ms), with the count, minimum, maximum and
  mean exact ([scripts/bench/README.md](../../scripts/bench/README.md)).
- **Environment fingerprint.** Every result file records CPU model and cores, physical memory,
  operating system, JDK version and vendor, JVM flags (credential-like values redacted, home
  directory shortened to `~`), the Docker engine with the CPUs and memory it gives the containers,
  the container image ids, CI markers and the commit with its tracked-changes state. A number
  without its fingerprint is not evidence; `scripts/bench/collect_results.py` refuses one.
- **Fresh state per run.** B1 truncates the outbox, purges the queue and seeds again; B2 explains
  inside rolled-back transactions, so the dataset stays at 300,000 due rows; B4 truncates the
  delivery tables and keeps the fleet; B3 runs against a stack started for the measurement.
- **Correctness while measuring.** B1 asserts that every row was published exactly once into the
  queue. B4 runs R3.5's invariant sampler (INV-1 to INV-5, every 500 ms) and checks after each
  run that the engines raised nothing, that webhook HTTP ran on delivery-worker threads only, that
  no delivery recorded two successes and that every delivery the receiver saw twice has an attempt
  that did not succeed; the throughput and contention runs also evaluate R3.5's `ClaimFairness`
  rule over every claim.
- **Latency definitions.** B3 latency runs from each request's *scheduled* send time to its
  response (open loop: waiting for a free connection counts). B4's claim-to-attempt latency is
  `delivery_attempts.started_at` of attempt 1 minus the delivery's `next_attempt_at` when it was
  due, both on the database clock.
- **Only disposable infrastructure.** Testcontainers (this JVM's shared servers, a database or
  schema and a virtual host per benchmark) or a Compose project started for the purpose
  (`hookrelay-bench`, its own volumes, generated credentials). Never a shared, staging or
  production database or broker.

## 3. Procedure from a clean checkout

Requirements: Docker Engine or Docker Desktop with at least 4 CPUs and 8 GB for containers, a JDK
the Gradle toolchain accepts (Java 25), Python 3.11 or later, `openssl`, and free local ports
5432, 5672, 15672 and 8080 for B3 and B5. Nothing else is installed.

### B1, B2 and B4 (about 10 minutes on the laptop of section 4)

```bash
cd backend
./gradlew --no-daemon bench
ls build/reports/bench/
```

One benchmark class at a time:

```bash
./gradlew --no-daemon bench --tests 'com.hookrelay.bench.OutboxDrainBenchmark'
./gradlew --no-daemon bench --tests 'com.hookrelay.bench.ClaimPlanBenchmark'
./gradlew --no-daemon bench --tests 'com.hookrelay.delivery.execution.DispatchThroughputBenchmark'
./gradlew --no-daemon bench --tests 'com.hookrelay.delivery.execution.HotEndpointLaneBenchmark'
```

B4c takes about 40 minutes on the laptop of section 4 (three ten-minute phase-a runs), which the
"about 10 minutes" above does not include.

Each benchmark writes `build/reports/bench/<name>.json` (B2 also the last plan as
`<name>-plan.json`) and fails only when its floor is missed, after writing the file. The task is
never up to date, so a repeated invocation measures again. The nightly workflow runs the same
task on the reference environment, writes the compact summary of "Recording a result" and uploads
`build/reports/bench/`, the summary and the bench JUnit XML as the `bench-reports` artifact, kept
90 days.

### B3: ingest against a disposable Compose stack

From the repository root. `scripts/bench/compose.bench.yml` turns fan-out on, raises the project
request limit (the default of 1,000 requests per 60 s, about 17/s, would otherwise turn any run
above that rate into a measurement of the limiter; the limiter's UPSERT still runs on every
request) and turns the retention job off.

The stack's credentials are generated once and written, with the `bench_compose` helper, to a
file outside the repository that only you can read. Every shell that drives the stack (the three
terminals of B5 too) sources that file, so all of them use the same credentials; a new shell does
not inherit exported variables or shell functions from another one.

```bash
# Once, in the first shell: generate the credentials and the helper in an exclusive 0600 file
BENCH_ENV="$(mktemp "${TMPDIR:-/tmp}/hookrelay-bench.env.XXXXXX")"
{
  printf "export SIGNING_ENCRYPTION_KEY='%s'\n" "$(openssl rand -base64 32)"
  printf "export POSTGRES_PASSWORD='%s'\n" "$(openssl rand -hex 24)"
  printf "export RABBITMQ_DEFAULT_PASS='%s'\n" "$(openssl rand -hex 24)"
  printf "export HOOKRELAY_DEV_API_KEY='hr_live_benchkey_%s'\n" "$(openssl rand -hex 24)"
  printf '%s\n' 'bench_compose() {' \
    '  docker compose -p hookrelay-bench -f docker-compose.yml -f scripts/bench/compose.bench.yml "$@"' \
    '}'
} > "$BENCH_ENV"
printf 'Credentials file: %s\n' "$BENCH_ENV"

# In this shell and in every other one that drives the stack (after setting
# BENCH_ENV=<path printed above> in each new shell), from the repository root
. "$BENCH_ENV"

# Once: start the stack
bench_compose up -d --build --wait

# The floor rate and the target rate: warm-up plus three 60 s runs each.
for rate in 100 200; do
  since="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  python3 scripts/bench/ingest_load.py --base http://127.0.0.1:8080 \
    --key-env HOOKRELAY_DEV_API_KEY --rate "$rate" --duration 60 --warmup 10 --runs 3 \
    --out "backend/build/reports/bench/ingest-$rate.json"
  bench_compose exec -T postgres psql -U hookrelay -d hookrelay -v ON_ERROR_STOP=1 \
    -v since="$since" -f - < scripts/bench/sql/outbox_lag.sql
done

# Near-limit payloads (the R5.5 ingestion-time body check will be measured against this).
python3 scripts/bench/ingest_load.py --base http://127.0.0.1:8080 \
  --key-env HOOKRELAY_DEV_API_KEY --rate 20 --concurrency 16 --duration 60 --warmup 10 \
  --payload-bytes 262000 --out backend/build/reports/bench/ingest-payload-262000.json
```

The single-run form `--rate 100 --duration 60` (no warm-up, one run) is the quick check. To vary
the connection budget or the auth sampling window, restart the backend with, for example,
`DB_POOL_MAX_SIZE=12 bench_compose up -d --wait backend` or
`BENCH_AUTH_LAST_USED_SAMPLING_SECONDS=1 bench_compose up -d --wait backend`. To measure an image
built elsewhere, set `HOOKRELAY_BENCH_IMAGE` and leave out `--build`.

The claim plan can also be checked by hand on this stack (B2 manual form): stop the backend so
nothing publishes the seeded rows, seed and explain, then remove the stack.

```bash
bench_compose stop backend
bench_compose exec -T postgres psql -U hookrelay -d hookrelay -v ON_ERROR_STOP=1 \
  -v rows=300000 -v payload_bytes=1024 -v project_id=8b0c7a5e-5d6f-4c41-9a43-3f6f2f7f0b01 \
  -f - < scripts/bench/sql/seed_outbox.sql
bench_compose exec -T postgres psql -U hookrelay -d hookrelay -v ON_ERROR_STOP=1 -At \
  -f - < scripts/bench/sql/explain_claim.sql
bench_compose down --volumes
rm -f "$BENCH_ENV"
```

### B5: broker-outage recovery drill

On a fresh `bench_compose up -d --build --wait` stack, set up as in B3. Terminal 1 offers 50
events/s for 20 minutes; terminal 2 samples the backlog every 5 s; terminal 3 stops and starts the
broker and notes the times. Each terminal starts in the repository root and first sources the
stack's file, so it has `bench_compose` and the stack's credentials (the generator reads the API
key from `HOOKRELAY_DEV_API_KEY`; Compose needs the passwords and the signing key).

```bash
# Every terminal, first (in other shells, set BENCH_ENV=<path printed by mktemp above>)
. "$BENCH_ENV"

# Terminal 1
python3 scripts/bench/ingest_load.py --base http://127.0.0.1:8080 \
  --key-env HOOKRELAY_DEV_API_KEY --rate 50 --concurrency 16 --duration 1200 \
  --out backend/build/reports/bench/ingest-drill.json

# Terminal 2
while sleep 5; do
  bench_compose exec -T postgres psql -U hookrelay -d hookrelay -At -F ' ' \
    -v ON_ERROR_STOP=1 -f - < scripts/bench/sql/outbox_backlog.sql
done | tee drill-backlog.txt

# Terminal 3: after 2 minutes of steady state, a 10-minute outage
date -u; bench_compose stop rabbitmq
sleep 600
date -u; bench_compose start rabbitmq
```

Record: the steady-state backlog before the outage (a poll interval's worth of rows), the peak,
the time from `start` until `not_published` is back at its steady-state value, the drain rate
(`(peak - steady) / drain time`, which is the net drain; add the ingest rate for the gross rate),
the generator's status histogram (every response must be `202`), the number of
`Outbox row not published` lines the backend logged at WARN during the outage
(`bench_compose logs backend`), and that every event has a fan-out record:

```bash
bench_compose exec -T postgres psql -U hookrelay -d hookrelay -At -c \
  "SELECT count(*) FROM events e WHERE NOT EXISTS (SELECT 1 FROM event_fanouts f
   WHERE f.project_id = e.project_id AND f.event_id = e.id)"
```

The expected `0` holds once fan-out has caught up. Remove the stack as in B3
(`bench_compose down --volumes`, then the credentials file). `outbox_backlog.sql` reports the age of the
oldest unpublished row from `created_at`, which `hookrelay.outbox.oldest_unpublished_age_seconds`
reports too since R5.4b, so it grows with the outage. Recovery from an outage of length T at
ingest rate r takes `r * T / (d - r)` seconds, where d is the gross drain rate;
`hookrelay.outbox.backlog` replaces the SQL sample once R6.1 exposes the metric.

### Recording a result

```bash
python3 scripts/bench/collect_results.py --reports backend/build/reports/bench \
  --label "non-reference: <machine>" \
  --out "docs/capacity/results/$(date -u +%Y-%m-%d)-$(git rev-parse --short=7 HEAD).json"
```

The file name is the UTC date of the measurement and the measured commit. The committed file is a
compact summary (`schemaVersion` 2, a few tens of kilobytes): per scenario the median, the spread,
each measured run's value and key details (claims, empty claims, rounds, channels per second,
fairness counts, status histograms), the nearest-rank p50/p95/p99 of the pooled samples, the
throughput, the floor and the targets with their status; plus one machine description, the
measured commits with their tracked-changes state and the label. Raw EXPLAIN dumps, per-sample
timelines and the repeated environment blocks are not committed: the nightly job keeps the full
per-benchmark files as its 90-day artifact, and `--full-out <file>` writes the full collection of
a local run next to the summary. `--summarise <full file>` converts a full collection
(`schemaVersion` 1) into the summary; a recording made before the approval keeps the status it was
made under as `targetsStatusAtRecording`.

The release process records one summary per release candidate from the reference environment
(labelled `reference: ...`, taken from the nightly artifact); other recordings are labelled
`non-reference` with the machine. Results are not recorded per pull request.

## 4. Results

### 4.0 Reference results (`main` @ `80496c8`, nightly run `46956926980`)

Recorded in [`results/2026-12-02-80496c8.json`](results/2026-12-02-80496c8.json) from the manual
`workflow_dispatch` run of `.github/workflows/nightly.yml` on `main` (`80496c8`, `trackedChanges:
none`). **Environment.** GitHub-hosted `ubuntu-24.04` runner (Ubuntu `24.04.5 LTS`, Linux `7.0.0-1018-aws`,
Intel Xeon 6975P-C, 4 cores, `15.3` GiB; Docker `28.0.4`); Eclipse Temurin JDK `25.0.5+8`, `-Xmx2g`;
PostgreSQL `postgres:18.7-alpine` and RabbitMQ `rabbitmq:4.4.1-management`.

| Benchmark (median of three runs) | Result (`80496c8`) | Spread | Floor / target status |
|---|---|---|---|
| B1 10,000 rows, production cadence | **4.122 s (2,426 msg/s)** | 1.1 % | Floor (`<= 60 s`) and target (`>= 500 msg/s`, `<= 20 s`) met |
| B1 100,000 rows, production cadence | **50.757 s (1,970 msg/s)** | 0.8 % | Target (`<= 200 s`) met |
| B1 10,000 rows, back to back, batch 25 / 100 / 500 | 1.126 / 0.648 / 0.499 s | 10.9 / 1.1 / 2.8 % | 8,881 / 15,432 / 20,040 msg/s (capability) |
| B1 100,000 rows, back to back | 12.049 s (8,299 msg/s) | 6.2 % | capability baseline |
| B2 claim at 300,000 due rows, custom / generic plan | **0.802 / 0.788 ms** | 7.9 / 6.6 % | Floor (`no Sort`, `no Seq Scan`, `0 temp blocks`) and target (`<= 2 ms`) met |
| B4 10,000 deliveries, one engine | **195.89 deliveries/s** | 3.8 % | Floor (`>= 50/s`) and target (`>= 180/s`, `90 %` of 200/s ceiling) met; `0` fairness violations |
| B4 isolation, other tenants' p99 claim-to-attempt | **250.951 ms** | 12.8 % | Pooled p50 `26.7 ms`; floor (`<= 2 s`) and target (`<= 1 s`) met |
| B4 two engines, 4,000 deliveries | **327.595 deliveries/s** | 1.8 % | Target (`>= 200/s`) met |

### Non-reference laptop recordings

All recordings in 4.1 and 4.2 were made on the same laptop. **Environment.** Apple M4 Pro, 14 cores, 48
GiB, macOS 27.2.1; Docker Desktop 29.9.3 whose VM gives the containers 14 CPUs and 7.7 GiB;
PostgreSQL `postgres:18.7-alpine` and RabbitMQ `rabbitmq:4.4.0-management`. B1, B2 and B4 ran in
Gradle's test JVM (Homebrew OpenJDK 25.0.2, `-Xmx2g`); the loopback TLS receiver of B4 runs in that
JVM too and competes with the engine for its CPU. B3 and B5 ran against backend images built from
the measured commit with the local substitute for `docker build backend` (the runtime stage of
`backend/Dockerfile`, Temurin JRE 25.0.5, `-XX:MaxRAMPercentage=75.0`); the load generator ran on
the same laptop.

### 4.1 Remediation step R5.4b, before and after

Recorded in [`results/2026-12-02-5040eec.json`](results/2026-12-02-5040eec.json) (before: the parent
commit `5040eec`) and [`results/2026-12-02-c586d57.json`](results/2026-12-02-c586d57.json) (after:
`c586d57`, the application code of R5.4b), both without tracked changes, the same day, the same
scenarios. B3 was not measured again: R5.4b does not change the ingest path, and its outbox
effect shows in B1 and B5.

Both files record each target as it was worded when it was measured. For B4 with one engine that
was `>= 200 deliveries/s`, which the after file shows as `APPROVED` (the approval of that day) and
which 188.3/s misses. The maintainer later restated that target against the admission ceiling:
`>= 90 %` of `projects x rate-per-project-per-second`, 180 deliveries/s for B4 (sections 5 and 8).
The approved targets are the ones of section 5; the `>= 200 deliveries/s` one-engine wording in
these two recordings is historical, and the recordings are kept as measured rather than
rewritten. The two-engine target, `>= 200 deliveries/s`, is unchanged.

| Benchmark (median of three runs) | Before (`5040eec`) | After (`c586d57`) | Notes |
|---|---|---|---|
| B1 10,000 rows, production cadence | 20.79 s (481 msg/s) | **4.15 s (2,410 msg/s)** | F1: 4 rounds instead of 20 polls; spread 1.4 %; batch p99 3.5 ms (9.0 ms before) |
| B1 100,000 rows, production cadence | not a scenario before; 208 s at 481 msg/s | **51.8 s (1,929 msg/s)** | 40 rounds of 2,500 rows; 77 channels opened per second |
| B1 10,000 rows, back to back, batch 25 / 100 / 500 | 0.92 / 0.52 / 0.39 s | 0.96 / 0.59 / 0.43 s | the publisher itself is unchanged (10,417, 17,007 and 23,364 msg/s after) |
| B1 100,000 rows, back to back | 10.08 s (9,923 msg/s) | 11.22 s (8,912 msg/s) | unchanged code path; run-to-run noise of this laptop |
| B2 claim at 300,000 due rows, custom / generic plan | 0.42 / 0.47 ms | 0.47 / 0.46 ms | execution p50; same plan shape, no Sort, no Seq Scan, 0 temp blocks |
| B4 10,000 deliveries, one engine | 60.0 deliveries/s | **188.3 deliveries/s** | F2: about 1,420 claims of 7 rows instead of 625 of 16; claim statement p50 4.2 ms (12.1 ms); 94 % of the admission ceiling of 200/s (section 8) |
| B4 isolation, other tenants' p99 claim-to-attempt | 279.8 ms | **58.8 ms** | p50 25 ms (148 ms); the slow tenant's other endpoints p99 54 to 67 ms (280 ms); slow endpoint: 5 `TIMEOUT` attempts per run |
| B4 two engines, 4,000 deliveries | 61.9 deliveries/s | **363.2 deliveries/s** | F3: 66 to 92 of about 600 claims empty (242 to 245 of about 494 before); `ClaimFairness` violations 0 in every run including the warm-up (1,252 to 1,312 per run before) |
| B5 drill: 50 events/s, broker stopped 180 s | back to steady state 28 s after the broker start; peak 9,093 rows | **back to steady state within 10 s** of the broker start; peak 8,978 rows | gross drain >= 374/s before and >= 946/s after (from the start to steady state, 5 s sampling); 4,500 WARN lines before, 3 after (F5); oldest unpublished age at the peak 182 s and 180 s by `created_at`, against 121 s and 120 s by `available_at` (F4) |

B5 detail. Both drills ran on fresh `hookrelay-bench` stacks with the backend images built from
the measured commits (the load generator and the sampler ran from the working tree at `16b0c8c`,
with documentation changes uncommitted; the summaries list that commit too). Every one of the
19,500 requests was answered `202` (generator p99 14.3 ms before, 11.8 ms after), readiness was
`200` in every sample, no ERROR line was logged, and after each drill every event had its fan-out
record and no outbox row was left unpublished. Before, the outbox drained 394 rows/s net (444/s
gross) between the samples 6 s and 23 s after the start, as in R5.4 (420/s net); after, the sample
4 s after the start still held 4,243 rows and the one 10 s after held 15, so the drain is only
bounded from below. Before, the publisher logged one WARN line per failed row (4,500 in 180 s);
after, three: one per minute for `send_failed`, reporting `sameReasonNotLoggedAtWarn` 0, 924 and
1,499, every failure still counted. The `created_at` age grew with the outage (180 s at the peak);
the `available_at` age that the gauge reported before R5.4b reached only 120 s, two thirds of the
outage.

### 4.2 First results (remediation step R5.4, `d68b276`)

Recorded in [`results/2026-12-01-d68b276.json`](results/2026-12-01-d68b276.json) (converted to the
summary format by R5.4b), measured on commit `d68b276` with no tracked changes, when the targets
were still proposed.

| Benchmark | Median (three runs) | Spread | Notes |
|---|---|---|---|
| B1 10,000 rows, production cadence | **20.35 s (491 msg/s)** | 0.1 % | 20 polls of 500 rows, a poll takes 61 ms (p50); second invocation 20.66 s |
| B1 10,000 rows, back to back, batch 25 | 1.06 s (9,434 msg/s) | 5.5 % | 377 to 389 channels opened per second; batch p99 2.2 to 3.1 ms |
| B1 10,000 rows, back to back, batch 100 | 0.56 s (18,018 msg/s) | 5.4 % | 180 to 190 channels per second |
| B1 10,000 rows, back to back, batch 500 | 0.43 s (23,202 msg/s) | 3.3 % | 45 to 47 channels per second |
| B1 100,000 rows, back to back | 11.45 s (8,731 msg/s) | 8.3 % | second invocation 10.70 s |
| B2 claim at 300,000 due rows, custom plan | **0.45 ms** execution p50 | 22 % | p99 0.81 ms; no Sort, no Seq Scan, 0 temp blocks (audit: Seq Scan and an 11.7 MB sort, 43 ms) |
| B2 claim at 300,000 due rows, generic plan | **0.42 ms** execution p50 | 4.0 % | p99 0.69 ms; same plan shape |
| B3 ingest at 100/s | 100.0/s, latency p99 5.2 to 6.2 ms | | 18,000 of 18,000 answered `202`; no `429`, no `5xx`, no error; outbox lag p50 0.50 s, p95 0.96 s, p99 1.00 s |
| B3 ingest at 200/s | 200.0/s, latency p99 3.7 to 4.2 ms | | 36,000 `202`; outbox lag p99 1.00 s |
| B3 262,000-byte `data` at 20/s | 20.0/s, latency p99 23.5 ms | | 1,200 `202` |
| B3 probe at 500/s, 60 s | 499.9/s, latency p99 3.8 ms | | all `202`, but the outbox fell behind: 1,374 rows left at the end, lag p99 3.7 s |
| B3 probe at 1,000/s, 30 s | 999.7/s, latency p99 4.2 ms | | all `202`, no `503`; 15,419 rows left, lag p99 33.8 s |
| B4 10,000 deliveries, one engine | **60.5 deliveries/s** | 1.4 % | 625 claims of 16 rows; claim statement p50 6 to 12 ms; no retry, no duplicate |
| B4 isolation, other tenants' p99 | **271 ms** | 2.5 % | p50 138 ms; the slow tenant's other endpoints p99 260 to 281 ms; slow endpoint: 5 `TIMEOUT` attempts per run |
| B4 two engines, 4,000 deliveries | 63.8 deliveries/s | 64 % | runs: 63.2, 63.8 and 104.0/s; 222 to 232 of about 480 claims came back empty in the slow runs (F3) |
| B5 drill, shortened: 50 events/s, broker stopped 180 s | **back to steady state 25 s after the broker start** | | peak 8,994 rows; net drain 420 rows/s (470/s gross); 19,500 of 19,500 answered `202` (p99 15.0 ms); readiness `200` throughout; every event has its fan-out record |

Auth sampling (R5.3) at 500/s with one key, three 30 s runs each: p99 3.4 to 3.8 ms with
`last-used-sampling-seconds=1` and 3.3 to 4.2 ms with 60. No difference is measurable at this
rate; both settings bound the `api_keys` write to at most one per key per second.

### 4.3 B4c, the lane of one hot endpoint (staging game day 2, defect R9.2-GD2-ISOLATION, PR-4)

Non-reference laptop recordings (the laptop of "Non-reference laptop recordings" above, Docker
Desktop 29.9.3, other jobs running: load average 12 to 14 on 14 cores), so run-to-run noise is
about 10 %; the request itself took 5 to 8 ms at the median in the "before" runs and 2 to 5 ms in
the "after" runs, which is load, not code. "Before" is the benchmark commit, the parent of the
lane-capacity change; "after" is the change's code as merged. Each lane row is the median of three
measured runs, each phase-a row one ten-minute run.

| Scenario (dispatcher settings) | Before | After | Notes |
|---|---|---|---|
| Lane, production (start rate 20/s, claims at least 25 ms apart) | 19.2 attempts/s; cycle p50 31 ms, p95 289 ms | 19.1 attempts/s; 32 ms, 277 ms | at most 20 to 21 starts in any second: the start rate binds, and the lane waits for its one-second window (the p95) |
| Lane, start rate lifted | 29.7 attempts/s; cycle p50 34 ms | 31.0 attempts/s; 32 ms | `min-claim-interval` (25 ms) plus the claim binds; claim transaction p50 2.2 ms before, 2.3 to 3.7 ms after |
| Lane, start rate lifted, claims at least 10 ms apart | 64.9 attempts/s; cycle p50 15 ms | 73.4 attempts/s; 14 ms | after: claim transaction p50 1.9 ms; claim commit to the worker's return p50 7 ms, of it the request 2 ms; return to the next claim's commit 6.5 ms |
| Phase a, production | 17.9 attempts/s; 1,414 gaps within D-04, 4,809 outside | 18.1 attempts/s; 1,492 within, 4,816 outside | game day 2 recorded 1,377 within and 4,771 outside; median lateness of the outside gaps 58 and 55 s |
| Phase a, start rate 50/s, claims at least 10 ms apart | 32.6 attempts/s; **13,532 within, 0 outside** | 32.6 attempts/s; **13,544 within, 0 outside** | at most 51 starts in a second |

Two earlier phase-a runs at a start rate of 40/s (the peak demand) with claims 10 ms apart, on the
same code before the rebase onto the v0.4.1 stack, left 1,187 and 1,253 gaps outside at about 31
attempts per second, at most 41 starts in a second: the per-instance limit is approximate and a
freed window is used a claim late, so 40 leaves no headroom.

In every row the healthy endpoint of the other project (`b1`, 10 events/s) had a claim-to-attempt
p99 of 248 to 271 ms, except the lifted lane rows (17 to 42 ms, two runs 228 and 861 ms): its
deliveries are found by the 250 ms poll unless a finished attempt of `a1` wakes the dispatcher
first. No run recorded an
engine failure, an overlapping pair of attempts or an unexplained repeat.

Findings:

- **On the laptop, the phase-a miss comes from the start rate, not the lane's latency.** On
  production settings the laptop reproduces the staging record within about 3 % with a lane whose
  own work takes about 13 to 16 ms. `rate-per-project-per-second` (20 per instance) caps a project's only
  endpoint at 20 attempts per second, and phase a needs up to 40 (ADR-017 amendment of
  2026-12-15). With the defaults no lane speed passes it; the analysis's lane model, extended with
  that cap and the current jitter, leaves about 5,100 gaps outside. Staging's game day 1 lane ran
  at about 16.8 attempts per second, a little below the laptop's 18.7, so staging's lane may be
  slower too: staging measurement 1 below settles it.
- **The lane itself reaches 65 to 73 attempts per second on the laptop** once the start rate is
  out of the way and claims may be 10 ms apart; at the default 25 ms it reaches about 30.
- **The asynchronous claim commit shows no gain on the laptop.** A synchronous commit costs 0.447 ms
  and an asynchronous one 0.06 to 0.075 ms there (pgbench, one client, a one-row update), and the
  extra `SET LOCAL` round trip through Docker Desktop's VM network costs about as much; the claim
  transaction was not faster (p50 2.2 ms before, 2.3 to 3.7 ms after, within the load noise). Its
  expected gain is the flush of staging's Standard SSD data disk.

**Phase a at the C5a rate (added 2026-12-29, defect R9.2-GD3-C5A-GAPS).** The
scenario `hot-endpoint-phase-a-c5a` sends `a1` 4 and `b1` 10 events per second on the production
settings, the load of the staging game day's decision C5a and of the staging load trial. Every phase-a
run now also reports each retry's lateness (`hotRetryLatenessSeconds`: its start on the database clock
minus the due time the scheduler returned, on the JVM's clock). It is meant to compare the code before
and after the larger start margin (ADR-018, amendment of 2026-12-29). A laptop's disk is not staging's,
so it cannot show that staging's lateness fits the margin.

One result, from the nightly run 52453792235 of 2026-12-29 on GitHub's runner (`1af16a3b`, with the larger margin):
5,423 gaps within D-04 and 0 outside; lateness p50 0.136 s, p99 0.373 s, maximum 0.551 s; at most 20 starts of `a1` in
a second. There is no run of the code before the change to compare it with, and the runner's disk is not
staging's either.

Proposed, not approved: as the missing R5.4 target for one endpoint's lane, B4c's phase a on the
candidate settings with no gap outside D-04 and the lane with the start rate lifted at no fewer
than 40 attempts per second on the reference runner. Until the maintainer decides, B4c has no floor.

What staging must measure (before and during game day 3):

1. From game day 2's existing attempts export of GD-3 (`attempts-gd3.csv`): `a1`'s attempt starts
   per one-second window in phase a. B4c predicts a ceiling of 20 to 23 and start-to-start gaps that
   are either a short cycle or a wait of up to about 300 ms for the window. That settles the
   reading of the miss without a new run.
2. Once, on the idle staging host: `pg_test_fsync` on the PostgreSQL data disk (the flush the
   asynchronous claim commit saves).
3. During phase a: `hookrelay_delivery_claim_to_start_seconds` p50 and p99,
   `hookrelay_delivery_attempt_duration_seconds` p50 for `a1`'s outcome, and
   `hookrelay_scheduler_loop_duration_seconds{loop="dispatch"}` p50 and p99 (the claim), which
   together give the staging lane cycle; `a1`'s attempts per second and its most starts in one
   second from the attempts export.
4. Which `rate-per-project-per-second` and `min-claim-interval` the run used, in the evidence
   record, and tenant B's baseline measured with the same settings as the phases.

## 5. Approved targets

Floors gate the `bench` task (B1, B2, B4) or are checked by the operator (B3, B5). Targets apply
to the reference environment. Approved by the HookRelay maintainer on 2026-12-02 (engineering,
with product sign-off where the column says so); the reference measurement is the first nightly
run after the Phase 5 changes reach `main`.

| Path | Floor | Target | Status | Approval owner | Non-reference measurement (R5.4b, after) | Assessment |
|---|---|---|---|---|---|---|
| B1 outbox drain, 10,000 rows, one instance | <= 60 s (>= 167 msg/s) | >= 500 msg/s (<= 20 s); 100,000 rows <= 200 s | APPROVED | HookRelay maintainer (engineering), product sign-off | 4.15 s, 2,410 msg/s; 100,000 rows in 51.8 s | Reference (`80496c8`): **4.122 s (2,426 msg/s)** and **50.757 s** for 100,000 rows. Floor and targets met |
| B2 claim at 300,000 due rows | no Sort or Seq Scan, 0 temp blocks | execution p50 <= 2 ms | APPROVED | HookRelay maintainer (engineering) | 0.47 ms custom, 0.46 ms generic | Reference (`80496c8`): **0.802 ms** custom, **0.788 ms** generic. Floor and target met |
| B3 ingest, 1 KiB, one instance | >= 100 events/s with p99 <= 250 ms and 0 `5xx` | >= 200 events/s with p99 <= 100 ms | APPROVED | HookRelay maintainer (engineering), product sign-off | not measured again (R5.4: 200/s at p99 4 ms) | Floor and target met on laptop in R5.4; the outbox drains ~2,426 rows/s on one instance in B1 (`80496c8`). Compose ingest stays a manual check |
| B4 dispatch, 1,000 endpoints, 20 ms receiver | >= 50 deliveries/s | one engine >= 90 % of the admission ceiling `projects x rate-per-project-per-second` (180 deliveries/s for B4); two engines >= 200 deliveries/s | APPROVED | HookRelay maintainer (engineering), product sign-off | one engine 188.3 deliveries/s (94 % of 200/s); two engines 363.2 deliveries/s | Reference (`80496c8`): **195.89 deliveries/s** one engine (`98 %` of 200/s ceiling), **327.595 deliveries/s** two engines. Floor and targets met |
| B4 isolation, one endpoint sleeping 10 s | other tenants' p99 claim-to-attempt <= 2 s | <= 1 s | APPROVED | HookRelay maintainer (engineering) | 58.8 ms | Reference (`80496c8`): **250.951 ms** p99. Floor and target met |
| B5 recovery, 3 h outage at 50 events/s (540,000 rows) | drains within 60 min | <= 20 min | APPROVED | HookRelay maintainer (engineering), product sign-off | drill extrapolation: at most 10.0 min (gross drain >= 946/s), plus at most the 60 s publish backoff of the oldest rows (before v0.4.1; rows that never reached the broker are now due at once, section 6); R5.4b before: 22.9 min | Floor and target met on the laptop by extrapolation (missed before F1); accepted as Phase 5 evidence by the maintainer. The full 3-hour drill is a capacity follow-up after the staging game day, not part of R9.2 (maintainer decision P5, 2026-12-12; [staging-game-day.md, section 13](../operations/staging-game-day.md#13-capacity-follow-up-the-3-hour-broker-drill)) |

The approval also covers the defaults earlier steps asked R5.4 to measure (section 7). The master
plan is frozen for the remediation programme, so its open-decisions list is not edited here; the
decisions are recorded in `docs/architecture.md` (ADR-021 addendum of R5.4b, "Maintainer
decisions").

## 6. Evaluation of the audit's "10,000 rows in 60 seconds"

The audit's suggested acceptance (section J, P1-8) was a 10,000-row backlog drained in under 60 s
on one instance against Testcontainers RabbitMQ.

- **Feasibility.** 60 s means 167 msg/s. The batched publisher of R5.1 needs one claim
  transaction, 25 publishes, one confirm wait and one fenced `UPDATE ... ANY(?)` per batch of 25,
  about 1.7 ms per batch here (p50), about 10,000 msg/s when polls run back to back. Until R5.4b,
  one poll published at most `batch-size x max-batches-per-poll` = 500 rows and then rested
  `poll-interval` = 1 s, so one instance drained at most `500 / (1 s + poll time)`, measured 481
  to 491 msg/s. Since R5.4b a saturated poll is followed at once by up to `max-immediate-polls`
  (4) more, so a round publishes up to 2,500 rows before the pause: measured 2,410 msg/s. The floor
  stays about 14 times below the production cadence: a safe automated gate on shared CI runners,
  far too lenient as a product target.
- **Business relevance.** Drain rate matters for recovery, not for steady state: at steady ingest
  the outbox lag is bounded by the poll interval (measured p99 1.0 s at 100 and 200 events/s). A
  backlog drains only while the drain rate d exceeds the ingest rate r, in `backlog / (d - r)`. A
  3-hour outage at 50 events/s leaves 540,000 rows. At the floor (167 msg/s) recovery takes 77
  minutes; at the old production cadence (the R5.4 drill drained 420 rows/s net) about 21.5
  minutes; since R5.4b at most 10 minutes by the drill's lower bound
  (946 rows/s gross), and about 4 minutes at B1's production-cadence rate of 2,410 rows/s. Rows
  that never reached the broker during the outage are due again at once (ADR-021 addendum of
  2026-12-15, defect R9.2-GD2-DRAIN); only rows the broker answered with a failure
  (`negative_confirm`, `unroutable_return`, `confirm_timeout`) and a row whose own send failed wait
  up to `max-publish-backoff-seconds` (60 s) more. Before that change every row of a failed poll backed
  off, so at an ingest rate below the 25 rows a failed poll tries the oldest rows reached the 60 s
  cap and stayed unpublished for up to 60 s after the broker accepted connections again. The same
  arithmetic bounds steady ingest: one instance keeps the backlog bounded up to about 2,400 events/s
  (481 before R5.4b, which the R5.4 probes at 500/s and 1,000/s showed).
- **Decision.** 10,000 rows in <= 60 s stays the automated floor and >= 500 msg/s is the approved
  target (maintainer, 2026-12-02); revisit both when the beta ingest expectation is known
  (`HOOKRELAY_OVERVIEW.md` states none).

## 7. Defaults of earlier steps (approved 2026-12-02)

| Default (step) | Measured | Observation | Status |
|---|---|---|---|
| `outbox.batch-size` 25, `max-batches-per-poll` 20 (R5.1a) | B1 | Batch 25 costs about 1.7 ms; 100 and 500 raise the back-to-back rate to about 17,000 and 23,000 msg/s. With the adaptive round of R5.4b the production cadence reaches 2,410 msg/s at batch 25 | approved as proposed |
| `outbox.max-immediate-polls` 4 (R5.4b, finding F1) | B1, B5 | A round of up to 5 polls (2,500 rows) before the 1 s pause; 0 restores the old cadence (rollback lever). The value bounds a round to about 5 x the poll time, so the scheduler's lifecycle stop never waits long for it | engineering default implementing the ordered F1; recorded for the maintainer (see the R5.4b report) |
| Channel churn, one channel per batch (R5.1a) | B1 | about 96 channels per second on the production cadence at saturation since R5.4b (19.6 before), 77 per second for 100,000 rows; about 420 per second back to back at batch 25, 46 at batch 500 | accepted (maintainer, 2026-12-02) |
| `metrics-sample-interval` 10 s (R5.1a) | not measured | the sample runs once per poll at most, as one index probe since V23 | approved as proposed |
| `dispatcher.min-claim-interval` 25 ms (R5.4b, finding F2) | B4 | Claims follow finished attempts (and freed start-rate windows) at once but at least 25 ms apart: about 27 claims per second on a busy engine, as many as before when idle; equal to `polling-interval` turns the trigger off (rollback lever) | engineering default implementing the ordered F2; recorded for the maintainer (see the R5.4b report) |
| Hikari pool 24, Tomcat 48, connection timeout 2,000 ms, web floor 4 (R3.4) | B3 probes | no `503` up to 1,000 events/s with the dispatcher off; ingest p99 4 ms. The completion-triggered claim still holds one connection at a time on the dispatch thread, so the budget is unchanged | approved as proposed; the worker reserve `min(workers, 8)` was not exercised by the Compose stack (no dispatcher), so R7.3's receiver measures it |
| `auth.last-used-sampling-seconds` 60 (R5.3) | B3 at 500/s | no measurable p99 difference against 1 s | approved as proposed |
| Retention batch size, max batches per run, `idx_deliveries_endpoint` write cost, queue `max-length` 100,000 against broker memory (R5.2) | not measured | outside B1 to B5 | approved as proposed; measure in a follow-up before the beta |
| `RECONCILE_STALE_DESTINATIONS` at scale (R4.2, R4.4) | not measured | outside B1 to B5 | measure in a follow-up |

## 8. Findings of R5.4 and what R5.4b did with them

- **F1, outbox cadence: fixed.** A scheduled round now polls again at once while each poll is
  saturated, at most `max-immediate-polls` (4) further polls; a slow poll (`poll-interval` or
  longer), a short batch or a failed row ends the round, and an idle or failing publisher polls
  once per second as before (ADR-021 addendum of R5.4b). B1: 481 to 2,410 msg/s; 100,000 rows in
  51.8 s.
- **F2, dispatch cadence: fixed.** The dispatch loop waits for a finished attempt since the
  previous claim (or for a start-rate window to free up), at most `polling-interval -
  min-claim-interval`, and claims at once, at least `min-claim-interval` (25 ms) after the previous
  claim (ADR-017 amendment). B4 one engine: 60.0 to 188.3 deliveries/s. **The B4 target equals
  the workload's admission ceiling.** Each of B4's 10 projects may start at most
  `rate-per-project-per-second` (20) attempts per second on one instance, so one engine can start
  at most 200 per second, exactly the target; the measured 188.3/s is 94 % of that ceiling (the
  remaining 6 % was not broken down further; claims are at least 25 ms apart and take a few
  milliseconds each, so a freed window is used a little late). No dispatcher can sustain more than
  the ceiling (the per-instance limit is approximate, but only by
  the one claim batch a project just below its limit can still receive). Two engines, whose
  admission is per instance, deliver 363.2/s. The maintainer stated the one-engine target as
  `>= 90 %` of `projects x rate-per-project-per-second` (180/s for B4, met at 188.3/s) and the
  two-engine target as `>= 200/s` (met at 363.2/s). Changing B4's workload would only move the
  ceiling, and raising the default start rate would weaken tenant fairness, so both were rejected.
- **F3, claim contention between engines: fixed.** Statement 1 over-selects four times the fleet's
  widest claim, statement 2 locks the first `free` lockable candidates in rank order, and a second
  round of statements 2 and 3 replaces rows that statement 3 had to drop because another instance
  committed them in flight in between (ADR-017 amendment). B4 two engines: 61.9 to 363.2
  deliveries/s; `ClaimFairness` violations 0 in every run (1,252 to 1,312 before), and R3.5's rule
  holds at 10 projects x 100 endpoints (`CompletionTriggeredDispatchIntegrationTest`).
- **F4, outbox age gauge during an outage: fixed.** The age gauge, renamed from
  `oldest_pending_age_seconds` to `hookrelay.outbox.oldest_unpublished_age_seconds`, is measured from
  `created_at` over every unpublished row (`PENDING` or `IN_FLIGHT`), served by the partial index
  of V23. B5: 180 s at the peak of a 180 s outage, where the old
  `available_at` age stayed at 120 s; `OutboxIntegrationTest` pauses the shared RabbitMQ container
  and asserts the growth.
- **F5, outage log volume: fixed.** A publish failure logs at WARN at most once per reason per
  minute, each WARN line ending with the exact number of rows of that reason logged at DEBUG since
  the previous one, and every failure is still counted in `hookrelay.outbox.publish_failures`.
  B5: 3 WARN lines in a 180 s outage instead of 4,500.
- **F6, readiness during an outage (R6.2, confirmation).** Readiness stayed `200` throughout both
  drills and ingest answered `202` throughout, as D-11 intends.

## 9. Limitations

- One laptop. Each benchmark set ran once per commit for the recorded results (the R5.4b B4
  numbers were also measured during development, within a few per cent of the recorded ones); the
  B3 probes of R5.4, the near-limit payload run and the drills are single measurements.
- B4's engines are in-process instances of the production classes (no Spring context, no HTTP
  ingress), use the execution suite's one-second retry step, and share the JVM with the receiver.
  Two-JVM evidence comes from R7.3; R9.2 records the live two-JVM run as not executed and carries
  it to R9.3 (maintainer decision P6, 2026-12-12).
- B5 was run shortened (3 minutes instead of 10); section 6 extrapolates with the measured drain
  rate.
- `docker build backend` cannot run on the implementer's machine; the images under test were
  built from host-built jars with the same runtime stage. CI builds the real Dockerfile.
- Reference results cover the automated `bench` scenarios (B1, B2 and B4 at `main` `80496c8`,
  nightly run `46956926980`); B3 and B5 remain manual Compose measurements on a single laptop because
  the nightly job does not stand up a Compose stack.

## 10. Rollback

The harness changes no application code; removing the `bench` task, the `bench` job of
`.github/workflows/nightly.yml`, `scripts/bench/` and the benchmark classes rolls it back
completely. The R5.4b behaviour has configuration levers that need no redeploy of code:
`hookrelay.outbox.max-immediate-polls: 0` restores one poll per `poll-interval`, and
`hookrelay.delivery.dispatcher.min-claim-interval` equal to `polling-interval` turns the
completion trigger off. The V23 index is only maintained, never required, by the previous build.
