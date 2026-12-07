"""Tests of deploy/keycloak/bin/configure-realm.sh against a fake `docker compose` (PR #48 review,
comment 23): a failing kcadm.sh call must stop the script, never be read as "no roles".

HOOKRELAY_COMPOSE names the fake, which plays kcadm.sh inside the keycloak container: it signs in,
finds the three clients, accepts updates, lists roles from FAKE_* variables and records every role
change in a log. The live smoke of scripts/verify-compose-prod.py runs the script against Keycloak.
"""
import os
import secrets
import subprocess
import tempfile
import unittest
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
SCRIPT = REPOSITORY / 'deploy' / 'keycloak' / 'bin' / 'configure-realm.sh'

FAKE_COMPOSE = """#!/usr/bin/env bash
# fake: docker compose ... exec -T [-e NAME] keycloak <command...>
log=${FAKE_LOG:?}
while [ $# -gt 0 ] && [ "$1" != keycloak ]; do shift; done
shift
case "$1" in
rm) exit 0 ;;
/opt/keycloak/bin/kcadm.sh) shift ;;
*) echo "fake compose: unexpected $*" >&2; exit 99 ;;
esac
command=$1
case " $* " in
*" config credentials "*) exit 0 ;;
*" get clients "*) echo "0f0e0d0c-0b0a-4909-8807-060504030201" ;;
*" update "*) cat >/dev/null; exit 0 ;;
*" get-roles "*" --uusername "*)
  [ "${FAKE_SERVICE_ROLES_FAIL:-}" = 1 ] && { echo "HTTP 503 Service Unavailable" >&2; exit 1; }
  printf '%b' "${FAKE_SERVICE_ROLES:-manage-users\\r\\nview-users\\r\\n}" ;;
*" get-roles "*" --rname "*)
  [ "${FAKE_DEFAULT_ROLES_FAIL:-}" = 1 ] && { echo "HTTP 503 Service Unavailable" >&2; exit 1; }
  printf '%b' "${FAKE_DEFAULT_ROLES:-offline_access\\r\\numa_authorization\\r\\n}" ;;
*" remove-roles "*|*" add-roles "*) echo "$*" >>"$log" ;;
*) echo "fake compose: unexpected kcadm.sh $*" >&2; exit 98 ;;
esac
"""


def client_secret():
    return secrets.token_urlsafe(32)


class ConfigureRealmTest(unittest.TestCase):

    def setUp(self):
        self.work = Path(tempfile.mkdtemp(prefix='configure-realm-test-'))
        secrets_dir = self.work / 'secrets'
        secrets_dir.mkdir()
        for name in ('keycloak-dashboard-client-secret', 'hookrelay.console.keycloak-admin.client-secret'):
            (secrets_dir / name).write_text(client_secret())
        self.env_file = self.work / 'env'
        self.env_file.write_text(f'HOOKRELAY_SECRETS_DIR={secrets_dir}\nKEYCLOAK_SMTP_ENABLED=false\n')
        fake = self.work / 'compose'
        fake.write_text(FAKE_COMPOSE)
        fake.chmod(0o755)
        self.log = self.work / 'role-changes.log'
        self.log.write_text('')
        self.environment = dict(os.environ, HOOKRELAY_ENV_FILE=str(self.env_file), HOOKRELAY_COMPOSE=str(fake),
                                FAKE_LOG=str(self.log))

    def tearDown(self):
        subprocess.run(['rm', '-rf', str(self.work)], check=True)

    def configure(self, **fake):
        return subprocess.run(['bash', str(SCRIPT), '--admin-user', 'tmp-admin'], input='synthetic-password\n',
                              capture_output=True, text=True, timeout=60, check=False,
                              env=dict(self.environment, **fake))

    def role_changes(self):
        return self.log.read_text().splitlines()

    # ==================== SERVICE-ACCOUNT ROLES ====================

    def test_givenExtraRealmManagementRole_whenConfigured_thenOnlyThatRoleIsRemoved(self):
        # When
        result = self.configure(FAKE_SERVICE_ROLES='manage-users\\r\\nquery-groups\\r\\nview-users\\r\\n')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        removals = [line for line in self.role_changes() if ' remove-roles ' in f' {line} ']
        self.assertEqual(1, len([line for line in removals if '--rolename query-groups' in line]), removals)
        self.assertIn('removed realm-management/query-groups', result.stdout)
        self.assertIn('holds exactly realm-management/manage-users and realm-management/view-users', result.stdout)

    def test_givenServiceAccountRolesCannotBeListed_whenConfigured_thenStopsWithoutClaimingTheRoles(self):
        # When
        result = self.configure(FAKE_SERVICE_ROLES_FAIL='1')

        # Then
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn('holds exactly', result.stdout)
        self.assertFalse([line for line in self.role_changes() if 'add-roles' in line], 'no role was granted')

    # ==================== DEFAULT ROLES ====================

    def test_givenDefaultRolesWithOfflineAccess_whenConfigured_thenOfflineAccessRemoved(self):
        # When
        result = self.configure()

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue([line for line in self.role_changes()
                         if '--rname default-roles-hookrelay' in line and '--rolename offline_access' in line])
        self.assertIn('default-roles-hookrelay grants no offline_access', result.stdout)

    def test_givenDefaultRolesCannotBeListed_whenConfigured_thenStopsWithoutClaimingNoOfflineAccess(self):
        # When
        result = self.configure(FAKE_DEFAULT_ROLES_FAIL='1')

        # Then
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn('grants no offline_access', result.stdout)
        self.assertNotIn('realm hookrelay configured', result.stdout)


if __name__ == '__main__':
    unittest.main()
