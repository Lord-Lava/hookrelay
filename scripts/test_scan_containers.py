"""Tests for scripts/scan-containers.sh (CodeRabbit PR #35 X1; remediation step R8.3 ignore-file rules).

The script runs in a throwaway Git repository with a fake `docker` first on PATH, which records
every call and answers `image save` and `run` without Docker or Trivy. The tests prove which images
are scanned, under which report names and with which gate, and that a finding or an image that
cannot be exported fails the scan. Like Trivy, the fake writes each --format json report: an empty
one, or FAKE_DOCKER_REPORT for the run that FAKE_DOCKER_FINDING selects, so the tests also prove the
log summary of scripts/trivy-summary.py. No Docker.
"""
import datetime
import json
import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name('scan-containers.sh')
SUMMARY_SCRIPT = Path(__file__).with_name('trivy-summary.py')
REPOSITORY = Path(__file__).resolve().parent.parent
NEWMAN_IGNORE_FILE = 'postman/newman/trivyignore.yaml'
# `$*` joins the arguments with spaces, so the empty --ignorefile argument shows as two spaces.
IGNORE_DISABLED = '--ignorefile  --show-suppressed --format'
FAKE_DOCKER = '''#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$FAKE_DOCKER_LOG"
if [ "$1 $2" = "image save" ]; then
  [ "$3" = "${FAKE_DOCKER_MISSING:-}" ] && exit 1
  : > "$5"
  exit 0
fi
reports='' output='' format='' previous=''
for argument in "$@"; do
  case "$argument" in *:/reports) reports=${argument%:/reports} ;; esac
  [ "$previous" = --output ] && output=${argument#/reports/}
  [ "$previous" = --format ] && format=$argument
  previous=$argument
done
case "$*" in *"${FAKE_DOCKER_FINDING:-no-finding}"*)
  [ "$format" = json ] && printf '%s' "$FAKE_DOCKER_REPORT" > "$reports/$output"
  exit 1 ;;
esac
# A scanner that ends without writing its report (FAKE_DOCKER_NO_REPORT selects the run).
case "$*" in *"${FAKE_DOCKER_NO_REPORT:-no-such-run}"*) exit 0 ;; esac
case "$format" in
  cyclonedx) printf '{}' > "$reports/$output" ;;
  json) printf '{"SchemaVersion": 2, "Results": []}' > "$reports/$output" ;;
esac
exit 0
'''
FINDING_REPORT = json.dumps({'SchemaVersion': 2, 'Results': [{
    'Target': 'usr/bin/caddy', 'Class': 'lang-pkgs',
    'Vulnerabilities': [{'VulnerabilityID': 'CVE-2026-116591', 'PkgName': 'github.com/klauspost/compress',
                         'InstalledVersion': 'v1.20.1', 'FixedVersion': '1.20.2', 'Severity': 'HIGH'}]}]})
SYNTHETIC_SECRET = 'synthetic-value-not-a-credential-0123456789'
SECRET_REPORT = json.dumps({'SchemaVersion': 2, 'Results': [{
    'Target': 'deploy/example.yml', 'Class': 'secret',
    'Secrets': [{'RuleID': 'github-pat', 'Severity': 'CRITICAL', 'Title': 'GitHub Personal Access Token',
                 'Match': f'token: {SYNTHETIC_SECRET}', 'StartLine': 1, 'EndLine': 1}]}]})


class ScanContainersTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        root = Path(self.directory.name)
        self.repo = root / 'repo'
        (self.repo / 'scripts').mkdir(parents=True)
        shutil.copy(SCRIPT, self.repo / 'scripts' / 'scan-containers.sh')
        shutil.copy(SUMMARY_SCRIPT, self.repo / 'scripts' / 'trivy-summary.py')
        (self.repo / 'README.md').write_text('tracked\n')
        subprocess.run(['git', 'init', '-q', str(self.repo)], check=True)
        subprocess.run(['git', '-C', str(self.repo), 'add', '.'], check=True)
        bin_dir = root / 'bin'
        bin_dir.mkdir()
        (bin_dir / 'docker').write_text(FAKE_DOCKER)
        (bin_dir / 'docker').chmod(0o755)
        self.log = root / 'docker.log'
        self.environment = dict(os.environ, PATH=f'{bin_dir}{os.pathsep}{os.environ["PATH"]}',
                                FAKE_DOCKER_LOG=str(self.log), FAKE_DOCKER_REPORT=FINDING_REPORT,
                                HOOKRELAY_TRIVY_CACHE_DIR=str(root / 'cache'))

    def tearDown(self):
        self.directory.cleanup()

    def scan(self, *images, **fake):
        environment = dict(self.environment, **fake)
        result = subprocess.run(['bash', str(self.repo / 'scripts' / 'scan-containers.sh'), *images],
                                env=environment, capture_output=True, text=True, timeout=60)
        calls = self.log.read_text().splitlines() if self.log.exists() else []
        self.stdout = result.stdout
        return result.returncode, calls, result.stderr

    @staticmethod
    def image_scans(calls):
        return [call for call in calls if ' image --input ' in call and ' --scanners vuln ' in call]

    @staticmethod
    def sbom_runs(calls):
        return [call for call in calls if ' image --input ' in call and '--format cyclonedx' in call]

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
        self.assertEqual(1, len(self.sbom_runs(calls)))
        self.assertIn('--output /reports/trivy-image-sbom.cdx.json', self.sbom_runs(calls)[0])

    def test_given_release_image_when_scanning_then_that_image_is_scanned_and_inventoried(self):
        # When
        status, calls, _ = self.scan(HOOKRELAY_IMAGE='ghcr.io/example/hookrelay:1.2.3')

        # Then
        self.assertEqual(0, status)
        self.assertEqual(['ghcr.io/example/hookrelay:1.2.3'],
                         [call.split()[2] for call in calls if call.startswith('image save')])
        self.assertEqual(1, len(self.sbom_runs(calls)))

    def test_given_newman_image_when_scanning_then_scanned_with_the_same_gate_into_its_own_report(self):
        # When
        status, calls, _ = self.scan('hookrelay-newman:ci')

        # Then
        self.assertEqual(0, status)
        saved = [call.split()[2] for call in calls if call.startswith('image save')]
        self.assertEqual(['hookrelay-review:local', 'hookrelay-newman:ci'], saved)
        self.assertEqual(1, len(self.sbom_runs(calls)), 'only the application image gets an SBOM')
        application, newman = self.image_scans(calls)
        self.assertIn('--output /reports/trivy-image-hookrelay-newman-ci.json', newman)
        for scan in (application, newman):
            with self.subTest(scan=scan):
                self.assertIn('--scanners vuln', scan)
                self.assertIn('--severity HIGH,CRITICAL --exit-code 1', scan)
                self.assertIn(IGNORE_DISABLED, scan)

    def test_given_tracked_ignore_file_when_scanning_tool_image_then_only_that_scan_loads_it(self):
        # Given
        ignore_file = self.repo / NEWMAN_IGNORE_FILE
        ignore_file.parent.mkdir(parents=True)
        ignore_file.write_text('vulnerabilities: []\n')
        subprocess.run(['git', '-C', str(self.repo), 'add', NEWMAN_IGNORE_FILE], check=True)

        # When
        status, calls, _ = self.scan(f'hookrelay-newman:ci={NEWMAN_IGNORE_FILE}')

        # Then
        self.assertEqual(0, status)
        application, newman = self.image_scans(calls)
        self.assertIn(IGNORE_DISABLED, application)
        self.assertIn(f'--ignorefile /input/source/{NEWMAN_IGNORE_FILE} --show-suppressed ', newman)
        self.assertIn('--output /reports/trivy-image-hookrelay-newman-ci.json', newman)

    def test_given_report_name_when_scanning_then_reports_are_named_and_other_reports_kept(self):
        # Given: a report of an earlier scan in the same job
        reports = self.repo / 'backend' / 'build' / 'reports'
        reports.mkdir(parents=True)
        (reports / 'trivy-image.json').write_text('{}')

        # When
        status, calls, _ = self.scan(HOOKRELAY_IMAGE='caddy:2.11.9-alpine', HOOKRELAY_SCAN_REPORT_NAME='deploy-caddy')

        # Then
        self.assertEqual(0, status)
        self.assertIn('--output /reports/trivy-deploy-caddy.json', self.image_scans(calls)[0])
        self.assertIn('--output /reports/trivy-deploy-caddy-sbom.cdx.json', self.sbom_runs(calls)[0])
        self.assertTrue((reports / 'trivy-image.json').exists())

    def test_given_invalid_report_name_when_scanning_then_refused_before_any_scan(self):
        # When
        status, calls, stderr = self.scan(HOOKRELAY_SCAN_REPORT_NAME='../x')

        # Then
        self.assertEqual(2, status)
        self.assertEqual([], calls)
        self.assertIn('HOOKRELAY_SCAN_REPORT_NAME must match', stderr)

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

    def test_given_untracked_ignore_file_when_scanning_tool_image_then_not_scanned_and_fails(self):
        # Given: the file exists in the working tree but is not tracked, so it is not reviewed
        ignore_file = self.repo / NEWMAN_IGNORE_FILE
        ignore_file.parent.mkdir(parents=True)
        ignore_file.write_text('vulnerabilities: []\n')

        # When
        status, calls, stderr = self.scan(f'hookrelay-newman:ci={NEWMAN_IGNORE_FILE}')

        # Then
        self.assertEqual(1, status)
        self.assertEqual(['hookrelay-review:local'],
                         [call.split()[2] for call in calls if call.startswith('image save')])
        self.assertIn(f'ignore file {NEWMAN_IGNORE_FILE} for hookrelay-newman:ci is not a tracked file',
                      stderr)

    # ==================== LOG SUMMARY TESTS ====================

    def test_given_clean_scans_when_scanning_then_log_counts_each_report_and_scan_passes(self):
        # When
        status, _, _ = self.scan()

        # Then
        self.assertEqual(0, status)
        self.assertIn('trivy-summary: tracked files: 0 unsuppressed finding(s), 0 suppressed '
                      '(listed in trivy-secrets.json)', self.stdout)
        self.assertIn('trivy-summary: hookrelay-review:local: 0 unsuppressed finding(s), 0 suppressed '
                      '(listed in trivy-image.json)', self.stdout)
        self.assertNotIn('FINDING', self.stdout)

    def test_given_vulnerability_in_deploy_image_when_scanning_then_log_names_image_advisory_and_versions(self):
        # Given
        image = 'caddy:2.11.9-alpine@sha256:' + 'a' * 64

        # When
        status, _, _ = self.scan(HOOKRELAY_IMAGE=image, HOOKRELAY_SCAN_REPORT_NAME='deploy-caddy',
                                 FAKE_DOCKER_FINDING='--output /reports/trivy-deploy-caddy.json')

        # Then
        self.assertEqual(1, status)
        self.assertIn(f'FINDING {image} usr/bin/caddy CVE-2026-116591 HIGH github.com/klauspost/compress '
                      'v1.20.1 -> 1.20.2\n', self.stdout)

    def test_given_secret_finding_when_scanning_then_log_shows_rule_and_path_but_no_secret(self):
        # When
        status, _, stderr = self.scan(FAKE_DOCKER_FINDING='--output /reports/trivy-secrets.json',
                                      FAKE_DOCKER_REPORT=SECRET_REPORT)

        # Then: the image scans still ran, and the log names the rule and the file only
        self.assertEqual(1, status)
        self.assertIn('FINDING tracked files deploy/example.yml secret rule github-pat\n', self.stdout)
        self.assertIn('trivy-summary: hookrelay-review:local: 0 unsuppressed finding(s)', self.stdout)
        self.assertNotIn(SYNTHETIC_SECRET, self.stdout + stderr)

    def test_given_scanner_writes_no_report_when_scanning_then_scan_fails_as_not_verified(self):
        # When: the vulnerability scan of the image ends with status 0 but without its report
        status, _, stderr = self.scan(FAKE_DOCKER_NO_REPORT='--output /reports/trivy-image.json')

        # Then
        self.assertEqual(1, status)
        self.assertIn('trivy-summary: hookrelay-review:local: cannot read the report trivy-image.json', stderr)
        self.assertIn('not verified', stderr)


