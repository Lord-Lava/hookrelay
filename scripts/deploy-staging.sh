#!/usr/bin/env bash
# Guided, resumable R9.2 staging deployment (staging-deployment.md §§3–21).
#
# Run from a HookRelay checkout on the operator workstation:
#   export RC=<a release of RELEASE_TABLE> N1=<the entry right before it> HR_RG=hookrelay-staging
#   export HR_STAGING_HOST_AGEKEY=/private/path/staging-host.agekey
#   export HR_STAGING_DUMPS_AGEKEY=/private/path/staging-dumps.agekey
#   export HR_STAGING_HOST_RECIPIENT=age1...
#   export HR_STAGING_DUMPS_RECIPIENT=age1...
#   export HR_STAGING_MAINTAINER_RECIPIENT=age1...
#   export HR_STAGING_BACKUP_ACCOUNT=<private staging storage account>
#   export HR_STAGING_STORE_FILE=/private/ops-repo/hookrelay.staging.enc.yaml
#   export HR_OPERATOR_IP=<allowlisted public IPv4>
#   export HR_ACME_EMAIL=<operator mailbox>
#   export HR_EMAIL_REPLY_TO=<monitored support mailbox>   # a candidate that sends email (v0.4.0 on)
#   export GD_LOCAL="$HOME/hookrelay-gameday/r92-staging"
#   scripts/deploy-staging.sh --plan
#   scripts/deploy-staging.sh            # a new host
#   scripts/deploy-staging.sh --upgrade  # a host deployed with an earlier candidate
#
# Re-running resumes from the first uncompleted section. A section is checkpointed only after all
# assertions pass or the operator confirms a documented manual gate. State and UTC log are local,
# mode 0600/0700, and contain no credentials or command output.
#
# This script does NOT provision Azure resources, run the game day, perform GD-4, create tenant
# accounts/API keys, or execute §22 cleanup/deallocation. It leaves staging running and unlocked.
# Roles: staging-game-day.md section 1 (P4, P11). Do not paste secrets into the log.
set -Eeuo pipefail
shopt -s inherit_errexit
unset PYTHONOPTIMIZE
# Docker is used locally only for the pg_restore of decrypted dumps (§18), always with
# --host "$LOCAL_DOCKER_HOST"; the variables are refused as well, so no remote daemon is ever implied.
[ -z "${DOCKER_HOST:-}${DOCKER_CONTEXT:-}" ] || { echo "Refusing remote Docker context" >&2; exit 1; }
set +o xtrace
umask 077
ulimit -c 0 2>/dev/null || true

readonly REPO="Lord-Lava/hookrelay"
# The releases this runner deploys, in release order: each tag and the full commit its annotated tag
# points to. RC and N1 must be entries, N1 the one right before RC, and each tag must still resolve to
# its pinned commit on GitHub (a moved tag is refused). v0.3.2 was pinned from main's merge of #120
# before or as its tag was pushed; v0.4.0 is f890e6faef2fa1ca288ef735437facb7d923c0c1, the merge of
# #133 that its annotated tag points to; v0.4.1 is 3a9a89e4cfa2caef36c472343b0e2232d67812ef, the commit its annotated tag points to
# (game day 3's candidate); v0.4.2 is bc62781cbc9cf780bc4aefd88d66924824995280 (never a candidate on
# staging), v0.4.3 is 65194f8df59c4786439733ace07385b94a91750b (the load trial of 2026-12-28; N-1 of game
# day 4) and v0.4.4 is game day 4's candidate, the commits their annotated tags
# point to. An entry whose tag does not exist yet has a marker instead of a commit, and pinned_commit
# refuses it, so no mode runs with it. Before a run, the maintainer confirms the candidate's and N-1's entries
# against the pushed tags,
#   git fetch --tags origin && git rev-parse 'v0.4.3^{commit}' 'v0.4.4^{commit}'
# and, if they differ, corrects the entry in a reviewed change instead of running
# (staging-deployment.md, "The release table"; test_deploy_staging.py compares every entry with its
# local tag).
readonly RELEASE_TABLE=(
  v0.3.0=262fa2f66f80b7d87f049a013078b8dd7308f18c
  v0.3.1=63afdb1ba963ad67515fa973b972dc39a9316501
  v0.3.2=071beb8c7df6e7165181af8d6c3092c452a06655
  v0.4.0=f890e6faef2fa1ca288ef735437facb7d923c0c1
  v0.4.1=3a9a89e4cfa2caef36c472343b0e2232d67812ef
  v0.4.2=bc62781cbc9cf780bc4aefd88d66924824995280
  v0.4.3=65194f8df59c4786439733ace07385b94a91750b
  v0.4.4=3b8dbb86382c324a909077b69c906515773b61af
)
# The checkpoints that belong to one candidate (its assets, checkout, environment file, receiver and
# deployment); every other section's result carries over to a later candidate.
readonly CANDIDATE_STEPS=(06 07 11 12 13)
readonly STAGING_RG="hookrelay-staging"
readonly APP_VM="hr-staging"
readonly RECEIVER_VM="hr-staging-receiver"
readonly APP_HOST="api.staging.hook-relay.dev"
readonly AUTH_HOST="auth.staging.hook-relay.dev"
readonly DASH_HOST="app.staging.hook-relay.dev"
readonly RECEIVER_HOST="receiver.staging.hook-relay.dev"
readonly PG_VOLUME="hookrelay-prod_postgres_data"
readonly CONTAINER_NAME="hookrelay-backups"
# Transactional email of a candidate whose deploy/.env.prod.example has HOOKRELAY_EMAIL_ENABLED (v0.4.0
# on; its console needs email, rule CFG-21): the sender on staging's sending domain and staging's share
# of the shared Resend team (docs/EMAIL_PLAN.md E7 step 4, Section 7.5, D-E59 and D-E60). The
# reply-to mailbox is HR_EMAIL_REPLY_TO, never a literal here; the key is resend-api-key of the store.
readonly EMAIL_FROM_ADDRESS="notifications@notify.staging.hook-relay.dev"
readonly EMAIL_BUDGET_DAILY=20
readonly EMAIL_BUDGET_MONTHLY=500

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
REPO_ROOT=$(cd "$SCRIPT_DIR/.." && pwd -P)
# The defaults are the table's last entry and the one before it.
RC=${RC:-${RELEASE_TABLE[-1]%%=*}}
N1=${N1:-${RELEASE_TABLE[-2]%%=*}}
HR_RG=${HR_RG:-hookrelay-staging}
GD_LOCAL=${GD_LOCAL:-"$HOME/hookrelay-gameday/r92-staging"}
STATE_DIR="$GD_LOCAL/.staging-deploy"
CHECKPOINT_DIR="$STATE_DIR/checkpoints"
LOG_FILE="$STATE_DIR/deploy.log"
MANIFEST="$STATE_DIR/manifest.json"
CURRENT_STEP=""
RECOVER_BOOT=0
BOOT_GUARD=0
SUBSCRIPTION_ID=""
KNOWN_HOSTS="$STATE_DIR/known_hosts"
BOOT_FILE="$STATE_DIR/boot-ids"
SCHEMA=3
DRILL_POLICY=""
DRILL_POLICY_ACTIVE=0
DRILL_REMOTE_ACTIVE=0
TEMP_DIR=""
LOCAL_DOCKER_HOST="unix:///var/run/docker.sock"
LIST_DUMP=()
UPGRADING=0
UPGRADE_FROM=""
UPGRADE_FROM_COMMIT=""

usage() {
  cat <<'USAGE'
Usage:
  scripts/deploy-staging.sh --plan
  scripts/deploy-staging.sh --status
  scripts/deploy-staging.sh [--resume]
  scripts/deploy-staging.sh --upgrade
  scripts/deploy-staging.sh --recheck 13
  scripts/deploy-staging.sh --revoke-drill
  scripts/deploy-staging.sh --update-operator-ip

Options:
  --plan     Print the ordered sections without changing anything.
  --status   Show local checkpoints and the last UTC event.
  --resume   Resume from the first section without a successful checkpoint (default).
  --recover-boot  Explicit operator-assisted recovery after a VM reboot.
  --upgrade       Move a host deployed with an earlier candidate of the release table to RC: a fresh
                  dump of the databases, Keycloak's included (the host must be unlocked), §6 (RC's
                  and N1's assets and signatures), §7 (checkout), §11 (the environment file's four image
                  lines, and staging's email settings when RC adds them; nothing else changes), §12 (the
                  receiver's Compose project from RC's checkout, with three smoke requests), §13
                  (firewall reload, Docker's drop-in, the store with resend-api-key when RC turns email on, unlock, deploy,
                  egress and email-provider checks when RC sends email, §13 assertions).
                  The other sections' checkpoints carry over; the earlier candidate's §6, §7, §11, §12 and §13
                  move to superseded/<tag>. Resumable; do the release's manual steps and
                  run --recheck 13 afterwards.
  --recheck 13    Re-run only §13's read-only assertions on the started, unlocked host. Changes no
                  deployment state and no checkpoint; only the result is logged.
  --revoke-drill  After an interrupted §19 (the private drill-policy-name marker remains): revoke
                  the drill's own read/list policy, remove the host's drill credential directory and
                  the marker. Refuses while a drill or restore runs, and unless the container holds
                  exactly that policy and the original rwdl policy, or only the rwdl policy (then
                  nothing is deleted and the marker is removed); never deletes the rwdl policy.
                  Resume then runs a fresh drill. A drill that fails definitely is revoked
                  automatically.
  --update-operator-ip  After a new HR_OPERATOR_IP was allowed in both NSGs, the storage firewall and
                  the host's §8 allowlist (deploy/azure/README.md, "Your address changed"): record it
                  in the deployment state once SSH works and the loaded host allowlist matches it.
Requires GNU timeout and flock (Linux/WSL). Set HR_STAGING_MAINTAINER_RECIPIENT from private handoff.
RC and N1 (defaults: the table's last entry and the one before it) must be entries of the pinned
release table, N1 the one before RC. A candidate that sends email (v0.4.0 on) also needs
HR_EMAIL_REPLY_TO and resend-api-key in HR_STAGING_STORE_FILE.

Executes staging-deployment.md §§3–21 only. Does not run game-day exercises or §22.
USAGE
}

die() { printf 'deploy-staging: ERROR: %s\n' "$*" >&2; exit 1; }
note() { printf '\n==> %s\n' "$*"; }
warn() { printf 'deploy-staging: WARNING: %s\n' "$*" >&2; }
utc_now() { date -u '+%Y-%m-%dT%H:%M:%SZ'; }

event() {
  local step=$1 status=$2 detail=${3:-}
  printf '%s step=%s status=%s%s\n' "$(utc_now)" "$step" "$status" "${detail:+ detail=$detail}" >> "$LOG_FILE"
}

on_exit() {
  local rc=$?
  if [ -n "$CURRENT_STEP" ] && [ "$rc" -ne 0 ]; then
    event "$CURRENT_STEP" FAILED "exit=$rc"
    case "$CURRENT_STEP" in
      recheck-13) printf '\ndeploy-staging: the §13 re-verification failed; no checkpoint was changed.\n' >&2 ;;
      revoke-drill) printf '\ndeploy-staging: the drill revocation did not complete; its marker is kept.\n' >&2 ;;
      update-operator-ip) printf '\ndeploy-staging: the operator address was not recorded; the deployment state is unchanged.\n' >&2 ;;
      *) if [ "$UPGRADING" = 1 ]; then
           printf '\ndeploy-staging: the upgrade stopped in section %s; its completed sections stay checkpointed: run --upgrade again to resume.\n' "$CURRENT_STEP" >&2
         else
           printf '\ndeploy-staging: stopped in section %s; successful earlier sections remain checkpointed.\n' "$CURRENT_STEP" >&2
         fi ;;
    esac
  fi
  if [ "$DRILL_POLICY_ACTIVE" -eq 1 ]; then
    warn "Drill policy may still exist; it expires within 12 hours. Once no drill or restore runs, revoke it: scripts/deploy-staging.sh --revoke-drill"
    warn "Private recovery marker: $STATE_DIR/drill-policy-name"
  fi
  if [ -n "$TEMP_DIR" ] && [ -d "$TEMP_DIR" ]; then
    rm -rf "$TEMP_DIR" || warn "Could not clean up temporary directory"
  fi
  # An EXIT trap preserves the incoming exit status unless it explicitly calls exit.
  return 0
}
trap on_exit EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

require_command() { command -v "$1" >/dev/null 2>&1 || die "required command not found: $1"; }

# The position of a release in RELEASE_TABLE. Only the exact tag form is looked up.
release_index() {
  local tag=$1 i
  [[ "$tag" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "not a release tag: $tag"
  for i in "${!RELEASE_TABLE[@]}"; do
    if [ "${RELEASE_TABLE[$i]%%=*}" = "$tag" ]; then printf '%s\n' "$i"; return 0; fi
  done
  die "$tag is not in the runner's pinned release table (${RELEASE_TABLE[*]%%=*}); a release is added to it in a reviewed change"
}
pinned_commit() {
  local i commit
  i=$(release_index "$1") || die "$1 is not in the runner's pinned release table"
  [[ "$i" =~ ^[0-9]+$ ]] || die "invalid release table position for $1"
  commit=${RELEASE_TABLE[$i]#*=}
  [[ "$commit" =~ ^[0-9a-f]{40}$ ]] ||
    die "the release table has no commit for $1 yet: its tag did not exist when the entry was written; add the tag's commit in a reviewed change (staging-deployment.md, \"The release table\")"
  printf '%s\n' "$commit"
}

# A release's deploy/.env.prod.example, read at its pinned commit (never through a local tag or main's
# working tree, whose example may already have a later release's keys).
release_example() {
  local commit example
  # Explicit: inside an `if` (email_release) errexit is off, so a refused tag must not fall through.
  commit=$(pinned_commit "$1") || die "$1 is not in the runner's pinned release table"
  [[ "$commit" =~ ^[0-9a-f]{40}$ ]] || die "invalid pinned commit for $1"
  example=$(git -C "$REPO_ROOT" show "$commit:deploy/.env.prod.example") ||
    die "this checkout lacks $1's pinned commit $commit; run git fetch --tags origin"
  printf '%s\n' "$example"
}
# Whether a release sends transactional email: its example has HOOKRELAY_EMAIL_ENABLED (v0.4.0 on).
# Such a release refuses an enabled console without email (CFG-21), and staging's console is enabled,
# so the runner writes staging's email settings and requires resend-api-key in the store.
email_release() {
  local example
  example=$(release_example "$1") || die "could not read $1's deploy/.env.prod.example"
  grep -q '^HOOKRELAY_EMAIL_ENABLED=' <<< "$example"
}
# The number of settings of a release's example: 38 at v0.3.x, 45 from v0.4.0.
example_key_count() {
  local example
  example=$(release_example "$1") || die "could not read $1's deploy/.env.prod.example"
  grep -cE '^[A-Z][A-Z0-9_]*=' <<< "$example"
}
# HR_EMAIL_REPLY_TO for a candidate that sends email; empty for one that does not (it has no setting).
email_reply_to() {
  if email_release "$RC"; then printf '%s\n' "${HR_EMAIL_REPLY_TO:-}"; else printf '\n'; fi
}
# The seven settings v0.4.0 added to the example, with staging's values (EMAIL_PLAN.md E7 step 4):
# email on, the sender, the reply-to mailbox, staging's share; the display name empty, so the release's
# own default applies (compose.email.yml); Keycloak's reply-to empty, as its SMTP stays off on staging.
email_settings_block() {
  local reply
  reply=$(email_reply_to) || die "could not determine the email reply-to setting"
  printf '%s\n' "KEYCLOAK_SMTP_REPLY_TO=" "HOOKRELAY_EMAIL_ENABLED=true" "HOOKRELAY_EMAIL_FROM_ADDRESS=$EMAIL_FROM_ADDRESS" \
    "HOOKRELAY_EMAIL_FROM_NAME=" "HOOKRELAY_EMAIL_REPLY_TO=$reply" "HOOKRELAY_EMAIL_BUDGET_DAILY=$EMAIL_BUDGET_DAILY" \
    "HOOKRELAY_EMAIL_BUDGET_MONTHLY=$EMAIL_BUDGET_MONTHLY"
}
# An upgrade from a release without email to one with it: the host's store gains resend-api-key, which
# reaches the host only after the checkout (v0.4.0's notes: v0.3.x's render-secrets.sh refuses the name).
store_gains_email_key() {
  [[ "$UPGRADE_FROM" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "the upgrade's origin is unknown"
  if email_release "$UPGRADE_FROM"; then return 1; fi
  email_release "$RC"
}
# The operator's confirmation of what the runner cannot see before a candidate turns email on: E7 steps
# 1 to 3 (staging skips step 0, the beta's stop gate).
confirm_email_prerequisites() {
  confirm "$RC sends email and staging's console needs it (CFG-21). Confirm docs/EMAIL_PLAN.md E7 steps 1 to 3 are done and recorded in docs/verification/email-staging.md: notify.staging.hook-relay.dev is Verified in Resend (ap-northeast-1, open and click tracking off); the backend's own Resend key, with sending access restricted to that domain and different from Keycloak's and Alertmanager's, is in HR_STAGING_STORE_FILE as resend-api-key (added with sops; the runner copies the store to the host only after $RC's checkout); and HR_STAGING_STORE_FILE is the host's current store, with every rotation since the deployment, and only resend-api-key added."
}

# The commit GitHub's annotated tag points to: exactly the peeled ref of that tag (ls-remote matches
# patterns by their tail, so a ref such as refs/tags/x/refs/tags/<tag> must not count).
remote_tag_commit() {
  git ls-remote --tags "https://github.com/$REPO.git" "refs/tags/$1^{}" |
    awk -v ref="refs/tags/$1^{}" '$2 == ref {print $1; n++} END {exit n == 1 ? 0 : 1}'
}
assert_release_tag() {
  local tag=$1 pinned remote
  pinned=$(pinned_commit "$tag")
  remote=$(remote_tag_commit "$tag") || die "could not resolve the annotated tag $tag on GitHub"
  [ "$remote" = "$pinned" ] || die "$tag resolves to $remote, expected $pinned (the runner's pinned release table)"
}
# The release workflow of the tag push itself succeeded at the pinned commit: a dispatch run (a dry
# run on main at the same commit) publishes and signs nothing, so it does not count.
assert_release_workflow() {
  local tag=$1 pinned run_json
  pinned=$(pinned_commit "$tag")
  run_json=$(gh run list --repo "$REPO" --workflow release.yml --limit 30 --json status,conclusion,headSha,event,headBranch)
  printf '%s\n' "$run_json" | python3 -I -c 'import json,sys
sha,tag=sys.argv[1:]
runs=[r for r in json.load(sys.stdin) if (r.get("headSha"),r.get("event"),r.get("headBranch"),r.get("status"),r.get("conclusion"))==(sha,"push",tag,"completed","success")]
sys.exit(0 if runs else 1)' "$pinned" "$tag" ||
    die "no successful, completed release.yml run of the $tag tag push at its pinned commit"
}
# The GitHub release of the tag exists, is not a draft and is published.
assert_release_published() {
  local tag=$1 release_json
  release_json=$(gh release view "$tag" --repo "$REPO" --json tagName,isDraft,publishedAt)
  printf '%s\n' "$release_json" | python3 -I -c 'import json,sys
r=json.load(sys.stdin)
sys.exit(0 if r.get("tagName")==sys.argv[1] and r.get("isDraft") is False and r.get("publishedAt") else 1)' "$tag" ||
    die "the $tag release is missing, a draft or not published"
}
manifest_field() {
  python3 -I - "$MANIFEST" "$1" <<'PY'
import json, sys
value = json.load(open(sys.argv[1], encoding="utf-8"))
for part in sys.argv[2].split("."):
    value = value[part]
print(value)
PY
}

confirm() {
  local prompt=$1 answer
  printf '\n%s\nType YES to continue: ' "$prompt" >&2
  IFS= read -r answer
  [ "$answer" = "YES" ] || die "operator did not confirm"
}

manual_gate() {
  local section=$1 instructions=$2 answer
  note "MANUAL GATE — staging-deployment.md §$section"
  printf '%s\n' "$instructions"
  printf '\nAfter completing and checking that section, type DONE: ' >&2
  IFS= read -r answer
  [ "$answer" = "DONE" ] || die "manual gate §$section not confirmed"
}

is_done() { checkpoint_ok "$CHECKPOINT_DIR/$1.done" "$1"; }

# A checkpoint file of section $2 at $1: absent (1), valid (0), or anything else (refused).
checkpoint_ok() {
  local path=$1 value
  [ -e "$path" ] || return 1
  [ -f "$path" ] && [ ! -L "$path" ] || die "invalid checkpoint file"
  value=$(cat "$path") || die "cannot read checkpoint"
  # ATTESTED without "by=" is the format before attestation labels existed (2026-12-13 run).
  [[ "$value" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z\ (PASS|ATTESTED(\ by=(maintainer|delegated:assistant))?)$ ]] ||
    die "invalid or legacy checkpoint; inspect state"
  case "$2" in
    03|15|20|21) [ "${BASH_REMATCH[1]%% *}" = ATTESTED ] || die "missing operator attestation" ;;
    *) [ "${BASH_REMATCH[1]}" = PASS ] || die "invalid automated checkpoint" ;;
  esac
  return 0
}

# Who attests a manual or operator-confirmed section, from a fixed set: never a name or an address.
attestation_label() {
  local label attempt
  for attempt in 1 2 3; do
    printf '\nWho attests §%s? Type maintainer, or delegated:assistant for work done on behalf of the maintainer: ' "$1" >&2
    IFS= read -r label || die "no attestation label for §$1"
    case "$label" in
      maintainer|delegated:assistant) printf '%s\n' "$label"; return 0 ;;
      *) warn "attestation label must be maintainer or delegated:assistant (attempt $attempt of 3)" ;;
    esac
  done
  die "attestation label must be maintainer or delegated:assistant"
}

mark_done() {
  local step=$1 tmp="$CHECKPOINT_DIR/$1.done.tmp"
  printf '%s %s\n' "$(utc_now)" "$2" > "$tmp"
  chmod 0600 "$tmp"
  mv -f "$tmp" "$CHECKPOINT_DIR/$step.done"
  event "$step" "$2"
}

run_step() {
  local id=$1 description=$2 fn=$3
  if is_done "$id"; then
    printf 'SKIP §%s (checkpointed): %s\n' "$id" "$description"
    return 0
  fi
  CURRENT_STEP=$id
  note "§$id — $description"
  event "$id" STARTED
  # Never call a stage in an if/! / && / || condition: Bash suppresses errexit throughout it.
  "$fn"
  local result=PASS
  case "$id" in 03|15|20|21) result="ATTESTED by=$(attestation_label "$id")" ;; esac
  mark_done "$id" "$result"
  CURRENT_STEP=""
}

require_env() {
  local name
  for name in RC N1 HR_RG HR_STAGING_HOST_AGEKEY HR_STAGING_DUMPS_AGEKEY \
    HR_STAGING_HOST_RECIPIENT HR_STAGING_DUMPS_RECIPIENT HR_STAGING_BACKUP_ACCOUNT \
    HR_STAGING_STORE_FILE HR_OPERATOR_IP HR_ACME_EMAIL HR_STAGING_MAINTAINER_RECIPIENT; do
    [ -n "${!name:-}" ] || die "required environment variable is unset: $name"
  done
  [ "$HR_RG" = "$STAGING_RG" ] || die "HR_RG must be exactly $STAGING_RG; refusing any other resource group"
  local rc_index n1_index
  rc_index=$(release_index "$RC")
  n1_index=$(release_index "$N1")
  [ "$n1_index" = "$((rc_index - 1))" ] ||
    die "N1 must be the release immediately before RC in the pinned release table (RC $RC, N1 $N1)"
  # GD-6 rolls the backend image back to N1 on RC's schema and environment. v0.4.0's notes forbid that to
  # a release without email on a console host (its "Going back to v0.3.x"), so such a pair is no
  # game-day candidate: v0.4.0 with N-1 v0.3.2 is only an upgrade waypoint and the N-1 of v0.4.1.
  if email_release "$RC" && ! email_release "$N1"; then
    warn "$RC sends email and its N-1 $N1 does not: GD-6's image rollback to $N1 is not supported on staging's console host (v0.4.0's notes, \"Going back to v0.3.x\"); use such a pair only to deploy or upgrade, not as a game-day candidate"
  fi
  [[ "$HR_STAGING_BACKUP_ACCOUNT" =~ ^[a-z0-9]{3,24}$ ]] || die "backup account name is invalid"
  [[ "$HR_STAGING_HOST_RECIPIENT" =~ ^age1[0-9a-z]{58}$ ]] || die "host recipient is not a classic X25519 age recipient"
  [[ "$HR_STAGING_DUMPS_RECIPIENT" =~ ^age1[0-9a-z]{58}$ ]] || die "dump recipient is not a classic X25519 age recipient"
  [[ "$HR_STAGING_MAINTAINER_RECIPIENT" =~ ^(age1[0-9a-z]{58}|age1pq1[0-9a-z]{1952})$ ]] ||
    die "maintainer recipient must be a classic X25519 or hybrid post-quantum age recipient"
  [ "$HR_STAGING_HOST_RECIPIENT" != "$HR_STAGING_MAINTAINER_RECIPIENT" ] && [ "$HR_STAGING_HOST_RECIPIENT" != "$HR_STAGING_DUMPS_RECIPIENT" ] && [ "$HR_STAGING_DUMPS_RECIPIENT" != "$HR_STAGING_MAINTAINER_RECIPIENT" ] || die "recipients must be distinct"
  [[ "$HR_ACME_EMAIL" =~ ^[A-Za-z0-9._+-]+@[A-Za-z0-9.-]+\.[A-Za-z]+$ ]] || die "invalid ACME email"
  # A candidate that sends email: the reply-to mailbox comes from the environment, never from this
  # repository. The messages name the rule, never the value.
  if email_release "$RC"; then
    [ -n "${HR_EMAIL_REPLY_TO:-}" ] ||
      die "required environment variable is unset: HR_EMAIL_REPLY_TO ($RC sends email: the monitored support mailbox that staging's mail names as its reply-to, docs/EMAIL_PLAN.md E7 step 4)"
    [[ "$HR_EMAIL_REPLY_TO" =~ ^[A-Za-z0-9._+-]+@[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)+$ ]] ||
      die "HR_EMAIL_REPLY_TO is not an email address"
    local reply_domain
    reply_domain=$(LC_ALL=C tr '[:upper:]' '[:lower:]' <<< "${HR_EMAIL_REPLY_TO#*@}")
    if [[ "$reply_domain" =~ (^|\.)(example\.(com|net|org)|example|invalid|localhost|test)$ ]]; then
      die "HR_EMAIL_REPLY_TO is on a placeholder domain; use the monitored support mailbox"
    fi
    case "$reply_domain" in
      "${EMAIL_FROM_ADDRESS#*@}" | *".${EMAIL_FROM_ADDRESS#*@}")
        die "HR_EMAIL_REPLY_TO is on the sending domain, which receives no mail; use the monitored support mailbox" ;;
    esac
  fi
  python3 -I - "$HR_OPERATOR_IP" <<'PY'
