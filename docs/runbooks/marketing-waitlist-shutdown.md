# Marketing waitlist: the end, and deleting everything

**NOT DONE. Nothing here has happened or was rehearsed; the waitlist's production Worker does not exist yet.**

This runbook covers the planned end of the waitlist (step MW.8 of the marketing website plan; ADR-042,
amendment "the end of the waitlist"): what the software does by itself, and what the maintainer deletes by
hand, in which order. It uses the shared seven-section schema. The dates come from
`marketing-site/src/config/waitlist-end.json`; if they change there, change the table here in the same pull request.

| When (UTC) | What | Who |
|---|---|---|
| 5 April 2027, 10:00 | The last sign-up and the last mail. The form gives way to "Waitlist closed", a new sign-up gets 410, and waiting mail is cancelled. | the software |
| 7 April 2027, 10:00 | The last confirmation link expires. | the software |
| 25 April 2027, 03:17 | The daily cleanup deletes every entry, answer, token, mail row, counter and coded withdrawal record, whatever its own period says. | the software |
| 25 April 2027, 10:00 | From here on links are answered also without the database, and nothing new is stored. | the software |
| 26 April 2027, 03:17 | The second cleanup, in case the first one failed. The promise ends at 10:00. | the software; you check it |
| from 26 April 2027, 10:00 | The database may be deleted. | you |
| 3 May 2027, 03:17 | The last trace in D1's own history (Time Travel, 7 days) ends, if the database still exists. | Cloudflare |
| 5 May 2027, 10:00 | 30 days after the last mail: the links have worked long enough. Not before: the Worker, its secrets or the site's domain go. | you |
| about 12 May 2027 | The mail provider's copies are gone: 30 days, and its backups for some days more. Read its current documentation. | the mail provider |

The days are counted where a day ends first on Earth (UTC+14), so 5 April ends at 10:00 UTC. In India that is
15:30.

## Trigger

- One of the dates above comes near: put them into a calendar when the waitlist opens.
- The waitlist ends earlier than planned: change the dates in a reviewed pull request and deploy it first. The
  build refuses a deletion before 26 April 2027 until `EARLIEST_DELETION` in `src/config/waitlist-end.ts` changes too. Never
  set an end that is already past: entries created after it stop the deletion (Diagnosis).

## Severity

- `critical`: an entry is still stored after 26 April 2027, 10:00 UTC, or a person who was deleted gets a mail.
- `warning`: a cleanup failed on 25 April; there is one more run before the promised moment.
- `warning`: an unsubscribe link does not answer 200 before 5 May 2027.
- `info`: the planned steps.

## Diagnosis

Every command here starts from the shell of [marketing-waitlist-production.md](marketing-waitlist-production.md#diagnosis),
"Diagnosis": its first block defines `production`, `keys`, `private` and `wrangler`. What is stored, as counts:

```shell
node tools/waitlist-status.ts --keys "$keys" "${production[@]}"
```

After the deletion it shows no `entry_`, `outbox_` or `ledger_` count. Only `funnel30d_` totals may be left; they
name nobody. The Worker's log (Workers Logs in Cloudflare's dashboard) has one line for each daily
cleanup with the number of deleted rows for each table, and `cron:ended` for the minute cron from 25 April, 10:00 UTC.

| Log line of the daily cleanup | Meaning | Action |
|---|---|---|
| `cron:daily`, `ok` | the cleanup ran. Before 25 April that is the ordinary one. On 25 and 26 April it proves the deletion **only together with an empty status**: wrong dates or two wrong clocks look the same | read the status |
| `cron:daily`, `error`, `deletion_waits` 1 | only one of two clocks, the Worker's and the scheduler's, has reached the deletion; only the ordinary cleanup ran | read the status. If the next run says the same, everything has to go by hand: step 8 |
| `cron:daily`, `error`, `deletion_refused` 1 | an entry was created at or after the end of the sign-ups, so the software takes its dates for wrong and deletes only what ends by itself. It says so every day from the end of the sign-ups on, 19 days before the deletion | compare the dates with the table at the top. Wrong: fix them. Right, and everything must go: step 8 |
| `cron:maintenance` or `cron:schema`, `skipped` | **nothing was deleted**: maintenance mode, a restore that did not finish, or a schema the code does not know | end that state before the next run |
| `cron`, `error` | the run failed | find the cause before the next run |

## Actions

Do them in this order, and write the date beside each.