class NewmanIgnoreFileTest(unittest.TestCase):
    """The committed ignore file stays within the approved exception record."""

    # ==================== RECORD CONSISTENCY TESTS ====================

    def test_given_committed_ignore_file_when_read_then_every_entry_is_recorded_and_expires(self):
        # Given
        entries = (REPOSITORY / NEWMAN_IGNORE_FILE).read_text().split('\n  - id: ')[1:]
        record = (REPOSITORY / 'docs' / 'dependency-review.md').read_text()

        # Then
        self.assertTrue(entries)
        for entry in entries:
            advisory = entry.split('\n', 1)[0].strip()
            with self.subTest(advisory=advisory):
                self.assertIn(advisory, record)
                self.assertRegex(entry, r'\n    purls:\n      - pkg:npm/\S+@\d')
                self.assertIn('\n    statement: ', entry)
                expiry = re.search(r'\n    expired_at: (\d{4}-\d{2}-\d{2})', entry)
                self.assertIsNotNone(expiry)
                self.assertLessEqual(expiry.group(1), '2027-03-03')



SCAN_SCRIPT = REPOSITORY / 'scripts' / 'scan-containers.sh'
DEPLOY_IGNORE_FILE = REPOSITORY / 'deploy' / 'trivyignore.yaml'
POSTGRES_IGNORE_FILE = REPOSITORY / 'deploy' / 'postgres' / 'trivyignore.yaml'
KEYCLOAK_IGNORE_FILE = REPOSITORY / 'deploy' / 'keycloak' / 'trivyignore.yaml'
DOCKER_STUB_EXIT = 97
# Longest time an entry of deploy/trivyignore.yaml may run before its next review (about a quarter;
# pip's vendored-package entries, reviewed on 2026-12-04, expire on 2027-03-04).
MAX_EXCEPTION_DAYS = 92


