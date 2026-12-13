"""Unit tests for deploy/bin/render-secrets.sh (remediation step R8.4, docs/secrets.md).

The file provider runs for real through subprocess in temporary directories; the SOPS provider runs
against a stub `sops` on PATH that records how it was called and prints a decrypted store, so the
tests need neither sops nor age. Every secret value below is generated per test and asserted never
to appear on stdout or stderr."""
import base64
import os
import re
import secrets
import stat
import subprocess
import tempfile
import unittest
import uuid
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
SCRIPT = REPOSITORY / 'deploy' / 'bin' / 'render-secrets.sh'
COMPOSE_FILE = REPOSITORY / 'deploy' / 'compose.prod.yml'
KEYRING = 'hookrelay.signing.decryption-keys'
REQUIRED = ('hookrelay.signing.encryption-key', 'spring.datasource.password',
            'spring.rabbitmq.password', 'postgres-superuser-password',
            'pgbackrest-repo1-azure-key', 'pgbackrest-repo1-cipher-pass',
            'keycloak-db-password', 'keycloak-dashboard-client-secret',
            'hookrelay.console.keycloak-admin.client-secret', 'grafana-admin-password')
# The names the backend binds through the prod profile's configuration tree (application-prod.yml).
SPRING_PROPERTIES = ('hookrelay.signing.encryption-key', 'spring.datasource.password',
                     'spring.rabbitmq.password')
SAS_TOKEN = ('si=hookrelay-backups-2026q4&sv=2025-11-05&sr=c&sig='
             'c3ludGhldGljLXNpZ25hdHVyZS1ub3QtYS1yZWFsLXRva2Vu%3D')


def key():
    return base64.b64encode(secrets.token_bytes(32)).decode('ascii')


def alphanumeric(length=40):
    alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789'
    return ''.join(secrets.choice(alphabet) for _ in range(length))


def client_secret():
    return base64.urlsafe_b64encode(secrets.token_bytes(32)).rstrip(b'=').decode('ascii')


def resend_key():
    """A synthetic Resend API key of the documented shape (re_ and letters, digits, underscores)."""
    return 're_' + secrets.token_hex(8) + '_' + secrets.token_hex(12)


def store_values(**overrides):
    """A complete synthetic store: name -> value (None removes a name)."""
    values = {
        'hookrelay.signing.encryption-key': key(),
        f'{KEYRING}.v1': key(),
        'spring.datasource.password': secrets.token_hex(32),
        'spring.rabbitmq.password': secrets.token_hex(32),
        'postgres-superuser-password': secrets.token_hex(32),
        'pgbackrest-repo1-azure-key': SAS_TOKEN,
        'pgbackrest-repo1-cipher-pass': secrets.token_urlsafe(48),
        'keycloak-db-password': alphanumeric(),
        'keycloak-dashboard-client-secret': client_secret(),
        'hookrelay.console.keycloak-admin.client-secret': client_secret(),
        # Monitoring (ADR-040).
        'grafana-admin-password': secrets.token_hex(32),
    }
    values.update(overrides)
    return {name: value for name, value in values.items() if value is not None}


def ping_url():
    """A synthetic Healthchecks.io-shaped ping URL (a secret UUID in the path); never a real check."""
    return 'https://hc-ping.example.test/' + str(uuid.uuid4())


def write_source(directory, values, directory_mode=0o700, file_mode=0o600):
    directory.mkdir(mode=0o700)
    for name, value in values.items():
        path = directory / name
        path.write_text(value)
        path.chmod(file_mode)
    directory.chmod(directory_mode)
    return directory


def render(arguments, environment=None, trace=False):
    command = ['bash'] + (['-x'] if trace else []) + [str(SCRIPT)] + arguments
    return subprocess.run(command, capture_output=True, text=True, timeout=60, check=False,
                          env=environment or dict(os.environ))


def mode(path):
    return stat.S_IMODE(os.lstat(path).st_mode)


def relative_files(target):
    return sorted(str(path.relative_to(target)) for path in target.rglob('*') if path.is_file())


def compose_secret_names():
    """The top-level secrets of deploy/compose.prod.yml (as scripts/verify-compose-prod.py reads them)."""
    text = COMPOSE_FILE.read_text(encoding='utf-8')
    block = text.split('\nsecrets:\n', 1)[1].split('\nvolumes:\n', 1)[0]
    return sorted(re.findall(r'^  ([A-Za-z0-9._-]+):\s*$', block, re.MULTILINE))


