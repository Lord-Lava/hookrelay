# Incident response

Procedure runbook for running an incident (remediation steps R6.3 and R8.6).

## Trigger

- Any `critical` alert of `deploy/alerts/hookrelay.rules.yml` that is not resolved by its runbook
  within 15 minutes, several alerts at once, a suspected security issue (a leaked key or secret,
  forged notifications, cross-tenant data), or a customer report of missing or duplicated webhooks
  across projects.
- The daily `[HookRelay ticket]` mail of `HookRelayAlertingHeartbeat` (severity info, always firing,
  ADR-040) has not arrived for more than a day: alert email is broken and every other alert of that
  host is silent too ([Alerting heartbeat](#alerting-heartbeat)).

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

Alertmanager routes `critical` alerts to the `page` receiver and `warning` and `info` alerts to the
`ticket` receiver; the routing lives in `deploy/observability/alertmanager.yml` and is the same on
every host and in the local profile. On the beta host and in production both receivers send e-mail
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

Known gaps. On-host monitoring dies with its host: a host that is off, locked or out of disk sends
nothing, and a locked host starts neither Alertmanager (its SMTP password is a tmpfs secret) nor
Grafana. The beta host check covers those cases from outside, but it sees only the API's answer: not a
failed backup job, not the sign-in or dashboard host, and not a locked host whose Caddy is down too (no
connection reads as the VM being off, which passes during the nightly auto-shutdown by design).
`HookRelayHostLocked` and `HookRelayHostStateMissing` need a node exporter that no host runs yet, so
they never fire. Alert e-mail depends on the SMTP provider: a relay outage, a revoked API key or a
blocked port shows up as `alertmanager_notifications_failed_total{integration="email"}` and in
Alertmanager's log, never as an alert mail. That is what the heartbeat below is for. (Host memory is
not monitored either: no node exporter or cAdvisor runs; a follow-up of the R9.2 game day, G-A4.)

### Alerting heartbeat

`HookRelayAlertingHeartbeat` (`deploy/alerts/hookrelay.rules.yml`, ADR-040) always fires with
severity `info`, so the `ticket` receiver mails it once a day (the route's `repeat_interval`, 24 h),
with the host's `environment` label. No inhibition rule targets it. Its mail proves that the whole
path works: Prometheus evaluates rules, Alertmanager receives and routes them, the firewall admits the
relay, the relay accepts the API key, and the mailbox receives the mail. Every deployment's smoke check
also requires it to be active in Alertmanager for `ticket`. On the staging host
(`HOOKRELAY_ALERT_RECEIVER=private`) and locally it is routed but not mailed.

When the daily mail has not arrived for more than a day (check the spam folder first), work from the
host towards the mailbox. `compose` is `docker compose --env-file deploy/.env.prod -f
deploy/compose.prod.yml`:

1. *Host.* Is the host on and unlocked? The external beta host check
   ([host-unlock.md](host-unlock.md)) reports a host that is off or locked; a locked host starts no
   Alertmanager in email mode.
2. *Prometheus to Alertmanager.* Is the heartbeat active in Alertmanager, for `ticket`?

   ```shell
   compose exec -T alertmanager amtool alert query alertname=HookRelayAlertingHeartbeat --alertmanager.url=http://127.0.0.1:9093
   compose exec -T prometheus wget -qO- http://127.0.0.1:9090/api/v1/alertmanagers
   ```

   No alert: Prometheus does not reach Alertmanager. Check `compose ps`, the `obs` firewall rules
   (`deploy/egress/verify-egress.sh`) and Prometheus's log.
3. *Alertmanager to the relay.* Did the sends fail?

   ```shell
   compose exec -T alertmanager wget -qO- http://127.0.0.1:9093/metrics | grep -E 'alertmanager_notifications(_failed)?_total\{integration="email"'
   compose logs --since 26h alertmanager | grep -i -E 'notify|email|smtp'
   nft list counter inet hookrelay_egress alert_egress_denied
   ```

   Growing denied packets: the loaded firewall does not admit the relay. `HOOKRELAY_ALERT_SMTP_PORT`
   of `/etc/hookrelay/egress.conf` must equal the environment file's. If `HOOKRELAY_ALERT_SMTP_V4`
   pins addresses, they must still be the relay's (`getent ahostsv4 smtp.resend.com`). Fix the file,
   then run `systemctl reload hookrelay-egress`. An authentication error means the API key in
   `alertmanager-smtp-password` was revoked or mistyped: create a new key, update the store, render,
   and recreate Alertmanager (`deploy.sh` renders, recreates and signals it). A TLS error names the
   certificate problem.
4. *Relay to the mailbox.* Look in the provider's sending log (Resend's dashboard). The notify
   domain must still be verified, and the recipient must not be suppressed after a bounce.
5. *Prove the fix* with a test alert (deploy/README.md, Monitoring, "Test the email path"); the
   heartbeat mails again at its next repeat.

Until the path works again, treat every alert of that host as unseen: read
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
