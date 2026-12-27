"""Tests of scripts/game-day/gd-browser.py and its Playwright files (P11, item 3, "Headless browser").

GdBrowserStaticTest: the configuration (trace, video, screenshots and HAR off, HTTPS errors not
ignored, output on the container's tmpfs), the reporter (titles and fixed codes only), the docker
run of each step (the caller's user, no capability, read-only inputs mounted one by one, the pinned
image, no value in an argument) and the handling of a step's output files and lines.

GdBrowserFakeDashboardTest and GdBrowserAdminConsoleTest run the steps for real in the pinned
Playwright image when HOOKRELAY_GD_BROWSER_TESTS=1, Docker and frontend/node_modules are available:
against scripts/fixtures/game-day/fake_dashboard.py on an internal Docker network (as
app.staging.hook-relay.dev and auth.staging.hook-relay.dev; nothing leaves the machine), and against
the admin console of the pinned Keycloak 26.8.4 image. Their configuration adds only
ignoreHTTPSErrors for the fake's throw-away certificate. All values are synthetic sentinels, and
every run asserts that none reached the output."""
import contextlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import time
import unittest
import uuid
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent / 'fixtures' / 'game-day'))
import case  # noqa: E402

fakes = case.fakes
gdlib = case.gdlib
browser = case.load('gd_browser', case.GAME_DAY / 'gd-browser.py')
BROWSER_DIR = case.GAME_DAY / 'browser'
PYTHON_IMAGE = 'python:3.13.18-alpine@sha256:758d04216452bb905dc25d2c34792b88c111eb4306b754a4cabb655293fca8a5'
KEYCLOAK_IMAGE = 'quay.io/keycloak/keycloak:26.8.4@sha256:d6fa62cdbf02f731d58ecc23d26dc90d3696a7bd839d6452189ad19b454bb165'


