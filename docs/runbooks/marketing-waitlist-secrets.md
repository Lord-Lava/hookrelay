# Marketing waitlist: Worker secrets, key rings, the deploy token and the account

This runbook covers the secrets of the marketing site's waitlist Worker (step MW.5 of the marketing
website plan, Section 11.10; ADR-042): generating the preview's `prev-` key rings, setting them with
`wrangler secret put` from the maintainer's machine, keeping an encrypted copy, rotating them, the
Turnstile secret, the CI deploy token and the hardening of the dedicated Cloudflare account (SEC-17).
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
| `MAINTENANCE_MODE` | `on` or `off` (not secret; a secret so it changes without a deploy) | when needed | when needed |

A key ring is a JSON object of versioned keys, `{"prev-1":"<32 random bytes, base64url>"}`; the
current version of each ring is the `*_KEY_ID` var of `marketing-site/worker/wrangler.template.json`
(`prev-1` on the preview). The Worker refuses a ring whose versions do not carry its environment's
prefix, and production refuses `CAPTURE_KEYS`, a `prev-` or `dev-` version and Cloudflare's Turnstile
test keys. The deploy jobs refuse a preview with a secret outside the table and production with
`CAPTURE_KEYS`.

## Trigger

- The preview Worker is set up for the first time (MW.5), or production (MW.6).
- A deploy job stops with `lacks the secrets ...` or `holds secrets the preview may not hold`.
- A planned rotation: a key ring, the Turnstile secret, or the deploy token (at most every 90 days).
- A secret may have leaked (a log, an artefact, a screen share, a lost laptop).
- The monthly account review (SEC-17).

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
holds a ring it rejects, answers 503 on every API route; its health shows it.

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
export NPM_CONFIG_USERCONFIG=/dev/null WRANGLER_SEND_METRICS=false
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
  deploy token, unexpired).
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