def run_scan(image, ignore_file):
    with tempfile.TemporaryDirectory() as stub_directory:
        docker = Path(stub_directory) / 'docker'
        docker.write_text(f'#!/bin/sh\nexit {DOCKER_STUB_EXIT}\n')
        docker.chmod(0o755)
        environment = {
            'PATH': f'{stub_directory}{os.pathsep}{os.environ["PATH"]}',
            'HOME': stub_directory,
            'HOOKRELAY_IMAGE': image,
            'HOOKRELAY_TRIVY_IGNORE_FILE': ignore_file,
        }
        return subprocess.run(['bash', str(SCAN_SCRIPT)], env=environment, capture_output=True,
                              text=True, timeout=60, check=False)


class ScanIgnoreFileTest(unittest.TestCase):

    # ==================== APPLICATION IMAGE ====================

    def test_givenHookRelayImage_whenScannedWithAnIgnoreFile_thenRefusedBeforeScanning(self):
        for image in ('hookrelay-review:local', 'ghcr.io/lord-lava/hookrelay:v0.1.0',
                      'ghcr.io/lord-lava/hookrelay@sha256:' + 'a' * 64):
            with self.subTest(image=image):
                # Given an application image and the reviewed deploy ignore file
                # When the scan starts
                result = run_scan(image, 'deploy/trivyignore.yaml')

                # Then it stops before Docker with the refusal
                self.assertEqual(2, result.returncode, result.stderr)
                self.assertIn('never scanned with an ignore file', result.stderr)

    def test_givenRepackagedOfficialImage_whenScannedWithItsIgnoreFile_thenNotRefused(self):
        for repository, ignore_file in (('hookrelay-postgres', 'deploy/postgres/trivyignore.yaml'),
                                        ('hookrelay-keycloak', 'deploy/keycloak/trivyignore.yaml')):
            for image in (f'{repository}:local', f'ghcr.io/lord-lava/{repository}:v0.1.0',
                          f'ghcr.io/lord-lava/{repository}@sha256:' + 'a' * 64):
                with self.subTest(image=image):
                    # Given the database or sign-in image and its tracked, reviewed ignore file
                    # When the scan starts
                    result = run_scan(image, ignore_file)

                    # Then it is not refused (the stub docker then fails the scan itself)
                    self.assertNotIn('never scanned with an ignore file', result.stderr)
                    self.assertNotEqual(2, result.returncode, result.stderr)

    # ==================== IGNORE FILE PROVENANCE ====================

    def test_givenUntrackedIgnoreFile_whenScanned_thenRefusedBeforeScanning(self):
        # Given a third-party image and an ignore file that is not tracked by Git
        # When the scan starts
        result = run_scan('caddy:2.11.9-alpine', 'deploy/not-a-reviewed-file.yaml')

        # Then it stops before Docker with the refusal
        self.assertEqual(2, result.returncode, result.stderr)
        self.assertIn('is not a tracked file', result.stderr)

    # ==================== DEPLOY IGNORE FILE SHAPE ====================

    def test_givenDeployIgnoreFile_whenRead_thenEveryEntryIsVersionScopedAndExpires(self):
        for ignore_file in (DEPLOY_IGNORE_FILE, POSTGRES_IGNORE_FILE, KEYCLOAK_IGNORE_FILE):
            with self.subTest(ignore_file=ignore_file.name, directory=ignore_file.parent.name):
                self.assertVersionScopedAndExpiring(ignore_file)

    def assertVersionScopedAndExpiring(self, ignore_file):
        # Given the reviewed exceptions of a deployed image
        text = ignore_file.read_text(encoding='utf-8')
        body = '\n'.join(line for line in text.splitlines() if not line.lstrip().startswith('#'))

        # When its entries, package URLs and expiry dates are read
        identifiers = re.findall(r'(?m)^\s*-\s*\{?id:\s*([^\s,}]+)', body)
        expiries = re.findall(r'expired_at:\s*(\d{4}-\d{2}-\d{2})\b', body)
        package_urls = re.findall(r'pkg:[^\s,\]]+', body)
        path_lists = re.findall(r'paths:\s*(?:&\S+\s*)?\[([^\]]*)\]', body)

        # Then every entry names one advisory and expires, every package URL names a version, and
        # no path is a glob
        self.assertTrue(identifiers)
        self.assertEqual(len(identifiers), len(expiries))
        for identifier in identifiers:
            self.assertRegex(identifier, r'^(CVE-\d{4}-\d{4,}|GHSA(-[0-9a-z]{4}){3})$')
        self.assertTrue(package_urls)
        for package_url in package_urls:
            self.assertRegex(package_url, r'^pkg:[a-z]+/[^@*?]+@[0-9A-Za-z][^*?]*$')
        for paths in path_lists:
            self.assertNotRegex(paths, r'[*?]')

    def test_given_deploy_ignore_file_when_read_then_every_entry_expires_within_the_bounded_window(self):
        # Given every entry of the deploy ignore file, block (`- id:`) and flow (`- {id: ...}`) form
        body = '\n'.join(line for line in DEPLOY_IGNORE_FILE.read_text(encoding='utf-8').splitlines()
                         if not line.lstrip().startswith('#'))
        entries = re.split(r'(?m)^  - ', body)[1:]
        latest = datetime.date.today() + datetime.timedelta(days=MAX_EXCEPTION_DAYS)

        # Then each names its own expiry, no further ahead than the window (an upper bound only:
        # the time left only shrinks, and Trivy reports an expired entry's finding again)
        self.assertTrue(entries)
        for entry in entries:
            advisory = re.match(r'\{?id:\s*([^\s,}]+)', entry).group(1)
            with self.subTest(advisory=advisory):
                expiry = re.findall(r'expired_at:\s*(\d{4}-\d{2}-\d{2})\b', entry)
                self.assertEqual(1, len(expiry))
                self.assertLessEqual(datetime.date.fromisoformat(expiry[0]), latest)

    def test_given_caddy_compress_entry_when_read_then_it_stays_scoped_to_the_caddy_binary(self):
        # Given the CVE-2026-116591 entry (docs/dependency-review.md, "Caddy zstd advisory")
        text = DEPLOY_IGNORE_FILE.read_text(encoding='utf-8')
        entry = re.search(r'(?ms)^  - id: CVE-2026-116591\n(.*?)(?=^  - |\Z)', text)

        # Then it still names the binary and the exact package version it was reviewed against
        self.assertIsNotNone(entry)
        self.assertRegex(entry.group(1), r'(?m)^    paths: \[usr/bin/caddy\]$')
        self.assertRegex(entry.group(1), r'(?m)^      - pkg:golang/github\.com/klauspost/compress@v1\.20\.1$')


if __name__ == '__main__':
    unittest.main()