class GdBrowserStaticTest(case.GameDayCase):

    # ==================== CONFIGURATION AND REPORTER ====================

    def test_givenConfiguration_whenRead_thenNothingOfAPageIsKept(self):
        # When
        config = (BROWSER_DIR / 'playwright.gd.config.ts').read_text()

        # Then
        for setting in ("trace: 'off'", "video: 'off'", "screenshot: 'off'", "outputDir: '/tmp/gd-results'",
                        "preserveOutput: 'never'", "reporter: [['./gd-reporter.ts']]", 'retries: 0'):
            self.assertIn(setting, config)
        code = re.sub(r'/\*.*?\*/', '', config, flags=re.S)
        for forbidden in ('ignoreHTTPSErrors', 'recordHar', 'recordVideo', 'tracing', 'html', 'junit', "'list'"):
            self.assertNotIn(forbidden, code)

    def test_givenSteps_whenRead_thenNoRecordingLoggingOrIgnoredTlsErrors(self):
        # When
        spec = (BROWSER_DIR / 'gd-steps.spec.ts').read_text()

        # Then
        for forbidden in ('console.', 'recordHar', 'recordVideo', 'tracing', 'screenshot', 'ignoreHTTPSErrors', 'process.stdout',
                          'error.message', 'e.message'):
            self.assertNotIn(forbidden, spec)
        self.assertEqual(set(re.findall(r"^  '?([a-z0-9-]+)'?[:,]", spec.split('const STEPS')[1], re.M)), set(browser.STEPS))

    def test_givenReporter_whenRead_thenPrintsTitlesAndFixedCodesOnly(self):
        # When
        reporter = (BROWSER_DIR / 'gd-reporter.ts').read_text()

        # Then
        self.assertEqual(re.findall(r'onStdOut\(\): void \{\}|onStdErr\(\): void \{\}', reporter), ['onStdOut(): void {}', 'onStdErr(): void {}'])
        self.assertIn("const CODE = /^GdFail: GD-CODE ([a-z0-9-]{1,80})$/;", reporter)
        self.assertNotIn('.stack', reporter)
        self.assertEqual(reporter.count('result.error?.message'), 1)

    # ==================== DOCKER COMMAND ====================

    def test_givenStep_whenDockerCommand_thenCallersUserReadOnlyInputsAndPinnedImage(self):
        # Given
        image = browser.playwright_image()
        inputs = [('state-gd-owner', '/v/state-gd-owner'), ('gd-owner-password', '/v/gd-owner-password')]

        # When
        command = browser.docker_command('rekey', inputs, '/out', image=image, network='bridge',
                                         settings={'GD_APP_URL': browser.APP, 'GD_TENANTS': 'a,b'}, name='n')

        # Then
        self.assertRegex(image, r'^mcr\.microsoft\.com/playwright:v1\.65\.2-noble@sha256:[0-9a-f]{64}$')
        self.assertEqual(command[command.index('--user') + 1], f'{os.getuid()}:{os.getgid()}')
        for flag in ('--read-only', '--rm'):
            self.assertIn(flag, command)
        self.assertEqual(command[command.index('--cap-drop') + 1], 'ALL')
        self.assertEqual(command[command.index('--security-opt') + 1], 'no-new-privileges:true')
        mounts = [command[i + 1] for i, part in enumerate(command) if part == '-v']
        self.assertIn('/v/state-gd-owner:/gd/in/state-gd-owner:ro', mounts)
        self.assertIn('/v/gd-owner-password:/gd/in/gd-owner-password:ro', mounts)
        self.assertIn('/out:/gd/out', mounts)
        self.assertTrue(all(m.endswith(':ro') for m in mounts if m != '/out:/gd/out'))
        environment = [command[i + 1] for i, part in enumerate(command) if part == '-e']
        self.assertEqual(sorted(e.split('=')[0] for e in environment), ['CI', 'GD_APP_URL', 'GD_STEP', 'GD_TENANTS', 'HOME'])
        self.assertEqual(command[command.index(image):][:2], [image, 'node'])
        self.assertEqual(command[-2:], ['--config', '/gd/browser/playwright.gd.config.ts'])

    def test_givenRootlessOrRootfulDocker_whenContainerUser_thenTheCallerOnTheHost(self):
        for security_options, expected in (('["name=seccomp,profile=builtin","name=rootless","name=cgroupns"]', '0:0'),
                                           ('["name=seccomp,profile=builtin","name=cgroupns"]', f'{os.getuid()}:{os.getgid()}')):
            with self.subTest(expected=expected):
                # Given
                answer = subprocess.CompletedProcess(['docker'], 0, security_options, '')

                # When
                with mock.patch.object(browser.subprocess, 'run', return_value=answer):
                    user = browser.container_user()

                # Then
                self.assertEqual(user, expected)

    def test_givenUsernsRemap_whenContainerUser_thenRefused(self):
        # Given
        answer = subprocess.CompletedProcess(['docker'], 0, '["name=seccomp,profile=builtin","name=userns"]', '')

        # When
        with mock.patch.object(browser.subprocess, 'run', return_value=answer), self.assertRaises(gdlib.GdError) as raised:
            browser.container_user()

        # Then
        self.assertIn('userns-remap', str(raised.exception))

    def test_givenStep_whenDockerCommand_thenNoContainerLog(self):
        # When
        command = browser.docker_command('ga3-check', [], '/out', image='i', network='bridge', settings={}, name='n', user='0:0')

        # Then
        self.assertEqual(command[command.index('--log-driver') + 1], 'none')
        self.assertEqual(command[command.index('--user') + 1], '0:0')

    def test_givenRepeatedTenants_whenParsed_thenEachOnce(self):
        # Given
        calls = []

        # When
        with mock.patch.object(browser, 'run_step', side_effect=lambda step, **kw: calls.append(kw) or 0):
            code = browser.main(['rekey', '--tenant', 'a', '--tenant', 'a', '--tenant', 'b'])

        # Then
        self.assertEqual(code, 0)
        self.assertEqual(calls[0]['tenants'], ('a', 'b'))

    def test_givenSteps_whenListed_thenOnlyTheAdminConsoleUsesTheHostNetwork(self):
        for step, (required, optional, outputs) in browser.STEPS.items():
            with self.subTest(step=step):
                self.assertTrue(set(required) | set(optional) | set(outputs) <= set(gdlib.MAINTAINER_VALUES) | {
                    'state-gd-owner', 'state-gd-member', 'cookie-gd-owner', 'link-invitation', 'kc-admin-password', 'unexpected-key'})
        self.assertIn("('host' if step == 'ga2-admin-console' else 'bridge')", (case.GAME_DAY / 'gd-browser.py').read_text())

    # ==================== OUTPUTS ====================

    def test_givenOutputs_whenCollected_thenAllowedCapturedOthersDeletedUnread(self):
        # Given
        self.init_values()
        os.environ_backup = dict(os.environ)
        self.addCleanup(lambda: (os.environ.clear(), os.environ.update(os.environ_backup)))
        os.environ['GD_ROOT'] = str(self.root)
        out = self.root / 'out'
        out.mkdir(mode=0o700)
        key = self.remember('key-a', case.api_key())
        (out / 'key-a').write_text(key)
        (out / 'report').write_text('key-a: 1 revoked, 1 created at 2026-12-17T10:00:00Z\n')
        (out / 'stray').write_text(self.remember('stray', case.token(30)))
        os.symlink('/etc/passwd', out / 'key-b')

        # When
        with contextlib.redirect_stdout(io.StringIO()) as printed:
            lines = browser.collect(out, {'key-a', 'key-b'})

        # Then
        self.assertEqual(os.listdir(out), [])
        self.assertPrivateFile(self.values / 'key-a')
        self.assertFalse((self.values / 'key-b').exists())
        self.assertEqual(lines, ['key-a: 1 revoked, 1 created at 2026-12-17T10:00:00Z', '2 unexpected output file(s) deleted unread'])
        self.assertFalse(key in printed.getvalue(), 'key-a was not printed')

    def test_givenLinesWithValuesOrOddCharacters_whenShown_thenRedactedOrDropped(self):
        # Given
        address = self.remember('gd-member-address', f'gd-member-{case.token(5).lower()}@mailbox.example.invalid')
        key = self.remember('key-a', case.api_key())
        values = {'key-a': gdlib.derived('key-a', key)}

        # When
        with contextlib.redirect_stdout(io.StringIO()) as printed:
            browser.show([f'leaked {key}', f'to {address}', 'G-A3: same Keycloak session yes', 'x' * 400], values)

        # Then
        text = printed.getvalue()
        self.assertIn('gd-browser: leaked [redacted:key-a]', text)
        self.assertIn('gd-browser: G-A3: same Keycloak session yes', text)
        self.assertIn('2 line(s) not shown', text)
        self.assertFalse(address in text, 'the address was not printed')


