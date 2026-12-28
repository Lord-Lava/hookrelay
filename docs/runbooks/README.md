# HookRelay runbooks

This directory holds the operator runbooks of HookRelay. Remediation step R6.3 created this index,
the alert-to-runbook mapping and first-response stubs; remediation step R8.6 completed every one
(incident process, rollback procedures, alert routing), R8.4 wrote the two secrets runbooks
(ruling X-17), step A.1 of [AUTH_PLAN.md](../AUTH_PLAN.md) wrote the two Keycloak runbooks, and R8.4b
wrote the unlock runbook, step E5 of [EMAIL_PLAN.md](../EMAIL_PLAN.md) the email delivery runbook, step DD.5 of
[DEVELOPER_DOCS_PLAN.md](../DEVELOPER_DOCS_PLAN.md) the developer documentation's deploy and rollback runbook and step
MW.5 of the marketing website plan the marketing site's three runbooks, step MW.6 the waitlist's production runbook and step MW.8 the runbook for the waitlist's end. Every alert of [`deploy/alerts/hookrelay.rules.yml`](../../deploy/alerts/hookrelay.rules.yml)
links one runbook here through its `runbook_url` annotation; the three console alerts of step A.9
(dashboard identity) link the Keycloak runbooks and the authentication-failure runbook.

`scripts/test_verify_observability.py` enforces this index, the canonical file list and the
section schema below; `scripts/verify-observability.py` evaluates every `promql` block of these
runbooks against a running Prometheus. The dashboards and alerts are described in
[`docs/observability.md`](../observability.md).

## Canonical runbook set

