# Capacity benchmarks and PROPOSED targets

Remediation step R5.4 (audit H-12, H-03, section J P0-3 and P1-8, section K). This document is the
procedure for measuring HookRelay's throughput-critical paths, the targets they are measured
against, and the first recorded results.

> **Every target in this document is PROPOSED. None is approved.** The approval owner is the
> HookRelay maintainer (engineering), with product sign-off, in the R5.4 pull request (ruling
> X-16). Until then only the lenient **floors** gate automation, in the nightly `bench` job.
>
> **The first results are non-reference.** They were measured on the implementer's laptop
> (section 4). They show that the procedure works and where the structural limits are; they are
> not evidence of production capacity, and no host sizing may be derived from them.

## 1. What is measured

| ID | Path | Harness | Fixed dataset | Automated gate (floor) |
|---|---|---|---|---|
| B1 | Outbox drain, one instance | `OutboxDrainBenchmark` (PostgreSQL and RabbitMQ in Testcontainers) | 10,000 due PENDING rows, 1 KiB payloads, no consumer; variants: 10,000 rows with polls back to back at batch size 25, 100 and 500; 100,000 rows back to back | median drain of 10,000 rows on the production cadence <= 60 s |
| B2 | Outbox claim plan at scale | `ClaimPlanBenchmark` (PostgreSQL) | 300,000 due rows (the audit's dataset); 20 `EXPLAIN (ANALYZE, BUFFERS)` per run, custom and generic plan | no Sort node, no Seq Scan of `outbox_messages`, 0 temp written blocks, Index Scan of `idx_outbox_pending_due` |
| B3 | HTTP ingest, one instance | `scripts/bench/ingest_load.py` against a disposable Compose stack | open loop, 1 KiB `data`, unique `Idempotency-Key` per request, 60 s per run | none in CI; the operator checks the floor in section 5 |
| B4 | Dispatch throughput and slow-tenant isolation | `DispatchThroughputBenchmark` (PostgreSQL, loopback TLS receiver, the R3.5 engine harness) | 10 projects x 100 endpoints, receiver answers `200` after 20 ms; 10,000 due deliveries; isolation: 1,000 deliveries arriving at 40/s while one endpoint answers after 10 s; contention: 4,000 deliveries, two engines | median >= 50 deliveries/s; other tenants' median p99 claim-to-attempt latency <= 2 s |
| B5 | Broker-outage recovery drill | manual, disposable Compose stack | ingest at 50 events/s, RabbitMQ stopped for 10 minutes | none (manual) |

B1, B2 and B4 are JUnit classes tagged `bench` (`Tags.BENCH`). `./gradlew check` never runs them;
`./gradlew bench` runs only them (section 3). The harness's own unit tests run in `check`.

## 2. Method

- **Run plan.** Every benchmark runs one warm-up, whose result is discarded, and then three
  measured runs. The **median** of the three is the reported value; the result file also records
  every run, the minimum, the maximum and the spread. Warm-ups use the same workload, except B1's
  100,000-row benchmark and B4's throughput and contention benchmarks, whose warm-ups use 10,000
  rows and 1,000 deliveries; the result file says which.
- **Percentiles** are nearest-rank: the smallest observed sample such that at least p % of the
  samples are at most that value. No interpolation, so every percentile is an observed sample.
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
  that did not succeed.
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

### B1, B2 and B4 (about 20 minutes on the laptop of section 4)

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
```

Each benchmark writes `build/reports/bench/<name>.json` (B2 also the last plan as
`<name>-plan.json`) and fails only when its floor is missed, after writing the file. The task is
never up to date, so a repeated invocation measures again. The nightly workflow
(`.github/workflows/nightly.yml`, scheduled and manual dispatch only) runs the same task and
uploads `build/reports/bench/` and the bench JUnit XML.

### B3: ingest against a disposable Compose stack

From the repository root. `scripts/bench/compose.bench.yml` turns fan-out on, raises the project
request limit (the default of 1,000 requests per 60 s, about 17/s, would otherwise turn any run
above that rate into a measurement of the limiter; the limiter's UPSERT still runs on every
request) and turns the retention job off.

```bash
export SIGNING_ENCRYPTION_KEY="$(openssl rand -base64 32)"
export POSTGRES_PASSWORD="$(openssl rand -hex 24)"
export RABBITMQ_DEFAULT_PASS="$(openssl rand -hex 24)"
export HOOKRELAY_DEV_API_KEY="hr_live_benchkey_$(openssl rand -hex 24)"
bench_compose() {
  docker compose -p hookrelay-bench -f docker-compose.yml -f scripts/bench/compose.bench.yml "$@"
}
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
`BENCH_AUTH_LAST_USED_SAMPLING_SECONDS=1 bench_compose up -d --wait backend`.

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
```

### B5: broker-outage recovery drill

On a fresh `bench_compose up -d --build --wait` stack. Terminal 1 offers 50 events/s for 20
minutes; terminal 2 samples the backlog every 5 s; terminal 3 stops and starts the broker and
notes the times.

```bash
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
the generator's status histogram (every response must be `202`), and that every event has a
fan-out record:

```bash
bench_compose exec -T postgres psql -U hookrelay -d hookrelay -At -c \
  "SELECT count(*) FROM events e WHERE NOT EXISTS (SELECT 1 FROM event_fanouts f
   WHERE f.project_id = e.project_id AND f.event_id = e.id)"
```

The expected `0` holds once fan-out has caught up. Recovery from an outage of length T at ingest
rate r takes `r * T / (d - r)` seconds, where d is the gross drain rate;
`hookrelay.outbox.backlog` replaces the SQL sample once R6.1 exposes the metric.

### Recording a result

```bash
python3 scripts/bench/collect_results.py --reports backend/build/reports/bench \
  --label "non-reference: <machine>" \
  --out "docs/capacity/results/$(date -u +%Y-%m-%d)-$(git rev-parse --short=7 HEAD).json"
```

The file name is the UTC date of the measurement and the measured commit. The release process
records one result per release candidate on the reference environment (labelled `reference`);
other recordings are labelled `non-reference` with the machine. Results are not recorded per
pull request.

## 4. First results (non-reference)

Recorded in [`results/2026-12-01-d68b276.json`](results/2026-12-01-d68b276.json), measured on
commit `d68b276` with no tracked changes. The application code under test is unchanged by this
step.

**Environment.** Apple M4 Pro, 14 cores, 48 GiB, macOS 27.2.1; Docker Desktop 29.9.3 whose VM
gives the containers 14 CPUs and 7.7 GiB; PostgreSQL `postgres:18.7-alpine` and RabbitMQ
`rabbitmq:4.4.0-management`. B1, B2 and B4 ran in Gradle's test JVM (Homebrew OpenJDK 25.0.2,
`-Xmx2g`); the loopback TLS receiver of B4 runs in that JVM too and competes with the engine for
its CPU. B3 and B5 ran against the backend image built from the same commit with the local
substitute for `docker build backend` (the runtime stage of `backend/Dockerfile`, Temurin JRE
25.0.5, `-XX:MaxRAMPercentage=75.0`); the load generator ran on the same laptop.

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
| B4 two engines, 4,000 deliveries | 63.8 deliveries/s | 64 % | runs: 63.2, 63.8 and 104.0/s; 222 to 232 of about 480 claims came back empty in the slow runs (section 8, F3) |
| B5 drill, shortened: 50 events/s, broker stopped 180 s | **back to steady state 25 s after the broker start** | | peak 8,994 rows; net drain 420 rows/s (470/s gross); 19,500 of 19,500 answered `202` (p99 15.0 ms); readiness `200` throughout; every event has its fan-out record |