def _browser_prerequisites():
    if os.environ.get('HOOKRELAY_GD_BROWSER_TESTS') != '1' or shutil.which('docker') is None:
        return 'set HOOKRELAY_GD_BROWSER_TESTS=1 with Docker to run the browser steps against the local fakes'
    if browser.installed_playwright() is None:
        return 'frontend/node_modules lacks @playwright/test (npm ci --ignore-scripts in frontend/)'
    return None


TEST_CONFIG = '''import base from '/gd/browser/playwright.gd.config.ts';
// The test-only addition: the fake dashboard's throw-away certificate.
export default { ...base, testDir: '/gd/browser', reporter: [['/gd/browser/gd-reporter.ts']], use: { ...base.use, ignoreHTTPSErrors: true } };
'''


class BrowserCase(case.GameDayCase):
    def setUp(self):
        super().setUp()
        self.init_values()
        self._environ = dict(os.environ)
        self.addCleanup(lambda: (os.environ.clear(), os.environ.update(self._environ)))
        os.environ['GD_ROOT'] = str(self.root)
        os.environ.pop('GD_VALUES', None)
        self.test_config = self.tmp / 'test-config'
        self.test_config.mkdir()
        (self.test_config / 'playwright.test.config.ts').write_text(TEST_CONFIG)
        os.chmod(self.test_config, 0o755)

    def step(self, name, network, config='/gd/test/playwright.test.config.ts', **options):
        """Runs a step in-process; returns (exit code, printed text) after asserting quietness."""
        printed = io.StringIO()
        with contextlib.redirect_stdout(printed), contextlib.redirect_stderr(printed):
            try:
                code = browser.run_step(name, network=network, config=config,
                                        extra_mounts=['-v', f'{self.test_config}:/gd/test:ro'], **options)
            except gdlib.GdError as error:
                print(f'error: {error}')
                code = error.code
        result = subprocess.CompletedProcess([name], code, printed.getvalue(), '')
        self.assertQuiet(result)
        return code, printed.getvalue()


