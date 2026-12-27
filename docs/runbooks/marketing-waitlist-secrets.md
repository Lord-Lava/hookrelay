# Marketing waitlist: Worker secrets, key rings, the deploy token and the account

This runbook covers the secrets of the marketing site's waitlist Worker (step MW.5 of the marketing
website plan, Section 11.10; ADR-042): generating the preview's `prev-` key rings, setting them with
`wrangler secret put` from the maintainer's machine, keeping an encrypted copy, rotating them, the
Turnstile secret, the real mail's credentials and set-up (MW.6), the CI deploy token and the hardening of the dedicated Cloudflare account (SEC-17).
It uses the shared seven-section schema. Deploys are in
[marketing-deploy-rollback.md](marketing-deploy-rollback.md).

The Worker's secrets are set by the maintainer only; GitHub never holds them, and the CI token can
list their names but never read a value (Cloudflare does not return secret values). **Never print,
paste, commit or log a secret value**; every command below reads values from files or standard input
and prints names only.

| Secret | Holds | Preview | Production (MW.6) |
|---|---|---|---|
| `EMAIL_HASH_KEYS` | the address-hash key ring | `prev-` | `prod-` |
| `EMAIL_ENC_KEYS` | the address-encryption key ring | `prev-` | `prod-` |
| `MANAGE_LINK_KEYS` | the manage and one-click link key ring | `prev-` | `prod-` |
| `CAPTURE_KEYS` | the capture sink's key ring (captured mail holds live tokens) | `prev-` | never: refused |
| `RATE_BUCKET_KEY` | the rate-limit bucket key (32 bytes, base64url) | yes | yes |
| `TURNSTILE_SECRET` | the Turnstile secret | Cloudflare's always-pass test secret until a preview widget exists | the production widget's; a test secret is refused |
| `RESEND_API_KEY` | the mail provider's API key (sending access only) | never: refused | yes; a test or sample key is refused |
| `PROVIDER_EVENTS_KEY` | the signing secret of the provider's webhook (`whsec_...`) | never: refused | yes; a documented sample is refused |
| `MAIL_SENDER_NAME` | the name of the person or company responsible for the mail | never: refused | yes; no default |
| `MAIL_POSTAL_ADDRESS` | that sender's postal address, on one line | never: refused | yes; no default |
| `MAIL_REPLY_TO` | the address that answers go to: a mailbox somebody reads | never: refused | yes; no default |
| `MAINTENANCE_MODE` | `on` or `off` (not secret; a secret so it changes without a deploy) | when needed | when needed |

A key ring is a JSON object of versioned keys, `{"prev-1":"<32 random bytes, base64url>"}`; the
current version of each ring is the `*_KEY_ID` var of `marketing-site/worker/wrangler.template.json`
(`prev-1` on the preview). The Worker refuses a ring whose versions do not carry its environment's
prefix, and production refuses `CAPTURE_KEYS`, a `prev-` or `dev-` version and Cloudflare's Turnstile
test keys. The deploy jobs refuse a preview with a secret outside the table, and production with
`CAPTURE_KEYS` or without one of its other secrets.

The sender's name and addresses are not credentials. They are secrets because this repository and its
deploy artefacts are public.

## Trigger

- The preview Worker is set up for the first time (MW.5), or production (MW.6).
- A deploy job stops with `lacks the secrets ...` or `holds secrets the preview may not hold`.
- A planned rotation: a key ring, the Turnstile secret, or the deploy token (at most every 90 days).
- A secret may have leaked (a log, an artefact, a screen share, a lost laptop).
- The monthly account review (SEC-17).
- The cron's log line holds `held_credentials`, `held_quota` or `held_rate`, or mail does not arrive.

## Severity

- `critical`: a production key ring, the production Turnstile secret or the deploy token leaked;
  follow [secret-compromise.md](secret-compromise.md) and rotate now. A leak in a run log or artefact
  (the repository is public): delete the run's logs and artefact as well (`gh run delete <run id>`).
- `warning`: a preview key ring leaked (test data only, purged daily, but captured mail holds live
  tokens for the preview): rotate the same day.
- `info`: a planned set-up, rotation or review.

## Diagnosis

