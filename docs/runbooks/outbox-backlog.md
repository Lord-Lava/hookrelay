# Outbox backlog

First-response runbook for accepted events that are not published in time (remediation steps R6.3 and R8.6).

## Trigger

- `HookRelayOutboxBacklogAgeWarning`: the oldest unpublished outbox row is older than 120 s for
  5 minutes.
- `HookRelayOutboxBacklogAgeCritical`: older than 900 s for 5 minutes.
- `HookRelayOutboxPublishFailureRatio`: more than 10 % of publish attempts fail for 10 minutes.

## Severity

Warning at 120 s or a high failure ratio, critical at 900 s. The events are durable (the API
answered 202 only after the commit), but their webhooks are delayed by at least the backlog age.

## Diagnosis

```promql
max by (status) (hookrelay_outbox_backlog)
max(hookrelay_outbox_backlog_delayed)
max(hookrelay_outbox_oldest_unpublished_age_seconds)
sum by (reason) (rate(hookrelay_outbox_publish_failures_total[5m]))
sum(rate(hookrelay_outbox_published_total[5m]))
hookrelay_broker_connected
time() - hookrelay_scheduler_loop_last_success_seconds{loop="outbox"}
```

`hookrelay_outbox_backlog_delayed` counts the PENDING rows that wait out a publish backoff; the
rest of `PENDING` is due and waits only for the publisher. Failure reasons: `send_failed` and
`confirm_timeout` point at the broker
([broker-outage.md](broker-outage.md)); `negative_confirm` at a full main queue (its
`reject-publish` bound: fan-out is slow or paused, see [fanout-paused.md](fanout-paused.md));
`unroutable_return` at a missing queue or binding; `lease_lost` at publisher rounds slower than
their lease.

The backlog in PostgreSQL:

```sql
SELECT status, count(*), min(created_at) AS oldest_created_at, max(publish_attempts) AS most_attempts FROM outbox_messages WHERE status <> 'PUBLISHED' GROUP BY status;
SELECT last_error, count(*) FROM outbox_messages WHERE status <> 'PUBLISHED' GROUP BY last_error ORDER BY count(*) DESC LIMIT 10;
SELECT project_id, count(*) FROM outbox_messages WHERE status <> 'PUBLISHED' GROUP BY project_id ORDER BY count(*) DESC LIMIT 10;
```

Queue depth of the main queue against its bound:

```shell
docker compose exec -T rabbitmq rabbitmqctl list_queues name messages_ready messages_unacknowledged consumers policy
```

## Actions

1. Broker unreachable: follow [broker-outage.md](broker-outage.md).
2. Main queue full (`negative_confirm`): fan-out is not consuming; follow
   [fanout-paused.md](fanout-paused.md). The outbox keeps the rows until the queue has room.
3. The outbox loop has not ticked (`HookRelaySchedulerLoopStalled{loop="outbox"}`): restart the
   instance (`docker compose restart backend`).
4. Sustained ingest above one instance's drain rate: add an instance (R8.3 topology). Do not edit
   `outbox_messages` by hand.

5. Rollback levers of the publisher (R5.4b): `hookrelay.outbox.max-immediate-polls` (default 4)
   and the poll interval; set them back to the defaults of [configuration.md](../configuration.md)
   and recreate the backend (`docker compose up -d --no-deps backend`) if a tuning change made
   things worse.

## Verification

- `max(hookrelay_outbox_oldest_unpublished_age_seconds)` is under 120 s and both age alerts resolve.
- The first SQL query above returns no `IN_FLIGHT` rows older than a minute and a falling
  `PENDING` count.

## Rollback

Restarts and added instances need no rollback; remove an added instance once the backlog is gone.

## Escalation

Escalate to the HookRelay maintainer when the critical alert fires, when the backlog grows for
30 minutes with the broker connected, or when `unroutable_return` appears (a topology defect). Paging and contacts: [incident-response.md](incident-response.md#alert-routing-and-paging).