class RenderSecretsFileProviderTest(unittest.TestCase):

    def setUp(self):
        self.work = Path(tempfile.mkdtemp(prefix='render-secrets-test-')).resolve()
        self.work.chmod(0o700)
        self.target = self.work / 'secrets'

    def tearDown(self):
        for path in [self.work, *self.work.rglob('*')]:
            if path.is_dir() and not path.is_symlink():
                path.chmod(0o700)
        subprocess.run(['rm', '-rf', str(self.work)], check=True)

    def render_file_provider(self, values, trace=False, **source_modes):
        source = write_source(self.work / f'source-{secrets.token_hex(4)}', values, **source_modes)
        return render(['--provider', 'file', '--source', str(source), '--target', str(self.target)],
                      trace=trace)

    def assertNoValuePrinted(self, result, values):
        printed = result.stdout + result.stderr
        for name, value in values.items():
            self.assertNotIn(value, printed, f'the value of {name} was printed')

    # ==================== SCRIPT CONTRACT ====================

    def test_givenScript_whenRead_thenStrictModeAndNoTracing(self):
        # Given
        text = SCRIPT.read_text(encoding='utf-8')

        # When
        lines = text.splitlines()

        # Then
        self.assertIn('set -euo pipefail', lines)
        self.assertIn('set +o xtrace', lines)
        self.assertTrue(os.access(SCRIPT, os.X_OK), 'render-secrets.sh is not executable')

    # ==================== SUCCESSFUL RENDER ====================

    def test_givenCompleteFileProvider_whenRendered_thenTargetFilesAreMode0444InPrivateDirectory(self):
        # Given
        values = store_values()

        # When
        result = self.render_file_provider(values)

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(0o700, mode(self.target))
        self.assertEqual(0o555, mode(self.target / KEYRING))
        for name in relative_files(self.target):
            with self.subTest(file=name):
                self.assertEqual(0o444, mode(self.target / name))
                self.assertEqual(os.getuid(), os.lstat(self.target / name).st_uid)
        self.assertNoValuePrinted(result, values)
        self.assertEqual([], [path.name for path in self.work.iterdir() if path.name.startswith('.')],
                         'the private work directory was not removed')

    def test_givenRenderedTarget_whenListed_thenFileNamesMatchPropertyNames(self):
        # Given
        values = store_values(**{f'{KEYRING}.v0_legacy': key(),
                                 'alertmanager-smtp-password': 'smtp-' + secrets.token_hex(16),
                                 'alertmanager-heartbeat-url': ping_url()})

        # When
        result = self.render_file_provider(values)

        # Then: Spring Boot's configuration tree names a property by the relative path with the
        # separators turned into dots, so each rendered file is exactly the property it sets
        self.assertEqual(0, result.returncode, result.stderr)
        properties = {name.replace('/', '.') for name in relative_files(self.target)}
        expected = set(SPRING_PROPERTIES) | {f'{KEYRING}.v1', f'{KEYRING}.v0_legacy',
                                             'postgres-superuser-password',
                                             'rabbitmq-application-password.conf',
                                             'pgbackrest-repo1-azure-key',
                                             'pgbackrest-repo1-cipher-pass', 'keycloak.conf',
                                             'keycloak-db-password', 'keycloak-dashboard-client-secret',
                                             'hookrelay.console.keycloak-admin.client-secret',
                                             'grafana-admin-password', 'alertmanager-smtp-password',
                                             'alertmanager-heartbeat-url', 'alertmanager-heartbeat-fail-url'}
        self.assertEqual(expected, properties)
        # and the top level is exactly the secrets block of the beta Compose file
        self.assertEqual(compose_secret_names(), sorted(path.name for path in self.target.iterdir()))

    def test_givenRetiredVersionOfEveryAllowedShape_whenRendered_thenKeyringFileNamedAsWritten(self):
        for version in ('v1', 'V2', 'Prod-2026', 'v0_legacy', '1', 'a' + 'b' * 31):
            with self.subTest(version=version):
                # Given
                values = store_values(**{f'{KEYRING}.v1': None, f'{KEYRING}.{version}': key()})

                # When
                result = self.render_file_provider(values)

                # Then: the configuration tree binds each of these names as written
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual([version], [path.name for path in (self.target / KEYRING).iterdir()])
                self.assertEqual(values[f'{KEYRING}.{version}'], (self.target / KEYRING / version).read_text())

    def test_givenValuesWithTrailingNewline_whenRendered_thenFilesHoldTheValueOnly(self):
        # Given: as `openssl rand -base64 32 > file` writes it
        values = store_values()
        with_newlines = {name: value + '\n' for name, value in values.items()}

        # When
        result = self.render_file_provider(with_newlines)

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(values['hookrelay.signing.encryption-key'],
                         (self.target / 'hookrelay.signing.encryption-key').read_text())
        self.assertEqual(values[f'{KEYRING}.v1'], (self.target / KEYRING / 'v1').read_text())

    def test_givenRabbitPassword_whenRendered_thenBrokerConfigurationIsDerived(self):
        # Given
        values = store_values()

        # When
        result = self.render_file_provider(values)

        # Then: the line deploy/bin/deploy.sh checks and RabbitMQ's conf.d reads
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(f'default_pass = {values["spring.rabbitmq.password"]}\n',
                         (self.target / 'rabbitmq-application-password.conf').read_text())

    def test_givenKeycloakDbPassword_whenRendered_thenKeycloakConfIsDerived(self):
        # Given
        values = store_values()

        # When
        result = self.render_file_provider(values)

        # Then: Keycloak's --config-file holds exactly one option; PostgreSQL reads the bare value
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(f'db-password={values["keycloak-db-password"]}\n', (self.target / 'keycloak.conf').read_text())
        self.assertEqual(values['keycloak-db-password'], (self.target / 'keycloak-db-password').read_text())
        self.assertNoValuePrinted(result, values)

    def test_givenKeycloakSecretsOfTheWrongShape_whenRendered_thenRefused(self):
        cases = (
            ('SmallRye expression', {'keycloak-db-password': '${env:HOME}' + alphanumeric(32)}, 'letters or digits'),
            ('backslash', {'keycloak-db-password': alphanumeric(32) + '\\n'}, 'letters or digits'),
            ('base64 alphabet', {'keycloak-db-password': alphanumeric(32) + '+/='}, 'letters or digits'),
            ('short', {'keycloak-db-password': alphanumeric(31)}, 'letters or digits'),
            ('same as the application password', {'keycloak-db-password': 'b' * 64, 'spring.datasource.password': 'b' * 64},
             'must differ'),
            ('client secret with padding', {'keycloak-dashboard-client-secret': client_secret() + '='}, 'base64url'),
            ('short client secret', {'hookrelay.console.keycloak-admin.client-secret': client_secret()[:40]}, 'base64url'),
            ('identical client secrets', {'keycloak-dashboard-client-secret': 'c' * 43,
                                          'hookrelay.console.keycloak-admin.client-secret': 'c' * 43}, 'must differ'),
            ('keycloak.conf in the store', {'keycloak.conf': 'db-password=x'}, 'is derived from keycloak-db-password'),
        )
        for label, overrides, message in cases:
            with self.subTest(label):
                # Given
                values = store_values(**overrides)

                # When
                result = self.render_file_provider(values)

                # Then
                self.assertEqual(1, result.returncode, result.stdout)
                self.assertIn(message, result.stderr)
                self.assertNoValuePrinted(result, {name: value for name, value in values.items() if len(value) >= 8})
                self.assertFalse(self.target.exists())

    def test_givenOptionalSmtpPassword_whenRendered_thenRenderedOnlyWhenInTheStore(self):
        for present in (False, True):
            with self.subTest(present=present):
                # Given
                values = store_values(**({'keycloak-smtp-password': 'smtp-' + secrets.token_hex(16)} if present else {}))

                # When
                result = self.render_file_provider(values)

                # Then: configure-realm.sh reads it with KEYCLOAK_SMTP_ENABLED=true; no service mounts it
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(present, (self.target / 'keycloak-smtp-password').exists())
                self.assertNoValuePrinted(result, values)

    def test_givenOptionalResendApiKey_whenRendered_thenRenderedOnlyWhenInTheStore(self):
        for present in (False, True):
            with self.subTest(present=present):
                # Given: the backend's Resend key (docs/EMAIL_PLAN.md Section 12.1), synthetic
                values = store_values(**({'resend-api-key': resend_key()} if present else {}))

                # When
                result = self.render_file_provider(values)

                # Then: deploy/compose.email.yml mounts it into the backend with HOOKRELAY_EMAIL_ENABLED=true
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(present, (self.target / 'resend-api-key').exists())
                if present:
                    self.assertEqual(0o444, mode(self.target / 'resend-api-key'))
                    self.assertIn('rendered resend-api-key', result.stdout)
                self.assertNoValuePrinted(result, values)

    def test_givenResendApiKeyOfTheWrongShape_whenRendered_thenRefused(self):
        shared = resend_key()
        cases = (
            ('no re_ prefix', {'resend-api-key': secrets.token_hex(20)}, 'must be a Resend API key'),
            ('short', {'resend-api-key': 're_' + 'a' * 19}, 'must be a Resend API key'),
            ('dash', {'resend-api-key': 're_' + secrets.token_hex(10) + '-x'}, 'must be a Resend API key'),
            ('two lines', {'resend-api-key': resend_key() + '\n' + resend_key()}, 'one non-empty line'),
            ('Keycloak SMTP password reused', {'resend-api-key': shared, 'keycloak-smtp-password': shared},
             'must differ from keycloak-smtp-password'),
            ("Alertmanager's SMTP password reused", {'resend-api-key': shared, 'alertmanager-smtp-password': shared},
             'must differ from alertmanager-smtp-password'),
        )
        for label, overrides, message in cases:
            with self.subTest(label):
                # Given
                values = store_values(**overrides)

                # When
                result = self.render_file_provider(values)

                # Then
                self.assertEqual(1, result.returncode, result.stdout)
                self.assertIn(message, result.stderr)
                self.assertNoValuePrinted(result, {name: value for name, value in values.items() if len(value) >= 8})
                self.assertFalse(self.target.exists())

    # ==================== MONITORING SECRETS (ADR-040) ====================

    def test_givenOptionalAlertSmtpPassword_whenRendered_thenRenderedOnlyWhenInTheStore(self):
        for present in (False, True):
            with self.subTest(present=present):
                # Given: the staging host's private receivers need none; deploy.sh requires it for email
                values = store_values(**({'alertmanager-smtp-password': 'smtp-' + secrets.token_hex(16)} if present else {}))

                # When
                result = self.render_file_provider(values)

                # Then
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(present, (self.target / 'alertmanager-smtp-password').exists())
                self.assertTrue((self.target / 'grafana-admin-password').exists())
                self.assertNoValuePrinted(result, values)

    def test_givenOptionalHeartbeatUrl_whenRendered_thenRenderedOnlyWhenInTheStore(self):
        for present in (False, True):
            with self.subTest(present=present):
                # Given: the staging host's private receivers need none; deploy.sh requires it for email
                values = store_values(**({'alertmanager-heartbeat-url': ping_url()} if present else {}))

                # When
                result = self.render_file_provider(values)

                # Then: its derived /fail URL with it, and neither without it
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(present, (self.target / 'alertmanager-heartbeat-url').exists())
                self.assertEqual(present, (self.target / 'alertmanager-heartbeat-fail-url').exists())
                self.assertNoValuePrinted(result, values)

    def test_givenHeartbeatUrl_whenRendered_thenTheFailSignalUrlIsDerivedWithoutPrintingIt(self):
        for label, suffix in (('without a newline', ''), ('with a trailing newline', '\n')):
            with self.subTest(label):
                # Given: decision 47, no new store secret
                url = ping_url()
                values = store_values(**{'alertmanager-heartbeat-url': url + suffix})

                # When
                result = self.render_file_provider(values)

                # Then: Healthchecks.io's failure signal of the same check, the ping URL with /fail, 0444
                self.assertEqual(0, result.returncode, result.stderr)
                derived = self.target / 'alertmanager-heartbeat-fail-url'
                self.assertEqual(url + '/fail', derived.read_text())
                self.assertEqual(url, (self.target / 'alertmanager-heartbeat-url').read_text())
                self.assertEqual(0o444, mode(derived))
                self.assertIn('rendered alertmanager-heartbeat-fail-url', result.stdout)
                self.assertNotIn(url.rsplit('/', 1)[-1], result.stdout + result.stderr)

    def test_givenPreviousRenderWithAHeartbeatUrl_whenRenderedWithoutIt_thenTheFailSignalUrlIsRemoved(self):
        # Given: a host that pinged, and then a store without the ping URL
        self.assertEqual(0, self.render_file_provider(store_values(**{'alertmanager-heartbeat-url': ping_url()})).returncode)
        self.assertTrue((self.target / 'alertmanager-heartbeat-fail-url').exists())

        # When
        result = self.render_file_provider(store_values())

        # Then: stale derived files go with the name they come from
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse((self.target / 'alertmanager-heartbeat-url').exists())
        self.assertFalse((self.target / 'alertmanager-heartbeat-fail-url').exists())

    def test_givenFailSignalUrlInTheStore_whenRendered_thenRefusedAsDerivedWithoutPrintingIt(self):
        # Given: the derived name copied into the store by hand
        url = ping_url()
        values = store_values(**{'alertmanager-heartbeat-url': url, 'alertmanager-heartbeat-fail-url': url + '/fail'})

        # When
        result = self.render_file_provider(values)

        # Then
        self.assertEqual(1, result.returncode, result.stdout)
        self.assertIn('alertmanager-heartbeat-fail-url is derived from alertmanager-heartbeat-url; remove it from the store',
                      result.stderr)
        self.assertNotIn(url.rsplit('/', 1)[-1], result.stdout + result.stderr)
        self.assertFalse(self.target.exists())

    def test_givenHeartbeatSignalUrlInsteadOfThePingUrl_whenRendered_thenRefusedWithoutPrintingIt(self):
        uuid_path = str(uuid.uuid4())
        cases = {
            'the failure signal': f'https://hc-ping.example.test/{uuid_path}/fail',
            'the start signal': f'https://hc-ping.example.test/{uuid_path}/start',
            'the log signal': f'https://hc-ping.example.test/{uuid_path}/log',
            'an exit status': f'https://hc-ping.example.test/{uuid_path}/0',
            'a trailing slash': f'https://hc-ping.example.test/{uuid_path}/',
        }
        for label, value in cases.items():
            with self.subTest(label):
                # Given: /fail appended to any of these is not the check's failure signal
                values = store_values(**{'alertmanager-heartbeat-url': value})

                # When
                result = self.render_file_provider(values)

                # Then
                self.assertEqual(1, result.returncode, result.stdout)
                self.assertIn("alertmanager-heartbeat-url must be the check's ping URL itself", result.stderr)
                self.assertNotIn(uuid_path, result.stdout + result.stderr)
                self.assertFalse(self.target.exists())

    def test_givenSlugPingUrl_whenRendered_thenAcceptedAndItsFailSignalDerived(self):
        # Given: Healthchecks.io's slug form, https://hc-ping.com/<ping key>/<slug>
        url = 'https://hc-ping.example.test/' + secrets.token_urlsafe(16).replace('_', '-') + '/hookrelay-beta'
        values = store_values(**{'alertmanager-heartbeat-url': url})

        # When
        result = self.render_file_provider(values)

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(url + '/fail', (self.target / 'alertmanager-heartbeat-fail-url').read_text())

    def test_givenHeartbeatUrlOfTheWrongShape_whenRendered_thenRefusedWithoutPrintingIt(self):
        uuid_path = str(uuid.uuid4())
        cases = {
            'plain HTTP': f'http://hc-ping.example.test/{uuid_path}',
            'another port': f'https://hc-ping.example.test:8443/{uuid_path}',
            'credentials': f'https://user:pass@hc-ping.example.test/{uuid_path}',
            'a query': f'https://hc-ping.example.test/{uuid_path}?create=1',
            'a template': 'https://hc-ping.example.test/{{ .GroupLabels }}',
            'no path': 'https://hc-ping.example.test/',
            'two lines': f'https://hc-ping.example.test/{uuid_path}\nhttps://hc-ping.example.test/{uuid_path}',
            'upper-case host': f'https://HC-PING.example.test/{uuid_path}',
        }
        for label, value in cases.items():
            with self.subTest(label):
                # Given
                values = store_values(**{'alertmanager-heartbeat-url': value})

                # When
                result = self.render_file_provider(values)

                # Then
                self.assertEqual(1, result.returncode, result.stdout)
                self.assertIn('alertmanager-heartbeat-url must be one', result.stderr)  # a URL, or one line
                self.assertNotIn(uuid_path, result.stdout + result.stderr)
                self.assertFalse(self.target.exists())

    def test_givenMonitoringSecretsOfTheWrongShape_whenRendered_thenRefused(self):
        shared = secrets.token_hex(32)
        cases = (
            ('no Grafana password', {'grafana-admin-password': None}, 'required secret grafana-admin-password is missing'),
            ('short Grafana password', {'grafana-admin-password': alphanumeric(31)}, 'letters or digits'),
            ('Grafana password with symbols', {'grafana-admin-password': alphanumeric(32) + '$'}, 'letters or digits'),
            ('Grafana password reused', {'grafana-admin-password': shared, 'spring.rabbitmq.password': shared},
             'grafana-admin-password must differ from spring.rabbitmq.password'),
            ('short SMTP password', {'alertmanager-smtp-password': 'short'}, 'one line of 8 or more printable'),
            # CodeRabbit 4897865840: a 64-character alphanumeric value passes both formats
            ('Grafana password reused as the Alertmanager SMTP password',
             {'grafana-admin-password': shared, 'alertmanager-smtp-password': shared},
             'grafana-admin-password must differ from alertmanager-smtp-password'),
            ('Grafana password reused as the Keycloak SMTP password',
             {'grafana-admin-password': shared, 'keycloak-smtp-password': shared},
             'grafana-admin-password must differ from keycloak-smtp-password'),
        )
        for label, overrides, message in cases:
            with self.subTest(label):
                # Given
                values = store_values(**overrides)

                # When
                result = self.render_file_provider(values)

                # Then
                self.assertEqual(1, result.returncode, result.stdout)
                self.assertIn(message, result.stderr)
                self.assertNoValuePrinted(result, {name: value for name, value in values.items() if len(value) >= 8})
                self.assertFalse(self.target.exists())

    def test_givenNoRetiredKey_whenRendered_thenKeyringDirectoryIsEmpty(self):
        # Given
        values = store_values(**{f'{KEYRING}.v1': None})

        # When
        result = self.render_file_provider(values)

        # Then: the Compose secret always exists; an empty directory binds no retired key
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([], list((self.target / KEYRING).iterdir()))

    def test_givenBackupCredentials_whenRendered_thenWrittenForStepR85(self):
        # Given
        values = store_values(**{'pgbackrest-repo1-azure-key': SAS_TOKEN,
                                 'pgbackrest-repo1-cipher-pass': secrets.token_urlsafe(48)})

        # When
        result = self.render_file_provider(values)

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(SAS_TOKEN, (self.target / 'pgbackrest-repo1-azure-key').read_text())
        self.assertNoValuePrinted(result, values)

    def test_givenStoreWithoutBackupCredentials_whenRendered_thenRefused(self):
        # Given: compose.prod.yml mounts both files, so the store must hold them (step R8.5)
        values = store_values(**{'pgbackrest-repo1-azure-key': None})

        # When
        result = self.render_file_provider(values)

        # Then
        self.assertNotEqual(0, result.returncode)
        self.assertIn('pgbackrest-repo1-azure-key', result.stderr)

    def test_givenPreviousRender_whenRenderedAgain_thenFilesReplacedAndStaleOnesRemoved(self):
        # Given
        self.assertEqual(0, self.render_file_provider(
            store_values(**{'pgbackrest-repo1-cipher-pass': secrets.token_urlsafe(48)})).returncode)
        rotated = store_values(**{f'{KEYRING}.v1': None, f'{KEYRING}.v2': key()})

        # When
        result = self.render_file_provider(rotated)

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['v2'], sorted(path.name for path in (self.target / KEYRING).iterdir()))
        self.assertEqual(rotated['hookrelay.signing.encryption-key'],
                         (self.target / 'hookrelay.signing.encryption-key').read_text())
        self.assertEqual([], [path.name for path in self.target.rglob('*.render-new')])
        self.assertEqual((0o700, 0o555), (mode(self.target), mode(self.target / KEYRING)))

    def test_givenPreviousRender_whenRenderedAgain_thenBothDirectoriesKeepTheirIdentity(self):
        # Given: Docker resolves a bind mount's source path when a container starts, so the
        # directories that compose.prod.yml mounts must never be replaced by new ones
        self.assertEqual(0, self.render_file_provider(store_values()).returncode)
        identity = (os.stat(self.target).st_ino, os.stat(self.target / KEYRING).st_ino)

        # When
        result = self.render_file_provider(store_values(**{f'{KEYRING}.v1': None}))

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(identity, (os.stat(self.target).st_ino, os.stat(self.target / KEYRING).st_ino))

    # ==================== REFUSALS ====================

    def test_givenMissingRequiredSecret_whenRendered_thenFailsWithoutPrintingValues(self):
        for missing in REQUIRED:
            with self.subTest(missing=missing):
                # Given
                values = store_values(**{missing: None})

                # When
                result = self.render_file_provider(values)

                # Then
                self.assertEqual(1, result.returncode)
                self.assertIn(f'required secret {missing} is missing', result.stderr)
                self.assertNoValuePrinted(result, values)
                self.assertFalse(self.target.exists())

    def test_givenLoosePermissionsOnSource_whenRendered_thenFails(self):
        for label, modes in (('directory readable by group', {'directory_mode': 0o750}),
                             ('directory readable by others', {'directory_mode': 0o705}),
                             ('file readable by group', {'file_mode': 0o640}),
                             ('file readable by others', {'file_mode': 0o604}),
                             ('file writable by others', {'file_mode': 0o602})):
            with self.subTest(label):
                # Given
                values = store_values()

                # When
                result = self.render_file_provider(values, **modes)

                # Then
                self.assertEqual(1, result.returncode)
                self.assertIn('loose permissions', result.stderr)
                self.assertNoValuePrinted(result, values)
                self.assertFalse(self.target.exists())

    def test_givenInvalidStore_whenRendered_thenRefusedWithoutPrintingValues(self):
        current = key()
        cases = (
            ('short key', {'hookrelay.signing.encryption-key': base64.b64encode(b'x' * 16).decode()},
             'must be standard base64 of 32 bytes'),
            ('URL-safe key', {'hookrelay.signing.encryption-key': key().replace('+', '-').replace('/', '_') + '-'},
             'must be standard base64 of 32 bytes'),
            ('retired key not 32 bytes', {f'{KEYRING}.v1': 'bm90LWEta2V5'}, 'must be standard base64 of 32 bytes'),
            ('retired version with a dot', {f'{KEYRING}.v1.old': key()}, 'the version must be'),
            # SigningPropertiesBindingTest: a configuration tree binds the file -v1 as version v1
            ('retired version starting with a dash', {f'{KEYRING}.-v1': key()}, 'start with a letter or digit'),
            ('retired version starting with an underscore', {f'{KEYRING}._v1': key()},
             'start with a letter or digit'),
            ('retired version longer than 32', {f'{KEYRING}.{"v" * 33}': key()}, 'the version must be'),
            ('retired key equal to the current one',
             {'hookrelay.signing.encryption-key': current, f'{KEYRING}.v1': current}, 'is the current master key'),
            ('short password', {'spring.rabbitmq.password': 'local_only_change_me'}, 'must be 32 or more letters'),
            ('two-line password', {'spring.datasource.password': secrets.token_hex(32) + '\n' + secrets.token_hex(32)},
             'must be one non-empty line'),
            ('empty password', {'spring.datasource.password': ''}, 'must be one non-empty line'),
            ('same database passwords', {'postgres-superuser-password': 'a' * 64, 'spring.datasource.password': 'a' * 64},
             'must differ'),
            ('key version as a file', {'hookrelay.signing.key-version': 'v2'}, 'SIGNING_KEY_VERSION'),
            ('broker configuration in the store', {'rabbitmq-application-password.conf': 'default_pass = x'},
             'is derived from spring.rabbitmq.password'),
            ('unknown name', {'spring.datasource.passwrd': secrets.token_hex(32)}, 'unknown name in the store'),
            ('account SAS', {'pgbackrest-repo1-azure-key': 'sv=2025-11-05&ss=b&srt=sco&sp=rwdl&se=2027-01-01&sig=x'},
             'container (sr=c)'),
            ('SAS without expiry or policy', {'pgbackrest-repo1-azure-key': 'sv=2025-11-05&sr=c&sp=rwdl&sig=x'},
             'needs an expiry'),
        )
        for label, overrides, message in cases:
            with self.subTest(label):
                # Given
                values = store_values(**overrides)

                # When
                result = self.render_file_provider(values)

                # Then
                self.assertEqual(1, result.returncode, result.stdout)
                self.assertIn(message, result.stderr)
                self.assertNoValuePrinted(result, {name: value for name, value in values.items() if len(value) >= 8})
                self.assertFalse(self.target.exists())

    def test_givenPreviousRender_whenRenderFails_thenPreviousFilesAreUnchanged(self):
        # Given
        first = store_values()
        self.assertEqual(0, self.render_file_provider(first).returncode)

        # When
        result = self.render_file_provider(store_values(**{'spring.datasource.password': None}))

        # Then
        self.assertEqual(1, result.returncode)
        self.assertEqual(first['spring.datasource.password'],
                         (self.target / 'spring.datasource.password').read_text())
        self.assertEqual(first[f'{KEYRING}.v1'], (self.target / KEYRING / 'v1').read_text())

    def test_givenExistingTargetWithLooseMode_whenRendered_thenRefused(self):
        # Given
        self.target.mkdir(mode=0o755)
        self.target.chmod(0o755)

        # When
        result = self.render_file_provider(store_values())

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('loose permissions', result.stderr)

    def test_givenTargetInsideRepository_whenRendered_thenRefused(self):
        # Given
        source = write_source(self.work / 'source', store_values())

        # When
        result = render(['--provider', 'file', '--source', str(source),
                         '--target', str(REPOSITORY / 'deploy' / 'secrets-must-not-exist')])

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('inside the repository checkout', result.stderr)
        self.assertFalse((REPOSITORY / 'deploy' / 'secrets-must-not-exist').exists())

    def test_givenTracingShell_whenRendered_thenNoValueAppearsInTheTrace(self):
        # Given: an operator runs the script under bash -x
        values = store_values()

        # When
        result = self.render_file_provider(values, trace=True)

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertNoValuePrinted(result, values)

    def test_givenUsageError_whenRendered_thenExitsWithTwo(self):
        for arguments in ([], ['--provider', 'vault', '--source', '/x', '--target', '/y'],
                          ['--provider', 'file', '--source', '/x'], ['--unknown']):
            with self.subTest(arguments=arguments):
                # When
                result = render(arguments)

                # Then
                self.assertEqual(2, result.returncode)
                self.assertIn('usage:', result.stderr)