import ipaddress, sys
try:
    ip = ipaddress.ip_address(sys.argv[1])
except ValueError:
    raise SystemExit("HR_OPERATOR_IP must be an IPv4 address")
if ip.version != 4 or not ip.is_global:
    raise SystemExit("HR_OPERATOR_IP must be the public IPv4 address allowlisted in the staging NSG")
PY
  [ -f "$HR_STAGING_HOST_AGEKEY" ] || die "staging host age identity file does not exist"
  [ -f "$HR_STAGING_DUMPS_AGEKEY" ] || die "staging dump age identity file does not exist"
  [ -f "$HR_STAGING_STORE_FILE" ] || die "encrypted staging store does not exist"
  [ -f "$REPO_ROOT/deploy/.env.prod.example" ] || die "run this script from a HookRelay checkout"
  [ -f "$REPO_ROOT/docs/operations/staging-deployment.md" ] || die "staging runbook is missing from this checkout"
  python3 -I - "$HR_STAGING_HOST_AGEKEY" "$HR_STAGING_DUMPS_AGEKEY" <<'PY'
import os, stat, sys
for p in sys.argv[1:]:
    if stat.S_IMODE(os.stat(p).st_mode) & 0o077:
        raise SystemExit("age identity file is group/other accessible; chmod 600 it before continuing")
PY
  for cmd in az gh git ssh scp ssh-keygen cosign age-keygen age docker curl openssl nc jq python3 flock timeout; do require_command "$cmd"; done
  if ! command -v sha256sum >/dev/null 2>&1 && ! command -v shasum >/dev/null 2>&1; then
    die "need sha256sum or shasum"
  fi
  mkdir -p "$GD_LOCAL" "$STATE_DIR" "$CHECKPOINT_DIR"
  chmod 0700 "$GD_LOCAL" "$STATE_DIR" "$CHECKPOINT_DIR"
  [ ! -L "$STATE_DIR" ] && [ ! -L "$CHECKPOINT_DIR" ] || die "symlinked state directory refused"
  # A fixed per-user lock also prevents concurrent runs with different GD_LOCAL values.
  exec 9>"$HOME/.hookrelay-staging-deploy.lock"
  flock -n 9 || die "another staging deployment is running"
  touch "$LOG_FILE"
  chmod 0600 "$LOG_FILE"
  verify_local_identities
}

verify_local_identities() {
  [ "$(age-keygen -y "$HR_STAGING_HOST_AGEKEY")" = "$HR_STAGING_HOST_RECIPIENT" ] ||
    die "staging host identity does not match HR_STAGING_HOST_RECIPIENT"
  [ "$(age-keygen -y "$HR_STAGING_DUMPS_AGEKEY")" = "$HR_STAGING_DUMPS_RECIPIENT" ] ||
    die "staging dump identity does not match HR_STAGING_DUMPS_RECIPIENT"
}

# The manifest binds the state to one candidate (RC and N1 with their pinned commits) and to the
# deployment's inputs. Modes:
#   init           create it, or require an identical one (resume of the same candidate);
#   recheck        an existing one whose inputs match except the store and the operator address, which
#                  the game day's rotations and the operator's network change without making it another
#                  deployment (--recheck 13 changes nothing);
#   operator-ip-check, operator-ip-write
#                  only the operator address differs from the deployment's inputs (neither the
#                  candidate nor the store and the host identity, which the game day may have rotated,
#                  is one of them); write
#                  records the address and changes nothing else;
#   revoke         --revoke-drill: the deployment's inputs match except the candidate and the store (a
#                  drill policy belongs to the storage account, and --upgrade refuses until it is
#                  revoked), so an older candidate's or an upgrading state is accepted;
#   upgrade-check  prints begin (the state is a completed deployment of an older pinned candidate) or
#                  resume (an upgrade to this RC is in progress); writes nothing;
#   upgrade-begin  records RC and N1 with the upgrade's origin; from now on only --upgrade and
#                  --update-operator-ip accept the state;
#   upgrade-complete
#                  ends the upgrade: the origin moves to the history.
initialise_manifest() {
  local mode=${1:-init} store_sha rc_sha n1_sha reply_to
  store_sha=$(sha_file "$HR_STAGING_STORE_FILE")
  assert_release_tag "$RC"
  assert_release_tag "$N1"
  rc_sha=$(pinned_commit "$RC")
  n1_sha=$(pinned_commit "$N1")
  reply_to=$(email_reply_to) || die "could not determine the email reply-to setting"
  python3 -I - "$MANIFEST" "$mode" "${RELEASE_TABLE[*]}" "$RC" "$N1" "$HR_RG" "$HR_STAGING_BACKUP_ACCOUNT" \
    "$HR_OPERATOR_IP" "$HR_STAGING_HOST_RECIPIENT" "$HR_STAGING_DUMPS_RECIPIENT" \
    "$store_sha" "$rc_sha" "$n1_sha" "$SUBSCRIPTION_ID" "$HR_ACME_EMAIL" "$HR_STAGING_MAINTAINER_RECIPIENT" "$SCHEMA" \
    "$reply_to" <<'PY'
import json, os, sys
from datetime import datetime, timezone
(path, mode, table, rc, n1, rg, account, operator_ip, host_recipient, dump_recipient, store_sha, rc_sha,
 n1_sha, subscription, email, maintainer, schema, reply_to) = sys.argv[1:]
order = [entry.split("=", 1) for entry in table.split()]
pinned = dict(order)
position = {tag: i for i, (tag, _) in enumerate(order)}
current = {
  "rc": rc, "n1": n1, "rc_commit": rc_sha, "n1_commit": n1_sha, "resource_group": rg,
  "backup_account": account, "operator_ip": operator_ip, "host_recipient": host_recipient,
  "dump_recipient": dump_recipient, "store_sha256": store_sha, "subscription": subscription,
  "acme_email": email, "maintainer": maintainer, "schema": schema, "email_reply_to": reply_to
}
# The reply-to mailbox belongs to the candidate: empty for one without email (v0.3.x), set from v0.4.0.
CANDIDATE = ("rc", "n1", "rc_commit", "n1_commit", "schema", "email_reply_to")
# What the game day and its P11 cleanup rotate: the store, and the host identity with its recipient. An
# upgrade records the current ones; assert_upgrade_hosts proves over SSH that the host's store is
# HR_STAGING_STORE_FILE, whose recipients are exactly the current two (validate_store).
ROTATED = ("store_sha256", "host_recipient")
# A state recorded before an input existed: its value then (a v0.3.x state has no email settings).
LEGACY = {"email_reply_to": ""}
different = "deployment state belongs to different inputs; do not reuse it. Choose a new GD_LOCAL after investigating."

def inputs(d, skip=()):
    return {k: d.get(k, LEGACY.get(k)) for k in current if k not in skip}

def write(d):
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(d, f, indent=2, sort_keys=True); f.write("\n")
    os.chmod(tmp, 0o600)
    os.replace(tmp, path)

def load(required):
    if not os.path.exists(path):
        if required:
            raise SystemExit(required)
        return None
    with open(path, encoding="utf-8") as f:
        old = json.load(f)
    if not isinstance(old, dict) or set(old) - set(current) - {"history", "upgrade"}:
        raise SystemExit("the deployment manifest is not a known format; inspect the state")
    return old

def same_candidate(old):
    """Refuses state of another candidate, of an older runner, or of an upgrade in progress."""
    if "upgrade" in old:
        raise SystemExit(f"an upgrade from {old['upgrade']['from']['rc']} to {old['rc']} is in progress; "
                         "finish it with --upgrade before any other mode")
    if old.get("schema") != schema:
        raise SystemExit(f"the deployment state was recorded before the release table (schema {old.get('schema')}, "
                         f"{old.get('rc')}); move it to {rc} with --upgrade, or choose a new GD_LOCAL for a new host")
    if (old.get("rc"), old.get("n1")) != (rc, n1):
        raise SystemExit(f"the deployment state belongs to {old.get('rc')} (N-1 {old.get('n1')}), this run to {rc} "
                         f"(N-1 {n1}); never mix their checkpoints: move it with --upgrade, or choose a new GD_LOCAL")

if mode == "init":
    old = load(None)
    if old is None:
        write(current)
    else:
        same_candidate(old)
        if inputs(old) != current:
            raise SystemExit(different)
elif mode == "recheck":
    old = load("no deployment manifest; --recheck 13 needs the state of the deployment")
    same_candidate(old)
    if inputs(old, ("store_sha256", "operator_ip")) != inputs(current, ("store_sha256", "operator_ip")):
        raise SystemExit(different)
elif mode == "revoke":
    old = load("no deployment manifest; nothing to revoke")
    if inputs(old, CANDIDATE + ("store_sha256",)) != inputs(current, CANDIDATE + ("store_sha256",)):
        raise SystemExit(different)
elif mode in ("operator-ip-check", "operator-ip-write"):
    old = load("no deployment manifest; nothing to update")
    if old.get("operator_ip") == operator_ip:
        raise SystemExit("the deployment state already records this operator address")
    skip = CANDIDATE + ROTATED + ("operator_ip",)
    if inputs(old, skip) != inputs(current, skip):
        raise SystemExit("inputs other than the operator address differ from the deployment state; refusing the update")
    if mode == "operator-ip-write":
        write(dict(old, operator_ip=operator_ip))
elif mode in ("upgrade-check", "upgrade-begin"):
    old = load("no deployment state; --upgrade moves an existing deployment")
    if "upgrade" in old:
        if inputs(old) != current:
            raise SystemExit(f"the upgrade in progress moves to {old['rc']} with other inputs; {different}")
        if mode == "upgrade-begin":
            raise SystemExit("the upgrade has already begun")
        print("resume")
        raise SystemExit(0)
    previous = old.get("rc")
    if previous == rc:
        raise SystemExit(f"the deployment state is already at {rc}; nothing to upgrade: run --recheck 13")
    if previous not in pinned:
        raise SystemExit(f"the deployment's candidate {previous} is not in the runner's pinned release table; refusing to upgrade from it")
    if old.get("rc_commit") != pinned[previous]:
        raise SystemExit(f"the deployment state records {previous} at {old.get('rc_commit')}, not the pinned commit {pinned[previous]}; refusing")
    if position[previous] >= position[rc]:
        raise SystemExit(f"refusing to move from {previous} to the older {rc}")
    if old.get("operator_ip") != operator_ip:
        raise SystemExit("the operator address differs from the deployment state; record it first with --update-operator-ip")
    # The upgrade keeps a recorded reply-to line (build_upgrade_env_file appends the email settings only
    # once), so another mailbox would stop it after its checkpoints moved: refuse it before the begin.
    # The values are never printed.
    if old.get("email_reply_to") and old.get("email_reply_to") != reply_to:
        raise SystemExit("HR_EMAIL_REPLY_TO is not the reply-to mailbox the deployment recorded; an upgrade keeps it: "
                         "set HR_EMAIL_REPLY_TO to the recorded mailbox (changing it is a separate, reviewed edit of the "
                         "host's environment file)")
    if inputs(old, CANDIDATE + ROTATED) != inputs(current, CANDIDATE + ROTATED):
        raise SystemExit(different)
    if mode == "upgrade-check":
        print("begin")
    else:
        origin = {"rc": previous, "rc_commit": old.get("rc_commit"), "n1": old.get("n1"), "n1_commit": old.get("n1_commit"),
                  "store_sha256": old.get("store_sha256")}
        if old.get("host_recipient") != host_recipient:
            origin["host_recipient"] = old.get("host_recipient")
        started = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        write(dict(current, history=old.get("history", []), upgrade={"from": origin, "started_at": started}))
elif mode == "upgrade-complete":
    old = load("no deployment manifest")
    if "upgrade" not in old or inputs(old) != current:
        raise SystemExit("no upgrade to this candidate is in progress; refusing")
    done = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    origin = dict(old["upgrade"]["from"], superseded_at=done, upgraded_to=rc)
    write(dict(current, history=old.get("history", []) + [origin]))
else:
    raise SystemExit("unknown manifest mode")
PY
}

plan() {
  cat <<'PLAN'
§3   Preconditions: release, R9.1 gate, Azure scope, local identities
§4   Start the two existing staging VMs; verify sizes and CPU credits
§5   Verify host fingerprints, SSH hardening, host baseline and closed ports
§6   Download RC's and N1's release assets; verify asset digests, signatures and attestations
§7   Check out RC's pinned commit on both hosts; install digest files
§8   Install and verify the staging host egress firewall (second SSH session required)
§9   Install pinned SOPS and age on the application host
§10  Copy and validate only the encrypted staging store (eleven entries; twelve with resend-api-key from v0.4.0)
§11  Create the staging environment file (38 keys; 45 with the email settings from v0.4.0) and the PostgreSQL volume once
§12  Deploy and verify the separate HTTPS webhook receiver
§13  Unlock the application host from stdin and deploy RC
§14  Verify all four public certificates and HTTP contracts
§15  MANUAL: bootstrap Keycloak, configure realm, create gd-owner/gd-member, remove tmp-admin
§16  Run and verify the egress isolation checks
§17  Configure pgBackRest, schedules and the first full backup
§18  Verify encrypted logical dumps off-host without writing plaintext dumps
§19  Create a short-lived read/list SAS, run the isolated restore drill, revoke the SAS
§20  MANUAL: create synthetic tenants/endpoints and prove criterion 13 independently
§21  Final host security, egress, resource and health checks
Not included: §22 lock/deallocate; game-day GD-1..GD-7 and identity scenarios.

--upgrade (a host deployed with an earlier candidate, started and unlocked): a fresh dump of the
databases, §6, §7, §11 (the four image lines, and the
email settings when RC adds them), §12 (the receiver from RC's checkout) and §13 (firewall reload, Docker's drop-in, the store with resend-api-key when RC
turns email on, unlock, deploy, egress and email-provider checks when RC sends email, §13
assertions) for RC; then the release's manual steps and --recheck 13.
PLAN
}

status() {
  if [ ! -d "$CHECKPOINT_DIR" ]; then
    printf 'No staging deployment state at %s\n' "$STATE_DIR"
    return 0
  fi
  printf 'State: %s\n' "$STATE_DIR"
  if [ -f "$MANIFEST" ] && [ ! -L "$MANIFEST" ]; then
    # Only the candidate and the upgrade's state; no other recorded input is printed.
    python3 -I - "$MANIFEST" <<'PY'
import json, sys
m = json.load(open(sys.argv[1], encoding="utf-8"))
print(f"Candidate: {m.get('rc')} (N-1 {m.get('n1')}), manifest schema {m.get('schema')}")
if "upgrade" in m:
    print(f"Upgrade from {m['upgrade']['from']['rc']} in progress: run --upgrade to finish it")
for h in m.get("history", []):
    print(f"Superseded: {h.get('rc')} at {h.get('superseded_at')} (its checkpoints: superseded/{h.get('rc')})")
PY
  fi
  local id
  for id in 03 04 05 06 07 08 09 10 11 12 13 14 15 16 17 18 19 20 21; do
    if is_done "$id"; then
      printf '  §%s %s\n' "$id" "$(cat "$CHECKPOINT_DIR/$id.done")"
    else
      printf '  §%s pending\n' "$id"
    fi
  done
  [ ! -f "$LOG_FILE" ] || { printf '\nLast UTC events:\n'; tail -n 8 "$LOG_FILE"; }
}

preflight() {
  local account_json storage_rg group_state
  account_json=$(az account show --output json)
  printf '%s\n' "$account_json" | jq -e '.name == "Azure for Students" and .state == "Enabled"' >/dev/null ||
    die "Azure CLI is not on the enabled Azure for Students subscription"
  group_state=$(az group show --name "$STAGING_RG" --query properties.provisioningState --output tsv)
  [ "$group_state" = Succeeded ] ||
    die "resource group $STAGING_RG is not Succeeded"
  storage_rg=$(az storage account show --name "$HR_STAGING_BACKUP_ACCOUNT" --query resourceGroup --output tsv)
  [ "$storage_rg" = "$STAGING_RG" ] || die "backup account is not in $STAGING_RG; refusing policy operations"
  assert_release_tag "$RC"
  assert_release_tag "$N1"
  assert_release_published "$RC"
  assert_release_published "$N1"
  assert_release_workflow "$RC"
  assert_release_workflow "$N1"
  local vm
  for vm in "$APP_VM" "$RECEIVER_VM"; do
    az vm show --resource-group "$STAGING_RG" --name "$vm" --query id --output tsv >/dev/null ||
      die "expected VM $vm is absent from $STAGING_RG"
  done
  printf 'Preflight passed: subscription, resource group, storage account, release and release workflow.\n'
  printf 'Confirm README.md and docs/verification/FAILURE_INJECTION_EVIDENCE.md on main still record R9.1 Gate B PASS.\n'
  confirm "Confirm R9.1 Gate B is PASS on main and this run will touch only hr-staging and hr-staging-receiver."
  if email_release "$RC"; then confirm_email_prerequisites; fi
}

start_vms() {
  confirm "Start only $APP_VM and $RECEIVER_VM in $STAGING_RG?"
  local vm state app_size receiver_size
  for vm in "$APP_VM" "$RECEIVER_VM"; do
    state=$(az vm get-instance-view --resource-group "$STAGING_RG" --name "$vm" \
      --query "instanceView.statuses[?starts_with(code, 'PowerState/')].displayStatus | [0]" --output tsv)
    if [ "$state" != "VM running" ]; then
      az vm start --resource-group "$STAGING_RG" --name "$vm"
    fi
  done
  for vm in "$APP_VM" "$RECEIVER_VM"; do
    state=$(az vm get-instance-view --resource-group "$STAGING_RG" --name "$vm" \
      --query "instanceView.statuses[?starts_with(code, 'PowerState/')].displayStatus | [0]" --output tsv)
    [ "$state" = "VM running" ] || die "$vm is not running ($state)"
  done
  az vm list --resource-group "$STAGING_RG" --query "[].{name:name,size:hardwareProfile.vmSize}" --output table
  app_size=$(az vm show -g "$STAGING_RG" -n "$APP_VM" --query hardwareProfile.vmSize -o tsv)
  receiver_size=$(az vm show -g "$STAGING_RG" -n "$RECEIVER_VM" --query hardwareProfile.vmSize -o tsv)
  [ "$app_size" = "Standard_B2s_v2" ] || die "$APP_VM size drift: $app_size"
  [ "$receiver_size" = "Standard_B2ts_v2" ] || die "$RECEIVER_VM size drift: $receiver_size"
  if [ "$(cat "$STATE_DIR/auto-shutdown-reminder" 2>/dev/null || true)" != auto-shutdown-disabled ]; then
    local shutdown_choice
    printf '\nKeep 19:00 UTC auto-shutdown? Type KEEP (default) or DISABLE for a longer session: ' >&2
    IFS= read -r shutdown_choice
    case "$shutdown_choice" in
      ""|KEEP) note "Keeping the existing staging auto-shutdown schedule" ;;
      DISABLE)
    printf '%s\n' "auto-shutdown-change-pending" > "$STATE_DIR/auto-shutdown-reminder"
    az vm auto-shutdown --resource-group "$STAGING_RG" --name "$APP_VM" --off
    az vm auto-shutdown --resource-group "$STAGING_RG" --name "$RECEIVER_VM" --off
    printf '%s\n' "auto-shutdown-disabled" > "$STATE_DIR/auto-shutdown-reminder"
    chmod 0600 "$STATE_DIR/auto-shutdown-reminder"
      ;;
      *) die "unknown auto-shutdown choice" ;;
    esac
  fi
  az monitor metrics list --resource "$(az vm show -g "$STAGING_RG" -n "$APP_VM" --query id -o tsv)" \
    --metric "CPU Credits Remaining" --interval PT5M --offset 1h --output table
}

ssh_alias_check() {
  local alias=$1 expected_host=$2 cfg host user identities
  cfg=$(command ssh -G "$alias" 2>/dev/null) || die "SSH alias $alias cannot be resolved"
  host=$(printf '%s\n' "$cfg" | awk '$1=="hostname" {print $2; exit}')
  user=$(printf '%s\n' "$cfg" | awk '$1=="user" {print $2; exit}')
  identities=$(printf '%s\n' "$cfg" | awk '$1=="identitiesonly" {print $2; exit}')
  [ "$host" = "$expected_host" ] || die "$alias resolves to $host, expected $expected_host"
  [ "$user" = "deploy" ] || die "$alias user is not deploy"
  [ "$identities" = "yes" ] || die "$alias must set IdentitiesOnly yes"
}

verify_fingerprint() {
  local vm=$1 alias=$2 expected_host=$3 output key fingerprint previous
  ssh_alias_check "$alias" "$expected_host"
  output=$(az vm run-command invoke --resource-group "$STAGING_RG" --name "$vm" \
    --command-id RunShellScript --scripts 'cat /etc/ssh/ssh_host_ed25519_key.pub' \
    --query 'value[0].message' --output tsv)
  key=$(printf '%s\n' "$output" | awk '$1=="ssh-ed25519" && $2 ~ /^[A-Za-z0-9+/=]+$/ {print $1 " " $2}')
  [[ "$key" =~ ^ssh-ed25519\ [A-Za-z0-9+/=]+$ ]] || die "Azure did not return exactly one SSH host key for $vm"
  fingerprint=$(printf '%s\n' "$key" | ssh-keygen -lf -)
  printf '%s Azure host fingerprint: %s\n' "$vm" "$fingerprint"
  previous=$(awk -v host="$alias" '$1==host {print $2 " " $3}' "$KNOWN_HOSTS")
  if [ -n "$previous" ]; then
    [ "$previous" = "$key" ] || die "Azure host key changed; investigate before continuing"
  else
    confirm "Trust the $vm key returned by Azure for this staging VM? Compare the fingerprint out of band."
    printf '%s %s\n' "$alias" "$key" >> "$KNOWN_HOSTS"
  fi
  ssh -n "$alias" true
}

# All remote commands use the Azure-pinned key and assert hostname on the SAME connection.
# `ssh -n host command` gives the command /dev/null as stdin; without -n the wrapper preserves stdin
# (the unlock identity, the drill SAS, remote_script's script) and never allocates a TTY.
ssh_options() {
  local expected=$APP_HOST
  [ "$1" != "$RECEIVER_VM" ] || expected=$RECEIVER_HOST
  SSH_OPTIONS=(-o "HostName=$expected" -o StrictHostKeyChecking=yes -o "UserKnownHostsFile=$KNOWN_HOSTS"
    -o GlobalKnownHostsFile=/dev/null -o HostKeyAlgorithms=ssh-ed25519
    -o UpdateHostKeys=no -o CheckHostIP=no -o "HostKeyAlias=$1"
    -o BatchMode=yes -o ConnectTimeout=15 -o ServerAliveInterval=15 -o ServerAliveCountMax=3
    -o ControlMaster=no -o ControlPath=none -o ProxyCommand=none -o ProxyJump=none
    -o ClearAllForwardings=yes -o RequestTTY=no -o ForwardAgent=no -o PermitLocalCommand=no
    -o KnownHostsCommand=none -o CanonicalizeHostname=no -o IdentitiesOnly=yes -o User=deploy -o Port=22)
}
ssh() {
  local host
  local -a no_stdin=()
  if [ "${1:-}" = -T ]; then shift; fi
  if [ "${1:-}" = -n ]; then no_stdin=(-n); shift; fi
  host=$1; shift
  case "$host" in "$APP_VM"|"$RECEIVER_VM") ;; *) die "unexpected SSH target" ;; esac
  [ "$#" = 1 ] || die "SSH wrapper requires a single remote command"
  ssh_options "$host"
  local guard="" expected_boot app_boot receiver_boot
  if [ "$BOOT_GUARD" = 1 ]; then
    read -r app_boot receiver_boot < "$BOOT_FILE" || die "cannot read the recorded boot identities"
    expected_boot=$app_boot; [ "$host" != "$RECEIVER_VM" ] || expected_boot=$receiver_boot
    guard="test \"\$(cat /proc/sys/kernel/random/boot_id)\" = '$expected_boot' || exit 97; "
  fi
  timeout --foreground 3h "$(type -P ssh)" "${no_stdin[@]}" "${SSH_OPTIONS[@]}" "$host" "set -o pipefail; test \"\$(uname -n)\" = '$host' || exit 96; $guard$1"
}
scp() {
  local source=$1 destination=$2 host=${2%%:*}
  case "$host" in "$APP_VM"|"$RECEIVER_VM") ;; *) die "unexpected SCP target" ;; esac
  ssh -n "$host" true
  ssh_options "$host"
  timeout --foreground 15m "$(type -P scp)" "${SSH_OPTIONS[@]}" -- "$source" "$destination" </dev/null
}

