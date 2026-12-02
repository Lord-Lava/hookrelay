# Observability: metrics catalogue and the private management port

This document is the metrics catalogue of HookRelay (remediation step R6.1, ADR-022 in
[architecture.md](architecture.md)). It lists every `hookrelay.*` meter, the runtime meters
Spring Boot and Micrometer add, the tag policy that keeps every series bounded, and how to add a
meter. `com.hookrelay.common.metrics.HookRelayMeters` holds the same names as constants; tests keep
the two in step (see [Verification](#verification)).

Health groups, structured logging and correlation identifiers are remediation step R6.2.
Dashboards, alert rules, the Compose observability profile and runbooks are remediation step R6.3.
There is no tracing platform (decision D-11).

## Where metrics are served

Actuator runs on a private management listener, separate from the public API listener:

| Setting | Default | Container image | Meaning |
|---|---|---|---|
| `management.server.port` (`MANAGEMENT_SERVER_PORT`) | `9090` | `9090` | The management listener's port. |
| `management.server.address` (`MANAGEMENT_SERVER_ADDRESS`) | `127.0.0.1` | `0.0.0.0` (`ENV` in `backend/Dockerfile`) | The address it binds. Loopback outside a container; the container's network inside one. |
| `management.endpoints.web.exposure.include` | `health,prometheus,info` | same | The only Actuator endpoints served. `/actuator` (discovery) is off. |

- The management listener serves `GET /actuator/health`, `/actuator/health/liveness`,
  `/actuator/health/readiness`, `/actuator/prometheus` and `/actuator/info`, without credentials.
  Health shows its details and components there (ruling X-17). Info shows the build coordinates
  and version only (`management.info.build.enabled`; the build time is excluded so the jar stays
  reproducible).
- It is a child application context that runs no application filter and no API controller: any
  `/v1/...` path, and any Actuator endpoint that is not exposed, answers 404 there.
- The public listener (`server.port`, 8080) serves no Actuator path at all: without an API key every
  `/actuator/...` path answers 401 (default-deny, ADR-016), with a key 404. The former
  unauthenticated health-probe exemption of the public listener was removed (ruling X-07).
- Port 9090 has no authentication of its own. Never publish it to the host or the internet.
  `docker-compose.yml` publishes only 8080; network policy (remediation step R8.3) is the access
  control on shared hosts. Project API keys are tenant credentials, not operator credentials, and
  are never accepted as management credentials.

Prometheus scrape configuration for a scraper on the same private network as the backend
container (the Compose network `hookrelay`, where the service name resolves):

```yaml
scrape_configs:
  - job_name: hookrelay
    metrics_path: /actuator/prometheus
    scrape_interval: 15s
    static_configs:
      - targets: ["backend:9090"]
```

Outside a container the listener binds loopback, so a local scrape is
`curl -s http://127.0.0.1:9090/actuator/prometheus`.

## Catalogue

Prometheus names are Micrometer's renderings: dots become underscores, counters end in `_total`,
timers in `_seconds` (with `_count`, `_sum`, `_max`, and `_bucket` when they keep a histogram),
and a base unit is appended to gauges that declare one. Every series also carries the common tag
`application="hookrelay-api"`.

### Ingestion and admission

| Meter (Micrometer name) | Prometheus name | Type | Tags (bounded values) | Emitted where | Use |
|---|---|---|---|---|---|
| `hookrelay.events.ingested` | `hookrelay_events_ingested_total` | counter | `outcome` = `created`, `duplicate`, `conflict` | `EventIngestionService.accept`, after the transaction completed (created and duplicate after the commit, conflict after the rollback) | ingest rate, idempotency conflicts |
| `hookrelay.auth.requests` | `hookrelay_auth_requests_total` | counter | `outcome` = `authenticated`, `unauthenticated`, `rate_limited`, `unavailable` | `ApiKeyAuthenticationFilter` (401, 429 and 503 answers; 400 path rejections are not counted) | credential stuffing, quota pressure, database unavailability at admission |
| `hookrelay.auth.last_used_write_failures` | `hookrelay_auth_last_used_write_failures_total` | counter | none | `ApiKeyAuthService` (remediation step R5.3) | an unwritable `api_keys` table |

### Outbox

| Meter (Micrometer name) | Prometheus name | Type | Tags (bounded values) | Emitted where | Use |
|---|---|---|---|---|---|
| `hookrelay.outbox.backlog` | `hookrelay_outbox_backlog` | gauge | `status` = `PENDING`, `IN_FLIGHT` | `OutboxPublisher` backlog sample (R5.1a), saturating above 100,000, NaN before a sample | backlog depth |
| `hookrelay.outbox.oldest_unpublished_age_seconds` | `hookrelay_outbox_oldest_unpublished_age_seconds` | gauge | none | same sample; seconds since the oldest unpublished row was created (R5.4b, finding F4) | publish lag alert; grows during a broker outage |
| `hookrelay.outbox.published` | `hookrelay_outbox_published_total` | counter | none | `OutboxPublisher`, rows confirmed by the broker and marked published | publish throughput |
| `hookrelay.outbox.publish_failures` | `hookrelay_outbox_publish_failures_total` | counter | `reason` = `negative_confirm`, `unroutable_return`, `confirm_timeout`, `send_failed`, `lease_lost` | `OutboxPublisher`, every row that is not published (audit L-07) | publish failure ratio by cause |
| `hookrelay.outbox.batch` | `hookrelay_outbox_batch_seconds` | timer | none | `OutboxPublisher`, send, confirm wait and mark of one batch | broker latency |

### Fan-out

| Meter (Micrometer name) | Prometheus name | Type | Tags (bounded values) | Emitted where | Use |
|---|---|---|---|---|---|
| `hookrelay.fanout.messages` | `hookrelay_fanout_messages_total` | counter | `outcome` = `created`, `duplicate`, `rejected`, `transient_failure`, `acknowledgement_failure`, `contention_requeued`, `rejection_record_failure`, `requeue_count_evicted` | `FanoutConsumer` | fan-out rate and failures |
| `hookrelay.fanout.rejections` | `hookrelay_fanout_rejections_total` | counter | `reason` = `MALFORMED`, `TOO_LARGE`, `UNKNOWN_IDENTITY`, `METADATA_MISMATCH`, `HISTORICAL_EVENT`, `UNSUPPORTED_SCHEMA_VERSION`, `INVARIANT_FAILURE`, `CONTENTION_EXHAUSTED` | `FanoutConsumer.reject`, after the durable `fanout_rejections` record (R5.5, audit M-18); the reason of every `outcome=rejected` | rejected notifications, alert on any increase |
| `hookrelay.fanout.paused` | `hookrelay_fanout_paused` | gauge 0/1 | none | `FanoutConsumer`, 1 while the listener container is paused after an infrastructure failure | consumer paused alert |
| `hookrelay.fanout.recipients` | `hookrelay_fanout_recipients` (`_count`, `_sum`, `_max`) | distribution summary | none | `EventFanoutService.process`, after a fan-out committed | fan-out size |

### Scheduled loops

| Meter (Micrometer name) | Prometheus name | Type | Tags (bounded values) | Emitted where | Use |
|---|---|---|---|---|---|
| `hookrelay.scheduler.loop.duration` | `hookrelay_scheduler_loop_duration_seconds` | timer | `loop` = `outbox`, `dispatch`, `lease_recovery`, `horizon_expiry` | around each loop's tick: `OutboxPublisher.scheduledPublish` (one round), `DeliveryDispatcher.pollAndDispatch` (the claim of a dispatch round, not the bounded wait before it), `recoverExpiredLeases` (with endpoint reconciliation and the deleted-endpoint sweep), `expireHorizon` | loop starvation (audit H-03) |
| `hookrelay.scheduler.loop.failures` | `hookrelay_scheduler_loop_failures_total` | counter | `loop` | same; a tick that hit a failure, whether it was logged and absorbed (a failed claim or housekeeping batch) or propagated (an outbox round) | loop exceptions |
| `hookrelay.scheduler.loop.last_success` | `hookrelay_scheduler_loop_last_success_seconds` | gauge (epoch seconds) | `loop` | same; the end of the last tick without a failure, 0 before the first | stalled loop alert |

The retention job (`RetentionJob.scheduledRun`, the fifth loop) is not part of these meters: its
own `hookrelay.retention.run` timer already measures each run, and a stalled retention job shows
as a run count that stops increasing.

### Dispatch and delivery

| Meter (Micrometer name) | Prometheus name | Type | Tags (bounded values) | Emitted where | Use |
|---|---|---|---|---|---|
| `hookrelay.dispatcher.claimed` | `hookrelay_dispatcher_claimed_total` | counter | none | `DeliveryDispatcher`, deliveries claimed, after the claim committed | dispatch throughput |
| `hookrelay.dispatcher.rejections` | `hookrelay_dispatcher_rejections_total` | counter | `reason` = `WORKER_SATURATED` | `DeliveryDispatcher`, a claim the worker pool refused and handed back (impossible by construction, decision D-01) | invariant breach |
| `hookrelay.delivery.attempts` | `hookrelay_delivery_attempts_total` | counter | `outcome` = an `AttemptOutcome` (`SUCCEEDED`, `RETRYABLE_FAILURE`, `PERMANENT_FAILURE`); `status_class` = `1xx` to `5xx` or `none`; `error_code` = a code of the vocabulary below, `other` or `none` | `DeliveryWorker.process`, every attempt sent, recorded after its finish transaction, also when finishing it failed | success and failure rates by cause |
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
| `hookrelay.retention.deleted` | `hookrelay_retention_deleted_total` | counter | `table` = one of the 12 retention tables | `RetentionJob` (remediation step R5.2) | retention throughput |
| `hookrelay.retention.blocked` | `hookrelay_retention_blocked_total` | counter | `reason` = `active_deliveries`, `unpublished_outbox`, `missing_fanout`, `young_replay_audit` | `RetentionJob`, rows past their age that were kept, counted once per run | purge blocked alert |
| `hookrelay.retention.run` | `hookrelay_retention_run_seconds` | timer | none | `RetentionJob`, one run | retention health |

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
  `reason`, `loop`, `status`, `operation`, `table`, and the common `application`.
- Every value comes from a closed set: an enum constant, a fixed code, or the output of
  `HookRelayMeters.statusClass` (`1xx` to `5xx`, `none`) or `HookRelayMeters.errorCode` (a code of
  the vocabulary, `other` for anything else, `none` for no code).
- Never a tenant, project, organization, endpoint, event, delivery or attempt identifier, a URL, a
  host, an API key, an exception message or any customer-provided string (AGENTS.md 7.5 and 14).
  Per-tenant views come from SQL and the read APIs (remediation step R7.1).
- Backstops: `MetricsConfiguration` adds, for every catalogue meter, Micrometer's
  `maximumAllowableTags` filters that let at most 64 `error_code`, 32 `reason` and 8 `status_class`
  values through and deny the meter of any further value, logging one WARN per meter and key (never
  the value). The bounds apply per meter name: the `reason` vocabularies of all meters together
  exceed 32, each meter's own does not.
- `http.server.requests` keeps Spring Boot's templated `uri` tag; it is not a `hookrelay.*` meter.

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

## Verification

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