The Worker's secret names, never values (maintainer's login, from `marketing-site/deploy`):

```shell
cd marketing-site/deploy
npx --no-install wrangler secret list --name marketing-preview --format json | jq -r '.[].name' | sort
```

The preview needs exactly `CAPTURE_KEYS EMAIL_ENC_KEYS EMAIL_HASH_KEYS MANAGE_LINK_KEYS
RATE_BUCKET_KEY TURNSTILE_SECRET`, and may also hold `MAINTENANCE_MODE`. A Worker that lacks one, or
holds a ring it rejects, answers 503 on every API route; its health shows it. The Worker's log line names
the setting in its `code` (`config:missing_mail_postal_address`, for example), never a value.

Production needs `EMAIL_ENC_KEYS EMAIL_HASH_KEYS MAIL_POSTAL_ADDRESS MAIL_REPLY_TO MAIL_SENDER_NAME
MANAGE_LINK_KEYS PROVIDER_EVENTS_KEY RATE_BUCKET_KEY RESEND_API_KEY TURNSTILE_SECRET`.

When mail waits, the counts of the cron's log line say why:

| Count | Meaning | Action |
|---|---|---|
| `held_credentials` | Resend refused the key, or the sending domain is not verified. Mail waits: a confirmation up to 36 hours from its sign-up, an update up to 14 days; after that it fails | check the key and the domain in Resend's dashboard; put a new key ("Rotate the mail provider's credentials") |
| `held_quota` | the account's daily or monthly quota is used up, perhaps by other mail of the same account | find what used it; a daily quota ends at midnight UTC |
| `held_rate` | too many requests in one second | none; mail goes on after the time Resend asked for |
| `deferred` | our own send budget is used up (20 in 24 hours, 500 in 31 days). The mail goes out when the window frees, the next day at the latest for up to 20 waiting mails; a confirmation that waits 36 hours fails, and that person has to sign up again | if it happens on more than one day, decide about a larger budget: more than 20 a day needs a reviewed change of `SEND_CEILING` in `worker/src/config.ts`, and an account that has room for it |
| `failed` or `given_up` | a mail was refused for good, or its time ended | many `given_up` after `deferred`: the budget is too small for the sign-ups |
| none of these, but one person got no confirmation | five confirmations went to the same network (an office, a campus, a mobile provider) that day; the sixth person sees the normal answer and gets no mail | that person can sign up again after midnight UTC |
| `retry` | Resend did not answer, or answered with an error of its own | look at Resend's status page if it lasts |

## Actions

### Generate the preview key rings

On the maintainer's machine, Node.js of `marketing-site/.nvmrc`, standard library only:

```shell
umask 077
mkdir -p ~/hookrelay-private && chmod 700 ~/hookrelay-private
cd marketing-site
node tools/waitlist-keygen.ts --environment preview --out ~/hookrelay-private/marketing-preview-keys --turnstile-test-secret
```

It refuses a directory inside the work tree or one that exists, creates it with mode 0700, writes
each secret to its own 0600 file (no trailing newline) and `keys.json` (all of them, the `--keys`
file of the tools), and prints file names and key ids only. `--turnstile-test-secret` writes
Cloudflare's documented always-pass test secret, a public value, until a preview widget exists.

### Keep an encrypted copy

The restore procedure needs the same rings, so keep `keys.json` encrypted in the ops repository's
store without displaying it, for example with age and the ops recipients (or SOPS with the store's
own rules):

```shell
age --encrypt --recipients-file <ops checkout>/<recipients file> \
  --output <ops checkout>/<store path>/marketing-preview-key-rings.json.age \
  < ~/hookrelay-private/marketing-preview-keys/keys.json
```

### Set the secrets

```shell
cd marketing-site/deploy
export NPM_CONFIG_USERCONFIG=/dev/null WRANGLER_SEND_METRICS=false WRANGLER_WRITE_LOGS=false
keys=~/hookrelay-private/marketing-preview-keys
for name in EMAIL_HASH_KEYS EMAIL_ENC_KEYS MANAGE_LINK_KEYS CAPTURE_KEYS RATE_BUCKET_KEY TURNSTILE_SECRET; do
  npx --no-install wrangler secret put "$name" --name marketing-preview < "$keys/$name"
done
```

