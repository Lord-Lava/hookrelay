# Realm changes after the first import

Step A.1 of `docs/AUTH_PLAN.md`, ADR-028.

Keycloak imports `deploy/keycloak/realm/hookrelay-realm.json` (rendered by
`deploy/keycloak/bin/render-realm.py`) once: `start --import-realm` skips the import when realm
`hookrelay` already exists (Keycloak server guide "Importing and exporting realms",
https://www.keycloak.org/server/importExport, verified 2026-12-04 and observed with Keycloak 26.8.2:
the second start logs that the realm exists and leaves it unchanged). Editing the import file
therefore changes nothing on a running deployment. After the first deployment, the realm changes
only through reviewed scripts in this directory.

## Rule

Every later realm change is one pull request with both of:

1. an idempotent script `deploy/keycloak/changes/NNNN-<slug>.sh` (four-digit sequence, never
   renumbered or edited after it has run on the beta host; fix a mistake with a new script), and
2. the matching edit of `deploy/keycloak/realm/hookrelay-realm.json` and
   `config/keycloak/hookrelay-realm.local.json`, so a fresh import produces the same realm as the
   scripts applied to an older one.

`python3 scripts/check-keycloak-realm.py` must pass on the edited files, and the pull request names
the setting, the reason and the rollback. The check allowlists the realm's and each client's keys:
a change that adds a key extends the allowlist (and pins or bounds the new value) in the same pull
request. Identity providers, components, authentication flows, `*Flow` bindings and client-scope
definitions are refused by name and need a recorded decision (an ADR or an `AUTH_PLAN.md` decision)
before the check can accept them.

Changes made in the admin console are drift: repeat them as a script and a file edit, or revert
them. `deploy/keycloak/bin/configure-realm.sh` is not a change script: it applies the settings that
cannot be in the import file (client secrets, SMTP password, service-account roles, and the frontend
URL of realm `master`, which no file of this repository imports) and the
corrections Keycloak's import does not honour (`offline_access` in the default roles, direct-access
grants on `admin-cli`); it runs after every first import and may run again at any time.

## Writing a change script

- Use the conventions of `configure-realm.sh`: `set -euo pipefail`; every `kcadm.sh` call runs
  inside the container with `--config /tmp/kcadm.config` (the root filesystem is read-only, `/tmp`
  is a tmpfs) and the script deletes that file on exit with a `trap`; sign in with the operator's
  temporary master-realm administrator, password read interactively, never from an argument.
- Read the current value first and change it only when it differs, so a second run reports "no
  change". Prefer `kcadm.sh update ... --merge -f -` with a JSON document on stdin; never pass a
  secret on a command line.
- Do not delete users, sessions or credentials, and do not change client IDs, redirect URIs or the
  issuer without a dashboard release that matches (A.2, F.2).
- Print what changed, never a secret value.

## Running

On the beta host, with a temporary administrator created as in
`docs/runbooks/keycloak-operations.md` ("Bootstrap administrator"):

```sh
deploy/keycloak/changes/0001-example.sh --admin-user tmp-admin
```

Run the scripts in sequence order, record the run in the change ticket, and delete the temporary
administrator afterwards. No change script exists yet; the first one is `0001`.
