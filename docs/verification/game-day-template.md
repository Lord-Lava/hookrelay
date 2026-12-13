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
| Conductor, operator (non-author), scribe | `<names>`; the operator confirms not having written any runbook of `docs/runbooks/` |
| Release candidate | `<tag>` at `<commit>`; Release run `<run id>` |
| Images (from the release assets) | backend `<ghcr.io/lord-lava/hookrelay@sha256:...>`, PostgreSQL `<...>`, Keycloak `<...>`, dashboard `<...>`; N-1 backend `<...>` |
| Signatures | `cosign verify` and `verify-attestation` results (staging-deployment.md section 6): `<six ok lines>` |
| SBOM, Trivy, Dependency-Check of the candidate | `<links to the release assets and the Verify run>` |
| Hosts | `hr-staging` (`Standard_B2s_v2`), `hr-staging-receiver` (`Standard_B2ts_v2`), resource group `hookrelay-staging`, `centralindia` zone 2; Docker `<version>`, Compose `<version>`, kernel `<uname -r>` |
| Clock offsets | `chronyc tracking` "System time": staging `<...>`, receiver `<...>` |
| Profile and switches | `SPRING_PROFILES_ACTIVE=prod`; the `ports` and `SPRING_PROFILES_ACTIVE` lines of `docker compose ... config`: `<...>`; fan-out, dispatcher and console `true`, retention `false` |
| Observability | `<P1 as decided: overlay commit, or "not available">` |
| Pre-registered decisions | P1 `<...>`, P2 `<...>`, P3 `<...>`, P4 `<...>`, P5 `<...>`, P6 `<...>`, P7 `<...>`, P8 `<...>` (staging-game-day.md section 2), each with the maintainer's date |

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

- Preconditions checked at `<UTC>`: backlog `<...>`, alerts `<none firing>`, cooldown `<minutes>`.
- Timeline:

  | UTC | Actor | Command or observation | Output (trimmed) |
  |---|---|---|---|
  | `<T0>` | conductor | `<injection command>` | `<...>` |

- Measurements:

  | Measure | Value | Bound | Result | Source |
  |---|---|---|---|---|
  | TTD | `<s>` | | | `sampler.log` line `<...>` |
  | TTA per rule | `<rule: s>` | `for + 30 s` | | `alerts.log` |
  | TTR | `<s>` | | | |

- Runbooks executed by the operator: `<list>`; deviations: `<IDs>`.
- Result for the criteria of this exercise: `<PASS/FAIL with the evidence line>`.

## 4. RPO, RTO and duplicates

| Item | Value | Command |
|---|---|---|
| GD-4 backup label, `T_b`, `T_stop` | `<...>` | `pgbackrest.sh info`, GD-4 step 3 and 4 |
| Repository verify (checksums) | `<ok>` | `pgbackrest.sh verify` |
| Restore exit, comparison exit | `<0, 0>` | GD-4 steps 6 and 7 |
| RTO (`T_stop` to the deployed line) | `<s>` against 7,200 s | timeline |
| RPO: events lost, and `T_stop - T_b` | `<n events, s>` | GD-4 steps 4 and 9 |
| Duplicates per exercise and endpoint | `<...>` | `gd-ledger.py` |

## 5. Alert inventory

Copy the table of staging-game-day.md section 9 and add, per rule: fired live (UTC) or in
`promtool`, TTA, back to inactive (UTC), routed receiver (Alertmanager), `runbook_url` resolves.

## 6. Identity scenarios

| ID | Run (UTC) | Observed | Expected (phase-a-identity.md section 8) | Result |
|---|---|---|---|---|
| S-A1 to S-A5, G-A1 to G-A4 | `<...>` | `<...>` | `<...>` | `<...>` |

## 7. Deviation log (signed by the operator)

| ID | UTC | Runbook, section | Runbook says | Operator had to | Blocking | Owner step | Fix PR | Re-run |
|---|---|---|---|---|---|---|---|---|
| `R9.2-V<n>` | | | | | | | | |

Operator: `<name>`, `<date>`.

## 8. Defects

| ID | Observed (command, output) | Severity | Owner step | Blocking | Fix PR | Re-run |
|---|---|---|---|---|---|---|
| `R9.2-D<n>` | | | | | | |

## 9. Not executed or not measured

| Item | Why | Owner |
|---|---|---|
| `<for example: two-JVM dispatcher evidence (P6)>` | | |

## 10. Criteria (plan, Step R9.2, section H)

| # | Criterion | Result | Evidence |
|---|---|---|---|
| 1 | GD-1 durability (0 non-202, readiness up, drain within `1.5 * P`, every event in the ledger) | | |
| 2 | GD-1 detection (TTA within `for` + 2 scrapes, reset after drain) | | |
| 3 | GD-2 contract (100 % of at least 100 samples 503 problem+json with Retry-After, 0 status 500, RestartCount 0; evaluated where P2 decided) | | |
| 4 | GD-2 recovery (readiness within 60 s, 0 stale IN_PROGRESS after 2 min, DLQ unchanged) | | |
| 5 | GD-3 isolation (B p99 at most 2x baseline in a, b, c; 0 LEASE_EXPIRED in b; A's gaps within D-04 plus or minus 50 %) | | |
| 6 | GD-3 ordering (0 overlapping requests per endpoint) | | |
| 7 | GD-4 restore (exit 0, checksum, counts, Flyway, keys, replay, RTO, RPO) | | |
| 8 | GD-5 alerts (every rule fired live or in promtool; every runbook_url resolves) | | |
| 9 | GD-6 runbooks (nine, by a non-author, 0 blocking deviations after fixes) | | |
| 10 | GD-7 egress (metadata, RFC 1918 and ULA refused; public 443 allowed; 9090 closed outside) | | |
| 11 | GD-7 drain (restart-attributed LEASE_EXPIRED 0 or explained) | | |
| 12 | Hygiene (the grep of staging-game-day.md section 10 finds nothing) | | `<command and "matches: 1">` |
| 13 | Defects (all filed with owner step IDs; blocking ones fixed and re-run) | | |

**Overall:** `<PASS | CONDITIONAL PASS | FAIL>` under the plan's rule (PASS: 1 to 13; CONDITIONAL
PASS: 1 to 7 and 10 to 12, and at most two non-blocking deviations under 8, 9 and 13 fixed in
open, linked pull requests with a dated re-run; FAIL: any 500 under the database outage, any
missing event after the broker's recovery, any successful egress probe, a failed restore, or a
runbook a non-author could not complete).

Gate C/D link text for the orchestrator: `<one paragraph>`.