The first `secret put` on a Worker that does not exist yet creates a placeholder Worker (Wrangler's
non-interactive answer); the first deployment then replaces it (`first_deployment` `preview`). Each
later `secret put` creates and deploys a new version of the current code.

### Remove the plaintext files

When the acceptance steps that need `keys.json` are done (the round trip and the restore rehearsal):

```shell
rm -rf ~/hookrelay-private/marketing-preview-keys
```

On an SSD an overwrite does not reliably erase data; full-disk encryption is the protection. Decrypt
the encrypted copy into a new 0700 directory when the tools need the rings again.

### Rotate a preview key ring

The preview holds test data only and is emptied every day by its cron. Rotate after the daily purge:
set `MAINTENANCE_MODE=on`, generate new rings, put them under the same `prev-1` ids, replace the
encrypted copy, clear maintenance mode, run the post-deploy check. Production (MW.6) rotates by adding
a version (`prod-2`) beside the current one and moving the `*_KEY_ID` var in a reviewed PR.

### The Turnstile secret

Until a preview widget exists, the preview runs Cloudflare's test keys (sitekey
`1x00000000000000000000AA`, secret `1x0000000000000000000000000000000AA`); a test secret answers
`example.com` as the hostname, which only a non-production Worker accepts. For a real preview widget:
create it restricted to the preview's `workers.dev` host, put its secret as above (from a file), and
change the preview sitekey in a reviewed PR. Production refuses every test key.

### Set up real mail (MW.6): NOT DONE

**Nothing of this list is done.** The code was built and tested locally only. No Resend account, domain,
DNS record, webhook or production Worker exists for it, and no mail was sent. Production refuses to serve
until steps 1 to 7 are complete. Do them in this order.

1. [ ] **Domain.** Buy the site's own domain (not under the product's) and put it in
   `brand/brand.json` (`marketing.origin`) in a reviewed PR. Mail is sent from `updates.<domain>`.
2. [ ] **Resend account.** Decide between a team of its own and the product's team. A shared team shares
   its quota, its suppression list and its reputation, and sends the events of the product's mail to the
   waitlist's webhook, addresses included. Resend forbids several accounts that avoid a limit, so ask its
   support in writing before you open a second free one. Turn on multi-factor authentication.
3. [ ] **Sending domain.** Add `updates.<domain>` in Resend, choose the region, and leave open and click
   tracking **off**. Publish the records that Resend shows; on Cloudflare each `CNAME` must be "DNS only".
4. [ ] **Mailboxes.** Create the reply and privacy address and the address for DMARC reports, and send a
   test mail to each from another provider.
5. [ ] **DMARC and the other names.** Publish `_dmarc.<domain>` with `v=DMARC1; p=reject; rua=mailto:...`.
   Give the names without a mailbox a null MX (`0 .`) and `v=spf1 -all`; `updates.<domain>` gets no null
   MX. Then check it all; the command only reads the public DNS:

   ```shell
   cd marketing-site
   node tools/waitlist-mail-dns.ts --domain <domain> --resolve --mailbox <domain> \
     --provider ~/hookrelay-private/resend-domain.json
   ```

   The provider file is optional: the JSON that Resend shows for the domain. Every line must say `PASS`.
6. [ ] **Texts.** The final texts, accepted by the maintainer (privacy notice, consent sentence and mail templates), are in `legal/`
   (MW.8). Each template names `{senderName}` and `{postalAddress}`. The notice names Resend, its 30 days
   of retention and its storage in the United States.
7. [ ] **Secrets.** The `prod-` key rings
   ([marketing-waitlist-production.md](marketing-waitlist-production.md)) and the production Turnstile secret come first. For mail, create
   an API key with **sending access** for `updates.<domain>` only, and one webhook for
   `https://<domain>/api/v1/provider-events` with exactly the events `email.bounced`, `email.complained`
   and `email.suppressed`. Write each value to its own 0600 file without a newline at the end, in a new
   0700 directory outside the work tree, and put it as in "Set the secrets" with `--name marketing`.
8. [ ] **First deployment** of production ([marketing-deploy-rollback.md](marketing-deploy-rollback.md)).
   Its check must show 401 for an unsigned provider event.
