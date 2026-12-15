"""Tests for scripts/marketing-site-secret-scan.sh (step MW.2 of the marketing website plan, SEC-11).

As scripts/test_docs_site_secret_scan.py: the script runs in a throwaway copy of the repository layout with a
fake `docker` first on PATH, which records its arguments and writes the Trivy report the test supplies
into the /reports mount, so the tests prove the Trivy invocation and every failure rule without Docker
or Trivy.
"""
import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name('marketing-site-secret-scan.sh')
SUMMARY = Path(__file__).with_name('trivy-summary.py')
SCANNER = ('aquasec/trivy:0.76.2@sha256:'
           '8f6bb947dbc528902e11f2f5be52f7b519f6a39d5d148f41166f2040499768fb')
FAKE_DOCKER = '''#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$FAKE_DOCKER_LOG"
for argument in "$@"; do
  case "$argument" in *:/reports) reports=${argument%:/reports} ;; esac
done
if [ -n "${FAKE_REPORT_FILE:-}" ]; then
  cp "$FAKE_REPORT_FILE" "$reports/trivy-marketing-site-secrets.json"
fi
exit "${FAKE_DOCKER_STATUS:-0}"
'''


def report(*secrets):
    results = [{'Target': 'index.html', 'Class': 'secret', 'Secrets': list(secrets)}] if secrets else []
    return {'SchemaVersion': 2, 'ArtifactName': '/input/site', 'ArtifactType': 'filesystem', 'Results': results}


SECRET = {'RuleID': 'github-pat', 'Category': 'GitHub', 'Severity': 'CRITICAL', 'Title': 'GitHub Personal Access Token',
          'StartLine': 1, 'EndLine': 1, 'Match': 'REDACTED-IN-FIXTURE'}


class MarketingSiteSecretScanTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        root = Path(self.directory.name)
        self.repo = root / 'repo'
        (self.repo / 'scripts').mkdir(parents=True)
        shutil.copy(SCRIPT, self.repo / 'scripts' / 'marketing-site-secret-scan.sh')
        shutil.copy(SUMMARY, self.repo / 'scripts' / 'trivy-summary.py')
        self.site = self.repo / 'marketing-site' / 'dist'
        self.site.mkdir(parents=True)
        (self.site / 'index.html').write_text('<p>x</p>', encoding='utf-8')
        bin_dir = root / 'bin'
        bin_dir.mkdir()
        (bin_dir / 'docker').write_text(FAKE_DOCKER)
        (bin_dir / 'docker').chmod(0o755)
        self.log = root / 'docker.log'
        self.report = root / 'report.json'
        self.environment = dict(os.environ, PATH=f'{bin_dir}{os.pathsep}{os.environ["PATH"]}',
                                FAKE_DOCKER_LOG=str(self.log), HOOKRELAY_TRIVY_CACHE_DIR=str(root / 'cache'))

    def tearDown(self):
        self.directory.cleanup()

    def run_script(self, document=None, arguments=None, cwd=None, **fake):
        environment = dict(self.environment, **fake)
        if document is not None:
            self.report.write_text(json.dumps(document), encoding='utf-8')
            environment['FAKE_REPORT_FILE'] = str(self.report)
        command = ['bash', str(self.repo / 'scripts' / 'marketing-site-secret-scan.sh')]
        command += [str(self.site)] if arguments is None else arguments
        result = subprocess.run(command, cwd=cwd or self.repo, env=environment, capture_output=True, text=True, timeout=60)
        calls = self.log.read_text().splitlines() if self.log.exists() else []
        return result.returncode, calls, result.stdout + result.stderr

    # ==================== INVOCATION TESTS ====================

    def test_givenBuiltTree_whenScanned_thenPinnedTrivySecretScanOverTheTreeMountedReadOnly(self):
        # When
        status, calls, output = self.run_script(report(), cwd=self.repo / 'marketing-site')

        # Then
        self.assertEqual(0, status, output)
        self.assertEqual(1, len(calls), calls)
        call = calls[0]
        self.assertIn(SCANNER + ' fs --scanners secret', call)
        self.assertIn('--exit-code 1', call)
        self.assertIn(f'-v {self.site.resolve()}:/input/site:ro', call)
        self.assertIn('--output /reports/trivy-marketing-site-secrets.json /input/site', call)
        self.assertTrue((self.repo / 'marketing-site' / 'build' / 'reports' / 'trivy-marketing-site-secrets.json').is_file())

    # ==================== FAILURE TESTS ====================

    def test_givenSecretInTheTree_whenScanned_thenFailsNamingOnlyTheRuleAndThePath(self):
        # When
        status, _, output = self.run_script(report(SECRET), FAKE_DOCKER_STATUS='1')

        # Then
        self.assertEqual(1, status, output)
        self.assertIn('index.html', output)
        self.assertIn('github-pat', output)
        self.assertNotIn('REDACTED-IN-FIXTURE', output)

    def test_givenScannerFailureWithoutReport_whenScanned_thenFails(self):
        # When
        status, _, output = self.run_script(None, FAKE_DOCKER_STATUS='2')

        # Then
        self.assertNotEqual(0, status, output)

    def test_givenNoOrMissingDirectory_whenRun_thenUsageErrorWithoutAScan(self):
        for arguments in ([], [str(self.site / 'missing')], [str(self.site), 'extra']):
            with self.subTest(arguments):
                # When
                status, calls, output = self.run_script(report(), arguments=arguments)

                # Then
                self.assertEqual(2, status, output)
                self.assertEqual([], calls)


if __name__ == '__main__':
    unittest.main()
