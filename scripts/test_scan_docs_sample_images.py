"""Tests for scripts/scan-docs-sample-images.sh and docs-site/sample-images.trivyignore.yaml (step DD.1).

The script runs in a throwaway copy of the repository layout with fakes first on PATH: `node`
prints the image list that FAKE_IMAGES supplies (in place of `run-samples.ts --print-images`),
`docker` answers `image inspect` and `pull` from FAKE_PRESENT and FAKE_PULL_FAILURES, and
scripts/scan-containers.sh is replaced by a stub that records the image, report name and ignore file
it was given and fails for FAKE_SCAN_FAILS. So the tests prove which images are gated, with which
ignore file, the pull retries and every failure rule without Docker or Trivy. The ignore-file tests
read the committed file: every entry is version-scoped, expires within the bounded window, is
recorded in docs/dependency-review.md, and every pinned sample image is named in its header.
"""
import datetime
import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
SCRIPT = Path(__file__).with_name('scan-docs-sample-images.sh')
IGNORE_FILE = REPOSITORY / 'docs-site' / 'sample-images.trivyignore.yaml'
RUN_SAMPLES = REPOSITORY / 'docs-site' / 'scripts' / 'run-samples.ts'
RECORD = REPOSITORY / 'docs' / 'dependency-review.md'
# Same review window as the deploy exceptions (scripts/test_scan_containers.py, MAX_EXCEPTION_DAYS).
MAX_EXCEPTION_DAYS = 92
DIGEST = 'a' * 64
NODE = f'node:26.15.0-alpine3.25@sha256:{DIGEST}'
GO = f'golang:1.27.5-alpine3.25@sha256:{"b" * 64}'
TEMURIN = f'eclipse-temurin:25.0.5_8-jdk-noble@sha256:{"c" * 64}'
FAKE_NODE = '''#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$FAKE_LOG.node"
printf '%s' "$FAKE_IMAGES"
'''
FAKE_DOCKER = '''#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$FAKE_LOG"
case "$1 $2" in
  "image inspect")
    case " ${FAKE_PRESENT:-} " in *" $3 "*) exit 0 ;; esac
    exit 1 ;;
  "pull --quiet")
    count_file="$FAKE_LOG.pulls"
    count=0
    [ -f "$count_file" ] && count=$(wc -l < "$count_file")
    printf '%s\\n' "$3" >> "$count_file"
    [ "$count" -lt "${FAKE_PULL_FAILURES:-0}" ] && exit 1
    exit 0 ;;
esac
exit 64
'''
FAKE_SCAN = '''#!/usr/bin/env bash
printf '%s %s %s\\n' "$HOOKRELAY_IMAGE" "$HOOKRELAY_SCAN_REPORT_NAME" "$HOOKRELAY_TRIVY_IGNORE_FILE" >> "$FAKE_LOG.scans"
case " ${FAKE_SCAN_FAILS:-} " in *" $HOOKRELAY_IMAGE "*) exit 1 ;; esac
exit 0
'''


class ScanDocsSampleImagesTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        root = Path(self.directory.name)
        self.repo = root / 'repo'
        (self.repo / 'scripts').mkdir(parents=True)
        shutil.copy(SCRIPT, self.repo / 'scripts' / SCRIPT.name)
        (self.repo / 'scripts' / 'scan-containers.sh').write_text(FAKE_SCAN)
        (self.repo / 'scripts' / 'scan-containers.sh').chmod(0o755)
        bin_dir = root / 'bin'
        bin_dir.mkdir()
        for name, text in (('node', FAKE_NODE), ('docker', FAKE_DOCKER)):
            (bin_dir / name).write_text(text)
            (bin_dir / name).chmod(0o755)
        self.log = root / 'docker.log'
        self.environment = dict(os.environ, PATH=f'{bin_dir}{os.pathsep}{os.environ["PATH"]}',
                                FAKE_LOG=str(self.log), FAKE_IMAGES=f'{NODE}\n{GO}\n{TEMURIN}\n',
                                HOOKRELAY_PULL_DELAY_1='0', HOOKRELAY_PULL_DELAY_2='0')

    def tearDown(self):
        self.directory.cleanup()

    def run_script(self, *arguments, **fake):
        result = subprocess.run(['bash', str(self.repo / 'scripts' / SCRIPT.name), *arguments],
                                env=dict(self.environment, **fake), capture_output=True, text=True,
                                timeout=60, check=False)
        return result

    def lines(self, suffix):
        path = Path(f'{self.log}{suffix}')
        return path.read_text().splitlines() if path.exists() else []

    # ==================== IMAGE SELECTION TESTS ====================

    def test_givenPinnedSampleImages_whenScanned_thenEachIsGatedWithTheSampleIgnoreFileIntoItsOwnReport(self):
        # Given every image present locally
        # When
        result = self.run_script(FAKE_PRESENT=f'{NODE} {GO} {TEMURIN}')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['docs-site/scripts/run-samples.ts --print-images'], self.lines('.node'))
        self.assertEqual([f'{NODE} docs-sample-node docs-site/sample-images.trivyignore.yaml',
                          f'{GO} docs-sample-golang docs-site/sample-images.trivyignore.yaml',
                          f'{TEMURIN} docs-sample-eclipse-temurin docs-site/sample-images.trivyignore.yaml'],
                         self.lines('.scans'))
        self.assertEqual([], self.lines('.pulls'))

    def test_givenListOption_whenRun_thenPrintsTheReferencesAndScansNothing(self):
        # When
        result = self.run_script('--list')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([NODE, GO, TEMURIN], result.stdout.splitlines())
        self.assertEqual([], self.lines('.scans'))

    def test_givenImageWithoutDigestOrNoImage_whenScanned_thenRefusedBeforeAnyScan(self):
        for images in ('node:26.15.0-alpine3.25\n', f'{NODE}\nnode:26-alpine\n', ''):
            with self.subTest(images=images):
                # When
                result = self.run_script(FAKE_IMAGES=images, FAKE_PRESENT=NODE)

                # Then
                self.assertEqual(1, result.returncode)
                self.assertRegex(result.stderr, 'is not pinned by tag and digest|lists no image')
                self.assertEqual([], self.lines('.scans'))

    # ==================== PULL TESTS ====================

    def test_givenTwoFailedPulls_whenScanned_thenThirdAttemptPullsAndTheImageIsScanned(self):
        # When
        result = self.run_script(FAKE_IMAGES=f'{GO}\n', FAKE_PULL_FAILURES='2')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([GO] * 3, self.lines('.pulls'))
        self.assertEqual(1, len(self.lines('.scans')))

    def test_givenPullThatNeverSucceeds_whenScanned_thenNotVerifiedAndTheOtherImagesStillScanned(self):
        # When
        result = self.run_script(FAKE_IMAGES=f'{GO}\n{NODE}\n', FAKE_PRESENT=NODE, FAKE_PULL_FAILURES='9')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn(f'could not pull {GO} after three attempts (not verified)', result.stderr)
        self.assertEqual([GO] * 3, self.lines('.pulls'))
        self.assertEqual([f'{NODE} docs-sample-node docs-site/sample-images.trivyignore.yaml'], self.lines('.scans'))

    # ==================== GATE TESTS ====================

    def test_givenFindingInOneImage_whenScanned_thenGateFailsAfterScanningEveryImage(self):
        # When
        result = self.run_script(FAKE_PRESENT=f'{NODE} {GO} {TEMURIN}', FAKE_SCAN_FAILS=GO)

        # Then
        self.assertEqual(1, result.returncode)
        self.assertEqual(3, len(self.lines('.scans')))


