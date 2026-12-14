# Transactional email delivery

Runbook for the backend's transactional email ([EMAIL_PLAN.md](../EMAIL_PLAN.md)): a PostgreSQL
outbox (`email_messages`), one dispatch loop per instance and the Resend HTTPS API. Queued mail
waits for at most 23 hours from the time it was first due, then ends `FAILED` with the code
`EXPIRED`. Delivery is at least once: every request of a message carries the message ID as Resend's
idempotency key and the same bytes, so Resend answers a retry within its 24-hour key window with the
first send's ID instead of mailing again; a second copy remains possible
([Duplicate copies](#duplicate-copies)). Keycloak's own mails (verification, password
reset) and Alertmanager's alert mails use the same Resend team but not this loop; this runbook covers
the backend's mail only.

One Resend team serves staging, the beta and production: its rate limit (10 requests per second)
and its daily and monthly quotas are shared by every environment, by Keycloak and by Alertmanager
(EMAIL_PLAN decision D-E58). Each backend has a static share of the quota (`HOOKRELAY_EMAIL_BUDGET_DAILY`,
`HOOKRELAY_EMAIL_BUDGET_MONTHLY`), so a quota or rate-limit answer may follow another sender's mail.

Alertmanager's alert mail uses the same team. When the team's quota is used up, or Resend is down
or has suspended the team, the alerts of this runbook may not arrive by email. Since v0.3.1 a
sustained failure of alert email fires `HookRelayAlertEmailFailing` (maintainer decision 47), which
signals the host's Healthchecks.io check `/fail` instead of mailing, and Healthchecks.io's own email
reaches the maintainer ([incident-response.md, Alert email failing](incident-response.md#alert-email-failing-healthchecksio-fail));
this is EMAIL_PLAN decision D-E70, proven on the beta host before Keycloak SMTP or the backend's
email is enabled there. It sees only mail that Alertmanager tries to send, so when mail seems quiet,
also look at the alerts themselves (Prometheus's alerts page, the Alertmanager UI) and at Resend's
status and usage pages.

SQL runs in `psql` as the schema owner (on the beta host
`docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml exec -T postgres psql -U postgres -d hookrelay`).
No query below selects an address or the encrypted content, and none should: the address is personal
data and the content holds, for an invitation, a live accept link.

## Trigger

- Alert `HookRelayEmailProviderAuthFailing` (critical): the provider refused the API key or the
  sending domain; the loop of the instance is paused.
- Alert `HookRelayEmailProviderUnavailable` (warning): for 30 minutes mail has waited for a retry
  while provider requests failed in the last 2 hours and none was accepted.
- Alert `HookRelayEmailQuotaOrBudgetExhausted` (warning): the provider's daily or monthly quota is
  exhausted, or this environment's budget is used up while mail waits.
- Alert `HookRelayEmailQueueAgeWarning` (warning) and `HookRelayEmailQueueAgeCritical` (critical):
  the oldest due message is older than 15 minutes, or than an hour.
- Alert `HookRelayEmailQueueGrowth` (warning): more than 200 messages pending or waiting for a retry.
- Alert `HookRelayEmailFailures` (warning): a message ended `FAILED` or a notification could not be
  queued in the last hour.
- A user reports that an invitation never arrived, that it arrived twice, or that a security notice
  is missing.
- `HookRelaySchedulerLoopStalled{loop="email"}` is [dispatcher-stalled.md](dispatcher-stalled.md): a
  held or paused loop still records successful ticks, so a stalled email loop is a real stall.

## Severity

- `HookRelayEmailProviderAuthFailing` and `HookRelayEmailQueueAgeCritical` are critical: no
  invitation or security mail leaves. Invitations cannot be accepted by anyone who has no link, and
  an API-key or secret-rotation notice does not reach the owners. Data, the API and webhook
  delivery are unaffected.
- The warnings are delays: queued mail is retried with backoff and is not lost before its deadline
  (23 hours after it was first due). A message that misses it ends `FAILED` `EXPIRED`; the audit
  event and the action it belongs to are never rolled back or suppressed by an email problem.
- A failed or suppressed security notification does not change what happened: the key is still
  created, the member still removed, the audit row still written.

## Diagnosis

What each instance reports (an instance with email disabled exports none of these):

```promql
hookrelay_email_hold
hookrelay_email_queue_depth
hookrelay_email_queue_oldest_due_age_seconds
hookrelay_email_budget_daily_remaining
hookrelay_email_budget_monthly_remaining
sum by (outcome) (increase(hookrelay_email_provider_requests_total[1h]))
sum by (outcome, reason) (increase(hookrelay_email_messages_total{outcome=~"failed|cancelled|suppressed|enqueue_failed"}[1d]))
increase(hookrelay_email_fenced_total[1h])
```

The queue by state and the oldest due messages (identifiers and codes only):

```sql
SELECT state, count(*), min(available_at) AS oldest_due, min(expires_at) AS first_deadline FROM email_messages WHERE state IN ('PENDING', 'SENDING', 'RETRY_SCHEDULED') GROUP BY state ORDER BY state;
SELECT kind, state, last_error_code, attempts, retry_step, available_at, expires_at FROM email_messages WHERE state IN ('PENDING', 'RETRY_SCHEDULED') AND available_at <= now() ORDER BY priority, available_at LIMIT 20;
SELECT kind, last_error_code, count(*) FROM email_messages WHERE state IN ('FAILED', 'CANCELLED') AND terminal_at > now() - interval '1 day' GROUP BY kind, last_error_code ORDER BY count(*) DESC;
```

The budget used today and in the rolling 31 days (accepted mail, in the UTC day and the 31-day
window the budget uses, decision D-E45), and the messages in flight:

```sql
SELECT count(*) FILTER (WHERE sent_at >= date_trunc('day', now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC') AS sent_today, count(*) FILTER (WHERE sent_at > now() - interval '31 days') AS sent_in_window, count(*) FILTER (WHERE state = 'SENDING') AS sending FROM email_messages WHERE state IN ('SENT', 'SENDING');
```

What the backend says (messages are identified by `emailMessageId`; no line holds an address, a
subject, a link or the API key; the provider's error text is never logged, only its name):

```shell
docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml logs --since 1h backend 2>&1 | grep -E 'Email (sent|failed|retry|cancelled)|Email sending (paused|held)|idempotency conflict' | tail -n 40
```

Resend's own dashboard (Emails, Logs) shows what the provider received per request; its usage page
shows the team's daily and monthly use across every environment and sender.

Whether the backend reaches the provider at all, through its own resolver and the `hr-egress`
policy: the addresses `api.resend.com` resolves to (public ones), then a TCP connection to port 443.
It sends no request and uses no credential; `connected` is the only success line, and a timeout
(exit status 124) or a refusal points at the path rather than at Resend:

```shell
docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml exec -T backend bash -c 'getent ahostsv4 api.resend.com | cut -d " " -f 1 | sort -u; timeout 10 bash -c "exec 3<>/dev/tcp/api.resend.com/443" && echo connected'
```

## Actions

### Provider authentication

`HookRelayEmailProviderAuthFailing`: the provider answered 401 or 403 (`restricted_api_key`,
`suspended_api_key`, an invalid or revoked key, or a `validation_error` for a sending domain that is
not verified, not the sender's). The instance pauses its loop 5, 10, 20, then 30 minutes (reset by
the next accepted message) and releases the messages unchanged: nothing fails because of a key
problem, and every message keeps its 23-hour deadline.

1. In Resend, check the team's status, the API key's state (active, restricted to the right domain,
   not suspended) and the domain (verified, DNS records present: [Domain verification](#domain-verification-and-dns)).
2. If the key is revoked or leaked, create a **new** key with sending access restricted to this
   environment's sending domain (never a full-access key, and never Keycloak's or Alertmanager's key). Put it into the
   environment's SOPS store with `sops` (an editor, never `echo`) as `resend-api-key`, then render and
   deploy from the workstation that holds the host's identity, which goes in on standard input as in
   [host-unlock.md](host-unlock.md):
   `ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh --render-only' < hr-beta-host.agekey`, then
   `ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/deploy.sh --recreate-backend'`.
   Revoke the old key in Resend after the new one works. Never print the key.
3. The released messages resume on their own at the next unpaused tick, in priority order.

### Provider unavailable

`HookRelayEmailProviderUnavailable`: messages wait for a retry, provider requests failed with a
server error, a connection failure or a timeout in the last 2 hours, and nothing was accepted in
that time, for 30 minutes. The rule reads the waiting retries rather than a failure rate because
the backoff (30 seconds, doubling, at most hourly) spaces one message's requests up to an hour
apart, and the queue-age alerts stay quiet meanwhile: between two retries a message is not due.
Check Resend's status page and the host's egress: the backend's probe of `api.resend.com:443` in
[Diagnosis](#diagnosis), and `sudo /opt/hookrelay/deploy/egress/verify-egress.sh` for the policy of
the egress network (TCP 443 to public addresses only). The queue retries each message until its
deadline; there is nothing to do but wait unless the cause is on the host. If the outage outlasts
23 hours the messages fail `EXPIRED`: re-invite the invitees afterwards (invitations) and tell the
owners (security notices are informational).

### Quota and budget

`HookRelayEmailQuotaOrBudgetExhausted`: either the provider answered `daily_quota_exceeded` or
`monthly_quota_exceeded` (the loop holds until the next 00:00 UTC, or re-checks hourly for the
month), or this environment's budget (`budget.daily-limit` per UTC day, `budget.monthly-limit` per
rolling 31 days) is used up and the rest of the queue waits until the UTC day rolls over or the
oldest counted send leaves the 31-day window.

How exact the budget is. Every instance counts the budget inside the claim's transaction under one
PostgreSQL advisory lock, from the `SENT` rows of the window plus every `SENDING` row (a reservation
until its outcome is recorded), so two instances never both take the last unit, and a crash leaves
its `SENDING` rows counted until lease recovery. It can still count fewer mails than the provider
did, in these cases only: a send the provider accepted whose outcome was never recorded (a crash or
a lost database), once lease recovery has made the row waiting again and until its retry, which the
provider answers from its idempotency key without a second mail; such a row that passed its deadline
before the retry (it ends `FAILED` `EXPIRED`, although the provider sent it); seconds of clock skew
between instances at the day boundary; and every mail of other senders on the shared team (other
environments, Keycloak, Alertmanager), which the budget never sees by design. Retention keeps `SENT`
rows at least 32 days, so it never removes a row the window still counts.

1. Compare the team's usage on Resend's usage page with the shares of every environment
   ([EMAIL_PLAN.md](../EMAIL_PLAN.md) Section 7.5): the backends' shares sum to at most 60 per day and
   1,500 per month, and Keycloak and Alertmanager use the rest. Another sender may have used the quota.
2. If this environment is the one above its need, raise its share in `deploy/.env.prod`
   (`HOOKRELAY_EMAIL_BUDGET_DAILY`, `HOOKRELAY_EMAIL_BUDGET_MONTHLY`) and lower another environment's
   share by the same amount, or upgrade the Resend plan (then raise the shares; a paid plan has no
   daily quota, so set the daily share to 0; the monthly share stays above 0, which `deploy.sh`
   requires, because every plan has a monthly quota). Deploy with `deploy.sh --recreate-backend`.
3. Held mail is claimed in priority order: security notices that signal a takeover first, then
   invitations, then member notices, then reminders. A message that outlasts its deadline in the hold
   ends `FAILED` `EXPIRED`.

### Queue age

`HookRelayEmailQueueAgeWarning` and `HookRelayEmailQueueAgeCritical`: the oldest **due** message has
waited too long. Find the cause with the Diagnosis queries: a hold (`hookrelay_email_hold`), a used-up
budget, a provider outage (`hookrelay_email_provider_requests_total` by outcome) or a stopped loop
([dispatcher-stalled.md](dispatcher-stalled.md), `loop="email"`). Scheduled invitation reminders do
not count until they are due. Act as for the cause above. While `HookRelayEmailQuotaOrBudgetExhausted`
or `HookRelayEmailProviderAuthFailing` fires, Alertmanager silences both queue-age alerts
(`deploy/observability/alertmanager.yml`): the hold is the cause, and its own alert carries the action.

### Queue growth

`HookRelayEmailQueueGrowth`: more than 200 messages are waiting. Expected volume is a few hundred
mails a day at most, so look for a flood: `SELECT kind, count(*) ... GROUP BY kind` over the waiting
rows, and the organizations behind it (`organization_id`, never an address). A flood of security
notices means many API-key or secret-rotation events in a short time (the per-organization cap of 100
per hour bounds it); a flood of invitations is bounded by the per-organization and per-inviter
quotas. If an account is abusing it, follow [api-key-compromise.md](api-key-compromise.md) or
deactivate the organization (the queued mail is then cancelled).

### Failed messages

`HookRelayEmailFailures`: the third Diagnosis query names the cause. `EXPIRED` means the deadline
passed (a long outage or hold); `PROVIDER_REJECTED` means Resend refused the message (an invalid
address, a blocked sender: Resend's logs name the error, the backend logs only its name);
`MAX_ATTEMPTS` means the message met 40 counted failures (errors, timeouts, unexpected failures,
crashed attempts; rate limits do not count); `CONTENT_UNAVAILABLE` means the
stored content could not be decrypted (a retired master key was removed too early, see
[signing-master-key-rotation.md](signing-master-key-rotation.md)); `PROVIDER_IDEMPOTENCY_CONFLICT`
should be impossible (the bytes are frozen) and is an error log: capture the message ID and ask the
maintainer. An `enqueue_failed` count means a security notification could not be queued; the action
and its audit row committed regardless. For a failed invitation, re-invite (there is no break-glass
way to obtain a link, EMAIL_PLAN D-E32).

### Domain verification and DNS

Each environment sends from its own subdomain (staging `notify.staging.hook-relay.dev`, the beta
`notify.beta.hook-relay.dev`, production `notify.hook-relay.dev`). In Resend, the domain must show
"Verified" with its DKIM, SPF and return-path records, and the `_dmarc` record should exist
(`p=none` first, then `quarantine`). A 403 answer for a domain that is not verified pauses the loop
like an authentication failure. Check that open and click tracking are off: a received message's
links must not be rewritten.

### Suppressed recipients

Resend suppresses an address team-wide after a hard bounce or a complaint. The dashboard may show
"Sent" for an invitation to such an address, because "Sent" means that the provider accepted the
request, not that a mailbox received it. Look the address up in Resend's suppression list and remove
it there if it is a mistake; there is no feed of bounces into HookRelay yet.

### Abuse

Mail with phishing-shaped organization names, or an invitation flood: the limits (per organization,
per inviter, per address) bound it; identify the organization from `organization_id` in the queue,
revoke the inviter's access or deactivate the organization, and report it to the maintainer.

### Leaked key

A leaked Resend key lets the holder send mail as the notify domain until it is revoked: revoke it in
Resend at once, create a new restricted key and deploy it as in
[Provider authentication](#provider-authentication), and read
[secret-compromise.md](secret-compromise.md).

### Duplicate copies

"I received two copies": possible and accepted (delivery is at least once). Resend answers a repeated
idempotency key within 24 hours with the first send's ID, so two copies mean the key was not kept
(see the ambiguity in EMAIL_PLAN Section 7.4), or the database was restored from a backup older than
a send. `hookrelay_email_fenced_total` counts outcomes dropped after a lost lease, a sign of a
slow database or process. The content is idempotent for the reader (the same link).

## Verification

- The alert resolves, `hookrelay_email_hold` is 0 for both reasons, and
  `hookrelay_email_queue_oldest_due_age_seconds` falls back below 900.
- The queue query shows rows leaving `PENDING` and `RETRY_SCHEDULED`, and the `sent_today` query
  rises by one per accepted message.
- For a key rotation: `sum(increase(hookrelay_email_provider_requests_total{outcome="accepted"}[10m]))`
  is above 0 and no `auth_failure` request follows.
- A test invitation to an operator mailbox arrives with HTML and text parts and its accept link on
  the dashboard host (staging: [EMAIL_PLAN.md](../EMAIL_PLAN.md) E7).

## Rollback

- A new Resend key that does not work: put the previous key back (it stays valid until it is revoked,
  so revoke only after the new one works) and deploy again.
- A changed budget share: set the previous value in `deploy/.env.prod` and run
  `deploy.sh --recreate-backend`; queued mail is unaffected.
- To stop all mail from an environment without data loss, set `HOOKRELAY_EMAIL_ENABLED=false` and
  deploy: new messages are recorded as `CANCELLED` (`EMAIL_DISABLED`) and no loop runs; a host with
  the console enabled refuses this setting (`deploy.sh --check`), because invitations would then be
  undeliverable. Queued rows keep their encrypted content in the table until email is enabled
  again: the expiry step belongs to the dispatch loop, which does not run while email is disabled.
  At the first tick after email is enabled again, rows past their deadline end `FAILED` `EXPIRED`
  (content wiped) and the rest are sent; closing an invitation meanwhile still cancels its rows and
  wipes their content. While such rows exist, keep the master-key versions they name
  ([signing-master-key-rotation.md](signing-master-key-rotation.md), step 6).
- Going back to a release before transactional email: [deploy/README.md](../../deploy/README.md),
  "Going back to a release before this one" (remove the `HOOKRELAY_EMAIL_*` lines and the store
  entry `resend-api-key` first; no `deploy.sh --rollback` on a host with the console enabled).

## Escalation

- Critical for more than 30 minutes, an account the provider suspended, a domain the provider will
  not verify, or a quota that cannot be raised: the maintainer.
- A suspected leaked key, or mail sent from the notify domain that HookRelay did not queue:
  [incident-response.md](incident-response.md) and [secret-compromise.md](secret-compromise.md).
- Resend's support for provider-side problems (suspensions, deliverability, the suppression list).
