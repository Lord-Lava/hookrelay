# Broker outage

First-response runbook for a backend that has lost RabbitMQ (remediation step R6.3 stub; R8.6
completes the procedure).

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

Procedure completed by R8.6 (broker host failure, queue recovery, policy re-import).

## Verification

- `hookrelay_broker_connected` is 1 and `HookRelayBrokerDisconnected` resolves.
- `max(hookrelay_outbox_oldest_unpublished_age_seconds)` falls back under 120 s.
- The queue policies are still effective: `docker compose exec -T rabbitmq rabbitmqctl list_queues name policy`
  lists `hookrelay-events` and `hookrelay-dlq`; otherwise re-run the `rabbitmq-definitions` service
  (`docker compose up rabbitmq-definitions`).

## Rollback

Nothing to roll back for a restart. A broker configuration change is reverted by restoring the
previous `config/rabbitmq/` files, then restarting `rabbitmq` for `rabbitmq-management.conf` and
re-running `docker compose up rabbitmq-definitions` for the policies of `definitions.json` (a
broker restart does not re-import them). Procedure completed by R8.6.

## Escalation

Escalate to the HookRelay maintainer when the broker is not back within 30 minutes, when the
oldest unpublished row passes 900 s (`HookRelayOutboxBacklogAgeCritical`), or when the broker's
data volume is damaged. The paging route is defined by R8.6.
