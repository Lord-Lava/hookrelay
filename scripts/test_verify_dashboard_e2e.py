"""Unit tests for scripts/verify-dashboard-e2e.py (step F.3 of docs/FRONTEND_PLAN.md).

The pure helpers: the Playwright image and package versions, the docker run command of each phase,
the backend override of the backend-401 phase, the JUnit totals, the log scan and the log mirror
(with a fake docker first on PATH). The stack itself is exercised by running the script.
"""
import importlib.util
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

SCRIPT = Path(__file__).with_name('verify-dashboard-e2e.py')
_spec = importlib.util.spec_from_file_location('verify_dashboard_e2e', SCRIPT)
e2e = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(e2e)

REPOSITORY = Path(__file__).resolve().parent.parent
JUNIT = '''<?xml version="1.0" encoding="UTF-8"?>
<testsuites tests="4" failures="1" skipped="0" errors="0">
<testsuite name="auth.spec.ts" hostname="chromium" tests="2" failures="1" skipped="0" errors="0">
<testcase name="givenA_whenB_thenC" classname="auth.spec.ts"></testcase>
<testcase name="givenD_whenE_thenF" classname="auth.spec.ts"><failure message="expected">x</failure></testcase>
</testsuite>
<testsuite name="auth.spec.ts" hostname="firefox" tests="2" failures="0" skipped="1" errors="0">
<testcase name="givenA_whenB_thenC" classname="auth.spec.ts"></testcase>
<testcase name="givenD_whenE_thenF" classname="auth.spec.ts"><skipped/></testcase>
</testsuite>
</testsuites>
'''