Auth sampling (R5.3) at 500/s with one key, three 30 s runs each: p99 3.4 to 3.8 ms with
`last-used-sampling-seconds=1` and 3.3 to 4.2 ms with 60. No difference is measurable at this
rate; both settings bound the `api_keys` write to at most one per key per second.

## 5. PROPOSED targets

Floors gate the `bench` task (B1, B2, B4) or are checked by the operator (B3, B5). Targets apply
to the reference environment, which the maintainer defines when approving them.

| Path | Floor | PROPOSED target | Status | Approval owner | Non-reference measurement | Assessment |
|---|---|---|---|---|---|---|
| B1 outbox drain, 10,000 rows, one instance | <= 60 s (>= 167 msg/s) | >= 500 msg/s (<= 20 s); 100,000 rows <= 200 s | PROPOSED | HookRelay maintainer (engineering), product sign-off | 20.35 s, 491 msg/s | Floor met. Target missed on the production cadence by design (F1); the publisher itself reaches 9,434 msg/s |
| B2 claim at 300,000 due rows | no Sort or Seq Scan, 0 temp blocks | execution p50 <= 2 ms | PROPOSED | HookRelay maintainer (engineering) | 0.45 ms custom, 0.42 ms generic | Floor and target met |
| B3 ingest, 1 KiB, one instance | >= 100 events/s with p99 <= 250 ms and 0 `5xx` | >= 200 events/s with p99 <= 100 ms | PROPOSED | HookRelay maintainer (engineering), product sign-off | 200/s at p99 4 ms; 1,000/s at p99 4 ms | Floor and target met for HTTP; above about 480/s the outbox backlog grows (F1) |
| B4 dispatch, 1,000 endpoints, 20 ms receiver | >= 50 deliveries/s | >= 200 deliveries/s | PROPOSED | HookRelay maintainer (engineering), product sign-off | 60.5 deliveries/s | Floor met with 21 % margin; target unreachable with the defaults (F2) |
| B4 isolation, one endpoint sleeping 10 s | other tenants' p99 claim-to-attempt <= 2 s | <= 1 s | PROPOSED | HookRelay maintainer (engineering) | 271 ms | Floor and target met |
| B5 recovery, 3 h outage at 50 events/s (540,000 rows) | drains within 60 min | <= 20 min | PROPOSED | HookRelay maintainer (engineering), product sign-off | 21.5 min, extrapolated from the drill's net drain of 420 rows/s | Floor met; target narrowly missed on the production cadence (F1) |

