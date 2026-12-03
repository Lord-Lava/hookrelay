"""Tests for scripts/scan-containers.sh (CodeRabbit PR #35 X1).

The script runs in a throwaway Git repository with a fake `docker` first on PATH, which records
every call and answers `image save` and `run` without Docker or Trivy. The tests prove which images
are scanned, under which report names and with which gate, and that a finding or an image that
cannot be exported fails the scan. No Docker.
"""
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name('scan-containers.sh')
FAKE_DOCKER = '''#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$FAKE_DOCKER_LOG"
if [ "$1 $2" = "image save" ]; then
  [ "$3" = "${FAKE_DOCKER_MISSING:-}" ] && exit 1
  : > "$5"
  exit 0
fi
case "$*" in *"${FAKE_DOCKER_FINDING:-no-finding}"*) exit 1 ;; esac
exit 0
'''


class ScanContainersTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        root = Path(self.directory.name)
        self.repo = root / 'repo'
        (self.repo / 'scripts').mkdir(parents=True)
        shutil.copy(SCRIPT, self.repo / 'scripts' / 'scan-containers.sh')
        (self.repo / 'README.md').write_text('tracked\n')
        subprocess.run(['git', 'init', '-q', str(self.repo)], check=True)
        subprocess.run(['git', '-C', str(self.repo), 'add', '.'], check=True)
        bin_dir = root / 'bin'
        bin_dir.mkdir()
        (bin_dir / 'docker').write_text(FAKE_DOCKER)
        (bin_dir / 'docker').chmod(0o755)
        self.log = root / 'docker.log'
        self.environment = dict(os.environ, PATH=f'{bin_dir}{os.pathsep}{os.environ["PATH"]}',
                                FAKE_DOCKER_LOG=str(self.log),
                                HOOKRELAY_TRIVY_CACHE_DIR=str(root / 'cache'))

    def tearDown(self):
        self.directory.cleanup()

    def scan(self, *images, **fake):
        environment = dict(self.environment, **fake)
        result = subprocess.run(['bash', str(self.repo / 'scripts' / 'scan-containers.sh'), *images],
                                env=environment, capture_output=True, text=True, timeout=60)
        calls = self.log.read_text().splitlines() if self.log.exists() else []
        return result.returncode, calls, result.stderr

    @staticmethod
    def image_scans(calls):
        return [call for call in calls if ' image --input ' in call]

    # ==================== IMAGE SELECTION TESTS ====================

    def test_given_no_tool_image_when_scanning_then_application_image_and_secrets_only(self):
        # When
        status, calls, _ = self.scan()

        # Then
        self.assertEqual(0, status)
        self.assertEqual(['image save hookrelay-review:local'],
                         [' '.join(call.split()[:3]) for call in calls if call.startswith('image save')])
        self.assertEqual(1, len(self.image_scans(calls)))
        self.assertIn('--output /reports/trivy-image.json', self.image_scans(calls)[0])
        self.assertEqual(1, sum(' fs --scanners secret ' in call for call in calls))

    def test_given_newman_image_when_scanning_then_scanned_with_the_same_gate_into_its_own_report(self):
        # When
        status, calls, _ = self.scan('hookrelay-newman:ci')

        # Then
        self.assertEqual(0, status)
        saved = [call.split()[2] for call in calls if call.startswith('image save')]
        self.assertEqual(['hookrelay-review:local', 'hookrelay-newman:ci'], saved)
        application, newman = self.image_scans(calls)
        self.assertIn('--output /reports/trivy-image-hookrelay-newman-ci.json', newman)
        for scan in (application, newman):
            with self.subTest(scan=scan):
                self.assertIn('--scanners vuln', scan)
                self.assertIn('--severity HIGH,CRITICAL --exit-code 1', scan)
                self.assertNotIn('ignore', scan)

    # ==================== FAILURE TESTS ====================

    def test_given_finding_or_missing_image_when_scanning_tool_image_then_scan_fails(self):
        cases = {'finding in the Newman image': {'FAKE_DOCKER_FINDING': 'trivy-image-hookrelay-newman-ci.json'},
                 'Newman image not built': {'FAKE_DOCKER_MISSING': 'hookrelay-newman:ci'}}
        for label, fake in cases.items():
            with self.subTest(label):
                # Given
                self.log.unlink(missing_ok=True)

                # When
                status, calls, _ = self.scan('hookrelay-newman:ci', **fake)

                # Then: the failure is reported after every other scan ran
                self.assertEqual(1, status)
                self.assertIn('--output /reports/trivy-image.json', self.image_scans(calls)[0])

    def test_given_missing_tool_image_when_scanning_then_message_names_it(self):
        # When
        status, _, stderr = self.scan('hookrelay-newman:ci', FAKE_DOCKER_MISSING='hookrelay-newman:ci')

        # Then
        self.assertEqual(1, status)
        self.assertIn('image hookrelay-newman:ci could not be exported; not scanned', stderr)


if __name__ == '__main__':
    unittest.main()