# Every remote script runs through remote_script. With `bash -s`, a command that reads its standard
# input (`docker compose exec -T` forwards it, as deploy.sh --check does) consumed the rest of the
# script; bash then reached EOF and exited 0 without running the remaining checks. Here the remote
# side reads the whole script first and runs it with /dev/null as standard input. The script's last
# command prints a per-call random token. The remote side refuses (exit 98) a script that does not
# end with that command, so a truncated transfer runs nothing; locally the token must end the last
# output line, so a script that stops early without failing fails closed too. Errexit is off inside
# the `if`, so the pipeline's members must fail explicitly. Arguments become $1, $2, ...
remote_script() {
  local host=$1 token body arg command
  local -a statuses
  shift
  token=$(python3 -I -c 'import secrets; print("hookrelay-remote-done-" + secrets.token_hex(16))') ||
    die "could not create a completion token"
  [[ "$token" =~ ^hookrelay-remote-done-[0-9a-f]{32}$ ]] || die "invalid completion token"
  body=$(cat) || die "could not read the remote script"
  command="sudo -n bash -c 'script=\$(cat); token=\$1; shift; case \$script in *\"\$token\") ;; *) echo \"remote-script: incomplete script; not run\" >&2; exit 98 ;; esac; exec bash -c \"\$script\" remote-script \"\$@\" </dev/null' remote-script '$token'"
  for arg in "$@"; do
    [[ "$arg" =~ ^[A-Za-z0-9._:/@+=-]+$ ]] || die "unsafe remote script argument"
    command+=" '$arg'"
  done
  # shellcheck disable=SC2029 # The command is built locally from a fixed string and checked arguments.
  if printf '%s\nprintf "%%s\\n" %s\n' "$body" "$token" | ssh "$host" "$command" | require_token "$token"; then
    return 0
  else
    statuses=("${PIPESTATUS[@]}")
  fi
  [ "${statuses[1]:-255}" = 0 ] || return "${statuses[1]:-255}"
  die "the remote script on $host ended without its completion token; its outcome is unknown"
}

# Passes the output through without the token and succeeds only if the token ends the last line
# (it follows output that lacked a final newline on the same line).
require_token() {
  local token=$1 line last=""
  while IFS= read -r line || [ -n "$line" ]; do
    last=$line
    line=${line%"$token"}
    [ -z "$line" ] && [ "$last" != "$line" ] || printf '%s\n' "$line"
  done
  [[ "$last" == *"$token" ]]
}

check_one_host() {
  local alias=$1
  remote_script "$alias" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
cloud-init status --long | sed -n '1,3p'
cloud-init status --wait >/dev/null
cloud_status=$(cloud-init status --long)
grep -qxF 'status: done' <<< "$cloud_status"
docker_root=$(docker info --format '{{.DockerRootDir}}')
docker_version=$(docker info --format '{{.ServerVersion}}')
compose_version=$(docker compose version --short)
printf 'DockerRootDir=%s ServerVersion=%s Compose=%s\n' "$docker_root" "$docker_version" "$compose_version"
[ "$docker_root" = /srv/hookrelay-data/docker ]
[ "$docker_version" = 29.10.1 ]
[ "$compose_version" = 5.8.1 ]
dpkg-query --show docker-ce docker-ce-cli containerd.io docker-compose-plugin
[ "$(dpkg-query -W -f='${Version}' docker-ce)" = '5:29.10.1-1~ubuntu.24.04~noble' ]
[ "$(dpkg-query -W -f='${Version}' docker-ce-cli)" = '5:29.10.1-1~ubuntu.24.04~noble' ]
[ "$(dpkg-query -W -f='${Version}' containerd.io)" = '2.4.2-4~ubuntu.24.04~noble' ]
[ "$(dpkg-query -W -f='${Version}' docker-compose-plugin)" = '5.8.1-1~ubuntu.24.04~noble' ]
holds=$(apt-mark showhold)
for package in docker-ce docker-ce-cli containerd.io docker-compose-plugin; do
  grep -qxF "$package" <<< "$holds" || { echo "$package is not held" >&2; exit 1; }
done
mount_info=$(findmnt --target /srv/hookrelay-data --output SOURCE,FSTYPE,OPTIONS)
printf '%s\n' "$mount_info"
[ "$(findmnt -n -o TARGET --target /srv/hookrelay-data)" = /srv/hookrelay-data ]
[ "$(findmnt -n -o FSTYPE --target /srv/hookrelay-data)" = ext4 ]
sshd_config=$(sshd -T)
for setting in 'passwordauthentication no' 'kbdinteractiveauthentication no' 'permitrootlogin no'; do
  grep -qxF "$setting" <<< "$sshd_config" || { echo "sshd setting mismatch: $setting" >&2; exit 1; }
done
nftables_state=$(systemctl is-enabled nftables.service || true)
[ "$nftables_state" = masked ]
free -m
swap=$(swapon --show --noheadings)
[ -z "$swap" ] || { echo "swap is enabled" >&2; exit 1; }
if [ -f /var/run/reboot-required ]; then echo "REBOOT-REQUIRED: reboot this host, then rerun §5" >&2; exit 75; fi
REMOTE
  local auth_output auth_status
  ssh_options "$alias"
  auth_status=0
  auth_output=$(LC_ALL=C timeout --foreground 30s "$(type -P ssh)" -n "${SSH_OPTIONS[@]}" -o PubkeyAuthentication=no \
    -o PreferredAuthentications=password,keyboard-interactive "$alias" true 2>&1) || auth_status=$?
  [ "$auth_status" = 255 ] && [[ "$auth_output" == *'Permission denied (publickey)'* ]] ||
    die "$alias password-auth probe did not prove publickey-only rejection"
  printf '%s password-auth probe: denied as expected\n' "$alias"
}

verify_hosts() {
  verify_fingerprint "$APP_VM" "$APP_VM" "$APP_HOST"
  verify_fingerprint "$RECEIVER_VM" "$RECEIVER_VM" "$RECEIVER_HOST"
  check_one_host "$APP_VM"
  check_one_host "$RECEIVER_VM"
  local available
  available=$(ssh -n "$RECEIVER_VM" "free -m | awk '/^Mem:/ {print \$7}'" 2>/dev/null || true)
  [ -n "$available" ] || die "could not read receiver available memory"
  [ "$available" -ge 200 ] || die "receiver has less than 200 MiB available"
  check_closed_ports
}

check_closed_ports() {
  local app_ip receiver_ip
  app_ip=$(az vm list-ip-addresses -g "$STAGING_RG" -n "$APP_VM" --query '[0].virtualMachine.network.publicIpAddresses[0].ipAddress' -o tsv)
  receiver_ip=$(az vm list-ip-addresses -g "$STAGING_RG" -n "$RECEIVER_VM" --query '[0].virtualMachine.network.publicIpAddresses[0].ipAddress' -o tsv)
  python3 -I - "$app_ip" "$receiver_ip" "$APP_HOST" "$AUTH_HOST" "$DASH_HOST" "$RECEIVER_HOST" <<'PYCODE'
import errno,ipaddress,socket,sys
app,receiver=sys.argv[1:3]; hosts=sys.argv[3:]; assert app!=receiver
for address in (app,receiver):
    ip=ipaddress.ip_address(address); assert ip.version==4 and ip.is_global,'invalid staging public IPv4'
for host,expected in zip(hosts,(app,app,app,receiver)):
    addrs={x[4][0] for x in socket.getaddrinfo(host,None,socket.AF_UNSPEC,socket.SOCK_STREAM)}
    assert addrs=={expected},'DNS differs from the Azure VM address or exposes IPv6'
for host,addr in ((hosts[0],app),(hosts[3],receiver)):
    for port in (8080,9090,9091,9093,5432,5672,15672,3000,8081,9000):
        with socket.socket(socket.AF_INET,socket.SOCK_STREAM) as sock:
            sock.settimeout(5)
            try: sock.connect((addr,port))
            except TimeoutError: pass
            except OSError as exc:
                if exc.errno not in (errno.ECONNREFUSED,errno.ETIMEDOUT): raise SystemExit(f'{host}:{port} inconclusive network probe')
            else: raise SystemExit(f'{host}:{port} unexpectedly open')
        print(f'closed/filtered {host}:{port}')
PYCODE
}

sha_check() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum -c "$1"; else shasum -a 256 -c "$1"; fi
}

verify_signature() {
  local ref=$1 attest=$2 tag=$3
  local identity="https://github.com/Lord-Lava/hookrelay/.github/workflows/release.yml@refs/tags/$tag"
  local issuer="https://token.actions.githubusercontent.com"
  cosign verify --certificate-identity "$identity" --certificate-oidc-issuer "$issuer" "$ref" >/dev/null
  if [ "$attest" = yes ]; then
    cosign verify-attestation --type cyclonedx --certificate-identity "$identity" \
      --certificate-oidc-issuer "$issuer" "$ref" >/dev/null
  fi
}