The approval also covers the PROPOSED defaults earlier steps asked this step to measure
(section 7). The approval, or changed numbers, is recorded in this table and in the R5.4 pull
request; the master plan is frozen for the remediation programme, so its open-decisions list is
not edited here.

## 6. Evaluation of the audit's "10,000 rows in 60 seconds"

The audit's suggested acceptance (section J, P1-8) was a 10,000-row backlog drained in under 60 s
on one instance against Testcontainers RabbitMQ.

- **Feasibility.** 60 s means 167 msg/s. The batched publisher of R5.1 needs one claim
  transaction, 25 publishes, one confirm wait and one fenced `UPDATE ... ANY(?)` per batch of 25,
  and measured 1.7 ms per batch here (p50), 9,434 msg/s when polls run back to back. On the
  production cadence, one poll publishes at most `batch-size x max-batches-per-poll` = 500 rows
  and then rests `poll-interval` = 1 s, so one instance drains at most `500 / (1 s + poll time)`,
  measured 491 msg/s. The floor is about 3 times below the production cadence and about 55 times
  below the publisher's capability: a safe automated gate on shared CI runners, far too lenient
  as a product target.
- **Business relevance.** Drain rate matters for recovery, not for steady state: at steady ingest
  the outbox lag is bounded by the poll interval (measured p99 1.0 s at 100 and 200 events/s). A
  backlog drains only while the drain rate d exceeds the ingest rate r, in `backlog / (d - r)`. A
  3-hour outage at 50 events/s leaves 540,000 rows. At the floor (167 msg/s) recovery takes 77
  minutes; at the production cadence measured here (the drill drained 420 rows/s net) about
  21.5 minutes; at the publisher's back-to-back capability under a minute. The same arithmetic
  bounds steady ingest: above about 480 events/s per instance the backlog grows without bound,
  which the 500/s and 1,000/s probes showed (section 4).
- **Recommendation.** Keep 10,000 rows in <= 60 s as the automated floor; propose >= 500 msg/s
  as the target, which needs the adaptive trigger of finding F1 (the production cadence cannot
  reach it on any hardware); revisit both when the beta ingest expectation is known
  (`HOOKRELAY_OVERVIEW.md` states none).

## 7. PROPOSED defaults of earlier steps

| Default (step) | Measured | Observation | Decision needed |
|---|---|---|---|
| `outbox.batch-size` 25, `max-batches-per-poll` 20 (R5.1a) | B1 | Batch 25 costs 1.7 ms; 100 and 500 raise the back-to-back rate to 18,018 and 23,202 msg/s. On the production cadence neither value changes the drain rate as much as the pause does (F1) | approve, or raise together with an adaptive trigger |
| Channel churn, one channel per batch (R5.1a) | B1 | 19.6 channels per second on the production cadence at saturation; 368 to 389 per second back to back at batch 25, 45 to 47 at batch 500 | accept, or tie to the batch size |
| `metrics-sample-interval` 10 s (R5.1a) | not measured | the sample runs once per poll at most | approve as is |
| Hikari pool 24, Tomcat 48, connection timeout 2,000 ms, web floor 4 (R3.4) | B3 probes | no `503` up to 1,000 events/s with the dispatcher off; ingest p99 4 ms | approve for ingest; the worker reserve `min(workers, 8)` was not exercised (the Compose stack has no dispatcher), so measure it with R7.3's receiver |
| `auth.last-used-sampling-seconds` 60 (R5.3) | B3 at 500/s | no measurable p99 difference against 1 s | approve 60 (fewer row versions, same latency) |
| Retention batch size, max batches per run, `idx_deliveries_endpoint` write cost, queue `max-length` 100,000 against broker memory (R5.2) | not measured | outside B1 to B5 | measure in a follow-up before the beta |
| `RECONCILE_STALE_DESTINATIONS` at scale (R4.2, R4.4) | not measured | outside B1 to B5 | measure in a follow-up |

