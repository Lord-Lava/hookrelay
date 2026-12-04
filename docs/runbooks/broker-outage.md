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
   back (about 2,400 rows per second per instance on the reference laptop, R5.4b).

5. **The broker lost its data** (volume damaged, queue deleted, node replaced): events that the
   outbox marked `PUBLISHED` but that were never fanned out are missing from the broker. Re-queue
   them. This is safe because fan-out is idempotent on the `event_fanouts` primary key (a duplicate
   notification is dropped) and delivery is at-least-once. First count them, then re-queue them:

   ```sql
   SELECT count(*) FROM outbox_messages o WHERE o.status = 'PUBLISHED' AND o.published_at >= '2026-01-01T00:00:00Z' AND NOT EXISTS (SELECT 1 FROM event_fanouts f WHERE f.project_id = o.project_id AND f.event_id = o.aggregate_id);
   ```

   ```sql
   -- DANGEROUS: mutates state
   UPDATE outbox_messages o SET status = 'PENDING', available_at = now(), locked_by = NULL, locked_until = NULL WHERE o.status = 'PUBLISHED' AND o.published_at >= '2026-01-01T00:00:00Z' AND NOT EXISTS (SELECT 1 FROM event_fanouts f WHERE f.project_id = o.project_id AND f.event_id = o.aggregate_id);
   ```

   Replace the example timestamp with the start of the loss window (UTC) before running the
   statement. The retention job purges `PUBLISHED` outbox rows after 24 hours
   (`hookrelay.retention.outbox-published-age`, [configuration.md](../configuration.md)), so this
   recovers only events published within that window. Events accepted earlier are in `events`
   but have no outbox row: re-creating their outbox rows is a code change (the envelope version
   must match the running build) and is recorded as a gap, not an operator procedure. Never delete
   outbox rows. After a broker restore, re-apply the policies:
   `docker compose -f deploy/compose.prod.yml exec -T rabbitmq rabbitmqctl -q import_definitions /etc/rabbitmq/definitions.json`
   (the topology itself is redeclared by the backend on start).

## Verification

- After step 5, the first query above returns 0 once the outbox has drained (re-run it).
- `hookrelay_broker_connected` is 1 and `HookRelayBrokerDisconnected` resolves.
- `max(hookrelay_outbox_oldest_unpublished_age_seconds)` falls back under 120 s.
- The queue policies are still effective: `docker compose exec -T rabbitmq rabbitmqctl list_queues name policy`
  lists `hookrelay-events` and `hookrelay-dlq`; otherwise re-run the `rabbitmq-definitions` service
  (`docker compose up rabbitmq-definitions`).

## Rollback

Nothing to roll back for a restart. A broker configuration change is reverted by restoring the
previous `config/rabbitmq/` files, then restarting `rabbitmq` for `rabbitmq-management.conf` and
re-running `docker compose up rabbitmq-definitions` for the policies of `definitions.json` (a
broker restart does not re-import them).

## Escalation

Escalate to the HookRelay maintainer when the broker is not back within 30 minutes, when the
oldest unpublished row passes 900 s (`HookRelayOutboxBacklogAgeCritical`), or when the broker's
data volume is damaged. Paging and contacts: [incident-response.md](incident-response.md#alert-routing-and-paging).