@unittest.skipIf(_browser_prerequisites(), _browser_prerequisites() or '')
class GdBrowserFakeDashboardTest(BrowserCase):

    def setUp(self):
        super().setUp()
        self.network = f'gd-browser-test-{uuid.uuid4().hex[:8]}'
        self.control = self.tmp / 'control'
        (self.control / 'tls').mkdir(parents=True)
        fakes.tls_material(self.control / 'tls', san='DNS:app.staging.hook-relay.dev,DNS:auth.staging.hook-relay.dev')
        os.chmod(self.control, 0o777)
        for path in (self.control / 'tls').iterdir():
            os.chmod(path, 0o644)
        self.owner = {'address': self.put('gd-owner-address', f'gd-owner-{case.token(6).lower()}@mailbox.example.invalid'),
                      'password': self.put('gd-owner-password', case.token(20))}
        self.member = {'address': self.put('gd-member-address', f'gd-member-{case.token(6).lower()}@mailbox.example.invalid'),
                       'password': self.put('gd-member-password', case.token(20))}
        self.initial_keys = {t: self.remember(f'initial-key-{t}', case.api_key()) for t in 'abd'}
        organizations = [{'id': str(uuid.uuid4()), 'name': f'gd-tenant-{t}', 'members': {self.owner['address']: 'owner'},
                          'projects': ([{'id': str(uuid.uuid4()), 'name': f'gd-{t}',
                                         'keys': [{'name': f'gd-{t} first', 'secret': self.initial_keys[t], 'revoked': False}]}]
                                       if t != 'c' else [])}
                         for t in 'abcd']
        users = {self.owner['address']: {'password': self.owner['password'], 'name': 'GD Owner'},
                 self.member['address']: {'password': self.member['password'], 'name': 'GD Member'}}
        (self.control / 'config.json').write_text(json.dumps({'users': users, 'organizations': organizations}))
        subprocess.run(['docker', 'network', 'create', '--internal', self.network], check=True, capture_output=True)
        self.addCleanup(subprocess.run, ['docker', 'network', 'rm', self.network], capture_output=True)
        self.fake = f'{self.network}-fake'
        subprocess.run(['docker', 'run', '-d', '--name', self.fake, '--network', self.network,
                        '--network-alias', 'app.staging.hook-relay.dev', '--network-alias', 'auth.staging.hook-relay.dev',
                        '-v', f'{case.ROOT / "scripts/fixtures/game-day/fake_dashboard.py"}:/fake.py:ro', '-v', f'{self.control}:/control',
                        PYTHON_IMAGE, 'python3', '/fake.py'], check=True, capture_output=True)
        self.addCleanup(subprocess.run, ['docker', 'rm', '-f', self.fake], capture_output=True)
        for _ in range(60):
            if b'ready' in subprocess.run(['docker', 'logs', self.fake], capture_output=True).stdout:
                break
            time.sleep(0.5)

    def test_givenFakeDashboard_whenEveryStepRuns_thenValuesCapturedAndNothingPrinted(self):
        # When: sign-in, re-keying of two tenants
        code, out = self.step('sign-in-owner', self.network)
        self.assertEqual(code, 0, out)
        for name in ('state-gd-owner', 'cookie-gd-owner'):
            self.assertPrivateFile(self.values / name)
        self.remember('cookie-gd-owner', self.read(self.values / 'cookie-gd-owner'))
        self.assertIn('gd-owner: organizations gd-tenant-a gd-tenant-b gd-tenant-c gd-tenant-d; others: 0', out)
        code, out = self.step('rekey', self.network, tenants=('a', 'b'))
        self.assertEqual(code, 0, out)
        for tenant in 'ab':
            new = self.remember(f'key-{tenant}', self.read(self.values / f'key-{tenant}'))
            self.assertRegex(new, gdlib.API_KEY.pattern)
            self.assertFalse(new == self.initial_keys[tenant], f'key-{tenant} is a new key')
            self.assertIn(f'key-{tenant}: 1 revoked, 1 created at', out)

        # S-A4: invitation, link from the fake's mailbox, acceptance, lowering and removal
        code, out = self.step('sa4-invite', self.network)
        self.assertEqual(code, 0, out)
        link = self.remember('link', (self.control / 'last-link').read_text())
        gdlib.write_value('link-invitation', link, replace=True)
        code, out = self.step('sa4-accept', self.network)
        self.assertEqual(code, 0, out)
        code, out = self.step('sa4-lower', self.network)
        self.assertEqual(code, 0, out)
        self.assertIn("gd-member's write after the lowering refused (permission)", out)
        code, out = self.step('sa4-remove', self.network)
        self.assertEqual(code, 0, out)
        self.assertIn("gd-member's next page of gd-tenant-a: not found", out)
        self.assertIn('audit log of gd-tenant-a: role changes 1, removals 1', out)

        # S-A5: deactivation of tenant D
        code, out = self.step('deactivate', self.network, organizations=('gd-tenant-d',))
        self.assertEqual(code, 0, out)
        self.assertRegex(out, r'gd-tenant-d: deactivated at \S+Z; 1 API keys and 0 invitations revoked')

        # G-A3: the frontend recreated, the next page through Keycloak without a prompt
        (self.control / 'recreate').write_text('')
        code, out = self.step('ga3-check', self.network)
        self.assertEqual(code, 0, out)
        self.assertIn('no password prompt', out)
        self.assertIn('same Keycloak session yes', out)

        # G-A3 failing: Keycloak's session ended too, so its password form appears
        (self.control / 'recreate').write_text('')
        (self.control / 'end-keycloak').write_text('')
        code, out = self.step('ga3-check', self.network)
        self.assertEqual(code, 1)
        self.assertIn('ga3-check failed: password-prompt', out)

        # An unexpected page state: tenant C has no project gd-c
        code, out = self.step('rekey', self.network, tenants=('c',))
        self.assertEqual(code, 1)
        self.assertIn('rekey failed: find-gd-c', out)

        # Cleanup: the member's account
        code, out = self.step('delete-account-member', self.network)
        self.assertEqual(code, 0, out)
        self.assertIn('gd-member: account deleted at', out)

    def test_givenProductionConfigurationAndUntrustedCertificate_whenSignIn_thenRefusedWithFixedCode(self):
        # When: the reviewed configuration itself, which does not ignore HTTPS errors
        code, out = self.step('sign-in-owner', self.network, config=browser.CONFIG)

        # Then
        self.assertEqual(code, 1)
        self.assertIn('sign-in-owner failed: open-sign-in', out)
        self.assertFalse((self.values / 'state-gd-owner').exists())

    def test_givenWrongPassword_whenSignIn_thenFixedCodeAndNoValue(self):
        # Given
        self.put('gd-owner-password', case.token(20))

        # When
        code, out = self.step('sign-in-owner', self.network)

        # Then
        self.assertEqual(code, 1)
        self.assertIn('sign-in-owner failed: sign-in-not-completed', out)
        self.assertFalse((self.values / 'state-gd-owner').exists())