class SampleIgnoreFileTest(unittest.TestCase):

    def setUp(self):
        text = IGNORE_FILE.read_text(encoding='utf-8')
        self.header = '\n'.join(line for line in text.splitlines() if line.lstrip().startswith('#'))
        self.body = '\n'.join(line for line in text.splitlines() if not line.lstrip().startswith('#'))
        self.entries = re.split(r'(?m)^  - ', self.body)[1:]

    # ==================== SHAPE TESTS ====================

    def test_givenSampleIgnoreFile_whenRead_thenEveryEntryNamesOneAdvisoryAndAnExactPackageVersion(self):
        # Then
        self.assertTrue(self.entries)
        for entry in self.entries:
            advisory = re.match(r'\{?id:\s*([^\s,}]+)', entry).group(1)
            with self.subTest(advisory=advisory):
                self.assertRegex(advisory, r'^(CVE-\d{4}-\d{4,}|GHSA(-[0-9a-z]{4}){3})$')
                self.assertRegex(entry, r'purls:\s*(\*\S+|&\S+\s*\n\s*- pkg:|\n\s*- pkg:)')
                self.assertRegex(entry, r'statement:\s*\S')
        package_urls = re.findall(r'pkg:[^\s,\]]+', self.body)
        self.assertTrue(package_urls)
        for package_url in package_urls:
            self.assertRegex(package_url, r'^pkg:[a-z]+/[^@*?]+@[0-9A-Za-z][^*?]*$')
        for paths in re.findall(r'paths:\s*(?:&\S+\s*)?\[([^\]]*)\]', self.body):
            self.assertNotRegex(paths, r'[*?]')

    def test_givenSampleIgnoreFile_whenRead_thenEveryEntryExpiresWithinTheBoundedWindow(self):
        # Given the latest expiry a review may set
        latest = datetime.date.today() + datetime.timedelta(days=MAX_EXCEPTION_DAYS)

        # Then each entry names its own expiry, no further ahead than the window
        for entry in self.entries:
            advisory = re.match(r'\{?id:\s*([^\s,}]+)', entry).group(1)
            with self.subTest(advisory=advisory):
                expiry = re.findall(r'expired_at:\s*(\d{4}-\d{2}-\d{2})\b', entry)
                self.assertEqual(1, len(expiry))
                self.assertLessEqual(datetime.date.fromisoformat(expiry[0]), latest)

    def test_givenSampleIgnoreFile_whenRead_thenEveryAdvisoryIsRecordedInTheDependencyReview(self):
        # Given the record of the sample toolchain images
        record = RECORD.read_text(encoding='utf-8')
        section = record[record.index('### Sample toolchain images'):]
        section = section[:section.find('\n### ', 1)] if '\n### ' in section[1:] else section

        # Then every advisory of the ignore file appears in it
        for entry in self.entries:
            advisory = re.match(r'\{?id:\s*([^\s,}]+)', entry).group(1)
            with self.subTest(advisory=advisory):
                self.assertIn(advisory, section)

    def test_givenPinnedSampleImages_whenIgnoreFileHeaderRead_thenEachImageWithExceptionsIsNamedExactly(self):
        # Given the toolchain images of run-samples.ts
        images = re.findall(r"^\s*[a-z]+: '([^']+@sha256:[0-9a-f]{64})',$", RUN_SAMPLES.read_text(encoding='utf-8'), re.M)

        # Then the header names every pinned reference (a re-pin must come with a new review)
        self.assertEqual(4, len(images))
        for image in images:
            with self.subTest(image=image):
                self.assertIn(image, self.header)


if __name__ == '__main__':
    unittest.main()
