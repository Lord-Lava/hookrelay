#!/usr/bin/env python3
"""The temporary Keycloak administrator `tmp-admin` of the runbooks, with its password file-captured
(staging-game-day.md, section 1, Delegated conductor (P11), item 3, amended 2026-12-16; it needs the
maintainer's written acceptance of the Keycloak exception, quoted in the evidence file before slot 1).

  gd-keycloak.py create-admin        generate kc-admin-password (0600) and create tmp-admin
                                     (keycloak-operations.md, Bootstrap administrator)
  gd-keycloak.py configure-realm     deploy/keycloak/bin/configure-realm.sh --admin-user tmp-admin
  gd-keycloak.py kcadm -- ARGS...    one kcadm.sh command of a runbook (an allowlist of the runbooks'
                                     user commands), signed in as tmp-admin
  gd-keycloak.py delete-admin        the runbook's deletion of tmp-admin and its kcadm.config, then the
                                     database count of P11 item 3, 8; at 0 the password file is deleted

The password goes from its file to the host only on the SSH pipe's standard input. On the host the
root shell reads it (`IFS= read -r NAME`), exports it for exactly one command, Keycloak's own
non-interactive interface that takes it by variable name (`bootstrap-admin user --password:env NAME`
through `docker compose run -e NAME`, or `kcadm.sh config credentials` through
`docker compose exec -T -e KC_CLI_PASSWORD`), and unsets it right after. Nothing inspects an
environment meanwhile (no docker inspect, docker compose config or ps e). The password is never an
argument and never printed; every output is shown through gdlib.redact(). Exit 0 on success, 1 on a
failed step, 2 on a usage or precondition error.
"""
import argparse
import re
import secrets
import shlex
import sys
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import gdlib  # noqa: E402
from gdlib import GdError  # noqa: E402

PASSWORD = 'kc-admin-password'
HOST = 'hr-staging'
UUID = r'[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}'
QUERY = re.compile(r'(username|email|exact)=[^\n\0]{1,320}')
FIELDS = {'id', 'username', 'email', 'emailVerified', 'requiredActions', 'enabled', 'createdTimestamp'}
SETTINGS = {'emailVerified=true', 'emailVerified=false', 'requiredActions=[]'}

PRELUDE = '''cd /opt/hookrelay
dc() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml "$@"; }
kc=/tmp/kcadm.config
sign_in() {
  IFS= read -r KC_CLI_PASSWORD || true
  [ -n "$KC_CLI_PASSWORD" ] || { unset KC_CLI_PASSWORD; echo "no password on standard input" >&2; exit 3; }
  export KC_CLI_PASSWORD
  status=0
  dc exec -T -e KC_CLI_PASSWORD keycloak /opt/keycloak/bin/kcadm.sh config credentials --config "$kc" \\
    --server http://localhost:8080 --realm master --user tmp-admin </dev/null >/dev/null 2>&1 || status=$?
  unset KC_CLI_PASSWORD
  [ "$status" = 0 ] || { echo "sign-in as tmp-admin failed" >&2; exit 4; }
}
kcadm() { dc exec -T keycloak /opt/keycloak/bin/kcadm.sh "$@" --config "$kc" </dev/null; }
remove_config() { dc exec -T keycloak rm -f "$kc" </dev/null >/dev/null 2>&1 || true; }
'''

CREATE = '''cd /opt/hookrelay
dc() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml "$@"; }
IFS= read -r HR_GD_TMP_ADMIN_PASSWORD || true
[ -n "$HR_GD_TMP_ADMIN_PASSWORD" ] || { unset HR_GD_TMP_ADMIN_PASSWORD; echo "no password on standard input" >&2; exit 3; }
dc stop keycloak </dev/null
export HR_GD_TMP_ADMIN_PASSWORD
status=0
log=$(umask 077; mktemp)
dc run --rm --no-deps -T -e HR_GD_TMP_ADMIN_PASSWORD keycloak --config-file=/run/secrets/keycloak.conf \\
  bootstrap-admin user --optimized --username tmp-admin --password:env HR_GD_TMP_ADMIN_PASSWORD </dev/null \\
  > "$log" 2>&1 || status=$?
unset HR_GD_TMP_ADMIN_PASSWORD
grep -E 'KC-SERVICES0077|ERROR' "$log" | tail -n 5 || true
rm -f "$log"
dc start keycloak </dev/null
[ "$status" = 0 ] || { echo "bootstrap-admin exited $status; Keycloak started again" >&2; exit 5; }
for _ in $(seq 1 60); do
  [ "$(docker inspect --format '{{.State.Health.Status}}' "$(dc ps -q keycloak)")" = healthy ] && { echo "tmp-admin created; Keycloak healthy"; exit 0; }
  sleep 5
done
echo "Keycloak not healthy 300 s after the start" >&2
exit 6
'''

CONFIGURE = '''cd /opt/hookrelay
deploy/keycloak/bin/configure-realm.sh --admin-user tmp-admin
'''