@unittest.skipIf(_browser_prerequisites(), _browser_prerequisites() or '')
class GdBrowserAdminConsoleTest(BrowserCase):
    """G-A2's console sign-in against the pinned Keycloak 26.8.4 (start-dev, no network) with the hostname
    settings of deploy/compose.prod.yml, both realms, and a forwarder as the SSH tunnel: the browser joins
    Keycloak's network namespace, where the console is http://localhost:8081 and the public sign-in host
    does not exist, as realm master does not on Caddy."""

    PUBLIC = 'https://auth.staging.hook-relay.dev'
    SHIM = """#!/usr/bin/env bash
# docker compose ... exec [-T] [-e NAME] keycloak CMD... -> docker exec -i [-e NAME] <container> CMD...
shift
options=(-i)
while [ "$1" != keycloak ]; do case $1 in -T) shift ;; -e) options+=(-e "$2"); shift 2 ;; *) exit 99 ;; esac; done
shift
exec docker exec "${options[@]}" CONTAINER "$@"
"""

    def setUp(self):
        super().setUp()
        self.password = self.put('kc-admin-password', case.token(43))
        self.keycloak = f'gd-browser-kc-{uuid.uuid4().hex[:8]}'
        env_file = self.tmp / 'kc.env'
        compose = (case.ROOT / 'deploy' / 'compose.prod.yml').read_text()
        hostname = dict(re.findall(r'^      (KC_HOSTNAME\w*|KC_PROXY_HEADERS): "?([^"\n]+?)"?$', compose, re.M), KC_HOSTNAME=self.PUBLIC)
        self.assertEqual({'KC_HOSTNAME', 'KC_HOSTNAME_ADMIN', 'KC_HOSTNAME_STRICT', 'KC_HOSTNAME_BACKCHANNEL_DYNAMIC',
                          'KC_PROXY_HEADERS'}, set(hostname))
        env_file.write_text(f'KC_BOOTSTRAP_ADMIN_USERNAME=tmp-admin\nKC_BOOTSTRAP_ADMIN_PASSWORD={self.password}\n'
                            + ''.join(f'{name}={value}\n' for name, value in hostname.items()))
        self.start(self.keycloak, '--network', 'none', '--env-file', str(env_file),
                   '-v', f'{case.ROOT / "config" / "keycloak"}:/opt/keycloak/data/import:ro', KEYCLOAK_IMAGE, 'start-dev', '--import-realm')
        self.tunnel = f'{self.keycloak}-tunnel'
        self.start(self.tunnel, '--network', f'container:{self.keycloak}',
                   '-v', f'{case.ROOT / "scripts/fixtures/game-day/tunnel.py"}:/tunnel.py:ro', PYTHON_IMAGE, 'python3', '/tunnel.py')
        for _ in range(120):
            if self.fetch('/realms/hookrelay/.well-known/openid-configuration'):
                break
            time.sleep(1)

    def start(self, name, *arguments):
        subprocess.run(['docker', 'run', '-d', '--name', name, *arguments], check=True, capture_output=True)
        self.addCleanup(subprocess.run, ['docker', 'rm', '-f', name], capture_output=True)

    def fetch(self, path):
        """The body of GET http://localhost:8081<path> through the tunnel, or '' while it does not answer 200."""
        return subprocess.run(['docker', 'exec', self.tunnel, 'python3', '-c',
                               'import sys, urllib.request; print(urllib.request.urlopen(sys.argv[1]).read().decode())',
                               f'http://localhost:8081{path}'], capture_output=True, text=True).stdout

    def sign_in_url(self):
        environment = re.search(r'<script id="environment"[^>]*>(.*?)</script>', self.fetch('/admin/master/console/'), re.S)
        return json.loads(environment.group(1))['authServerUrl']

    def issuer(self, realm):
        return json.loads(self.fetch(f'/realms/{realm}/.well-known/openid-configuration'))['issuer']

    def configure_realm(self):
        """deploy/keycloak/bin/configure-realm.sh itself, with synthetic client secrets."""
        secrets_dir = self.tmp / 'secrets'
        secrets_dir.mkdir(exist_ok=True)
        for name in ('keycloak-dashboard-client-secret', 'hookrelay.console.keycloak-admin.client-secret'):
            (secrets_dir / name).write_text(self.remember(name, case.token(43)))
        env_file, shim = self.tmp / 'env.prod', self.tmp / 'compose'
        env_file.write_text(f'HOOKRELAY_SECRETS_DIR={secrets_dir}\nKEYCLOAK_SMTP_ENABLED=false\n')
        shim.write_text(self.SHIM.replace('CONTAINER', self.keycloak))
        shim.chmod(0o755)
        result = subprocess.run(['bash', str(case.ROOT / 'deploy/keycloak/bin/configure-realm.sh'), '--admin-user', 'tmp-admin'],
                                input=self.password + '\n', capture_output=True, text=True, timeout=600,
                                env=dict(os.environ, HOOKRELAY_ENV_FILE=str(env_file), HOOKRELAY_COMPOSE=str(shim)))
        self.assertQuiet(result)
        return result

    def test_givenProductionHostnames_whenRealmConfigured_thenAdminConsoleSignsInThroughTheTunnelOnly(self):
        # Given: before configure-realm.sh the console sends its sign-in to the public host (game day 3, G-A2)
        self.assertEqual(self.PUBLIC, self.sign_in_url())

        # When: twice, as after every client-secret rotation
        runs = [self.configure_realm() for _ in range(2)]

        # Then: the console signs in through the tunnel, realm hookrelay's issuer is still the public one
        self.assertEqual([0, 0], [run.returncode for run in runs], runs[-1].stderr[-500:])
        self.assertEqual('http://localhost:8081', self.sign_in_url())
        self.assertEqual('http://localhost:8081/realms/master', self.issuer('master'))
        self.assertEqual(f'{self.PUBLIC}/realms/hookrelay', self.issuer('hookrelay'))
        code, out = self.step('ga2-admin-console', f'container:{self.keycloak}')
        self.assertEqual(code, 0, out)
        self.assertIn('G-A2: admin console signed in as tmp-admin at', out)


if __name__ == '__main__':
    unittest.main()