1. [ ] **Before April: a rehearsal on the preview. NOT DONE.** Deleting a D1 database that a Worker still
   binds was never tried and cannot be undone. On the preview: run the post-deploy check, delete the database
   `waitlist-preview` while `marketing-preview` still binds it, then use a real unsubscribe link of a captured mail with
   the header `X-Waitlist-Test-Time: 2027-05-01T00:00:00Z`. Expected: 200 and `already-deleted` within a few
   seconds, 503 without the header, and the page and the static files unchanged. Write down what happens to Time
   Travel, and how long a call to the missing database takes. No tool prints a captured link or sends that
   header yet: this rehearsal needs a small preview-only one first (NOT BUILT). Afterwards create the database again, apply the
   migrations and deploy its new id. If the link does not answer 200, do not delete production's database
   before 5 May (step 8), and change the software or this list first.
2. [ ] **Before 5 April: last mail.** A mailing needs days of the send budget. Queue the last one early: what
   still waits at the end is cancelled, and the send tool counts only the days before the end.
3. [ ] **5 April, after 10:00: closed.** Open `/early-access/`: it says "Waitlist closed". On 6 April and every day
   after, look for `deletion_refused` in the log line of the daily cleanup. Revoke the API key **at
   the mail provider**, but leave `RESEND_API_KEY` and the other secrets in the Worker: without them its
   configuration check closes every route, the unsubscribe links too.
4. [ ] **Before 25 April: exports.** Delete every export file and every copy of one. The register beside
   the exports lists their names. A deletion in the database does not reach them.
5. [ ] **24 April: nothing stands in the way.** `/api/v1/health` shows `"schemaCurrent":true` and
   `"maintenance":false`, and the cleanup of that morning logged `cron:daily` with `ok`.
6. [ ] **25 April, after 03:17: the first cleanup.** Read the status and the log line (Diagnosis). If it failed, was
   skipped or refused, find the cause today; the next run is on 26 April, 03:17. Until then an entry that is left
   can still be ended by its links: the answers follow what is stored, not only the clock.
7. [ ] **26 April, after 03:17 and before 10:00: the promise.** Read the status again: no entry, mail row or ledger
   row. If anything is left, delete the database now (step 8) and open an incident (Escalation). The erasure tool
   does not help: it needs each address, and nobody knows whose rows are left. Links answer 503 from then until 10:00.
8. [ ] **26 April, after 10:00, or later: the database.** Delete the D1 database `waitlist` in Cloudflare's dashboard. Its
   history goes with it or ends by 3 May; go by the result of the rehearsal and Cloudflare's current documentation, because
   this was not verified. No bookmark, no restore after this step. The health then answers 503 and the daily cron logs
   one error a day; both are expected, and a deploy is no longer possible.
9. [ ] **After step 8: a link still works.** Use the unsubscribe link of a mail to yourself: the page says that the
   entry is deleted already.
10. [ ] **Mailboxes.** Delete the answers and privacy requests that you no longer have to keep, in the reply and
   privacy mailboxes and in their bins.
11. [ ] **From 5 May, after 10:00: the Worker's secrets.** Delete all of them
   (`"$wrangler" secret delete NAME --name marketing`; `"$wrangler" secret list --name marketing` shows the names). The API then answers 503; the static pages stay.
12. [ ] **After step 11: the copies of the keys.** Delete the private key directory, `keys.json`, the encrypted copy of
    the key rings and every restore export. Without the keys no forgotten copy of the database can be read.
13. [ ] **About 12 May: the mail provider.** Check in its dashboard that no mail of the waitlist is left, then
    delete the webhook, the sending domain and its suppression list, or ask its support to.
14. [ ] **Logs and the rest.** Cloudflare keeps the Worker's log for at most 7 days and it holds no personal data. Delete
    the site's own copies of logs, the preview's database `waitlist-preview` (test data) and, in a pull request, the
    form, the calls to action that lead to it and the preview.

A restore between 25 April and step 8 brings nobody back: the restore procedure ends with the same
deletion, and so does the next daily cleanup if somebody restores without it. No mail can leave.

## Verification

- The status shows no entry, mail row or ledger row on 26 April, before 10:00 UTC. The log line alone is no proof.
- An old unsubscribe link answers 200 until at least 5 May, 10:00 UTC.
- The list above has a date beside every step.

## Rollback

None for a deletion: that is its purpose. Until 5 April, 10:00 UTC the end can be moved by a reviewed change of the
dates and a deploy, and the texts that name them change with it.

## Escalation

An entry that is still stored after the promised moment is a broken promise to a person:
[incident-response.md](incident-response.md). A cleanup that keeps failing: set `MAINTENANCE_MODE` only if the Worker
does harm, because it stops the unsubscribe links as well.