download_release() {
  local tag=$1 dir=$2 need_all=$3 count file
  mkdir -p "$dir"
  gh release view "$tag" --repo "$REPO" --json tagName,isDraft |
    jq -e --arg tag "$tag" '.tagName == $tag and .isDraft == false' >/dev/null || die "release $tag is missing or draft"
  if [ "$need_all" = yes ]; then
    gh release download "$tag" --repo "$REPO" --pattern '*-digest.txt' --dir "$dir" --clobber
    count=0
    for file in "$dir"/*-digest.txt; do [ -f "$file" ] && count=$((count+1)); done
    [ "$count" = 4 ] || die "$tag must publish four digest assets; found $count"
    gh api "repos/$REPO/releases/tags/$tag" \
      --jq '.assets[] | select(.name | endswith("-digest.txt")) | select(.digest != null) | "\(.digest | sub("^sha256:"; ""))  \(.name)"' \
      > "$dir/assets.sha256"
    count=$(wc -l < "$dir/assets.sha256" | tr -d ' ')
    if [ "$count" = 4 ]; then
      (cd "$dir" && sha_check assets.sha256)
    elif [ "$count" = 0 ]; then
      warn "GitHub did not expose asset digests for $tag; cosign signatures/attestations remain mandatory."
    else
      die "GitHub returned only $count of four asset digests for $tag"
    fi
    for file in image-digest.txt frontend-image-digest.txt postgres-image-digest.txt keycloak-image-digest.txt; do
      python3 -I - "$dir/$file" <<'PY'
import re, sys
value=open(sys.argv[1], encoding="utf-8").read().strip()
from pathlib import Path
name = Path(sys.argv[1]).name
repo = {"image-digest.txt":"hookrelay", "frontend-image-digest.txt":"hookrelay-frontend", "postgres-image-digest.txt":"hookrelay-postgres", "keycloak-image-digest.txt":"hookrelay-keycloak"}[name]
if not re.fullmatch(r"ghcr\.io/lord-lava/"+repo+r"@sha256:[0-9a-f]{64}", value):
    raise SystemExit(f"invalid image digest reference in {sys.argv[1]}")
PY
    done
    verify_signature "$(cat "$dir/image-digest.txt")" yes "$tag"
    verify_signature "$(cat "$dir/frontend-image-digest.txt")" yes "$tag"
    verify_signature "$(cat "$dir/postgres-image-digest.txt")" no "$tag"
    verify_signature "$(cat "$dir/keycloak-image-digest.txt")" no "$tag"
    printf 'four image references, signatures and backend/frontend SBOM attestations verified for %s\n' "$tag"
  else
    gh release download "$tag" --repo "$REPO" --pattern 'image-digest.txt' --dir "$dir" --clobber
    [ -s "$dir/image-digest.txt" ] || die "$tag image-digest.txt is missing"
    python3 -I - "$dir/image-digest.txt" <<'PY'
import re, sys
value=open(sys.argv[1], encoding="utf-8").read().strip()
if not re.fullmatch(r"ghcr\.io/lord-lava/hookrelay@sha256:[0-9a-f]{64}", value):
    raise SystemExit("invalid N1 backend image digest")
PY
    verify_signature "$(cat "$dir/image-digest.txt")" yes "$tag"
    printf 'rollback image signature and SBOM attestation verified for %s\n' "$tag"
  fi
}

download_and_verify_releases() {
  local cosign_version rc_sha
  cosign_version=$(cosign version 2>&1)
  grep -Eq '(^|[[:space:]])v?3\.1\.6([[:space:]]|$)' <<< "$cosign_version" || die "cosign 3.1.6 is required by the runbook"
  assert_release_tag "$RC"
  assert_release_tag "$N1"
  assert_release_published "$RC"
  assert_release_published "$N1"
  assert_release_workflow "$RC"
  assert_release_workflow "$N1"
  rc_sha=$(pinned_commit "$RC")
  download_release "$RC" "$GD_LOCAL/release-$RC" yes
  download_release "$N1" "$GD_LOCAL/release-$N1" no
  printf '%s\n' "$rc_sha" > "$GD_LOCAL/release-$RC/rc-commit.txt"
  chmod 0600 "$GD_LOCAL/release-$RC/rc-commit.txt"
  release_hashes > "$STATE_DIR/release-hashes.tmp"
  mv "$STATE_DIR/release-hashes.tmp" "$STATE_DIR/release-hashes"
}

checkout_hosts() {
  local commit host file
  commit=$(cat "$GD_LOCAL/release-$RC/rc-commit.txt")
  for host in "$APP_VM" "$RECEIVER_VM"; do
    remote_script "$host" "$RC" "$commit" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
tag=$1 commit=$2
if [ ! -d /opt/hookrelay/.git ]; then
  sudo -n git clone https://github.com/Lord-Lava/hookrelay.git /opt/hookrelay
fi
sudo -n git -C /opt/hookrelay fetch --tags --force
sudo -n git -C /opt/hookrelay checkout --detach "$tag"
actual=$(sudo -n git -C /opt/hookrelay rev-parse HEAD)
[ "$actual" = "$commit" ] || { echo "checkout commit mismatch" >&2; exit 1; }
dirty=$(git -C /opt/hookrelay status --porcelain)
[ -z "$dirty" ] || { echo "checkout is not clean" >&2; exit 1; }
printf '%s %s clean\n' "$tag" "$actual"
REMOTE
  done
  for file in image-digest.txt postgres-image-digest.txt keycloak-image-digest.txt frontend-image-digest.txt; do
    scp "$GD_LOCAL/release-$RC/$file" "$APP_VM:$file"
  done
  scp "$GD_LOCAL/release-$N1/image-digest.txt" "$APP_VM:n1-image-digest.txt"
  remote_script "$APP_VM" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
install -d -m 0700 /var/lib/hookrelay/releases
install -o root -g root -m 0644 /home/deploy/image-digest.txt /home/deploy/n1-image-digest.txt /var/lib/hookrelay/releases/
for name in postgres keycloak frontend; do
  install -o root -g root -m 0644 "/home/deploy/$name-image-digest.txt" "/opt/hookrelay/deploy/$name-image-digest.txt"
done
rm -f /home/deploy/image-digest.txt /home/deploy/n1-image-digest.txt /home/deploy/postgres-image-digest.txt \
  /home/deploy/keycloak-image-digest.txt /home/deploy/frontend-image-digest.txt
cd /opt/hookrelay
for file in /var/lib/hookrelay/releases/image-digest.txt deploy/postgres-image-digest.txt \
  deploy/keycloak-image-digest.txt deploy/frontend-image-digest.txt; do
  python3 scripts/check-image-pins.py --reference "$(cat "$file")"
done
REMOTE
}

install_firewall() {
  confirm "The first firewall load can interrupt SSH. Open and verify a SECOND SSH session to hr-staging before continuing."
  remote_script "$APP_VM" "$HR_OPERATOR_IP" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
operator_ip=$1
install -d -m 0755 /etc/hookrelay
if [ ! -f /etc/hookrelay/egress.conf ]; then
  install -m 0644 /opt/hookrelay/deploy/egress/egress.conf.example /etc/hookrelay/egress.conf
  sed -i "s#^HOOKRELAY_SSH_ALLOW_V4=.*#HOOKRELAY_SSH_ALLOW_V4=${operator_ip}/32#" /etc/hookrelay/egress.conf
else
  current=$(sed -n 's/^HOOKRELAY_SSH_ALLOW_V4=//p' /etc/hookrelay/egress.conf | tail -n 1)
  [ "$current" = "${operator_ip}/32" ] || { echo "existing SSH allowlist differs; refusing to overwrite" >&2; exit 1; }
fi
for key in HOOKRELAY_SSH_ALLOW_V6 HOOKRELAY_DNS_RESOLVERS_V4 HOOKRELAY_EDGE_SOURCES_V4 \
  HOOKRELAY_BACKUP_EGRESS_V4 HOOKRELAY_ALERT_SMTP_PORT HOOKRELAY_ALERT_SMTP_V4 \
  HOOKRELAY_ALERT_HEARTBEAT_EGRESS; do
  value=$(sed -n "s/^${key}=//p" /etc/hookrelay/egress.conf | tail -n 1)
  [ -z "$value" ] || { echo "$key must remain empty on staging" >&2; exit 1; }
done
/opt/hookrelay/deploy/egress/load-egress-policy.sh --check
install -m 0644 /opt/hookrelay/deploy/egress/hookrelay-egress.service /etc/systemd/system/
install -D -m 0644 /opt/hookrelay/deploy/egress/docker-requires-egress.conf \
  /etc/systemd/system/docker.service.d/hookrelay-egress.conf
systemctl daemon-reload
systemctl enable --now hookrelay-egress.service
nft list table inet hookrelay_egress >/dev/null
/opt/hookrelay/deploy/egress/load-egress-policy.sh --verify-loaded
printf 'egress firewall loaded; SSH allowlist configured; staging-only egress values empty\n'
REMOTE
  ssh -n "$APP_VM" true
}

install_sops_age() {
  remote_script "$APP_VM" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
cd /root
if ! sops_version=$(sops --version 2>&1) || ! grep -Eq '(^|[[:space:]])v?3\.13\.3([[:space:]]|$)' <<< "$sops_version"; then
  curl -fsSLO https://github.com/getsops/sops/releases/download/v3.13.3/sops-v3.13.3.linux.amd64
  echo 'e5bec3346a873ae91d871550f3e698c1aad962aff462a080e40f25fde17fef6b  sops-v3.13.3.linux.amd64' | sha256sum --check
  install -m 0755 sops-v3.13.3.linux.amd64 /usr/local/bin/sops
  rm -f sops-v3.13.3.linux.amd64
fi
apt-get update
DEBIAN_FRONTEND=noninteractive apt-get install --no-install-recommends -y age
sops --version 2>&1 | sed -n '1p'
dpkg-query --show age
dpkg-query --show age | awk '{exit ($2 ~ /^1\.1\.1-/ ? 0 : 1)}'
REMOTE
}

# The store's entries: eleven, and resend-api-key, the backend's own Resend key, for a candidate that
# sends email (v0.4.0's notes; v0.3.x's render-secrets.sh refuses the name). Names and recipients only;
# no value is read or printed.
validate_store() {
  local email=no
  if email_release "$RC"; then email=yes; fi
  python3 -I - "$HR_STAGING_STORE_FILE" "$HR_STAGING_HOST_RECIPIENT" "$HR_STAGING_MAINTAINER_RECIPIENT" "$email" <<'PYCODE'
import re, sys
from pathlib import Path
p, host, maintainer, email = sys.argv[1:]
expected = set("grafana-admin-password hookrelay.console.keycloak-admin.client-secret hookrelay.signing.encryption-key keycloak-dashboard-client-secret keycloak-db-password keycloak-smtp-password pgbackrest-repo1-azure-key pgbackrest-repo1-cipher-pass postgres-superuser-password spring.datasource.password spring.rabbitmq.password".split())
if email == "yes":
    expected.add("resend-api-key")
seen = set(); metadata = []; in_meta = False
for line in Path(p).read_text().splitlines():
    if line == 'sops:':
        if in_meta: raise SystemExit('duplicate SOPS metadata')
        in_meta = True; continue
    if in_meta:
        if line.strip() and not line[0].isspace(): raise SystemExit('unexpected top-level content after SOPS metadata')
        metadata.append(line); continue
    if not line.strip(): continue
    m = re.fullmatch(r'([a-z0-9.-]+): (ENC\[AES256_GCM,data:[A-Za-z0-9+/=]+,iv:[A-Za-z0-9+/=]+,tag:[A-Za-z0-9+/=]+,type:str\])',line)
    if not m or m[1] not in expected or m[1] in seen:
        raise SystemExit('invalid, plaintext, duplicate or unexpected staging store entry (value omitted)')
    seen.add(m[1])
if not in_meta or seen != expected:
    if email == "yes" and seen | {"resend-api-key"} == expected:
        raise SystemExit("staging store lacks resend-api-key, the backend's Resend key that this candidate needs (docs/EMAIL_PLAN.md E7 step 3)")
    raise SystemExit('staging store key set incomplete')
recipients = []
for line in metadata:
    if not re.match(r'\s*(?:-\s*)?recipient:',line):
        continue
    m = re.fullmatch(r'\s*(?:-\s*)?recipient: (age1[0-9a-z]{58}|age1pq1[0-9a-z]{1952})\s*',line)
    if not m: raise SystemExit('malformed or unsupported SOPS age recipient')
    recipients.append(m[1])
if sorted(recipients) != sorted([host,maintainer]): raise SystemExit('SOPS age recipient isolation failed')
# SOPS metadata may contain empty legacy provider lists, but no alternate key providers.
for line in metadata:
    if re.match(r'^\s*(?:-\s*)?(kms|gcp_kms|azure_kv|hc_vault|pgp|key_groups):',line) and not re.search(r':\s*\[\]\s*$',line):
        raise SystemExit('alternate SOPS key provider refused')
if not any(re.match(r'^\s+mac: ENC\[AES256_GCM,',line) for line in metadata): raise SystemExit('missing encrypted SOPS MAC')
print(('Twelve ciphertext entries (with resend-api-key)' if email == "yes" else 'Eleven ciphertext entries')
      + ' and exactly two approved age recipients verified')
PYCODE
}

copy_encrypted_store() {
  validate_store
  local hash
  hash=$(sha_file "$HR_STAGING_STORE_FILE")
  [ "$hash" = "$(jq -r .store_sha256 "$MANIFEST")" ] || die "store differs from manifest"
  scp "$HR_STAGING_STORE_FILE" "$APP_VM:hookrelay.staging.enc.yaml"
  remote_script "$APP_VM" "$hash" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
source=/home/deploy/hookrelay.staging.enc.yaml
target=/etc/hookrelay/hookrelay.prod.enc.yaml
[ "$(sha256sum "$source" | awk '{print $1}')" = "$1" ]
if [ -e "$target" ]; then
  cmp -s "$source" "$target" || { echo 'existing encrypted store differs; refusing overwrite' >&2; exit 1; }
else
  install -o root -g root -m 0600 "$source" "$target"
fi
rm -f "$source"
[ "$(stat -c '%U %a' "$target")" = 'root 600' ]
printf 'Encrypted store installed and hash verified\n'
REMOTE
}

# KEYCLOAK_SMTP_PORT stays 587 and the other KEYCLOAK_SMTP_* values empty: Keycloak's SMTP is off for
# all of R9.2 (P7), and deploy.sh checks them only with KEYCLOAK_SMTP_ENABLED=true. A staging SMTP
# window on v0.4.0 or later needs 465 and the pinned relay (deploy.sh, check_smtp_settings).
make_env_file() {
  local env_file="$STATE_DIR/staging.env" tmp="$STATE_DIR/staging.env.tmp"
  if [ ! -f "$env_file" ]; then
    # Built completely in a 0600 file of its own, then moved: a failure leaves no partial record.
    rm -f "$tmp"
    (umask 077 && : > "$tmp")
    cat > "$tmp" <<EOF
HOOKRELAY_IMAGE=$(cat "$GD_LOCAL/release-$RC/image-digest.txt")
HOOKRELAY_POSTGRES_IMAGE=$(cat "$GD_LOCAL/release-$RC/postgres-image-digest.txt")
HOOKRELAY_FRONTEND_IMAGE=$(cat "$GD_LOCAL/release-$RC/frontend-image-digest.txt")
HOOKRELAY_PG_VOLUME=$PG_VOLUME
HOOKRELAY_BACKUP_AZURE_ACCOUNT=$HR_STAGING_BACKUP_ACCOUNT
HOOKRELAY_PGBACKREST_REPO_PATH=
HOOKRELAY_DUMP_RECIPIENT=$HR_STAGING_DUMPS_RECIPIENT
HOOKRELAY_PUBLIC_HOST=$APP_HOST
HOOKRELAY_AUTH_HOST=$AUTH_HOST
HOOKRELAY_DASHBOARD_HOST=$DASH_HOST
ACME_EMAIL=$HR_ACME_EMAIL
HOOKRELAY_SECRETS_DIR=/run/hookrelay/secrets
HOOKRELAY_RUNTIME_DIR=/etc/hookrelay/runtime
KEYCLOAK_IMAGE=$(cat "$GD_LOCAL/release-$RC/keycloak-image-digest.txt")
KEYCLOAK_SMTP_ENABLED=false
KEYCLOAK_SMTP_HOST=
KEYCLOAK_SMTP_PORT=587
KEYCLOAK_SMTP_FROM=
KEYCLOAK_SMTP_USER=
SIGNING_KEY_VERSION=v1
SIGNING_REENCRYPT_ON_STARTUP=false
SIGNING_VERIFY_ON_STARTUP=false
FANOUT_ENABLED=true
FANOUT_ROLLOUT_REVIEWED=true
FANOUT_ACCEPT_EVENTS_FROM=$(date -u +%Y-%m-%dT%H:%M:%SZ)
DELIVERY_DISPATCHER_ENABLED=true
RETENTION_ENABLED=false
HOOKRELAY_ENVIRONMENT=staging
HOOKRELAY_INSTANCE_ID=staging-1
HOOKRELAY_HOST_NAME=hr-staging
HOOKRELAY_ALERT_RECEIVER=private
HOOKRELAY_ALERT_SMTP_HOST=
HOOKRELAY_ALERT_SMTP_PORT=
HOOKRELAY_ALERT_SMTP_FROM=
HOOKRELAY_ALERT_SMTP_TO=
HOOKRELAY_ALERT_SMTP_USERNAME=
DB_POOL_MAX_SIZE=24
HOOKRELAY_CONSOLE_ENABLED=true
EOF
    if email_release "$RC"; then
      local email_lines
      email_lines=$(email_settings_block) || die "could not build the email settings"
      printf '%s\n' "$email_lines" >> "$tmp"
    fi
    mv -f "$tmp" "$env_file"
  fi
  chmod 0600 "$env_file"
  validate_env_file "$env_file"
}

# The staging environment file against RC's deploy/.env.prod.example, read at RC's pinned commit (not
# through the local tag, which a stale or moved local tag could change), and the staging policy.
validate_env_file() {
  local commit reply_to
  commit=$(pinned_commit "$RC")
  reply_to=$(email_reply_to) || die "could not determine the email reply-to setting"
  python3 -I - "$1" "$REPO_ROOT" "$RC" "$commit" "$HR_STAGING_BACKUP_ACCOUNT" \
    "$HR_STAGING_DUMPS_RECIPIENT" "$HR_ACME_EMAIL" "$GD_LOCAL/release-$RC" "$reply_to" "$EMAIL_FROM_ADDRESS" \
    "$EMAIL_BUDGET_DAILY" "$EMAIL_BUDGET_MONTHLY" <<'PY'
import re, subprocess, sys
path, repo, tag, commit, account, recipient, email, release, reply_to, sender, daily, monthly = sys.argv[1:]
settings={}
for line in open(path, encoding="utf-8").read().splitlines():
    if not line: continue
    if "=" not in line: raise SystemExit("invalid environment line")
    k,v=line.split("=",1)
    if k in settings: raise SystemExit(f"duplicate environment key: {k}")
    if not re.fullmatch(r"[A-Z][A-Z0-9_]*",k): raise SystemExit("invalid environment key")
    if not re.fullmatch(r"[A-Za-z0-9._:/@+-]*",v): raise SystemExit(f"invalid value characters for {k}")
    settings[k]=v
try:
    example=subprocess.check_output(["git","-C",repo,"show",f"{commit}:deploy/.env.prod.example"],text=True)
except subprocess.CalledProcessError:
    raise SystemExit(f"this checkout lacks {tag}'s pinned commit {commit}; run git fetch --tags origin")
expected=sorted(re.findall(r"^([A-Z][A-Z0-9_]*)=",example,re.M))
# The settings v0.4.0 added (transactional email, Keycloak's SMTP reply-to): a release has all or none.
EMAIL_KEYS={"KEYCLOAK_SMTP_REPLY_TO","HOOKRELAY_EMAIL_ENABLED","HOOKRELAY_EMAIL_FROM_ADDRESS","HOOKRELAY_EMAIL_FROM_NAME",
            "HOOKRELAY_EMAIL_REPLY_TO","HOOKRELAY_EMAIL_BUDGET_DAILY","HOOKRELAY_EMAIL_BUDGET_MONTHLY"}
has_email="HOOKRELAY_EMAIL_ENABLED" in expected
if has_email:
    known=len(expected)==45 and EMAIL_KEYS<=set(expected)
else:
    known=len(expected)==38 and not EMAIL_KEYS&set(expected)
if not known:
    raise SystemExit(f"{tag}'s example has {len(expected)} settings; this runner knows the 38 of v0.3.x and the 45 of v0.4.x "
                     "(a release that changes them needs a reviewed runner change)")
if sorted(settings)!=expected:
    raise SystemExit(f"environment keys differ from {tag} example (expected {len(expected)}, got {len(settings)})")
checks={
 "HOOKRELAY_BACKUP_AZURE_ACCOUNT":account, "HOOKRELAY_DUMP_RECIPIENT":recipient,
 "ACME_EMAIL":email, "HOOKRELAY_ENVIRONMENT":"staging", "HOOKRELAY_ALERT_RECEIVER":"private",
 "KEYCLOAK_SMTP_ENABLED":"false",
 "HOOKRELAY_HOST_NAME":"hr-staging", "RETENTION_ENABLED":"false", "HOOKRELAY_CONSOLE_ENABLED":"true"
}
from pathlib import Path
for key, filename in {"HOOKRELAY_IMAGE":"image-digest.txt", "HOOKRELAY_POSTGRES_IMAGE":"postgres-image-digest.txt", "HOOKRELAY_FRONTEND_IMAGE":"frontend-image-digest.txt", "KEYCLOAK_IMAGE":"keycloak-image-digest.txt"}.items():
    checks[key]=(Path(release)/filename).read_text().strip()
checks.update(HOOKRELAY_PUBLIC_HOST="api.staging.hook-relay.dev", HOOKRELAY_AUTH_HOST="auth.staging.hook-relay.dev", HOOKRELAY_DASHBOARD_HOST="app.staging.hook-relay.dev", HOOKRELAY_SECRETS_DIR="/run/hookrelay/secrets", HOOKRELAY_RUNTIME_DIR="/etc/hookrelay/runtime", FANOUT_ENABLED="true", FANOUT_ROLLOUT_REVIEWED="true", DELIVERY_DISPATCHER_ENABLED="true", SIGNING_REENCRYPT_ON_STARTUP="false", SIGNING_VERIFY_ON_STARTUP="false", HOOKRELAY_PGBACKREST_REPO_PATH="", HOOKRELAY_INSTANCE_ID="staging-1", DB_POOL_MAX_SIZE="24", KEYCLOAK_SMTP_PORT="587")
empty=["HOOKRELAY_ALERT_SMTP_HOST","HOOKRELAY_ALERT_SMTP_PORT","HOOKRELAY_ALERT_SMTP_FROM",
       "HOOKRELAY_ALERT_SMTP_TO","HOOKRELAY_ALERT_SMTP_USERNAME","KEYCLOAK_SMTP_HOST",
       "KEYCLOAK_SMTP_FROM","KEYCLOAK_SMTP_USER"]
if has_email:
    # docs/EMAIL_PLAN.md E7 step 4 and staging's share (Section 7.5, D-E60); the display name empty, so
    # the release's default applies; Keycloak's reply-to empty with its SMTP off.
    if not reply_to: raise SystemExit("HOOKRELAY_EMAIL_REPLY_TO needs HR_EMAIL_REPLY_TO, the monitored support mailbox")
    checks.update(HOOKRELAY_EMAIL_ENABLED="true", HOOKRELAY_EMAIL_FROM_ADDRESS=sender, HOOKRELAY_EMAIL_REPLY_TO=reply_to,
                  HOOKRELAY_EMAIL_BUDGET_DAILY=daily, HOOKRELAY_EMAIL_BUDGET_MONTHLY=monthly)
    empty+=["HOOKRELAY_EMAIL_FROM_NAME","KEYCLOAK_SMTP_REPLY_TO"]
# What a game day changes for good: GD-4's restored volume (restore-host.sh's name) and GD-6's key version.
for k,pattern in {"HOOKRELAY_PG_VOLUME":r"hookrelay-prod_postgres_data(-\d{8}T\d{6}Z)?", "SIGNING_KEY_VERSION":r"v[1-9]\d{0,3}"}.items():
    if not re.fullmatch(pattern,settings.get(k,"")): raise SystemExit(f"{k} does not match approved staging value")
for k,v in checks.items():
    if settings.get(k)!=v: raise SystemExit(f"{k} does not match approved staging value")
for k in empty:
    if settings.get(k)!="": raise SystemExit(f"{k} must remain empty on staging")
print(f"staging environment: {len(expected)} keys match release example; staging/private/SMTP-off"
      + ("/email-on" if has_email else "") + " policy verified")
PY
}

install_staging_env_and_volume() {
  local keys
  confirm "Confirm you reviewed docs/PHASE_3_STEP_2_VERIFICATION.md and authorize initial staging fan-out."
  make_env_file
  keys=$(example_key_count "$RC") || die "could not count $RC's settings"
  scp "$STATE_DIR/staging.env" "$APP_VM:staging.env"
  remote_script "$APP_VM" "$keys" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
keys=$1
target=/opt/hookrelay/deploy/.env.prod
if [ -e "$target" ]; then
  cmp -s "$target" /home/deploy/staging.env || { echo "existing environment differs; refusing to overwrite" >&2; exit 1; }
  rm -f /home/deploy/staging.env
else
  volumes=$(docker volume ls --format '{{.Name}}')
  if grep -Fxq hookrelay-prod_postgres_data <<<"$volumes"; then echo "existing volume without expected environment; refusing adoption" >&2; exit 1; fi
  install -o root -g root -m 0600 /home/deploy/staging.env "$target"
  rm -f /home/deploy/staging.env
fi
[ "$(stat -c '%U %a' "$target")" = "root 600" ]
[ "$(grep -cE '^[A-Z][A-Z0-9_]*=' "$target")" = "$keys" ]
volumes=$(docker volume ls --format '{{.Name}}')
if grep -Fxq hookrelay-prod_postgres_data <<<"$volumes"; then
  echo "PostgreSQL volume already exists; preserving it"
else
  docker volume create hookrelay-prod_postgres_data
fi
mountpoint=$(docker volume inspect --format '{{.Mountpoint}}' hookrelay-prod_postgres_data)
case "$mountpoint" in /srv/hookrelay-data/docker/volumes/*) ;; *) echo "volume is not on the data disk" >&2; exit 1 ;; esac
printf 'environment installed root:600; PostgreSQL volume present at %s\n' "$mountpoint"
REMOTE
}

make_receiver_env() {
  local env_file="$STATE_DIR/receiver.env"
  if [ ! -f "$env_file" ]; then
    cat > "$env_file" <<EOF
RECEIVER_PUBLIC_HOST=$RECEIVER_HOST
ACME_EMAIL=$HR_ACME_EMAIL
RECEIVER_LOG_DIR=/srv/hookrelay-data/receiver-log
EOF
  fi
  chmod 0600 "$env_file"
  python3 -I - "$env_file" "$HR_ACME_EMAIL" <<'PY'
import sys
p,email=sys.argv[1:]
d={}
for line in open(p,encoding="utf-8"):
    k,v=line.rstrip("\n").split("=",1)
    if k in d: raise SystemExit("duplicate receiver setting")
    d[k]=v
expected={"RECEIVER_PUBLIC_HOST":"receiver.staging.hook-relay.dev",
          "ACME_EMAIL":email,"RECEIVER_LOG_DIR":"/srv/hookrelay-data/receiver-log"}
if d!=expected: raise SystemExit("receiver environment differs from approved staging values")
print("receiver environment validated")
PY
}

wait_for_verified_https() {
  local host=$1 attempt status
  for ((attempt=1; attempt<=12; attempt++)); do
    if curl --disable --silent --head --output /dev/null --connect-timeout 4 --max-time 5 \
      --proto '=https' "https://$host/"; then
      return 0
    else
      status=$?
    fi
    case "$status" in
      7|28|35|52|56) ;; # listener or initial ACME issuance not ready
      *) die "HTTPS verification failed for $host (curl $status)" ;;
    esac
    if [ "$attempt" -lt 12 ]; then sleep 5; fi
  done
  die "HTTPS certificate not ready for $host after 12 checks"
}

deploy_receiver() {
  make_receiver_env
  scp "$STATE_DIR/receiver.env" "$RECEIVER_VM:receiver.env"
  remote_script "$RECEIVER_VM" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
cd /opt/hookrelay
install -d -o 10003 -g 10003 -m 0750 /srv/hookrelay-data/receiver-log
target=/opt/hookrelay/deploy/staging-receiver/.env
if [ -e "$target" ]; then
  cmp -s "$target" /home/deploy/receiver.env || { echo "existing receiver environment differs; refusing to overwrite" >&2; exit 1; }
  rm -f /home/deploy/receiver.env
else
  install -o root -g root -m 0600 /home/deploy/receiver.env "$target"
  rm -f /home/deploy/receiver.env
fi
docker compose --env-file deploy/staging-receiver/.env -f deploy/staging-receiver/compose.yml up -d --wait
docker compose --env-file deploy/staging-receiver/.env -f deploy/staging-receiver/compose.yml ps
ids=$(docker compose --env-file deploy/staging-receiver/.env -f deploy/staging-receiver/compose.yml ps -q)
[ "$(printf '%s\n' "$ids" | sed '/^$/d' | wc -l | tr -d ' ')" = 2 ]
for id in $ids; do
  health=$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' "$id")
  memory=$(docker inspect --format '{{.HostConfig.Memory}}' "$id")
  [ "$(docker inspect --format '{{.State.Running}}' "$id")" = true ] || { echo "receiver container is not running" >&2; exit 1; }
  service=$(docker inspect --format '{{index .Config.Labels "com.docker.compose.service"}}' "$id")
  case "$service:$health" in
    receiver:healthy|caddy:healthy|caddy:none) ;;
    *) echo "unexpected receiver-stack service or health: $service:$health" >&2; exit 1 ;;
  esac
  [ "$memory" -gt 0 ] && [ "$memory" -le 134217728 ] || { echo "receiver container lacks a valid 128 MiB limit" >&2; exit 1; }
done
available=$(awk '/^Mem:/ {print $7}' < <(free -m))
[ "$available" -ge 200 ] || { echo "receiver has less than 200 MiB available" >&2; exit 1; }
free -m
docker stats --no-stream --format 'table {{.Name}}\t{{.MemUsage}}'
# Caddy runs with the checkout's CPU limit, if it has one (v0.4.2 on), not with one set by hand.
cpus=$(docker compose --env-file deploy/staging-receiver/.env -f deploy/staging-receiver/compose.yml config --format json |
  python3 -I -c 'import json,sys; c=json.load(sys.stdin)["services"]["caddy"].get("deploy",{}).get("resources",{}).get("limits",{}).get("cpus"); print(round(float(c)*1e9) if c else 0)')
caddy=$(docker compose --env-file deploy/staging-receiver/.env -f deploy/staging-receiver/compose.yml ps -q caddy)
actual=$(docker inspect --format '{{.HostConfig.NanoCpus}}' "$caddy")
[ "$cpus" = 0 ] || [ "$actual" = "$cpus" ] || { echo "the receiver's Caddy runs with NanoCpus=$actual, not the checkout's $cpus" >&2; exit 1; }
REMOTE
  wait_for_verified_https "$RECEIVER_HOST"
  local result smoke
  # A per-run marker in the query (the receiver routes on the path only, and its ledger records the
  # full path) identifies exactly these three requests; other ledger lines never count.
  smoke=$(python3 -I -c 'import secrets; print(secrets.token_hex(8))')
  result=$(curl -sS -o /dev/null -w '%{http_code} %{ssl_verify_result}' -X POST \
    -H 'Content-Type: application/json' --data '{}' "https://$RECEIVER_HOST/hook/ok?smoke=$smoke")
  [ "$result" = "200 0" ] || die "receiver /hook/ok returned $result, expected 200 0"
  result=$(curl -sS -o /dev/null -w '%{http_code}' -X POST --data '{}' "https://$RECEIVER_HOST/hook/gone?smoke=$smoke")
  [ "$result" = 410 ] || die "receiver /hook/gone returned $result, expected 410"
  result=$(curl -sS -o /dev/null -w '%{http_code}' -X POST --data '{}' "https://$RECEIVER_HOST/hook/http503?smoke=$smoke")
  [ "$result" = 503 ] || die "receiver /hook/http503 returned $result, expected 503"
  remote_script "$RECEIVER_VM" "$smoke" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
python3 -I - "$1" /srv/hookrelay-data/receiver-log/requests.jsonl <<'PYCODE'
import base64,json,sys
smoke,ledger=sys.argv[1:]
wanted={f"/hook/{route}?smoke={smoke}" for route in ("ok","gone","http503")}
seen={}
with open(ledger,encoding="utf-8") as f:
    for line in f:
        if smoke not in line: continue
        entry=json.loads(line)
        if entry.get("path") not in wanted: continue
        assert base64.b64decode(entry["body_b64"],validate=True)==b"{}","unexpected smoke request body"
        seen[entry["path"]]=seen.get(entry["path"],0)+1
assert seen=={path:1 for path in wanted},"expected exactly one ledger entry for each of this run's three smoke requests"
print("Receiver ledger holds exactly this run's three smoke requests")
PYCODE
REMOTE
}

unlock_and_deploy() {
  [ "$(age-keygen -y "$HR_STAGING_HOST_AGEKEY")" = "$HR_STAGING_HOST_RECIPIENT" ] ||
    die "staging host identity no longer matches its recipient"
  confirm "Unlock and deploy $RC on hr-staging? The identity will be piped on stdin and never copied to the VM."
  ssh "$APP_VM" 'sudo -n /opt/hookrelay/deploy/bin/unlock.sh --defer-overdue' < "$HR_STAGING_HOST_AGEKEY"
  verify_first_start
  verify_section13
}

# The first start only: nine running, healthy containers, none restarted. Not part of --recheck 13,
# because later operations (the game day's fault injections) legitimately restart containers.
verify_first_start() {
  remote_script "$APP_VM" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
cd /opt/hookrelay
compose() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml -f deploy/compose.alert-private.yml "$@"; }
compose ps --format 'table {{.Service}}\t{{.Status}}\t{{.Ports}}'
ids=$(compose ps -q)
[ "$(printf '%s\n' "$ids" | sed '/^$/d' | wc -l | tr -d ' ')" = 9 ] || { echo "expected nine application containers" >&2; exit 1; }
for id in $ids; do
  health=$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' "$id")
  restarts=$(docker inspect --format '{{.RestartCount}}' "$id")
  [ "$(docker inspect --format '{{.State.Running}}' "$id")" = true ] || { echo "application container is not running" >&2; exit 1; }
  service=$(docker inspect --format '{{index .Config.Labels "com.docker.compose.service"}}' "$id")
  case "$service:$health" in
    caddy:healthy|caddy:none|backend:healthy|postgres:healthy|rabbitmq:healthy|keycloak:healthy|frontend:healthy|prometheus:healthy|alertmanager:healthy|grafana:healthy) ;;
    *) echo "unexpected application service or health: $service:$health" >&2; exit 1 ;;
  esac
  [ "$restarts" = 0 ] || { echo "container restarted during first deployment" >&2; exit 1; }
done
printf 'nine application containers running and healthy, none restarted\n'
REMOTE
}

# §13's assertions (runbook section 13), read-only so that --recheck 13 can repeat them on a live
# host. Every check runs and prints one PASS or FAIL line; any FAIL fails the script. Each check
# fails explicitly (no errexit inside `if`), and the output holds versions, status lines, counts
# and fixed messages, never an environment value or a secret. The script gets the candidate's pinned
# commit and $1: "recheck" for --recheck 13, which also checks the release's manual Keycloak step (v0.4.3:
# configure-realm.sh once after deploy.sh), not yet possible right after the deployment.
verify_section13() {
  local commit phase=${1:-deploy}
  commit=$(pinned_commit "$RC")
  remote_script "$APP_VM" "$commit" "$phase" <<'REMOTE'
set -uo pipefail
unset PYTHONOPTIMIZE
release_commit=${1:?} phase=${2:-deploy}
cd /opt/hookrelay || exit 1
compose() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml -f deploy/compose.alert-private.yml "$@"; }
fails=0
check() {
  local name=$1 out
  shift
  if out=$("$@" 2>&1); then
    printf 'PASS  %-20s %s\n' "$name" "$(printf '%s' "$out" | tail -n 1)"
  else
    printf 'FAIL  %-20s %s\n' "$name" "$(printf '%s' "$out" | tail -n 1)"
    fails=$((fails + 1))
  fi
}
c_deploy_check() { deploy/bin/deploy.sh --check | tail -n 1; }
c_flyway() {
  local latest actual
  latest=$(python3 -I -c 'import pathlib,re; v=[int(m[1]) for p in pathlib.Path("backend/src/main/resources").rglob("V*__*.sql") if (m:=re.match(r"V(\d+)__",p.name))]; assert v; print(max(v))') || return 1
  actual=$(compose exec -T postgres psql -U hookrelay -d hookrelay -At -v ON_ERROR_STOP=1 -c 'SELECT max(version::int) FROM flyway_schema_history WHERE success') || return 1
  [ "$actual" = "$latest" ] || { echo "Flyway at V$actual, the release's newest migration is V$latest"; return 1; }
  echo "V$actual (newest in the release: V$latest)"
}
c_realm() {
  local rows
  rows=$(compose exec -T postgres psql -U postgres -d keycloak -At -v ON_ERROR_STOP=1 -c "SELECT count(*) FROM realm WHERE name = 'hookrelay'") || return 1
  [ "$rows" = 1 ] || { echo "realm hookrelay rows: $rows"; return 1; }
  echo "realm hookrelay present"
}
c_readiness() {
  local status
  status=$(compose exec -T backend bash -c 'exec 3<>/dev/tcp/127.0.0.1/9090; printf "GET /actuator/health/readiness HTTP/1.0\r\nHost: localhost\r\n\r\n" >&3; sed -n 1p <&3' | tr -d '\r') || return 1
  grep -Eq '^HTTP/1\.[01] 200' <<< "$status" || { echo "backend readiness answered: ${status:-nothing}"; return 1; }
  echo "$status"
}
c_pg_volume() {
  # The volume the environment file names (a real restore, GD-4, switches it), and the one the
  # running postgres container actually mounts.
  local volume mountpoint id mounted
  volume=$(sed -n 's/^HOOKRELAY_PG_VOLUME=//p' deploy/.env.prod | tail -n 1)
  [[ "$volume" =~ ^[A-Za-z0-9][A-Za-z0-9_.-]*$ ]] || { echo "HOOKRELAY_PG_VOLUME is missing or invalid"; return 1; }
  mountpoint=$(docker volume inspect "$volume" --format '{{.Mountpoint}}') || return 1
  [[ "$mountpoint" == /srv/hookrelay-data/docker/volumes/* ]] || { echo "$volume is not on the data disk"; return 1; }
  id=$(compose ps -q postgres) || return 1
  [ -n "$id" ] || { echo "postgres is not running"; return 1; }
  mounted=$(docker inspect --format '{{range .Mounts}}{{if eq .Destination "/var/lib/postgresql"}}{{.Name}}{{end}}{{end}}' "$id") || return 1
  [ "$mounted" = "$volume" ] || { echo "the running postgres mounts another volume than HOOKRELAY_PG_VOLUME"; return 1; }
  echo "$volume on the data disk, mounted by postgres"
}
c_unlocked() {
  local state line
  state=$(deploy/bin/host-state.py status) || return 1
  line=$(grep -m 1 '^host: ' <<< "$state" || true)
  [[ "$line" == 'host: unlocked'* ]] || { echo "${line:-no host state line}"; return 1; }
  echo "$line"
}
c_no_residue() {
  local residue
  residue=$(find /run/hookrelay -maxdepth 1 \( -name '.unlock.*' -o -name '.render-secrets.*' -o -name '.restore.*' -o -name '.drill.*' \) -print -quit) || return 1
  [ -z "$residue" ] || { echo "a temporary secret or render directory remains"; return 1; }
  echo "no temporary secret directories"
}
c_java_tool_options() { compose exec -T backend sh -c '[ -z "${JAVA_TOOL_OPTIONS:-}" ]' && echo "JAVA_TOOL_OPTIONS empty"; }
c_no_ssl_env() {
  # The environment stays in this variable: only the count is printed, never a name or value.
  local backend_env count
  backend_env=$(compose exec -T backend env) || { echo "could not read the backend environment"; return 1; }
  count=$(grep -ciE 'SSLBUNDLE|SSL_BUNDLE|SPRING_SSL|TRUSTSTORE' <<< "$backend_env" || true)
  [ "$count" = 0 ] || { echo "$count SSL bundle or truststore variable(s)"; return 1; }
  echo "no SSL bundle or truststore variable"
}
c_prom_targets() {
  # Every scrape job of the release's configuration up, and no other (v0.3.1 added alertmanager).
  compose exec -T prometheus wget -qO- http://127.0.0.1:9090/api/v1/targets | python3 -I -c 'import json,re,sys
jobs=sorted(set(re.findall(r"(?m)^\s*-\s*job_name:\s*([A-Za-z0-9_-]+)\s*$",open("deploy/observability/prometheus/prometheus.prod.yml",encoding="utf-8").read())))
assert jobs,"no scrape job in the checkout"
got=sorted((x["labels"]["job"],x["health"]) for x in json.load(sys.stdin)["data"]["activeTargets"])
assert got==[(job,"up") for job in jobs], got
print(got)'
}
c_heartbeat_route() {
  compose exec -T alertmanager wget -qO- http://127.0.0.1:9093/api/v2/alerts | python3 -I -c 'import json,sys
a=[x for x in json.load(sys.stdin) if x["labels"].get("alertname")=="HookRelayAlertingHeartbeat"]
assert len(a)==1 and a[0]["status"]["state"]=="active" and [r["name"] for r in a[0]["receivers"]]==["heartbeat"], "heartbeat route"
print("private heartbeat route active")'
}
c_grafana() {
  compose exec -T grafana wget -qO- http://127.0.0.1:3000/api/health | python3 -I -c 'import json,sys
assert json.load(sys.stdin)["database"]=="ok", "Grafana database not ok"
print("database ok")'
}
c_ssl_bundle_config() {
  python3 -I - <<'PY'
from pathlib import Path
hits=[(p.name,line.strip()) for p in sorted(Path("backend/src/main/resources").glob("application*.yml")) for line in p.read_text(encoding="utf-8").splitlines() if "ssl-bundle:" in line]
bad=sorted({name for name,line in hits if name!="application.yml" or not line.startswith("#")})
assert not bad,"ssl-bundle: set outside a comment line of application.yml: "+" ".join(bad)
print("ssl-bundle: only in comment lines of application.yml (%d)" % len(hits))
PY
}
c_compose_ports() {
  compose config --format json | python3 -I -c 'import json,sys
s=json.load(sys.stdin)["services"]
published=sorted(n for n,v in s.items() if v.get("ports"))
assert published==["caddy"],"services with published ports: "+" ".join(published)
got=sorted((str(p.get("published")),p.get("protocol","tcp"),p.get("host_ip","")) for p in s["caddy"]["ports"])
assert got==[("443","tcp","0.0.0.0"),("443","udp","0.0.0.0"),("80","tcp","0.0.0.0")],"caddy publishes "+repr(got)
print("only caddy publishes: 80/tcp, 443/tcp, 443/udp on 0.0.0.0")'
}
c_compose_profiles() {
  # `compose config` omits a service whose profile is not enabled, so ask for the profiles directly.
  local profiles
  profiles=$(compose config --profiles) || return 1
  [ -z "$profiles" ] || { echo "Compose profiles defined: $(printf '%s' "$profiles" | tr '\n' ' ')"; return 1; }
  echo "no Compose profiles"
}
c_spring_profile() {
  compose config --format json | python3 -I -c 'import json,sys
e=json.load(sys.stdin)["services"]["backend"].get("environment") or {}
assert e.get("SPRING_PROFILES_ACTIVE")=="prod","backend SPRING_PROFILES_ACTIVE is not prod"
print("backend SPRING_PROFILES_ACTIVE=prod")'
}
c_amtool_heartbeat() {
  local listing
  listing=$(compose exec -T alertmanager amtool alert query --alertmanager.url=http://127.0.0.1:9093) || return 1
  grep -q 'HookRelayAlertingHeartbeat' <<< "$listing" || { echo "amtool does not list HookRelayAlertingHeartbeat"; return 1; }
  echo "amtool lists HookRelayAlertingHeartbeat"
}
c_release_pins() {
  # Ties the result to the reviewed release: the checkout, the four release images actually running, and
  # RabbitMQ on the image the checkout's compose.prod.yml pins (4.4.2 from v0.4.4 on).
  local head dirty pair service file pinned id running
  head=$(git -C /opt/hookrelay rev-parse HEAD) || return 1
  [ "$head" = "$release_commit" ] || { echo "the checkout is not at the release commit"; return 1; }
  dirty=$(git -C /opt/hookrelay status --porcelain) || return 1
  [ -z "$dirty" ] || { echo "the release checkout is not clean"; return 1; }
  for pair in backend:/var/lib/hookrelay/releases/image-digest.txt postgres:deploy/postgres-image-digest.txt \
    keycloak:deploy/keycloak-image-digest.txt frontend:deploy/frontend-image-digest.txt; do
    service=${pair%%:*} file=${pair#*:}
    pinned=$(cat "$file") || return 1
    id=$(compose ps -q "$service") || return 1
    [ -n "$id" ] || { echo "$service is not running"; return 1; }
    running=$(docker inspect --format '{{.Config.Image}}' "$id") || return 1
    [ "$running" = "$pinned" ] || { echo "$service does not run the release's pinned image"; return 1; }
  done
  pinned=$(compose config --format json | python3 -I -c 'import json,sys; print(json.load(sys.stdin)["services"]["rabbitmq"]["image"])') || return 1
  id=$(compose ps -q rabbitmq) || return 1
  [ -n "$id" ] || { echo "rabbitmq is not running"; return 1; }
  running=$(docker inspect --format '{{.Config.Image}}' "$id") || return 1
  [ "$running" = "$pinned" ] || { echo "rabbitmq does not run the image of the checkout's compose.prod.yml"; return 1; }
  echo "checkout at the release commit and clean; backend, postgres, keycloak, frontend, rabbitmq run the pinned images"
}
c_caddy_cpu() {
  # The checkout's CPU limit (v0.4.2 on), applied by the deployment and not left to `docker update`.
  local limit id actual
  limit=$(compose config --format json | python3 -I -c 'import json,sys
c=json.load(sys.stdin)["services"]["caddy"].get("deploy",{}).get("resources",{}).get("limits",{}).get("cpus")
print(round(float(c)*1e9) if c else 0)') || return 1
  [ "$limit" != 0 ] || { echo "this release sets no CPU limit for Caddy"; return 0; }
  id=$(compose ps -q caddy) || return 1
  [ -n "$id" ] || { echo "caddy is not running"; return 1; }
  actual=$(docker inspect --format '{{.HostConfig.NanoCpus}}' "$id") || return 1
  [ "$actual" = "$limit" ] || { echo "Caddy runs with NanoCpus=$actual, the release sets $limit"; return 1; }
  echo "NanoCpus=$actual, as the release sets it"
}
c_keycloak_admin() {
  local url row
  url=$(sed -n 's/^readonly admin_console_url=//p' deploy/keycloak/bin/configure-realm.sh) || return 1
  [ -n "$url" ] || { echo "this release has no manual Keycloak step"; return 0; }
  row=$(compose exec -T postgres psql -U postgres -d keycloak -At -v ON_ERROR_STOP=1 -c "SELECT (SELECT count(*) FROM user_entity u JOIN realm r ON r.id = u.realm_id WHERE r.name = 'master' AND u.username = 'tmp-admin'), (SELECT a.value FROM realm_attribute a JOIN realm r ON r.id = a.realm_id WHERE r.name = 'master' AND a.name = 'frontendUrl')") || return 1
  [ "${row%%|*}" = 0 ] || { echo "the temporary administrator tmp-admin still exists"; return 1; }
  [ "${row#*|}" = "$url" ] || { echo "realm master has no frontend URL $url: configure-realm.sh has not run since the upgrade"; return 1; }
  echo "realm master uses $url; no temporary administrator"
}
check deploy-check       c_deploy_check
check flyway             c_flyway
check keycloak-realm     c_realm
check readiness          c_readiness
check pg-volume          c_pg_volume
check host-unlocked      c_unlocked
check no-residue         c_no_residue
check java-tool-options  c_java_tool_options
check no-ssl-env         c_no_ssl_env
check prom-targets       c_prom_targets
check heartbeat-route    c_heartbeat_route
check grafana            c_grafana
check ssl-bundle-config  c_ssl_bundle_config
check compose-ports      c_compose_ports
check compose-profiles   c_compose_profiles
check spring-profile     c_spring_profile
check amtool-heartbeat   c_amtool_heartbeat
check release-pins       c_release_pins
check caddy-cpu          c_caddy_cpu
if [ "$phase" = recheck ]; then check keycloak-admin c_keycloak_admin; fi
date -u '+checked at %Y-%m-%dT%H:%M:%SZ'
if [ "$fails" = 0 ]; then echo 'SECTION 13: ALL PASS'; else echo "SECTION 13: $fails FAILED"; exit 1; fi
REMOTE
}

verify_oidc_discovery() {
  curl -fsS --connect-timeout 10 --max-time 20 "https://$AUTH_HOST/realms/hookrelay/.well-known/openid-configuration" |
    python3 -I -c 'import json,sys; d=json.load(sys.stdin); expected="https://"+sys.argv[1]+"/realms/hookrelay"; methods=d.get("code_challenge_methods_supported"); assert d.get("issuer")==expected and isinstance(methods,list) and "S256" in methods,"expected staging issuer and S256 support"; print(d["issuer"],methods)' "$AUTH_HOST"
}

verify_dashboard_pkce() {
  local live
  live=$(remote_script "$APP_VM" <<'REMOTE'
set -euo pipefail
docker exec -i hookrelay-prod-postgres-1 psql -U postgres -d keycloak -At -v ON_ERROR_STOP=1 <<'SQL'
SELECT a.value FROM client c JOIN realm r ON r.id=c.realm_id JOIN client_attributes a ON a.client_id=c.id
WHERE r.name='hookrelay' AND c.client_id='hookrelay-dashboard' AND a.name='pkce.code.challenge.method';
SQL
REMOTE
)
  [ "$live" = S256 ] || die "staging dashboard client does not require S256"
  printf '%s\n' "Staging dashboard client requires S256"
}

verify_certificates() {
  local host cert_file headers code sans
  TEMP_DIR=$(mktemp -d "${TMPDIR:-/tmp}/hookrelay-staging-certs.XXXXXX")
  chmod 0700 "$TEMP_DIR"
  for host in "$APP_HOST" "$AUTH_HOST" "$DASH_HOST" "$RECEIVER_HOST"; do
    wait_for_verified_https "$host"
    cert_file="$TEMP_DIR/$host.cert.txt"
    timeout --foreground 60s openssl s_client -connect "$host:443" -servername "$host" -verify_hostname "$host" -verify_return_error </dev/null 2>/dev/null |
      openssl x509 -noout -text > "$cert_file" || die "TLS certificate verification failed for $host"
    grep -E 'Issuer:.*O ?= ?Let.s Encrypt' "$cert_file" >/dev/null ||
      die "$host certificate issuer is not Let's Encrypt"
    sans=$(grep -Eo 'DNS:[^, ]+' "$cert_file" | sort -u)
    [ "$sans" = "DNS:$host" ] || die "$host certificate SANs are not exactly DNS:$host"
    python3 -I - "$cert_file" <<'PYCODE'
import re,sys
from datetime import datetime,timezone
s=open(sys.argv[1]).read(); m=re.search(r"Not After\s*:\s*(.+)",s); assert m,"certificate expiry missing"
expiry=datetime.strptime(m[1].strip(),"%b %d %H:%M:%S %Y %Z").replace(tzinfo=timezone.utc)
assert 0 < (expiry-datetime.now(timezone.utc)).total_seconds() <= 100*86400,"certificate expiry outside expected window"
PYCODE
    printf "%s: Let's Encrypt; SAN %s\n" "$host" "$sans"
  done
  headers="$TEMP_DIR/api.headers"
  code=$(curl -sS -o /dev/null -D "$headers" -w '%{http_code}' "https://$APP_HOST/v1/endpoints")
  [ "$code" = 401 ] || die "API unauthenticated endpoint returned $code, expected 401"
  grep -qi '^strict-transport-security:' "$headers" || die "API response lacks HSTS"
  code=$(curl -sS -o /dev/null -w '%{http_code}' "https://$APP_HOST/actuator/health")
  [ "$code" = 404 ] || die "public actuator returned $code, expected 404"
  verify_oidc_discovery
  verify_dashboard_pkce
  code=$(curl -sS -o /dev/null -w '%{http_code}' "https://$AUTH_HOST/admin/")
  [ "$code" = 404 ] || die "Keycloak admin console returned $code, expected 404"
  code=$(curl -sS -o /dev/null -w '%{http_code}' "https://$DASH_HOST/healthz")
  [ "$code" = 200 ] || die "dashboard healthz returned $code, expected 200"
  code=$(curl -sS -o /dev/null -w '%{http_code}' "http://$APP_HOST/v1/endpoints")
  [ "$code" = 308 ] || die "HTTP endpoint returned $code, expected 308 redirect"
  rm -rf "$TEMP_DIR"
  TEMP_DIR=""
}

manual_keycloak() {
  manual_gate 15 "Follow docs/operations/staging-deployment.md §15. Keep KEYCLOAK_SMTP_ENABLED=false. Bootstrap tmp-admin, run configure-realm.sh, create gd-owner and gd-member with operator-controlled verified addresses, remove tmp-admin, and verify both sign-ins. Never put passwords on command lines or in logs."
  verify_keycloak_accounts
}

verify_keycloak_accounts() {
  remote_script "$APP_VM" <<'REMOTE'
set -euo pipefail
cd /opt/hookrelay
compose() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml -f deploy/compose.alert-private.yml "$@"; }
[ "$(grep -x 'KEYCLOAK_SMTP_ENABLED=false' deploy/.env.prod)" = 'KEYCLOAK_SMTP_ENABLED=false' ]
mailbox=$(sed -n 's/^ACME_EMAIL=//p' deploy/.env.prod)
localpart=${mailbox%@*}
localpart=${localpart%%+*}
domain=${mailbox#*@}
owner="$localpart+hookrelay-gd-owner@$domain"
member="$localpart+hookrelay-gd-member@$domain"
result=$(compose exec -T postgres psql -U postgres -d keycloak -At -v ON_ERROR_STOP=1 \
  -v "owner=$owner" -v "member=$member" <<'SQL'
SELECT count(DISTINCT u.email) FROM user_entity u JOIN realm r ON r.id=u.realm_id
WHERE r.name='hookrelay' AND u.email IN (:'owner', :'member') AND u.username=u.email AND u.enabled AND u.email_verified;
SELECT count(*) FROM user_entity u JOIN realm r ON r.id=u.realm_id WHERE r.name='master' AND u.username='tmp-admin';
SELECT count(*) FROM realm_smtp_config s JOIN realm r ON r.id=s.realm_id WHERE r.name='hookrelay';
SELECT count(*) FROM user_required_action a JOIN user_entity u ON u.id=a.user_id JOIN realm r ON r.id=u.realm_id
WHERE r.name='hookrelay' AND u.email IN (:'owner', :'member');
SQL
)
[ "$result" = $'2\n0\n0\n0' ] || { echo 'synthetic email aliases, temporary admin, SMTP or required-action check failed' >&2; exit 1; }
echo 'Two enabled, verified synthetic aliases without a required action; temporary administrator and SMTP configuration absent'
REMOTE
}

# §16, and an upgrade's §13 when RC sends email ($1 names the evidence file: provisioning, or
# upgrade-<tag>). For a candidate that sends email, the backend's probe of the email provider follows.
verify_egress() {
  local label=${1:-provisioning}
  remote_script "$APP_VM" "$label" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
cd /opt/hookrelay
GD_DIR="/var/lib/hookrelay/gameday/$(date -u +%F)"
install -d -m 0700 "$GD_DIR"
out="$GD_DIR/verify-egress-$1.txt"
# The pinned verifier captures Docker stderr alongside the backend probe JSON.
# Get the same pinned image first so a cold pull cannot corrupt that JSON.
probe_image=python:3.13.18-alpine@sha256:758d04216452bb905dc25d2c34792b88c111eb4306b754a4cabb655293fca8a5
docker image inspect "$probe_image" >/dev/null 2>&1 || docker pull "$probe_image" >/dev/null
HOOKRELAY_PROBE_IMAGE="$probe_image" deploy/egress/verify-egress.sh | tee "$out"
tail -n 1 "$out" | grep -qx 'verify-egress: every expectation met'
if grep -E 'NOT VERIFIED|FAIL' "$out"; then
  echo "egress verification has an unverified or failed expectation" >&2
  exit 1
fi
count=$(grep -c 'NOT CONFIGURED' "$out" || true)
[ "$count" = 1 ] || { echo "expected only edge admission to be NOT CONFIGURED" >&2; exit 1; }
grep -qiE 'NOT CONFIGURED.*edge' "$out" || { echo "the sole NOT CONFIGURED line is not edge admission" >&2; exit 1; }
printf 'egress verification clean; only edge admission is not configured\n'
REMOTE
  if email_release "$RC"; then verify_email_egress; fi
}

# The email runbook's backend probe (docs/runbooks/email-delivery.md, Diagnosis; EMAIL_PLAN.md E7 step
# 4): from inside the backend container, a TCP connection to api.resend.com:443 alone, with no request
# and no credential. Its addresses are not printed.
verify_email_egress() {
  remote_script "$APP_VM" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
cd /opt/hookrelay
compose() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml -f deploy/compose.alert-private.yml "$@"; }
result=$(compose exec -T backend bash -c 'timeout --foreground 10 bash -c "exec 3<>/dev/tcp/api.resend.com/443" && echo connected') ||
  { echo "the backend cannot open api.resend.com:443 (docs/runbooks/email-delivery.md, Diagnosis)" >&2; exit 1; }
[ "$result" = connected ] || { echo "the backend's probe of api.resend.com:443 did not connect" >&2; exit 1; }
printf 'the backend reaches api.resend.com:443: connected (a TCP connection only)\n'
REMOTE
}

setup_backups() {
  remote_script "$APP_VM" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
cd /opt/hookrelay
compose() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml -f deploy/compose.alert-private.yml "$@"; }
scripts/backup/pgbackrest.sh stanza-create
scripts/backup/pgbackrest.sh check
install -m 0644 deploy/systemd/hookrelay-* /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now hookrelay-host-state.service
systemctl enable --now hookrelay-backup-full.timer hookrelay-backup-diff.timer \
  hookrelay-backup-verify.timer hookrelay-logical-dump.timer hookrelay-rabbitmq-export.timer \
  hookrelay-storage-check.timer
deploy/bin/host-state.py run-overdue
GD_DIR="/var/lib/hookrelay/gameday/$(date -u +%F)"
install -d -m 0700 "$GD_DIR"
deploy/bin/host-state.py status | tee "$GD_DIR/backup-host-state.txt"
if grep -q OVERDUE "$GD_DIR/backup-host-state.txt"; then
  echo "one or more scheduled jobs remain OVERDUE" >&2; exit 1
fi
scripts/backup/pgbackrest.sh info | tee "$GD_DIR/pgbackrest-info-provisioning.txt"
grep -qi 'status: ok' "$GD_DIR/pgbackrest-info-provisioning.txt"
grep -qi 'cipher: aes-256-cbc' "$GD_DIR/pgbackrest-info-provisioning.txt"
backup_json=$(compose exec -T postgres pgbackrest --stanza=hookrelay --output=json info)
printf '%s\n' "$backup_json" | python3 -I -c 'import json,sys,time; d=json.load(sys.stdin); backups=[b for s in d for b in s.get("backup",[]) if b.get("type")=="full" and not b.get("error",False)]; assert backups,"no successful full backup"; newest=max(b["timestamp"]["stop"] for b in backups); assert 0<=time.time()-newest<=7*86400,"full backup older than seven days"; print("Full backup verified")'
archiver=$(compose exec -T postgres psql -U postgres -d hookrelay -At -c \
  "SELECT archived_count, failed_count, last_archived_time, last_failed_time, COALESCE(last_archived_time >= now() - interval '15 minutes' AND (last_failed_time IS NULL OR last_archived_time > last_failed_time), false) FROM pg_stat_archiver")
printf 'pg_stat_archiver=%s\n' "$archiver"
IFS='|' read -r archived _failed _last_archived _last_failed currently_healthy <<EOF
$archiver
EOF
[[ "$archived" =~ ^[1-9][0-9]*$ ]] && [ "$currently_healthy" = t ] || {
  echo "WAL archiver has no recent success or has failed since its last success" >&2; exit 1;
}
ready=$(compose exec -T postgres psql -U postgres -d hookrelay -At -c \
  "SELECT count(*) FROM pg_ls_archive_statusdir() WHERE name LIKE '%.ready'")
[ "$ready" = 0 ] || { echo "unarchived WAL segments remain" >&2; exit 1; }
timers=$(systemctl list-timers --all 'hookrelay-*' --no-pager)
printf '%s\n' "$timers"
timer_count=$(printf '%s\n' "$timers" | grep -cE 'hookrelay-.*\.timer' || true)
[ "$timer_count" = 6 ] || { echo "expected six HookRelay timers, found $timer_count" >&2; exit 1; }
REMOTE
  ssh -n "$APP_VM" 'sudo -n systemctl is-active --quiet hookrelay-backup-full.timer hookrelay-logical-dump.timer && sudo -n test -s /var/lib/hookrelay/gameday/$(date -u +%F)/pgbackrest-info-provisioning.txt'
}

backup_object_exists() {
  # Using a here-string avoids a SIGPIPE from grep's early success under pipefail.
  grep -Fxq -- "$1" <<< "$2"
}
# With arguments (an upgrade's Keycloak dump): $1 the PostgreSQL image whose pg_restore reads the dumps,
# $2 the stamp that must be the newest one off the host.
verify_logical_backups() {
  remote_script "$APP_VM" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
ls -l /var/backups/hookrelay/ | tail -n 8
plaintext_dump=$(find /var/backups/hookrelay -name '*.dump' -print -quit)
if [ -n "$plaintext_dump" ]; then
  echo "plaintext logical dump remains on the host" >&2; exit 1
fi
REMOTE
  local blobs stamp check_dir pg_image file
  blobs=$(az storage blob list --account-name "$HR_STAGING_BACKUP_ACCOUNT" \
    --container-name "$CONTAINER_NAME" --prefix logical/ --auth-mode key --query '[].name' --output tsv)
  stamp=$(printf '%s\n' "$blobs" | sed -nE 's#^logical/hookrelay-([0-9]{8}T[0-9]{6}Z)\.dump\.age$#\1#p' | sort | tail -n 1)
  [[ "$stamp" =~ ^[0-9]{8}T[0-9]{6}Z$ ]] || die "no encrypted HookRelay logical dump stamp found in Azure"
  [ -z "${2:-}" ] || [ "$stamp" = "$2" ] || die "the newest logical dump off the host is of $stamp, not of $2"
  python3 -I - "$stamp" "$STATE_DIR/staging.env" <<'PYCODE'
from datetime import datetime,timezone,timedelta
import sys
stamp=datetime.strptime(sys.argv[1],'%Y%m%dT%H%M%SZ').replace(tzinfo=timezone.utc)
start=next(x.split('=',1)[1].strip() for x in open(sys.argv[2]) if x.startswith('FANOUT_ACCEPT_EVENTS_FROM='))
start=datetime.fromisoformat(start.replace('Z','+00:00')); now=datetime.now(timezone.utc)
assert start<=stamp<=now+timedelta(minutes=2) and now-stamp<timedelta(hours=24),'logical dump stale or predates this deployment'
PYCODE
  for file in "hookrelay-$stamp.dump.age" "keycloak-$stamp.dump.age" "hookrelay-$stamp.sha256" \
    "hookrelay-$stamp.manifest.json" "hookrelay-$stamp.manifest-after.json"; do
    backup_object_exists "logical/$file" "$blobs" || die "logical backup object is missing: logical/$file"
  done
  check_dir="$GD_LOCAL/dump-check"
  mkdir -p "$check_dir"
  chmod 0700 "$check_dir"
  for file in "hookrelay-$stamp.dump.age" "keycloak-$stamp.dump.age" "hookrelay-$stamp.sha256" \
    "hookrelay-$stamp.manifest.json" "hookrelay-$stamp.manifest-after.json"; do
    az storage blob download --account-name "$HR_STAGING_BACKUP_ACCOUNT" --container-name "$CONTAINER_NAME" \
      --name "logical/$file" --file "$check_dir/$file" --overwrite --auth-mode key --no-progress --output none
  done
  python3 -I - "$check_dir/hookrelay-$stamp.sha256" "$stamp" <<'PYCODE'
import re,sys
stamp=sys.argv[2]; names=[]
for line in open(sys.argv[1]):
    m=re.fullmatch(r'[0-9a-f]{64} [ *]([^/\\\r\n]+)',line.removesuffix('\n'))
    assert m,'malformed or unsafe checksum entry'; names.append(m[1])
required={f'hookrelay-{stamp}.dump.age',f'keycloak-{stamp}.dump.age'}
allowed=required|{f'hookrelay-{stamp}.manifest.json',f'hookrelay-{stamp}.manifest-after.json'}
assert required<=set(names)<=allowed and len(names)==len(set(names)),'unexpected logical checksum entries'
PYCODE
  (cd "$check_dir" && sha_check "$check_dir/hookrelay-$stamp.sha256")
  pg_image=${1:-$(cat "$GD_LOCAL/release-$RC/postgres-image-digest.txt")}
  pg_restore_list_command "$pg_image"
  for db in hookrelay keycloak; do
    # Drain the stream even if pg_restore only needs its header: age must authenticate all bytes.
    age -d -i "$HR_STAGING_DUMPS_AGEKEY" "$check_dir/$db-$stamp.dump.age" |
      { timeout --foreground 10m "${LIST_DUMP[@]}" >/dev/null && cat >/dev/null; } ||
      die "$db encrypted dump could not be decrypted and parsed by pg_restore"
    printf '%s dump readable (decrypted stream only; no plaintext file)\n' "$db"
  done
  rm -rf "$check_dir"
}

# Sets LIST_DUMP to the pinned PostgreSQL 18.7 pg_restore --list: the workstation's own, or the
# release's image on the LOCAL Docker daemon. The decrypted dump streams into it, so --host pins the
# local socket: it overrides DOCKER_CONTEXT and a context chosen with `docker context use`.
pg_restore_list_command() {
  local pg_image=$1 native version docker_bin
  native=$(type -P pg_restore || true)
  version=""
  if [ -n "$native" ]; then version=$("$native" --version); fi
  if [[ "$version" =~ ^pg_restore\ \(PostgreSQL\)\ 18\.7(\ |$) ]]; then
    LIST_DUMP=("$native" --list)
    return 0
  fi
  docker_bin=$(type -P docker) || die "docker is required for the pinned pg_restore"
  [ -S "${LOCAL_DOCKER_HOST#unix://}" ] ||
    die "the local Docker socket ${LOCAL_DOCKER_HOST#unix://} is missing; decrypted dumps go only to the local daemon"
  LIST_DUMP=("$docker_bin" --host "$LOCAL_DOCKER_HOST" run --rm -i --network none --entrypoint pg_restore "$pg_image" --list)
}

policy_entries() {
  az storage container policy list --account-name "$HR_STAGING_BACKUP_ACCOUNT" \
    --container-name "$CONTAINER_NAME" --auth-mode key --output json |
    python3 -I -c '
import json,sys
d=json.load(sys.stdin)
if isinstance(d,dict):
    rows=[dict(name=k, **(v if isinstance(v,dict) else {})) for k,v in d.items()]
elif isinstance(d,list): rows=d
else: raise SystemExit("unexpected Azure stored access policy response")
for x in rows:
    name=x.get("name") or x.get("id") or ""
    permission=x.get("permissions") or x.get("permission") or ""
    expiry=x.get("expiry") or x.get("expiresOn") or ""
    print(f"{name}|{permission}|{expiry}")
'
}

new_drill_policy() {
  [ ! -e "$STATE_DIR/drill-policy-name" ] || die "interrupted drill marker exists. Once no drill or restore runs, revoke its policy with --revoke-drill, then resume §19."
  DRILL_POLICY="drill-$(date -u +%Y%m%d%H%M%S)-$(python3 -I -c 'import secrets; print(secrets.token_hex(4))')"
  printf '%s\n' "$DRILL_POLICY" > "$STATE_DIR/drill-policy-name"
  chmod 0600 "$STATE_DIR/drill-policy-name"
}

cleanup_drill_on_exit() {
  # Called after a drill with a known outcome (success or definite failure) and by --revoke-drill,
  # never after an uncertain SSH exit. Deletes only the owned rl policy, never the rwdl policy.
  [ "$DRILL_POLICY_ACTIVE" -eq 1 ] || die "no owned drill policy"
  [ "$DRILL_REMOTE_ACTIVE" -eq 0 ] || die "drill still active or uncertain"
  assert_storage_scope
  clear_idle_drill_host
  local rows
  rows=$(policy_entries)
  printf '%s\n' "$rows" | awk -F'|' -v n="$DRILL_POLICY" '$1==n && $2=="rl"{a++} $2=="rwdl"{b++} END{exit !(NR==2 && a==1 && b==1)}' || die "policy ownership/permissions changed; refusing deletion"
  az storage container policy delete --account-name "$HR_STAGING_BACKUP_ACCOUNT" \
    --container-name "$CONTAINER_NAME" --name "$DRILL_POLICY" --auth-mode key >/dev/null
  sleep 35
  rows=$(policy_entries)
  printf '%s\n' "$rows" | awk -F'|' '$2=="rwdl"{a++} END{exit !(NR==1 && a==1)}' || die "revocation not verified"
  rm -f "$STATE_DIR/drill-policy-name"
  DRILL_POLICY_ACTIVE=0
}

# Refuses while a drill or restore runs or left anything behind on the host, then removes the drill's
# tmpfs credential directory. Each refusal names what remains; remove it only once no drill runs.
clear_idle_drill_host() {
  remote_script "$APP_VM" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
drill_containers=$(docker ps -a --filter name=hrdrill- --format '{{.Names}}')
[ -z "$drill_containers" ] || { echo "drill containers remain (hrdrill-*)" >&2; exit 1; }
drill_volumes=$(docker volume ls --filter name=hrdrill- -q)
[ -z "$drill_volumes" ] || { echo "drill volumes remain (hrdrill-*)" >&2; exit 1; }
restore_network=$(docker network ls --filter name=hookrelay-restore -q)
[ -z "$restore_network" ] || { echo "the network hookrelay-restore remains" >&2; exit 1; }
drill_dirs=$(find /run/hookrelay -maxdepth 1 -name '.drill.*' -print -quit)
[ -z "$drill_dirs" ] || { echo "a /run/hookrelay/.drill.* directory remains" >&2; exit 1; }
if pgrep -f '[/]opt/hookrelay/scripts/backup/restore-(drill|host)\.sh|[s]cripts/backup/restore-(drill|host)\.sh' >/dev/null; then
  echo "a restore process is active" >&2; exit 1
else
  rc=$?; [ "$rc" = 1 ] || { echo "could not check for restore processes" >&2; exit 1; }
fi
rm -rf /run/hookrelay/drill-secrets
printf 'no drill or restore on the host; drill credential directory removed\n'
REMOTE
}

restore_drill() {
  local rows expiry attempt drill_status=0
  assert_storage_scope
  [ ! -e "$STATE_DIR/drill-policy-name" ] || die "interrupted drill marker exists; run --revoke-drill (see --help) before resuming"
  rows=$(policy_entries)
  printf '%s\n' "$rows" | awk -F'|' '$2=="rwdl"{a++} END{exit !(NR==1 && a==1)}' || die "expected only the original rwdl policy before drill"
  remote_script "$APP_VM" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
[ ! -e /run/hookrelay/drill-secrets ] || { echo "/run/hookrelay/drill-secrets already exists" >&2; exit 1; }
restore_network=$(docker network ls --filter name=hookrelay-restore -q)
[ -z "$restore_network" ] || { echo "the network hookrelay-restore exists" >&2; exit 1; }
drill_containers=$(docker ps -a --filter name=hrdrill- --format '{{.Names}}')
[ -z "$drill_containers" ] || { echo "drill containers exist (hrdrill-*)" >&2; exit 1; }
drill_volumes=$(docker volume ls --filter name=hrdrill- -q)
[ -z "$drill_volumes" ] || { echo "drill volumes exist (hrdrill-*)" >&2; exit 1; }
drill_dirs=$(find /run/hookrelay -maxdepth 1 -name '.drill.*' -print -quit)
[ -z "$drill_dirs" ] || { echo "a /run/hookrelay/.drill.* directory exists" >&2; exit 1; }
if pgrep -f '[/]opt/hookrelay/scripts/backup/restore-(drill|host)\.sh|[s]cripts/backup/restore-(drill|host)\.sh' >/dev/null; then
  echo "a restore process is active" >&2; exit 1
else
  rc=$?; [ "$rc" = 1 ] || { echo "could not check for restore processes" >&2; exit 1; }
fi
REMOTE
  confirm "Run the isolated read-only restore drill before creating any synthetic tenants?"
  new_drill_policy
  attempt=$DRILL_POLICY
  expiry=$(python3 -I -c 'from datetime import datetime,timedelta,timezone; print((datetime.now(timezone.utc)+timedelta(hours=12)).strftime("%Y-%m-%dT%H:%M:%SZ"))')
  # Mark intent BEFORE the Azure call; interrupted create has unknown outcome.
  DRILL_POLICY_ACTIVE=1
  az storage container policy create --account-name "$HR_STAGING_BACKUP_ACCOUNT" \
    --container-name "$CONTAINER_NAME" --name "$DRILL_POLICY" --permissions rl --expiry "$expiry" --auth-mode key >/dev/null
  rows=$(policy_entries)
  printf '%s\n' "$rows" | python3 -I -c 'import sys; from datetime import datetime,timedelta,timezone; rows=[x.split("|") for x in sys.stdin.read().splitlines()]; assert len(rows)==2; assert sum(x[1]=="rwdl" for x in rows)==1; r=[x for x in rows if x[0]==sys.argv[1] and x[1]=="rl"]; assert len(r)==1; expiry=datetime.fromisoformat(r[0][2].replace("Z","+00:00")); now=datetime.now(timezone.utc); assert now+timedelta(hours=3)<expiry<=now+timedelta(hours=12,minutes=1)' "$DRILL_POLICY"
  # No capture, echo or persistent local file for the SAS. Root creates it with 0400 directly.
  az storage container generate-sas --account-name "$HR_STAGING_BACKUP_ACCOUNT" \
    --name "$CONTAINER_NAME" --policy-name "$DRILL_POLICY" --https-only --auth-mode key --output tsv |
    ssh "$APP_VM" 'sudo -n bash -c "umask 077; set -e; test \$(findmnt -n -o FSTYPE --target /run/hookrelay) = tmpfs; mkdir -m 0700 /run/hookrelay/drill-secrets; cat > /run/hookrelay/drill-secrets/pgbackrest-repo1-azure-key; chmod 0400 /run/hookrelay/drill-secrets/pgbackrest-repo1-azure-key; test -s /run/hookrelay/drill-secrets/pgbackrest-repo1-azure-key"'
  DRILL_REMOTE_ACTIVE=1
  remote_script "$APP_VM" "$attempt" <<'REMOTE' || drill_status=$?
set -euo pipefail
unset PYTHONOPTIMIZE
cd /opt/hookrelay
GD_DIR="/var/lib/hookrelay/gameday/provisioning-$1"
mkdir -m 0700 "$GD_DIR"
compose() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml -f deploy/compose.alert-private.yml "$@"; }
compose exec -T postgres psql -U postgres -d hookrelay -At -v ON_ERROR_STOP=1 -c 'SELECT pg_switch_wal()'
scripts/backup/pgbackrest.sh check
compose exec -T postgres psql -U postgres -d hookrelay -At -v ON_ERROR_STOP=1 -f - < scripts/backup/manifest.sql > "$GD_DIR/expected.manifest.json"
install -m 0400 /run/hookrelay/secrets/pgbackrest-repo1-cipher-pass /run/hookrelay/drill-secrets/pgbackrest-repo1-cipher-pass
# Assigned before the export, so a failing substitution stops the script (export would mask it).
azure_account=$(sed -n 's/^HOOKRELAY_BACKUP_AZURE_ACCOUNT=//p' deploy/.env.prod)
repo_path=$(sed -n 's/^HOOKRELAY_PGBACKREST_REPO_PATH=//p' deploy/.env.prod)
[ -n "$azure_account" ] || { echo "HOOKRELAY_BACKUP_AZURE_ACCOUNT is missing from the environment file" >&2; exit 1; }
export HOOKRELAY_PGBACKREST_REPO_TYPE=azure
export HOOKRELAY_PGBACKREST_AZURE_ACCOUNT="$azure_account" HOOKRELAY_PGBACKREST_REPO_PATH="$repo_path"
scripts/backup/restore-drill.sh --image "$(cat deploy/postgres-image-digest.txt)" --latest \
  --secrets-dir /run/hookrelay/drill-secrets --expected "$GD_DIR/expected.manifest.json" \
  --app-check "$(cat /var/lib/hookrelay/releases/image-digest.txt)" --expect-keycloak-realm \
  --report "$GD_DIR/drill-report-provisioning.json" --max-rto 7200
python3 -I - "$GD_DIR/drill-report-provisioning.json" <<'PYCODE'
import json,sys
r=json.load(open(sys.argv[1])); assert r['status']=='PASS' and r['mode']=='latest' and 0<=r['rto_seconds']<=7200 and r['app_readiness_http_status']==200 and r['keycloak_realm_rows']==1 and not r['problems'] and r['flyway_version'] is not None
print('Restore drill PASS; RTO seconds:',r['rto_seconds'])
PYCODE
REMOTE
  if [ "$drill_status" -ne 0 ]; then
    # 255 is an SSH failure, 124 and above a local timeout or signal: the drill may still be running.
    [ "$drill_status" -lt 124 ] ||
      die "the restore drill's outcome is unknown (exit $drill_status); its policy and marker are kept. Once no drill runs: --revoke-drill"
    # 96/97: the host's name or boot changed, so the drill never started; the same guard would stop
    # the cleanup. Investigate (--recover-boot after a reboot), then revoke without the boot guard.
    case "$drill_status" in 96|97)
      die "the restore drill did not start: the host's name or boot changed (exit $drill_status); its policy and marker are kept. Investigate, then --revoke-drill" ;;
    esac
    # The drill script exited non-zero, or the host refused an incomplete script (98) before running
    # anything: no drill runs, so revoke now (the guards still apply).
    DRILL_REMOTE_ACTIVE=0
    warn "the restore drill failed (exit $drill_status); revoking its read/list policy"
    cleanup_drill_on_exit
    die "the restore drill failed (exit $drill_status); its read/list policy was revoked"
  fi
  DRILL_REMOTE_ACTIVE=0
  cleanup_drill_on_exit
}

# --revoke-drill: recovery after an interrupted §19, with cleanup_drill_on_exit's guards: no drill
# or restore runs on the host, the container holds exactly the marker's own rl policy and one rwdl
# policy, and only the marker's policy is deleted. The rwdl policy is never deleted. When the rwdl
# policy is the only one left (the create never took effect, or the delete did and the run stopped
# before clearing the marker), nothing is deleted: the host is cleared and the marker removed.
revoke_interrupted_drill() {
  local marker="$STATE_DIR/drill-policy-name" rows
  [ -f "$marker" ] && [ ! -L "$marker" ] || die "no interrupted-drill marker at $marker; nothing to revoke"
  [ -s "$KNOWN_HOSTS" ] && [ ! -L "$KNOWN_HOSTS" ] || die "missing SSH trust state; investigate"
  DRILL_POLICY=$(cat "$marker")
  [[ "$DRILL_POLICY" =~ ^drill-[0-9]{14}-[0-9a-f]{8}$ ]] || die "the marker does not name a drill policy this runner created; refusing"
  DRILL_POLICY_ACTIVE=1
  DRILL_REMOTE_ACTIVE=0
  CURRENT_STEP=revoke-drill
  event revoke-drill STARTED
  assert_storage_scope
  rows=$(policy_entries)
  if printf '%s\n' "$rows" | awk -F'|' '$2=="rwdl"{a++} END{exit !(NR==1 && a==1)}'; then
    clear_idle_drill_host
    rm -f "$marker"
    DRILL_POLICY_ACTIVE=0
    event revoke-drill PASS already-absent
    CURRENT_STEP=""
    printf 'The drill policy no longer exists; nothing was deleted, the marker was removed. Resume runs a fresh §19 drill.\n'
    return 0
  fi
  cleanup_drill_on_exit
  event revoke-drill PASS
  CURRENT_STEP=""
  printf 'Drill policy revoked; only the original rwdl policy remains. Resume runs a fresh §19 drill.\n'
}

manual_tenants() {
  manual_gate 20 "Follow docs/operations/staging-deployment.md §20. Create four synthetic tenants/projects/API keys through the dashboard; keep API keys and endpoint signing secrets only in receiver tmpfs. Create the five endpoints/subscriptions, run criterion 13, independently verify the signature, and record sanitized evidence. Keep the acceptance-delivery file in receiver tmpfs. Do not run GD-1..GD-7 here."
  verify_tenant_evidence
}

verify_tenant_evidence() {
  remote_script "$RECEIVER_VM" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
[ "$(findmnt -n -o FSTYPE --target /run/hr-gameday)" = tmpfs ]
[ "$(stat -c '%U %a' /run/hr-gameday)" = 'root 700' ]
cd /run/hr-gameday
python3 -I - <<'PYCODE'
import os,re,stat,uuid
from pathlib import Path
def read(name):
    p=Path(name); s=p.lstat(); assert stat.S_ISREG(s.st_mode) and s.st_uid==0 and not (stat.S_IMODE(s.st_mode)&0o077),'unsafe synthetic credential file'; return p.read_text().strip()
for t in 'abcd':
    key=read('key-'+t); assert re.fullmatch(r'hr_live_[A-Za-z0-9_-]{12}_[A-Za-z0-9_-]{43}',key),'invalid synthetic key format'; assert read('hdr-'+t)=='X-Api-Key: '+key,'header mismatch'
for name in ('a1','b1','a-dlq','c1','d1'):
    uuid.UUID(read('endpoint-'+name)); assert read('secret-'+name),'missing endpoint signing secret'
uuid.UUID(read('acceptance-delivery'))
print('Synthetic key/header, endpoint and acceptance-delivery files verified')
PYCODE
delivery=$(cat acceptance-delivery)
curl --connect-timeout 15 --max-time 60 -fsS -H @hdr-a "https://api.staging.hook-relay.dev/v1/deliveries/$delivery/attempts" | python3 -I -c 'import json,sys; a=json.load(sys.stdin)["attempts"]; assert len(a)==1 and a[0]["outcome"]=="SUCCEEDED" and a[0]["httpStatus"]==200,"acceptance attempt did not succeed exactly once"; print("Exactly one successful acceptance attempt (HTTP 200)")'
python3 -I - <<'PYCODE'
import base64,importlib.util,json
from pathlib import Path
spec=importlib.util.spec_from_file_location('vc','/opt/hookrelay/scripts/verify-compose.py'); vc=importlib.util.module_from_spec(spec); spec.loader.exec_module(vc)
delivery=Path('acceptance-delivery').read_text().strip(); secret=Path('secret-a1').read_text().strip(); matches=[]
with open('/srv/hookrelay-data/receiver-log/requests.jsonl') as f:
    for line in f:
        e=json.loads(line)
        if e['headers'].get('webhook-id')==delivery: matches.append(e)
assert len(matches)==1,'expected exactly one receiver ledger entry'
e=matches[0]; assert e['path']=='/hook/ok?ep=a1','unexpected acceptance receiver path'; assert vc.verify_webhook_signature(secret,e['headers'],base64.b64decode(e['body_b64'],validate=True),now=int(e['headers']['webhook-timestamp'])),'acceptance signature mismatch'
print('Exactly one receiver ledger entry; independent signature valid')
PYCODE
REMOTE
}

final_host_checks() {
  remote_script "$APP_VM" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
cd /opt/hookrelay
compose() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml -f deploy/compose.alert-private.yml "$@"; }
deploy/bin/deploy.sh --check
deploy/egress/load-egress-policy.sh --verify-loaded
deploy/bin/host-state.py status
deploy/bin/host-state.py check-storage
grep -x 'hookrelay_host_unlocked 1' /run/hookrelay/state/hookrelay-host.prom
grep -x 'hookrelay_host_secret_storage_ok 1' /run/hookrelay/state/hookrelay-host.prom
sockets=$(ss -H -lntup)
printf '%s\n' "$sockets" | python3 -I -c 'import sys; bad=[]; allowed={"22","80","443"}; rows=[x.split() for x in sys.stdin if x.strip()];
for x in rows:
    proto,local=x[0],x[4]; addr,port=local.rsplit(":",1); addr=addr.split("%",1)[0];
    if addr in ("127.0.0.1","127.0.0.53","127.0.0.54","[::1]"): continue
    if (proto=="udp" and port=="68") or (proto=="tcp" and port=="22") or (addr=="0.0.0.0" and ((proto=="tcp" and port in ("80","443")) or (proto=="udp" and port=="443"))): continue
    bad.append((proto,local))
assert not bad,"unexpected listening sockets: "+str(bad); print("Host sockets verified")'
nft list table inet hookrelay_egress | grep -c counter
ids=$(compose ps -q)
[ "$(printf '%s\n' "$ids" | wc -l)" = 9 ]
# Only selected non-secret fields leave docker inspect.
for id in $ids; do
  result=$(docker inspect --format '{{index .Config.Labels "com.docker.compose.service"}}|{{.HostConfig.ReadonlyRootfs}}|{{json .HostConfig.CapDrop}}|{{.Config.User}}|{{.RestartCount}}|{{.State.Running}}|{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}|{{.HostConfig.Memory}}|{{json .HostConfig.PortBindings}}' "$id")
  printf '%s\n' "$result" | python3 -I -c 'import json,sys; n,ro,caps,user,restarts,running,health,limit,ports=sys.stdin.read().strip().split("|"); assert ro=="true" and json.loads(caps)==["ALL"] and user.split(":")[0] not in ("","0","root") and restarts=="0" and running=="true" and (health=="healthy" or (n=="caddy" and health=="none")) and int(limit)>0, "container hardening/health failure: "+n; p=json.loads(ports); assert (n=="caddy" and set(p or {})=={"80/tcp","443/tcp","443/udp"} and all(b["HostIp"]=="0.0.0.0" for bindings in p.values() for b in bindings)) or (n!="caddy" and not p), "unexpected port binding: "+n; print(n,"hardening OK")'
done
[ "$(free -m | awk '/^Mem:/{print $7}')" -ge 2048 ]
df -P / /srv/hookrelay-data | awk 'NR>1 {sub(/%/,"",$5); if ($5>=80) bad=1; n++} END {exit !(n==2 && !bad)}'
compose ps --format 'table {{.Service}}\t{{.Status}}\t{{.Ports}}'
stats=$(docker stats --no-stream --format '{{.Name}}|{{.MemPerc}}' $ids)
printf '%s\n' "$stats" | python3 -I -c 'import sys; rows=[x.strip().split("|") for x in sys.stdin if x.strip()]; assert len(rows)==9; assert all(0<=float(p.rstrip("%"))<100 for n,p in rows),"container memory limit reached"; print("All containers below memory limits")'
free -m
df -h / /srv/hookrelay-data
mgmt() { compose exec -T backend bash -c 'exec 3<>/dev/tcp/127.0.0.1/9090; printf "GET %s HTTP/1.0\r\n\r\n" "$1" >&3; sed -n "1p" <&3' mgmt "$1"; }
readiness=$(mgmt /actuator/health/readiness)
liveness=$(mgmt /actuator/health/liveness)
printf '%s\n%s\n' "$readiness" "$liveness"
grep -q ' 200 ' <<< "$readiness"
grep -q ' 200 ' <<< "$liveness"
unattended-upgrade --dry-run 2>&1 | tail -n 2
apt-mark showhold
REMOTE
  check_closed_ports
  az monitor metrics list --resource "$(az vm show -g "$STAGING_RG" -n "$APP_VM" --query id -o tsv)" \
    --metric "CPU Credits Remaining" --interval PT5M --offset 1h --output table
  printf '\nReview §21 output: only SSH, Caddy 80/443 TCP+UDP and loopback/DHCP are permitted; containers must be ro=true, caps=[ALL], non-root, healthy and below limits; idle available memory >=2 GiB and disks <80%%.\n'
  confirm "Confirm the §21 host security/resource checks meet the runbook and the external port scan is all closed."
}


# External operations are bounded. SSH uses its own 3h ceiling for the 2h restore drill.
# --foreground keeps every bounded command in the terminal's process group so Ctrl-C reaches it:
# without it, timeout runs the command in a group of its own and the interrupt waits for it to end.
# (On expiry --foreground signals only the command itself, not its children.) None of them reads
# the terminal; they get /dev/null, and SSH -n, so typed-ahead input stays for the next prompt.
az() { timeout --foreground 30m "$(type -P az)" "$@" --subscription "$SUBSCRIPTION_ID" </dev/null; }
gh() { timeout --foreground 10m "$(type -P gh)" "$@" </dev/null; }
cosign() { timeout --foreground 5m "$(type -P cosign)" "$@" </dev/null; }
curl() { if [ "${1:-}" = --disable ]; then shift; fi; command curl --disable --connect-timeout 15 --max-time 90 "$@"; }
sha_file() { python3 -I -c 'import hashlib,sys; print(hashlib.file_digest(open(sys.argv[1],"rb"),"sha256").hexdigest())' "$1"; }
release_hashes() {
  python3 -I - "$GD_LOCAL/release-$RC" "$GD_LOCAL/release-$N1" <<'PYCODE'
import hashlib,sys
from pathlib import Path
rc,n1=map(Path,sys.argv[1:]); files={f:rc/f for f in ('image-digest.txt','postgres-image-digest.txt','keycloak-image-digest.txt','frontend-image-digest.txt','rc-commit.txt')}; files['n1-image-digest.txt']=n1/'image-digest.txt'
for name,p in files.items():
    with p.open('rb') as f: print(name,hashlib.file_digest(f,'sha256').hexdigest())
PYCODE
}

assert_release_hashes() {
  local hashes
  hashes=$(release_hashes)
  [ "$hashes" = "$(cat "$STATE_DIR/release-hashes")" ] || die "verified release assets changed; investigate"
}
assert_storage_scope() {
  [ "$(az storage account show --name "$HR_STAGING_BACKUP_ACCOUNT" --query resourceGroup --output tsv)" = "$STAGING_RG" ] || die "storage account outside staging"
}
assert_scope() {
  local vm size expected vm_id bindings=""
  [ "$(az account show --query state -o tsv)" = Enabled ] || die "subscription is not enabled"
  [ "$(az account show --query name -o tsv)" = 'Azure for Students' ] || die "wrong subscription"
  assert_storage_scope
  for vm in "$APP_VM" "$RECEIVER_VM"; do
    expected=Standard_B2s_v2; [ "$vm" != "$RECEIVER_VM" ] || expected=Standard_B2ts_v2
    size=$(az vm show -g "$STAGING_RG" -n "$vm" --query hardwareProfile.vmSize -o tsv)
    [ "$size" = "$expected" ] || die "staging VM size mismatch"
    vm_id=$(az vm show -g "$STAGING_RG" -n "$vm" --query vmId -o tsv)
    [[ "$vm_id" =~ ^[a-fA-F0-9-]{36}$ ]] || die "invalid Azure VM ID"
    bindings+="$vm $vm_id"$'\n'
  done
  if [ -f "$STATE_DIR/azure-vm-ids" ]; then
    [ "${bindings%$'\n'}" = "$(cat "$STATE_DIR/azure-vm-ids")" ] || die "Azure VM identity changed; investigate replacement"
  else
    [ ! -e "$CHECKPOINT_DIR/03.done" ] || die "missing Azure VM identity binding"
    printf '%s' "$bindings" > "$STATE_DIR/azure-vm-ids.tmp"
    mv "$STATE_DIR/azure-vm-ids.tmp" "$STATE_DIR/azure-vm-ids"
  fi
}
check_boots() {
  local app receiver current
  BOOT_GUARD=0
  app=$(ssh -n "$APP_VM" 'cat /proc/sys/kernel/random/boot_id')
  receiver=$(ssh -n "$RECEIVER_VM" 'cat /proc/sys/kernel/random/boot_id')
  [[ "$app" =~ ^[a-f0-9-]{36}$ && "$receiver" =~ ^[a-f0-9-]{36}$ ]] || die "invalid boot identity"
  current="$app $receiver"
  if [ -f "$BOOT_FILE" ] && [ "$current" != "$(cat "$BOOT_FILE")" ]; then
    [ "$RECOVER_BOOT" = 1 ] || die "VM reboot detected. Run with --recover-boot; it requires explicit operator recovery, not blind checkpoint replay."
    [ ! -e "$STATE_DIR/drill-policy-name" ] || die "resolve interrupted drill first"
    if is_done 13; then
      assert_live_prereqs persistent
      manual_gate 13 "Recover according to host-unlock.md: normal unlock if §17 completed, otherwise --defer-overdue. Restart receiver per §12. If §20 completed, re-key/rotate as §20 specifies, send a fresh acceptance event, record its delivery ID and verify acceptance again. Do not run real restore or game-day exercises."
      ssh -n "$APP_VM" 'sudo -n /opt/hookrelay/deploy/bin/deploy.sh --check && sudo -n /opt/hookrelay/deploy/bin/host-state.py status | grep "^host: unlocked"'
      verify_certificates
      if is_done 20; then manual_tenants; fi
      # Final live check must run again; historical backups/drill remain historical evidence.
      rm -f "$CHECKPOINT_DIR/21.done"
    else
      # Before initial deployment, rerun only receiver startup; persistent state is still checked.
      rm -f "$CHECKPOINT_DIR/12.done" "$CHECKPOINT_DIR/14.done"
    fi
    event recovery ATTESTED boot-change
  fi
  printf '%s\n' "$current" > "$BOOT_FILE.tmp"
  mv "$BOOT_FILE.tmp" "$BOOT_FILE"
  BOOT_GUARD=1
  RECOVER_BOOT=0
}
assert_live_prereqs() {
  if is_done 06; then assert_release_hashes; fi
  if is_done 07; then
    local h commit
    commit=$(pinned_commit "$RC")
    for h in "$APP_VM" "$RECEIVER_VM"; do
      [ "$(ssh -n "$h" 'sudo -n git -C /opt/hookrelay rev-parse HEAD')" = "$commit" ] || die "remote release changed"
      local dirty
    dirty=$(ssh -n "$h" 'sudo -n git -C /opt/hookrelay status --porcelain')
    [ -z "$dirty" ] || die "remote checkout dirty"
    done
    local expected actual
    expected=$(for f in image-digest.txt postgres-image-digest.txt keycloak-image-digest.txt frontend-image-digest.txt; do cat "$GD_LOCAL/release-$RC/$f"; done; cat "$GD_LOCAL/release-$N1/image-digest.txt")
    actual=$(ssh -n "$APP_VM" 'sudo -n cat /var/lib/hookrelay/releases/image-digest.txt /opt/hookrelay/deploy/postgres-image-digest.txt /opt/hookrelay/deploy/keycloak-image-digest.txt /opt/hookrelay/deploy/frontend-image-digest.txt /var/lib/hookrelay/releases/n1-image-digest.txt')
    [ "$expected" = "$actual" ] || die "installed release assets differ"
  fi
  if is_done 08; then ssh -n "$APP_VM" 'sudo -n /opt/hookrelay/deploy/egress/load-egress-policy.sh --verify-loaded'; fi
  if is_done 10; then
    [ "$(ssh -n "$APP_VM" 'sudo -n sha256sum /etc/hookrelay/hookrelay.prod.enc.yaml | cut -d" " -f1')" = "$(sha_file "$HR_STAGING_STORE_FILE")" ] || die "remote encrypted store changed"
  fi
  if is_done 11; then
    make_env_file
    [ "$(ssh -n "$APP_VM" 'sudo -n sha256sum /opt/hookrelay/deploy/.env.prod | cut -d" " -f1')" = "$(sha_file "$STATE_DIR/staging.env")" ] || die "remote environment changed; refuses to run after game-day mutation"
    local volume
    volume=$(sed -n 's/^HOOKRELAY_PG_VOLUME=//p' "$STATE_DIR/staging.env")   # its form: validate_env_file
    ssh -n "$APP_VM" "sudo -n docker volume inspect '$volume' >/dev/null"
  fi
  if is_done 13 && [ "${1:-}" != persistent ]; then
    ssh -n "$APP_VM" 'sudo -n /opt/hookrelay/deploy/bin/deploy.sh --check && sudo -n /opt/hookrelay/deploy/bin/host-state.py status | grep "^host: unlocked"'
    if is_done 15; then verify_keycloak_accounts; fi
    if is_done 20; then verify_tenant_evidence; fi
  fi
}

# --update-operator-ip: after the operator's public address changed and the NSGs, the storage firewall
# and the host's §8 allowlist were moved to it (deploy/azure/README.md, "Your address changed"). The
# manifest records the new HR_OPERATOR_IP only after §8's check passes for it over SSH from the new
# address: egress.conf allows exactly that /32, the loaded policy is the checkout's, and the loaded
# SSH sets hold exactly that address and no IPv6 entry. Nobody edits the state by hand.
update_operator_ip() {
  [ -f "$MANIFEST" ] && [ -s "$KNOWN_HOSTS" ] && [ ! -L "$KNOWN_HOSTS" ] || die "no deployment state with SSH trust at $STATE_DIR"
  is_done 08 || die "§8 has not installed the host allowlist yet; nothing to update"
  initialise_manifest operator-ip-check
  assert_scope
  CURRENT_STEP=update-operator-ip
  event update-operator-ip STARTED
  ssh -n "$RECEIVER_VM" true
  remote_script "$APP_VM" "$HR_OPERATOR_IP" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
operator_ip=$1
allowed=$(sed -n 's/^HOOKRELAY_SSH_ALLOW_V4=//p' /etc/hookrelay/egress.conf | tail -n 1)
[ "$allowed" = "${operator_ip}/32" ] || { echo "HOOKRELAY_SSH_ALLOW_V4 is not the new operator address; update §8's allowlist first" >&2; exit 1; }
/opt/hookrelay/deploy/egress/load-egress-policy.sh --verify-loaded
# What the kernel enforces, independent of how the loader reads egress.conf.
python3 -I - "$operator_ip" <<'PYCODE'
import ipaddress,re,subprocess,sys
def loaded(name):
    out=subprocess.run(["nft","list","set","inet","hookrelay_egress",name],capture_output=True,text=True,check=True).stdout
    m=re.search(r"elements\s*=\s*\{([^}]*)\}",out)
    return {ipaddress.ip_network(x.strip()) for x in m[1].split(",") if x.strip()} if m else set()
assert loaded("ssh_allowed_v4")=={ipaddress.ip_network(sys.argv[1]+"/32")},"the loaded SSH allowlist is not exactly the new operator address"
assert loaded("ssh_allowed_v6")==set(),"the loaded IPv6 SSH allowlist is not empty"
PYCODE
printf 'host allowlist, loaded policy and loaded SSH sets name exactly the new operator address\n'
REMOTE
  initialise_manifest operator-ip-write
  event update-operator-ip PASS
  CURRENT_STEP=""
  printf 'Deployment state now records the new operator address.\n'
}

# --recheck 13: §13's read-only assertions again, for example after the §13 checkpoint was written
# without them (the stdin drain fixed in remote_script). No boot guard: the host has normally been
# started and unlocked again since §13. Writes no checkpoint and no deployment state; logs the result.
recheck_section13() {
  [ -f "$MANIFEST" ] && [ -f "$KNOWN_HOSTS" ] && [ ! -L "$KNOWN_HOSTS" ] && [ -s "$KNOWN_HOSTS" ] ||
    die "no deployment state with SSH trust at $STATE_DIR; --recheck 13 runs only after §13"
  is_done 13 || die "§13 has no checkpoint; run the deployment first"
  initialise_manifest recheck
  assert_scope
  CURRENT_STEP=recheck-13
  event recheck-13 STARTED
  note "§13 re-verification (read-only; no checkpoint changes)"
  verify_section13 recheck
  event recheck-13 PASS
  CURRENT_STEP=""
  printf '\n§13 re-verification passed. No checkpoint or deployment state was changed.\n'
}

# --upgrade (staging-deployment.md, "Upgrading a deployed host"): moves a completed deployment of an
# older candidate of the release table to RC. Only what a release upgrade needs runs again: §6 (RC's
# and N1's assets, digests, signatures and attestations), §7 (the checkout of RC's pinned commit on both
# hosts and its digest files), §11 (the environment file with its four image lines changed: no
# release from v0.3.0 to v0.3.2 adds, removes or changes another key or a secret, their notes; from
# v0.4.0 on, the seven email settings are added once, as v0.4.0's mandatory steps require), §12 (the
# receiver's own Compose project, from RC's checkout) and §13
# (the checkout's firewall reloaded and its Docker drop-in installed; for an upgrade that turns email
# on, the store with resend-api-key installed after the checkout; the normal unlock and deployment; for a candidate that sends email,
# verify-egress.sh and the backend's probe of api.resend.com:443; §13's assertions for RC). Every
# other section's checkpoint carries over: the host, its firewall configuration, the store's other
# entries, Keycloak's realm, the backups, the drill and the synthetic tenants do not depend on
# the candidate. v0.4.1's mandatory step (HOOKRELAY_DELIVERY_RETRY_SCHEDULE) never applies: that key is
# not in the example, so the environment file cannot set it.
# The earlier candidate's §6, §7, §11, §12 and §13 checkpoints move to superseded/<tag> before the manifest
# names RC, so the state never holds checkpoints of two candidates; while the upgrade is in progress
# every mode except --upgrade and --update-operator-ip refuses the state. Resumable at any point.
# A reboot since the deployment is expected (auto-shutdown): this run's own boots are guarded, and the
# deployment's boot record is left for the next resume's --recover-boot.
readonly DEPLOYMENT_STEPS=(03 04 05 06 07 08 09 10 11 12 13 14 15 16 17 18 19 20)

supersede_candidate_checkpoints() {
  local previous=$1 id dir="$STATE_DIR/superseded/$1"
  [[ "$previous" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "invalid previous candidate"
  superseded_dir "$previous"
  for id in "${CANDIDATE_STEPS[@]}"; do
    if [ -e "$dir/$id.done" ] && [ -e "$CHECKPOINT_DIR/$id.done" ]; then
      die "§$id is checkpointed both for $previous and in the current state; inspect the state"
    fi
  done
  for id in "${CANDIDATE_STEPS[@]}"; do
    if [ -e "$CHECKPOINT_DIR/$id.done" ]; then mv "$CHECKPOINT_DIR/$id.done" "$dir/$id.done"; fi
  done
  if [ -f "$STATE_DIR/release-hashes" ]; then mv "$STATE_DIR/release-hashes" "$dir/release-hashes"; fi
}

# Creates superseded/<tag> (0700), refusing symlinks on the way.
superseded_dir() {
  local path
  for path in "$STATE_DIR/superseded" "$STATE_DIR/superseded/$1"; do
    [ ! -L "$path" ] || die "symlinked state directory refused"
    if [ ! -d "$path" ]; then mkdir -m 0700 "$path"; fi
    chmod 0700 "$path"
  done
}

# This run's boot identities, in a file of the upgrade's own: a reboot during the upgrade stops it
# (exit 97), while the deployment's boot-ids keep the boot the deployment recorded.
guard_upgrade_boots() {
  local app receiver
  BOOT_GUARD=0
  app=$(ssh -n "$APP_VM" 'cat /proc/sys/kernel/random/boot_id')
  receiver=$(ssh -n "$RECEIVER_VM" 'cat /proc/sys/kernel/random/boot_id')
  [[ "$app" =~ ^[a-f0-9-]{36}$ && "$receiver" =~ ^[a-f0-9-]{36}$ ]] || die "invalid boot identity"
  BOOT_FILE="$STATE_DIR/upgrade-boot-ids"
  [ ! -L "$BOOT_FILE" ] || die "symlinked boot state refused"
  printf '%s %s\n' "$app" "$receiver" > "$BOOT_FILE.tmp"
  mv "$BOOT_FILE.tmp" "$BOOT_FILE"
  BOOT_GUARD=1
}

# Read-only, before the upgrade changes anything ($1 begin or resume): both checkouts clean and at the
# previous candidate's pinned commit or at RC's (RC's only once the upgrade's own §7 is checkpointed);
# the host's store is HR_STAGING_STORE_FILE; its environment file is the deployment's recorded one, the
# upgraded one an interrupted §11 built, or, before the upgrade begins, the recorded one with the game
# day's two lasting changes (reconcile_recorded_env).
assert_upgrade_hosts() {
  local phase=$1 commit host head dirty env_sha checked_out=0
  commit=$(pinned_commit "$RC")
  case "$phase" in
    begin) ;;
    resume) if is_done 07; then checked_out=1; fi ;;
    *) die "unknown upgrade phase" ;;
  esac
  [[ "$UPGRADE_FROM_COMMIT" =~ ^[0-9a-f]{40}$ ]] || die "the upgrade's origin commit is unknown"
  for host in "$APP_VM" "$RECEIVER_VM"; do
    head=$(ssh -n "$host" 'sudo -n git -C /opt/hookrelay rev-parse HEAD')
    if [ "$checked_out" = 1 ]; then
      [ "$head" = "$commit" ] || die "the checkout on $host is not $RC's pinned commit although §7 is checkpointed"
    else
      [ "$head" = "$UPGRADE_FROM_COMMIT" ] || [ "$head" = "$commit" ] ||
        die "the checkout on $host is neither the deployment's previous candidate nor $RC; investigate"
    fi
    dirty=$(ssh -n "$host" 'sudo -n git -C /opt/hookrelay status --porcelain')
    [ -z "$dirty" ] || die "the checkout on $host is not clean"
  done
  if [ "$(ssh -n "$APP_VM" 'sudo -n sha256sum /etc/hookrelay/hookrelay.prod.enc.yaml | cut -d" " -f1')" != "$(sha_file "$HR_STAGING_STORE_FILE")" ]; then
    # An upgrade that turns email on: until its §13 installs HR_STAGING_STORE_FILE, the host keeps the
    # store without resend-api-key, which must otherwise be the same store (names and recipients).
    if store_gains_email_key; then
      assert_host_store_without_email_key
    else
      die "the host's encrypted store is not HR_STAGING_STORE_FILE; copy the current store to the host first (§10)"
    fi
  fi
  env_sha=$(ssh -n "$APP_VM" 'sudo -n sha256sum /opt/hookrelay/deploy/.env.prod | cut -d" " -f1')
  rm -f "$STATE_DIR/staging.env.reconciled"
  if [ "$env_sha" = "$(sha_file "$STATE_DIR/staging.env")" ]; then return 0; fi
  if [ -f "$STATE_DIR/staging.env.next" ] && [ "$env_sha" = "$(sha_file "$STATE_DIR/staging.env.next")" ]; then return 0; fi
  [ "$phase" = begin ] || die "the host's environment file is neither the one the deployment recorded nor the upgraded one; investigate"
  reconcile_recorded_env "$env_sha"
}

# Read-only on the host. A game day changes two lines of the environment file for good: GD-4's restore
# names a new PostgreSQL volume (restore-host.sh) and GD-6 a new signing key version. $1 is the SHA-256 of
# the host's file: it must be exactly the recorded file with the host's values of these two lines, so any
# other change is still refused. The result waits in staging.env.reconciled until the operator confirms it
# (adopt_reconciled_env). Neither value is a secret.
reconcile_recorded_env() {
  local host_sha=$1 values built="$STATE_DIR/staging.env.reconciled"
  values=$(remote_script "$APP_VM" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
file=/opt/hookrelay/deploy/.env.prod
setting() {
  [ "$(grep -c "^$1=" "$file")" = 1 ] || { echo "$1 is not set exactly once on the host" >&2; exit 1; }
  sed -n "s/^$1=//p" "$file"
}
version=$(setting SIGNING_KEY_VERSION)
volume=$(setting HOOKRELAY_PG_VOLUME)
[[ "$version" =~ ^v[1-9][0-9]{0,3}$ ]] || { echo "SIGNING_KEY_VERSION on the host is not a key version" >&2; exit 1; }
[[ "$volume" =~ ^hookrelay-prod_postgres_data(-[0-9]{8}T[0-9]{6}Z)?$ ]] || { echo "HOOKRELAY_PG_VOLUME on the host is neither the original volume nor a restored one" >&2; exit 1; }
mountpoint=$(docker volume inspect --format '{{.Mountpoint}}' "$volume")
[[ "$mountpoint" == /srv/hookrelay-data/docker/volumes/* ]] || { echo "the PostgreSQL volume is not on the data disk" >&2; exit 1; }
if [ "$volume" != hookrelay-prod_postgres_data ]; then
  creator=$(docker volume inspect --format '{{index .Labels "com.hookrelay.restore.created-by"}}' "$volume")
  [ "$creator" = restore-host.sh ] || { echo "restore-host.sh did not create the PostgreSQL volume" >&2; exit 1; }
fi
printf '%s %s\n' "$version" "$volume"
REMOTE
  ) || die "could not read the settings a game day changes from the host"
  [[ "$values" =~ ^v[1-9][0-9]{0,3}\ hookrelay-prod_postgres_data(-[0-9]{8}T[0-9]{6}Z)?$ ]] || die "unexpected settings from the host"
  (umask 077 && sed -e "s/^SIGNING_KEY_VERSION=.*/SIGNING_KEY_VERSION=${values% *}/" \
    -e "s/^HOOKRELAY_PG_VOLUME=.*/HOOKRELAY_PG_VOLUME=${values#* }/" "$STATE_DIR/staging.env" > "$built")
  [ "$(sha_file "$built")" = "$host_sha" ] || {
    rm -f "$built"
    die "the host's environment file is not the one the deployment recorded, also not with the host's PostgreSQL volume and signing key version (changed since, for example by a game-day exercise); reconcile it before --upgrade"
  }
}

# The operator confirms what the host shows of the game day since the deployment, once, before anything
# changes.
confirm_game_day_changes() {
  local found="" file="$STATE_DIR/staging.env.reconciled"
  if [ -f "$file" ]; then
    found=" its environment file has $(sed -n 's/^SIGNING_KEY_VERSION=/signing key version /p' "$file") and $(sed -n 's/^HOOKRELAY_PG_VOLUME=/PostgreSQL volume /p' "$file") (nothing else differs from the recorded file);"
  fi
  if [ "$(manifest_field host_recipient)" != "$HR_STAGING_HOST_RECIPIENT" ]; then
    found+=" its store is encrypted to another host identity than the recorded one, and HR_STAGING_HOST_AGEKEY is that identity;"
  fi
  [ -z "$found" ] || confirm "hr-staging changed since the deployment was recorded:$found confirm that the last game day and its cleanup did this (its evidence record). The upgrade records it."
}

adopt_reconciled_env() {
  local file="$STATE_DIR/staging.env.reconciled" kept="$STATE_DIR/superseded/$UPGRADE_FROM/staging.env.deployed"
  [ -f "$file" ] || return 0
  [ ! -L "$file" ] || die "symlinked environment record refused"
  superseded_dir "$UPGRADE_FROM"
  if [ ! -e "$kept" ]; then install -m 0600 "$STATE_DIR/staging.env" "$kept"; fi
  mv -f "$file" "$STATE_DIR/staging.env"
}

# The shape of an encrypted store: a SHA-256 of its entry names (without the names given after the file)
# and its age recipients, never of a value. The host's store before an upgrade that adds resend-api-key
# must have the shape of HR_STAGING_STORE_FILE without that entry: the operator added the key with sops
# to the current store, and nothing else changed (the values themselves cannot be compared encrypted).
store_shape() {
  python3 -I - "$@" <<'PY'
import hashlib, json, re, sys
text = open(sys.argv[1], encoding="utf-8").read()
data, _, meta = text.partition("\nsops:\n")
names = sorted(set(re.findall(r"(?m)^([a-z0-9.-]+): ", data)) - set(sys.argv[2:]))
recipients = sorted(re.findall(r"(?m)^\s*(?:-\s*)?recipient: (age1[0-9a-z]+)\s*$", meta))
print(hashlib.sha256(json.dumps([names, recipients]).encode()).hexdigest())
PY
}

# SOPS's own lastmodified (metadata, UTC) of a store file: the local store must be newer than the
# host's, so a stale copy from before a rotation on the host cannot replace it.
store_lastmodified() {
  python3 -I - "$1" <<'PY'
import re, sys
meta = open(sys.argv[1], encoding="utf-8").read().partition("\nsops:\n")[2]
modified = re.findall(r"""(?m)^\s+lastmodified: ['"]?(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ)['"]?\s*$""", meta)
if len(modified) != 1:
    raise SystemExit("HR_STAGING_STORE_FILE has no SOPS lastmodified")
print(modified[0])
PY
}

# Read-only: the host's store has the shape of HR_STAGING_STORE_FILE without resend-api-key, and is
# older than it (SOPS lastmodified). Only the expected shape's digest and the local store's time go to
# the host, and only a fixed message comes back.
assert_host_store_without_email_key() {
  local shape modified
  shape=$(store_shape "$HR_STAGING_STORE_FILE" resend-api-key) || die "could not read HR_STAGING_STORE_FILE's entry names"
  [[ "$shape" =~ ^[0-9a-f]{64}$ ]] || die "invalid store shape"
  modified=$(store_lastmodified "$HR_STAGING_STORE_FILE") || die "could not read HR_STAGING_STORE_FILE's SOPS lastmodified"
  remote_script "$APP_VM" "$shape" "$modified" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
read -r shape modified < <(python3 -I - /etc/hookrelay/hookrelay.prod.enc.yaml <<'PY'
import hashlib, json, re, sys
text = open(sys.argv[1], encoding="utf-8").read()
data, _, meta = text.partition("\nsops:\n")
names = sorted(set(re.findall(r"(?m)^([a-z0-9.-]+): ", data)))
recipients = sorted(re.findall(r"(?m)^\s*(?:-\s*)?recipient: (age1[0-9a-z]+)\s*$", meta))
modified = re.findall(r"""(?m)^\s+lastmodified: ['"]?(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ)['"]?\s*$""", meta)
print(hashlib.sha256(json.dumps([names, recipients]).encode()).hexdigest(), modified[0] if len(modified) == 1 else "none")
PY
)
[ "$shape" = "$1" ] || { echo "the host's encrypted store is neither HR_STAGING_STORE_FILE nor that store without resend-api-key; copy the current store to the host first (§10)" >&2; exit 1; }
[ "$modified" != none ] && [[ "$modified" < "$2" ]] || { echo "the host's encrypted store is not older than HR_STAGING_STORE_FILE (SOPS lastmodified): HR_STAGING_STORE_FILE may predate a rotation on the host; edit the current store" >&2; exit 1; }
printf 'the host holds the current store without resend-api-key; the upgrade installs HR_STAGING_STORE_FILE after the checkout\n'
REMOTE
}

# §13 of an upgrade that turns email on, after the checkout and before the unlock renders the secrets:
# HR_STAGING_STORE_FILE (with resend-api-key) replaces the host's store, only if the host's store is
# still that store without the key (or already the new one: a resumed run).
install_upgrade_store() {
  local hash shape modified
  hash=$(sha_file "$HR_STAGING_STORE_FILE")
  [ "$hash" = "$(manifest_field store_sha256)" ] || die "store differs from manifest"
  if [ "$(ssh -n "$APP_VM" 'sudo -n sha256sum /etc/hookrelay/hookrelay.prod.enc.yaml | cut -d" " -f1')" = "$hash" ]; then
    printf 'the host already holds HR_STAGING_STORE_FILE\n'
    return 0
  fi
  store_gains_email_key || die "the host's encrypted store is not HR_STAGING_STORE_FILE; copy the current store to the host first (§10)"
  shape=$(store_shape "$HR_STAGING_STORE_FILE" resend-api-key) || die "could not read HR_STAGING_STORE_FILE's entry names"
  [[ "$shape" =~ ^[0-9a-f]{64}$ ]] || die "invalid store shape"
  modified=$(store_lastmodified "$HR_STAGING_STORE_FILE") || die "could not read HR_STAGING_STORE_FILE's SOPS lastmodified"
  scp "$HR_STAGING_STORE_FILE" "$APP_VM:hookrelay.staging.enc.yaml"
  remote_script "$APP_VM" "$hash" "$shape" "$modified" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
hash=$1 expected=$2 local_modified=$3
staged=/home/deploy/hookrelay.staging.enc.yaml
target=/etc/hookrelay/hookrelay.prod.enc.yaml
trap 'rm -f "$staged" "$target.upgrade"' EXIT
[ "$(sha256sum "$staged" | awk '{print $1}')" = "$hash" ] || { echo "the copied store is not HR_STAGING_STORE_FILE" >&2; exit 1; }
if [ "$(sha256sum "$target" | awk '{print $1}')" != "$hash" ]; then
  read -r shape modified < <(python3 -I - "$target" <<'PY'
import hashlib, json, re, sys
text = open(sys.argv[1], encoding="utf-8").read()
data, _, meta = text.partition("\nsops:\n")
names = sorted(set(re.findall(r"(?m)^([a-z0-9.-]+): ", data)))
recipients = sorted(re.findall(r"(?m)^\s*(?:-\s*)?recipient: (age1[0-9a-z]+)\s*$", meta))
modified = re.findall(r"""(?m)^\s+lastmodified: ['"]?(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ)['"]?\s*$""", meta)
print(hashlib.sha256(json.dumps([names, recipients]).encode()).hexdigest(), modified[0] if len(modified) == 1 else "none")
PY
)
  [ "$shape" = "$expected" ] || { echo "the host's encrypted store is not HR_STAGING_STORE_FILE without resend-api-key; refusing to replace it" >&2; exit 1; }
  [ "$modified" != none ] && [[ "$modified" < "$local_modified" ]] || { echo "the host's encrypted store is not older than HR_STAGING_STORE_FILE (SOPS lastmodified); refusing to replace it" >&2; exit 1; }
  install -o root -g root -m 0600 "$staged" "$target.upgrade"
  mv -f "$target.upgrade" "$target"
fi
[ "$(sha256sum "$target" | awk '{print $1}')" = "$hash" ]
[ "$(stat -c '%U %a' "$target")" = 'root 600' ]
printf 'encrypted store with resend-api-key installed and hash verified\n'
REMOTE
}

# v0.4.2's mandatory step, for every upgrade: a logical dump of the databases (Keycloak's among them)
# before Keycloak's image changes. A new Keycloak changes its schema at its first start, and the earlier
# one is not supported on it, so without the dump there is no way back (keycloak-operations.md, "Upgrade" and
# "Rollback"). The dump is the scheduled job's own (encrypted to HOOKRELAY_DUMP_RECIPIENT, uploaded), run
# now, while the earlier Keycloak runs; then §18's checks read it off the host with the earlier
# PostgreSQL image, and the state records it. $1 is begin or resume. On a resume a new dump is taken only
# while the earlier Keycloak still runs. Once its container has another image, or is not the only one (an
# interrupted recreation), only the recorded dump counts: a dump of the changed schema is no way back. A
# locked host cannot dump: exit 75, unless this upgrade recorded one. The operator confirms the use of a
# recorded dump older than 24 hours.
require_keycloak_dump() {
  local phase=$1 env_file="$STATE_DIR/staging.env" marker="$STATE_DIR/keycloak-dump"
  local keycloak postgres recorded stamp=none sha=none result status=0
  if [ "$phase" = resume ]; then
    if [ -f "$STATE_DIR/superseded/$UPGRADE_FROM/staging.env" ]; then env_file="$STATE_DIR/superseded/$UPGRADE_FROM/staging.env"; fi
    [ ! -L "$marker" ] || die "symlinked dump record refused"
    recorded=$(cat "$marker" 2>/dev/null || true)
    if [[ "$recorded" =~ ^(v[0-9.]+)\ ([0-9]{8}T[0-9]{6}Z)\ ([0-9a-f]{64})$ ]] && [ "${BASH_REMATCH[1]}" = "$UPGRADE_FROM" ]; then
      stamp=${BASH_REMATCH[2]} sha=${BASH_REMATCH[3]}
    fi
  fi
  keycloak=$(sed -n 's/^KEYCLOAK_IMAGE=//p' "$env_file")
  [[ "$keycloak" =~ ^ghcr\.io/lord-lava/hookrelay-keycloak@sha256:[0-9a-f]{64}$ ]] || die "the recorded environment file names no Keycloak image"
  result=$(remote_script "$APP_VM" "$keycloak" "$stamp" "$sha" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
cd /opt/hookrelay
origin=$1 stamp=$2 sha=$3
dir=/var/backups/hookrelay
fail() { echo "$1" >&2; exit "${2:-1}"; }
recorded_dump() {
  local file="$dir/keycloak-$stamp.dump.age"
  [ -f "$file" ] && [ ! -L "$file" ] && [ "$(sha256sum "$file" | cut -d ' ' -f 1)" = "$sha" ] ||
    fail "the recorded pre-upgrade dump keycloak-$stamp.dump.age is missing or changed on the host"
  echo "$stamp $sha"
}
id=$(docker ps --all --quiet --filter label=com.docker.compose.project=hookrelay-prod \
  --filter label=com.docker.compose.service=keycloak --filter label=com.docker.compose.oneoff=False)
image=none # an interrupted recreation can leave no container, or the earlier one and its replacement
if [ -n "$id" ] && [ "$(wc -l <<< "$id")" -eq 1 ]; then image=$(docker inspect --format '{{.Config.Image}}' "$id"); fi
state=$(deploy/bin/host-state.py status)
# Every success ends at the script's last line: an `exit 0` would skip remote_script's completion token.
if [ "$image" != "$origin" ]; then
  [ "$stamp" != none ] || fail "the earlier release's Keycloak is not the only Keycloak container, and no dump from before is recorded: a dump taken now is no way back; escalate (keycloak-operations.md)"
elif ! grep -q '^host: unlocked' <<< "$state"; then
  [ "$stamp" != none ] || fail "the host is locked: PostgreSQL does not run, so no dump can be taken" 75
else
  [ "$(docker inspect --format '{{.State.Running}}' "$id")" = true ] || fail "the host is unlocked, but Keycloak does not run; investigate before the upgrade"
  started=$(date -u +%Y%m%dT%H%M%SZ)
  deploy/bin/host-state.py run logical-dump >&2 || fail "the logical dump failed (above)"
  newest=$(find "$dir" -maxdepth 1 -type f -name 'keycloak-*.dump.age' -printf '%f\n' | sort | tail -n 1)
  stamp=${newest#keycloak-} stamp=${stamp%.dump.age}
  [[ "$stamp" =~ ^[0-9]{8}T[0-9]{6}Z$ ]] && [[ ! "$stamp" < "$started" ]] || fail "the job wrote no new dump of the database keycloak"
  sha=$(sha256sum "$dir/$newest" | cut -d ' ' -f 1)
  grep -qxF "$sha  $newest" "$dir/hookrelay-$stamp.sha256" || fail "the new Keycloak dump does not match its checksum file"
fi
recorded_dump
REMOTE
  ) || status=$?
  if [ "$status" = 75 ] && { [ "$phase" = begin ] || ! is_done 07; }; then
    die "the pre-upgrade dump of Keycloak's database needs the running stack: unlock $APP_VM with $UPGRADE_FROM (staging-deployment.md, \"Upgrading a deployed host\", has the command), then run --upgrade again"
  fi
  [ "$status" = 0 ] || die "no usable pre-upgrade dump of Keycloak's database; the upgrade goes no further (staging-deployment.md, \"Upgrading a deployed host\")"
  [[ "$result" =~ ^([0-9]{8}T[0-9]{6}Z)\ [0-9a-f]{64}$ ]] || die "unexpected result of the dump check"
  if [ "$result" != "$stamp $sha" ]; then
    postgres=$(sed -n 's/^HOOKRELAY_POSTGRES_IMAGE=//p' "$env_file")
    verify_logical_backups "$postgres" "${result%% *}"
    printf '%s %s\n' "$UPGRADE_FROM" "$result" > "$marker.tmp"
    chmod 0600 "$marker.tmp"
    mv -f "$marker.tmp" "$marker"
  elif python3 -I -c 'import sys; from datetime import datetime,timedelta,timezone as z; sys.exit(0 if datetime.now(z.utc)-datetime.strptime(sys.argv[1],"%Y%m%dT%H%M%SZ").replace(tzinfo=z.utc)>timedelta(hours=24) else 1)' "$stamp"; then
    confirm "The recorded pre-upgrade dump of Keycloak's database is of $stamp, more than 24 hours ago. A return to $UPGRADE_FROM's Keycloak would lose the accounts and password changes made since. Go on with it?"
  fi
  printf "pre-upgrade dump of Keycloak's database: keycloak-%s.dump.age\n" "${result%% *}"
}

# §11 of an upgrade. The recorded file with the four image lines set to RC's verified digests and, when
# RC sends email and the recorded file has no email settings yet, staging's seven email settings
# appended (email_settings_block; v0.4.0's notes add them at once, right after the checkout), checked
# like a new one (RC's example keys, the staging policy), then swapped on the host only if the host
# still holds the recorded file (or already the new one: a resumed swap). build_upgrade_env_file alone
# runs before the checkout too, so a refusal stops the upgrade before the host changes.
build_upgrade_env_file() {
  local env_file="$STATE_DIR/staging.env" next="$STATE_DIR/staging.env.next" email_lines=""
  [[ "$UPGRADE_FROM" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "the upgrade's origin is unknown"
  [ -f "$env_file" ] && [ ! -L "$env_file" ] || die "the deployment's environment file record is missing"
  if email_release "$RC"; then
    email_lines=$(email_settings_block) || die "could not build the email settings"
  fi
  python3 -I - "$env_file" "$next.tmp" "$GD_LOCAL/release-$RC" "$email_lines" <<'PY'
import os, sys
from pathlib import Path
source, target, release, email_lines = sys.argv[1:]
images = {"HOOKRELAY_IMAGE": "image-digest.txt", "HOOKRELAY_POSTGRES_IMAGE": "postgres-image-digest.txt",
          "HOOKRELAY_FRONTEND_IMAGE": "frontend-image-digest.txt", "KEYCLOAK_IMAGE": "keycloak-image-digest.txt"}
lines, seen = [], set()
for line in Path(source).read_text(encoding="utf-8").splitlines():
    key = line.split("=", 1)[0]
    if key in images:
        if key in seen:
            raise SystemExit(f"duplicate environment key: {key}")
        seen.add(key)
        line = key + "=" + (Path(release) / images[key]).read_text(encoding="utf-8").strip()
    lines.append(line)
if seen != set(images):
    raise SystemExit("the recorded environment file lacks an image line; refusing")
if email_lines and not any(line.startswith("HOOKRELAY_EMAIL_ENABLED=") for line in lines):
    lines += email_lines.splitlines()
fd = os.open(target, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
with os.fdopen(fd, "w", encoding="utf-8") as f:
    f.write("\n".join(lines) + "\n")
PY
  validate_env_file "$next.tmp"
  mv -f "$next.tmp" "$next"
}

upgrade_env_file() {
  local env_file="$STATE_DIR/staging.env" next="$STATE_DIR/staging.env.next" old new keys
  build_upgrade_env_file
  keys=$(example_key_count "$RC") || die "could not count $RC's settings"
  old=$(sha_file "$env_file")
  new=$(sha_file "$next")
  scp "$next" "$APP_VM:staging.env"
  remote_script "$APP_VM" "$old" "$new" "$keys" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
old=$1 new=$2 keys=$3
target=/opt/hookrelay/deploy/.env.prod
staged=/home/deploy/staging.env
trap 'rm -f "$staged" "$target.upgrade"' EXIT
[ "$(sha256sum "$staged" | awk '{print $1}')" = "$new" ] || { echo "the copied environment file is not the one built for the upgrade" >&2; exit 1; }
current=$(sha256sum "$target" | awk '{print $1}')
if [ "$current" = "$old" ]; then
  install -o root -g root -m 0600 "$staged" "$target.upgrade"
  mv -f "$target.upgrade" "$target"
elif [ "$current" != "$new" ]; then
  echo "the host's environment file is neither the recorded one nor the upgraded one; refusing to replace it" >&2
  exit 1
fi
[ "$(sha256sum "$target" | awk '{print $1}')" = "$new" ]
[ "$(stat -c '%U %a' "$target")" = 'root 600' ]
[ "$(grep -cE '^[A-Z][A-Z0-9_]*=' "$target")" = "$keys" ]
printf 'environment file: the four candidate images set, and the email settings when the candidate added them; no other line changed\n'
REMOTE
  if [ "$old" != "$new" ] && [ ! -e "$STATE_DIR/superseded/$UPGRADE_FROM/staging.env" ]; then
    superseded_dir "$UPGRADE_FROM"
    install -m 0600 "$env_file" "$STATE_DIR/superseded/$UPGRADE_FROM/staging.env"
  fi
  mv -f "$next" "$env_file"
}

# v0.4.3's mandatory step 1, for every upgrade: the checkout's drop-in of docker.service (§8 installed the
# earlier candidate's), then daemon-reload, which restarts neither Docker nor a container. deploy.sh does
# not check it. A drop-in that sets another stop timeout than v0.4.3's needs a reviewed runner change.
install_docker_drop_in() {
  remote_script "$APP_VM" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
source=/opt/hookrelay/deploy/egress/docker-requires-egress.conf
target=/etc/systemd/system/docker.service.d/hookrelay-egress.conf
install -D -m 0644 "$source" "$target"
systemctl daemon-reload
cmp -s "$source" "$target" || { echo "the installed Docker drop-in is not the checkout's" >&2; exit 1; }
loaded=$(systemctl show docker.service --property=DropInPaths --value)
[[ " $loaded " == *" $target "* ]] || { echo "the Docker drop-in is not loaded by systemd" >&2; exit 1; }
[ "$(systemctl show docker.service --property=NeedDaemonReload --value)" = no ] || { echo "systemd still needs a daemon-reload for docker.service" >&2; exit 1; }
timeout_line=$(grep '^TimeoutStopSec=' "$source" || true)
case "$timeout_line" in
  '') stop="unchanged" ;;
  TimeoutStopSec=150)
    stop=$(systemctl show docker.service --property=TimeoutStopUSec --value)
    [ "$stop" = '2min 30s' ] || { echo "Docker's stop timeout is $stop, not the drop-in's 2min 30s" >&2; exit 1; } ;;
  *) echo "the drop-in sets a stop timeout this runner does not know; it needs a reviewed runner change" >&2; exit 1 ;;
esac
printf 'Docker drop-in of the checkout installed and loaded; stop timeout %s; nothing restarted\n' "$stop"
REMOTE
}

# §13 of an upgrade: the later-candidate steps of §7 (reload the checkout's firewall, which deploy.sh
# requires), then the normal unlock (§17 created the jobs, so nothing is deferred; on an unlocked host
# it renders again and redeploys), then §13's read-only assertions for RC. The first start's
# container count and restart check do not apply: earlier operations may have restarted a container.
upgrade_unlock_and_deploy() {
  [ "$(age-keygen -y "$HR_STAGING_HOST_AGEKEY")" = "$HR_STAGING_HOST_RECIPIENT" ] ||
    die "staging host identity no longer matches its recipient"
  confirm "Upgrade hr-staging from $UPGRADE_FROM to $RC: reload the checkout's firewall, then unlock and deploy? Keep a SECOND SSH session to hr-staging open while the firewall reloads. The identity will be piped on stdin and never copied to the VM."
  remote_script "$APP_VM" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
systemctl reload hookrelay-egress
/opt/hookrelay/deploy/egress/load-egress-policy.sh --verify-loaded
printf 'host firewall reloaded from the checkout and verified\n'
REMOTE
  ssh -n "$APP_VM" true
  install_docker_drop_in
  # A candidate that turns email on: its store, with resend-api-key, goes to the host now that the host
  # has RC's checkout, and the unlock below renders it (v0.4.0's notes).
  install_upgrade_store
  ssh "$APP_VM" 'sudo -n /opt/hookrelay/deploy/bin/unlock.sh' < "$HR_STAGING_HOST_AGEKEY"
  apply_caddy_configuration_on_host
  # EMAIL_PLAN.md E7 step 4: after the deployment, verify-egress.sh passes and the backend reaches the
  # email provider.
  if email_release "$RC"; then verify_egress "upgrade-$RC"; fi
  verify_section13
}

# After an upgrade's deployment: Caddy reads its configuration files only when it starts (admin API
# off), each file is a single-file bind mount that keeps the file the container was created with, and
# `up` does not recreate Caddy when only deploy/caddy/ changed (R9.2-D2 follow-up). The SHA-256 of every
# file the running Caddy has mounted is compared with the checkout's, under the host's deployment lock.
# A candidate whose deploy.sh has apply_caddy_configuration (v0.4.1 and later) must already have applied
# them, so a difference fails the upgrade (a defect of that deploy.sh, which a recreation here would
# hide). Compatibility path, for an earlier candidate only: Caddy is recreated and compared again. Owner:
# the staging runner; remove the recreation once no candidate of RELEASE_TABLE predates v0.4.1.
apply_caddy_configuration_on_host() {
  remote_script "$APP_VM" <<'REMOTE'
set -euo pipefail
unset PYTHONOPTIMIZE
cd /opt/hookrelay
compose() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml -f deploy/compose.alert-private.yml "$@"; }
current() {
  local mounts expected actual
  mounts=$(compose config --format json | python3 -I -c 'import json,os,sys
v=[(m["source"],m["target"]) for m in json.load(sys.stdin)["services"]["caddy"].get("volumes") or [] if m.get("type")=="bind"]
if not v or not all(os.path.isfile(s) and not any(c.isspace() for c in s+t) for s,t in v): sys.exit(1)
print("\n".join(s+"\t"+t for s,t in v))') || { echo "the caddy service's configuration mounts could not be read" >&2; exit 1; }
  expected=$(while IFS=$'\t' read -r source target; do printf '%s  %s\n' "$(sha256sum <"$source" | cut -d ' ' -f 1)" "$target"; done <<< "$mounts")
  # shellcheck disable=SC2046 # one word per target; no white space (checked above)
  actual=$(compose exec -T caddy sha256sum $(cut -f 2 <<< "$mounts") 2>/dev/null) || return 1
  [ "$actual" = "$expected" ]
}
# The lock deploy.sh and unlock.sh hold: no other deployment changes the stack meanwhile.
exec 9>/run/lock/hookrelay-deploy.lock
flock -n 9 || { echo "another deployment is running" >&2; exit 1; }
# No `exit 0`: it would skip remote_script's completion token.
if current; then
  echo "Caddy runs the checkout's configuration files (deploy/caddy)"
elif grep -qxF 'apply_caddy_configuration() {' deploy/bin/deploy.sh; then
  echo "deploy.sh left Caddy on configuration files other than the checkout's (deploy/caddy): its apply_caddy_configuration failed to apply them" >&2
  exit 1
else
  echo "Caddy's mounted configuration files differ from the checkout's (a candidate before v0.4.1): recreating Caddy"
  compose up --detach --wait --wait-timeout 300 --no-deps --force-recreate caddy
  current || { echo "the recreated Caddy has not mounted the checkout's configuration files" >&2; exit 1; }
  echo "Caddy recreated with the checkout's configuration files (deploy/caddy)"
fi
REMOTE
}

upgrade_deployment() {
  local phase id
  [ -s "$KNOWN_HOSTS" ] && [ ! -L "$KNOWN_HOSTS" ] || die "no SSH trust state at $STATE_DIR; --upgrade moves an existing deployment"
  [ ! -e "$STATE_DIR/drill-policy-name" ] || die "an interrupted drill marker exists; run --revoke-drill before --upgrade"
  UPGRADING=1
  phase=$(initialise_manifest upgrade-check)
  case "$phase" in
    begin)
      UPGRADE_FROM=$(manifest_field rc)
      UPGRADE_FROM_COMMIT=$(manifest_field rc_commit)
      [[ "$UPGRADE_FROM" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "invalid candidate in the deployment state"
      # A candidate section may already be in superseded/ if an earlier begin stopped before the manifest.
      for id in "${DEPLOYMENT_STEPS[@]}"; do
        if is_done "$id"; then continue; fi
        case " ${CANDIDATE_STEPS[*]} " in
          *" $id "*) if checkpoint_ok "$STATE_DIR/superseded/$UPGRADE_FROM/$id.done" "$id"; then continue; fi ;;
        esac
        die "§$id has no checkpoint; --upgrade moves a completed deployment (§§3–20)"
      done
      ;;
    resume)
      UPGRADE_FROM=$(manifest_field upgrade.from.rc)
      UPGRADE_FROM_COMMIT=$(manifest_field upgrade.from.rc_commit)
      for id in "${DEPLOYMENT_STEPS[@]}"; do
        case " ${CANDIDATE_STEPS[*]} " in *" $id "*) continue ;; esac
        is_done "$id" || die "§$id has no checkpoint; the deployment's state is incomplete"
      done
      ;;
    *) die "unexpected upgrade state" ;;
  esac
  [ "$UPGRADE_FROM_COMMIT" = "$(pinned_commit "$UPGRADE_FROM")" ] || die "the upgrade's origin is not a pinned release"
  note "Upgrade from $UPGRADE_FROM to $RC (N-1 $N1)"
  # Read-only checks first: a refusal here leaves the state exactly as it was.
  assert_scope
  validate_store
  start_vms
  verify_fingerprint "$APP_VM" "$APP_VM" "$APP_HOST"
  verify_fingerprint "$RECEIVER_VM" "$RECEIVER_VM" "$RECEIVER_HOST"
  guard_upgrade_boots
  assert_upgrade_hosts "$phase"
  if [ "$phase" = begin ]; then
    confirm_game_day_changes
    if store_gains_email_key; then confirm_email_prerequisites; fi
    require_keycloak_dump begin
    adopt_reconciled_env
    supersede_candidate_checkpoints "$UPGRADE_FROM"
    initialise_manifest upgrade-begin
    event upgrade STARTED "from=$UPGRADE_FROM"
  else
    require_keycloak_dump resume
  fi
  run_step 06 "download and verify $RC's and $N1's release assets" download_and_verify_releases
  assert_release_hashes
  # The environment file is built and checked before the checkout, so that §11 follows §7 at once: from
  # v0.4.0 on, the scheduled jobs of the new checkout need its email settings (v0.4.0's notes).
  if ! is_done 11; then build_upgrade_env_file; fi
  run_step 07 "$RC checkout on both hosts" checkout_hosts
  run_step 11 "environment file: $RC's images and settings" upgrade_env_file
  # The receiver is a Compose project of its own that deploy.sh never touches: §12 again, from RC's
  # checkout (v0.4.2 limits its Caddy's CPU). Its environment file must still be the recorded one.
  run_step 12 "staging webhook receiver of $RC" deploy_receiver
  run_step 13 "firewall reload, store, unlock and deployment of $RC, §13 assertions" upgrade_unlock_and_deploy
  initialise_manifest upgrade-complete
  event upgrade PASS "to=$RC"
  UPGRADING=0
  printf '\nThe deployment state is now %s (N-1 %s); the %s checkpoints of §6, §7, §11, §12 and §13 are in %s.\n' \
    "$RC" "$N1" "$UPGRADE_FROM" "$STATE_DIR/superseded/$UPGRADE_FROM"
  printf 'Next: the manual steps of the release notes that follow deploy.sh (staging-deployment.md, "Upgrading a deployed host"), then scripts/deploy-staging.sh --recheck 13. The game day still starts with its own session setup.\n'
}

