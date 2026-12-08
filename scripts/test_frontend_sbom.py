"""Tests for scripts/frontend-sbom.sh (step F.1 of docs/FRONTEND_PLAN.md, H.5).

The script runs in a throwaway copy of the repository layout with a fake `docker` first on PATH,
which records its arguments and writes the inventory the test supplies into the /output mount, so
the tests prove the Trivy invocation and every failure rule without Docker or Trivy.
"""
import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name('frontend-sbom.sh')
SCANNER = ('aquasec/trivy:0.76.2@sha256:'
           '8f6bb947dbc528902e11f2f5be52f7b519f6a39d5d148f41166f2040499768fb')
FAKE_DOCKER = '''#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$FAKE_DOCKER_LOG"
for argument in "$@"; do
  case "$argument" in *:/output) output=${argument%:/output} ;; esac
done
if [ -n "${FAKE_SBOM_FILE:-}" ]; then
  cp "$FAKE_SBOM_FILE" "$output/frontend-sbom.cdx.json"
fi
exit "${FAKE_DOCKER_STATUS:-0}"
'''


def inventory(*components):
    return {'bomFormat': 'CycloneDX', 'specVersion': '1.6', 'components': list(components)}


def library(name, licences=('MIT',), group=None):
    component = {'type': 'library', 'name': name, 'version': '1.0.0'}
    if group:
        component['group'] = group
    if licences:
        component['licenses'] = [{'license': {'name': licence}} for licence in licences]
    return component


NEXT = library('next')
LOCK_APPLICATION = {'type': 'application', 'name': 'package-lock.json'}


class FrontendSbomTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        root = Path(self.directory.name)
        self.repo = root / 'repo'
        (self.repo / 'scripts').mkdir(parents=True)
        (self.repo / 'frontend' / 'node_modules').mkdir(parents=True)
        shutil.copy(SCRIPT, self.repo / 'scripts' / 'frontend-sbom.sh')
        bin_dir = root / 'bin'
        bin_dir.mkdir()
        (bin_dir / 'docker').write_text(FAKE_DOCKER)
        (bin_dir / 'docker').chmod(0o755)
        self.log = root / 'docker.log'
        self.sbom = root / 'sbom.json'
        self.environment = dict(os.environ, PATH=f'{bin_dir}{os.pathsep}{os.environ["PATH"]}',
                                FAKE_DOCKER_LOG=str(self.log),
                                HOOKRELAY_TRIVY_CACHE_DIR=str(root / 'cache'))

    def tearDown(self):
        self.directory.cleanup()

    def run_script(self, document=None, cwd=None, **fake):
        environment = dict(self.environment, **fake)
        if document is not None:
            self.sbom.write_text(json.dumps(document), encoding='utf-8')
            environment['FAKE_SBOM_FILE'] = str(self.sbom)
        result = subprocess.run(['bash', str(self.repo / 'scripts' / 'frontend-sbom.sh')],
                                cwd=cwd or self.repo, env=environment, capture_output=True, text=True,
                                timeout=60)
        calls = self.log.read_text().splitlines() if self.log.exists() else []
        return result.returncode, calls, result.stdout + result.stderr

    # ==================== INVOCATION TESTS ====================

    def test_givenInstalledTree_whenRunFromFrontend_thenPinnedTrivyWritesInventory(self):
        # Given
        document = inventory(LOCK_APPLICATION, NEXT, library('react'), library('swc', group='@next'))

        # When
        status, calls, output = self.run_script(document, cwd=self.repo / 'frontend')

        # Then
        self.assertEqual(0, status, output)
        self.assertEqual(1, len(calls))
        call = calls[0]
        self.assertIn(f'{self.repo}/frontend:/input/frontend:ro', call)
        self.assertIn(f'{SCANNER} fs --cache-dir /cache --format cyclonedx', call)
        self.assertIn('--skip-dirs /input/frontend/node_modules/next/go', call)
        self.assertIn('--output /output/frontend-sbom.cdx.json /input/frontend', call)
        self.assertIn('3 library components, all with licences', output)
        self.assertTrue((self.repo / 'frontend/build/reports/frontend-sbom.cdx.json').is_file())

    # ==================== FAILURE TESTS ====================

    def test_givenNoNodeModules_whenRun_thenFailsBeforeScanning(self):
        # Given
        (self.repo / 'frontend' / 'node_modules').rmdir()

        # When
        status, calls, output = self.run_script(inventory(NEXT))

        # Then
        self.assertEqual(1, status)
        self.assertEqual([], calls)
        self.assertIn('npm ci --ignore-scripts', output)

    def test_givenInventoryProblems_whenRun_thenFails(self):
        cases = {
            'no next component': (inventory(LOCK_APPLICATION, library('react')), 'no next component'),
            'next only as a scoped package': (inventory(library('next', group='@other')), 'no next component'),
            'library without licences': (inventory(NEXT, library('left-pad', licences=())),
                                         'without licences: left-pad@1.0.0'),
        }
        for case, (document, message) in cases.items():
            with self.subTest(case):
                # Given / When
                status, _, output = self.run_script(document)

                # Then
                self.assertNotEqual(0, status)
                self.assertIn(message, output)

    def test_givenScannerWritesNothing_whenRun_thenFails(self):
        # Given / When
        status, _, output = self.run_script()

        # Then
        self.assertNotEqual(0, status)
        self.assertIn('was not written', output)

    def test_givenScannerFails_whenRun_thenFails(self):
        # Given / When
        status, _, _ = self.run_script(inventory(NEXT), FAKE_DOCKER_STATUS='1')

        # Then
        self.assertNotEqual(0, status)

    def test_givenPreviousInventory_whenScannerWritesNothing_thenStaleFileIsNotReused(self):
        # Given
        reports = self.repo / 'frontend' / 'build' / 'reports'
        reports.mkdir(parents=True)
        (reports / 'frontend-sbom.cdx.json').write_text(json.dumps(inventory(NEXT)), encoding='utf-8')

        # When
        status, _, output = self.run_script()

        # Then
        self.assertNotEqual(0, status)
        self.assertIn('was not written', output)


if __name__ == '__main__':
    unittest.main()
