"""Unit tests for scripts/check-config-hygiene.py (remediation step R8.1)."""
import contextlib
import importlib.util
import io
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    'config_hygiene', Path(__file__).with_name('check-config-hygiene.py'))
hygiene = importlib.util.module_from_spec(spec)
spec.loader.exec_module(hygiene)

BASE = 'backend/src/main/resources/application.yml'
PROD = 'backend/src/main/resources/application-prod.yml'
LOCAL = 'backend/src/main/resources/application-local.yml'
DEPLOY = 'deploy/compose.prod.yml'


class CheckConfigHygieneTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)

    def tearDown(self):
        self.directory.cleanup()

    def write(self, relative, text):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding='utf-8')

    def scan(self, relative, text):
        self.write(relative, text)
        _, findings = hygiene.scan(self.root)
        return [(path, line, rule) for path, line, rule, _ in findings
                if rule != 'undocumented-key']

    def scan_alone(self, relative, text):
        """Like scan, in a fresh tree that holds only this file."""
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding='utf-8')
            _, findings = hygiene.scan(Path(directory))
        return [(path, line, rule) for path, line, rule, _ in findings]

    # ==================== TEST-ONLY FLAG AND PROFILE TESTS ====================

    def test_givenDeployFileWithLocalProfile_whenChecked_thenViolation(self):
        for text in (
                'services:\n  backend:\n    environment:\n      SPRING_PROFILES_ACTIVE: local\n',
                'services:\n  backend:\n    environment:\n      - SPRING_PROFILES_ACTIVE=prod,local\n',
                'services:\n  backend:\n    command:\n      - --spring.profiles.active=local\n'):
            with self.subTest(text=text):
                # Given / When
                findings = self.scan(DEPLOY, text)

                # Then
                self.assertEqual([(DEPLOY, 4, 'local-profile')], findings)

    def test_givenDeployEnvironmentFileWithLocalProfile_whenChecked_thenViolation(self):
        # Given
        text = '# beta host\nSPRING_PROFILES_ACTIVE=local\n'

        # When
        findings = self.scan('deploy/.env.prod.example', text)

        # Then
        self.assertEqual([('deploy/.env.prod.example', 2, 'local-profile')], findings)

    def test_givenSchedulingDisabledInBaseConfig_whenChecked_thenViolation(self):
        for value in ('false', '"false"', '${OUTBOX_SCHEDULING:false}'):
            with self.subTest(value=value):
                # Given
                text = f'hookrelay:\n  outbox:\n    enabled: true\n    scheduling-enabled: {value}\n'

                # When
                findings = self.scan(BASE, text)

                # Then
                self.assertEqual([(BASE, 4, 'test-flag')], findings)

    def test_givenSchedulingDisabledAsDeployVariable_whenChecked_thenViolation(self):
        # Given
        text = 'services:\n  backend:\n    environment:\n      HOOKRELAY_OUTBOX_SCHEDULING_ENABLED: "false"\n'

        # When
        findings = self.scan(DEPLOY, text)

        # Then
        self.assertEqual([(DEPLOY, 4, 'test-flag')], findings)

    def test_givenLocalProfileFile_whenChecked_thenNotScanned(self):
        # Given: application-local.yml may hold laptop-only values
        text = 'hookrelay:\n  outbox:\n    scheduling-enabled: false\n'

        # When
        findings = self.scan(LOCAL, text)

        # Then
        self.assertEqual([], findings)

    # ==================== ACTUATOR AND ERROR TESTS ====================

    def test_givenForbiddenExposure_whenChecked_thenViolation(self):
        for block in ('        include: "*"\n',
                      '        include: health,env\n',
                      '        include: [health, heapdump]\n',
                      '        include:\n          - health\n          - threaddump\n'):
            with self.subTest(block=block):
                # Given
                text = 'management:\n  endpoints:\n    web:\n      exposure:\n' + block

                # When
                findings = self.scan(PROD, text)

                # Then
                self.assertEqual(['actuator-exposure'], [rule for _, _, rule in findings])

    def test_givenAllowedExposure_whenChecked_thenNoViolation(self):
        # Given
        text = 'management:\n  endpoints:\n    web:\n      exposure:\n        include: health,prometheus,info\n'

        # When
        findings = self.scan(BASE, text)

        # Then
        self.assertEqual([], findings)

    def test_givenShowDetailsAlways_whenChecked_thenViolationOnlyOutsideBaseConfig(self):
        # Given: ruling X-17 allows details on the private port in the base configuration
        text = 'management:\n  endpoint:\n    health:\n      show-details: always\n'

        for relative, expected in ((BASE, []),
                                   (PROD, [(PROD, 4, 'health-details')]),
                                   ('deploy/app.yml', [('deploy/app.yml', 4, 'health-details')])):
            with self.subTest(file=relative):
                # When
                findings = self.scan_alone(relative, text)

                # Then
                self.assertEqual(expected, findings)

    def test_givenStacktraceAlways_whenChecked_thenViolation(self):
        for value in ('always', 'on_param'):
            with self.subTest(value=value):
                # Given
                text = f'server:\n  error:\n    include-stacktrace: {value}\n'

                # When
                findings = self.scan(BASE, text)

                # Then
                self.assertEqual([(BASE, 3, 'error-stacktrace')], findings)

    # ==================== TOMCAT HARDENING TESTS ====================

    def test_givenTomcatDehardeningValue_whenChecked_thenViolation(self):
        for key, value in (('encoded-solidus-handling', 'decode'),
                           ('encoded-solidus-handling', 'passthrough'),
                           ('allow-backslash', 'true'),
                           ('allow-trace', 'true')):
            with self.subTest(key=key, value=value):
                # Given
                text = f'hookrelay:\n  http:\n    tomcat:\n      {key}: {value}\n'

                # When
                findings = self.scan(BASE, text)

                # Then
                self.assertEqual([(BASE, 4, 'tomcat-dehardening')], findings)

    def test_givenTomcatDehardeningVariable_whenChecked_thenViolation(self):
        # Given
        text = 'services:\n  backend:\n    environment:\n      - HOOKRELAY_HTTP_TOMCAT_ALLOW_TRACE=true\n'

        # When
        findings = self.scan(DEPLOY, text)

        # Then
        self.assertEqual([(DEPLOY, 4, 'tomcat-dehardening')], findings)

    def test_givenPinnedTomcatValues_whenChecked_thenNoViolation(self):
        # Given
        text = ('hookrelay:\n  http:\n    tomcat:\n      encoded-solidus-handling: reject\n'
                '      allow-backslash: false\n      allow-trace: false # pinned\n')

        # When
        findings = self.scan(BASE, text)

        # Then
        self.assertEqual([], findings)

    # ==================== PARSER TESTS ====================

    def test_givenCommentsAndBlockScalars_whenChecked_thenIgnored(self):
        # Given: forbidden fragments only inside comments and block-scalar content
        text = ('# scheduling-enabled: false\n'
                'groups:\n'
                '  - name: example\n'
                '    rules:\n'
                '      - alert: Example\n'
                '        annotations:\n'
                '          description: |\n'
                '            allow-trace: true\n'
                '            SPRING_PROFILES_ACTIVE: local\n'
                '        expr: up == 0 # allow-backslash: true\n')

        # When
        findings = self.scan('deploy/alerts/example.yml', text)

        # Then
        self.assertEqual([], findings)

    # ==================== DOCUMENTATION COVERAGE TESTS ====================

    def test_givenUndocumentedHookrelayKey_whenChecked_thenViolation(self):
        # Given
        self.write(BASE, 'hookrelay:\n  outbox:\n    enabled: true\n  http:\n    max-request-bytes: 1\n')
        self.write('docs/configuration.md', '| `hookrelay.outbox.enabled` | ... |\n')

        # When
        _, findings = hygiene.scan(self.root)

        # Then
        self.assertEqual([(BASE, 5, 'undocumented-key')],
                         [(path, line, rule) for path, line, rule, _ in findings])

    # ==================== REPOSITORY AND COMMAND-LINE TESTS ====================

    def test_givenCurrentRepository_whenChecked_thenNoViolation(self):
        # Given / When
        files, findings = hygiene.scan(hygiene.DEFAULT_ROOT)

        # Then
        self.assertEqual([], findings)
        self.assertIn(BASE, files)
        self.assertIn(PROD, files)
        self.assertNotIn(LOCAL, files)

    def test_givenViolation_whenMainRuns_thenExitOneWithFileAndLine(self):
        # Given
        self.write(DEPLOY, 'services:\n  backend:\n    environment:\n      SPRING_PROFILES_ACTIVE: local\n')
        output = io.StringIO()

        # When
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(io.StringIO()):
            status = hygiene.main(['--root', str(self.root)])

        # Then
        self.assertEqual(1, status)
        self.assertIn(f'{DEPLOY}:4: local-profile:', output.getvalue())

    def test_givenCleanTree_whenMainRuns_thenExitZero(self):
        # Given
        self.write(PROD, 'server:\n  forward-headers-strategy: framework\n')

        # When
        with contextlib.redirect_stdout(io.StringIO()):
            status = hygiene.main(['--root', str(self.root)])

        # Then
        self.assertEqual(0, status)


if __name__ == '__main__':
    unittest.main()
