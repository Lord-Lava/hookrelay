# Capacity benchmark scripts

Remediation steps R5.4 and R5.4b. The procedure, the dataset sizes, the approved targets (maintainer
decision of 2026-12-02; they apply to the reference environment, the GitHub-hosted ubuntu-24.04
runner of the nightly bench job) and the recording convention are in
[`docs/capacity/README.md`](../../docs/capacity/README.md); this file lists what is here and how to
run it against a disposable Compose stack.

| File | Purpose |
|---|---|
| `ingest_load.py` | Open-loop load generator for `POST /v1/events` (B3, B5). Standard library only. |
| `collect_results.py` | Collects result files into one compact recorded summary (key numbers per scenario, one machine description, the commits and the label), refusing any result without an environment fingerprint; `--full-out` also writes the full collection, `--summarise` converts an older full file. |
| `compose.bench.yml` | Overlay for `docker-compose.yml`: fan-out on, project request limit raised, retention off. |
| `sql/seed_outbox.sql` | `generate_series` seeder for due PENDING outbox rows (B1, B2; the JUnit benchmarks run it too). |
| `sql/explain_claim.sql` | `EXPLAIN (ANALYZE, BUFFERS)` of the outbox batch claim in both plan modes (B2). |
| `sql/outbox_lag.sql` | Outbox lag percentiles of the rows created since an instant (B3). |
| `sql/outbox_backlog.sql` | One backlog sample for the broker-outage drill (B5). |

The unit tests are `scripts/test_bench_ingest_load.py` and `scripts/test_bench_collect_results.py`;
CI runs them with the other script tests (`python3 -m unittest discover -s scripts -p 'test_*.py'`).

## Run the ingest benchmark against a disposable stack

Only against a stack started for the purpose: its own Compose project name, its own volumes,
generated credentials, no real data. From the repository root:

```bash
export SIGNING_ENCRYPTION_KEY="$(openssl rand -base64 32)"
export POSTGRES_PASSWORD="$(openssl rand -hex 24)"
export RABBITMQ_DEFAULT_PASS="$(openssl rand -hex 24)"
export HOOKRELAY_DEV_API_KEY="hr_live_benchkey_$(openssl rand -hex 24)"
bench_compose() {
  docker compose -p hookrelay-bench -f docker-compose.yml -f scripts/bench/compose.bench.yml "$@"
}
bench_compose up -d --build --wait

python3 scripts/bench/ingest_load.py --base http://127.0.0.1:8080 \
  --key-env HOOKRELAY_DEV_API_KEY --rate 100 --duration 60 --warmup 10 --runs 3 \
  --out backend/build/reports/bench/ingest-100.json

bench_compose down --volumes
```

`--key "$HOOKRELAY_DEV_API_KEY"` works too, but puts the key in the process list; `--key-env`
reads it from the environment. The report records the target as `scheme://host:port` only and
never contains the key. Every request carries the key in `X-Api-Key`, so `--base` must be
`https://` (certificate and host name verified) unless its host is loopback (`localhost`,
`127.0.0.0/8` or `::1`, the Compose stack above); a plain `http://` URL to any other host is
refused before a request is sent.

Options: `--rate` (offered requests per second), `--duration` (seconds per measured run),
`--concurrency` (worker threads, one keep-alive connection each, default 32), `--payload-bytes`
(serialised size of `data`, default 1024), `--idempotency none|unique` (default `unique`),
`--warmup` (discarded seconds before the runs), `--runs` (measured runs, median reported),
`--timeout`, `--event-type`, `--out`, `--requests-out` (the per-request records, by default `--out`
with the suffix `.requests.jsonl`), `--tenant` (a label written into every record) and
`--fail-fast` (stop at the first response other than `202` or the first request error).

The report holds, per run, the achieved send rate (pacing), the achieved and accepted response
rates, latency percentiles measured from each request's scheduled time, the service time from the
actual start, the status histogram, `429` and `5xx` counts, errors by exception type and by class
(`connect_timeout`, `read_timeout`, `connection_refused`, `connection_reset`, `tls`, `dns`,
`other`), the planned, sent and not-sent request counts, plus the environment fingerprint; at the
top, `status` (`running`, `complete`, `stopped`, `interrupted` or `failed`) and `stop` (why it ended
early). A non-2xx status is counted, never raised. It is rewritten every 10 s while the generator
runs and at the end, each time by renaming a complete file over it.

Per-request records (game day R9.2-D7): one JSON line per request, appended and flushed at once, so
the records written before a kill survive it (the requests in flight at the kill, at most
`--concurrency`, have none): `seq`, `run`, `tenant`, `scheduledAt` and `startedAt` (UTC,
milliseconds), `durationMs`, `status` (or null), `errorClass` and `error` (the exception's type and
the operating system's or TLS library's fixed reason; never the key, a header value, a body or bytes
the peer sent). With `--fail-fast` the generator prints one `STOP` line (sequence, start time,
class), lets the requests in flight finish and exits with 3; SIGTERM and SIGINT stop it the same
way (exit 143 or 130).

Memory (game day R9.2-D8) is bounded whatever the run's length: counters, at most four scheduled
requests per worker, one TLS context per run and four latency sketches. A sketch keeps the exact
count, minimum, maximum and mean and counts the values in logarithmic buckets of relative width
0.2 %; its nearest-rank percentile is the representative of the bucket that holds that rank, within
0.1 % of the exact nearest-rank sample (before the report's rounding to 0.001 ms; values up to
0.001 ms count as 0 ms), and the minimum and maximum are returned exactly. Measured with a loopback stub answering `202`, 16 workers, Python
3.13 on Linux, peak RSS from `getrusage` of the generator process: 21,000 requests at 10 per second
(GD-1's rate and length) 27.4 MiB, against 63.0 MiB before the change; at 350 per second, 2,100
and 21,000 requests 27.7 and 27.8 MiB, against 27.0 and 62.8 MiB before (it kept every request's
result, about 2 KB each, and created one TLS context, about 0.9 MiB, per connection).
`scripts/test_bench_ingest_load.py` checks that 6,000 requests take less than 4 MiB more than
500.