9. [ ] **Prove it with real mail**, at once, because the first deployment makes the site public
   ([marketing-waitlist-production.md](marketing-waitlist-production.md), step 8): sign up with your own mailboxes at two
   providers. In the received headers SPF, DKIM and DMARC say `pass`, and the DKIM signature's `h=` list
   holds both `List-Unsubscribe` and `List-Unsubscribe-Post`. Gmail's own "Unsubscribe" works, and an
   answer to the mail arrives. Send to Resend's test addresses for a bounce and a complaint
   (`bounced@resend.dev`, `complained@resend.dev`) and see both entries suppressed in
   `tools/waitlist-status.ts`.
10. [ ] **Measure.** In Cloudflare's metrics, the CPU time of a cron run that sends mail stays below the
    free plan's 10 ms.

The database, the `prod-` rings, the order of these steps with the first deployment, and the tools for
status, export, erasure and restore on real data are in
[marketing-waitlist-production.md](marketing-waitlist-production.md).

### Rotate the mail provider's credentials

- **API key:** create the new key in Resend, put `RESEND_API_KEY`, see a mail sent, then delete the old key.
  Mail that waits is not lost.
- **Webhook secret:** put the new `PROVIDER_EVENTS_KEY` right after the change in Resend. An event refused
  in between comes again: Resend repeats it for about 27 hours. Then check in Resend that the webhook is
  still enabled (next section).
- **After a leak** of the API key, delete it in Resend first: whoever has it can send mail as this site.

### Check that the provider's events arrive

Resend turns off a webhook that keeps failing and tells its team by e-mail. After that no bounce and no
complaint arrives here, and nothing on our side shows it. Look at the webhook in Resend's dashboard in the
monthly review, after a changed webhook secret, and after a maintenance window or a restore: it must be
enabled. If it is not, find the cause, enable it, and replay its failed messages there. A replayed message is
signed again with the current time, and handling one twice is harmless.

### The deploy token (CI)

`MARKETING_CF_API_TOKEN` in the `marketing-prod` environment: Account, Workers Scripts, Edit, on the
dedicated account only, with an expiry of at most 90 days. To rotate: create the new token in the
dashboard (same permission, new expiry), set it without displaying it, run a deploy, then delete the
old token:

```shell
gh secret set MARKETING_CF_API_TOKEN --env marketing-prod --repo Lord-Lava/hookrelay < ~/hookrelay-private/new-deploy-token
rm ~/hookrelay-private/new-deploy-token
```

Never widen the token. If a deploy fails for a missing permission, record the exact error and decide
the minimum extra permission separately.

### The account (SEC-17)

- One member, the maintainer, with a security key (phishing-resistant MFA); no other member.
- A neutral account name (not an e-mail address, which is Cloudflare's default): Wrangler prints the
  account name in its error output.
- Monthly: review the audit log (token creations, Worker uploads that are not "Marketing deploy" runs,
  secret changes, D1 Time Travel or exports, membership changes) and the API token list (only the
  deploy token, unexpired); with real mail, also that Resend's webhook is enabled and that its bounce
  and complaint rates are under 4 % and 0.08 %.
- `wrangler login` sessions end with `wrangler logout`.

## Verification

- `wrangler secret list` shows exactly the names above.
- The preview's health is `{"status":"ok","schemaCurrent":true,"maintenance":false}`, which needs every
  ring accepted.
- The next "Marketing deploy" run passes `deploy-preview` (it requires the names) and `check-preview`.

## Rollback

A secret change cannot be undone to an earlier value from Cloudflare (values are write-only): put the
earlier value again from the encrypted copy. A Worker rollback to a version from before a secret change
asks for confirmation in a terminal, but Wrangler accepts it on its own in CI (non-interactive), which
is why `rollback-production` refuses once production serves a newer version than its deploy; prefer
putting the secret again.

## Escalation

A leaked production secret or the deploy token: [secret-compromise.md](secret-compromise.md) and
[incident-response.md](incident-response.md). Account access lost (security key): Cloudflare's account
recovery; the deploy token keeps working until its expiry, and can be deleted by Cloudflare support.
