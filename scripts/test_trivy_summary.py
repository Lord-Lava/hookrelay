"""Tests for scripts/trivy-summary.py (the log summary of scripts/scan-containers.sh's Trivy gates).

The fixtures have the shape Trivy 0.76.2 writes with --format json --show-suppressed: unsuppressed
vulnerabilities and secrets under Results[].Vulnerabilities and Results[].Secrets, suppressed ones
under Results[].ExperimentalModifiedFindings (the Caddy report of CI run 48807544428 has this shape).
Every secret value below is synthetic.
"""
import importlib.util
import io
import json
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path

SCRIPT = Path(__file__).with_name('trivy-summary.py')
_spec = importlib.util.spec_from_file_location('trivy_summary', SCRIPT)
trivy_summary = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(trivy_summary)

IMAGE = 'caddy:2.11.9-alpine@sha256:' + 'a' * 64
SYNTHETIC_SECRET = 'synthetic-value-not-a-credential-0123456789'
COMPRESS = {'VulnerabilityID': 'CVE-2026-116591', 'PkgName': 'github.com/klauspost/compress',
            'InstalledVersion': 'v1.20.1', 'FixedVersion': '1.20.2', 'Severity': 'HIGH',
            'PkgIdentifier': {'PURL': 'pkg:golang/github.com/klauspost/compress@v1.20.1'}}
SUPPRESSED_GO_JOSE = {'Type': 'vulnerability', 'Status': 'ignored', 'Statement': 'reviewed',
                      'Source': '/input/source/deploy/trivyignore.yaml',
                      'Finding': {'VulnerabilityID': 'CVE-2026-116587', 'PkgName': 'github.com/go-jose/go-jose/v3',
                                  'InstalledVersion': 'v3.0.5', 'Severity': 'HIGH'}}
SECRET = {'RuleID': 'aws-access-key-id', 'Category': 'AWS', 'Severity': 'CRITICAL',
          'Title': f'AWS Access Key ID {SYNTHETIC_SECRET}', 'StartLine': 3, 'EndLine': 3,
          'Match': f'key = {SYNTHETIC_SECRET}',
          'Code': {'Lines': [{'Number': 3, 'Content': f'key = {SYNTHETIC_SECRET}'}]}}


def report(*results):
    return {'SchemaVersion': 2, 'ArtifactName': '/input/image.tar', 'Results': list(results)}


class TrivySummaryTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.report_file = Path(self.directory.name) / 'trivy-deploy-caddy.json'

    def tearDown(self):
        self.directory.cleanup()

    def summarise(self, document, subject=IMAGE):
        if document is not None:
            text = document if isinstance(document, str) else json.dumps(document)
            self.report_file.write_text(text, encoding='utf-8')
        stdout, stderr = io.StringIO(), io.StringIO()
        with redirect_stdout(stdout), redirect_stderr(stderr):
            status = trivy_summary.main(['--subject', subject, str(self.report_file)])
        return status, stdout.getvalue().splitlines(), stderr.getvalue()

    # ==================== VULNERABILITY TESTS ====================

    def test_given_unsuppressed_vulnerability_when_summarised_then_one_line_names_it_and_status_is_1(self):
        # Given the Caddy report of the failing CI run: one finding open, one suppressed
        document = report({'Target': 'usr/bin/caddy', 'Class': 'lang-pkgs', 'Type': 'gobinary',
                           'Vulnerabilities': [COMPRESS], 'ExperimentalModifiedFindings': [SUPPRESSED_GO_JOSE]})

        # When
        status, lines, _ = self.summarise(document)

        # Then
        self.assertEqual(1, status)
        self.assertEqual([f'FINDING {IMAGE} usr/bin/caddy CVE-2026-116591 HIGH github.com/klauspost/compress '
                          'v1.20.1 -> 1.20.2',
                          f'trivy-summary: {IMAGE}: 1 unsuppressed finding(s), 1 suppressed '
                          '(listed in trivy-deploy-caddy.json)'], lines)

    def test_given_only_suppressed_findings_when_summarised_then_count_only_and_status_is_0(self):
        # Given
        document = report({'Target': '/input/image.tar (alpine 3.24.4)', 'Class': 'os-pkgs'},
                          {'Target': 'usr/bin/caddy', 'ExperimentalModifiedFindings': [SUPPRESSED_GO_JOSE] * 2})

        # When
        status, lines, _ = self.summarise(document)

        # Then
        self.assertEqual(0, status)
        self.assertEqual([f'trivy-summary: {IMAGE}: 0 unsuppressed finding(s), 2 suppressed '
                          '(listed in trivy-deploy-caddy.json)'], lines)

    def test_given_vulnerability_without_fix_when_summarised_then_marked_no_fix(self):
        # Given
        unfixed = dict(COMPRESS, FixedVersion='')

        # When
        status, lines, _ = self.summarise(report({'Target': 'usr/bin/caddy', 'Vulnerabilities': [unfixed]}))

        # Then
        self.assertEqual(1, status)
        self.assertTrue(lines[0].endswith(' v1.20.1 -> (no fix)'), lines[0])

    def test_given_control_characters_in_values_when_summarised_then_no_extra_log_line_is_forged(self):
        # Given a package name from an image that tries to start a new (workflow-command) log line
        crafted = dict(COMPRESS, PkgName='evil\n::error::forged\r')

        # When
        status, lines, _ = self.summarise(report({'Target': 'usr/bin/caddy', 'Vulnerabilities': [crafted]}))

        # Then
        self.assertEqual(1, status)
        self.assertEqual(2, len(lines))
        self.assertIn(' evil?::error::forged? ', lines[0])

    # ==================== SECRET TESTS ====================

    def test_given_secret_finding_when_summarised_then_only_rule_and_path_are_printed(self):
        # Given a secret-scan report of the tracked files
        document = report({'Target': 'deploy/example.yml', 'Class': 'secret', 'Secrets': [SECRET]})

        # When
        status, lines, stderr = self.summarise(document, subject='tracked files')

        # Then
        self.assertEqual(1, status)
        self.assertEqual('FINDING tracked files deploy/example.yml secret rule aws-access-key-id', lines[0])
        self.assertNotIn(SYNTHETIC_SECRET, '\n'.join(lines) + stderr)
        self.assertNotIn('AWS Access Key ID', '\n'.join(lines))

    # ==================== NOT VERIFIED TESTS ====================

    def test_given_missing_or_unreadable_report_when_summarised_then_not_verified_and_status_is_2(self):
        cases = {'no report written': None, 'truncated JSON': '{"SchemaVersion": 2, "Res',
                 'not a Trivy report': {'bomFormat': 'CycloneDX'}, 'a JSON list': []}
        for label, document in cases.items():
            with self.subTest(label):
                # Given
                self.report_file.unlink(missing_ok=True)

                # When
                status, lines, stderr = self.summarise(document)

                # Then
                self.assertEqual(2, status)
                self.assertEqual([], lines)
                self.assertIn('not verified', stderr)
                self.assertIn(IMAGE, stderr)


if __name__ == '__main__':
    unittest.main()
