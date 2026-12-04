# Incident response

Procedure runbook for running an incident (remediation step R6.3 stub; R8.6 completes the incident
process, roles and communication templates).

## Trigger

- Any `critical` alert of `deploy/alerts/hookrelay.rules.yml` that is not resolved by its runbook
  within 15 minutes, several alerts at once, a suspected security issue (a leaked key or secret,
  forged notifications, cross-tenant data), or a customer report of missing or duplicated webhooks
  across projects.

## Severity

Set by the worst customer impact: critical when events are not accepted or not delivered for many
projects, or for any security incident; warning otherwise (severity policy in
[README.md](README.md)).

## Diagnosis

What is firing and since when:

```promql
ALERTS{alertstate="firing"}
count by (severity) (ALERTS{alertstate="firing"})
up{job=~"hookrelay-backend|rabbitmq"}
sum by (outcome) (rate(hookrelay_events_ingested_total[5m]))
max(hookrelay_outbox_oldest_unpublished_age_seconds)
max(hookrelay_delivery_due_oldest_age_seconds)
```

```shell
curl -s http://127.0.0.1:9091/api/v1/alerts
curl -s http://127.0.0.1:9093/api/v2/alerts
docker compose ps
```

The state of the pipeline in PostgreSQL:

```sql
SELECT status, count(*) FROM deliveries GROUP BY status ORDER BY status;
SELECT status, count(*), min(created_at) FROM outbox_messages WHERE status <> 'PUBLISHED' GROUP BY status;
```

## Actions

1. Name an incident lead and keep a timeline (UTC) of observations and actions.
2. Follow the runbook of the first alert that fired; it is usually the cause, later alerts are
   consequences (broker outage before outbox backlog, database outage before fan-out paused).
3. Preserve evidence before restarts: `docker compose logs --no-color > incident-logs.txt` (logs
   hold no payloads or secrets by design, but treat them as internal).
4. Security incidents: revoke first ([api-key-compromise.md](api-key-compromise.md)), then
   investigate; [secret-compromise.md](secret-compromise.md) (remediation step R8.4) covers signing keys and credentials.

Procedure completed by R8.6 (roles, severity declaration, customer communication, post-incident
review).

## Verification

- No critical alert is firing, ingestion, publishing and dispatch metrics are back to normal, and
  the customer-reported symptom is gone.

## Rollback

Undo each action with the rollback section of the runbook that prescribed it. Procedure completed
by R8.6.

## Escalation

The incident lead escalates to the HookRelay maintainer for every critical incident and every
security incident. The paging route and contacts are defined by R8.6.
