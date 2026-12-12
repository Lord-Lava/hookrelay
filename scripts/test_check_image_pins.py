"""Unit tests for scripts/check-image-pins.py (remediation step R8.2). Fixture trees only; no Docker."""
import contextlib
import importlib.util
import io
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location('image_pins', Path(__file__).with_name('check-image-pins.py'))
image_pins = importlib.util.module_from_spec(spec)
spec.loader.exec_module(image_pins)

DIGEST = 'sha256:' + '0123456789abcdef' * 4
JRE = 'eclipse-temurin:25.0.5_8-jre-noble'
JDK = 'eclipse-temurin:25.0.5_8-jdk-noble'
TRIVY = 'aquasec/trivy:0.76.2'
PINNED_SCAN_SCRIPT = f"#!/usr/bin/env bash\nscanner='{TRIVY}@{DIGEST}'\n"
PINNED_DOCKERFILE = f'FROM {JDK}@{DIGEST} AS build\nRUN true\nFROM {JRE}@{DIGEST}\nCOPY --from=build /a /b\n'


class CheckImagePinsTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.write('scripts/scan-containers.sh', PINNED_SCAN_SCRIPT)

    def tearDown(self):
        self.directory.cleanup()

    def write(self, relative, text):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding='utf-8')

    def violations(self):
        violations, _ = image_pins.scan(self.root)
        return [(file, line, rule) for file, line, rule, _ in violations]

    # ==================== DOCKERFILE TESTS ====================

    def test_givenFromLineWithoutDigest_whenChecked_thenViolationReported(self):
        # Given
        self.write('backend/Dockerfile', f'FROM {JDK}@{DIGEST} AS build\nFROM {JRE}\n')

        # When
        violations = self.violations()

        # Then
        self.assertEqual([('backend/Dockerfile', 2, 'dockerfile-from')], violations)

    def test_givenFromLineWithTagAndDigest_whenChecked_thenAccepted(self):
        # Given
        self.write('backend/Dockerfile', PINNED_DOCKERFILE)

        # When
        violations = self.violations()

        # Then
        self.assertEqual([], violations)

    def test_givenStagesOfOneTagOnDifferentDigests_whenChecked_thenViolationReported(self):
        # Given: Dependabot bumped one of two FROM lines of the same tag
        other = 'sha256:' + 'fedcba9876543210' * 4
        self.write('frontend/Dockerfile', f'FROM {JRE}@{DIGEST} AS build\nRUN true\nFROM {JRE}@{other}\n')

        # When
        violations = self.violations()

        # Then
        self.assertEqual([('frontend/Dockerfile', 3, 'dockerfile-same-base')], violations)

    def test_givenKeycloakStagesOnDifferentReferences_whenChecked_thenViolationReported(self):
        # Given: the Keycloak image edits the runtime stage's trust store and copies /opt/keycloak from
        # the builder, so both must be the same image (decision D-A21)
        keycloak = 'quay.io/keycloak/keycloak'
        cases = {
            'another digest': f'FROM {keycloak}:26.8.2@{DIGEST} AS builder\nFROM {keycloak}:26.8.2@sha256:{"ab" * 32}\n',
            'another tag': f'FROM {keycloak}:26.8.2@{DIGEST} AS builder\nFROM {keycloak}:26.8.3@{DIGEST}\n',
        }
        for label, text in cases.items():
            with self.subTest(label):
                # Given
                self.write('deploy/keycloak/Dockerfile', text)

                # When
                violations = self.violations()

                # Then
                self.assertIn(('deploy/keycloak/Dockerfile', 2, 'keycloak-same-base'), violations)

    def test_givenKeycloakStagesOnOneReference_whenChecked_thenAccepted(self):
        # Given
        reference = f'quay.io/keycloak/keycloak:26.8.2@{DIGEST}'
        self.write('deploy/keycloak/Dockerfile', f'FROM {reference} AS builder\nRUN true\nFROM {reference}\n')

        # When
        violations = self.violations()

        # Then
        self.assertEqual([], violations)

    def test_givenUnpinnedFromVariations_whenChecked_thenEachReported(self):
        cases = (
            ('digest without tag', f'FROM eclipse-temurin@{DIGEST}\n'),
            ('latest tag', 'FROM eclipse-temurin:latest\n'),
            ('no tag', 'FROM eclipse-temurin\n'),
            ('short digest', f'FROM {JRE}@sha256:0123abcd\n'),
            ('uppercase digest', f'FROM {JRE}@{DIGEST.upper()}\n'),
            ('build argument', 'ARG BASE\nFROM ${BASE}\n'),
            ('platform flag', f'FROM --platform=linux/amd64 {JRE}\n'),
            ('continued line', f'FROM \\\n  {JRE} \\\n  AS runtime\n'),
            ('lowercase keyword', f'from {JRE}\n'),
        )
        for label, dockerfile in cases:
            with self.subTest(label):
                # Given
                self.write('Dockerfile', dockerfile)

                # When
                violations = self.violations()

                # Then
                self.assertEqual(1, len(violations), violations)
                self.assertEqual(('Dockerfile', 'dockerfile-from'), (violations[0][0], violations[0][2]))

    def test_givenStageScratchAndPlatformPinnedFrom_whenChecked_thenAccepted(self):
        # Given: an earlier stage name and scratch are not registry images
        self.write('postman/newman/Dockerfile',
                   f'# syntax comment\nFROM --platform=$BUILDPLATFORM {JDK}@{DIGEST} AS Builder\n'
                   'FROM builder AS test\nFROM scratch\n')

        # When
        violations = self.violations()

        # Then
        self.assertEqual([], violations)

    def test_givenDockerfileUnderSkippedDirectory_whenChecked_thenNotScanned(self):
        # Given
        self.write('backend/build/tmp/Dockerfile', f'FROM {JRE}\n')
        self.write('postman/newman/node_modules/x/Dockerfile', f'FROM {JRE}\n')

        # When
        violations = self.violations()

        # Then
        self.assertEqual([], violations)

    # ==================== DEPLOY TESTS ====================

    def test_givenDeployComposeImageWithoutDigest_whenChecked_thenViolationReported(self):
        # Given
        self.write('deploy/compose.prod.yml',
                   f'services:\n  postgres:\n    image: postgres:18.7-alpine\n'
                   f'  caddy:\n    image: "caddy:2.10.2@{DIGEST}"  # pinned\n')

        # When
        violations = self.violations()

        # Then
        self.assertEqual([('deploy/compose.prod.yml', 3, 'deploy-image')], violations)

    def test_givenDeployImageVariable_whenChecked_thenRequiredVariableAcceptedAndDefaultRejected(self):
        cases = (
            ('required variable', '${HOOKRELAY_IMAGE:?set the release digest}', []),
            ('default value', '${HOOKRELAY_IMAGE:-hookrelay-review:local}', [('deploy/a/compose.yaml', 2, 'deploy-image')]),
            ('optional variable', '${HOOKRELAY_IMAGE}', [('deploy/a/compose.yaml', 2, 'deploy-image')]),
            ('required, not an image variable', '${TAG:?x}', [('deploy/a/compose.yaml', 2, 'deploy-image')]),
        )
        for label, value, expected in cases:
            with self.subTest(label):
                # Given
                self.write('deploy/a/compose.yaml', f'services:\n    image: {value}\n')

                # When
                violations = self.violations()

                # Then
                self.assertEqual(expected, violations)

    def test_givenLocalComposeWithTagOnlyImages_whenChecked_thenExemptButReported(self):
        # Given
        self.write('docker-compose.yml', f'services:\n  postgres:\n    image: postgres:18.7-alpine\n'
                                         f'  prometheus:\n    image: prom/prometheus:v3.16.0@{DIGEST}\n')

        # When
        violations, notes = image_pins.scan(self.root)

        # Then
        self.assertEqual([], violations)
        self.assertEqual([('docker-compose.yml', 3, 'exempt-local', 'postgres:18.7-alpine')], notes)

    # ==================== SCANNER TESTS ====================

    def test_givenScanScriptTrivyReference_whenChecked_thenDigestPinned(self):
        # Given: the repository's own scan script
        repository_script = (image_pins.DEFAULT_ROOT / image_pins.SCAN_SCRIPT).read_text(encoding='utf-8')

        # When
        repository_findings = image_pins.check_scan_script(image_pins.SCAN_SCRIPT, repository_script)
        unpinned_findings = image_pins.check_scan_script(image_pins.SCAN_SCRIPT, f"scanner='{TRIVY}'\n")
        missing_findings = image_pins.check_scan_script(image_pins.SCAN_SCRIPT, 'echo no scanner\n')

        # Then
        self.assertEqual([], repository_findings)
        self.assertEqual([(image_pins.SCAN_SCRIPT, 1, 'scanner-image')], [f[:3] for f in unpinned_findings])
        self.assertEqual([(image_pins.SCAN_SCRIPT, 0, 'scanner-image')], [f[:3] for f in missing_findings])

    # ==================== DOCS SITE IMAGE TESTS ====================

    def test_givenSampleToolchainImages_whenChecked_thenEachMustBePinned(self):
        # Given: one pinned and one tag-only toolchain image
        self.write(image_pins.SAMPLE_RUNNER, (
            "// header\nexport const TOOLCHAIN_IMAGES = {\n"
            f"  node: 'node:26.15.0-alpine3.25@{DIGEST}',\n"
            "  // a comment\n"
            "  go: 'golang:1.27.5-alpine3.25',\n"
            "} as const;\n"))

        # When
        violations = self.violations()

        # Then
        self.assertEqual([(image_pins.SAMPLE_RUNNER, 5, 'docs-site-image')], violations)

    def test_givenUnreadableToolchainLine_whenChecked_thenReported(self):
        for line in ("  node: `node:26.15.0-alpine3.25@${digest}`,", "  go: GO_IMAGE,",
                     f"  node: 'node:26@{DIGEST}', go: 'golang:1.27',", "  ...OTHER_IMAGES,"):
            with self.subTest(line=line):
                # Given: a block whose second entry the check cannot read
                self.write(image_pins.SAMPLE_RUNNER, (
                    "export const TOOLCHAIN_IMAGES = {\n"
                    f"  python: 'python:3.13.18-alpine@{DIGEST}',\n"
                    f"{line}\n"
                    "} as const;\n"))

                # When
                violations = self.violations()

                # Then
                self.assertEqual([(image_pins.SAMPLE_RUNNER, 3, 'docs-site-image')], violations)

    def test_givenSampleRunnerWithoutImagesOrE2eScriptWithoutPin_whenChecked_thenReported(self):
        cases = (
            (image_pins.SAMPLE_RUNNER, 'export const OTHER = {};\n', 0),
            (image_pins.SAMPLE_RUNNER, 'export const TOOLCHAIN_IMAGES = {\n} as const;\n', 0),
            (image_pins.E2E_SCRIPT, "#!/bin/sh\nimage='mcr.microsoft.com/playwright:v1.65.2-noble'\n", 2),
            (image_pins.E2E_SCRIPT, '#!/bin/sh\necho no image\n', 0),
        )
        for relative, text, line in cases:
            with self.subTest(relative=relative, text=text):
                # Given
                self.write(relative, text)

                # When
                violations = self.violations()

                # Then
                self.assertEqual([(relative, line, 'docs-site-image')], violations)
                (self.root / relative).unlink()

    def test_givenRepositoryDocsSiteScripts_whenChecked_thenEveryImageIsPinned(self):
        # Given: the repository's own sample runner and e2e script
        for relative, check in ((image_pins.SAMPLE_RUNNER, image_pins.check_sample_runner),
                                (image_pins.E2E_SCRIPT, image_pins.check_e2e_script)):
            with self.subTest(relative=relative):
                # When
                findings = check(relative, (image_pins.DEFAULT_ROOT / relative).read_text(encoding='utf-8'))

                # Then
                self.assertEqual([], findings)

    # ==================== COMMAND-LINE TESTS ====================

    def test_givenRepositoryAndUnpinnedFixture_whenMainRuns_thenExitStatusReflectsViolations(self):
        # Given
        self.write('backend/Dockerfile', f'FROM {JRE}\n')

        # When
        with contextlib.redirect_stdout(io.StringIO()) as repository_out:
            repository_status = image_pins.main([])
        with contextlib.redirect_stdout(io.StringIO()) as fixture_out:
            fixture_status = image_pins.main(['--root', str(self.root)])

        # Then
        self.assertEqual(0, repository_status, repository_out.getvalue())
        self.assertEqual(1, fixture_status)
        self.assertIn('backend/Dockerfile:1: dockerfile-from: ' + JRE, fixture_out.getvalue())

    def test_givenSingleReference_whenChecked_thenDigestRequired(self):
        cases = (
            (f'ghcr.io/lord-lava/hookrelay@{DIGEST}', 0),
            (f'ghcr.io/lord-lava/hookrelay:v1.2.3@{DIGEST}', 0),
            (f'localhost:5000/hookrelay:1.2.3@{DIGEST}', 0),
            ('ghcr.io/lord-lava/hookrelay:v1.2.3', 1),
            ('ghcr.io/Lord-Lava/hookrelay@' + DIGEST, 1),
            ('', 1),
        )
        for reference, expected in cases:
            with self.subTest(reference):
                # When
                with contextlib.redirect_stdout(io.StringIO()):
                    status = image_pins.main(['--reference', reference])

                # Then
                self.assertEqual(expected, status)


if __name__ == '__main__':
    unittest.main()
