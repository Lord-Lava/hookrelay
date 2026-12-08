"""Tests for scripts/check-frontend-sbom.py (step F.3 of docs/FRONTEND_PLAN.md, H.8).

The fixtures are CycloneDX documents in the shape Trivy 0.76.2 writes them: npm packages as
library components with a group for the scope and a pkg:npm purl, the image's operating system as
an operating-system component. The real image SBOM of the dashboard has the same shape
(backend/build/reports/trivy-frontend-sbom.cdx.json of scripts/scan-containers.sh).
"""
import importlib.util
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name('check-frontend-sbom.py')
_spec = importlib.util.spec_from_file_location('check_frontend_sbom', SCRIPT)
check_frontend_sbom = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(check_frontend_sbom)


def npm(name, version='1.0.0', group=None, purl=True):
    component = {'type': 'library', 'name': name, 'version': version}
    if group:
        component['group'] = group
    if purl:
        scoped = f'%40{group[1:]}/{name}' if group else name
        component['purl'] = f'pkg:npm/{scoped}@{version}'
    return component


ALPINE = {'type': 'operating-system', 'name': 'alpine', 'version': '3.24.4'}
NEXT = npm('next', '16.5.0')
IMAGE_PACKAGES = (NEXT, npm('react', '19.3.1'), npm('react-dom', '19.3.1'), npm('env', '16.5.0', '@next'),
                  npm('helpers', '0.5.24', '@swc'), npm('styled-jsx', '5.1.6'), npm('client-only', '0.0.1'),
                  {'type': 'library', 'name': 'busybox', 'version': '1.37.0-r32',
                   'purl': 'pkg:apk/alpine/busybox@1.37.0-r32?arch=x86_64&distro=3.24.4'})


def sbom(*components):
    return {'bomFormat': 'CycloneDX', 'specVersion': '1.7', 'components': list(components)}


class CheckFrontendSbomTest(unittest.TestCase):

    def run_script(self, document):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'sbom.json'
            path.write_text(document if isinstance(document, str) else json.dumps(document), encoding='utf-8')
            result = subprocess.run([sys.executable, str(SCRIPT), str(path)], capture_output=True, text=True,
                                    timeout=60, check=False)
        return result.returncode, result.stdout + result.stderr

    # ==================== IMAGE SBOM TESTS ====================

    def test_givenImageSbomWithoutForbiddenPackages_whenChecked_thenNoViolation(self):
        # Given
        document = sbom(ALPINE, *IMAGE_PACKAGES)

        # When
        status, output = self.run_script(document)

        # Then
        self.assertEqual(0, status, output)
        self.assertEqual([], check_frontend_sbom.check(document))
        self.assertIn('9 components', output)

    def test_givenLibvipsComponent_whenChecked_thenViolation(self):
        # Given: the LGPL-3.0-or-later libvips binary that sharp brings on linux-musl
        document = sbom(ALPINE, *IMAGE_PACKAGES, npm('sharp-libvips-linuxmusl-x64', '1.3.5', '@img'))

        # When
        status, output = self.run_script(document)

        # Then
        self.assertEqual(1, status, output)
        self.assertIn('@img/sharp-libvips-linuxmusl-x64@1.3.5', output)

    def test_givenSwcBinaryComponent_whenChecked_thenViolation(self):
        # Given
        document = sbom(ALPINE, *IMAGE_PACKAGES, npm('swc-linux-x64-musl', '16.5.0', '@next'))

        # When
        status, output = self.run_script(document)

        # Then
        self.assertEqual(1, status, output)
        self.assertIn('@next/swc-linux-x64-musl@16.5.0', output)

    def test_givenPlaywrightComponent_whenChecked_thenViolation(self):
        # Given
        document = sbom(ALPINE, *IMAGE_PACKAGES, npm('playwright-core', '1.65.2'))

        # When
        status, output = self.run_script(document)

        # Then
        self.assertEqual(1, status, output)
        self.assertIn('playwright-core@1.65.2', output)

    def test_givenLockFileInventoryPassedByMistake_whenChecked_thenViolation(self):
        # Given: scripts/frontend-sbom.sh's inventory lists every platform's optional packages and no
        # operating system
        document = sbom({'type': 'application', 'name': 'package-lock.json'}, *IMAGE_PACKAGES[:-1],
                        npm('sharp', '0.35.6'), npm('sharp-linuxmusl-arm64', '0.35.6', '@img'),
                        npm('swc-linux-arm64-musl', '16.5.0', '@next'), npm('test', '1.65.2', '@playwright'))

        # When
        status, output = self.run_script(document)

        # Then
        self.assertEqual(1, status, output)
        for name in ('sharp@0.35.6', '@img/sharp-linuxmusl-arm64@0.35.6', '@next/swc-linux-arm64-musl@16.5.0',
                     '@playwright/test@1.65.2'):
            self.assertIn(name, output)
        self.assertIn('no operating-system component', output)

    def test_givenSbomWithoutNextComponent_whenChecked_thenViolation(self):
        # Given
        document = sbom(ALPINE, *IMAGE_PACKAGES[1:])

        # When
        status, output = self.run_script(document)

        # Then
        self.assertEqual(1, status, output)
        self.assertIn('no next component', output)

    # ==================== MATCHING TESTS ====================

    def test_givenForbiddenPackageNamedOnlyByItsPurl_whenChecked_thenViolation(self):
        # Given: a component whose name and group do not say it, but whose package URL does
        disguised = {'type': 'library', 'name': 'libvips', 'version': '1.3.5',
                     'purl': 'pkg:npm/%40img/sharp-libvips-linux-x64@1.3.5'}

        # When
        violations = check_frontend_sbom.check(sbom(ALPINE, *IMAGE_PACKAGES, disguised))

        # Then
        self.assertEqual(1, len(violations))
        self.assertIn('libvips@1.3.5', violations[0])

    def test_givenForbiddenPackageNestedInAnotherComponent_whenChecked_thenViolation(self):
        # Given
        parent = dict(npm('next', '16.5.0'), components=[npm('sharp', '0.35.6')])

        # When
        violations = check_frontend_sbom.check(sbom(ALPINE, parent))

        # Then
        self.assertEqual(['the image SBOM lists packages the dashboard image must not contain: sharp@0.35.6'],
                         violations)

    def test_givenSimilarButAllowedNames_whenChecked_thenNoViolation(self):
        # Given: names that only resemble the forbidden ones
        document = sbom(ALPINE, *IMAGE_PACKAGES, npm('sharp-ish', '1.0.0'), npm('env', '16.5.0', '@next'),
                        npm('helpers', '0.5.24', '@swc'), npm('playwrightish', '1.0.0'))

        # When / Then
        self.assertEqual([], check_frontend_sbom.check(document))

    # ==================== INPUT TESTS ====================

    def test_givenFileThatIsNotJson_whenChecked_thenExitTwo(self):
        # When
        status, output = self.run_script('not json')

        # Then
        self.assertEqual(2, status, output)
        self.assertIn('cannot read', output)

    def test_givenJsonThatIsNotCycloneDx_whenChecked_thenExitTwo(self):
        # When
        status, output = self.run_script({'spdxVersion': 'SPDX-2.3'})

        # Then
        self.assertEqual(2, status, output)
        self.assertIn('not a CycloneDX document', output)


if __name__ == '__main__':
    unittest.main()
