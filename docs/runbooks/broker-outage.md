# Broker outage

First-response runbook for a backend that has lost RabbitMQ (remediation steps R6.3 and R8.6).

## Trigger

- `HookRelayBrokerDisconnected`: `hookrelay_broker_connected == 0` for 2 minutes on an instance.
- Usually followed by `HookRelayOutboxBacklogAgeWarning` and `HookRelayOutboxPublishFailureRatio`
  (see [outbox-backlog.md](outbox-backlog.md)).

## Severity

Critical. Readiness deliberately ignores RabbitMQ (ADR-022, R6.2): the API keeps answering
`202 Accepted` and commits every event with its outbox row in PostgreSQL, but nothing is published
or fanned out, so no new delivery is created until the broker is back. Nothing is lost; delivery is
delayed by the outage.

## Diagnosis

```promql
hookrelay_broker_connected
rabbitmq_connections{job="hookrelay-backend"}
up{job="rabbitmq"}
max by (status) (hookrelay_outbox_backlog)
max(hookrelay_outbox_oldest_unpublished_age_seconds)
sum by (reason) (increase(hookrelay_outbox_publish_failures_total[15m]))
```

Broker state, listeners and alarms (a memory or disk alarm blocks publishers without closing the
connection):

```shell
docker compose ps rabbitmq
docker compose exec -T rabbitmq rabbitmq-diagnostics -q status
docker compose exec -T rabbitmq rabbitmq-diagnostics -q alarms
docker compose exec -T rabbitmq rabbitmqctl list_queues name messages_ready messages_unacknowledged consumers
docker compose logs --since 30m --tail 200 rabbitmq
```

The outbox rows waiting for the broker:

```sql
SELECT status, count(*), min(created_at) AS oldest_created_at FROM outbox_messages WHERE status <> 'PUBLISHED' GROUP BY status;
```

## Actions

1. If the broker container is down, start it: `docker compose up -d rabbitmq`. The backend
   reconnects on its own; do not restart the backend for a broker outage.
2. A disk or memory alarm: free space (see [disk-full.md](disk-full.md)) or raise the limit; the
   alarm clears by itself and publishing resumes.
3. Credentials rejected after a change: restore the previous `RABBITMQ_DEFAULT_USER` and
   `RABBITMQ_DEFAULT_PASS` of the deployment, then recreate the backend so that it gets them:
   `docker compose up -d --no-deps backend`. A `docker compose restart backend` keeps the rejected
   credentials, and `--no-deps` leaves the broker and the other services alone.
4. Leave the outbox alone: rows stay `PENDING` and the publisher drains them after the broker is
   back (about 2,400 rows per second per instance on the reference laptop, R5.4b). Rows that could
   not reach the broker are due again at once, so the drain starts with the first poll after the
   backend reconnects. Rows the broker answered with a failure (`negative_confirm`,
   `unroutable_return`, `confirm_timeout`) and a row whose own send failed keep their backoff of up
   to 60 s.