class VerifyDashboardE2eTest(unittest.TestCase):

    # ==================== VERSIONS ====================

    def test_givenComposeUpFailedBeforeAnyContainer_whenChecked_thenComposeErrorReportedAndRunStops(self):
        # Given: `up` failed and `ps -aq` lists nothing
        started = subprocess.CompletedProcess([], 1, '', 'Error: Pool overlaps with other one on this address space')
        live = mock.Mock()
        live.compose.return_value = subprocess.CompletedProcess([], 0, '', '')
        report = mock.Mock()

        # When / Then
        with self.assertRaises(RuntimeError):
            e2e.require_containers(started, live, report)
        report.check.assert_called_once()
        name, passed, detail = report.check.call_args.args
        self.assertEqual(('e2e-stack-healthy', False), (name, passed))
        self.assertIn('Pool overlaps', detail)
        live.inspect.assert_not_called()

    def test_givenComposeUpFailedWithContainers_whenChecked_thenStatesAreInspectedAsBefore(self):
        # Given: `up` failed but containers exist (an unhealthy service), so their states explain it
        started = subprocess.CompletedProcess([], 1, '', 'dependency failed to start')
        live = mock.Mock()
        live.compose.return_value = subprocess.CompletedProcess([], 0, 'abc123\n', '')
        report = mock.Mock()

        # When
        e2e.require_containers(started, live, report)

        # Then
        report.check.assert_not_called()

    def test_givenPinnedPlaywrightReference_whenVersionRead_thenItsVersion(self):
        # When / Then
        self.assertEqual('1.65.2', e2e.image_version(e2e.PLAYWRIGHT_IMAGE))
        self.assertIsNone(e2e.image_version('mcr.microsoft.com/playwright:v1.65.2-noble'))
        self.assertIsNone(e2e.image_version('mcr.microsoft.com/playwright:latest@sha256:' + 'a' * 64))

    def test_givenRepositoryPins_whenCompared_thenImageVersionEqualsTheLockedPlaywrightPackage(self):
        # Given
        package = json.loads((REPOSITORY / 'frontend' / 'package.json').read_text(encoding='utf-8'))
        lock = json.loads((REPOSITORY / 'frontend' / 'package-lock.json').read_text(encoding='utf-8'))

        # When
        image = e2e.image_version(e2e.PLAYWRIGHT_IMAGE)

        # Then: the browsers of the image are the ones this Playwright release drives
        self.assertEqual(package['devDependencies']['@playwright/test'], image)
        self.assertEqual(lock['packages']['node_modules/@playwright/test']['version'], image)
        self.assertEqual(lock['packages']['node_modules/playwright-core']['version'], image)

    def test_givenFrontendDirectory_whenInstalledPlaywrightRead_thenVersionOrNone(self):
        with tempfile.TemporaryDirectory() as directory:
            # Given
            manifest = Path(directory) / 'node_modules' / '@playwright' / 'test' / 'package.json'

            # When / Then
            self.assertIsNone(e2e.installed_playwright(directory))
            manifest.parent.mkdir(parents=True)
            manifest.write_text('{"name": "@playwright/test", "version": "1.65.2"}')
            self.assertEqual('1.65.2', e2e.installed_playwright(directory))

    # ==================== COMMANDS ====================

    def test_givenEachPhase_whenCommandBuilt_thenPinnedImageInCaddysNamespaceWithoutSecretArguments(self):
        for phase, selection in (('main', ['--grep-invert', '@backend-401']), ('backend-401', ['--grep', '@backend-401'])):
            with self.subTest(phase=phase):
                # When
                command = e2e.playwright_command('caddy0123', '501:20', Path('/repo/frontend'), Path('/s'), Path('/l'),
                                                 Path('/o'), phase)

                # Then
                self.assertEqual(['docker', 'run', '--rm', '--network', 'container:caddy0123', '--user', '501:20'],
                                 command[:7])
                self.assertIn(e2e.PLAYWRIGHT_IMAGE, command)
                self.assertEqual(selection, command[-2:])
                self.assertIn('/repo/frontend:/work:ro', command)
                self.assertIn('/l:/e2e-logs:ro', command)
                self.assertIn(f'HOOKRELAY_E2E_OUTPUT_DIR=/e2e-output/{phase}', command)
                self.assertIn('HOOKRELAY_E2E_ADMIN_PASSWORD_FILE=/e2e-state/admin-password', command)
                self.assertIn('ALL', command[command.index('--cap-drop') + 1])
                self.assertFalse([argument for argument in command if 'PASSWORD=' in argument])

    def test_givenBackend401Phase_whenOverrideRendered_thenOnlyTheBackendAudienceChanges(self):
        # When
        override = json.loads(e2e.backend_override())

        # Then
        self.assertEqual({'services': {'backend': {'environment': {'HOOKRELAY_OIDC_AUDIENCE': e2e.MISMATCHED_AUDIENCE}}}},
                         override)
        self.assertNotEqual('hookrelay-api', e2e.MISMATCHED_AUDIENCE)

    # ==================== REPORTS AND LOGS ====================

    def test_givenPlaywrightJunitReport_whenTotalled_thenOverallAndPerProjectCounts(self):
        with tempfile.TemporaryDirectory() as directory:
            # Given
            path = Path(directory) / 'junit.xml'
            path.write_text(JUNIT)

            # When
            overall, per_project = e2e.junit_totals(path)

        # Then
        self.assertEqual({'tests': 4, 'failures': 1, 'errors': 0, 'skipped': 1}, overall)
        self.assertEqual({'tests': 2, 'failures': 1, 'errors': 0, 'skipped': 0}, per_project['chromium'])
        self.assertEqual({'tests': 2, 'failures': 0, 'errors': 0, 'skipped': 1}, per_project['firefox'])

    def test_givenLogsWithASecretOrAToken_whenScanned_thenLeaksNamed(self):
        # Given
        token = 'eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.c2lnbmF0dXJl'
        texts = {'frontend': 'ready\n', 'caddy': f'{{"uri":"/auth/callback","Authorization":"Bearer {token}"}}',
                 'backend': 'started with password s3cr3t-value'}

        # When
        leaks = e2e.log_leaks(texts, {'test user first password': 's3cr3t-value', 'empty value': ''})

        # Then
        self.assertEqual([('test user first password', 'backend'), ('a token (JWS)', 'caddy')], leaks)
        self.assertEqual([], e2e.log_leaks({'frontend': 'ready'}, {'secret': 'absent'}))

    def test_givenRunningContainer_whenLogMirrored_thenFileHoldsTheWholeLogAndIsReplaced(self):
        with tempfile.TemporaryDirectory() as directory:
            # Given: a fake docker whose logs grow between two copies
            root = Path(directory)
            (root / 'docker').write_text('#!/usr/bin/env bash\ncat "$(dirname "$0")/log"\necho stderr-line >&2\n')
            (root / 'docker').chmod(0o755)
            (root / 'log').write_text('line one\n')
            path = root / 'caddy.log'
            previous = os.environ['PATH']
            os.environ['PATH'] = f'{root}{os.pathsep}{previous}'
            try:
                mirror = e2e.LogMirror('caddy0123', path)

                # When
                mirror.copy()
                first = path.read_text()
                (root / 'log').write_text('line one\nline two\n')
                mirror.copy()
            finally:
                os.environ['PATH'] = previous

            # Then
            self.assertEqual('line one\nstderr-line\n', first)
            self.assertEqual('line one\nline two\nstderr-line\n', path.read_text())
            self.assertFalse((root / 'caddy.log.partial').exists())


if __name__ == '__main__':
    unittest.main()
