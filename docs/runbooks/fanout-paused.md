# Fan-out paused

First-response runbook for a paused fan-out consumer (remediation steps R6.3 and R8.6).

## Trigger

- `HookRelayFanoutPaused`: `hookrelay_fanout_paused == 1` for 5 minutes on an instance.
- Symptoms: `hookrelay.events.ingested.v1` grows, no new deliveries are created, and later
  `HookRelayOutboxPublishFailureRatio` with `negative_confirm` once the queue reaches its bound.

## Severity

Warning. The consumer pauses after an infrastructure failure (the database cannot be reached,
is shutting down or out of resources, or stopped answering for longer than
`DB_SOCKET_TIMEOUT_SECONDS`; an acknowledgement failed; or a rejection could not be recorded) and
retries itself with a backoff of 1 to 60 seconds. Notifications stay in the queue; nothing is lost,
delivery is delayed.

## Diagnosis

```promql
hookrelay_fanout_paused
max_over_time(hookrelay_fanout_paused[15m])
sum by (outcome) (increase(hookrelay_fanout_messages_total[15m]))
rabbitmq_detailed_queue_messages_ready{queue="hookrelay.events.ingested.v1"}
hikaricp_connections_pending
```

The cause is in the `Fan-out paused; retrying consumer in ... ms` WARN lines and the lines before
them. `Fan-out could not settle a message with the broker (<reason>)` is an acknowledgement,
requeue or reject that did not reach the broker (`outcome="acknowledgement_failure"`): the reason
names what closed and the AMQP reply code, `broker unreachable` or the AMQP exception's type; the
message is redelivered once the consumer reconnects, and after a committed fan-out the redelivery
counts as `duplicate` (game day R9.2-D9):

```shell
docker compose logs --since 30m backend | grep -E "Fan-out paused|FanoutConsumer" | tail -50
docker compose exec -T rabbitmq rabbitmqctl list_queues name messages_ready messages_unacknowledged consumers
```

Database health, the most common cause:

```sql
SELECT state, wait_event_type, count(*) FROM pg_stat_activity WHERE datname = 'hookrelay' GROUP BY state, wait_event_type ORDER BY count(*) DESC;
SELECT reason, count(*), max(rejected_at) FROM fanout_rejections WHERE rejected_at > now() - interval '1 hour' GROUP BY reason;
```

## Actions

1. Database unavailable or the pool exhausted: follow [database-outage.md](database-outage.md);
   the consumer resumes on its own afterwards.
2. To stop fan-out deliberately (for example during a database repair), set `FANOUT_ENABLED=false`
   in the deployment's `.env` and recreate the backend so that the container gets the new value:
   `docker compose up -d --no-deps backend` (`docker compose restart backend` keeps the old
   environment; an empty or unset value means the default, `false`). Notifications wait in the
   bounded queue, and the outbox keeps whatever the queue refuses.
3. If the consumer stays paused after the cause is gone and the configuration is unchanged,
   restart the instance (`docker compose restart backend`).

## Verification

- `hookrelay_fanout_paused` is 0 and `hookrelay_fanout_messages_total{outcome="created"}` increases.
- `rabbitmq_detailed_queue_messages_ready{queue="hookrelay.events.ingested.v1"}` falls.

## Rollback

Set `FANOUT_ENABLED=true` again, keeping the deployment's reviewed `FANOUT_ROLLOUT_REVIEWED=true`
and its `FANOUT_ACCEPT_EVENTS_FROM` instant (startup fails without both), and recreate the backend:
`docker compose up -d --no-deps backend`.

## Escalation

Escalate to the HookRelay maintainer when fan-out stays paused for 30 minutes with a healthy
database, or when the main queue reaches its bound. Paging and contacts: [incident-response.md](incident-response.md#alert-routing-and-paging).