The canonical set is 33 runbooks: 21 created by R6.3 and completed by R8.6, two
written by R8.4, two written by step A.1 (Keycloak), one written by R8.4b (the unlock after a
boot), one written by E5 (transactional email), one written by step DD.5 of
[DEVELOPER_DOCS_PLAN.md](../DEVELOPER_DOCS_PLAN.md) (the developer documentation's deploy and
rollback), three written by step MW.5 of the marketing website plan (the marketing site's deploy
and rollback, its Worker's secrets, its database's migrations and restore), one written by step MW.6 (the waitlist's production
set-up and the maintainer's tools on it) and one written by step MW.8 (the end of the waitlist). No other runbook file is added without updating this list and the check.

| Runbook | Covers | Alerts | Status |
|---|---|---|---|
| [`backend-down.md`](backend-down.md) | backend instance down or unreachable | yes | complete (R8.6) |
| [`broker-outage.md`](broker-outage.md) | RabbitMQ unreachable from the backend | yes | complete (R8.6) |
| [`outbox-backlog.md`](outbox-backlog.md) | outbox rows not published in time | yes | complete (R8.6) |
| [`fanout-paused.md`](fanout-paused.md) | fan-out consumer paused | yes | complete (R8.6) |
| [`broker-dlq-growth.md`](broker-dlq-growth.md) | rejected notifications, broker DLQ, unbounded fan-out contention requeues | yes | complete (R8.6) |
| [`dispatcher-stalled.md`](dispatcher-stalled.md) | due deliveries not dispatched, stalled loops | yes | complete (R8.6) |
| [`stuck-leases.md`](stuck-leases.md) | expired leases, fenced attempt results | yes | complete (R8.6) |
| [`worker-saturation.md`](worker-saturation.md) | worker pool saturation, slow receivers | yes | complete (R8.6) |
| [`delivery-dlq-growth.md`](delivery-dlq-growth.md) | dead-lettered deliveries | yes | complete (R8.6) |
| [`database-outage.md`](database-outage.md) | pool exhaustion and a lost or slow database | yes | complete (R8.6) |
| [`api-error-rate.md`](api-error-rate.md) | 5xx responses, error-log rate | yes | complete (R8.6) |
| [`auth-failure-spike.md`](auth-failure-spike.md) | authentication failures | yes | complete (R8.6) |
| [`jvm-resources.md`](jvm-resources.md) | heap, GC, threads, file descriptors | yes | complete (R8.6) |
| [`delivery-retry-storm.md`](delivery-retry-storm.md) | many deliveries retrying at once | no | complete (R8.6) |
| [`signing-secret-rotation.md`](signing-secret-rotation.md) | endpoint signing-secret rotation | no | complete (R8.6) |
| [`incident-response.md`](incident-response.md) | incident roles, timeline, communication | no | complete (R8.6) |
| [`deploy-rollback-rollforward.md`](deploy-rollback-rollforward.md) | deployments, migrations, rollback | no | complete (R8.6); holds the V13 to V16 rules (PR #26) |
| [`restore-from-backup.md`](restore-from-backup.md) | PostgreSQL restore | no | complete (R8.6) |
| [`certificate-acme-failure.md`](certificate-acme-failure.md) | TLS certificate issuance and expiry | no | complete (R8.6) |
| [`disk-full.md`](disk-full.md) | disk space of the database, broker or host | no | complete (R8.6) |
| [`api-key-compromise.md`](api-key-compromise.md) | a leaked project API key | no | complete (R8.6) |
| [`signing-master-key-rotation.md`](signing-master-key-rotation.md) | rotation of the signing master key with the re-encryption job, escrow and rollback | no | written by R8.4 (drilled 2026-12-04) |
| [`secret-compromise.md`](secret-compromise.md) | a leaked signing master key (alone or with the database), database, broker, age, API, ACME or backup credential; L-19 checklist | no | written by R8.4 |
| [`keycloak-operations.md`](keycloak-operations.md) | Keycloak procedures: temporary administrator, admin console tunnel, realm changes, client-secret and database-password rotation, SMTP, upgrade, verified email where SMTP is off, stuck account deletions (step A.7) | yes (step A.9) | written by A.1 |
| [`host-unlock.md`](host-unlock.md) | the beta host locked after a boot (secrets in tmpfs, ADR-025): the unlock over SSH, its refusals, overdue jobs, locking again | yes | written by R8.4b |
| [`keycloak-outage.md`](keycloak-outage.md) | Keycloak down, unhealthy or unreachable through Caddy or from the backend; its database lost (restore) | yes (step A.9) | written by A.1 |
| [`email-delivery.md`](email-delivery.md) | the backend's transactional email: provider authentication and key rotation, provider outage, the shared Resend team's quota and the environment's budget, queue age and growth, failed messages, domain verification, suppressed recipients, duplicates | yes | written by E5 |
| [`docs-site-deploy-rollback.md`](docs-site-deploy-rollback.md) | the developer documentation on Cloudflare Pages: deploy, post-deploy check, rollback without a rebuild, deleting a leaked deployment, the first deployment, the custom domain and its Bulk Redirect, token rotation | no | written by DD.5 |
| [`marketing-deploy-rollback.md`](marketing-deploy-rollback.md) | the marketing site and its waitlist Worker on Cloudflare Workers: deploy, post-deploy check, the first deployment, rollback by hand and automatically, schema compatibility, closing a broken Worker | no | written by MW.5 (rollback rehearsal pending, criterion 2) |
| [`marketing-waitlist-secrets.md`](marketing-waitlist-secrets.md) | the waitlist Worker's secrets and key rings (generation, encrypted copy, rotation), the Turnstile secret, the deploy token and the account hardening (SEC-17) | no | written by MW.5 |
| [`marketing-waitlist-restore.md`](marketing-waitlist-restore.md) | the waitlist database: migrations, the D1 verification, the Time Travel restore and its reconciliation, a failed reconciliation, the rehearsal | no | written by MW.5; rehearsed on the preview on 2026-12-27 ([record](../verification/marketing-preview.md)) |
| [`marketing-waitlist-production.md`](marketing-waitlist-production.md) | the waitlist on production: the first set-up (database, keys, secrets), and each maintainer tool on real data: status, erasure, revocation, export, update mail, restore | no | written by MW.6; NOT DONE, production does not exist |
| [`marketing-waitlist-shutdown.md`](marketing-waitlist-shutdown.md) | the planned end of the waitlist: the dates, what the software deletes, and what the maintainer deletes by hand (exports, database, keys, the mail provider's copies) | no | written by MW.8; NOT DONE |

## Section schema

Every runbook has a level-1 title and exactly these seven level-2 sections, in this order:

1. **Trigger**: the alert names from `deploy/alerts/` and/or the symptoms that send an operator here.
2. **Severity**: the severity of each trigger under the policy below, and what it means for customers.
3. **Diagnosis**: specific PromQL, SQL or shell in fenced `promql`, `sql` or `shell` blocks. Every
   block runs verbatim: literal example values, never a bind placeholder (`?`, `:name`, `$1`) or a
   value to fill in, so `RunbookQueriesIntegrationTest` can `EXPLAIN` every `sql` block against the
   migrated schema on every build and the smoke can evaluate every PromQL line. A statement that
   mutates state starts with the comment `-- DANGEROUS: mutates state`. Migration DDL that an
   operator runs out of band (indexes, constraints) is not an `EXPLAIN`-able query and is fenced as
   `sql-ddl`. No block selects a payload or body column, and none writes `deliveries` or
   `delivery_attempts` (`scripts/check-runbooks.py`). A `promql` block holds one query per line. SQL runs in `psql` as the schema owner
   (`docker compose exec -T postgres psql -U hookrelay -d hookrelay`); PromQL runs in Prometheus
   (http://localhost:9091 with the Compose profile; on a deployment host through the SSH tunnel of
   [deploy/README.md, Monitoring](../../deploy/README.md#monitoring-adr-040), the same port).
4. **Actions**: what is safe to do, in order: restart, scale, pause fan-out, disable the
   dispatcher (`hookrelay.delivery.dispatcher.enabled`, environment `DELIVERY_DISPATCHER_ENABLED`),
   use the public API. Never a manual update of `deliveries`: delivery state changes only through the
   application, which fences every transition with the lease.
5. **Verification**: how to tell that the action worked (the alert resolves, a query returns to normal).
6. **Rollback**: how to undo the action.
7. **Escalation**: when and to whom to escalate.

Level-3 headings inside a section are allowed (for example the support levels in
[incident-response.md](incident-response.md)). No section contains template tokens or open
markers; the documentation lint (`scripts/check-docs-placeholders.py`) and
`scripts/check-runbooks.py` (sections, index, every alert's `runbook_url` file and anchor, SQL
hygiene) run in CI.

## Severity policy

| Severity | Meaning | Response |
|---|---|---|
| `critical` | Customers are affected now or will be within minutes: events are not accepted, published or delivered, or an invariant is broken. | Page and act now. |
| `warning` | Degradation that has not yet reached customers, or affects a few: backlog, lag or error ratios above normal. | Act within the same business day. |
| `info` | Housekeeping that needs a decision but no urgent action, such as old dead letters. | Review weekly. |

Alertmanager (`deploy/observability/alertmanager.yml`) routes by the `severity` label: `critical`
to the `page` receiver, `warning` and `info` to the `ticket` receiver, with seven inhibition rules
on the alert names below; the alert path's own two alerts have receivers of their own
(`HookRelayAlertingHeartbeat` to `heartbeat`, `HookRelayAlertEmailFailing` to `heartbeat-fail`).
Both receivers read their webhook URL from a git-ignored file; see
[incident-response.md](incident-response.md#alert-routing-and-paging) for the routing, the
provider decision and the support levels (no 24/7 coverage in the beta).

## Alert to runbook mapping

| Alert | Severity | For | Runbook |
|---|---|---|---|
| `HookRelayTargetDown` | critical | 2m | [backend-down.md](backend-down.md) |
| `HookRelayBrokerDisconnected` | critical | 2m | [broker-outage.md](broker-outage.md) |
| `HookRelayOutboxBacklogAgeWarning` | warning | 5m | [outbox-backlog.md](outbox-backlog.md) |
| `HookRelayOutboxBacklogAgeCritical` | critical | 5m | [outbox-backlog.md](outbox-backlog.md) |
| `HookRelayOutboxPublishFailureRatio` | warning | 10m | [outbox-backlog.md](outbox-backlog.md) |
| `HookRelayFanoutPaused` | warning | 5m | [fanout-paused.md](fanout-paused.md) |
| `HookRelayFanoutRejected` | warning | immediate | [broker-dlq-growth.md](broker-dlq-growth.md) |
| `HookRelayFanoutRejectionRecordFailure` | warning | immediate | [broker-dlq-growth.md](broker-dlq-growth.md) |
| `HookRelayFanoutRequeueCountEvicted` | warning | immediate | [broker-dlq-growth.md](broker-dlq-growth.md) |
| `HookRelayBrokerDlqNotEmpty` | warning | 10m | [broker-dlq-growth.md](broker-dlq-growth.md) |
| `HookRelayDispatchLagWarning` | warning | 5m | [dispatcher-stalled.md](dispatcher-stalled.md) |
| `HookRelayDispatchLagCritical` | critical | 5m | [dispatcher-stalled.md](dispatcher-stalled.md) |
| `HookRelaySchedulerLoopStalled` | critical | immediate | [dispatcher-stalled.md](dispatcher-stalled.md) |
| `HookRelayMetricsSamplerFailing` | warning | immediate | [dispatcher-stalled.md](dispatcher-stalled.md) |
| `HookRelayLeaseExpiryStorm` | warning | immediate | [stuck-leases.md](stuck-leases.md) |
| `HookRelayDeliveryResultFenced` | warning | immediate | [stuck-leases.md](stuck-leases.md) |
| `HookRelayWorkerSaturated` | warning | 10m | [worker-saturation.md](worker-saturation.md) |
| `HookRelayWorkerRejection` | critical | immediate | [worker-saturation.md](worker-saturation.md) |
| `HookRelayAttemptLatencyP95High` | warning | 15m | [worker-saturation.md](worker-saturation.md) |
| `HookRelayDeadLetterRatio` | warning | 15m | [delivery-dlq-growth.md](delivery-dlq-growth.md) |
| `HookRelayDeadLetterAge` | info | 1h | [delivery-dlq-growth.md](delivery-dlq-growth.md) |
| `HookRelayDbPoolPending` | warning | 5m | [database-outage.md](database-outage.md) |
| `HookRelayDbPoolTimeouts` | critical | immediate | [database-outage.md](database-outage.md) |
| `HookRelayApiKeyUsageWriteFailing` | warning | 15m | [database-outage.md](database-outage.md) |
| `HookRelayApi5xxRatio` | critical | 5m | [api-error-rate.md](api-error-rate.md) |
| `HookRelayErrorLogRate` | warning | 10m | [api-error-rate.md](api-error-rate.md) |
| `HookRelayAuthFailureSpike` | warning | 10m | [auth-failure-spike.md](auth-failure-spike.md) |
| `HookRelayJvmHeapHigh` | warning | 10m | [jvm-resources.md](jvm-resources.md) |
| `HookRelayConsoleJwksFetchFailing` | warning | 10m | [keycloak-outage.md](keycloak-outage.md) |
| `HookRelayConsoleOffboardingStuck` | warning | immediate | [keycloak-operations.md](keycloak-operations.md#stuck-offboarding) |
| `HookRelayConsoleAuthFailureSpike` | warning | 15m | [auth-failure-spike.md](auth-failure-spike.md) |
| `HookRelayHostLocked` | critical | immediate (15 minutes after the boot) | [host-unlock.md](host-unlock.md) |
| `HookRelayHostStateMissing` | critical | immediate (15 minutes without the host state) | [host-unlock.md](host-unlock.md) |
| `HookRelayHostSecretStorageUnsafe` | warning | next business day; at once when swap is the cause | [host-unlock.md](host-unlock.md) |
| `HookRelayAlertingHeartbeat` | info | immediate (always firing; pings the dead man's switch, never mailed) | [incident-response.md](incident-response.md) |
| `HookRelayAlertEmailFailing` | critical | 10m (signals the dead man's switch's `/fail`, never mailed; decision 47) | [incident-response.md](incident-response.md#alert-email-failing-healthchecksio-fail) |
| `HookRelayEmailProviderAuthFailing` | critical | 2m | [email-delivery.md](email-delivery.md#provider-authentication) |
| `HookRelayEmailProviderUnavailable` | warning | 30m | [email-delivery.md](email-delivery.md#provider-unavailable) |
| `HookRelayEmailQuotaOrBudgetExhausted` | warning | 10m | [email-delivery.md](email-delivery.md#quota-and-budget) |
| `HookRelayEmailQueueAgeWarning` | warning | 10m | [email-delivery.md](email-delivery.md#queue-age) |
| `HookRelayEmailQueueAgeCritical` | critical | 10m | [email-delivery.md](email-delivery.md#queue-age) |
| `HookRelayEmailQueueGrowth` | warning | 15m | [email-delivery.md](email-delivery.md#queue-growth) |
| `HookRelayEmailFailures` | warning | immediate | [email-delivery.md](email-delivery.md#failed-messages) |
| Beta host check failed (workflow `.github/workflows/beta-host-check.yml`, not a Prometheus rule; the external check that stays when the host cannot report itself, ADR-040) | critical | each failed run (every 15 minutes) | [host-unlock.md](host-unlock.md#trigger) |

"Immediate" rules have no `for` clause: they fire on the first evaluation whose expression holds.
A readiness probe answering 503 has no alert of its own and is covered by
[database-outage.md](database-outage.md). On the beta host Caddy routes only to a backend whose
readiness answers 200 (an active check every 5 s on port 9090 over the internal edge network;
[deploy/README.md](../../deploy/README.md), remediation step R8.3); the image's `HEALTHCHECK` probes
liveness, not readiness (R8.2). In the local stack the consumers of readiness are the Compose smoke
(`scripts/verify-compose.py`) and the operator.

## Conventions

- Tenant data: operator SQL may read across projects, but output shared outside the operations
  team is filtered by `project_id`. Never paste payloads, destination URLs, API keys or signing
  secrets into tickets or chat (AGENTS.md 7.5).
- The examples use the local Compose names (`docker compose`, services `backend`, `postgres`,
  `rabbitmq`); the beta host (R8.3) uses the same service names.
- Configuration changes: `docker-compose.yml` forwards the operator switches `FANOUT_ENABLED`,
  `FANOUT_ROLLOUT_REVIEWED`, `FANOUT_ACCEPT_EVENTS_FROM`, `DELIVERY_DISPATCHER_ENABLED` and
  `RETENTION_ENABLED` from `.env` (or the shell) to the backend; an empty or unset value means the
  default of `docker-compose.yml` (`false`, empty for the cutoff, `true` for local retention). A
  changed value reaches the backend only when its container is recreated:
  `docker compose up -d --no-deps backend`. `docker compose restart backend` keeps the old
  environment, and `--no-deps` keeps Compose from starting or recreating the other services.
  Restart only when nothing in the configuration changed.
- UUIDs in examples are synthetic.
