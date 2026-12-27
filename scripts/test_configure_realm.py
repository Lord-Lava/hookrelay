"""Tests of deploy/keycloak/bin/configure-realm.sh against a fake `docker compose` (PR #48 review,
comment 23): a failing kcadm.sh call must stop the script, never be read as "no roles"; and the
realm's SMTP settings for Resend (AUTH_PLAN Q-A03, D-A19 to D-A26): only the relay and port the script
pins (smtp.resend.com, 465 implicit TLS), authentication always on, the
password as the vault reference ${vault.smtp-password} and only with the vault file mounted, the
sender's display name from the realm template, "Forgot password" only with SMTP, and no SMTP on an
image that still trusts eMudhra.

HOOKRELAY_COMPOSE names the fake, which plays kcadm.sh inside the keycloak container: it signs in,
finds the three clients, accepts updates, lists roles from FAKE_* variables and records every role
change in a log. A realm update's document is recorded as sent, except that a literal SMTP password
would be replaced by whether one was sent (the script sends only the vault reference
${vault.smtp-password}), so no test reads or asserts a secret value. The live smoke of
scripts/verify-compose-prod.py runs the script against Keycloak.
"""
import json
import os
import re
import secrets
import subprocess
import tempfile
import unittest
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
SENDER_NAME = json.loads((REPOSITORY / 'brand' / 'brand.json').read_text())['senders']['fromName']
SCRIPT = REPOSITORY / 'deploy' / 'keycloak' / 'bin' / 'configure-realm.sh'