class RenderSecretsSopsProviderTest(unittest.TestCase):

    def setUp(self):
        self.work = Path(tempfile.mkdtemp(prefix='render-secrets-sops-')).resolve()
        self.work.chmod(0o700)
        self.target = self.work / 'secrets'
        self.bin = self.work / 'bin'
        self.bin.mkdir()
        self.calls = self.work / 'sops-calls.txt'
        self.age_key = self.work / 'age.key'
        self.age_key.write_text('synthetic age identity of the stub\n')
        self.age_key.chmod(0o400)
        self.sops_file = self.work / 'hookrelay.prod.enc.yaml'
        self.sops_file.write_text('stub: encrypted\n')
        self.sops_file.chmod(0o600)

    def tearDown(self):
        for path in [self.work, *self.work.rglob('*')]:
            if path.is_dir() and not path.is_symlink():
                path.chmod(0o700)
        subprocess.run(['rm', '-rf', str(self.work)], check=True)

    def stub_sops(self, decrypted_json, exit_status=0):
        """A sops that records its arguments and environment names, then prints the store."""
        (self.work / 'store.json').write_text(decrypted_json)
        sops = self.bin / 'sops'
        sops.write_text('#!/bin/sh\n'
                        f'printf "%s\\n" "$*" > "{self.calls}"\n'
                        f'env | cut -d= -f1 | sort >> "{self.calls}"\n'
                        f'printf "SOPS_AGE_KEY_FILE=%s\\n" "$SOPS_AGE_KEY_FILE" >> "{self.calls}"\n'
                        f'cat "{self.work / "store.json"}"\n'
                        f'exit {exit_status}\n')
        sops.chmod(0o755)

    def render_sops(self, extra_environment=None):
        environment = dict(os.environ, PATH=f'{self.bin}{os.pathsep}{os.environ["PATH"]}',
                           **(extra_environment or {}))
        return render(['--provider', 'sops', '--source', str(self.sops_file), '--target', str(self.target),
                       '--age-key', str(self.age_key)], environment)

    # ==================== DECRYPTION ====================

    def test_givenSopsStore_whenRendered_thenSameLayoutAsFileProvider(self):
        # Given
        values = store_values(**{f'{KEYRING}.v0_legacy': key()})
        self.stub_sops('{' + ', '.join(f'"{name}": "{value}"' for name, value in values.items()) + '}')

        # When
        result = self.render_sops({'VAULT_TOKEN': 'synthetic-vault-token', 'SOPS_AGE_KEY': 'synthetic'})

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(values['spring.datasource.password'],
                         (self.target / 'spring.datasource.password').read_text())
        self.assertEqual(values[f'{KEYRING}.v0_legacy'], (self.target / KEYRING / 'v0_legacy').read_text())
        self.assertEqual(0o444, mode(self.target / KEYRING / 'v1'))
        for value in values.values():
            self.assertNotIn(value, result.stdout + result.stderr)

    def test_givenSopsStore_whenDecrypted_thenSopsSeesOnlyTheAgeIdentityAndACleanEnvironment(self):
        # Given
        self.stub_sops('{' + ', '.join(f'"{name}": "{value}"' for name, value in store_values().items()) + '}')

        # When
        result = self.render_sops({'VAULT_TOKEN': 'synthetic-vault-token', 'SOPS_AGE_KEY': 'synthetic',
                                   'AWS_ACCESS_KEY_ID': 'synthetic'})

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        arguments, *rest = self.calls.read_text().splitlines()
        self.assertEqual(f'--decrypt --output-type json {self.sops_file}', arguments)
        names = {line for line in rest if '=' not in line}
        self.assertLessEqual(names, {'PATH', 'HOME', 'SOPS_AGE_KEY_FILE', 'PWD', 'SHLVL', '_'})
        self.assertIn(f'SOPS_AGE_KEY_FILE={self.age_key}', rest)

    def test_givenSopsFailure_whenRendered_thenFailsAndWritesNothing(self):
        # Given
        self.stub_sops('', exit_status=128)

        # When
        result = self.render_sops()

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('could not decrypt', result.stderr)
        self.assertFalse(self.target.exists())

    def test_givenNestedOrNonStringStore_whenRendered_thenRefused(self):
        for label, document in (('nested map', '{"hookrelay.signing.decryption-keys": {"v1": "x"}}'),
                                ('number', '{"spring.datasource.password": 12345}'),
                                ('path name', '{"../escape": "x"}'),
                                ('not a map', '["x"]')):
            with self.subTest(label):
                # Given
                self.stub_sops(document)

                # When
                result = self.render_sops()

                # Then
                self.assertEqual(1, result.returncode)
                self.assertFalse(self.target.exists())
                self.assertFalse((self.work / 'escape').exists())

    def test_givenSopsProviderWithoutAgeKey_whenRendered_thenUsageErrorWithoutADiskDefault(self):
        # Given a SOPS store and no --age-key (R8.4 fell back to /etc/hookrelay/age.key on the OS disk)
        self.stub_sops('{' + ', '.join(f'"{name}": "{value}"' for name, value in store_values().items()) + '}')
        environment = dict(os.environ, PATH=f'{self.bin}{os.pathsep}{os.environ["PATH"]}')

        # When
        result = render(['--provider', 'sops', '--source', str(self.sops_file), '--target', str(self.target)],
                        environment)

        # Then it stops with a usage error naming --age-key, before sops runs or anything is written
        self.assertEqual(2, result.returncode, result.stderr)
        self.assertIn('--age-key', result.stderr)
        self.assertFalse(self.calls.exists(), 'sops ran without an identity')
        self.assertFalse(self.target.exists())
        self.assertNotIn('/etc/hookrelay/age.key', SCRIPT.read_text(encoding='utf-8'))

    def test_givenLoosePermissions_whenRendered_thenFails(self):
        for label, path, loose in (('age identity readable by group', 'age_key', 0o440),
                                   ('age identity readable by others', 'age_key', 0o404),
                                   ('SOPS file writable by group', 'sops_file', 0o620)):
            with self.subTest(label):
                # Given
                self.stub_sops('{}')
                original = mode(getattr(self, path))
                getattr(self, path).chmod(loose)

                # When
                result = self.render_sops()

                # Then
                getattr(self, path).chmod(original)
                self.assertEqual(1, result.returncode)
                self.assertIn('loose permissions', result.stderr)
                self.assertFalse(self.target.exists())


if __name__ == '__main__':
    unittest.main()
