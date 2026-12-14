"""Unit tests for deploy/observability/bin/render-alertmanager.py (ADR-040).

The renderer takes the routing of deploy/observability/alertmanager.yml unchanged and writes the
receivers of the environment file's mode: email (the beta host and production; page and ticket by mail,
heartbeat as the Healthchecks.io dead man's switch, heartbeat-fail as its /fail signal, decision 47) or
private (the staging host only). Pure Python, no Docker: scripts/verify-compose-prod.py validates both
rendered modes with amtool from the pinned image (rule monitoring-validate), and CI does the same.
"""
import importlib.util
import os
import re
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
SCRIPT = REPOSITORY / 'deploy' / 'observability' / 'bin' / 'render-alertmanager.py'
ROUTING = REPOSITORY / 'deploy' / 'observability' / 'alertmanager.yml'
ENV_EXAMPLE = REPOSITORY / 'deploy' / '.env.prod.example'

spec = importlib.util.spec_from_file_location('render_alertmanager', SCRIPT)
render_alertmanager = importlib.util.module_from_spec(spec)
spec.loader.exec_module(render_alertmanager)

# The chosen provider's shape (Resend, ADR-040): port 465, user name resend.
EMAIL = {'HOOKRELAY_ALERT_RECEIVER': 'email', 'HOOKRELAY_ENVIRONMENT': 'beta',
         'HOOKRELAY_ALERT_SMTP_HOST': 'smtp.resend.com', 'HOOKRELAY_ALERT_SMTP_PORT': '465',
         'HOOKRELAY_ALERT_SMTP_FROM': 'alerts@notify.beta.hook-relay.dev', 'HOOKRELAY_ALERT_SMTP_TO': 'operations@hook-relay.dev',
         'HOOKRELAY_ALERT_SMTP_USERNAME': 'resend'}
PRIVATE = {'HOOKRELAY_ALERT_RECEIVER': 'private', 'HOOKRELAY_ENVIRONMENT': 'staging'}


def routing():
    return ROUTING.read_text(encoding='utf-8')


def render(**settings):
    return render_alertmanager.render(routing(), settings)


def receiver_blocks(text):
    """{name: the lines below '  - name: <name>'} of the rendered receivers."""
    blocks, name = {}, None
    for line in text.split('\nreceivers:\n', 1)[1].splitlines(keepends=True):
        if line.startswith('  - name: '):
            name = line.split(': ', 1)[1].strip()
            blocks[name] = ''
        else:
            blocks[name] += line
    return blocks


WEBHOOK = ('    webhook_configs:\n'
           '      - url_file: {}\n'
           '        send_resolved: false\n'
           '        max_alerts: 1\n'
           '        timeout: 10s\n')