DELETE = PRELUDE + '''trap remove_config EXIT
sign_in
id=$(kcadm get users -r master -q username=tmp-admin -q exact=true --fields id --format csv --noquotes | tr -d '\\r')
[[ "$id" =~ ^[0-9a-f-]{36}$ ]] || { echo "tmp-admin not found exactly once" >&2; exit 5; }
kcadm delete "users/$id" -r master
remove_config
trap - EXIT
count=$(docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml \\
  -f /opt/hookrelay/deploy/compose.alert-private.yml exec -T postgres psql -U postgres -d keycloak -At \\
  -c "SELECT count(*) FROM user_entity u JOIN realm r ON r.id = u.realm_id WHERE r.name = 'master' AND u.username = 'tmp-admin'" </dev/null)
echo "tmp-admin users in the master realm: $count"
[ "$count" = 0 ]
'''


def password_stdin():
    password = gdlib.read_value(PASSWORD)
    if len(password) < 32:
        raise GdError(f'{PASSWORD} is shorter than 32 characters', 2)
    return (password + '\n').encode()


def run(script, stdin, what):
    result = gdlib.ssh(HOST, script, stdin=stdin)
    gdlib.print_remote(result)
    if result.returncode != 0:
        raise GdError(f'{what} failed on {HOST} (exit {result.returncode})')
    return result


def cmd_create(_):
    if gdlib.exists(PASSWORD):
        raise GdError(f'{PASSWORD} exists: an administrator may exist; run delete-admin first')
    gdlib.write_value(PASSWORD, secrets.token_urlsafe(32), event='generated')
    run(CREATE, password_stdin(), 'create-admin')
    return 0


def cmd_configure(_):
    run(CONFIGURE, password_stdin(), 'configure-realm.sh')
    return 0


def runbook_form(arguments):
    """True only for the kcadm.sh forms of the runbooks that this helper serves (an allowlist: other
    reads, such as `get clients` or a realm export, would print a client secret): `get users` of realm
    master or hookrelay with -q username/email/exact, --fields of user attributes only and --format
    csv --noquotes; `update users/<id> -r hookrelay` that sets emailVerified or clears requiredActions;
    `delete users/<id> -r master` (the temporary administrator)."""
    if len(arguments) < 2 or any('\n' in a or '\0' in a for a in arguments):
        return False
    verb, target, rest = arguments[0], arguments[1], list(arguments[2:])
    options, realm = [], None
    while rest:
        flag = rest.pop(0)
        if flag == '--noquotes':
            options.append((flag, None))
            continue
        if not rest:
            return False
        value = rest.pop(0)
        if flag == '-r':
            if realm is not None:
                return False
            realm = value
        options.append((flag, value))
    if verb == 'get' and target == 'users':
        allowed = {('-r', None), ('-q', None), ('--fields', None), ('--format', None), ('--noquotes', None)}
        return realm in ('master', 'hookrelay') and all((flag, None) in allowed for flag, _ in options) and all(
            (flag != '-q' or QUERY.fullmatch(value)) and (flag != '--fields' or set(value.split(',')) <= FIELDS)
            and (flag != '--format' or value == 'csv') for flag, value in options)
    if verb == 'update' and re.fullmatch(f'users/{UUID}', target):
        return realm == 'hookrelay' and all(flag == '-r' or (flag == '-s' and value in SETTINGS) for flag, value in options)
    if verb == 'delete' and re.fullmatch(f'users/{UUID}', target):
        return realm == 'master' and all(flag == '-r' for flag, _ in options)
    return False


def cmd_kcadm(args):
    arguments = args.arguments[1:] if args.arguments[:1] == ['--'] else args.arguments
    if not runbook_form(arguments):
        raise GdError('kcadm runs only the runbooks\' forms: get users -r master|hookrelay [-q username=|email=|exact=] '
                      '[--fields user attributes] [--format csv --noquotes]; update users/<id> -r hookrelay -s emailVerified=… '
                      '-s requiredActions=[]; delete users/<id> -r master', 2)
    script = PRELUDE + 'trap remove_config EXIT\nsign_in\nkcadm ' + ' '.join(shlex.quote(a) for a in arguments) + '\n'
    run(script, password_stdin(), 'kcadm.sh ' + arguments[0])
    return 0


def cmd_delete(_):
    result = gdlib.ssh(HOST, DELETE, stdin=password_stdin())
    gdlib.print_remote(result)
    if result.returncode != 0:
        raise GdError(f'delete-admin failed on {HOST} (exit {result.returncode}); {PASSWORD} kept')
    gdlib.delete_value(PASSWORD)
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    commands = parser.add_subparsers(dest='command', required=True)
    commands.add_parser('create-admin').set_defaults(run=cmd_create)
    commands.add_parser('configure-realm').set_defaults(run=cmd_configure)
    kcadm = commands.add_parser('kcadm')
    kcadm.add_argument('arguments', nargs=argparse.REMAINDER)
    kcadm.set_defaults(run=cmd_kcadm)
    commands.add_parser('delete-admin').set_defaults(run=cmd_delete)
    args = parser.parse_args(argv)
    try:
        return args.run(args)
    except GdError as error:
        return gdlib.fail(str(error), error.code)


if __name__ == '__main__':
    sys.exit(main())
