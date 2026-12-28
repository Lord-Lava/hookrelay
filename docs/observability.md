# Observability: metrics catalogue, health probes and logs

This document is the metrics catalogue of HookRelay (remediation step R6.1, ADR-022 in
[architecture.md](architecture.md)). It lists every `hookrelay.*` meter, the runtime meters
Spring Boot and Micrometer add, the tag policy that keeps every series bounded, and how to add a
meter. `com.hookrelay.common.metrics.HookRelayMeters` holds the same names as constants; tests keep
the two in step (see [Verification](#verification)).

The [health probes](#health-probes) and the [log format, correlation identifiers and the
never-logged list](#logs) are remediation step R6.2. The [Compose observability
profile](#running-the-observability-profile), the [dashboards](#dashboards), the [alert
rules](#alerts-and-thresholds) and the [runbooks](runbooks/README.md) are remediation step R6.3.
Since [ADR-040](architecture.md#adr-040-on-host-monitoring-in-every-environment-with-email-alerting)
the same Prometheus, Alertmanager and Grafana also run on every deployment host, with alert email
([Monitoring on the deployment hosts](#monitoring-on-the-deployment-hosts)). There is no tracing
platform (decision D-11).

## Where metrics are served

Actuator runs on a private management listener, separate from the public API listener:

| Setting | Default | Container image | Meaning |
|---|---|---|---|
| `management.server.port` (`MANAGEMENT_SERVER_PORT`) | `9090` | `9090` | The management listener's port. |
| `management.server.address` (`MANAGEMENT_SERVER_ADDRESS`) | `127.0.0.1` | `0.0.0.0` (`ENV` in `backend/Dockerfile`) | The address it binds. Loopback outside a container; the container's network inside one. |
| `management.endpoints.web.exposure.include` | `health,prometheus,info` | same | The only Actuator endpoints served. `/actuator` (discovery) is off. |

- The management listener serves `GET /actuator/health`, `/actuator/health/liveness`,
  `/actuator/health/readiness`, `/actuator/prometheus` and `/actuator/info`, without credentials.
  Health shows its details and components there (ruling X-17), except under the `prod` profile,
  which shows status and components only (`show-details: never`, remediation step R8.1,
  [configuration.md](configuration.md)). Info shows the build coordinates
  and version only (`management.info.build.enabled`; the build time is excluded so the jar stays
  reproducible).
- It is a child application context that runs no application filter and no API controller: any
  `/v1/...` path, and any Actuator endpoint that is not exposed, answers 404 there.
- The public listener (`server.port`, 8080) serves no Actuator path at all: without an API key every
  `/actuator/...` path answers 401 (default-deny, ADR-016), with a key 404. The former
  unauthenticated health-probe exemption of the public listener was removed (ruling X-07).
- Port 9090 has no authentication of its own. Never publish it to the host or the internet.
  `docker-compose.yml` publishes only 8080; on the deployment hosts the port is never published and
  the host policy admits only Caddy's readiness probe and Prometheus's scrape over the internal edge
  network (ADR-024, ADR-040, `deploy/README.md`). Project API keys are tenant credentials, not operator credentials, and
  are never accepted as management credentials.

Prometheus scrape configuration for a scraper on the same private network as the backend
container (the Compose network `hookrelay`, where the service name resolves); the [observability
profile](#running-the-observability-profile) uses exactly this job, and the alert rules select it by
`job="hookrelay-backend"`:

```yaml
scrape_configs:
  - job_name: hookrelay-backend
    metrics_path: /actuator/prometheus
    scrape_interval: 15s
    static_configs:
      - targets: ["backend:9090"]
```

Outside a container the listener binds loopback, so a local scrape is
`curl -s http://127.0.0.1:9090/actuator/prometheus`.

## Health probes

The probes are served on the management listener only (`probes.add-additional-paths` stays false,
so the public listener has no `/livez` or `/readyz`). Remediation step R6.2 fixed their semantics
(audit M-02, decision D-11, ruling X-17):

| Probe (port 9090) | Components | 503 when | Consumer |
|---|---|---|---|
| `/actuator/health/readiness` | `readinessState`, `db` | the application refuses traffic (`OUT_OF_SERVICE`, also while a graceful shutdown drains) or PostgreSQL does not answer a new session (`DOWN`) | load balancer, Caddy (R8.3), Compose smoke |
| `/actuator/health/liveness` | `livenessState`, `ping` | the application reported itself `BROKEN` | the image `HEALTHCHECK` (R8.2; Compose `service_healthy`, `up --wait`, operators; [release-process.md](release-process.md#image-contract)) |
| `/actuator/health` (aggregate) | `db`, `diskSpace`, `livenessState`, `ping`, `readinessState`, `ssl` | any component is down | operators |

- RabbitMQ is in none of them: `management.health.rabbit.enabled` is `false`. During a broker
  outage the API keeps accepting events into the outbox, so taking instances out of rotation would
  turn a degraded broker into a full outage. Broker connectivity is the gauge
  `hookrelay.broker.connected` with `rabbitmq_connections`, and the outbox gauges show the backlog
  that builds up (R6.3 alerts on them).
- `management.endpoint.health.validate-group-membership` is `true`: a group that names an
  indicator that does not exist fails startup.
- Readiness asks PostgreSQL on a session of its own, never through the connection pool
  (`DatabaseHealthIndicator`, defect R9.2-GD3-GD1-POOL): a busy pool is not a lost database, and an
  instance out of rotation answers nobody. Pool exhaustion shows in `hikaricp_connections_pending`
  and `hikaricp_connections_timeout_total`. The login takes at most 2 s in total, below the edge's
  3 s probe timeout, so a database that accepts TCP but never answers (a frozen host, a network
  black hole) is reported before the edge gives up; a `loginTimeout`, `connectTimeout` or
  `socketTimeout` in `SPRING_DATASOURCE_URL` would override that bound. Probe consumers must still
  set a timeout and treat it as a failure. `HealthGroupsIntegrationTest` measured 503 about 2 s
  after freezing PostgreSQL (about 14 s with the pooled check before), and 200 again within a second
  of resuming it.
- `db` stays `UP` when PostgreSQL refuses the probe's session because no connection slot is free
  (SQLSTATE `53300`): it answered, and the pool's connections keep working. Every other refusal is
  `DOWN`, also a password changed while the pool is still connected (`28P01`): the pool works until
  it has to replace a connection.
- Liveness never checks a dependency, so a database or broker outage never restarts containers.

## Catalogue

Prometheus names are Micrometer's renderings: dots become underscores, counters end in `_total`,
timers in `_seconds` (with `_count`, `_sum`, `_max`, and `_bucket` when they keep a histogram),
and a base unit is appended to gauges that declare one. Every series also carries the common tag
`application="hookrelay-api"`.

### Ingestion and admission

| Meter (Micrometer name) | Prometheus name | Type | Tags (bounded values) | Emitted where | Use |
|---|---|---|---|---|---|
| `hookrelay.events.ingested` | `hookrelay_events_ingested_total` | counter | `outcome` = `created`, `duplicate`, `conflict` | `EventIngestionService.accept`, after the transaction completed (created and duplicate after the commit, conflict after the rollback); a repeat answered by a pre-insert size bound counts once as duplicate or conflict; 400 and 413 answers (the data limit, the pre-insert frozen-body bounds, the exact check after the INSERT) count no outcome and show in `http.server.requests` | ingest rate, idempotency conflicts |
| `hookrelay.auth.requests` | `hookrelay_auth_requests_total` | counter | `outcome` = `authenticated`, `unauthenticated`, `rate_limited`, `unavailable` | `ApiKeyAuthenticationFilter` (401, 429 and 503 answers; 400 path rejections are not counted; with the console enabled, `/v1/console/**` requests are passed to the console chain uncounted, see `hookrelay.console.requests`) | credential stuffing, quota pressure, database unavailability at admission |
| `hookrelay.auth.last_used_write_failures` | `hookrelay_auth_last_used_write_failures_total` | counter | none | `ApiKeyAuthService` (remediation step R5.3) | an unwritable `api_keys` table |

### Console authentication

Only with `hookrelay.console.enabled=true` (step A.2 of [AUTH_PLAN.md](AUTH_PLAN.md), ADR-029;
authorization outcomes step A.3, ADR-030); no tag carries a user, an organization, a role, a
subject or a path. The outcomes are decisions, not requests: a request that the permission
interceptor refuses was counted `authenticated` first, so it counts under both.

| Meter (Micrometer name) | Prometheus name | Type | Tags (bounded values) | Emitted where | Use |
|---|---|---|---|---|---|
| `hookrelay.console.requests` | `hookrelay_console_requests_total` | counter | `outcome` = `authenticated`, `unauthenticated`, `email_unverified`, `forbidden`, `not_found`, `rate_limited` | `ConsoleAuthenticationEntryPoint` (401: missing, rejected or unusable bearer token), `ConsoleUserInterceptor` (401 for a deactivated or deleted user; 403 for an unverified email on a verified-only route; otherwise `authenticated`), `ConsolePermissionInterceptor` (step A.3: `not_found` when the path's organization or project matches no membership of the user, `forbidden` when the member's role lacks the route's permission; the role checks repeated inside a mutation's transaction are not counted), `ConsoleUserInterceptor` and `ConsoleActionLimiter` (step A.8: `rate_limited` for a 429, either the user's request window, counted instead of `authenticated`, or a limited action's quota, counted after it) | token forgery or replay attempts, a misconfigured BFF, sign-up without email verification, ID guessing across tenants (`not_found`), role-escalation attempts (`forbidden`), a dashboard loop, a script or invitation-token guessing (`rate_limited`, [auth-failure-spike.md](runbooks/auth-failure-spike.md)); alert `HookRelayConsoleAuthFailureSpike` on the share of `unauthenticated` |
| `hookrelay.console.jwks_fetch_failures` | `hookrelay_console_jwks_fetch_failures_total` | counter | none | `ConsoleJwtDecoderFactory`'s JWKS retriever: a failed request for the realm's signing keys (connection, timeout, non-2xx status, more than 64 KiB) | Keycloak unreachable from the backend; the last good key set serves for at most `hookrelay.console.oidc.jwks-outage-tolerance`; alert `HookRelayConsoleJwksFetchFailing` ([runbooks/keycloak-outage.md](runbooks/keycloak-outage.md)) |
| `hookrelay.console.jwks_unknown_kid_wait_expiries` | `hookrelay_console_jwks_unknown_kid_wait_expiries_total` | counter | none | `BoundedUnknownKidJwkSource` (finding R9.1-D3): a console request whose token names a `kid` the cached key set lacks, refused because the shared JWKS refetch did not answer within `hookrelay.console.oidc.jwks-unknown-kid-wait` (100 ms); the refetch carries on | a slow Keycloak JWKS endpoint, or an unknown-`kid` flood during one; with `hookrelay_console_jwks_fetch_failures_total` it separates a slow endpoint (expiries, fetches succeed later) from an unreachable one ([runbooks/keycloak-outage.md](runbooks/keycloak-outage.md)); no alert |
| `hookrelay.console.keycloak_admin_requests` | `hookrelay_console_keycloak_admin_requests_total` | counter | `outcome` = `success`, `not_found`, `failure` | `KeycloakAdminClient` (step A.7, ADR-032): one per Keycloak Admin REST API request of account deletion or of the live claim lookup, after its one token refresh; `not_found` is Keycloak's `404` (no such user, which a deletion counts as deleted); `failure` is a connection failure, a timeout, another status, an unusable answer or an unconfigured client | Keycloak admin API unreachable or misconfigured (credentials, roles): deletions stay `DELETION_PENDING` while `failure` grows |
| `hookrelay.console.offboarding_stuck` | `hookrelay_console_offboarding_stuck_total` | counter | none | `UserOffboardingJob` (step A.7): a deletion pending seven days or more after its request whose retry failed again, at most once per day per user, with an ERROR line naming the user ID | stuck offboarding: alert `HookRelayConsoleOffboardingStuck` ([runbooks/keycloak-operations.md](runbooks/keycloak-operations.md), "Stuck offboarding") |

### Outbox

| Meter (Micrometer name) | Prometheus name | Type | Tags (bounded values) | Emitted where | Use |
|---|---|---|---|---|---|
| `hookrelay.outbox.backlog` | `hookrelay_outbox_backlog` | gauge | `status` = `PENDING`, `IN_FLIGHT` | `OutboxPublisher` backlog sample (R5.1a), saturating above 100,000, NaN before a sample | backlog depth |
| `hookrelay.outbox.backlog.delayed` | `hookrelay_outbox_backlog_delayed` | gauge | none | same sample; `PENDING` rows that are not due yet (`available_at` in the future), saturating above 100,000, NaN before a sample; part of `hookrelay.outbox.backlog{status=PENDING}`, a separate meter so that `sum(hookrelay_outbox_backlog)` is unchanged (R9.2-GD2-DRAIN) | how much of a backlog waits out a publish backoff rather than for throughput: after a broker outage, `hookrelay_outbox_backlog{status="PENDING"} - ignoring(status) hookrelay_outbox_backlog_delayed` is what the publisher can send now (meaningless while either value is saturated at 100,001) |
| `hookrelay.outbox.oldest_unpublished_age_seconds` | `hookrelay_outbox_oldest_unpublished_age_seconds` | gauge | none | same sample; seconds since the oldest unpublished row was created (R5.4b, finding F4) | publish lag alert; grows during a broker outage |
| `hookrelay.outbox.published` | `hookrelay_outbox_published_total` | counter | none | `OutboxPublisher`, rows confirmed by the broker and marked published | publish throughput |
| `hookrelay.outbox.publish_failures` | `hookrelay_outbox_publish_failures_total` | counter | `reason` = `negative_confirm`, `unroutable_return`, `confirm_timeout`, `send_failed`, `lease_lost` | `OutboxPublisher`, every row that is not published (audit L-07); a confirmed row the owner-fenced mark did not update, and a failed row whose release updates no row (another owner holds it, PR #32 M10), count `lease_lost`, the latter in addition to its broker reason | publish failure ratio by cause |
| `hookrelay.outbox.batch` | `hookrelay_outbox_batch_seconds` | timer | none | `OutboxPublisher`, send, confirm wait and mark of one batch | broker latency |

### Fan-out

| Meter (Micrometer name) | Prometheus name | Type | Tags (bounded values) | Emitted where | Use |
|---|---|---|---|---|---|
| `hookrelay.fanout.messages` | `hookrelay_fanout_messages_total` | counter | `outcome` = `created`, `duplicate`, `rejected`, `transient_failure`, `acknowledgement_failure`, `contention_requeued`, `rejection_record_failure`, `requeue_count_evicted` | `FanoutConsumer`, every outcome registered at 0 at startup; `duplicate` includes a late redelivery for a purged outbox row (PR #32); `acknowledgement_failure` is an acknowledgement, requeue or reject that did not reach the broker (a closed channel or connection, logged once at WARN with a bounded reason; the broker redelivers the message, and after a committed fan-out the redelivery counts as `duplicate`, R9.2-D9); `requeue_count_evicted` when the per-instance requeue tracking (10,000 message IDs) forgets its oldest entry | fan-out rate and failures |
| `hookrelay.fanout.rejections` | `hookrelay_fanout_rejections_total` | counter | `reason` = `MALFORMED`, `TOO_LARGE`, `UNKNOWN_IDENTITY`, `METADATA_MISMATCH`, `HISTORICAL_EVENT`, `UNSUPPORTED_SCHEMA_VERSION`, `INVARIANT_FAILURE`, `CONTENTION_EXHAUSTED` | `FanoutConsumer.reject`, after the durable `fanout_rejections` record (R5.5, audit M-18); the reason of every `outcome=rejected` | rejected notifications, alert on any increase |
| `hookrelay.fanout.paused` | `hookrelay_fanout_paused` | gauge 0/1 | none | `FanoutConsumer`, 1 while the listener container is paused after an infrastructure failure | consumer paused alert |
| `hookrelay.fanout.recipients` | `hookrelay_fanout_recipients` (`_count`, `_sum`, `_max`) | distribution summary | none | `EventFanoutService.process`, after a fan-out committed | fan-out size |

### Scheduled loops

| Meter (Micrometer name) | Prometheus name | Type | Tags (bounded values) | Emitted where | Use |
|---|---|---|---|---|---|
| `hookrelay.scheduler.loop.duration` | `hookrelay_scheduler_loop_duration_seconds` | timer | `loop` = `outbox`, `dispatch`, `lease_recovery`, `horizon_expiry`, `email` | around each loop's tick: `OutboxPublisher.scheduledPublish` (one round), `DeliveryDispatcher.pollAndDispatch` (the claim of a dispatch round, not the bounded wait before it), `recoverExpiredLeases` (with endpoint reconciliation and the deleted-endpoint sweep), `expireHorizon`, `EmailDispatchJob.tick` (a held tick counts as a successful one, [EMAIL_PLAN.md](EMAIL_PLAN.md) Section 7.2) | loop starvation (audit H-03) |
| `hookrelay.scheduler.loop.failures` | `hookrelay_scheduler_loop_failures_total` | counter | `loop` | same; a tick that hit a failure, whether it was logged and absorbed (a failed claim or housekeeping batch) or propagated (an outbox round) | loop exceptions |
| `hookrelay.scheduler.loop.last_success` | `hookrelay_scheduler_loop_last_success_seconds` | gauge (epoch seconds) | `loop` | same; the end of the last tick without a failure, 0 before the first | stalled loop alert |

The retention job (`RetentionJob.scheduledRun`, the fifth loop) is not part of these meters: its
own `hookrelay.retention.run` timer already measures each run, and a stalled retention job shows
as a run count that stops increasing. Neither is the offboarding job of a console-enabled
instance (`UserOffboardingJob.scheduledRun`, the sixth loop, step A.7): it runs every five minutes
and usually finds nothing; its INFO summary per non-empty run, `hookrelay.console.keycloak_admin_requests`
and `hookrelay.console.offboarding_stuck` show its progress.

### Dispatch and delivery

| Meter (Micrometer name) | Prometheus name | Type | Tags (bounded values) | Emitted where | Use |
|---|---|---|---|---|---|
| `hookrelay.dispatcher.claimed` | `hookrelay_dispatcher_claimed_total` | counter | none | `DeliveryDispatcher`, deliveries claimed, after the claim committed | dispatch throughput |
| `hookrelay.dispatcher.rejections` | `hookrelay_dispatcher_rejections_total` | counter | `reason` = `WORKER_SATURATED` | `DeliveryDispatcher`, a claim the worker pool refused and handed back (impossible by construction, decision D-01) | invariant breach |
| `hookrelay.delivery.attempts` | `hookrelay_delivery_attempts_total` | counter | `outcome` = an `AttemptOutcome` (`SUCCEEDED`, `RETRYABLE_FAILURE`, `PERMANENT_FAILURE`); `status_class` = `1xx` to `5xx` or `none`; `error_code` = a code of the vocabulary below, `other` or `none` | `DeliveryWorker.process`, every attempt sent, recorded after its finish transaction, also when finishing it failed | success and failure rates by cause |
| `hookrelay.delivery.claim_to_start` | `hookrelay_delivery_claim_to_start_seconds` (with `_bucket`) | timer, SLO buckets 10 ms, 25 ms, 50 ms, 100 ms, 250 ms, 1 s, 5 s | none | `DeliveryWorker.process`, once per started attempt: from the commit of the dispatcher's claim to the commit of the attempt's start (worker queue, preflight reads, signing, the start transaction); a claim handed back, released in preflight or fenced records nothing, so the slowest preparations are in `hookrelay.delivery.lease_budget_exhausted` instead (R9.2-GD2-ISOLATION) | fleet-wide, all endpoints together (no endpoint tag): the dispatch part of a lane cycle (one attempt in flight per endpoint, D-02). With `hookrelay.delivery.attempt.duration` it accounts for one endpoint's cycle only on a single-endpoint workload (a benchmark); the finish transaction and the wait for the next claim are not measured. `histogram_quantile(0.99, sum by (le) (rate(hookrelay_delivery_claim_to_start_seconds_bucket[5m])))` |
| `hookrelay.delivery.attempt.duration` | `hookrelay_delivery_attempt_duration_seconds` (with `_bucket`) | timer, percentile histogram and SLO buckets 250 ms, 1 s, 3 s, 5 s, 10 s | `outcome` | `DeliveryWorker.process`, the attempt's `durationMs` (time to response headers or to the failure) | attempt latency p95 |
| `hookrelay.delivery.terminal` | `hookrelay_delivery_terminal_total` | counter | `status` = `DELIVERED`, `DEAD_LETTERED`, `CANCELLED`; `reason` = the normalised `last_error_code`, `none` for `DELIVERED` | `DeliveryWorker` after the finish or preflight release that made the delivery terminal; `DeliveryDispatcher` after each housekeeping batch committed (lease-recovery and horizon-expiry dead letters by reason, deleted-endpoint sweep cancellations) | dead-letter growth by reason, expiry reasons |
| `hookrelay.delivery.retries` | `hookrelay_delivery_retries_total` | counter | `error_code` | `DeliveryWorker`, an attempt after which the delivery is `RETRY_SCHEDULED` | retry volume |
| `hookrelay.delivery.fenced` | `hookrelay_delivery_fenced_total` | counter | `operation` = `start_attempt`, `finish_attempt`, `release_preflight` | `DeliveryWorker`, a transition the store refused (a stale lease, or a fence such as a disabled endpoint or a passed deadline at start) | stale-lease signal, duplicate-send risk |
| `hookrelay.delivery.leases.recovered` | `hookrelay_delivery_leases_recovered_total` | counter | none | `DeliveryDispatcher` lease-recovery loop, after each batch committed | crash and deadline storms |
| `hookrelay.delivery.preflight_failures` | `hookrelay_delivery_preflight_failures_total` | counter | `reason` = `SIGNING_UNAVAILABLE`, `FANOUT_BODY_MISSING`, `PREFLIGHT_FAILED` | `DeliveryWorker` preflight (remediation step R1.5) | signing and body problems |
| `hookrelay.delivery.lease_budget_exhausted` | `hookrelay_delivery_lease_budget_exhausted_total` | counter | none | `DeliveryWorker`, a claim handed back because too little of its lease was left (PR #26) | slow preparation, database or pool pressure |

An endpoint deletion's own cancellations (inside the deletion request's transaction, ADR-019) are
not counted in `hookrelay.delivery.terminal`; the deleted-endpoint sweep's are.

### Delivery queue (sampled)

`DeliveryQueueMetricsSampler` runs on instances with the dispatcher enabled, on its own daemon
thread `metrics-sampler`, every `hookrelay.metrics.sampler.interval` (30 s). Each sample is one
read-only statement (`DeliveryStore.QUEUE_STATISTICS`) under a 2 s statement timeout. Its
sub-selects read partial indexes of `deliveries`: the queued and in-progress counts the indexes of
the claim and of lease recovery, the due count and age one probe of `idx_deliveries_endpoint_due`
per enabled endpoint (the claim's access path), the dead-letter count and age
`idx_deliveries_dead_lettered` (V24). Times are the database's `statement_timestamp()`. A scrape
never runs SQL. The values are fleet-wide, so
every dispatching instance reports the same numbers: aggregate them with `max`. Counts saturate
above 100,000. Gauges are NaN before the first sample and keep their last values when a sample
fails.

| Meter (Micrometer name) | Prometheus name | Type | Tags | Meaning | Use |
|---|---|---|---|---|---|
| `hookrelay.delivery.queued` | `hookrelay_delivery_queued` | gauge | none | `PENDING` and `RETRY_SCHEDULED` deliveries | queue depth |
| `hookrelay.delivery.due` | `hookrelay_delivery_due` | gauge | none | queued deliveries of enabled, undeleted endpoints whose next attempt is due | dispatch backlog |
| `hookrelay.delivery.in_progress` | `hookrelay_delivery_in_progress` | gauge | none | `IN_PROGRESS` deliveries | work in flight |
| `hookrelay.delivery.dead_lettered` | `hookrelay_delivery_dead_lettered` | gauge | none | `DEAD_LETTERED` deliveries | dead-letter queue size |
| `hookrelay.delivery.due.oldest.age.seconds` | `hookrelay_delivery_due_oldest_age_seconds` | gauge | none | seconds the oldest due delivery of an active endpoint has been due, 0 when none is | dispatch lag alert |
| `hookrelay.delivery.dead_lettered.oldest.age.seconds` | `hookrelay_delivery_dead_lettered_oldest_age_seconds` | gauge | none | seconds since the oldest dead letter became terminal, 0 when there is none | dead-letter age |
| `hookrelay.metrics.sampler.failures` | `hookrelay_metrics_sampler_failures_total` | counter | none | samples that failed (database unavailable, statement or pool timeout) | observability self-check |
| `hookrelay.metrics.sampler.last_success` | `hookrelay_metrics_sampler_last_success_seconds` | gauge (epoch seconds) | none | database time of the last successful sample | stale queue gauges |

A disabled endpoint's queued deliveries wait for horizon expiry by design (ADR-019), so they count
in `queued` but not in `due` or its age.

### Broker and retention

| Meter (Micrometer name) | Prometheus name | Type | Tags (bounded values) | Emitted where | Use |
|---|---|---|---|---|---|
| `hookrelay.broker.connected` | `hookrelay_broker_connected` | gauge 0/1 | none | `BrokerConnectionMetrics`, a `ConnectionListener` on the `CachingConnectionFactory`: 1 while the shared RabbitMQ connection is open | broker outage alert (with `rabbitmq_connections` and the outbox gauges; audit M-02) |
| `hookrelay.retention.deleted` | `hookrelay_retention_deleted_total` | counter | `table` = one of the 16 retention tables (`organization_audit_events` from step A.3, rule R8; `organization_invitations` from step A.4, rule R9; `console_request_limits` and `console_action_limits` from step A.8, rule R10) | `RetentionJob` (remediation step R5.2) | retention throughput |
| `hookrelay.retention.blocked` | `hookrelay_retention_blocked_total` | counter | `reason` = `active_deliveries`, `unpublished_outbox`, `missing_fanout`, `young_replay_audit` | `RetentionJob`, rows past their age that were kept, counted once per run | purge blocked alert |
| `hookrelay.retention.run` | `hookrelay_retention_run_seconds` | timer | none | `RetentionJob`, one run | retention health |

### Transactional email

The backend's email outbox and dispatch loop ([EMAIL_PLAN.md](EMAIL_PLAN.md) Sections 7 and 13,
decision D-E21); the names are stable because the monitoring stack scrapes them (requirement R9).
The lifecycle counter exists in every instance; the other meters only on an instance with
`hookrelay.notification.email.enabled=true`. No tag carries an address, an identifier or free
text.

| Meter | Prometheus name | Type | Tags | Recorded by | Use |
|---|---|---|---|---|---|
| `hookrelay.email.messages` | `hookrelay_email_messages_total` | counter | `kind` = an email kind in lower case (`invitation`, `invitation_reminder`, `member_joined`, `member_role_changed`, `member_removed`, `member_left`, `organization_deactivated`, `api_key_created`, `api_key_revoked`, `endpoint_signing_secret_rotated`, `account_deletion_requested`); `outcome` = `enqueued`, `sent`, `retried`, `failed`, `cancelled`, `suppressed`, `enqueue_failed`; `reason` = a cancel reason (`email_disabled`, `invitation_closed`, `token_replaced`, `organization_deactivated`, `recipient_ineligible`, `recipient_deleted`, `recipient_limit`), a failure reason (`provider_rejected`, `provider_idempotency_conflict`, `max_attempts`, `expired`, `content_unavailable`), the suppression reason `security_cap` (a security notification over the organization's hourly cap, counted once per recipient, `docs/EMAIL_PLAN.md` Section 15), `provider_id_missing` (an accepted message whose answer carried no provider ID: still `sent`, never retried), or `none` | `EmailNotificationService` after the enqueueing transaction committed (`enqueued`, `cancelled`), or at once for `enqueue_failed` (a best-effort notification that could not be queued); `EmailDispatchJob` after each recorded outcome, recovery and expiry | email volume by kind, failures and cancellations by cause |
| `hookrelay.email.provider.requests` | `hookrelay_email_provider_requests_total` | counter | `outcome` = `accepted`, `rate_limited`, `quota_exceeded`, `auth_failure`, `rejected`, `idempotency_conflict`, `concurrent_request`, `server_error` (5xx and 3xx answers), `connection_error` (connection and TLS failures), `timeout` (timeouts, the total deadline and 408), each registered at 0 | `EmailDispatchJob`, one per provider request | provider health; alerts `HookRelayEmailProviderAuthFailing`, `HookRelayEmailProviderUnavailable` |
| `hookrelay.email.provider.duration` | `hookrelay_email_provider_duration_seconds` | timer | none | `EmailDispatchJob`, one per provider request | provider latency |
| `hookrelay.email.queue.depth` | `hookrelay_email_queue_depth` | gauge (sampled) | `status` = `pending` (due rows only: a reminder scheduled for later is not counted until due), `retry_scheduled`, `sending`; saturating at 100,000; NaN before a sample | `EmailDispatchJob`, at the end of a tick at most every 30 s | queue growth alert `HookRelayEmailQueueGrowth`; `retry_scheduled` also in `HookRelayEmailProviderUnavailable` |
| `hookrelay.email.queue.oldest_due_age_seconds` | `hookrelay_email_queue_oldest_due_age_seconds` | gauge (sampled) | none | same sample: seconds since the oldest due waiting message became due, 0 when none is (a message waiting for its next retry is not due) | queue-age alerts `HookRelayEmailQueueAgeWarning` (above 900 s) and `HookRelayEmailQueueAgeCritical` (above 3600 s), each for 10m |
| `hookrelay.email.hold` | `hookrelay_email_hold` | gauge 0/1 | `reason` = `auth`, `quota` | `EmailDispatchJob`: 1 while this instance pauses after a provider authentication failure, or holds for an exhausted provider quota | alerts `HookRelayEmailProviderAuthFailing`, `HookRelayEmailQuotaOrBudgetExhausted` |
| `hookrelay.email.budget.daily_remaining` | `hookrelay_email_budget_daily_remaining` | gauge (sampled) | none | the environment's budget left in the current UTC day ([EMAIL_PLAN.md](EMAIL_PLAN.md) Section 7.5); not registered while `budget.daily-limit` is 0 | alert `HookRelayEmailQuotaOrBudgetExhausted` |
| `hookrelay.email.budget.monthly_remaining` | `hookrelay_email_budget_monthly_remaining` | gauge (sampled) | none | the same for the rolling 31-day window; not registered while `budget.monthly-limit` is 0 | same |
| `hookrelay.email.fenced` | `hookrelay_email_fenced_total` | counter | none | `EmailDispatchJob`: an outcome dropped because the message's lease was lost (another instance recovered it) | duplicate-send risk |

### Runtime meters bound by Spring Boot and Micrometer

| Meters | Source | Tags | Use |
|---|---|---|---|
| `executor.active`, `executor.pool.size`, `executor.pool.core`, `executor.pool.max`, `executor.queued`, `executor.queue.remaining`, `executor.completed` (`executor_active_threads`, ...) | `ExecutorServiceMetrics` on the delivery worker pool, a `MeterBinder` bean in `DeliveryDispatcherConfiguration` (Spring Boot binds only its own task executors) | `name` = `delivery-worker` | worker saturation |
| `httpcomponents.httpclient.pool.total.max`, `.total.connections`, `.total.pending`, `.route.max.default` | `SsrfSafeWebhookTransport` is a `MeterBinder` for its connection pool and registers these gauges itself, under the names of Micrometer's `PoolingHttpClientConnectionManagerMetricsBinder`, which Micrometer 1.17 deprecated with the rest of its Apache HttpClient 5 instrumentation | `httpclient` = `webhook`; `state` = `available`, `leased` | transport pool exhaustion |
| `hikaricp.connections.*` | Spring Boot (HikariCP 7) | `pool` | connection pool pressure (audit M-32) |
| `tomcat.*` | Spring Boot, with `server.tomcat.mbeanregistry.enabled: true` | `name` | request thread saturation |
| `http.server.requests` (with a percentile histogram) | Spring Boot | `method`, `uri` (templated; `UNKNOWN` or `NOT_FOUND` for unmatched paths, at most 100 values), `status`, `outcome`, `exception` | latency, 5xx ratio |
| `jvm.*`, `process.*`, `system.*`, `logback.events` | Spring Boot | Boot-defined | memory, GC, CPU, error-log rate |
| `rabbitmq.*` | Spring Boot's `MicrometerMetricsCollector` on the RabbitMQ client | `name` | connections, channels, published, acknowledged, rejected |

## Reconciliation with the master plan catalogue

The master plan's section D.2 catalogue named some meters before remediation steps R5.1 to R5.5
emitted them. The emitted names stay where they already carry the same fact, so no fact is
emitted twice and no consumer (R5.4's benchmarks, R6.3's alerts) sees a rename:

| Planned (D.2) | Emitted | Why |
|---|---|---|
| `hookrelay.outbox.oldest.age.seconds` | `hookrelay.outbox.oldest_unpublished_age_seconds` | renamed by the maintainer's decision of 2026-12-02 when its meaning changed (age from `created_at` of the oldest unpublished row, R5.4b) |
| `hookrelay.outbox.backlog` (no tags) | `hookrelay.outbox.backlog{status}` | the two statuses are separate facts; their sum is the plan's value |
| `hookrelay.outbox.publish{outcome=confirmed}` | `hookrelay.outbox.published` | the same fact (R5.1a) |
| `hookrelay.outbox.publish{outcome=nack, returned, confirm_timeout, lease_lost, broker_error}` | `hookrelay.outbox.publish_failures{reason=negative_confirm, unroutable_return, confirm_timeout, lease_lost, send_failed}` | the same facts with R5.1a's reason codes, which are also stored in `outbox_messages.last_error` |
| `hookrelay.fanout.messages{outcome, reason}` | `hookrelay.fanout.messages{outcome}` and `hookrelay.fanout.rejections{reason}` | the reason of a rejection is already counted by R5.5's rejection counter; a `reason` tag on the messages counter would emit each rejection reason twice |
| `hookrelay.fanout.contention{outcome=requeued, exhausted}` | `hookrelay.fanout.messages{outcome=contention_requeued}` and `hookrelay.fanout.rejections{reason=CONTENTION_EXHAUSTED}` | the same facts as R5.5 emits them |
| `hookrelay.scheduler.loop.last_success` | the same name, rendered `hookrelay_scheduler_loop_last_success_seconds` | declared with base unit seconds, as Prometheus names timestamps |
| (not planned) | `hookrelay.outbox.batch`, `hookrelay.retention.*`, `hookrelay.auth.last_used_write_failures`, `hookrelay.delivery.preflight_failures`, `hookrelay.delivery.lease_budget_exhausted` | emitted by R5.1a, R5.2, R5.3, R1.5 and PR #26; catalogued unchanged |

## Tag policy

- A `hookrelay.*` meter carries only these tag keys: `outcome`, `status_class`, `error_code`,
  `reason`, `loop`, `status`, `operation`, `table`, `kind` (the email kind of
  `hookrelay.email.messages`, 11 values), and the common `application`.
- Every value comes from a closed set: an enum constant, a fixed code, or the output of
  `HookRelayMeters.statusClass` (`1xx` to `5xx`, `none`) or `HookRelayMeters.errorCode` (a code of
  the vocabulary, `other` for anything else, `none` for no code).
- Never a tenant, project, organization, endpoint, event, delivery or attempt identifier, a URL, a
  host, an API key, an exception message or any customer-provided string (AGENTS.md 7.5 and 14).
  Per-tenant views come from SQL and the delivery read API (remediation step R7.1, ADR-023).
- Backstops: `MetricsConfiguration` adds, for every catalogue meter, Micrometer's
  `maximumAllowableTags` filters that let at most 64 `error_code`, 32 `reason` and 8 `status_class`
  values through and deny the meter of any further value, logging one WARN per meter and key (never
  the value). The bounds apply per meter name: the `reason` vocabularies of all meters together
  exceed 32, each meter's own does not.
- `http.server.requests` keeps Spring Boot's templated `uri` tag; it is not a `hookrelay.*` meter.
- The delivery read API (remediation step R7.1, ADR-023) adds no `hookrelay.*` meter. Its six
  `GET` routes are counted, timed and split by status by `http.server.requests` under their
  templated `uri` values (`/v1/deliveries`, `/v1/deliveries/{deliveryId}`,
  `/v1/deliveries/{deliveryId}/attempts`, `/v1/deliveries/{deliveryId}/cycles`,
  `/v1/events/{eventId}`, `/v1/events/{eventId}/deliveries`), six of the at most 100 values, never
  an id. A per-filter or per-cursor meter would add nothing an operator acts on, and the 400s for
  invalid cursors are visible there as `status=400`.

### Error-code vocabulary

The values of `error_code` on `hookrelay.delivery.attempts` and `hookrelay.delivery.retries`, and
of `reason` on `hookrelay.delivery.terminal` (ruling X-04):

| Group | Codes |
|---|---|
| Transport (R1.2, R2.2, R3.1) | `TRANSPORT_FAILURE`, `TLS_FAILURE`, `SSRF_REJECTED`, `TIMEOUT`, `DNS_FAILURE`, `DNS_TIMEOUT`, `DNS_INTERRUPTED`, `DNS_CAPACITY_UNAVAILABLE`, `RESPONSE_READ_FAILED`, `TOTAL_DEADLINE_EXCEEDED` |
| HTTP responses (R1.2) | `HTTP_3XX`, `HTTP_4XX`, `HTTP_408`, `HTTP_429`, `HTTP_5XX` |
| Preflight (R1.5) | `SIGNING_UNAVAILABLE`, `FANOUT_BODY_MISSING`, `PREFLIGHT_FAILED` |
| Delivery engine (R3.1, R3.3, R4.1, PR #26) | `RETRY_EXHAUSTED`, `RETRY_HORIZON_EXPIRED`, `LEASE_EXPIRED`, `LEASE_BUDGET_EXHAUSTED`, `ENDPOINT_DISABLED_HORIZON_EXPIRED`, `ENDPOINT_DELETED`, `WORKER_SATURATED` |
| Fan-out (pre-existing) | `INVARIANT_FAILURE`, `FANOUT_CONTAINER_FAILURE` |

Any other code is reported as `other`; a missing code as `none`.

## How to add a meter

1. Decide what fact it records and check that no meter in this catalogue records it already. A
   new dimension of an existing fact is a tag on the existing meter, not a second meter.
2. Add the name as a constant to `HookRelayMeters` and to `HookRelayMeters.METER_NAMES`. Use the
   `hookrelay.<area>.<thing>` form; counters name what they count (no `_total`), timers what they
   time (no unit); a gauge of a time declares its base unit or ends in `_seconds`.
3. Use only the tag keys of the tag policy, with values from a closed set: an enum, a fixed code,
   or a `HookRelayMeters` normaliser. A new error code goes into `HookRelayMeters.ERROR_CODES` and
   the vocabulary table above in the same change.
4. Register it with constructor-injected `MeterRegistry` (no static registry). Pre-register
   counters whose tag values are known, so they read 0 before the first event.
5. Record after the store call returns, outside its database transaction, and never on a lease
   or fencing path in a way that can throw: in-memory meter updates only. A gauge reads an
   in-memory value; it never runs SQL when scraped (sample on a bounded schedule instead, as
   `DeliveryQueueMetricsSampler` does).
6. Add a row to the catalogue above and a test that asserts the meter, with its tags, after the
   behaviour it measures.

## Logs

Console logs are Spring Boot's built-in Elastic Common Schema (ECS 8.11) format, one JSON object
per line, without any extra dependency or `logback-spring.xml` (remediation step R6.2, decision
D-11):

| Setting | Default | Meaning |
|---|---|---|
| `logging.structured.format.console` (`LOGGING_STRUCTURED_FORMAT_CONSOLE`) | `ecs` | The console format. An empty value prints Spring Boot's human-readable pattern instead; the `local` profile (Compose, IDE runs) sets it empty. Never empty in production (R8.1 enforces it). |
| `logging.structured.ecs.service.name` | `hookrelay-api` | `service.name` |
| `logging.structured.ecs.service.environment` (`HOOKRELAY_ENVIRONMENT`) | `local` | `service.environment`: the deployment (`local`, `staging`, `production`) |
| `logging.structured.ecs.service.node-name` | `${HOSTNAME}` | `service.node.name`: the container's hostname. Outside a container `HOSTNAME` is usually unset and Boot omits `node` (since 4.1.3; earlier versions wrote an empty `node` object) |
| `logging.structured.json.stacktrace.max-length`, `.root` | `8192`, `last` | `error.stack_trace` is cut after 8,192 characters and prints the root cause last |

`service.version` is the jar manifest's `Implementation-Version` (Spring Boot's
`spring.application.version`); it is absent when the application runs from classes, as in tests.

A line looks like this (an accepted event, captured by `StructuredLoggingIntegrationTest`; wrapped here, without the empty `node` object that Boot wrote before 4.1.3):

```json
{"@timestamp":"2026-12-02T17:30:26.034146Z","log":{"level":"INFO",
 "logger":"com.hookrelay.event.application.EventIngestionService"},
 "process":{"pid":79633,"thread":{"name":"http-nio-auto-5-exec-5"}},
 "service":{"name":"hookrelay-api","environment":"local"},"message":"Event accepted",
 "projectId":"489c39d4-ff28-47ca-adfb-14caae6e4d09","requestId":"test-req-001",
 "eventId":"fb920752-591d-4736-9092-7938c7152ab9","duplicate":false,"payloadBytes":14,
 "ecs":{"version":"8.11"}}
```

Fields: `@timestamp`, `log.level`, `log.logger`, `process.pid`, `process.thread.name`, `service.*`,
`message`, `error.type`, `error.message` and `error.stack_trace` (when a line carries an
exception), `ecs.version`, then every MDC entry and every SLF4J key-value pair of the line as a
top-level field. Messages are fixed texts; the variable facts of the new lines are key-value pairs,
so a log pipeline can filter on them without parsing.

### Correlation identifiers (MDC)

| Key | Set on | Set by | Value |
|---|---|---|---|
| `requestId` | every request thread, for the whole request | `RequestIdFilter` | the client's `X-Request-Id` when it matches `[A-Za-z0-9._:-]{1,64}`, otherwise a random UUID; echoed in the `X-Request-Id` response header of every answer, including the 400, 401, 413, 429 and 503 problems of the admission filters |
| `projectId` | request threads after authentication; worker, fan-out | `ApiKeyAuthenticationFilter`, `DeliveryDispatcher`, `FanoutConsumer` | UUID |
| `eventId` | worker, fan-out | `DeliveryDispatcher`, `FanoutConsumer` | UUID |
| `deliveryId`, `endpointId` | worker | `DeliveryDispatcher` (each task submitted to the worker pool) | UUID |
| `attempt`, `cycle` | worker, once the attempt started | `DeliveryWorker` | integers: lifetime attempt number, cycle number |
| `outboxId` | publisher (each failed row), fan-out | `OutboxPublisher`, `FanoutConsumer` | UUID |
| `loop` | scheduler and sampler threads | each loop body | `outbox`, `dispatch`, `lease_recovery`, `horizon_expiry`, `retention`, `offboarding`, `metrics_sampler`, `email` |
| `emailMessageId` | the email dispatch loop, per message | `EmailDispatchJob` | UUID of the `email_messages` row (with the enqueueing request's `requestId`, when it had one) |

The keys are set through `com.hookrelay.common.logging.LogContext`, which restores exactly the
keys it set when it closes. Pooled threads clear the whole MDC when a task ends: each delivery
worker task and each fan-out message ends with `MDC.clear()`, so no identifier of one task
appears on a line of the next (`DeliveryWorkerIntegrationTest` proves it on the same thread). On
request threads `RequestIdFilter` and `ApiKeyAuthenticationFilter` remove their keys in `finally`.
For a fan-out notification that is rejected, the identifiers are the ones it claims, not verified
ones. Only UUIDs, integers, enum names and the fixed loop names go into the MDC.

### Lines added by R6.2

| Level | Message | Key-value pairs | Where |
|---|---|---|---|
| INFO | `Event accepted` | `eventId`, `duplicate`, `payloadBytes` | `EventIngestionService`, after the commit |
| INFO | `Idempotency conflict` | `eventId` (of the stored event), `payloadBytes` | `EventIngestionService`, before the 409 |
| INFO | `Delivery attempt finished` | `outcome`, `httpStatus`, `durationMs`, `errorCode`, `status` (after the transition), `nextAttemptAt` | `DeliveryWorker`, after the result is stored |
| WARN | `Attempt start rejected; lease no longer owned or the delivery no longer allows an attempt (...)` | none | `DeliveryWorker`, `startAttempt` started nothing |
| WARN | `Attempt result rejected by fencing; remote call may have succeeded` | `outcome`, `httpStatus`, `errorCode` | `DeliveryWorker`, `finishAttempt` was fenced |
| WARN | `Destination rejected by SSRF policy` | `errorCode=SSRF_REJECTED`, `addressClass`: `unspecified`, `loopback`, `link_local` (including 169.254.169.254), `multicast`, `private` or `reserved` for a rejected IP-literal host or DNS answer (IPv4-mapped IPv6 literals are `reserved`); `url_policy` for a scheme, port, credential, fragment or host-name rule | `SsrfSafeWebhookTransport` at delivery time, only for failures classified `SSRF_REJECTED`: a DNS failure is a retryable `DNS_*` error and is not logged as an SSRF rejection |
| INFO | `Housekeeping batch committed` | `job`, `rows`, `deadLettered` (reason counts) | `DeliveryDispatcher`, each non-empty housekeeping batch |
| DEBUG | `Delivery claim` | `claimed`, `freeSlots` | `DeliveryDispatcher`, each claim |
| DEBUG | `Outbox message confirmed` | `outboxId` | `OutboxPublisher`, each confirmed row |

The outbox publisher's failure WARN keeps its throttle (one WARN per reason per minute, the rest
at DEBUG, remediation step R5.4b) and now carries `outboxId` in the MDC and, for a failed send, the
exception as `error.*`. Volume: one INFO line per accepted event and one per attempt;
`logging.level.com.hookrelay.event=WARN` or
`logging.level.com.hookrelay.delivery.application.DeliveryWorker=WARN` silence them where that is
too much.

### Never logged

Destination URLs, host names and resolved IP addresses of endpoints, request and response bodies
(event data, webhook payloads, receiver responses), headers, API keys, signing secrets, the
signing encryption key, idempotency keys, event types and exception messages that can embed any of
them (the worker and the sampler log exception class names only). For transactional email
([EMAIL_PLAN.md](EMAIL_PLAN.md) Section 13.2): recipient addresses in any form, subjects, bodies,
links, invitation tokens, the Resend API key, the `Authorization` header and the provider's error
message text (only its `name`); the lines carry the message ID, kind, organization ID, attempt and
outcome. `StructuredLoggingIntegrationTest`
asserts that neither the API key, the endpoint's signing secret, the signing encryption key nor the
endpoint URL appears in the captured output, and the step's verification greps the main sources for
log statements that mention `destinationUrl`.

### Human-readable lines

The `local` profile sets `logging.structured.format.console` empty, so `docker compose up` and IDE
runs print Spring Boot's pattern, with the MDC entries and key-value pairs in brackets between the
thread and the logger. `logging.pattern.correlation` is used here purely as a pattern slot for
`%mdc` and `%kvp`; it carries no trace or span identifiers and no tracing is enabled (Micrometer
Tracing remains rejected, ADR-022):

```text
2026-12-02T18:00:04.165Z  INFO 1 --- [hookrelay-api] [nio-8080-exec-6] [projectId=22222222-2222-4222-8222-222222222222, requestId=057e94c9-253b-46c7-a533-9d1dfbff9f95] [eventId="b0ae77f9-963f-493b-b224-b638260124ef" duplicate="false" payloadBytes="18"] c.h.e.application.EventIngestionService  : Event accepted
```

(captured from the Compose smoke's backend container; lines without MDC entries or key-value
pairs have no brackets there.)

Set `LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs` to get JSON under the local profile too, or an empty
value to get the pattern under any other profile.

## Running the observability profile

`docker-compose.yml` has an opt-in profile `observability` with Prometheus, Alertmanager and Grafana
(remediation step R6.3, ruling X-17). `docker compose up` is unchanged; the profile adds the stack:

```bash
docker compose --profile observability up --build
```

| Service | Address (host) | Inside the Compose network | Configuration |
|---|---|---|---|
| Prometheus | http://localhost:9091 | `prometheus:9090` | `deploy/observability/prometheus/prometheus.yml`, rules `deploy/alerts/*.yml`, retention 7 days |
| Alertmanager | http://localhost:9093 | `alertmanager:9093` | `deploy/observability/alertmanager.yml` |
| Grafana | http://localhost:3000 | `grafana:3000` | `deploy/observability/grafana/provisioning`, dashboards `deploy/observability/grafana/dashboards` |

- Every port is published on `127.0.0.1` only. Prometheus uses host port 9091 so it is never
  confused with the backend's private management port 9090, which stays unpublished: Prometheus
  scrapes `backend:9090` on the Compose network. RabbitMQ's metrics port 15692 is not published
  either.
- Scrape jobs (15 s): `hookrelay-backend` (`/actuator/prometheus` on `backend:9090`), `prometheus`
  (itself), `rabbitmq` (`rabbitmq:15692`, `/metrics/detailed?family=queue_coarse_metrics`) and
  `alertmanager` (`alertmanager:9093/metrics`, Alertmanager's own counters, which
  `HookRelayAlertEmailFailing` reads; decision 47 of ADR-040).
  The `rabbitmq_prometheus` plugin is enabled by default in `rabbitmq:4.4.2-management`
  (`rabbitmq-plugins list` shows `[E*] rabbitmq_prometheus 4.4.2`), so no `enabled_plugins` file is
  mounted. The detailed endpoint renders per-queue series as `rabbitmq_detailed_queue_messages_ready`
  and `rabbitmq_detailed_queue_messages_unacked`.
- Grafana's admin login is `GRAFANA_ADMIN_USER` and `GRAFANA_ADMIN_PASSWORD` (`.env.example`;
  local-only defaults like the other credentials of the file). Sign-up, anonymous access, usage
  reporting, update checks, the news feed and plugin downloads at startup are off; the minimum
  dashboard refresh is 15 s. Dashboards are provisioned read-only (`allowUiUpdates: false`): change
  the JSON in Git.
- Alertmanager (`deploy/observability/alertmanager.yml`, remediation step R8.6) routes by the
  `severity` label: `critical` to the receiver `page`, `warning` and `info` to the receiver
  `ticket`, both generic webhooks that read their URL from a git-ignored file at send time
  (`deploy/observability/alert-secrets/`), and six inhibition rules silence the symptoms of a
  locked host, a scrape target down, a lost broker connection (the outbox and fan-out alerts, not
  dispatch lag: dispatch does not use the broker, R9.2-D5), database pool timeouts, and an email
  quota or budget hold or a refused email API key (the two email queue-age alerts); a seventh
  holds the dead man's switch's heartbeat back while alert email fails (decision 47; locally the
  receivers `heartbeat` and `heartbeat-fail` have no integration). Without
  the URL files the notification fails and Alertmanager logs it; the alerts stay visible in
  Prometheus (http://localhost:9091/alerts) and in Alertmanager. The deployment hosts take the same
  routing with email receivers instead ([Monitoring on the deployment hosts](#monitoring-on-the-deployment-hosts)).
  Gossip is off (`--cluster.listen-address=`; a single instance).
- Prometheus's lifecycle API is off (`--no-web.enable-lifecycle`; `POST /-/reload` answers 403).
  After changing a rule or the configuration run
  `docker compose --profile observability restart prometheus`.
- Rollback: the profile is opt-in, so leaving out `--profile observability` (or removing the three
  services) changes nothing for the application. The volumes `prometheus_data`,
  `alertmanager_data` and `grafana_data` hold no product data and can be dropped.
- Shared hosts: never run this profile there. The deployment hosts run their own monitoring from
  `deploy/compose.prod.yml` ([Monitoring on the deployment hosts](#monitoring-on-the-deployment-hosts)):
  internal networks, no published port, Grafana through an SSH tunnel, and host-policy rules for
  exactly its flows.

### Pinned images

Checked on 2026-12-02 against the official GitHub release pages and re-checked on 2026-12-12;
digests resolved with `docker buildx imagetools inspect` (multi-platform index digests). They are
not HookRelay artefacts, but since ADR-040 they run on every deployment host with the same digests
(`deploy/compose.prod.yml`) and are scanned on every `Verify` run by `scripts/scan-deploy-images.sh`
([dependency-review.md](dependency-review.md#monitoring-images-on-the-deployment-hosts-2026-12-12-adr-040));
`scripts/check-stack-versions.py` keeps both files in step with [stack-versions.md](stack-versions.md).

| Image | Release | Digest |
|---|---|---|
| `prom/prometheus:v3.16.0` | [v3.16.0](https://github.com/prometheus/prometheus/releases/tag/v3.16.0), 2026-11-05; v3.17.0 (2026-12-11, a minor release) is newer and not adopted yet | `sha256:e04987641b57704f408e31f6373ba4138ecf27cb4a165d24aabb6c38fddd0f06` |
| `prom/alertmanager:v0.35.1` | [v0.35.1](https://github.com/prometheus/alertmanager/releases/tag/v0.35.1), 2026-11-24; latest stable | `sha256:4e3d029e69c7f61dd53a2b31a3dc427a2b81736cffca185c0854075e07969e36` |
| `grafana/grafana:13.3.4` | [v13.3.4](https://github.com/grafana/grafana/releases/tag/v13.3.4), 2026-12-22; latest 13.3 patch, a security release (seven CVEs of 13.3.3) | `sha256:c6919b5b2ffb5faddc76c9080460a7048ae24b88978458248756841e510121b5` |

The same Prometheus and Alertmanager images supply `promtool` (3.16.0) and `amtool` (0.35.1) to CI;
`python3 scripts/verify-observability.py --print-image prometheus` prints the pinned reference.
Digest refresh is manual until remediation step R8.7 adds automated image-update pull requests.

## Monitoring on the deployment hosts

[ADR-040](architecture.md#adr-040-on-host-monitoring-in-every-environment-with-email-alerting):
Prometheus, Alertmanager and Grafana are standard services of `deploy/compose.prod.yml` on every host
(beta, staging, production), with the images and rules of the local profile. Procedures, access and
upgrade steps: [deploy/README.md, Monitoring](../deploy/README.md#monitoring-adr-040).

| Service | Networks | Reads | Configuration |
|---|---|---|---|
| Prometheus | `edge` 172.30.0.50, `data` 172.29.0.50, `obs` 172.33.0.10 | `172.30.0.20:9090/actuator/prometheus` (job `hookrelay-backend`, instance label `backend:9090`), `172.29.0.11:15692/metrics/detailed?family=queue_coarse_metrics` (job `rabbitmq`), `172.33.0.20:9093/metrics` (job `alertmanager`, instance label `alertmanager:9093`; decision 47), itself | `deploy/observability/prometheus/prometheus.prod.yml`, rules `deploy/alerts/*.yml` unchanged, external label `environment` = `HOOKRELAY_ENVIRONMENT`; 15 days or 2 GB (binary units) |
| Alertmanager | `obs` 172.33.0.20; `alert-egress` 172.34.0.20 (email mode) | alerts from Prometheus | rendered by `deploy/observability/bin/render-alertmanager.py` into `HOOKRELAY_RUNTIME_DIR/alertmanager/` from `deploy/observability/alertmanager.yml`'s routing |
| Grafana | `obs` 172.33.0.30 | Prometheus (`http://prometheus:9090`, its `obs` address) | `deploy/observability/grafana` (datasource and the three dashboards, read-only) |

- **Scrapes over the private networks.** The host policy admits exactly Prometheus to the backend's
  9090 and RabbitMQ's 15692, Prometheus to Alertmanager's 9093 (its alerts, and the scrape of
  Alertmanager's own metrics over the same flow), and Grafana to Prometheus's 9090; nothing may open
  a connection to any of the three. The targets are fixed addresses because Docker's
  resolver may answer a name with another shared network's address.
- **Routing.** The same as the local profile: the always-firing `HookRelayAlertingHeartbeat` first,
  to `heartbeat` only (`group_wait` 10 s, `group_interval` 1 m, `repeat_interval` 4 m), then
  `HookRelayAlertEmailFailing` to `heartbeat-fail` only (the same timing; decision 47), then
  `critical` to `page` (repeat 4 h), `warning` and `info` to `ticket` (24 h), grouped by
  `alertname`, with seven inhibition rules. Only the one of decision 47 targets the heartbeat: while
  `HookRelayAlertEmailFailing` fires it holds the heartbeat back, and it silences nothing else; the
  two catch-all rules exclude both alerts of the alert path. The rendered configuration copies the
  block from `route:` to `receivers:` byte for byte.
- **Receivers.** `HOOKRELAY_ALERT_RECEIVER=email` (required on the beta host and in production):
  `page` and `ticket` mail `HOOKRELAY_ALERT_SMTP_TO` through `HOOKRELAY_ALERT_SMTP_HOST` on 465 or 587.
  The provider is Resend (`smtp.resend.com:465`, user name `resend`, an API key of Alertmanager's
  own as the password; ADR-040). Port 465 renders `smtp_force_implicit_tls: true`, 587 renders
  STARTTLS with `smtp_require_tls: true`, so TLS is always required. The subject begins with
  `[HookRelay page]` or `[HookRelay ticket]`, and `send_resolved` is on. The relay password is the
  secret file `alertmanager-smtp-password` (`smtp_auth_password_file`). The sender is on the
  environment's notify domain (`alerts@notify.beta.hook-relay.dev` on the beta host,
  `alerts@notify.hook-relay.dev` in production), which `deploy.sh` enforces with the rule of Keycloak's
  SMTP sender (`check_notify_sender`): `notify.beta.<domain>` on the beta host, `notify.<domain>` in
  production and never the beta's or staging's subdomain there, `<domain>` of at least two labels. `heartbeat` is a webhook that POSTs Alertmanager's
  default message for the heartbeat alert to the URL in the secret file `alertmanager-heartbeat-url`
  (`url_file`, read at send time), never for a resolved alert. `heartbeat-fail` is the same webhook
  for `HookRelayAlertEmailFailing`, to the secret file `alertmanager-heartbeat-fail-url`: the ping
  URL with `/fail`, derived by `render-secrets.sh` (decision 47). Alertmanager's only egress is public
  addresses on the relay's one port (`HOOKRELAY_ALERT_SMTP_PORT` of `egress.conf`; optionally pinned
  with `HOOKRELAY_ALERT_SMTP_V4`), like Keycloak's, and TCP 443 to public addresses for the pings
  (`HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true`). `HOOKRELAY_ALERT_RECEIVER=private` is for
  the staging host only (`HOOKRELAY_ENVIRONMENT=staging` and an API host name exactly one label
  under `staging.hook-relay.dev`): `page`, `ticket`, `heartbeat` and `heartbeat-fail` have no
  integration, so alerts are routed and visible but sent nowhere (and, with nothing mailed,
  `HookRelayAlertEmailFailing` never fires there).
- **Dead man's switch.** `HookRelayAlertingHeartbeat` always fires and is never mailed. On the beta
  host and in production the receiver `heartbeat` pings the host's Healthchecks.io check every 4 to
  5 minutes (production: period 5 minutes, grace 10 minutes; beta: cron `*/5 4-18 * * *` UTC, grace
  10 minutes, because the beta host shuts down at 19:00 UTC), and Healthchecks.io notifies the maintainer when
  the pings stop: a host that is off, locked or cut off, or a broken path from Prometheus to
  Alertmanager to the Internet, is reported from outside. Healthchecks.io's notification emails are
  sent by Healthchecks.io itself, not by Resend, so the notification address should not be a mailbox
  that depends on anything HookRelay operates. Every deployment's smoke requires the
  heartbeat active in Alertmanager for `heartbeat` alone, or inhibited by `HookRelayAlertEmailFailing`
  active for `heartbeat-fail` alone (it then says "ALERT EMAIL IS FAILING"). The pings do not prove
  the email path; a test alert does
  ([incident-response.md, Dead man's switch](runbooks/incident-response.md#dead-mans-switch-healthchecksio)).
- **Alert email failing (decision 47).** `HookRelayAlertEmailFailing` reads
  `alertmanager_notifications_failed_total{integration="email"}` of job `alertmanager`, which
  Alertmanager v0.35.1 exports with value 0 from its start for every failure reason and increments
  once per notification whose retries all failed (it retries an email for the route's group
  interval, 5 minutes). The rule fires when every 10-minute window of the last 10 minutes holds a
  failure (`increase(...[10m]) > 0` for 10 minutes): one failed notification never fires it, a
  sustained failure fires it about 15 minutes after the first failed attempt. It goes only to
  `heartbeat-fail`, whose `/fail` signal makes Healthchecks.io mark the check down and notify the
  maintainer by its own email, and it inhibits the heartbeat so the check stays down; when email
  works again it resolves within 10 minutes and the heartbeat's next ping turns the check up. It
  sees only mail Alertmanager tries to send
  ([incident-response.md, Alert email failing](runbooks/incident-response.md#alert-email-failing-healthchecksio-fail)).
- **Grafana** has one administrator (`admin`, password from the secret file
  `grafana-admin-password`). Anonymous access, sign-up, plugin installation, update checks, external
  snapshots and Grafana's own alerting are off, and Prometheus is the only data-source plugin that
  loads.
- **Links.** Prometheus runs with `--web.external-url=http://localhost:9091` and Alertmanager with
  `--web.external-url=http://localhost:9093`, the operator's ends of the SSH tunnel of
  [deploy/README.md, Monitoring](../deploy/README.md#monitoring-adr-040) (decision 11 of ADR-040). An
  alert email's source link (`generatorURL`) and its Alertmanager link therefore open through the
  tunnel, and no notification names a container. Neither URL has a path, so every route stays at
  `/`: the health checks (`/-/ready`), the smoke's `/api/v1/...` and `/api/v2/...` requests and
  Grafana's data source `http://prometheus:9090` are unchanged.
- **Reading the evidence** (all inside the containers, nothing is published):

```shell
compose() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml "$@"; }   # plus -f deploy/compose.alert-private.yml on staging
compose exec -T prometheus wget -qO- http://127.0.0.1:9090/api/v1/targets      # the three jobs "up"
compose exec -T prometheus wget -qO- http://127.0.0.1:9090/api/v1/alerts       # state pending/firing, activeAt
compose exec -T alertmanager wget -qO- http://127.0.0.1:9093/api/v2/alerts     # receivers [page] or [ticket], status.state
compose exec -T alertmanager wget -qO- http://127.0.0.1:9093/api/v2/alerts/groups
```

  `activeAt` (Prometheus) and `startsAt` and `updatedAt` (Alertmanager) are the timestamps for time
  to alert. With email, Alertmanager's own counters `alertmanager_notifications_total` and
  `alertmanager_notifications_failed_total{integration="email"}` (its `/metrics`, and in Prometheus as
  job `alertmanager`) show delivery to the relay.
- **What it cannot see.** Monitoring on a host dies with that host. A host that is off, locked or
  out of disk does not report itself, and a locked host starts neither Alertmanager in email mode nor
  Grafana (their secret files are missing). The external beta host check stays for that reason
  ([Host lock state](#host-lock-state)). No node exporter or cAdvisor runs, so host memory, disk and
  CPU are not monitored (a follow-up of the R9.2 game day, G-A4).

## Dashboards

Three dashboards, provisioned into the Grafana folder "HookRelay" from
`deploy/observability/grafana/dashboards/`. Every panel uses the datasource uid `prometheus`, every
range is `$__rate_interval` (at least four 15 s scrapes), and no dashboard has a template variable:
nothing is bound to tenant, project, endpoint, event or delivery identifiers. Sampled, fleet-wide
gauges are aggregated with `max`.

| Uid | Title | Panels |
|---|---|---|
| `hookrelay-pipeline` | HookRelay / Pipeline | ingest rate by outcome; API responses by status; authentication outcomes; outbox backlog by status; oldest unpublished age; publish outcomes (published, failures by reason); broker connected; fan-out paused; fan-out messages by outcome and rejections by reason; deliveries queued, due and in progress; dispatch lag; attempts by outcome; attempt latency p50, p95, p99; terminal transitions by status and reason; dead-lettered count; oldest dead letter age; retention deleted and kept rows |
| `hookrelay-delivery-engine` | HookRelay / Delivery engine | loop tick duration (mean and max) by loop; loop failures; time since last successful tick; claimed deliveries; worker rejections; delivery worker threads (active and max); worker queue; webhook HTTP connection pool (leased, available, pending, max); attempts by error code (top 10); retries by error code; fenced operations; leases recovered, lease budget exhausted and preflight failures; queue sampler failures and age |
| `hookrelay-runtime` | HookRelay / Runtime | heap used and max; GC pauses (max and mean); live threads; process CPU; open files; database connection pool; database connection timeouts; Tomcat request threads; ERROR and WARN log lines; RabbitMQ client connections and channels; broker queues (ready and unacknowledged of `hookrelay.events.ingested.v1` and `.dlq`); scrape health |

Two planned panels use other statistics because the meters have no histogram: loop durations show
mean and maximum instead of p95 (`hookrelay.scheduler.loop.duration` keeps no buckets), and GC pauses
show maximum and mean instead of p99 (Spring Boot publishes `jvm.gc.pause` without a histogram).
The JVM heap maximum excludes the G1 regions that report `-1`.

The two status stats of the pipeline dashboard (broker connected, fan-out paused) show the current
value with instant queries; the timeseries panels keep the history. A stopped or unreachable
instance therefore shows "No data" instead of its last reported state, coloured by the orange base
threshold step, never green. `scripts/verify-observability.py` rejects a stat panel with a range
query or a green base step.

## Alerts and thresholds

`deploy/alerts/hookrelay.rules.yml` (group `hookrelay`) holds 36 alerting rules (28 from R6.3 and
its follow-ups, three console rules from step A.9 of [AUTH_PLAN.md](AUTH_PLAN.md), the three host-state
rules of remediation step R8.4b and its review, which read the host's textfile series of
[Host lock state](#host-lock-state) instead of the backend, and the alert path's two rules of ADR-040:
the dead man's switch's heartbeat and, since decision 47, `HookRelayAlertEmailFailing`, which reads
Alertmanager's own metrics). Every rule has the
label `severity` (`critical`, `warning` or `info`; the policy is in
[runbooks/README.md](runbooks/README.md)) and the annotations `summary`, `description` and
`runbook_url`, which links a runbook of `docs/runbooks/` on `main`. Alert labels carry only
`severity` and bounded series labels (`instance`, `job`, `loop`, `reason`, `pool`), never tenant
data. `deploy/alerts/tests/hookrelay.rules.test.yml` holds the `promtool test rules` scenarios.
A second group, `hookrelay-email`, holds the seven rules of the backend's transactional email
([EMAIL_PLAN.md](EMAIL_PLAN.md) Section 13.3, requirement R9; runbook
[runbooks/email-delivery.md](runbooks/email-delivery.md)), after the table of the first group. They
read only the email meters, which exist on an instance with `hookrelay.notification.email.enabled=true`
(`hookrelay_email_messages_total` on every instance), so a backend with email disabled never fires
them; `scripts/verify-observability.py` therefore does not require the others to be emitted by its
stack, and the `promtool` scenarios pin their names.

Thresholds are beta defaults, to be revisited with production traffic (R9.2 game day):

| Alert | Expression (abridged) | For | Severity | Reasoning |
|---|---|---|---|---|
| `HookRelayTargetDown` | `up{job="hookrelay-backend"} == 0` | 2m | critical | eight missed scrapes; longer than a restart |
| `HookRelayBrokerDisconnected` | `hookrelay_broker_connected == 0` | 2m | critical | replaces the RabbitMQ health indicator (R6.2); reconnects normally take seconds |
| `HookRelayOutboxBacklogAgeWarning` | `max(hookrelay_outbox_oldest_unpublished_age_seconds) > 120` | 5m | warning | 120 s is about 100 times the 1 s publisher poll interval |
| `HookRelayOutboxBacklogAgeCritical` | same, `> 900` | 5m | critical | 15 minutes of delivery delay for every accepted event |
| `HookRelayOutboxPublishFailureRatio` | failures / (failures + published) over 5m `> 0.1` | 10m | warning | isolated `confirm_timeout`s are normal; a tenth is not |
| `HookRelayFanoutPaused` | `hookrelay_fanout_paused == 1` | 5m | warning | the consumer retries itself with 1 to 60 s backoff; 5 minutes means it does not recover |
| `HookRelayFanoutRejected` | `sum by (reason) (increase(hookrelay_fanout_rejections_total[15m])) > 0` | none | warning | every rejection is an event without deliveries (R5.5 asks to alert on any) |
| `HookRelayFanoutRejectionRecordFailure` | `increase(hookrelay_fanout_messages_total{outcome="rejection_record_failure"}[15m]) > 0` | none | warning | a rejection without its durable record (R5.5) |
| `HookRelayFanoutRequeueCountEvicted` | `sum by (job, instance) (increase(hookrelay_fanout_messages_total{outcome="requeue_count_evicted"}[15m])) > 0` | none | warning | any eviction means more than 10,000 distinct contended messages on one instance: retries are no longer bounded per message (PR #32). Warning, not critical: the bound is documented as per tracking period, not as an invariant, an eviction forgets a count and loses nothing, and the contention behind it already shows as `CONTENTION_EXHAUSTED` rejections; it needs same-day action on the database contention |
| `HookRelayBrokerDlqNotEmpty` | `rabbitmq_detailed_queue_messages_ready{queue="hookrelay.events.ingested.dlq"} > 0` | 10m | warning | the DLQ drops its head at 10,000 messages |
| `HookRelayDispatchLagWarning` | `max(hookrelay_delivery_due_oldest_age_seconds) > 60` | 5m | warning | a due delivery is normally claimed within the 250 ms polling interval |
| `HookRelayDispatchLagCritical` | same, `> 300`, unless the due backlog drains after a broker outage: `max(hookrelay_delivery_due)` more than 40 below its value 2 minutes earlier, the oldest due delivery due since the broker's return (60 s of slack for the sampler), and that return less than 30 minutes ago; the return is the last sample of a disconnection seen in two consecutive scrapes, so a single-scrape blip changes nothing | 5m | critical | beyond the 60 s lease plus recovery interval: not a crashed instance. The exception is game day R9.2-D5: when the broker is back, fan-out creates the outage's whole backlog of deliveries at once, due at once, and one attempt in flight per endpoint with the project start rate drains it over minutes, so the lag would page the expected recovery of an outage that `HookRelayBrokerDisconnected` already paged (and that has resolved, so no inhibition can cover it). A backlog that stops draining pages 7 minutes later; a delivery stuck before or during the outage pages as before; a stall during an outage pages (nothing drains); 30 minutes after the return the rule is as before. Limits, both erring toward a page: the gauges are fleet-wide, so an endpoint stuck after the return pages only once the rest has drained or the 30 minutes have passed (the warning tickets it meanwhile), and a drain still lagging 30 minutes after the return, or one that a second disconnection interrupts, pages about 5 minutes later |
| `HookRelaySchedulerLoopStalled` | `time() - hookrelay_scheduler_loop_last_success_seconds > 120`, for instances up longer than 120 s | none | critical | every loop ticks at least every 5 s |
| `HookRelayMetricsSamplerFailing` | `time() - hookrelay_metrics_sampler_last_success_seconds > 300`, for instances up longer than 300 s | none | warning | ten missed 30 s samples; queue alerts read stale values |
| `HookRelayLeaseExpiryStorm` | `sum(increase(hookrelay_delivery_leases_recovered_total[15m])) > 10` | none | warning | a crash recovers the claims of one instance once; repeated recovery is a pattern |
| `HookRelayDeliveryResultFenced` | `sum(increase(hookrelay_delivery_fenced_total{operation="finish_attempt"}[15m])) > 0` | none | warning | a result after a lost lease means a possible duplicate send |
| `HookRelayWorkerSaturated` | active / max threads of `delivery-worker` `> 0.9` | 10m | warning | sustained, not a burst |
| `HookRelayWorkerRejection` | `increase(hookrelay_dispatcher_rejections_total[5m]) > 0` | none | critical | impossible by construction (decision D-01) |
| `HookRelayAttemptLatencyP95High` | p95 of `hookrelay_delivery_attempt_duration_seconds_bucket` `> 5` | 15m | warning | 5 s is an SLO bucket boundary of the timer |
| `HookRelayDeadLetterRatio` | dead-lettered / terminal over 30m `> 0.2` | 15m | warning | one in five deliveries failing for good |
| `HookRelayDeadLetterAge` | `max(hookrelay_delivery_dead_lettered_oldest_age_seconds) > 86400` | 1h | info | weekly dead-letter review |
| `HookRelayDbPoolPending` | `hikaricp_connections_pending > 0` | 5m | warning | waits are normally shorter than one scrape |
| `HookRelayDbPoolTimeouts` | `increase(hikaricp_connections_timeout_total[5m]) > 0` | none | critical | each timeout is a 503 or a failed background step |
| `HookRelayApiKeyUsageWriteFailing` | `sum(increase(hookrelay_auth_last_used_write_failures_total[15m])) > 0` | 15m | warning | sustained failure means an unwritable `api_keys` table (R5.3) |
| `HookRelayApi5xxRatio` | 5xx / all of `http_server_requests_seconds_count` over 5m `> 0.05`, both operands without `uri=~"/actuator(/.*)?"` | 5m | critical | one in twenty API requests failing; scrapes and probes never dilute or inflate the ratio (the separate management listener records no `http.server.requests` at all; the filter keeps that true if management shares the API port) |
| `HookRelayErrorLogRate` | `sum(rate(logback_events_total{level="error"}[5m])) > 0.5` | 10m | warning | one ERROR line every two seconds, sustained |
| `HookRelayAuthFailureSpike` | `sum(rate(hookrelay_auth_requests_total{outcome="unauthenticated"}[5m])) > 5` | 10m | warning | a stale client sends a few per second at most |
| `HookRelayJvmHeapHigh` | heap used / heap max (regions with a maximum) per instance `> 0.9` | 10m | warning | sustained after collections |
| `HookRelayConsoleJwksFetchFailing` | `increase(hookrelay_console_jwks_fetch_failures_total[10m]) > 0` | 10m | warning | a fetch fails only when a console request needs keys the cache cannot serve; failures in every window for 10 minutes mean Keycloak is unreachable from the backend, not a restart (a single failed fetch does not fire). The cached key set keeps console use alive for at most the 1-hour outage tolerance |
| `HookRelayConsoleOffboardingStuck` | `sum(increase(hookrelay_console_offboarding_stuck_total[25h])) > 0` | none | warning | the plan's `hookrelay_console_offboarding_stuck > 0` reads a gauge; the meter is a counter (step A.7) that the job increments once a day per deletion still stuck, so the rule fires on the first report and the 25-hour window (a day plus the job's retry interval and margin) keeps it active between daily reports and across a restart; it resolves 25 hours after the last report |
| `HookRelayConsoleAuthFailureSpike` | console `unauthenticated` / (`authenticated` + `unauthenticated` + `email_unverified` + `rate_limited`) over 5m `> 0.5`, and that denominator `>= 50` | 15m | warning | the BFF refreshes tokens before they expire, so sustained 401s are a broken BFF, missing keys or forged and replayed tokens; the 50-request floor keeps one user with an expired session from firing it. The denominator counts each console request once (`forbidden` and `not_found` are later decisions on an `authenticated` request and are left out), except a request refused by an action quota, which counts under both `authenticated` and `rate_limited` (a request-window 429 counts only under `rate_limited`); that can only lower the ratio |
| `HookRelayHostLocked` | `hookrelay_host_unlocked == 0` and `time() - hookrelay_host_boot_time_seconds > 900`, per host | none (the boot time is the delay) | critical | 15 minutes (APPROVED 2026-12-08): an unlock takes a minute or two, so a host still locked 15 minutes after its boot has nobody unlocking it (an unplanned reboot, or a start without the unlock). It inhibits every other HookRelay alert, `HookRelayTargetDown` included (not the alert path's `HookRelayAlertingHeartbeat` and `HookRelayAlertEmailFailing`), because the locked host causes them ([Host lock state](#host-lock-state)) |
| `HookRelayAlertingHeartbeat` | `vector(1)` | none | info | always firing (ADR-040): routed only to the receiver `heartbeat`, never mailed, which pings the host's Healthchecks.io check every 4 to 5 minutes; Healthchecks.io alerts the maintainer when the pings stop (dead man's switch), which covers what the host cannot report about itself. Only `HookRelayAlertEmailFailing` inhibits it (decision 47) ([incident-response.md, Dead man's switch](runbooks/incident-response.md#dead-mans-switch-healthchecksio)) |
| `HookRelayAlertEmailFailing` | `sum(increase(alertmanager_notifications_failed_total{job="alertmanager", integration="email"}[10m])) > 0` | 10m | critical | decision 47 of ADR-040: Alertmanager v0.35.1 counts a notification as failed once, after retrying it for its route's group interval (5 minutes), and retries a pending group every group interval, so a broken path adds a failure about every 5 minutes; one failure keeps the 10-minute increase above 0 for less than 10 minutes and never fires it, a sustained failure fires it 10 minutes after the first failed notification (about 15 minutes after the first failed attempt, measured on the pinned images). Routed only to `heartbeat-fail` (the host's Healthchecks.io check's `/fail` signal), never mailed; it inhibits `HookRelayAlertingHeartbeat` and nothing else, and no rule inhibits it ([incident-response.md, Alert email failing](runbooks/incident-response.md#alert-email-failing-healthchecksio-fail)) |

Transactional email (group `hookrelay-email`; the provider account is shared by every environment,
Keycloak and Alertmanager, so a quota or rate-limit answer may follow another sender's mail):

| Alert | Expression (abridged) | For | Severity | Reasoning |
|---|---|---|---|---|
| `HookRelayEmailProviderAuthFailing` | `max(hookrelay_email_hold{reason="auth"}) == 1` or any `auth_failure` request in 10m | 2m | critical | a refused key or unverified domain stops every invitation and security notice; the instance pause (5 to 30 minutes) is the gauge, the counter covers the gap between two pauses |
| `HookRelayEmailProviderUnavailable` | `sum(hookrelay_email_queue_depth{status="retry_scheduled"}) > 0`, at least one `server_error`, `connection_error` or `timeout` request in 2h, and none `accepted` in 2h | 30m | warning | an outage of the provider or of the path to it (review H1): at beta volume the backoff spaces a message's requests up to an hour apart, so a failure count over minutes never reaches a threshold, and between two retries the message is not due, so the queue-age alerts read 0; the 2-hour window holds at least one hourly retry, and one transient failure followed by an accepted request stays silent |
| `HookRelayEmailQuotaOrBudgetExhausted` | `max(hookrelay_email_hold{reason="quota"}) == 1`, or a daily or monthly budget remaining of 0 while mail is pending or scheduled | 10m | warning | held mail resumes at the next window; another environment may have used the shared quota |
| `HookRelayEmailQueueAgeWarning` | `max(hookrelay_email_queue_oldest_due_age_seconds) > 900` | 10m | warning | 15 minutes past due; reminders scheduled for later do not count |
| `HookRelayEmailQueueAgeCritical` | same, `> 3600` | 10m | critical | an hour past due; the message is 23 hours from failing for good |
| `HookRelayEmailQueueGrowth` | `sum(hookrelay_email_queue_depth{status=~"pending\|retry_scheduled"}) > 200` | 15m | warning | expected volume is a few hundred mails a day |
| `HookRelayEmailFailures` | `sum(increase(hookrelay_email_messages_total{outcome=~"failed\|enqueue_failed"}[1h])) > 0` | none | warning | every failure ends a message or loses a notification; the counters are registered at 0 for every kind and reason, so the first failure counts |

Notes on the rule set:

- Names are the rendered names of the catalogue above, verified against a real scrape of the
  backend image with the dispatcher and fan-out enabled; the smoke asserts that every metric a rule
  reads is emitted, except `hookrelay_delivery_terminal_total` and
  `hookrelay_delivery_attempt_duration_seconds_bucket`, which are registered on the first attempt
  (`EndToEndDeliveryIntegrationTest` asserts them after a delivery).
- The plan's names were reconciled with the emitted ones: `hookrelay_outbox_oldest_unpublished_age_seconds`
  (renamed by the maintainer on 2026-12-02), `hookrelay_outbox_publish_failures_total{reason}` with
  `hookrelay_outbox_published_total` instead of `hookrelay_outbox_publish_total{outcome}`,
  `hookrelay_fanout_rejections_total{reason}` for rejections, and
  `rabbitmq_detailed_queue_messages_ready` (the detailed endpoint's name) instead of
  `rabbitmq_queue_messages_ready`.
- The two loop and sampler rules ignore instances that started less than the threshold ago: the
  last-success gauges are 0 until the first tick, which would otherwise fire at every start.
- Four rules extend the plan's 24, from the notes of earlier steps and PR #32: `HookRelayFanoutRejectionRecordFailure`
  (R5.5), `HookRelayDeliveryResultFenced` (the fenced counter of R6.1),
  `HookRelayApiKeyUsageWriteFailing` (R5.3) and `HookRelayFanoutRequeueCountEvicted` (the eviction
  outcome PR #32 added). The two fan-out rules read outcomes that are rare by design; every outcome
  of `hookrelay.fanout.messages` is registered at 0 when the consumer starts, so `increase` sees
  the first occurrence.
- `lease_lost` publish failures have no rule of their own. They count in
  `HookRelayOutboxPublishFailureRatio`, which sums every reason, and they are a symptom: a
  publisher whose batch outlived its lease (startup keeps the lease above the confirm timeout plus
  5 s), so the database or the process stalled, which `HookRelayDbPoolPending`,
  `HookRelayDbPoolTimeouts`, `HookRelaySchedulerLoopStalled{loop="outbox"}` and the backlog-age
  rules page. The row is published again by its new owner, and the fan-out answers the repeat as
  `duplicate`, so no customer sees it.
- Not alerted yet: `hookrelay_retention_blocked_total` (some reasons are expected, a threshold needs
  a maintainer decision), retention rule failures (no counter exists) and
  `hookrelay_delivery_preflight_failures_total` (registered on first use, so `increase` misses the
  first failure); the dashboards show them. Of the console meters, `hookrelay_console_requests_total{outcome="rate_limited"}`
  (a 429 means the limit works; one user at the limit is a dashboard loop or a script,
  [runbooks/auth-failure-spike.md](runbooks/auth-failure-spike.md)) and
  `hookrelay_console_keycloak_admin_requests_total{outcome="failure"}` (a failed deletion retries
  every five minutes; `HookRelayConsoleOffboardingStuck` fires when one stays pending for seven
  days) have no rule of their own; both runbooks query them.
- The console rules (step A.9) read meters that exist only with `hookrelay.console.enabled=true`.
  The local stack enables the console, so the observability smoke checks that the three meters are
  emitted; on an instance without the console the rules evaluate to no series and stay silent.

Validation (also in CI, with the pinned images):

```bash
P=$(python3 scripts/verify-observability.py --print-image prometheus)
A=$(python3 scripts/verify-observability.py --print-image alertmanager)
docker run --rm --entrypoint promtool -v "$PWD/deploy/alerts:/alerts:ro" "$P" check rules /alerts/hookrelay.rules.yml
docker run --rm --entrypoint promtool -v "$PWD/deploy/alerts:/alerts:ro" "$P" test rules /alerts/tests/hookrelay.rules.test.yml
docker run --rm --entrypoint amtool -v "$PWD/deploy/observability:/cfg:ro" "$A" check-config /cfg/alertmanager.yml
python3 -m unittest discover -s scripts -p 'test_*.py'
python3 scripts/verify-observability.py --image hookrelay-review:local
```

`scripts/verify-observability.py` resolves `docker-compose.yml` with the profile, runs it as a
disposable project (generated credentials, project-scoped volumes, ephemeral loopback ports, the
image under test), ingests one event and checks the scrape targets, the ingest sample, every rule
(loaded, evaluated, severity, existing runbook), Alertmanager (ready, exactly the receivers `page`
and `ticket`, active in Prometheus), the three provisioned dashboards, every panel expression and
every PromQL line of the runbooks. It always tears the project down.

## Host lock state

Remediation step R8.4b ([ADR-025](architecture.md#adr-025-secrets-handling--file-secrets-rotation-procedure-kms-deferred)).
The beta host's rendered secrets live in tmpfs, so after every boot it is locked until the operator
runs `deploy/bin/unlock.sh` ([host-unlock.md](runbooks/host-unlock.md)). `deploy/bin/host-state.py`
keeps that state and writes it, on every change (the boot unit `hookrelay-host-state.service`, each
successful `deploy.sh`, each refused or finished scheduled job), to
`/run/hookrelay/state/hookrelay-host.prom` in Prometheus's text format (mode 0644, checked with
`promtool check metrics`). The backend does not emit these series; `scripts/verify-observability.py`
therefore leaves the host-state series that the alerts read out of its emitted-metrics check.

| Series | Type | Meaning |
|---|---|---|
| `hookrelay_host_unlocked` | gauge | 1 once `deploy.sh` succeeded in this boot and the secrets directory holds the rendered files; 0 while the host is locked |
| `hookrelay_host_boot_time_seconds` | gauge | the boot time (`btime` of `/proc/stat`) |
| `hookrelay_host_last_unlock_timestamp_seconds` | gauge | the time of the last unlock in this boot; 0 while locked |
| `hookrelay_host_task_refusals_total{task}` | counter | scheduled jobs refused because the host was locked, since the boot (it restarts at 0 with every boot, which `increase` handles) |
| `hookrelay_host_task_last_success_timestamp_seconds{task}` | gauge | the last success of each job, from its stamp in `/var/lib/hookrelay/jobs`; 0 when none is recorded |
| `hookrelay_host_secret_storage_ok` | gauge | 1 when the last `check-secret-storage.py` run of `host-state.py check-storage` (every 15 minutes, `hookrelay-storage-check.timer`) accepted the storage, 0 when it refused; absent until the first check of the boot |
| `hookrelay_host_secret_storage_checked_timestamp_seconds` | gauge | the time of that check; `HookRelayHostSecretStorageUnsafe` (warning) fires on a refusal or a check older than an hour |

`task` has the five values of `deploy/systemd`: `backup-full`, `backup-diff`, `logical-dump`,
`rabbitmq-export`, `backup-verify`. The label is not `job`, which Prometheus sets to the scrape job.

**What pages from outside: the scheduled beta host check.** Since ADR-040 the beta host runs
Prometheus and Alertmanager with alert email
([Monitoring on the deployment hosts](#monitoring-on-the-deployment-hosts)), but no node exporter, so
`HookRelayHostLocked` and `HookRelayHostStateMissing` are still evaluated nowhere. On-host monitoring
cannot report a host that is locked or off. So the workflow
`.github/workflows/beta-host-check.yml` (maintainer decision 5 of step R8.4b, APPROVED 2026-12-08)
runs `scripts/check-beta-host.py` on a GitHub-hosted runner every 15 minutes, at minutes 7, 22, 37 and 52 (`cron: '7-59/15 * * * *'`,
and on demand with "Run workflow"). Each run sends one `GET https://<api host>/v1/endpoints` without
any credential (no API key, no cookie), with certificate and hostname verification, no proxy and no
redirect, a 5-second connect timeout per address and a 15-second total deadline, and reads the
outcome:

| Outcome | Read as | Run |
|---|---|---|
| HTTP 401 | the host is unlocked and the backend answers | passes |
| connection refused, connect timeout, no route to the address | VM off (expected under the nightly auto-shutdown) | passes, with a notice annotation |
| HTTP 502, 503 or 504 | the host is locked (Caddy runs, the backend has no secrets) or the backend is down | fails: [host-unlock.md](runbooks/host-unlock.md) |
| any other status, a TLS failure, a DNS failure, a connection that never answers | a broken certificate, name, edge or backend | fails |

A DNS failure never reads as "off": the static public address keeps the A record valid while the VM
is deallocated, so a name that does not resolve is a DNS problem. The host is the repository
variable `BETA_API_HOST` (`api.hook-relay.dev`, set as [deploy/azure/README.md](../deploy/azure/README.md#9-hand-off-to-the-deployment-unit)
says); while it is unset the job probes nothing and ends with a notice, so forks and an unconfigured
repository never send a request. The job reads the repository only (`contents: read`) and uses no
secret.

**The page is GitHub's failed-workflow notification.** GitHub sends the notifications of a
scheduled workflow to the user who last modified the cron line of the workflow file
([GitHub documentation, `schedule`](https://docs.github.com/en/actions/reference/workflows-and-actions/events-that-trigger-workflows#schedule)).
When a scheduled workflow is disabled and re-enabled, GitHub sends its notifications to the user who
re-enabled it instead
([GitHub documentation, notifications for workflow runs](https://docs.github.com/en/actions/concepts/workflows-and-actions/notifications-for-workflow-runs)).
The maintainer must be that user in both cases: the maintainer edits the cron line and is the only
one who re-enables the workflow (after a planned lock or GitHub's 60-day disable below), and then
checks that e-mail notifications for failed workflow runs are switched on in the personal
notification settings (GitHub Actions); otherwise a failed run is visible only in the Actions tab. Each failed run is a failed workflow run of its own, so a lasting failure notifies
again with the following runs until the cause is fixed. No phone or SMS paging exists: the e-mail reaches the maintainer whenever mail is
read, which matches the beta's response targets
([incident-response.md](runbooks/incident-response.md#alert-routing-and-paging)).

Limits of the check, accepted with the decision:

- **Cadence and delay.** The schedule is at most every 15 minutes, and GitHub delays scheduled runs
  during high load by several minutes and may drop queued runs. The delay is worst at the start of
  every hour, so the schedule runs at minutes 7, 22, 37 and 52 rather than on the quarter hour.
  A host that stays locked is seen 0 to 15 minutes after it starts answering 503, plus that delay,
  not exactly at `HookRelayHostLocked`'s 15 minutes after the boot.
- **The nightly shutdown stays green by design.** A deallocated VM accepts no connection, which the
  check reads as off and passes. It cannot tell an off VM from a running one that accepts no
  connection on 443: a locked host whose Caddy is also down (Docker failed, Caddy crashed), or a VM
  that started but whose edge never came up, reads as off and does not page.
- **A start without an immediate unlock fails one run.** A run that lands between `az vm start` and
  the unlock sees 503 and fails; unlock right after the start and the next run passes. The documented
  lock ([host-unlock.md](runbooks/host-unlock.md#rollback)) stops Caddy too, so it falls into the
  no-connection blind spot above: the check passes with the "VM off" notice until the unlock. Only a
  lock that leaves Caddy serving 502, 503 or 504 (a reboot that is not unlocked) fails every run;
  for a planned one, the maintainer disables the workflow (Actions tab, or
  `gh workflow disable beta-host-check.yml`) and re-enables it after the unlock
  (`gh workflow enable beta-host-check.yml`).
- **Disabled after 60 days without activity.** GitHub disables scheduled workflows of a public
  repository when the repository has had no activity for 60 days. The Actions tab then shows the
  workflow as disabled and nothing pages; the maintainer re-enables it there, so that the
  notifications stay with the maintainer.
- **Seen from the outside only.** It sees the API site's answer and nothing else: not a failed backup
  job, not the sign-in or dashboard host, not a degraded backend that still answers 401.
- Each run is one unauthenticated request; the backend counts it under
  `hookrelay_auth_requests_total{outcome="unauthenticated"}`, four an hour, far below
  `HookRelayAuthFailureSpike`.

**What pages once a node exporter is added**: a node exporter on the host, started with
`--collector.textfile.directory=/run/hookrelay/state` and scraped by the host's Prometheus
(ADR-040), whose Alertmanager routes `HookRelayHostLocked` (critical) to the `page` receiver. That
exporter is not part of ADR-040. `HookRelayTargetDown` excludes a locked
host in its expression (`unless on () (hookrelay_host_unlocked == 0)`), so the minutes before
`HookRelayHostLocked` fires page nothing: an Alertmanager inhibition could not cover them, because
its source alert exists only from the 15th minute and a sent page is not recalled.
`HookRelayHostStateMissing` (critical, 15 minutes) fires when the host's node exporter (`job="node"`)
is scraped but exports no `hookrelay_host_unlocked`: the boot unit failed or is not enabled, and
without it `HookRelayHostLocked` could never fire. A deliberate lock (`host-state.py lock`) pages at
once; [host-unlock.md](runbooks/host-unlock.md#rollback) says to silence it first. Two conditions
follow from the lock itself:

- the path that pages must not need the locked secrets. An Alertmanager on the beta host whose
  receiver URL files are rendered secrets cannot send while the host is locked, and a host that is
  off sends nothing at all. The alert therefore needs an evaluation and notification path that does
  not depend on the host's secrets: Prometheus and Alertmanager off the host, or URL files kept
  outside the locked store;
- a stopped VM (the auto-shutdown) produces no series at all: an off-host Prometheus sees its target
  down instead, which is expected every evening under the daily auto-shutdown (APPROVED 2026-12-08)
  and must not page.

Until that path runs, the scheduled beta host check above pages instead (decision 5, APPROVED
2026-12-08). ADR-040 keeps it even with on-host monitoring, because it is the only signal that does
not depend on the host.

## Verification

- `HealthGroupsIntegrationTest` (real PostgreSQL, RabbitMQ address refusing connections): readiness
  200 with exactly `readinessState` and `db`, the aggregate 200 without `rabbit`, liveness 200 with
  `livenessState` and `ping` only, readiness 503 `OUT_OF_SERVICE` while refusing traffic, and 503
  with PostgreSQL frozen (Docker pause) while liveness stays 200, recovering after the unpause;
  readiness 200 while every pooled connection is in use. `DatabaseHealthIndicatorTest`: `DOWN` for
  a refused connection and, within the login timeout, for a server that never answers.
  `DatabaseHealthIndicatorIntegrationTest`: `UP` without a free connection slot, `DOWN` after a
  password change.
- `RequestIdFilterIntegrationTest` and `RequestIdFilterTest`: the `X-Request-Id` contract (echo,
  replacement, 401 and 413). `StructuredLoggingIntegrationTest`: ECS JSON lines, the correlation
  fields on `Event accepted`, and no secret material. `DeliveryWorkerIntegrationTest`: the worker's
  MDC through the dispatcher's task, an empty MDC on the pooled thread afterwards, the fencing WARN.
  `FanoutIntegrationTest`: the listener's MDC and an empty thread MDC after a message.
  `OutboxPublisherTest`: `outboxId` and the exception on the throttled failure WARN.
  `SsrfSafeWebhookTransportTest`: the SSRF WARN carries the address class, never the host or IP.
  `LogContextTest`: scope semantics.
- `ManagementExposureIntegrationTest` (real PostgreSQL and RabbitMQ, dispatcher, fan-out and outbox
  enabled): the scrape on the management port, the health probes and info there, 404 for API and
  unexposed paths there, no Actuator path on the public listener, and the cardinality gate: every
  `hookrelay.*` meter of the application's registry is listed in this document with whitelisted tag
  keys and bounded values.
- `EndToEndDeliveryIntegrationTest` (e2e): after one real delivery over TLS, the scrape holds the
  attempt, terminal, executor and connection-pool meters.
- `DeliveryWorkerIntegrationTest`, `FanoutIntegrationTest`, `OutboxIntegrationTest`: each emission
  site's meters and tags.
- `DeliveryQueueMetricsSamplerIntegrationTest` and `DeliveryQueueMetricsSamplerTest`: the gauges
  against seeded rows, the failure path (gauges keep their values, the failure counter grows, no
  exception escapes) and the sampler's own daemon thread.
- `DeliveryQueueStatisticsIntegrationTest`: the sampled counts and ages (disabled and deleted
  endpoints, saturation above the cap, the two-second statement timeout) and the plan gate of the
  sampler statement: no sequential scan on `deliveries`, dead letters read through
  `idx_deliveries_dead_lettered` (V24), under 50 ms on 100,000 delivered rows; the plan is written
  to `backend/build/reports/queue-sample-plan/`.
- `HookRelayMetersTest` pins the error-code vocabulary against the code constants;
  `MetricsConfigurationTest` the tag-value backstops.
- Observability profile (R6.3): `promtool check rules`, `promtool test rules` and
  `promtool check config` with the pinned Prometheus image, `amtool check-config` with the pinned
  Alertmanager image, `scripts/test_verify_observability.py` (rule, runbook, dashboard and
  configuration cross-checks without Docker) and `scripts/verify-observability.py` (the profile
  against the built image), all in the CI `build` job.
- Monitoring on the deployment hosts (ADR-040): the same `build` job runs `promtool check config` of
  `prometheus.prod.yml` and `amtool check-config` and the route tests of both rendered Alertmanager
  configurations. `scripts/verify-compose-prod.py` also runs a live inhibition probe of both rendered
  configurations (game day R9.2-D5): the pinned Alertmanager, offline, receives
  `HookRelayBrokerDisconnected` with its outbox and fan-out symptoms, both dispatch-lag alerts and the
  heartbeat from `amtool`, and the outbox and fan-out alerts must be `suppressed` while the
  dispatch-lag alerts and the heartbeat stay `active` for their receivers. It checks the services, configuration, receiver modes,
  routing and inhibition of decision 47, memory budget and host-policy rules statically, and in
  `--live` it checks the three services healthy and unpublished, the three targets up, every rule of
  the rule file loaded, the email receivers, Grafana's sign-in and datasource, `HookRelayTargetDown`
  routed to `page` once the backend stops, and meanwhile `HookRelayAlertingHeartbeat` still active
  for `heartbeat` alone (not inhibited), whose ping URL is in neither Alertmanager's configuration
  nor its log. It then posts `HookRelayAlertEmailFailing` to Alertmanager: active for
  `heartbeat-fail` alone, it inhibits the heartbeat and nothing else (`HookRelayTargetDown` stays
  active for `page`), Alertmanager tries the `/fail` signal (the smoke's ping URL never resolves),
  and neither URL is in its configuration or log. On a host, `deploy/egress/verify-egress.sh`
  proves the firewall rules.
