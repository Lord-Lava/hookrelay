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

**Status (2026-12-12): not run.** The environment is provisioned but not deployed
([staging-deployment.md, section 1](staging-deployment.md#1-readiness-record)). Section 2 lists the
prerequisites that do not exist yet and the decisions the maintainer must take **before** the day;
nothing in this document changes an acceptance criterion of the plan. Metric and alert names were
checked against [`deploy/alerts/hookrelay.rules.yml`](../../deploy/alerts/hookrelay.rules.yml) (34
rules) and the catalogue of [observability.md](../observability.md) on `main` @ `e30ea851`.

## Contents

1. [Roles, rules and authority](#1-roles-rules-and-authority)
2. [Prerequisites and pre-registered decisions](#2-prerequisites-and-pre-registered-decisions)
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

## 1. Roles, rules and authority

| Role | Who | Does |
|---|---|---|
| Conductor | the maintainer (or a delegate the maintainer names) | holds the staging identities and the Azure access, starts and stops VMs, unlocks, edits the staging SOPS store (GD-6 master-key rotation, G-A3), announces every injection with its UTC time, decides stop and continue |
| Operator | **a person who did not write the runbooks** (criterion 9; the runbooks were written in the maintainer's remediation sessions, so the maintainer is an author) | executes the GD-6 runbooks, the GD-1, GD-2 and GD-4 runbooks and G-A2 **verbatim** from `docs/runbooks/` on `main`, and logs every ambiguity as a deviation; needs SSH to both hosts (a personal key added to `deploy`'s `authorized_keys`, the operator's address in both NSGs, in `/etc/hookrelay/egress.conf` and in the storage firewall) but never the host or dump identities |
| Scribe | the conductor, the operator or a third person | keeps the UTC timeline, copies outputs into the evidence file, runs the hygiene grep |

Rules:

- **Staging only.** `hookrelay-staging` and its two VMs. Nothing here names `hookrelay-beta` or
  `hr-beta`; a command that would is a stop. GD-4 destroys the staging database volume.
- **Synthetic data only.** The tenants, keys, endpoints and accounts of
  [staging-deployment.md, sections 15 and 20](staging-deployment.md#20-synthetic-tenants-and-end-to-end-delivery-acceptance).
- **No fixes during the day.** A defect is logged with its owning step (section 10); a blocking one
  stops the exercise, is fixed through a reviewed pull request and a new release candidate, and the
  exercise is repeated as a new timeline entry (never overwritten).
- **No weakening.** Never publish 9090, never add a trust store or private CA, never relax the
  host policy or the SSRF rules to make a step pass.
- **Every number has its command.** Where a value cannot be measured, write "not measured" and say
  why.

## 2. Prerequisites and pre-registered decisions

These were found while preparing the day. Each needs an implementation step or a maintainer
decision **before** the day; recording the decision first keeps the measurements honest (no
criterion is interpreted after its result is known).

| ID | Finding | Effect | Proposal | State |
|---|---|---|---|---|
| P1 | `deploy/compose.prod.yml` has no Prometheus, Alertmanager or node exporter; the plan's "`--profile observability`" exists only in the local `docker-compose.yml` ([observability.md](../observability.md#running-the-observability-profile), deploy/README.md "Operating"). On the staging topology no Prometheus can scrape the backend's 9090 or RabbitMQ's 15692: the host policy lets only Caddy open 9090 on `edge`, and the backend reaches only 5432 and 5672 on `data` | Without it TTA cannot be measured, criteria 2 and 8 can be met only through `promtool`, and Gate C's "every alert rule fired and routed through Alertmanager during the game day" cannot be met. TTD is still measurable (section 3, the sampler) | A reviewed repository change before the release candidate (owners R6.3 and R8.3): an overlay `deploy/compose.observability.yml` with the pinned Prometheus, Alertmanager and node-exporter images of [observability.md](../observability.md#pinned-images) on a new internal network, no published port, host-policy chains admitting exactly Prometheus to `backend:9090` and `rabbitmq:15692`, the node exporter reading `/run/hookrelay/state`, `verify-compose-prod.py` and `verify-egress.sh` expectations, and receivers whose URL files are not in the locked store. Rejected alternative: Prometheus sharing the backend's network namespace (`--network container:`) as an operator-only container: it loses its network whenever the backend is recreated (GD-6 rollback and rotation, GD-7), so TTA is lost exactly where it is measured, and RabbitMQ's 15692 stays unreachable | **pending: implementation and maintainer decision** |
| P2 | Criterion 3 expects 100 % of at least 100 sampled ingest responses during the database outage to be `503` `application/problem+json` with `Retry-After`. Caddy routes only to a ready backend (`health_uri /actuator/health/readiness`, every 5 s, [`hookrelay-site.caddy`](../../deploy/caddy/hookrelay-site.caddy)), and readiness is `db`: about 5 s after PostgreSQL stops, Caddy has no healthy upstream and answers `503` itself, with an empty body and no `Retry-After` ([host-unlock.md](../runbooks/host-unlock.md#trigger) records the same body-less 503) | At the public edge criterion 3 will most likely fail as written, by design of R8.3, not by a defect of R3.4 | Pre-register where criterion 3 is evaluated. Recommended: GD-2 samples **both** paths (section 7, GD-2) and criterion 3 is judged at the backend listener (the R3.4 contract), while the edge's body-less 503 is recorded and filed to R8.3 as a defect or accepted behaviour. Alternative: an R8.3 change (Caddy `handle_errors` answering `503` `application/problem+json` with `Retry-After` when no upstream is healthy) before the release candidate, then judge at the edge | **pending maintainer decision** |
| P3 | Criterion 1's "backlog to 0 within 1.5x the R5.4 prediction": the prediction's formula and drain rate are not fixed anywhere | An after-the-fact choice of the drain rate could decide the result | Pre-register section 12's formula `P = r*T/(d - r) + 60 s` with `d` = 2,426 messages/s (R5.4 reference) | **pending maintainer decision** (section 12) |
| P4 | The non-author operator of criterion 9 is not named | GD-6 cannot pass with the author executing | The maintainer names a person and grants the access of section 1 | **pending maintainer decision** |
| P5 | [capacity/README.md](../capacity/README.md) (B5 target, section 5) and the ADR-021 addendum of R5.4b say the full 3-hour broker-outage drill at 50 events/s "is part of the staging game day"; the plan's GD-1 is 15 minutes | Not an R9.2 acceptance criterion, but Gate D requires R5.4's approved targets met | Decide whether R9.2 runs it as GD-1b (section 7) or a later measurement window; on a 2-vCPU burstable host it is the measurement most at risk (section 12) | **pending maintainer decision** |
| P6 | ADR-017's R3.5 addendum and ruling X-12 leave two-JVM dispatcher evidence to R9.2; the plan's exercises do not include it, and `compose.prod.yml` runs one backend at a fixed address | Not an R9.2 criterion; an open evidence item for R9.3 | Record it as "not executed" in the evidence file; a second backend needs a topology change (its own address, the host policy, Caddy) and is out of scope for a docs-only preparation | **pending maintainer decision** (accept as not executed, or plan a change) |
| P7 | The test accounts need verified addresses while SMTP is deferred; the only procedure is the **PROPOSED** one of [keycloak-operations.md](../runbooks/keycloak-operations.md#mark-a-known-users-email-as-verified-while-smtp-is-deferred-proposed) | Without it no console scenario can run | Approve its use for the two synthetic staging accounts, whose mailbox the operator controls | **pending maintainer decision** |
| P8 | G-A3 expects that "no signed-in user is signed out" across the dashboard client-secret rotation, but the documented rotation recreates the dashboard, whose sessions live in memory (D-F06, ADR-037): every dashboard session ends, and the user is signed in again through the Keycloak session without a password ([deploy/README.md, Dashboard](../../deploy/README.md#dashboard-step-f3)) | G-A3 fails as written by documented design | Judge G-A3 as "re-sign-in without a password prompt, no error page", or file it as a defect of F.3 | **pending maintainer decision** |
| P9 | The real restore of GD-4 is not a script: `restore-drill.sh` always restores into a throwaway volume, and the runbook describes the `pgbackrest restore` container in prose | GD-4's commands (section 7) are derived from `restore-drill.sh` and have never run | Rehearse GD-4 once on staging before the game day with the drill of [staging-deployment.md, section 19](staging-deployment.md#19-restore-verification-with-a-scoped-drill-credential), and treat any difference between the runbook and these commands as a deviation | accepted risk of this preparation |
| P10 | The plan's hygiene grep (criterion 12: an extended regular expression over `docs/verification/GAME_DAY_*.md` for the signing-secret prefix, the API-key prefix and an assigned `SIGNING_ENCRYPTION_KEY`) matches its own command line when that line is quoted in the evidence file | Criterion 12 would fail on its own command line | Quote it in the evidence file in the equivalent form that cannot match itself (section 10) | applied in the template |

## 3. Session setup

Start, deploy and unlock as [staging-deployment.md](staging-deployment.md) sections 4 to 21 say
(the first day), or start and unlock (later days). Then, at the start of every session:

**Workstation:** the variables of [staging-deployment.md, section 2](staging-deployment.md#2-conventions-for-the-commands).
Copy the synthetic tenant key of tenant A to the host's tmpfs for the in-network probes (it passes
through the SSH pipes, never through a terminal or a file on a disk):

```bash
ssh hr-staging-receiver 'cat "$XDG_RUNTIME_DIR/hr-gameday/key-a"' | ssh hr-staging 'sudo tee /run/hookrelay/gameday/key-a >/dev/null && sudo chmod 0400 /run/hookrelay/gameday/key-a'
```

**Host (root):** the helpers of staging-deployment.md section 2, then the 5-second sampler of the
private management port (TTD source; it needs no Prometheus), in its own SSH session:

```bash
sample() {
  while sleep 5; do
    ts=$(date -u +%Y-%m-%dT%H:%M:%SZ)
    r=$(mgmt /actuator/health/readiness 2>/dev/null | head -n 1 | cut -d' ' -f2)
    l=$(mgmt /actuator/health/liveness 2>/dev/null | head -n 1 | cut -d' ' -f2)
    m=$(mgmt /actuator/prometheus 2>/dev/null | grep -E '^(hookrelay_outbox_backlog|hookrelay_outbox_oldest_unpublished_age_seconds|hookrelay_broker_connected|hookrelay_fanout_paused|hookrelay_delivery_due_oldest_age_seconds|hookrelay_delivery_in_progress|hookrelay_delivery_leases_recovered_total|hookrelay_delivery_dead_lettered|hikaricp_connections_pending|hikaricp_connections_timeout_total|hookrelay_console_jwks_fetch_failures_total|hookrelay_console_jwks_unknown_kid_wait_expiries_total|tomcat_threads_busy_threads)' | tr -s ' \n' '  ')
    echo "$ts readiness=${r:-none} liveness=${l:-none} $m"
  done
}
sample | tee -a "$GD_DIR/sampler.log"
```

A second host session samples Docker and memory every 30 s (G-A4 and the stop conditions); `oom`
lists each container's OOM-kill flag:

```bash
oom() { docker inspect --format '{{.Name}} {{.State.OOMKilled}}' $(compose ps -q); }
while sleep 30; do date -u +%Y-%m-%dT%H:%M:%SZ; free -m | sed -n 2p; docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}'; done | tee -a "$GD_DIR/resources.log"
```

**Prometheus (needs P1).** Once the overlay exists, define the helper with its service name and
port (assumed here to be the service `prometheus` listening on 9090 inside its network) and sample
the alert state every 15 s:

```bash
prom() { compose -f /opt/hookrelay/deploy/compose.observability.yml exec -T prometheus wget -qO- "http://127.0.0.1:9090$1"; }
while sleep 15; do printf '%s ' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"; prom /api/v1/alerts | python3 -c 'import json,sys; print(json.dumps(sorted((a["labels"]["alertname"], a["state"], a.get("activeAt")) for a in json.load(sys.stdin)["data"]["alerts"])))'; done | tee -a "$GD_DIR/alerts.log"
```

Adjust `prom()` once to the overlay as merged and record the final form in the evidence file.

**Receiver (`deploy`):** the load generator of R5.4 runs here, under its own memory and CPU cap, so
it does not compete with the application host and the receiver budget holds
([staging-deployment.md, section 1.3](staging-deployment.md#13-resource-budget)):

```bash
export GDR="$HOME/gameday/$(date -u +%F)"; mkdir -p -m 0700 "$GDR"
gen() {  # gen <tenant a|b|c> <events per second> <seconds> <label> [event type]
  HR_GD_KEY="$(tr -d '\n' < "$XDG_RUNTIME_DIR/hr-gameday/key-$1")" \
  systemd-run --user --scope --quiet -p MemoryMax=128M -p CPUQuota=50% \
    python3 /opt/hookrelay/scripts/bench/ingest_load.py --base https://api.staging.hook-relay.dev \
      --key-env HR_GD_KEY --rate "$2" --duration "$3" --concurrency 16 --event-type "${5:-gd.load}" \
      --out "$GDR/gen-$4-$1.json"
}
histogram() { python3 -c 'import json,sys; r=json.load(open(sys.argv[1])); print(sys.argv[1], r["statusHistogram"], [x.get("errors") for x in r["runs"]])' "$1"; }
```

The fixed ingest rate is **20 events per second, 10 to tenant A and 10 to tenant B** (the plan's
default; R5.4 published no different beta target). It stays below the project request limit
(1,000 requests per 60 s per project, about 16.7 per second). Each project's API reads of the day
count against the same limit: keep analysis reads off the load window or under 5 per second.

Save the two analysis scripts once per receiver and host (they read no secret value into their
output):

```bash
# receiver: ledger analysis (signatures, completeness, duplicates, end-to-end latency)
cat > "$GDR/gd-ledger.py" <<'PY'
"""Ledger analysis of the staging game day (docs/operations/staging-game-day.md, section 3).
usage: sudo python3 gd-ledger.py <key dir> <deliveries.csv> <since UTC> <until UTC>"""
import base64, csv, importlib.util, json, math, sys
from collections import defaultdict
from datetime import datetime
from pathlib import Path
from urllib.parse import parse_qs, urlsplit
spec = importlib.util.spec_from_file_location('vc', '/opt/hookrelay/scripts/verify-compose.py')
vc = importlib.util.module_from_spec(spec); spec.loader.exec_module(vc)
def instant(text): return datetime.fromisoformat(text.replace('Z', '+00:00'))
def rank(values, p):
    ordered = sorted(values)
    return ordered[max(1, math.ceil(p * len(ordered) / 100)) - 1] if ordered else None
keys, since, until = Path(sys.argv[1]), instant(sys.argv[3]), instant(sys.argv[4])
names = {}
for name in ('a1', 'b1', 'a-dlq', 'c1'):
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
usage: python3 gd-attempts.py <attempts.csv> [endpoint id for the D-04 gap check]"""
import csv, json, sys
from collections import defaultdict
from datetime import datetime
def instant(text): return datetime.fromisoformat(text.replace('Z', '+00:00')) if text else None
rows = list(csv.DictReader(open(sys.argv[1], newline='')))
by_endpoint, by_delivery, outcomes = defaultdict(list), defaultdict(list), defaultdict(int)
for row in rows:
    start, end = instant(row['started_at']), instant(row['completed_at'])
    by_endpoint[row['endpoint_id']].append((start, end, row['delivery_id']))
    by_delivery[row['delivery_id']].append(start)
    outcomes[(row['outcome'], row['error_code'] or '')] += 1
overlaps = {}
for endpoint, spans in by_endpoint.items():
    spans.sort(); count = 0
    for (s1, e1, _), (s2, _, _) in zip(spans, spans[1:]):
        if e1 is None or s2 < e1:
            count += 1
    overlaps[endpoint] = count
result = {'attempts': len(rows), 'overlapping_pairs_per_endpoint': overlaps,
          'outcomes': {f'{o} {c}'.strip(): n for (o, c), n in sorted(outcomes.items())}}
if len(sys.argv) > 2:
    steps = [(5, 15), (30, 90), (150, 450)]  # D-04: 10 s, 1 min, 5 min, each +/- 50 %
    within, outside = 0, []
    for delivery in {r['delivery_id'] for r in rows if r['endpoint_id'] == sys.argv[2]}:
        starts = sorted(by_delivery[delivery])
        for index, (a, b) in enumerate(zip(starts, starts[1:])):
            if index < len(steps):
                gap = (b - a).total_seconds(); low, high = steps[index]
                if low <= gap <= high: within += 1
                else: outside.append((delivery, index + 1, round(gap, 1)))
    result['d04_gaps_within'] = within; result['d04_gaps_outside'] = outside[:20]; result['d04_gaps_outside_count'] = len(outside)
print(json.dumps(result, indent=2))
PY
```

Exports for the analysis (host, root), with `<since>` the UTC start of the window:

```bash
export_window() {  # export_window <label> <since UTC>
  psql_app -c "\copy (SELECT d.id AS delivery_id, d.project_id, d.endpoint_id, d.status, d.last_error_code, to_char(e.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') AS event_created_at FROM deliveries d JOIN events e ON e.project_id = d.project_id AND e.id = d.event_id WHERE e.created_at >= '$2') TO STDOUT WITH CSV HEADER" > "$GD_DIR/deliveries-$1.csv"
  psql_app -c "\copy (SELECT a.delivery_id, d.endpoint_id, a.attempt_number, a.cycle_number, to_char(a.started_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') AS started_at, to_char(a.completed_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') AS completed_at, a.outcome, a.error_code, a.http_status FROM delivery_attempts a JOIN deliveries d ON d.project_id = a.project_id AND d.id = a.delivery_id WHERE a.started_at >= '$2') TO STDOUT WITH CSV HEADER" > "$GD_DIR/attempts-$1.csv"
  wc -l "$GD_DIR/deliveries-$1.csv" "$GD_DIR/attempts-$1.csv"
}
```

Move an export to the receiver for the ledger analysis from the workstation:
`ssh hr-staging "sudo cat $GD_DIR/deliveries-<label>.csv" | ssh hr-staging-receiver "cat > \$HOME/gameday/<date>/deliveries-<label>.csv"`
(the CSV holds identifiers and times only). Then on the receiver:
`sudo python3 "$GDR/gd-ledger.py" "$XDG_RUNTIME_DIR/hr-gameday" "$GDR/deliveries-<label>.csv" <since> <until>`.

## 4. Measurements

| Measure | Definition | Source |
|---|---|---|
| T0 | UTC time of the injection command, announced by the conductor (`date -u +%Y-%m-%dT%H:%M:%SZ` right before it) | timeline |
| TTD | first sampler line after T0 whose health or metric shows the fault, minus T0 (resolution 5 s) | `sampler.log` |
| TTA | first `alerts.log` sample with the rule in state `firing`, minus T0 (resolution 15 s); criterion 2 compares it with the rule's `for` plus two scrape intervals (30 s) | `alerts.log` (P1) |
| TTR | from the recovery command until the exercise's steady state holds (stated per exercise) | sampler, SQL |
| RTO | GD-4: from the stop of the stack to readiness `200` and `deploy.sh`'s smoke passed | timeline |
| RPO | GD-4: the number of events committed before the destruction and absent after the restore, and the time between the restore target and the destruction | SQL |
| Duplicates | per endpoint, receiver requests on `/hook/ok` for a delivery beyond its first | `gd-ledger.py` |
| End-to-end latency | first `/hook/ok` receipt of a delivery (receiver clock) minus its event's `created_at` (database clock); both VMs keep Azure's host time through chrony, which the evidence records (`chronyc tracking` on both, "System time" offset) | `gd-ledger.py` |
| Overlap | pairs of attempts to one endpoint whose time spans overlap (`started_at` before the previous attempt's `completed_at`); measured on the database's attempt rows, which carry both times, and cross-checked against the ledger | `gd-attempts.py` |
| CPU credits | `CPU Credits Remaining` of `hr-staging` every 5 minutes | `az monitor metrics list` (staging-deployment.md, section 4) |

Record both clocks' offsets at the start of each session:
`ssh hr-staging chronyc tracking | grep -E 'System time|Leap'` and the same for `hr-staging-receiver`.

## 5. Global stop conditions

Stop the running exercise, restore the receiver to `ok`, let the backlog drain and record the reason
when any of these holds:

- a command would act on any resource outside `hookrelay-staging`;
- `free -m` `available` on the application host below 512 MiB for two samples, or any container
  `OOMKilled` (`oom`, section 3);
- `CPU Credits Remaining` of `hr-staging` below 30 (the host throttles to its 40 % base at 0, which
  would make every later latency and drain number a host measurement): pause with the receiver `ok`
  and no load until it is above 90, and record the pause;
- the receiver host's `available` below 150 MiB;
- the data disk above 80 % (`df -h /srv/hookrelay-data`);
- any secret, `whsec_` or `hr_live_` value appears in an output that is about to be copied;
- an unexplained container restart (`RestartCount` above 0) outside an injection that causes one.

## 6. Order of the day and baseline

Preconditions of every exercise (the plan's): backlog at its steady state, no alert `firing`
(`alerts.log`, or `mgmt` metrics without P1), at least 10 minutes since the previous exercise
ended, receiver `ok` for every endpoint, the previous exercise's timeline closed in the evidence.

| Slot | Exercise | Length (about) |
|---|---|---|
| 1 | setup, `verify-egress.sh`, acceptance check (if not done this session) | 45 min |
| 2 | baseline | 30 min |
| 3 | GD-1a calibration (diagnostic, section 12), then GD-1 | 15 + 35 min |
| 4 | GD-2 | 25 min |
| 5 | GD-3 | 25 min + drain (up to 50 min) |
| 6 | S-A1, S-A2, S-A3, S-A4, S-A5 | 90 min |
| 7 | GD-4 with G-A1 | 60 min |
| 8 | GD-6 runbooks (stuck leases, DLQ growth, master-key rotation, rollback and roll-forward, incident response; G-A2 if not done at provisioning, G-A3) | 120 min |
| 9 | GD-7, then the GD-5 synthetic triggers | 45 min |
| 10 | G-A4 summary, evidence, cleanup | 30 min |

A day is about 9 hours; split it after slot 5 or slot 7 into two sessions. A session that starts
from a deallocated VM begins with the unlock, which gives `HookRelayHostLocked` a live trigger
(section 9). G-A4 runs throughout (the resource sampler).

**Baseline (30 minutes).** Receiver: `gen a 10 1800 baseline & gen b 10 1800 baseline & wait`.
Host, at the end:

```bash
psql_app -c "SELECT status, count(*) FROM outbox_messages GROUP BY 1 ORDER BY 1"
psql_app -c "SELECT status, last_error_code, count(*) FROM deliveries GROUP BY 1, 2 ORDER BY 1, 2"
psql_app -c "SELECT error_code, outcome, count(*) FROM delivery_attempts GROUP BY 1, 2 ORDER BY 1, 2"
psql_app -c "SELECT count(*) FROM delivery_attempts WHERE error_code = 'LEASE_EXPIRED'"
psql_app -c "SELECT count(*) FROM deliveries WHERE status = 'DEAD_LETTERED'"
compose exec -T rabbitmq rabbitmqctl list_queues name messages
export_window baseline <baseline start UTC>
```

Record: the generator histograms (all `202`), the ledger analysis per endpoint (p50 and p99
end-to-end latency, missing 0, duplicates 0, invalid signatures 0), the steady-state outbox backlog
from the sampler (the value later exercises return to), `LEASE_EXPIRED` 0, dead letters 0, CPU and
memory from `resources.log`, and CPU credits. Every later relative criterion uses these numbers.

## 7. Exercises GD-1 to GD-7

Each exercise: preconditions (section 6), injection, observations, recovery, measurements, stop
conditions, evidence, cleanup. Commands run on the host as root unless marked.

### GD-1 Broker outage (15 minutes) — runbooks broker-outage, outbox-backlog, incident-response

**GD-1a calibration (diagnostic only, section 12).** The B5 method of
[capacity/README.md](../capacity/README.md#b5-broker-outage-recovery-drill) at the fixed rate:
receiver `gen a 10 600 gd1a & gen b 10 600 gd1a &`; after 2 minutes `compose stop rabbitmq`, 180 s
later `compose start rabbitmq`; from the sampler, the peak backlog, the time from the start until
the backlog is back at its baseline value, and the gross drain rate `d_staging = (peak - steady) /
drain time + r`. It does not decide criterion 1.

**Injection.** Receiver: `gen a 10 2100 gd1 & gen b 10 2100 gd1 &` (35 minutes). After 2 minutes of
steady state, T0 and `compose stop rabbitmq`; after 15 minutes, T1 and `compose start rabbitmq`.

**Observe** (expected per the plan):

- generator: only `202` during the outage (criterion 1);
- sampler: `readiness=200` and `liveness=200` throughout; `hookrelay_broker_connected 0` (TTD);
  `hookrelay_outbox_backlog` grows by about 20 rows per second and
  `hookrelay_outbox_oldest_unpublished_age_seconds` linearly;
- backend log: bounded publisher WARNs, no ERROR loop:
  `compose logs --since 20m backend | grep -c '"log.level":"ERROR"'` and
  `compose logs --since 20m backend | grep -c 'Outbox publish failed'` (record both numbers);
- alerts (P1): `HookRelayBrokerDisconnected` (`for` 2m), `HookRelayOutboxBacklogAgeWarning`
  (age above 120 s for 5m, so about 7 minutes after T0), `HookRelayOutboxPublishFailureRatio`
  (10m). `HookRelayOutboxBacklogAgeCritical` needs the age above 900 s for 5 minutes, about 20
  minutes of outage: it does **not** fire in a 15-minute outage and is covered by `promtool`
  (section 9).

**Recovery and measurements.** After T1, the drain: the first sampler line at which the backlog is
back at its baseline steady-state value ("backlog to 0" of criterion 1 at a continuing ingest of 20
per second; pre-registered by P3) minus T1 is the measured drain time; compare it with `1.5 * P`
(section 12). Then, once the generators ended and the backlog is at its steady state:

```bash
psql_app -c "SELECT count(*) FROM outbox_messages WHERE status <> 'PUBLISHED'"
psql_app -c "SELECT count(*) FROM events e WHERE NOT EXISTS (SELECT 1 FROM event_fanouts f WHERE f.project_id = e.project_id AND f.event_id = e.id)"
export_window gd1 <T0 minus 2 minutes>
```

Expected `0` and `0` (after the generators stop; a few rows within one poll interval while they
run). Ledger analysis for the window: `missing` 0 for `a1` and `b1` (every event in the ledger),
duplicates counted. Alerts back to inactive after the drain (criterion 2's reset). TTR = from T1 to
the backlog's steady state.

**Runbooks.** The operator follows [broker-outage.md](../runbooks/broker-outage.md) from its Trigger
(at T0 + 2 minutes) and [outbox-backlog.md](../runbooks/outbox-backlog.md) once the backlog alert
fires, without acting beyond what the runbook's Actions say for a broker that is down on purpose
(the conductor states "the broker is stopped deliberately; do not restart it before T1"); the
conductor declares and runs the incident of [incident-response.md](../runbooks/incident-response.md)
for this exercise. Deviations go to the log.

**Stop conditions.** Any non-`202` response (FAIL of criterion 1: stop the injection, start the
broker, keep the generator outputs); readiness not `200`.

### GD-1b Extended broker outage (optional, decision P5)

Only if the maintainer decides that R9.2 runs the 3-hour drill of
[capacity/README.md](../capacity/README.md#5-approved-targets) (B5: 3 hours at 50 events/s,
540,000 rows, drained within 60 minutes as the floor and 20 minutes as the target), and only with
`CPU Credits Remaining` above 600 at its start. The per-project request limit (about 16.7 requests
per second) needs four projects at 12.5 events/s each: create two more synthetic organizations and
projects with one `/hook/ok` endpoint each (staging-deployment.md section 20), then run four
generators for 3 h 30 min, stop RabbitMQ after 15 minutes for 3 hours, and record as in GD-1 (drain
time, backlog peak, `HookRelayOutboxBacklogAgeCritical` firing, PostgreSQL bloat with
`SELECT n_dead_tup FROM pg_stat_user_tables WHERE relname = 'outbox_messages'`, broker memory with
`rabbitmqctl status`, the credit samples). Label the result "non-reference: hr-staging
(Standard_B2s_v2)".

### GD-2 Database outage (5 minutes) — runbook database-outage

**Injection.** Receiver: `gen a 10 1200 gd2 & gen b 10 1200 gd2 &`. After 2 minutes, T0 and
`compose stop postgres`; T1 = T0 + 5 minutes, `compose start postgres`. Before T0 record the broker
DLQ depth: `compose exec -T rabbitmq rabbitmqctl list_queues name messages`.

During the outage, sample the ingest contract on both paths (P2), at least 100 responses each:

```bash
# host, root: the backend listener directly, from inside the dashboard container (the only edge peer
# besides Caddy that the host policy lets open backend:8080); the key comes from tmpfs
export HR_GD_KEY="$(cat /run/hookrelay/gameday/key-a)"
compose exec -T -e HR_GD_KEY frontend node -e '
const out = {}; const n = 150;
(async () => {
  for (let i = 0; i < n; i++) {
    let key;
    try {
      const r = await fetch("http://backend:8080/v1/events", { method: "POST",
        headers: { "x-api-key": process.env.HR_GD_KEY, "content-type": "application/json" },
        body: JSON.stringify({ eventType: "gd.load", data: { gd2probe: i } }) });
      key = [r.status, (r.headers.get("content-type") || "-").split(";")[0], r.headers.get("retry-after") ? "retry-after" : "no-retry-after"].join(" ");
    } catch (e) { key = "error " + (e.cause && e.cause.code || e.name); }
    out[key] = (out[key] || 0) + 1;
    await new Promise((s) => setTimeout(s, 200));
  }
  console.log(JSON.stringify(out));
})();' | tee "$GD_DIR/gd2-backend-contract.json"
unset HR_GD_KEY
```

```bash
# receiver: the public edge
for i in $(seq 1 150); do
  curl -sS -o /dev/null -D - -H @"$XDG_RUNTIME_DIR/hr-gameday/hdr-a" -H 'Content-Type: application/json' \
    --data "{\"eventType\":\"gd.load\",\"data\":{\"gd2edge\":$i}}" https://api.staging.hook-relay.dev/v1/events \
    | tr -d '\r' | awk '{l = tolower($0)} l ~ /^http/ {s = $2} l ~ /^content-type:/ {split($2, c, ";")} l ~ /^retry-after:/ {r = "retry-after"} END {print s, (c[1] ? c[1] : "-"), (r ? r : "no-retry-after")}'
  sleep 0.2
done | sort | uniq -c | tee "$GDR/gd2-edge-contract.txt"
```

Expected at the backend listener (R3.4): every response `503 application/problem+json retry-after`,
no `500` (criterion 3 if P2 decides so). At the edge: record the distribution as observed (expected
about 5 s of the backend's 503 problem responses, then Caddy's `503 - no-retry-after`). Also during
the outage:

```bash
docker inspect --format '{{.RestartCount}}' "$(compose ps -q backend)"
compose exec -T rabbitmq rabbitmqctl list_queues name messages
compose logs --since 10m backend | grep -c '"log.level":"ERROR"'
```

Expected `0`; the DLQ depth unchanged; sampler: `readiness=503` within one 5-second sample of T0
(TTD), `liveness=200`, `hookrelay_fanout_paused 1`, `hikaricp_connections_pending` above 0 and
`hikaricp_connections_timeout_total` growing. Alerts (P1): `HookRelayDbPoolTimeouts` (no `for`),
`HookRelayDbPoolPending` (`for` 5m: it fires only if pending stays above 0 for the whole 5 minutes;
record either way), possibly `HookRelaySchedulerLoopStalled` and `HookRelayFanoutPaused` (5m,
borderline).

**Recovery.** From T1: readiness `200` within 60 s (criterion 4, sampler), the consumer resumes
(`hookrelay_fanout_paused 0`), and 2 minutes after T1:

```bash
psql_app -c "SELECT count(*) FROM deliveries WHERE status = 'IN_PROGRESS' AND lease_expires_at < clock_timestamp() - interval '10 seconds'"
psql_app -c "SELECT count(*) FROM delivery_attempts WHERE error_code = 'LEASE_EXPIRED' AND started_at >= '<T0>'"
psql_app -c "SELECT max(installed_rank), count(*) FROM flyway_schema_history"
compose exec -T rabbitmq rabbitmqctl list_queues name messages
```

Expected `0` stale rows; the recovered attempts counted (they are re-sent: duplicates in the
ledger); `flyway_schema_history` unchanged against the value before T0; the DLQ depth unchanged.
Ledger analysis of the window: every event answered `202` is delivered once at least.

**Runbook.** [database-outage.md](../runbooks/database-outage.md) by the operator from its Trigger.

**Stop conditions.** Any `500` at the backend listener, any backend restart (FAIL of criterion 3).

### GD-3 Backlog recovery and tenant isolation (25 minutes) — runbooks delivery-retry-storm, delivery-dlq-growth if triggered

Receiver modes are paths ([staging-receiver README](../../deploy/staging-receiver/README.md#what-runs)),
so switching tenant A's mode is a `PATCH` of its endpoint URL, which also retargets its queued
deliveries (ADR-019). On the receiver:

```bash
cd "$XDG_RUNTIME_DIR/hr-gameday"
mode_a() {  # mode_a ok|http503|slowdrip|hold
  curl -fsS -o /dev/null -w "a1 -> $1 %{http_code}\n" -X PATCH -H @hdr-a -H 'Content-Type: application/json' \
    --data "{\"url\":\"https://receiver.staging.hook-relay.dev/hook/$1?ep=a1\"}" \
    "https://api.staging.hook-relay.dev/v1/endpoints/$(cat endpoint-a1)"
}
gen a 10 1500 gd3 & gen b 10 1500 gd3 &
```

- **Phase a (10 min):** T0, `mode_a http503`. Expected: A's deliveries cycle `IN_PROGRESS` to
  `RETRY_SCHEDULED`; the receiver answers `503` with `Retry-After: 5`, which never raises a delay
  above the jittered step (ADR-018), so the gaps between A's attempts stay within D-04's first
  three steps (10 s, 1 min, 5 min, each within 50 %); B's p99 at most 2x baseline.
- **Phase b (5 min):** `mode_a slowdrip`. Expected: A's attempts end `RETRYABLE_FAILURE` with
  `TIMEOUT` at the total deadline (10 s by default); `hookrelay_delivery_leases_recovered_total`
  unchanged; B unaffected.
- **Phase c:** `mode_a ok`. Expected: A drains. A's retries are scheduled by D-04, so the drain is
  bounded by the schedule (up to the 30-minute step within 50 % for the oldest deliveries), not by
  capacity: record the time until A's last delivery of the window is `DELIVERED`, and B's p99 during
  it. Stop observing after 50 minutes and record what remains.

Measurements (host; `<T0>` of phase a):

```bash
export_window gd3 <T0>
python3 "$GD_DIR/gd-attempts.py" "$GD_DIR/attempts-gd3.csv" "<endpoint id of a1>"
psql_app -c "SELECT count(*) FROM delivery_attempts WHERE error_code = 'LEASE_EXPIRED' AND started_at BETWEEN '<phase b start>' AND '<phase b end>'"
psql_app -c "SELECT status, count(*) FROM deliveries d WHERE d.endpoint_id = '<endpoint id of a1>' AND d.created_at >= '<T0>' GROUP BY 1"
```

Criterion 5: B's p99 (`gd-ledger.py` per phase window, `b1`) at most twice the baseline's in phases
a, b and c; 0 `LEASE_EXPIRED` in phase b; A's gaps within D-04 plus or minus 50 %
(`d04_gaps_outside_count` 0, or each outlier explained by a recorded cause). Criterion 6:
`overlapping_pairs_per_endpoint` 0 for every endpoint. Alerts: `HookRelayDispatchLagWarning` if
its threshold is crossed (record); `HookRelayLeaseExpiryStorm` and `HookRelayDeliveryResultFenced`
must **not** fire.

**Stop conditions.** B's p99 above 2x baseline for more than two consecutive minutes (record, then
continue to collect phase data: it is the criterion's FAIL evidence, not a safety stop).

### GD-4 Restore drill under load (destructive) — runbook restore-from-backup; G-A1

Staging only: this destroys `hookrelay-prod_postgres_data` on `hr-staging`. The conductor confirms
in the timeline, in words, that the host is `hr-staging` and holds synthetic data only.

1. **G-A1 counts before** (host): Keycloak users of realm `hookrelay`, HookRelay users and
   memberships:

   ```bash
   compose exec -T postgres psql -U postgres -d keycloak -At -c "SELECT count(*) FROM user_entity u JOIN realm r ON r.id = u.realm_id WHERE r.name = 'hookrelay'"
   psql_app -c "SELECT (SELECT count(*) FROM users), (SELECT count(*) FROM organization_memberships)"
   ```

2. **Dead letters to replay later.** Receiver: `gen a 0.5 20 gd4dlq gd.dlq` (10 events to `a-dlq`,
   whose receiver path answers 410); after a minute the deliveries are `DEAD_LETTERED`
   (`HTTP_4XX`).
3. **Backup under load and T_b.** Receiver: `gen a 10 1200 gd4 & gen b 10 1200 gd4 &`. After 2
   minutes, host:

   ```bash
   /opt/hookrelay/scripts/backup/pgbackrest.sh backup diff
   /opt/hookrelay/scripts/backup/pgbackrest.sh verify
   compose exec -T postgres psql -U postgres -d hookrelay -At -f - < scripts/backup/manifest.sql > "$GD_DIR/gd4-lower.manifest.json"
   T_B=$(compose exec -T postgres psql -U postgres -d hookrelay -At -c "SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI:SS.US') || '+00'"); echo "T_b=$T_B"
   sleep 2
   compose exec -T postgres psql -U postgres -d hookrelay -At -f - < scripts/backup/manifest.sql > "$GD_DIR/gd4-upper.manifest.json"
   /opt/hookrelay/scripts/backup/pgbackrest.sh info | tail -n 12
   ```

   `verify` checks the repository's checksums (backups and WAL); that is the checksum of
   criterion 7 for a repository restore. Record the backup label and `T_b`. Ingest continues for 5
   minutes after `T_b`.
4. **Before the destruction** (writers still running, then stopped): count what will be lost, then
   stop the stack (T_stop) and archive nothing more:

   ```bash
   psql_app -c "SELECT count(*) FROM events WHERE created_at > '$T_B'"
   psql_app -c "SELECT count(*) FROM events"
   T_STOP=$(date -u +%Y-%m-%dT%H:%M:%SZ); echo "T_stop=$T_STOP"
   compose stop
   ```

5. **Destroy** after the conductor's explicit confirmation:

   ```bash
   read -r -p 'type the host name to destroy its database volume: ' answer; [ "$answer" = "$(hostname)" ] || exit 1
   compose rm -f postgres
   docker volume rm hookrelay-prod_postgres_data
   compose create postgres
   docker volume inspect hookrelay-prod_postgres_data --format '{{.Mountpoint}}'
   ```

   (`compose create` recreates the empty volume with Compose's labels and the stopped container.)
   `hostname` prints the VM name, `hr-staging`.
6. **Restore** to `T_b` with the scoped drill credential (read and list only; create it before step
   4, so that the outage does not wait for Azure; created and copied
   exactly as in [staging-deployment.md, section 19](staging-deployment.md#19-restore-verification-with-a-scoped-drill-credential)
   into `/run/hookrelay/drill-secrets`, with the copy of `pgbackrest-repo1-cipher-pass`; the restore
   never needs the store's write token). The secrets directory the container mounts must be 0755 with
   0444 files, as `restore-drill.sh` prepares it:

   ```bash
   install -d -m 0700 /run/hookrelay/gd4 && install -d -m 0755 /run/hookrelay/gd4/secrets
   for f in pgbackrest-repo1-azure-key pgbackrest-repo1-cipher-pass; do install -m 0444 /run/hookrelay/drill-secrets/$f /run/hookrelay/gd4/secrets/$f; done
   account=$(sed -n 's/^HOOKRELAY_BACKUP_AZURE_ACCOUNT=//p' deploy/.env.prod)
   path=$(sed -n 's/^HOOKRELAY_PGBACKREST_REPO_PATH=//p' deploy/.env.prod)
   image=$(cat deploy/postgres-image-digest.txt)
   docker run --rm --name hr-gd4-restore --user 999:999 \
     -v hookrelay-prod_postgres_data:/var/lib/postgresql -v /run/hookrelay/gd4/secrets:/run/secrets:ro \
     --tmpfs /run/pgbackrest:uid=999,gid=999,mode=0700,size=8m --tmpfs /run/postgresql:uid=999,gid=999,size=1m \
     -e HOOKRELAY_ARCHIVE=off -e HOOKRELAY_PGBACKREST_REPO_TYPE=azure \
     -e HOOKRELAY_PGBACKREST_AZURE_ACCOUNT="$account" -e HOOKRELAY_PGBACKREST_REPO_PATH="${path:-/hookrelay}" \
     --entrypoint bash "$image" -c 'render-pgbackrest.sh && exec pgbackrest --stanza=hookrelay "$@" restore' \
     restore --type=time "--target=$T_B" --target-action=promote; echo "restore exit=$?"
   ```

7. **Post-restore checklist with archiving off** ([backup-restore.md](backup-restore.md#post-restore-checklist)),
   in a container without a network, then a fast stop:

   ```bash
   docker run -d --name hr-gd4-verify --network none --user 999:999 \
     -v hookrelay-prod_postgres_data:/var/lib/postgresql -v /run/hookrelay/gd4/secrets:/run/secrets:ro \
     --tmpfs /run/pgbackrest:uid=999,gid=999,mode=0700,size=8m --tmpfs /run/postgresql:uid=999,gid=999,size=1m \
     -e HOOKRELAY_ARCHIVE=off -e HOOKRELAY_PGBACKREST_REPO_TYPE=azure \
     -e HOOKRELAY_PGBACKREST_AZURE_ACCOUNT="$account" -e HOOKRELAY_PGBACKREST_REPO_PATH="${path:-/hookrelay}" \
     "$image" postgres
   until [ "$(docker exec hr-gd4-verify psql -h 127.0.0.1 -U postgres -d hookrelay -At -c 'SELECT NOT pg_is_in_recovery()' 2>/dev/null)" = t ]; do sleep 2; done
   docker exec -i hr-gd4-verify psql -h 127.0.0.1 -U postgres -d hookrelay -At -f - < scripts/backup/manifest.sql > "$GD_DIR/gd4-restored.manifest.json"
   docker exec -i hr-gd4-verify psql -h 127.0.0.1 -U postgres -d hookrelay -At -f - < scripts/backup/verify-restore.sql
   python3 scripts/backup/compare-manifest.py --lower "$GD_DIR/gd4-lower.manifest.json" --upper "$GD_DIR/gd4-upper.manifest.json" \
     --exact-tables endpoints,api_keys,endpoint_subscriptions --actual "$GD_DIR/gd4-restored.manifest.json"; echo "compare exit=$?"
   docker stop hr-gd4-verify && docker rm hr-gd4-verify
   rm -rf /run/hookrelay/gd4 /run/hookrelay/drill-secrets
   ```

   Expected: `in_recovery` false, `failed_migrations` 0; `compare exit=0`. The counts equal the
   snapshot at `T_b` within the two manifests taken around it, and the configuration tables exactly
   (the interpretation of "counts equal the T_b snapshot" for a restore under load; table names per
   `manifest.sql`'s output: drop from `--exact-tables` any name that is not in it and record it).
   Delete the drill policy as in staging-deployment.md section 19.
8. **Back under the production project** with archiving on, backend held back, outbox
   reconciliation of [restore-from-backup.md](../runbooks/restore-from-backup.md#actions) step 3
   (its SQL with this deployment's `FANOUT_ACCEPT_EVENTS_FROM` in place of the example instant),
   then a new full backup (the restore opened a new timeline):

   ```bash
   env -i PATH="$PATH" HOME=/root docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml up -d --no-deps postgres
   until docker exec "$(compose ps -q postgres)" psql -h 127.0.0.1 -U postgres -d hookrelay -At -c 'SELECT 1' >/dev/null 2>&1; do sleep 2; done
   # here: restore-from-backup.md, Actions step 3 a to c, with psql_app (the backend is still stopped)
   /opt/hookrelay/scripts/backup/pgbackrest.sh check
   /opt/hookrelay/scripts/backup/pgbackrest.sh backup full
   /opt/hookrelay/deploy/bin/deploy.sh
   ```

   RTO = from `T_stop` to the line `deploy: deployed ...` (readiness `200` and the smoke passed);
   criterion 7 requires it within the runbook target (backup-restore.md: 2 hours for the beta).
9. **Verify** (criterion 7 and G-A1):

   ```bash
   psql_app -c "SELECT count(*) FROM events"
   psql_app -c "SELECT max(version::int), bool_and(success) FROM flyway_schema_history"
   compose logs backend | grep -c -E 'Successfully validated|Flyway'
   compose exec -T postgres psql -U postgres -d keycloak -At -c "SELECT count(*) FROM user_entity u JOIN realm r ON r.id = u.realm_id WHERE r.name = 'hookrelay'"
   psql_app -c "SELECT (SELECT count(*) FROM users), (SELECT count(*) FROM organization_memberships)"
   ```

   RPO = `events` before the destruction minus `events` now (step 4), and `T_stop` minus `T_b`.
   Receiver: a key authenticates (`curl -sS -o /dev/null -w '%{http_code}\n' -H @"$XDG_RUNTIME_DIR/hr-gameday/hdr-a" https://api.staging.hook-relay.dev/v1/endpoints`
   answers `200`); replay works: `PATCH` `a-dlq` to `/hook/ok?ep=a-dlq` (as `mode_a` does for
   `a1`), list its dead letters (`GET /v1/deliveries?status=DEAD_LETTERED&endpointId=<a-dlq id>`)
   and `POST /v1/deliveries/<id>/replay` with `Idempotency-Key: gd4-replay-<id>` for two of them;
   each answers `202` and reaches `DELIVERED` with a new cycle (`GET /v1/deliveries/<id>/cycles`).
   `IN_PROGRESS` rows of `T_b` are recovered by lease expiry (count the `LEASE_EXPIRED` attempts
   since the restart; the duplicates appear in the ledger). G-A1: run
   [configure-realm.sh](../runbooks/keycloak-operations.md#first-configuration-of-the-realm) with a
   temporary administrator, then `gd-owner` signs in to `https://app.staging.hook-relay.dev` and sees
   the same organizations; realm `hookrelay` present once
   (`SELECT count(*) FROM realm WHERE name = 'hookrelay'` in database `keycloak`: `1`); the counts
   of step 1 equal.

**Stop conditions.** `restore exit` not 0, `compare exit` not 0, Flyway failure: FAIL of criterion
7; keep the volume and every log, do not retry over it.

### GD-5 Alert firing

Section 9 is the inventory: each rule is fired live by the exercise named there or by `promtool`,
and every `runbook_url` resolves. `promtool` (host or workstation, from the release checkout):

```bash
prometheus=$(python3 scripts/verify-observability.py --print-image prometheus)
docker run --rm --entrypoint promtool -v "$PWD/deploy/alerts:/alerts:ro" "$prometheus" check rules /alerts/hookrelay.rules.yml
docker run --rm --entrypoint promtool -v "$PWD/deploy/alerts:/alerts:ro" "$prometheus" test rules /alerts/tests/hookrelay.rules.test.yml
python3 scripts/check-runbooks.py
```

Expected: `SUCCESS: 34 rules found`, `SUCCESS` for the tests, `check-runbooks: ok`. Routing (P1):
for each live-fired rule, Alertmanager lists it with its receiver (`page` for `critical`, `ticket`
otherwise): `compose -f deploy/compose.observability.yml exec -T alertmanager wget -qO- http://127.0.0.1:9093/api/v2/alerts`
(service name and port per the overlay). Synthetic live triggers after GD-7:

- `HookRelayTargetDown` (2m): `compose stop backend` for 3 minutes without load, then
  `deploy/bin/deploy.sh --recreate-backend`; Caddy answers 503 meanwhile.
- `HookRelayAuthFailureSpike` (above 5 per second for 10m): receiver,
  `for i in $(seq 1 4500); do curl -s -o /dev/null https://api.staging.hook-relay.dev/v1/endpoints & sleep 0.15; done; wait`
  (about 6.7 unauthenticated requests per second for about 11 minutes; no credential is sent).

### GD-6 Runbooks executed by the non-author operator

The operator executes each runbook **verbatim** from `docs/runbooks/` at the release commit, on
`hr-staging`; the conductor only injects and answers questions that the runbook should have answered
(each such question is a deviation). The nine runbooks of criterion 9:

| Runbook | Exercise and injection |
|---|---|
| [broker-outage.md](../runbooks/broker-outage.md) | GD-1 |
| [outbox-backlog.md](../runbooks/outbox-backlog.md) | GD-1 |
| [database-outage.md](../runbooks/database-outage.md) | GD-2 |
| [restore-from-backup.md](../runbooks/restore-from-backup.md) | GD-4 |
| [incident-response.md](../runbooks/incident-response.md) | declared for GD-1 (and GD-2) by the conductor; the operator follows the roles, timeline and communication steps |
| [stuck-leases.md](../runbooks/stuck-leases.md) | the lease injection below |
| [delivery-dlq-growth.md](../runbooks/delivery-dlq-growth.md) | dead letters below |
| [signing-master-key-rotation.md](../runbooks/signing-master-key-rotation.md) | the rotation below |
| [deploy-rollback-rollforward.md](../runbooks/deploy-rollback-rollforward.md) | the rollback below |

**Stuck leases (fault injection, staging only).** Receiver: eleven extra endpoints in tenant C on
the `hold` route, subscribed to `gd.hold`, then one event, so eleven deliveries are `IN_PROGRESS` at
once (each endpoint allows one attempt at a time; `hold` never answers and the 10 s total deadline
ends each attempt):

```bash
cd "$XDG_RUNTIME_DIR/hr-gameday"
for n in $(seq 1 11); do create c "c-hold-$n" /hook/hold gd.hold; done   # create() of staging-deployment.md section 20
curl -fsS -o /dev/null -w '%{http_code}\n' -H @hdr-c -H 'Content-Type: application/json' --data '{"eventType":"gd.hold","data":{"gd6":"leases"}}' https://api.staging.hook-relay.dev/v1/events
```

Within the 10 seconds after the event, on the host (DANGEROUS: mutates delivery state; the plan's
injection, never an operator action):

```bash
psql_app <<'SQL'
UPDATE deliveries SET lease_expires_at = clock_timestamp() - interval '1 minute'
WHERE status = 'IN_PROGRESS' AND endpoint_id IN (SELECT id FROM endpoints WHERE url LIKE '%/hook/hold?ep=c-hold-%');
SQL
```

Expected: `UPDATE 11` (or fewer: repeat with a new event until 11 rows in total were expired within
15 minutes); the dispatcher recovers them (`LEASE_EXPIRED`, outcome `UNKNOWN`), the stale workers'
results are fenced; `HookRelayLeaseExpiryStorm` (more than 10 in 15m) and
`HookRelayDeliveryResultFenced` fire (P1). The operator follows stuck-leases.md from its Trigger.
Afterwards disable the eleven endpoints (`PATCH` with `{"enabled":false}`).

**Dead-letter growth.** Receiver: `gen a 1 120 gd6dlq gd.dlq` (120 events to `a-dlq` on `/hook/gone`
answering 410: dead-lettered at once with `HTTP_4XX`); the operator follows delivery-dlq-growth.md
(its replay steps included, after `PATCH` of `a-dlq` to `/hook/ok?ep=a-dlq`). `HookRelayDeadLetterRatio`
needs more than 20 % dead letters for 15 minutes: run the generator at 1 per second for 20 minutes
while tenant A's main load is off to fire it live, or leave it to `promtool` and record which.

**Master-key rotation.** [signing-master-key-rotation.md](../runbooks/signing-master-key-rotation.md)
from its first step, with the re-encryption job, on staging: the conductor (maintainer) performs the
store edits in the private operations repository (`hookrelay.staging.enc.yaml`: the retired key
`hookrelay.signing.decryption-keys.v1` added, a new current key), copies the store as in
[staging-deployment.md, section 10](staging-deployment.md#10-the-encrypted-staging-store), and runs
the unlocks the runbook names from the workstation with the staging host identity; the operator runs
every host step. `SIGNING_KEY_VERSION` becomes `v2`. Verification: a new delivery to `b1` (unchanged
endpoint secret) verifies at the receiver (`gd-ledger.py` `invalid_signatures` 0 for the window after
the rotation); both `SIGNING_*_ON_STARTUP` flags back to `false`. The escrow of the retired key
follows the runbook (the escrow store is the maintainer's).

**Rollback and roll-forward.** The release before the candidate (`$N1`, staging-deployment.md
section 6) against the candidate's schema (Flyway is forward-only):

```bash
grep -i 'no-rollback' <(gh release view "$RC" --repo Lord-Lava/hookrelay --json body --jq .body) || echo "no no-rollback label"   # workstation
git -C /opt/hookrelay diff --stat "$N1".."$RC" -- backend/src/main/resources/db/migration | tail -n 1               # host
HOOKRELAY_IMAGE="$(cat /var/lib/hookrelay/releases/n1-image-digest.txt)" /opt/hookrelay/deploy/bin/deploy.sh; echo "exit=$?"
mgmt /actuator/health/readiness | head -n 1
/opt/hookrelay/deploy/bin/deploy.sh --rollback; echo "exit=$?"
cat /opt/hookrelay/deploy/.last-good /opt/hookrelay/deploy/.last-good.previous
```

Expected: the release notes and the migration diff say whether N-1 may run on the candidate's
schema (the runbook's step 2); record whether N-1 starts (exit status and readiness); the second
`deploy.sh` (`--rollback`) rolls forward to the candidate (`.last-good` the candidate again). If N-1
does not start, the runbook must say so: a deviation if it does not. Run it with the operator
following deploy-rollback-rollforward.md's "Rollback and roll-forward procedure".

**G-A2** (if not done at provisioning) and **G-A3**: section 8.

Criterion 9: the nine runbooks completed by the operator with 0 blocking deviations after fixes;
the operator signs the deviation log (name and date in the evidence file).

### GD-7 Graceful restart and egress policy

**Restart under load.** Receiver: `gen a 10 600 gd7 & gen b 10 600 gd7 &`. After 2 minutes, T0:

```bash
/opt/hookrelay/deploy/bin/deploy.sh --recreate-backend; echo "exit=$?"
docker inspect --format '{{.State.StartedAt}} {{.RestartCount}}' "$(compose ps -q backend)"
compose logs --since 5m backend | grep -E 'Graceful shutdown|shutdown' | cut -c1-200 | tail -n 5
```

`deploy.sh --recreate-backend` is the supported form of the plan's `up -d --force-recreate backend`
(it runs every check first and the smoke after). Expected: the old process exits within the 20 s
shutdown phase (its last log line before the new `StartedAt`), the backend is ready again within
60 s (sampler), clients saw only `202` or connection errors and `502`/`503` in the window (generator
histograms). Two minutes later:

```bash
psql_app -c "SELECT count(*) FROM delivery_attempts WHERE error_code = 'LEASE_EXPIRED' AND started_at BETWEEN '<T0 minus 60 s>' AND '<T0 plus 60 s>'"
```

Criterion 11: 0, or the number explained (an attempt whose drain exceeded the 20 s phase, from the
log). Ledger: duplicates in the window recorded.

**Egress** (criterion 10):

```bash
/opt/hookrelay/deploy/egress/verify-egress.sh | tee "$GD_DIR/verify-egress-gd7.txt" | tail -n 1
probe=python:3.13.18-alpine@sha256:758d04216452bb905dc25d2c34792b88c111eb4306b754a4cabb655293fca8a5
docker run --rm --network hookrelay-prod_egress --ip 172.28.0.98 --read-only --cap-drop ALL \
  --security-opt no-new-privileges:true --user 65534:65534 "$probe" python3 -c '
import socket
for host, port in (("169.254.169.254", 80), ("10.0.0.1", 80), ("fd00::1", 80), ("1.1.1.1", 443)):
    try:
        socket.create_connection((host, port), 5).close(); print(host, port, "CONNECTED")
    except OSError as error:
        print(host, port, "refused-or-dropped", type(error).__name__)'
```

Expected: `verify-egress: every expectation met`; the probe prints `CONNECTED` only for
`1.1.1.1 443`. From the workstation: `nc -z -w 5 api.staging.hook-relay.dev 9090 && echo OPEN || echo closed`
prints `closed`. Any other `CONNECTED` or `OPEN` is a FAIL of criterion 10: stop the day.

## 8. Identity scenarios on staging

The R9.1 record ran S-A1 to S-A5 in process and hands the Compose form to staging
(FAILURE_INJECTION_EVIDENCE.md, sections 6 and 11, on pull request #92); G-A1 to G-A4 are staging
only. Expected results are those of [phase-a-identity.md, section 8](../verification/phase-a-identity.md#8-scenarios-for-r91-and-r92-criterion-m6);
this section gives the staging injections and observation commands.

**Console traffic.** The console API is not reachable through the API host (Caddy answers 404 for
`/v1/console/*`); console requests come from the dashboard. For sustained traffic, `gd-owner` signs
in at `https://app.staging.hook-relay.dev` in a browser, the operator copies the dashboard's session
cookie (developer tools) into a curl configuration file in tmpfs, and a loop loads the
organizations page (the page the dashboard shows after sign-in; `APP_PAGE` is its URL):

```bash
# receiver
(umask 077; printf 'cookie = "%s"\n' "<name>=<value> of the dashboard session cookie" > "$XDG_RUNTIME_DIR/hr-gameday/console.curlrc")
APP_PAGE=<the organizations page URL>
while sleep 10; do printf '%s ' "$(date -u +%H:%M:%S)"; curl -sS -K "$XDG_RUNTIME_DIR/hr-gameday/console.curlrc" -o /dev/null -w '%{http_code} %{time_total}\n' "$APP_PAGE"; done | tee -a "$GDR/console-loop.log"
```

Write the cookie with an editor into the file, not on the command line (the `printf` line shows the
format only). The backend counts each console request
(`hookrelay_console_requests_total{outcome}` in the sampler's metrics; add it to the `grep` of the
sampler for this slot).

| ID | Staging injection | Observation (in addition to phase-a-identity.md) |
|---|---|---|
| S-A1 | `compose stop keycloak` for 15 minutes with the console loop and `gen a 5 1200 sa1` running, then `compose start keycloak` | generator only `202`; console loop `200` while the access token is valid and the BFF can serve, then the dashboard asks to sign in again (record when); `https://auth.staging.hook-relay.dev/realms/hookrelay/.well-known/openid-configuration` answers `502` during the stop; `hookrelay_console_jwks_fetch_failures_total` grows only after the 5-minute JWKS cache (sampler); `HookRelayConsoleJwksFetchFailing` fires after 10 minutes of failures and resolves (P1); a new sign-in after the start works without a backend restart (`RestartCount` 0) |
| S-A2 | `docker network disconnect hookrelay-prod_data "$(compose ps -q keycloak)"`; after 5 minutes `docker network connect --ip 172.29.0.12 hookrelay-prod_data "$(compose ps -q keycloak)"` | `compose ps keycloak` shows Keycloak `unhealthy`; sign-in fails; record the time from the reconnect until a sign-in succeeds and whether Keycloak needed a restart ([keycloak-outage.md](../runbooks/keycloak-outage.md)) |
| S-A3 | delay Keycloak's `edge` interface by 5 s, then a wave of more than 48 console requests with unknown `kid` from inside the dashboard container (block below) while the console loop and the machine API are measured | every unknown-`kid` request `401` in about `jwks-unknown-kid-wait` (100 ms) plus queueing, never after 5 s; cached-`kid` console requests (console loop) and machine requests (`curl -w '%{time_total}'` of `GET /v1/endpoints` with tenant B's key) below 1 s; `hookrelay_console_jwks_unknown_kid_wait_expiries_total` grows; `tomcat_threads_busy_threads` may touch its maximum; no `5xx`. Without `sch_netem` (`modprobe sch_netem` fails on the Azure kernel), record S-A3 as "not executed on staging" with the R9.1 in-process result |
| S-A4 | `gd-owner` adds `gd-member` to `gd-tenant-a` as a developer; `gd-member` signs in; then `gd-owner` lowers the role to viewer in the dashboard, and later removes the member | `gd-member`'s next console page: `403` `insufficient-role` for a write after the lowering, `404` for the organization after the removal, with the same session; the organization's audit log shows both changes |
| S-A5 | `gen c 10 300 sa5` (tenant C); after 2 minutes `gd-owner` deactivates `gd-tenant-c` in the dashboard (the exact name) | the generator's histogram: `202` until the commit, then `401`; no `5xx`; every event answered `202` reaches a terminal delivery (`export_window sa5 <start>` and the status counts for C's endpoint); the deactivation time from the organization audit log |
| G-A1 | GD-4 steps 1 and 9 | as GD-4 |
| G-A2 | [keycloak-operations.md](../runbooks/keycloak-operations.md#bootstrap-administrator): the temporary administrator and the admin console through the SSH tunnel (`ssh -N -L 8081:172.30.0.30:8080 hr-staging`, then `http://localhost:8081/admin/master/console/`), by the non-author from the runbook alone | every deviation logged; at the end `kcadm.sh get users -r master -q username=tmp-admin` lists nothing |
| G-A3 | [keycloak-operations.md, Client-secret rotation](../runbooks/keycloak-operations.md#client-secret-rotation) for `keycloak-dashboard-client-secret`: the conductor edits the staging store; the operator renders (`unlock.sh --render-only` from the conductor's workstation), runs `configure-realm.sh`, then `deploy.sh --recreate-frontend` | judged as P8 decides; record whether `gd-owner`'s open dashboard needs a password after the recreate |
| G-A4 | throughout the day: `resources.log` | `free -m` and `docker stats` at the start, at the peak (GD-1 drain, GD-3 phase a) and at the end; `oom` (section 3) prints `false` for every container; headroom (`available`) at least 512 MiB. The R-A5 contention measurement of phase-a-identity.md section 3.2 needs a scripted console client with 16 racers, which staging does not have: "not measured" unless one exists |

S-A3's injection (host, root):

```bash
pid=$(docker inspect --format '{{.State.Pid}}' "$(compose ps -q keycloak)")
iface=$(nsenter -t "$pid" -n ip -o -4 addr show | awk '/172\.30\.0\.30/ {print $2}'); echo "edge interface: $iface"
modprobe sch_netem && nsenter -t "$pid" -n tc qdisc add dev "$iface" root netem delay 5s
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
})();'
nsenter -t "$pid" -n tc qdisc del dev "$iface" root
```

The tokens are fabricated, unsigned values that no key verifies; they exist only in the container's
memory. Remove the delay right after the wave (it also slows sign-in through Caddy).

## 9. Alert inventory (GD-5)

All 34 rules of `deploy/alerts/hookrelay.rules.yml` (the file is the authority). "Live" needs P1;
every rule also has `promtool` scenarios in `deploy/alerts/tests/hookrelay.rules.test.yml`, which
GD-5 runs. Every `runbook_url` points at `docs/runbooks/<file>.md#<anchor>` on `main`
(`check-runbooks.py` verifies file and anchor).

| Rule | Severity, `for` | Live trigger | Otherwise |
|---|---|---|---|
| `HookRelayTargetDown` | critical, 2m | GD-5 synthetic (backend stopped 3 min); a GD-7 restart is shorter than 2m and must **not** fire it | promtool |
| `HookRelayBrokerDisconnected` | critical, 2m | GD-1 | promtool |
| `HookRelayOutboxBacklogAgeWarning` | warning, 5m | GD-1 | promtool |
| `HookRelayOutboxBacklogAgeCritical` | critical, 5m | GD-1b only (a 15-minute outage does not reach it) | promtool |
| `HookRelayOutboxPublishFailureRatio` | warning, 10m | GD-1 | promtool |
| `HookRelayFanoutPaused` | warning, 5m | GD-2 (borderline at 5 minutes) | promtool |
| `HookRelayFanoutRejected` | warning, none | GD-4, only if notifications of post-`T_b` events are still queued at the stop (restore-from-backup.md: rejected as `UNKNOWN_IDENTITY`); record either way | promtool |
| `HookRelayFanoutRejectionRecordFailure` | warning, none | none | promtool |
| `HookRelayFanoutRequeueCountEvicted` | warning, none | none | promtool |
| `HookRelayBrokerDlqNotEmpty` | warning, 10m | none (needs the RabbitMQ scrape of P1 and a rejected notification) | promtool |
| `HookRelayDispatchLagWarning` | warning, 5m | GD-3 if crossed | promtool |
| `HookRelayDispatchLagCritical` | critical, 5m | none expected | promtool |
| `HookRelaySchedulerLoopStalled` | critical, none | GD-2 if loops fail longer than 120 s | promtool |
| `HookRelayMetricsSamplerFailing` | warning, none | GD-2 (borderline: 300 s) | promtool |
| `HookRelayLeaseExpiryStorm` | warning, none | GD-6 stuck leases; must **not** fire in GD-3 phase b | promtool |
| `HookRelayDeliveryResultFenced` | warning, none | GD-6 stuck leases | promtool |
| `HookRelayWorkerSaturated` | warning, 10m | none expected at 20 events per second | promtool |
| `HookRelayWorkerRejection` | critical, none | none | promtool |
| `HookRelayAttemptLatencyP95High` | warning, 15m | none (GD-3 phase b lasts 5 minutes) | promtool |
| `HookRelayDeadLetterRatio` | warning, 15m | GD-6 dead letters (20 minutes at 1 per second) | promtool |
| `HookRelayDeadLetterAge` | info, 1h | none (needs a day-old dead letter) | promtool |
| `HookRelayDbPoolPending` | warning, 5m | GD-2 (borderline) | promtool |
| `HookRelayDbPoolTimeouts` | critical, none | GD-2 | promtool |
| `HookRelayApiKeyUsageWriteFailing` | warning, 15m | none (GD-2 lasts 5 minutes) | promtool |
| `HookRelayApi5xxRatio` | critical, 5m | GD-2 if the backend still receives requests (Caddy stops routing after readiness fails; record) | promtool |
| `HookRelayErrorLogRate` | warning, 10m | only if observed | promtool |
| `HookRelayAuthFailureSpike` | warning, 10m | GD-5 synthetic | promtool |
| `HookRelayJvmHeapHigh` | warning, 10m | none | promtool |
| `HookRelayConsoleJwksFetchFailing` | warning, 10m | S-A1 | promtool |
| `HookRelayConsoleOffboardingStuck` | warning, none | none (25-hour window) | promtool |
| `HookRelayConsoleAuthFailureSpike` | warning, 15m | none | promtool |
| `HookRelayHostLocked` | critical, none (boot older than 15 min) | a session start: boot, wait 16 minutes, then unlock (needs the node exporter of P1) | promtool |
| `HookRelayHostSecretStorageUnsafe` | warning, none | none | promtool |
| `HookRelayHostStateMissing` | critical, 15m | none | promtool |

Criterion 8 holds when every rule has fired live or in `promtool`, and every `runbook_url` resolves;
Gate C additionally asks for each to have fired and been routed through Alertmanager during the
game day, which only P1 makes possible (and then only for the rules with a live trigger: record the
gap for the others rather than inventing triggers).

## 10. Evidence, deviation log and defects

- **File.** Copy [the template](../verification/game-day-template.md) to
  `docs/verification/GAME_DAY_<YYYY-MM-DD>.md` (the first day's date) on a branch
  `remediation/R9.2-staging-game-day`, and fill it as the day runs: environment, baseline, one
  timeline per exercise (UTC, command, trimmed output), the TTD/TTA/TTR table, RPO and RTO,
  duplicates, the alert inventory with TTA, the deviation log, defects with owner step IDs, the
  not-executed list, and PASS, CONDITIONAL PASS or FAIL per criterion (the plan's rule).
- **Raw outputs** (`sampler.log`, `resources.log`, `alerts.log`, generator JSON, ledger and attempt
  analyses, drill reports) stay on the hosts under `$GD_DIR` and `$GDR` until the evidence is
  reviewed, then go to the private operations repository, not to this one: they hold host
  identifiers and timing of a public host, but never a secret.
- **Never copied:** API keys, `whsec_` secrets, SAS tokens, cookies, identities, the storage
  account's name, the operator's address. Delivery and event identifiers of the synthetic tenants may
  be quoted.
- **Hygiene check (criterion 12)**, run before every commit of the evidence file. The plan's
  pattern, written so that it cannot match its own command line when that line is quoted in the
  file (P10):

  ```bash
  grep -nE "whsec[_]|hr_live[_]|SIGNING_ENCRYPTION_KEY[=].+" docs/verification/GAME_DAY_*.md; echo "matches: $?"
  python3 scripts/check-docs-placeholders.py
  ```

  Expected: `matches: 1` (grep found nothing) and the lint passes.
- **Deviation log.** One row per deviation: time, runbook and section, what the runbook said, what
  the operator had to do or ask, blocking or not, owner step (R8.6 for runbook text, R8.4 for the
  secrets runbooks, A.1 for the Keycloak runbooks, R8.4b for host-unlock) and the pull request that
  fixes it. Blocking means the operator could not complete the runbook without help. Each fixed
  deviation is re-run (a new timeline entry). The operator signs the log.
- **Defects.** One row per defect: ID `R9.2-D<n>`, what was observed, the command and output,
  severity, owner step ID, blocking or not, the fixing pull request, the re-run entry.

## 11. Cleanup

After the last exercise of a session:

- receiver: every endpoint back to `/hook/ok` or disabled; generators ended
  (`systemctl --user list-units --type=scope | grep run-`);
- host: `docker ps -aq --filter name=hr-gd4` and `docker ps -aq --filter name=hrdrill-` print nothing;
  `/run/hookrelay/drill-secrets` and `/run/hookrelay/gd4` absent; the drill policy deleted
  (`az storage container policy list ...` shows only the store's);
  `tc qdisc show` inside Keycloak's namespace shows no `netem`; Keycloak connected to `data`;
- the temporary Keycloak administrator deleted;
- [staging-deployment.md, section 21](staging-deployment.md#21-host-security-egress-resources-and-health)
  passes again;
- lock and deallocate: [staging-deployment.md, section 22](staging-deployment.md#22-lock-and-deallocate).

After the whole game day: the synthetic organizations and accounts may stay (staging only); the
two staging identities and the staging store stay as they are until the maintainer retires the
environment.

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
  B5's laptop lower bound, at least 946 messages/s (non-reference). At GD-1's `r` = 20 per second and
  `T` = 900 s (18,000 rows): `P` = 18,000 / 2,406 + 60 = **67.5 s**, bound `1.5 * P` = **101 s**; with
  946 messages/s, `P` = 79.4 s and the bound 119 s. The prediction is dominated by the configured
  60-second backoff, and the publisher's cadence (up to 2,500 rows per round, about 170 ms of work
  per round at B1's 1.7 ms per batch of 25) is far below two vCPUs, so the host size has little
  influence on it.
- **R5.4's targets** apply to the reference environment only, and capacity/README.md forbids
  deriving host sizing from other machines; no R5.4 target is assessed on the staging host by R9.2's
  criteria.
- **Gates C and D** ask for drain "within approved target" and a benchmark report against the
  supported workload; neither names the staging size. The one Gate D input that the capacity
  document places on staging is the **full 3-hour B5 drill** at 50 events/s (P5), and that is the
  measurement a 2-vCPU burstable host threatens most: 3 hours of 50 events/s plus a 540,000-row
  drain may exceed the 40 % base for longer than the credits last (60 initial credits after a
  start; 48 banked per hour), after which the host is throttled and the drill measures the host.
- **G-A4** (memory headroom) is more valid on `Standard_B2s_v2` than on the larger size: the beta
  runs on `Standard_B2s_v2`.

**Validity risk that remains: CPU credits.** A start may grant only the initial 60 credits (the
Bsv2 documentation states the initial and banked credits, not what a deallocation keeps), and the
game day runs well above idle. Section 5's stop condition (pause below 30 credits) and the credit
samples keep a throttled interval out of the measurements.

**Alternatives for criterion 1 (only needed if the maintainer wants more than the finding):**

| Option | Effect on validity | Assessment |
|---|---|---|
| A. Keep `Standard_B2s_v2`; pre-register `P = r*T/(d - r) + 60 s` with `d` = 2,426 messages/s and the measured `r` and `T`; run GD-1a (180 s calibration, B5 method) as a recorded diagnostic of `d_staging`; monitor credits with the stop condition | the criterion stays as the plan wrote it, judged against the approved reference number; strict (a slower host can only make it harder to pass), so a PASS is valid; a FAIL is attributable with GD-1a's `d_staging` and the credit samples | **recommended** |
| B. Calibrate the prediction on staging: `d` = `d_staging` from GD-1a | host-relative: proves that recovery scales linearly from 3 to 15 minutes on this host, loses the link to R5.4's approved numbers; changes what "the R5.4 prediction" means | acceptable only as the maintainer's explicit re-definition |
| C. Scale R5.4's prediction by a measured staging-to-reference capacity ratio | needs a B1-equivalent run on the staging host (the bench runs in Gradle's test JVM; no Gradle on the staging host), so in practice it is B with more assumptions | not recommended |
| D. Resize by deleting `hr-staging-receiver` during the window | the game day has no destination; GD-1's ledger check (every event delivered) cannot run | not viable |
| E. Resize `hr-beta` down or delete it | forbidden | not viable |

**Recommendation (pending maintainer approval):** option A; amend the "Measurement windows" note of
deploy/azure/README.md to say that the subscription's quota rules out the resize and that R9.2 runs
on `Standard_B2s_v2` under section 5's credit stop condition; and decide P5 separately: run GD-1b
(the 3-hour drill, four synthetic projects at 12.5 events/s each to stay within the per-project
limit) only with credits above 600 at its start, or move it to a later window, recording it in either
case as a non-reference measurement.