## 8. Findings for the owning steps

Performance defects are reported, not fixed here.

- **F1, outbox cadence (owner: the R5.1 line, follow-up step).** On the production cadence one
  instance drains at most `batch-size x max-batches-per-poll / (poll-interval + poll time)`,
  491 msg/s here, although the publisher reaches 9,434 msg/s back to back at the same batch size.
  The PROPOSED >= 500 msg/s target is therefore unreachable by construction, recovery from a
  3-hour outage takes about 21.5 minutes instead of about one, and steady ingest above about 480
  events/s per instance grows the backlog without bound (1,000/s for 30 s left 15,419 rows and
  33.8 s of lag). R5.1a deferred the adaptive trigger to this step: skip the `poll-interval` pause
  after a saturated poll (every batch full), keep it when the backlog is empty.
- **F2, dispatch cadence (owner: R3.1/R3.2 line, follow-up step).** One engine claims at most
  `max-concurrent-claims` (16) rows per poll and polls on a fixed 250 ms delay, so it starts fewer
  than 64 attempts per second however fast receivers answer; measured 60.5/s with a 20 ms
  receiver, 21 % above the floor and far below the PROPOSED 200/s. Options: claim again as soon as
  workers free up, or size the worker pool and polling interval against the connection budget.
- **F3, claim contention between engines (owner: R3.2, with R3.5's fairness rule).** Two engines
  rank the same oldest `free` candidates in statement 1, so the second of two overlapping claims
  skip-locks all of them in statement 2 and comes back empty although other projects have idle
  endpoints with due work. With both poll loops in phase (the in-JVM setup starts them together;
  nothing in the fixed-delay design pulls real instances apart), 222 to 232 of about 480 claims per
  run came back empty and two engines delivered 63/s, no more than one; R3.5's `ClaimFairness`
  flags every such poll as a violation (S6's zero-violation result does not hold at 10 projects x
  100 endpoints). Safety is unaffected: no duplicate, no invariant violation. Options:
  over-select candidates in statement 1 (for example `LIMIT 4 x free`) and lock the first `free`
  that are free, or randomise the tie-break per instance. ADR-024's "second instance" trigger
  depends on this.
- **F4, outbox age gauge during an outage (owner: R6.1/R6.3).** `oldest_pending_age_seconds` is
  measured from `available_at`, which every failed publish pushes forward by its backoff, so it
  under-reports during a broker outage (B5: 120 s after a 180 s outage). Alert on the backlog
  count, or add an age from `created_at`.
- **F5, outage log volume (owner: R6.x logging).** Each poll during an outage releases one batch
  with one WARN line per row: 3,800 lines in the 3-minute drill (21 per second), so about 230,000
  in a 3-hour outage. Aggregate or rate-limit them.
- **F6, readiness during an outage (R6.2, confirmation).** Readiness stayed `200` throughout the
  drill and ingest answered `202` throughout, as D-11 intends.

## 9. Limitations

- One laptop, one invocation of each benchmark set (B1 twice). The B3 probes at 500/s and
  1,000/s, the near-limit payload run and the drill are single measurements; the sampling
  comparison has three runs per setting.
- B4's engines are in-process instances of the production classes (no Spring context, no HTTP
  ingress), use the execution suite's one-second retry step, and share the JVM with the receiver.
  Two-JVM evidence comes from R7.3 and R9.2.
- B5 was run shortened (3 minutes instead of 10) to validate the procedure; section 6
  extrapolates with the measured drain rate.
- `docker build backend` cannot run on the implementer's machine; the image under test was built
  from the host-built jar with the same runtime stage. CI builds the real Dockerfile.

## 10. Rollback

The harness changes no application code. Removing the `bench` task, the `bench` job of
`.github/workflows/nightly.yml`, `scripts/bench/` and the benchmark classes rolls it back
completely.
