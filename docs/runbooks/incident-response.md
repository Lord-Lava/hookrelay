# Incident response

Procedure runbook for running an incident (remediation steps R6.3 and R8.6).

## Trigger

- Any `critical` alert of `deploy/alerts/hookrelay.rules.yml` that is not resolved by its runbook
  within 15 minutes, several alerts at once, a suspected security issue (a leaked key or secret,
  forged notifications, cross-tenant data), or a customer report of missing or duplicated webhooks
  across projects.
- A notification from Healthchecks.io that a host's check is down: the always-firing
  `HookRelayAlertingHeartbeat` (ADR-040) has not pinged for 15 minutes, so that host's alerts may
  be silent too ([Dead man's switch (Healthchecks.io)](#dead-mans-switch-healthchecksio)).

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

HookRelay is run by one operator in the private beta, the maintainer, who holds every role below.
The roles stay separate in the writing so that a second responder can take one over.

### Support levels (private beta)

This is what the beta promises and what it does not. No alert is staffed around the clock.

| Severity | Examples | Acknowledge | First update to affected customers |
|---|---|---|---|
| SEV1 | no event accepted or no delivery leaves the platform for all projects; suspected breach or cross-tenant exposure | within 1 hour during business hours; best effort outside them | within 2 hours of acknowledging |
| SEV2 | one project degraded, backlog or dead letters growing, one runbook alert that does not resolve | within 4 business hours | within 1 business day |
| SEV3 | single failed delivery, cosmetic or documentation defect | next business day | on resolution |

There is **no 24/7 coverage, no on-call rotation and no uptime or recovery commitment** in the
beta. A page reaches the maintainer through the configured receiver (on the beta today, GitHub's
e-mail about a failed beta host check, [Alert routing and paging](#alert-routing-and-paging)); if the
maintainer is asleep or away, the incident waits. These targets are proposed values for the maintainer to confirm (see
the report of remediation step R8.6, "PROPOSED maintainer decisions"); paid production adds a
second responder and a staffed rotation.

### Roles

- **Incident commander**: declares the severity, decides what is done and when to stop. Alone, the
  commander does the next three roles in turn and writes down which one is being played.
- **Operator**: runs the commands of the runbooks; one change at a time, each noted in the timeline.
- **Communicator**: writes the customer messages below.
- **Scribe**: keeps the timeline.

### Declare and run

1. Declare a severity from the table (SEV1 for any security suspicion) and open the timeline. All
   times are UTC.
2. Follow the runbook of the first alert that fired; later alerts are usually consequences
   (broker outage before outbox backlog, database outage before fan-out paused). The alert to
   runbook table is in [README.md](README.md#alert-to-runbook-mapping).
3. Stop the bleeding before diagnosing deeply: roll back a bad release
   ([deploy-rollback-rollforward.md](deploy-rollback-rollforward.md)), disable one misbehaving
   endpoint ([delivery-retry-storm.md](delivery-retry-storm.md)), or pause the dispatcher.
4. Security incidents: revoke first ([api-key-compromise.md](api-key-compromise.md)), then
   investigate; [secret-compromise.md](secret-compromise.md) covers signing keys and credentials,
   [signing-master-key-rotation.md](signing-master-key-rotation.md) the rotation. Data loss or
   corruption: [restore-from-backup.md](restore-from-backup.md).
5. Never repair state by editing `deliveries` or `delivery_attempts`: leases and statuses are fenced
   and recovery is a code path. Never delete outbox rows or WAL.

### Evidence rules

Capture before restarting: `docker compose logs --no-color --since 2h backend > incident-backend.log`
and the output of the Diagnosis queries. Logs hold no payloads or secrets by design, but they are
internal. **Never capture payload columns** (`events.payload`, `outbox_messages.payload`,
`event_fanouts.body`), destination URLs with credentials, API keys, signing secrets or heap dumps.
Share per-project figures only with that project.

### Timeline template

```text
2026-01-01T00:00Z  detected by <alert or report>; severity SEV2 declared
2026-01-01T00:05Z  runbook <name>: <action> -> <observation>
2026-01-01T00:40Z  mitigated: <what changed>; monitoring
2026-01-01T01:10Z  resolved: <verification result>
```

### Customer communication

There is no status-page tool in the beta (the choice is a PROPOSED maintainer decision); messages
go by e-mail to the registered project contacts.

```text
Subject: HookRelay incident: webhook delivery delayed
What happened: <one sentence, no internal names>.
Since when: <UTC time>.
Who is affected: <all projects | project names>.
What you need to do: <nothing | replay the dead letters between <time> and <time>>.
Next update: by <UTC time>.
```

Send an update at the promised time even if nothing changed, and a resolution message that states
the impact window, the number of events that were delayed or lost (zero is a statement to verify,
not assume) and whether any replay is needed.

### Alert routing and paging

| Source | Evaluated by | Notifies | Where it runs |
|---|---|---|---|
| Beta host check: the API answers 502, 503 or 504 (locked host or backend down), any other status than 401, a TLS or a DNS failure | `.github/workflows/beta-host-check.yml` on a GitHub-hosted runner, every 15 minutes ([observability.md, Host lock state](../observability.md#host-lock-state)) | GitHub's failed-workflow notification, by e-mail, to the user who last modified the workflow's cron line (the maintainer) | the beta, once the repository variable `BETA_API_HOST` is set (decision 5 of step R8.4b, APPROVED 2026-12-08); runbook [host-unlock.md](host-unlock.md) |
| `critical` rules of `deploy/alerts/` | the host's Prometheus (ADR-040) | Alertmanager receiver `page`: an e-mail with the subject `[HookRelay page] ...` to `HOOKRELAY_ALERT_SMTP_TO`, repeated every 4 hours, and again when resolved | every deployment host ([deploy/README.md, Monitoring](../../deploy/README.md#monitoring-adr-040)); on the staging host the receiver sends nothing (`HOOKRELAY_ALERT_RECEIVER=private`); locally the Compose profile `observability` (webhooks) |
| `warning` and `info` rules | the host's Prometheus | Alertmanager receiver `ticket`: an e-mail with the subject `[HookRelay ticket] ...`, repeated every 24 hours, and again when resolved | the same |
| `HookRelayAlertingHeartbeat` (always firing) | the host's Prometheus | Alertmanager receiver `heartbeat`: a ping to the host's Healthchecks.io check every 4 to 5 minutes, never an e-mail; Healthchecks.io notifies the maintainer when the pings stop | the beta host and production; on the staging host and locally the receiver pings nothing |

Alertmanager routes `critical` alerts to the `page` receiver and `warning` and `info` alerts to the
`ticket` receiver, and `HookRelayAlertingHeartbeat` only to the `heartbeat` receiver; the routing
lives in `deploy/observability/alertmanager.yml` and is the same on every host and in the local
profile. On the beta host and in production `page` and `ticket` send e-mail
through the SMTP relay of the environment file (Resend, TLS required, the password a rendered secret file);
`deploy.sh` refuses to deploy without it. On the staging host they send nothing and the alerts are
read in Alertmanager's API. Locally (profile `observability`) they are webhooks whose URL is read from
the git-ignored files `deploy/observability/alert-secrets/page-webhook-url` and `ticket-webhook-url`.
Four inhibition rules silence symptoms: `HookRelayHostLocked` (the beta host locked after a boot, step
R8.4b) silences every other HookRelay alert, `HookRelayTargetDown` every other one except
`HookRelayHostLocked` (neither silences `HookRelayAlertingHeartbeat`), `HookRelayBrokerDisconnected` silences the outbox-age, publish-failure and
fan-out-paused alerts, and `HookRelayDbPoolTimeouts` silences the dispatch-lag, scheduler,
lease-expiry and sampler alerts. Every alert carries the label `environment` (beta, staging or
production), so one mailbox can receive several hosts.

Accepted risk (ADR-040, Consequences): alert e-mail depends on Resend's availability and on the
shared Resend team's quota, and the dead man's switch does not detect a failing e-mail path; a
Resend outage silently drops alert e-mail. The planned mitigation (decision 47, accepted 2026-12-13) will
signal sustained e-mail notification failures to the Healthchecks.io check's `/fail`; until then
check `alertmanager_notifications_failed_total{integration="email"}` when alert mail seems quiet.

Known gaps. On-host monitoring dies with its host: a host that is off, locked or out of disk sends
nothing, and a locked host starts neither Alertmanager (its SMTP password is a tmpfs secret) nor
Grafana. The beta host check covers those cases from outside, but it sees only the API's answer: not a
failed backup job, not the sign-in or dashboard host, and not a locked host whose Caddy is down too (no
connection reads as the VM being off, which passes during the nightly auto-shutdown by design).
`HookRelayHostLocked` and `HookRelayHostStateMissing` need a node exporter that no host runs yet, so
they never fire, but the dead man's switch below reports a host that is off, locked or cut off
from outside. Alert e-mail depends on the SMTP provider: a relay outage, a revoked API key or a
blocked port shows up as `alertmanager_notifications_failed_total{integration="email"}` and in
Alertmanager's log, never as an alert mail, and the dead man's switch does not cover it (the
heartbeat is not mailed): send a test alert after every change to the e-mail settings
(deploy/README.md, Monitoring, "Test the email path"). Host memory is not monitored either: no node
exporter or cAdvisor runs; a follow-up of the R9.2 game day, G-A4.

### Dead man's switch (Healthchecks.io)

`HookRelayAlertingHeartbeat` (`deploy/alerts/hookrelay.rules.yml`, ADR-040) always fires.
Alertmanager routes it only to the `heartbeat` receiver: 10 seconds after it first arrives, then every
4 to 5 minutes. On the beta host and in production that receiver POSTs to the host's Healthchecks.io
ping URL. The URL is the secret file `alertmanager-heartbeat-url`, read at send time, and the body is
Alertmanager's default webhook message for the heartbeat alert (its labels and annotations, never
tenant data). Each host has its own check, which notifies the maintainer when no ping has arrived in
time, and again when the pings resume:

- production: a simple check, period 5 minutes, grace 10 minutes (a notification 15 minutes after
  the last ping);
- the beta host: a cron check, `*/5 4-18 * * *` in UTC, grace 10 minutes.

Healthchecks.io's notification emails are sent by Healthchecks.io itself, not by Resend, so the
notification address should not be a mailbox that depends on anything HookRelay operates.

The beta host shuts down every day at 19:00 UTC and is started by hand, so its check follows a
schedule (maintainer decision 2026-12-12): Healthchecks.io expects a ping at every cron time from
04:00 to 18:55 UTC and stays quiet from 19:00 until the next morning. If the host is not pinging by
04:10 UTC (the first cron time plus the grace time), the check goes down and notifies. A host
started outside the window simply keeps the check green. If you usually start the beta host later
than 04:00 UTC, move the cron's start hour in Healthchecks.io (for example `*/5 6-18 * * *`).
Production runs all day and keeps the simple check. Two cases need the check paused by hand in the
Healthchecks.io UI; a paused check resumes with the first ping after the next start:

- On a day the VM stays off, pause the check, or it goes down and notifies at 04:10 UTC.
- A manual deallocation inside 04:00 to 18:59 UTC makes the check go down as well, unless the check
  is paused right after the VM is off. Pausing it before the deallocation is undone by the next ping.

No inhibition rule targets the heartbeat. Every deployment's smoke check requires it to be active in
Alertmanager for `heartbeat`. On the staging host (`HOOKRELAY_ALERT_RECEIVER=private`) and locally
it is routed but pings nothing.

**What a "down" notification means:** the host's alert path is not working. It could be any of
these, and until it is found, every other alert of that host is unseen:

- the host is off or deallocated (the beta host shuts down every day at 19:00 UTC, which its
  schedule covers; a beta host not started by 04:10 UTC, or deallocated by hand during the day
  without pausing the check, is reported);
- the host is locked after a boot (Alertmanager does not start without its secrets);
- Prometheus or Alertmanager is down, or Prometheus does not reach Alertmanager;
- the firewall does not admit port 443;
- the ping URL is wrong or rotated;
- Healthchecks.io itself has a problem (its status page).

Work from the host outwards. `compose` is `docker compose --env-file deploy/.env.prod -f
deploy/compose.prod.yml`:

1. *Host.* Is the host on and unlocked? A planned stop of the beta host explains the notification:
   pause the check in Healthchecks.io before a planned deallocation of several days. A paused check
   resumes by itself with the next ping after the unlock. Otherwise start and unlock the host
   ([host-unlock.md](host-unlock.md)).
2. *Prometheus to Alertmanager.* Is the heartbeat active in Alertmanager, for `heartbeat`?

   ```shell
   compose ps prometheus alertmanager
   compose exec -T alertmanager amtool alert query alertname=HookRelayAlertingHeartbeat --alertmanager.url=http://127.0.0.1:9093
   compose exec -T prometheus wget -qO- http://127.0.0.1:9090/api/v1/alertmanagers
   ```

   No alert: Prometheus does not reach Alertmanager. Check the `obs` firewall rules
   (`deploy/egress/verify-egress.sh`) and Prometheus's log.
3. *Alertmanager to Healthchecks.io.* Did the pings fail? Alertmanager redacts the URL in its
   errors, so its log is safe to read. Never print the secret file itself.

   ```shell
   compose exec -T alertmanager wget -qO- http://127.0.0.1:9093/metrics | grep -E 'alertmanager_notifications(_failed)?_total\{integration="webhook"'
   compose logs --since 1h alertmanager | grep -i -E 'notify|webhook'
   nft list chain inet hookrelay_egress alert_heartbeat_targets
   nft list counter inet hookrelay_egress alert_egress_denied
   ```

   An empty `alert_heartbeat_targets` chain means `HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true` is
   missing from `/etc/hookrelay/egress.conf`: set it, then run `systemctl reload hookrelay-egress`.
   An HTTP 404 means the ping URL in `alertmanager-heartbeat-url` is not the check's: copy it
   again from Healthchecks.io into the store, render, and redeploy (`deploy.sh` recreates and
   signals Alertmanager).
4. *Healthchecks.io.* The check's event log shows when the last ping arrived. Its status page shows
   an outage on its side.
5. *Prove the fix:* the check turns "up" with the next ping, within 5 minutes.

Until the path works again, read
`compose exec -T prometheus wget -qO- http://127.0.0.1:9090/api/v1/alerts` by hand at least daily.

### Post-incident review

Blameless, written within 5 business days of every SEV1 and SEV2.

```text
Summary: <two sentences>.   Impact: <who, how long, how many events>.
Timeline: <from the incident timeline>.
Root cause and contributing factors: <systems and process, not people>.
What went well / what was lucky / what went badly.
Action items: <one per line: owner, due date, remediation step or issue id>.
```

## Verification

- No critical alert is firing, ingestion, publishing and dispatch metrics are back to normal, and
  the customer-reported symptom is gone.
- The resolution message went out, and the review is scheduled for SEV1 and SEV2.

## Rollback

Undo each action with the rollback section of the runbook that prescribed it. A severity declared
too high is lowered in the timeline with the reason.

## Escalation

The commander escalates to the HookRelay maintainer for every critical incident and every
security incident (in the beta the maintainer is the commander; there is no further escalation
level, which is itself a beta limitation). For a suspected breach, also follow the notification
duties of the customer contracts in force.