5. **The broker lost its data** (volume damaged, queue deleted, node replaced): events that the
   outbox marked `PUBLISHED` but that were never fanned out are missing from the broker, including
   events published **before** the broker loss whose notifications were still waiting in RabbitMQ
   when data was lost. Re-queue them. This is safe because fan-out is idempotent on the
   `event_fanouts` primary key (a duplicate notification is dropped) and delivery is at-least-once.
   Wait until more than 60 seconds have elapsed since the last known broker data loss. If the
   loss time is uncertain, wait more than 60 seconds from when you confirmed the loss. The
   queries exclude publications from the last 60 seconds, so running them sooner can miss
   notifications published just before the loss. Then count every candidate the update will touch,
   and inspect the projects with the most candidates and the oldest publish timestamps before
   re-queuing them. The per-project preview shows at most 100 projects; the total covers all of
   them, so compare it with the row count the update reports:

   ```sql
   SELECT count(*) AS candidates, count(DISTINCT o.project_id) AS projects, min(o.published_at) AS oldest_published_at FROM outbox_messages o WHERE o.message_type = 'EVENT_INGESTED' AND o.status = 'PUBLISHED' AND o.created_at >= '2026-12-01T00:00:00Z' AND o.published_at < clock_timestamp() - interval '60 seconds' AND NOT EXISTS (SELECT 1 FROM event_fanouts f WHERE f.project_id = o.project_id AND f.event_id = o.aggregate_id) AND NOT EXISTS (SELECT 1 FROM fanout_rejections r WHERE r.project_id = o.project_id AND r.event_id = o.aggregate_id);
   ```

   ```sql
   SELECT o.project_id, count(*) AS candidates, min(o.published_at) AS oldest_published_at FROM outbox_messages o WHERE o.message_type = 'EVENT_INGESTED' AND o.status = 'PUBLISHED' AND o.created_at >= '2026-12-01T00:00:00Z' AND o.published_at < clock_timestamp() - interval '60 seconds' AND NOT EXISTS (SELECT 1 FROM event_fanouts f WHERE f.project_id = o.project_id AND f.event_id = o.aggregate_id) AND NOT EXISTS (SELECT 1 FROM fanout_rejections r WHERE r.project_id = o.project_id AND r.event_id = o.aggregate_id) GROUP BY o.project_id ORDER BY candidates DESC LIMIT 100;
   ```

   ```sql
   -- DANGEROUS: mutates state
   UPDATE outbox_messages o SET status = 'PENDING', available_at = now(), published_at = NULL, locked_by = NULL, locked_until = NULL WHERE o.message_type = 'EVENT_INGESTED' AND o.status = 'PUBLISHED' AND o.created_at >= '2026-12-01T00:00:00Z' AND o.published_at < clock_timestamp() - interval '60 seconds' AND NOT EXISTS (SELECT 1 FROM event_fanouts f WHERE f.project_id = o.project_id AND f.event_id = o.aggregate_id) AND NOT EXISTS (SELECT 1 FROM fanout_rejections r WHERE r.project_id = o.project_id AND r.event_id = o.aggregate_id);
   ```

   Replace `'2026-12-01T00:00:00Z'` with the deployment's `FANOUT_ACCEPT_EVENTS_FROM` (UTC) — **do
   not** cut off at the broker-loss timestamp, or queued notifications published before the outage
   will be missed. Retention purges `PUBLISHED` outbox rows older than 24 hours
   (`hookrelay.retention.outbox-published-age`, [configuration.md](../configuration.md)) **only once
   an `event_fanouts` row exists**, so unfanned `PUBLISHED` outbox rows remain in `outbox_messages`;
   note that `fanout_rejections` records are purged after 30 days
   (`hookrelay.retention.fanout-rejection-age`), so check `oldest_published_at` first to ensure old
   rejected events ([broker-dlq-growth.md](broker-dlq-growth.md)) are not swept in. Events whose
   outbox row is no longer present cannot have outbox rows recreated manually (the envelope version
   must match the running build). Never delete
   outbox rows. After a broker restore, re-apply the policies:
   `docker compose -f deploy/compose.prod.yml exec -T rabbitmq rabbitmqctl -q import_definitions /etc/rabbitmq/definitions.json`
   (the topology itself is redeclared by the backend on start).

## Verification

- After step 5, wait for the outbox to drain and rerun the candidate query. If it still returns
  candidates, review the oldest publish timestamp as in step 5, rerun the re-queue update for
  eligible rows, and check again. Recovery is complete when the candidate query returns no rows.
- `hookrelay_broker_connected` is 1 and `HookRelayBrokerDisconnected` resolves.
- `max(hookrelay_outbox_oldest_unpublished_age_seconds)` falls back under 120 s.
- The deliveries of the outage then drain: fan-out creates them all once the outbox is published,
  due at once, and one attempt in flight per endpoint with the project start rate works through
  them, so `max(hookrelay_delivery_due)` falls over minutes and `HookRelayDispatchLagWarning` may
  ticket meanwhile. `HookRelayDispatchLagCritical` does not page while that backlog drains (game day
  R9.2-D5); if it pages, the drain stopped, a delivery has been stuck since before the broker
  came back, or the drain still lags 30 minutes after the return: follow
  [dispatcher-stalled.md](dispatcher-stalled.md).
- The fan-out listener logs a message whose acknowledgement the outage cut off at WARN, `Fan-out
  could not settle a message with the broker`, and counts it as
  `hookrelay_fanout_messages_total{outcome="acknowledgement_failure"}`: the broker redelivers it,
  and after a committed fan-out the redelivery counts as `duplicate`. An ERROR line of
  `FanoutConsumer` is not part of an outage (game day R9.2-D9).
- The queue policies are still effective: `rabbitmqctl list_queues name policy` in the `rabbitmq`
  container lists `hookrelay-events` and `hookrelay-dlq`. If not, re-import them. On the beta host:
  `docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml exec -T rabbitmq rabbitmqctl -q import_definitions /etc/rabbitmq/definitions.json`
  (the beta Compose project has no `rabbitmq-definitions` service). In the local development stack:
  `docker compose up rabbitmq-definitions`.

## Rollback

Nothing to roll back for a restart. A broker configuration change is reverted by restoring the
previous `config/rabbitmq/` files, then restarting `rabbitmq` for `rabbitmq-management.conf` and
re-importing the policies of `definitions.json`, because a broker restart does not re-import them.
On the beta host: `docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml exec -T rabbitmq rabbitmqctl -q import_definitions /etc/rabbitmq/definitions.json`
(as `deploy/bin/deploy.sh` does). In the local development stack:
`docker compose up rabbitmq-definitions`.

## Escalation

Escalate to the HookRelay maintainer when the broker is not back within 30 minutes, when the
oldest unpublished row passes 900 s (`HookRelayOutboxBacklogAgeCritical`), or when the broker's
data volume is damaged. Paging and contacts: [incident-response.md](incident-response.md#alert-routing-and-paging).
