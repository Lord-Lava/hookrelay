"""Tests for scripts/marketing-site-sbom.sh (step MW.2 of the marketing website plan, SEC-13).

As scripts/test_docs_site_sbom.py: the script runs in a throwaway copy of the repository layout with
a fake `docker` first on PATH, which records its arguments and writes the inventory the test supplies
into the /output mount, so the tests prove the Trivy invocation and every failure rule without
Docker or Trivy.
"""
import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name('marketing-site-sbom.sh')
SCANNER = ('aquasec/trivy:0.76.2@sha256:'
           '8f6bb947dbc528902e11f2f5be52f7b519f6a39d5d148f41166f2040499768fb')
FAKE_DOCKER = '''#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$FAKE_DOCKER_LOG"
for argument in "$@"; do
  case "$argument" in *:/output) output=${argument%:/output} ;; esac
done
if [ -n "${FAKE_SBOM_FILE:-}" ]; then
  cp "$FAKE_SBOM_FILE" "$output/marketing-site-sbom.cdx.json"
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


ASTRO = library('astro')


class MarketingSiteSbomTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        root = Path(self.directory.name)
        self.repo = root / 'repo'
        (self.repo / 'scripts').mkdir(parents=True)
        (self.repo / 'marketing-site' / 'node_modules').mkdir(parents=True)
        shutil.copy(SCRIPT, self.repo / 'scripts' / 'marketing-site-sbom.sh')
        bin_dir = root / 'bin'
        bin_dir.mkdir()
        (bin_dir / 'docker').write_text(FAKE_DOCKER)
        (bin_dir / 'docker').chmod(0o755)
        self.log = root / 'docker.log'
        self.sbom = root / 'sbom.json'
        self.environment = dict(os.environ, PATH=f'{bin_dir}{os.pathsep}{os.environ["PATH"]}',
                                FAKE_DOCKER_LOG=str(self.log), HOOKRELAY_TRIVY_CACHE_DIR=str(root / 'cache'))

    def tearDown(self):
        self.directory.cleanup()

    def run_script(self, document=None, cwd=None, **fake):
        environment = dict(self.environment, **fake)
        if document is not None:
            self.sbom.write_text(json.dumps(document), encoding='utf-8')
            environment['FAKE_SBOM_FILE'] = str(self.sbom)
        result = subprocess.run(['bash', str(self.repo / 'scripts' / 'marketing-site-sbom.sh')], cwd=cwd or self.repo,
                                env=environment, capture_output=True, text=True, timeout=60)
        calls = self.log.read_text().splitlines() if self.log.exists() else []
        return result.returncode, calls, result.stdout + result.stderr

    # ==================== INVOCATION TESTS ====================

    def test_givenInstalledTree_whenRunFromMarketingSite_thenPinnedTrivyWritesInventory(self):
        # When
        status, calls, output = self.run_script(inventory(ASTRO, library('yaml')), cwd=self.repo / 'marketing-site')

        # Then
        self.assertEqual(0, status, output)
        self.assertEqual(1, len(calls))
        self.assertIn(f'{self.repo}/marketing-site:/input/marketing-site:ro', calls[0])
        self.assertIn(f'{SCANNER} fs --cache-dir /cache --format cyclonedx', calls[0])
        self.assertIn('--skip-dirs /input/marketing-site/dist --skip-dirs /input/marketing-site/build', calls[0])
        self.assertIn('2 library components, all with licences', output)
        self.assertTrue((self.repo / 'marketing-site/build/reports/marketing-site-sbom.cdx.json').is_file())

    # ==================== FAILURE TESTS ====================

    def test_givenNoNodeModules_whenRun_thenFailsBeforeScanning(self):
        # Given
        (self.repo / 'marketing-site' / 'node_modules').rmdir()

        # When
        status, calls, output = self.run_script(inventory(ASTRO))

        # Then
        self.assertEqual(1, status)
        self.assertEqual([], calls)
        self.assertIn('npm ci --ignore-scripts', output)

    def test_givenInventoryProblems_whenRun_thenFails(self):
        cases = {
            'no astro component': (inventory(library('yaml')), 'no astro component'),
            'library without licences': (inventory(ASTRO, library('left-pad', licences=())), 'without licences: left-pad@1.0.0'),
        }
        for case, (document, message) in cases.items():
            with self.subTest(case):
                # When
                status, _, output = self.run_script(document)

                # Then
                self.assertNotEqual(0, status)
                self.assertIn(message, output)

    def test_givenScannerWritesNothingOrFails_whenRun_thenFails(self):
        self.assertNotEqual(0, self.run_script()[0])
        self.assertNotEqual(0, self.run_script(inventory(ASTRO), FAKE_DOCKER_STATUS='1')[0])


if __name__ == '__main__':
    unittest.main()