main() {
  local mode=deploy
  case "${1:-}" in
    --help|-h) usage; return 0 ;;
    --plan) plan; return 0 ;;
    --status) status; return 0 ;;
    ""|--resume) ;;
    --recover-boot) RECOVER_BOOT=1 ;;
    --recheck) [ "${2:-}" = 13 ] && [ "$#" = 2 ] || { usage >&2; return 2; }; mode=recheck ;;
    --upgrade) [ "$#" = 1 ] || { usage >&2; return 2; }; mode=upgrade ;;
    --revoke-drill) mode=revoke-drill ;;
    --update-operator-ip) mode=update-operator-ip ;;
    *) usage >&2; return 2 ;;
  esac
  if [ "$mode" != deploy ] && [ ! -f "$MANIFEST" ]; then
    die "no deployment state at $STATE_DIR; set GD_LOCAL to the directory the deployment used"
  fi
  require_env
  SUBSCRIPTION_ID=$(timeout --foreground 30s "$(type -P az)" account show --query id -o tsv </dev/null)
  [[ "$SUBSCRIPTION_ID" =~ ^[a-fA-F0-9-]{36}$ ]] || die "invalid Azure subscription ID"
  [ ! -L "$MANIFEST" ] && [ ! -L "$BOOT_FILE" ] || die "symlinked manifest/boot state refused"
  if [ ! -f "$MANIFEST" ] && [ -n "$(ls -A "$CHECKPOINT_DIR")" ]; then die "orphaned checkpoints without a manifest"; fi
  if [ "$mode" = recheck ]; then recheck_section13; return 0; fi
  if [ "$mode" = upgrade ]; then upgrade_deployment; return 0; fi
  if [ "$mode" = update-operator-ip ]; then update_operator_ip; return 0; fi
  if [ "$mode" = revoke-drill ]; then
    [ -f "$MANIFEST" ] && [ -f "$STATE_DIR/drill-policy-name" ] || die "no interrupted drill in $STATE_DIR; nothing to revoke"
  fi
  if [ "$mode" = revoke-drill ]; then initialise_manifest revoke; else initialise_manifest; fi
  assert_scope
  validate_store
  if [ "$mode" = revoke-drill ]; then revoke_interrupted_drill; return 0; fi
  [ ! -L "$KNOWN_HOSTS" ] && [ ! -L "$MANIFEST" ] || die "symlinked trust/state file refused"
  if is_done 06; then [ -s "$BOOT_FILE" ] && [ -s "$KNOWN_HOSTS" ] || die "missing boot or SSH trust state; investigate"; fi
  touch "$KNOWN_HOSTS"; chmod 0600 "$KNOWN_HOSTS"
  run_step 03 "preconditions and release gate" preflight
  if is_done 04; then start_vms; else run_step 04 "start both staging VMs" start_vms; fi
  if is_done 05; then
    verify_fingerprint "$APP_VM" "$APP_VM" "$APP_HOST"
    verify_fingerprint "$RECEIVER_VM" "$RECEIVER_VM" "$RECEIVER_HOST"
  else run_step 05 "SSH fingerprints and host verification" verify_hosts; fi
  check_boots
  assert_live_prereqs
  run_step 06 "download and verify release assets" download_and_verify_releases
  assert_release_hashes
  run_step 07 "release checkout on both hosts" checkout_hosts
  run_step 08 "staging egress firewall" install_firewall
  run_step 09 "SOPS and age" install_sops_age
  run_step 10 "encrypted staging store" copy_encrypted_store
  run_step 11 "staging environment and PostgreSQL volume" install_staging_env_and_volume
  run_step 12 "staging webhook receiver" deploy_receiver
  assert_live_prereqs
  run_step 13 "first unlock and application deployment" unlock_and_deploy
  run_step 14 "public certificates and HTTP contracts" verify_certificates
  run_step 15 "Keycloak realm and synthetic dashboard accounts" manual_keycloak
  run_step 16 "egress isolation verification" verify_egress
  run_step 17 "pgBackRest and first full backup" setup_backups
  run_step 18 "encrypted logical backup verification" verify_logical_backups
  run_step 19 "read-only restore drill and SAS revocation" restore_drill
  run_step 20 "synthetic tenants and end-to-end delivery acceptance" manual_tenants
  RECOVER_BOOT=0
  check_boots
  assert_live_prereqs
  if is_done 21; then final_host_checks; else run_step 21 "final host security, egress, resource and health checks" final_host_checks; fi
  printf '\nStaging deployment §§3–21 completed: automated checks and operator attestations recorded separately.\n'
  printf 'The VMs remain running; hr-staging remains unlocked. §22 cleanup/deallocation and the game day were not run.\n'
  if [ -f "$STATE_DIR/auto-shutdown-reminder" ]; then
    warn "Auto-shutdown was disabled for deployment. Restore the 19:00 UTC schedule for both VMs during §22."
  fi
  printf 'UTC event log: %s\n' "$LOG_FILE"
}
if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then main "$@"; fi