class RenderAlertmanagerTest(unittest.TestCase):

    # ==================== ROUTING ====================

    def test_givenEitherMode_whenRendered_thenTheRoutingOfAlertmanagerYmlIsCarriedVerbatim(self):
        for label, settings in (('email', EMAIL), ('private', PRIVATE)):
            with self.subTest(label):
                # Given
                block = render_alertmanager.routing_block(routing())

                # When
                text = render(**settings)

                # Then: route, the severity routes and the seven inhibition rules, unchanged
                self.assertIn(block, text)
                self.assertEqual(7, text.count('source_matchers:'))
                self.assertIn('    - matchers: [severity="critical"]\n      receiver: page\n', text)
                self.assertEqual(['page', 'ticket', 'heartbeat', 'heartbeat-fail'],
                                 [line.split(': ', 1)[1] for line in text.splitlines() if line.startswith('  - name: ')])

    def test_givenRoutingWithoutInhibitionOrReceiver_whenRendered_thenRefused(self):
        cases = {'no inhibit_rules': routing().replace('inhibit_rules:', 'inhibitions:'),
                 'no route to page': routing().replace('receiver: page', 'receiver: ticket'),
                 'no receivers line': routing().replace('\nreceivers:\n', '\n')}
        for label, text in cases.items():
            with self.subTest(label):
                # When / Then
                with self.assertRaises(render_alertmanager.RenderError):
                    render_alertmanager.render(text, EMAIL)

    # ==================== EMAIL (beta, production) ====================

    def test_givenEmailSettings_whenRendered_thenBothReceiversMailThroughTheRelayWithTlsAndAPasswordFile(self):
        # When
        text = render(**EMAIL)

        # Then
        self.assertIn('  smtp_smarthost: "smtp.resend.com:465"\n', text)
        self.assertIn('  smtp_from: "alerts@notify.beta.hook-relay.dev"\n', text)
        self.assertIn('  smtp_auth_username: "resend"\n', text)
        self.assertIn('  smtp_auth_password_file: /run/secrets/alertmanager-smtp-password\n', text)
        self.assertIn('  smtp_force_implicit_tls: true\n', text)
        self.assertIn('  smtp_require_tls: true\n', text)
        self.assertEqual(2, text.count('      - to: "operations@hook-relay.dev"\n'))
        self.assertEqual(2, text.count('        send_resolved: true\n'))
        self.assertIn('[HookRelay page]', text)
        self.assertIn('[HookRelay ticket]', text)
        self.assertNotIn('smtp_auth_password:', text)

    # ==================== DEAD MAN'S SWITCH (heartbeat receiver) ====================

    def test_givenEmailSettings_whenRendered_thenTheHeartbeatPingsOnlyThroughAUrlFileAndNeverMails(self):
        # When
        text = render(**EMAIL)
        heartbeat = receiver_blocks(text)['heartbeat']

        # Then: one webhook, URL from the tmpfs secret file, the default message, no resolved ping, no mail
        self.assertEqual(WEBHOOK.format('/run/secrets/alertmanager-heartbeat-url'), heartbeat)
        self.assertNotIn('payload', heartbeat)  # Alertmanager's default webhook message (maintainer, 2026-12-12)
        self.assertNotIn('email_configs', heartbeat)
        self.assertEqual(2, text.count('email_configs:'))

    def test_givenEmailSettings_whenRendered_thenTheEmailFailureSignalsFailThroughItsOwnUrlFileAndNeverMails(self):
        # When
        text = render(**EMAIL)
        blocks = receiver_blocks(text)

        # Then: decision 47, the same webhook to the derived /fail URL, and no resolved ping (a resolved
        # HookRelayAlertEmailFailing must not signal /fail again; the heartbeat turns the check up)
        self.assertEqual(WEBHOOK.format('/run/secrets/alertmanager-heartbeat-fail-url'), blocks['heartbeat-fail'])
        self.assertEqual(2, text.count('webhook_configs:'))
        self.assertEqual(['email_configs'], re.findall(r'(\w+_configs)', blocks['page']))
        self.assertEqual(['email_configs'], re.findall(r'(\w+_configs)', blocks['ticket']))

    def test_givenEmailSettings_whenRendered_thenNoPingUrlIsPartOfTheConfiguration(self):
        # When
        text = render(**EMAIL)

        # Then: the URLs (each holds the check's secret) are files' content, never a value of the file
        self.assertNotRegex(text, r'(?m)^\s+url:')
        self.assertNotIn('https://', text)
        self.assertNotIn('hc-ping', text)

    def test_givenTheRouting_whenRendered_thenOnlyTheHeartbeatRouteNamesTheHeartbeatReceiver(self):
        for label, settings in (('email', EMAIL), ('private', PRIVATE)):
            with self.subTest(label):
                # When
                text = render(**settings)

                # Then: the heartbeat route comes before the severity routes and is the only one to heartbeat
                self.assertEqual(1, text.count('receiver: heartbeat\n'))
                self.assertLess(text.index('receiver: heartbeat\n'), text.index('receiver: page\n'))
                self.assertIn('    - matchers: [alertname="HookRelayAlertingHeartbeat"]\n      receiver: heartbeat\n', text)

    def test_givenRoutingWithoutTheHeartbeatReceiver_whenRendered_thenRefused(self):
        # Given: a routing file whose heartbeat route was changed to mail the ticket receiver
        text = routing().replace('receiver: heartbeat', 'receiver: ticket')

        # When / Then
        with self.assertRaisesRegex(render_alertmanager.RenderError, 'heartbeat'):
            render_alertmanager.render(text, EMAIL)

    def test_givenTheRouting_whenRendered_thenOnlyTheEmailFailureRouteNamesHeartbeatFailBeforeTheSeverityRoutes(self):
        for label, settings in (('email', EMAIL), ('private', PRIVATE)):
            with self.subTest(label):
                # When
                text = render(**settings)

                # Then: decision 47, never page or ticket (their mail is what fails)
                self.assertEqual(1, text.count('receiver: heartbeat-fail\n'))
                self.assertLess(text.index('receiver: heartbeat-fail\n'), text.index('receiver: page\n'))
                self.assertIn('    - matchers: [alertname="HookRelayAlertEmailFailing"]\n      receiver: heartbeat-fail\n', text)

    def test_givenRoutingWithoutOneReceiverAsAWholeLine_whenRendered_thenRefusedNamingIt(self):
        cases = {
            # The email failure routed to ticket would mail through the relay that fails.
            'no route to heartbeat-fail': (routing().replace('receiver: heartbeat-fail', 'receiver: ticket'), 'heartbeat-fail'),
            # "receiver: heartbeat-fail" must not count for the heartbeat itself.
            'only heartbeat-fail left': (routing().replace('receiver: heartbeat\n', 'receiver: ticket\n'), 'receiver heartbeat$'),
        }
        for label, (text, name) in cases.items():
            with self.subTest(label):
                # When / Then
                with self.assertRaisesRegex(render_alertmanager.RenderError, name):
                    render_alertmanager.render(text, EMAIL)

    def test_givenPort587_whenRendered_thenStarttlsIsRequiredAndImplicitTlsIsOff(self):
        # When
        text = render(**dict(EMAIL, HOOKRELAY_ALERT_SMTP_PORT='587'))

        # Then: plain connect, then STARTTLS, which smtp_require_tls makes mandatory
        self.assertIn('smtp_smarthost: "smtp.resend.com:587"', text)
        self.assertIn('  smtp_force_implicit_tls: false\n', text)
        self.assertIn('  smtp_require_tls: true\n', text)

    def test_givenInvalidOrPlaceholderEmailSettings_whenRendered_thenRefusedNamingTheSetting(self):
        cases = {
            'no host': ({'HOOKRELAY_ALERT_SMTP_HOST': ''}, 'HOOKRELAY_ALERT_SMTP_HOST'),
            'placeholder host': ({'HOOKRELAY_ALERT_SMTP_HOST': 'smtp.example.com'}, 'HOOKRELAY_ALERT_SMTP_HOST'),
            'address as host': ({'HOOKRELAY_ALERT_SMTP_HOST': '192.0.2.25'}, 'HOOKRELAY_ALERT_SMTP_HOST'),
            'upper-case host': ({'HOOKRELAY_ALERT_SMTP_HOST': 'SMTP.resend.com'}, 'HOOKRELAY_ALERT_SMTP_HOST'),
            'port 25': ({'HOOKRELAY_ALERT_SMTP_PORT': '25'}, 'HOOKRELAY_ALERT_SMTP_PORT'),
            'no port': ({'HOOKRELAY_ALERT_SMTP_PORT': ''}, 'HOOKRELAY_ALERT_SMTP_PORT'),
            'sender without domain': ({'HOOKRELAY_ALERT_SMTP_FROM': 'alerts'}, 'HOOKRELAY_ALERT_SMTP_FROM'),
            'placeholder recipient': ({'HOOKRELAY_ALERT_SMTP_TO': 'operations@example.com'}, 'HOOKRELAY_ALERT_SMTP_TO'),
            'two recipients': ({'HOOKRELAY_ALERT_SMTP_TO': 'a@hook-relay.dev,b@hook-relay.dev'}, 'HOOKRELAY_ALERT_SMTP_TO'),
            'no username': ({'HOOKRELAY_ALERT_SMTP_USERNAME': ''}, 'HOOKRELAY_ALERT_SMTP_USERNAME'),
            'username with a quote': ({'HOOKRELAY_ALERT_SMTP_USERNAME': 'a"b'}, 'HOOKRELAY_ALERT_SMTP_USERNAME'),
        }
        for label, (overrides, setting) in cases.items():
            with self.subTest(label):
                # When / Then
                with self.assertRaisesRegex(render_alertmanager.RenderError, setting):
                    render(**dict(EMAIL, **overrides))

    def test_givenTheExampleEnvironmentFile_whenRendered_thenRefusedBecauseItHoldsPlaceholders(self):
        # Given: deploy/.env.prod.example as copied, not yet filled in
        settings = render_alertmanager.read_settings(ENV_EXAMPLE.read_text(encoding='utf-8'))

        # When / Then: fail closed, the beta host cannot deploy without a real relay
        self.assertEqual('email', settings['HOOKRELAY_ALERT_RECEIVER'])
        with self.assertRaises(render_alertmanager.RenderError):
            render_alertmanager.render(routing(), settings)

    # ==================== PRIVATE (staging only) ====================

    def test_givenPrivateOnStaging_whenRendered_thenReceiversHaveNoIntegrationAndNoSmtp(self):
        # When
        text = render(**PRIVATE)

        # Then
        self.assertNotIn('global:', text)
        self.assertNotIn('smtp_', text)
        self.assertNotIn('_configs:', text.split('\nreceivers:\n', 1)[1])
        self.assertTrue(text.endswith('receivers:\n  - name: page\n  - name: ticket\n  - name: heartbeat\n'
                                      '  - name: heartbeat-fail\n'))

    def test_givenPrivateOutsideStagingOrAnUnknownMode_whenRendered_thenRefused(self):
        cases = {'beta': dict(PRIVATE, HOOKRELAY_ENVIRONMENT='beta'),
                 'production': dict(PRIVATE, HOOKRELAY_ENVIRONMENT='production'),
                 'no environment': {'HOOKRELAY_ALERT_RECEIVER': 'private'},
                 'unknown mode': dict(EMAIL, HOOKRELAY_ALERT_RECEIVER='webhook'),
                 'no mode': {key: value for key, value in EMAIL.items() if key != 'HOOKRELAY_ALERT_RECEIVER'}}
        for label, settings in cases.items():
            with self.subTest(label):
                # When / Then
                with self.assertRaises(render_alertmanager.RenderError):
                    render(**settings)

    # ==================== COMMAND LINE ====================

    def run_script(self, settings, *arguments):
        env_file = self.work / 'env'
        env_file.write_text(''.join(f'{key}={value}\n' for key, value in settings.items()))
        return subprocess.run([sys.executable, str(SCRIPT), '--env-file', str(env_file), *arguments],
                              capture_output=True, text=True, timeout=30, check=False)

    def setUp(self):
        self.work = Path(tempfile.mkdtemp(prefix='render-alertmanager-test-'))

    def tearDown(self):
        subprocess.run(['rm', '-rf', str(self.work)], check=True)

    def test_givenRuntimeDirectory_whenRun_thenTheFileIsWrittenWorldReadableUnderAlertmanager(self):
        # Given
        settings = dict(EMAIL, HOOKRELAY_RUNTIME_DIR=str(self.work / 'runtime'))

        # When
        result = self.run_script(settings)

        # Then: Alertmanager runs as 65534 and reads it through a read-only bind mount
        self.assertEqual(0, result.returncode, result.stderr)
        output = self.work / 'runtime' / 'alertmanager' / 'alertmanager.yml'
        self.assertEqual(0o644, stat.S_IMODE(os.stat(output).st_mode))
        self.assertEqual(0o755, stat.S_IMODE(os.stat(output.parent).st_mode))
        self.assertEqual(render(**EMAIL), output.read_text(encoding='utf-8'))
        self.assertEqual(['alertmanager.yml'], sorted(path.name for path in output.parent.iterdir()))

    def test_givenCheckOption_whenRun_thenNothingIsWritten(self):
        # Given
        settings = dict(PRIVATE, HOOKRELAY_RUNTIME_DIR=str(self.work / 'runtime'))

        # When
        result = self.run_script(settings, '--check')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('nothing written', result.stdout)
        self.assertFalse((self.work / 'runtime').exists())

    def test_givenRefusedSettings_whenRun_thenExitOneAndThePreviousFileStays(self):
        # Given: a valid render, then private on the beta host
        runtime = self.work / 'runtime'
        self.assertEqual(0, self.run_script(dict(EMAIL, HOOKRELAY_RUNTIME_DIR=str(runtime))).returncode)
        before = (runtime / 'alertmanager' / 'alertmanager.yml').read_text(encoding='utf-8')

        # When
        result = self.run_script(dict(PRIVATE, HOOKRELAY_ENVIRONMENT='beta', HOOKRELAY_RUNTIME_DIR=str(runtime)))

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('staging host only', result.stderr)
        self.assertEqual(before, (runtime / 'alertmanager' / 'alertmanager.yml').read_text(encoding='utf-8'))

    def test_givenRelativeRuntimeDirectory_whenRun_thenRefused(self):
        # When
        result = self.run_script(dict(EMAIL, HOOKRELAY_RUNTIME_DIR='runtime'))

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('HOOKRELAY_RUNTIME_DIR must be an absolute directory', result.stderr)


if __name__ == '__main__':
    unittest.main()