FAKE_COMPOSE = """#!/usr/bin/env bash
# fake: docker compose ... exec -T [-e NAME] keycloak <command...>
log=${FAKE_LOG:?}
while [ $# -gt 0 ] && [ "$1" != keycloak ]; do shift; done
shift
case "$1" in
rm) exit 0 ;;
test)
  [ "$*" = "test -s /run/secrets/keycloak-vault/hookrelay_smtp-password" ] || { echo "fake compose: unexpected $*" >&2; exit 97; }
  [ "${FAKE_VAULT_MISSING:-}" = 1 ] && exit 1
  exit 0 ;;
keytool)
  [ "${FAKE_KEYTOOL_FAIL:-}" = 1 ] && { echo "keytool error" >&2; exit 1; }
  printf '%b' "${FAKE_TRUSTSTORE:-Alias name: amazonrootca1\\nEntry type: trustedCertEntry\\nOwner: CN=Amazon Root CA 1, O=Amazon, C=US\\nIssuer: CN=Amazon Root CA 1, O=Amazon, C=US\\n}"
  exit 0 ;;
/opt/keycloak/bin/kcadm.sh) shift ;;
*) echo "fake compose: unexpected $*" >&2; exit 99 ;;
esac
command=$1
case " $* " in
*" config credentials "*) exit 0 ;;
*" get clients "*) echo "0f0e0d0c-0b0a-4909-8807-060504030201" ;;
*" update realms/master "*) echo "$*" >>"${FAKE_ACTION_LOG:?}.master"; [ "${FAKE_MASTER_FAIL:-}" = 1 ] && exit 1; exit 0 ;;
*" update realms/hookrelay "*)
  python3 -c '
import json, sys
document = json.load(sys.stdin)
server = document.get("smtpServer") or {}
if "password" in server and not server["password"].startswith("${vault."):
    server["password"] = bool(server["password"])  # a literal password would be a secret: never recorded
print(json.dumps(document, sort_keys=True))' >>"${FAKE_REALM_LOG:?}" ;;
*" update authentication/required-actions/"*) echo "$*" >>"${FAKE_ACTION_LOG:?}"; [ "${FAKE_ACTION_FAIL:-}" = 1 ] && exit 1; exit 0 ;;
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
        self.secrets_dir = secrets_dir
        self.log = self.work / 'role-changes.log'
        self.log.write_text('')
        self.realm_log = self.work / 'realm-updates.log'
        self.realm_log.write_text('')
        self.action_log = self.work / 'required-action-updates.log'
        self.action_log.write_text('')
        self.environment = dict(os.environ, HOOKRELAY_ENV_FILE=str(self.env_file), HOOKRELAY_COMPOSE=str(fake),
                                FAKE_LOG=str(self.log), FAKE_REALM_LOG=str(self.realm_log),
                                FAKE_ACTION_LOG=str(self.action_log))

    def tearDown(self):
        subprocess.run(['rm', '-rf', str(self.work)], check=True)

    def configure(self, **fake):
        return subprocess.run(['bash', str(SCRIPT), '--admin-user', 'tmp-admin'], input='synthetic-password\n',
                              capture_output=True, text=True, timeout=60, check=False,
                              env=dict(self.environment, **fake))

    def role_changes(self):
        return self.log.read_text().splitlines()

    def realm_updates(self):
        return [json.loads(line) for line in self.realm_log.read_text().splitlines()]

    def smtp_settings(self, with_password=True, **values):
        """Resend's documented relay settings (https://resend.com/docs/send-with-smtp) for staging."""
        settings = {'KEYCLOAK_SMTP_ENABLED': 'true', 'KEYCLOAK_SMTP_HOST': 'smtp.resend.com',
                    'KEYCLOAK_SMTP_PORT': '465', 'KEYCLOAK_SMTP_FROM': 'no-reply@notify.staging.hook-relay.dev',
                    'KEYCLOAK_SMTP_USER': 'resend', **values}
        self.env_file.write_text(f'HOOKRELAY_SECRETS_DIR={self.secrets_dir}\n'
                                 + ''.join(f'{key}={value}\n' for key, value in settings.items()))
        if with_password:
            (self.secrets_dir / 'keycloak-smtp-password').write_text('re_' + secrets.token_urlsafe(24) + '\n')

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

    # ==================== EMAIL RESEND COOLDOWN ====================

    def test_givenAnyRealm_whenConfigured_thenVerifyAndUpdateEmailCooldownIs120Seconds(self):
        for smtp in (False, True):
            with self.subTest(smtp=smtp):
                # Given: SMTP off (setUp's environment) and on
                self.action_log.write_text('')
                if smtp:
                    self.smtp_settings()

                # When
                result = self.configure()

                # Then: one merge-update of each action's config (Keycloak 26.8.2 emailResendCooldownSeconds)
                self.assertEqual(0, result.returncode, result.stderr)
                updates = self.action_log.read_text().splitlines()
                self.assertEqual(2, len(updates), updates)
                for alias, line in zip(('VERIFY_EMAIL', 'UPDATE_EMAIL'), updates):
                    self.assertIn(f'update authentication/required-actions/{alias}/config -r hookrelay', line)
                    self.assertIn('-s config.emailResendCooldownSeconds=120', line)
                self.assertIn('resend no sooner than 120 s', result.stdout)

    def test_givenTheCooldownCannotBeSet_whenConfigured_thenStopsWithoutClaimingTheRealmIsConfigured(self):
        # When
        result = self.configure(FAKE_ACTION_FAIL='1')

        # Then
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn('resend no sooner than', result.stdout)
        self.assertNotIn('realm hookrelay configured', result.stdout)
        self.assertEqual([], self.realm_updates(), 'the SMTP step is not reached')

    # ==================== ADMIN CONSOLE (REALM MASTER) ====================

    def test_givenTheSshTunnelsAddress_whenConfigured_thenOnlyRealmMasterGetsItAsFrontendUrl(self):
        # Given: the address the console is served under
        compose = (REPOSITORY / 'deploy' / 'compose.prod.yml').read_text()
        [admin_url] = re.findall(r'^ +KC_HOSTNAME_ADMIN: (\S+)$', compose, re.M)

        # When
        result = self.configure()

        # Then: one merge-update of realm master's attribute, and none of realm hookrelay's
        self.assertEqual(0, result.returncode, result.stderr)
        [update] = (self.work / 'required-action-updates.log.master').read_text().splitlines()
        self.assertIn(f'update realms/master -s attributes.frontendUrl={admin_url} --config', update)
        self.assertNotIn('attributes', json.dumps(self.realm_updates()))
        self.assertIn('realm master: frontend URL http://localhost:8081', result.stdout)

    def test_givenTheFrontendUrlEndsTheSession_whenConfigured_thenItIsTheLastKcadmCall(self):
        # Given: Keycloak answers 401 to this session once realm master's issuer has changed
        script = SCRIPT.read_text()

        # When
        after = script.split('kcadm update realms/master ', 1)[1]

        # Then
        self.assertNotIn('kcadm ', after.replace('kcadm.config', ''))

    def test_givenTheFrontendUrlCannotBeSet_whenConfigured_thenStopsWithoutClaimingIt(self):
        # When
        result = self.configure(FAKE_MASTER_FAIL='1')

        # Then
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn('realm master: frontend URL', result.stdout)
        self.assertNotIn('realm hookrelay configured', result.stdout)

    # ==================== SMTP (RESEND) ====================

    def test_givenSmtpOff_whenConfigured_thenSmtpClearedAndForgotPasswordOff(self):
        # Given: the environment of setUp, KEYCLOAK_SMTP_ENABLED=false

        # When
        result = self.configure()

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([{'resetPasswordAllowed': False, 'smtpServer': {}}], self.realm_updates())
        self.assertIn('forgot password off', result.stdout)

    def test_givenResend_whenConfigured_thenImplicitTlsOn465AndThePasswordFromTheVault(self):
        # Given
        self.smtp_settings()

        # When
        result = self.configure()

        # Then: the realm holds the vault reference, never the key (decision D-A22)
        self.assertEqual(0, result.returncode, result.stderr)
        [update] = self.realm_updates()
        self.assertTrue(update['resetPasswordAllowed'])
        self.assertEqual({'host': 'smtp.resend.com', 'port': '465', 'ssl': 'true', 'starttls': 'false',
                          'auth': 'true', 'user': 'resend', 'password': '${vault.smtp-password}',
                          'from': 'no-reply@notify.staging.hook-relay.dev', 'fromDisplayName': SENDER_NAME},
                         update['smtpServer'])
        self.assertIn('smtp.resend.com:465, implicit TLS', result.stdout)
        self.assertIn('forgot password on', result.stdout)
        self.assertIn('trusts no eMudhra root', result.stdout)

    def test_givenRegistrySenderName_whenSmtpConfigured_thenItIsTheFromDisplayName(self):
        # Given: a registry whose sender name differs from the realm's display name
        self.smtp_settings()
        brand = json.loads((REPOSITORY / 'brand' / 'brand.json').read_text())
        brand['senders']['fromName'] = 'Sentinel Sender'
        brand_file = self.work / 'brand.json'
        brand_file.write_text(json.dumps(brand))

        # When
        result = self.configure(HOOKRELAY_BRAND_FILE=str(brand_file))

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        [update] = self.realm_updates()
        self.assertEqual('Sentinel Sender', update['smtpServer']['fromDisplayName'])

    def test_givenInvalidRegistry_whenSmtpConfigured_thenRefusedWithoutWritingSmtp(self):
        # Given
        self.smtp_settings()
        brand_file = self.work / 'brand.json'
        brand_file.write_text('{"productName": "x"}')

        # When
        result = self.configure(HOOKRELAY_BRAND_FILE=str(brand_file))

        # Then
        self.assertNotEqual(0, result.returncode)
        self.assertEqual([], self.realm_updates())

    def test_givenTheVaultFileIsNotMounted_whenConfigured_thenRefusedWithoutWritingSmtp(self):
        # Given: Keycloak started without deploy/compose.smtp.yml (no vault file)
        self.smtp_settings()

        # When
        result = self.configure(FAKE_VAULT_MISSING='1')

        # Then
        self.assertNotEqual(0, result.returncode)
        self.assertIn('hookrelay_smtp-password', result.stderr)
        self.assertEqual([], self.realm_updates())

    def test_givenReplyTo_whenConfigured_thenRealmSendsReplyTo(self):
        # Given
        self.smtp_settings(KEYCLOAK_SMTP_REPLY_TO='support@hook-relay.dev')

        # When
        result = self.configure()

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        [update] = self.realm_updates()
        self.assertEqual('support@hook-relay.dev', update['smtpServer']['replyTo'])

    def test_givenInvalidSmtpSettings_whenConfigured_thenRefusedWithoutWritingSmtp(self):
        cases = {
            'port 587 (the host policy allows 465 only)': ({'KEYCLOAK_SMTP_PORT': '587'}, 'KEYCLOAK_SMTP_PORT must be 465'),
            'port 2465': ({'KEYCLOAK_SMTP_PORT': '2465'}, 'KEYCLOAK_SMTP_PORT must be 465'),
            'port 25': ({'KEYCLOAK_SMTP_PORT': '25'}, 'KEYCLOAK_SMTP_PORT must be 465'),
            'another relay': ({'KEYCLOAK_SMTP_HOST': 'smtp.example.org'}, 'KEYCLOAK_SMTP_HOST must be smtp.resend.com'),
            'a look-alike relay': ({'KEYCLOAK_SMTP_HOST': 'smtp.resend.com.example.org'}, 'KEYCLOAK_SMTP_HOST must be smtp.resend.com'),
            'placeholder sender': ({'KEYCLOAK_SMTP_FROM': 'no-reply@notify.example.com'}, 'placeholder'),
            'sender without domain': ({'KEYCLOAK_SMTP_FROM': 'no-reply'}, 'KEYCLOAK_SMTP_FROM'),
            'placeholder reply-to': ({'KEYCLOAK_SMTP_REPLY_TO': 'support@example.org'}, 'placeholder'),
            'host with a scheme': ({'KEYCLOAK_SMTP_HOST': 'smtps://smtp.resend.com'}, 'KEYCLOAK_SMTP_HOST must be smtp.resend.com'),
            'no user': ({'KEYCLOAK_SMTP_USER': ''}, 'KEYCLOAK_SMTP_USER'),
        }
        for label, (values, message) in cases.items():
            with self.subTest(label):
                # Given
                self.realm_log.write_text('')
                self.smtp_settings(**values)

                # When
                result = self.configure()

                # Then
                self.assertNotEqual(0, result.returncode)
                self.assertIn(message, result.stderr)
                self.assertEqual([], self.realm_updates())

    def test_givenRunningImageStillTrustsEmudhra_whenConfigured_thenRefusedWithoutWritingSmtp(self):
        cases = {
            'an eMudhra root': ({'FAKE_TRUSTSTORE': 'Entry type: trustedCertEntry\\nOwner: CN=emSign Root CA - G1, '
                                                    'O=eMudhra Technologies Limited, OU=emSign PKI, C=IN\\n'}, 'still trusts eMudhra'),
            'the listing fails': ({'FAKE_KEYTOOL_FAIL': '1'}, 'cannot list the Java trust store'),
            'an empty listing': ({'FAKE_TRUSTSTORE': 'Keystore type: JKS\\n'}, 'lists no certificate'),
        }
        for label, (fake, message) in cases.items():
            with self.subTest(label):
                # Given
                self.realm_log.write_text('')
                self.smtp_settings()

                # When
                result = self.configure(**fake)

                # Then
                self.assertNotEqual(0, result.returncode)
                self.assertIn(message, result.stderr)
                self.assertEqual([], self.realm_updates())

    def test_givenSmtpOnWithoutPasswordFile_whenConfigured_thenRefused(self):
        # Given
        self.smtp_settings(with_password=False)

        # When
        result = self.configure()

        # Then
        self.assertNotEqual(0, result.returncode)
        self.assertIn('keycloak-smtp-password is missing', result.stderr)
        self.assertEqual([], self.realm_updates())


if __name__ == '__main__':
    unittest.main()
