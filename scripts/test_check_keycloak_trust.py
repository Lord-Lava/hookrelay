"""Unit tests for scripts/check-keycloak-trust.py (decision D-A21, CVE-2026-91403): the built Keycloak
image trusts no eMudhra root and its JDK blocks the eMudhra intermediates that other roots certify.

Fixture listings only; main() runs against a fake `docker` first on PATH. No Docker, no network.
"""
import importlib.util
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name('check-keycloak-trust.py')
spec = importlib.util.spec_from_file_location('keycloak_trust', SCRIPT)
trust = importlib.util.module_from_spec(spec)
spec.loader.exec_module(trust)

AMAZON = 'Alias name: amazonrootca1\nEntry type: trustedCertEntry\nOwner: CN=Amazon Root CA 1, O=Amazon, C=US\n' \
         'Issuer: CN=Amazon Root CA 1, O=Amazon, C=US\n'
EMUDHRA_ROOT = 'Alias name: emsignrootca-g1\nEntry type: trustedCertEntry\n' \
               'Owner: CN=emSign Root CA - G1, O=eMudhra Technologies Limited, OU=emSign PKI, C=IN\n' \
               'Issuer: CN=emSign Root CA - G1, O=eMudhra Technologies Limited, OU=emSign PKI, C=IN\n'


def listing(*entries, copies=100):
    """A keytool -list -v listing of the entries, padded with Amazon roots to a realistic size."""
    return 'Keystore type: JKS\n\n' + ''.join(entries) + AMAZON * copies


class CheckKeycloakTrustTest(unittest.TestCase):

    def setUp(self):
        self.expected = trust.expected_fingerprints(trust.DOCKERFILE.read_text(encoding='utf-8'))
        self.blocked = 'Algorithm=SHA-256\n' + ''.join(f'{fingerprint}\n' for fingerprint in self.expected)

    # ==================== THE DOCKERFILE'S DISTRUST LIST ====================

    def test_givenTheCommittedDockerfile_whenParsed_thenTheSevenCrossCertifiedIntermediatesAreListed(self):
        # When
        fingerprints = trust.expected_fingerprints(trust.DOCKERFILE.read_text(encoding='utf-8'))

        # Then: the eMudhra intermediates USERTrust certifies (CCADB, 2026-12-12)
        self.assertEqual(7, len(fingerprints))
        self.assertIn('5048DBABF41BD9EF7D5009405F41B6771AC888DE3EAC90B3058F555964B7E45F', fingerprints)

    def test_givenADockerfileWithoutTheTrustEdit_whenParsed_thenNothingIsExpected(self):
        # Given: a fingerprint before the final stage does not count
        text = 'FROM a AS builder\nRUN echo 5048DBABF41BD9EF7D5009405F41B6771AC888DE3EAC90B3058F555964B7E45F\nFROM a\n'

        # When
        fingerprints = trust.expected_fingerprints(text)

        # Then
        self.assertEqual([], fingerprints)

    # ==================== TRUST STORE AND BLOCKED CERTIFICATES ====================

    def test_givenACleanImage_whenChecked_thenNoProblem(self):
        # When
        problems = trust.trust_problems(listing(), self.blocked, self.expected)

        # Then
        self.assertEqual([], problems)

    def test_givenATrustDeviation_whenChecked_thenProblemReported(self):
        cases = {
            'the eMudhra root': (listing(EMUDHRA_ROOT), self.blocked, 'eMudhra'),
            'an eMudhra issuer': (listing(AMAZON.replace('Issuer: CN=Amazon Root CA 1, O=Amazon',
                                                         'Issuer: CN=emSign Root CA - G1, O=eMudhra')),
                                  self.blocked, 'eMudhra'),
            'the AAA root, whose revoked eMudhra intermediates the CCADB lists': (
                listing(AMAZON.replace('CN=Amazon Root CA 1, O=Amazon, C=US', 'CN=AAA Certificate Services, O=Comodo CA Limited', 1)),
                self.blocked, 'AAA Certificate Services'),
            'a lower-case owner': (listing(EMUDHRA_ROOT.lower()), self.blocked, 'eMudhra'),
            'an intermediate not blocked': (listing(), self.blocked.replace(self.expected[0] + '\n', ''),
                                            self.expected[0]),
            'no blocked.certs header': (listing(), self.blocked.replace('Algorithm=SHA-256\n', ''), 'Algorithm=SHA-256'),
            'a store without entries': ('Keystore type: JKS\n', self.blocked, 'entries'),
            'a listing that did not parse': (listing().replace('Owner: ', 'Subject: ', 1), self.blocked, 'Owner'),
        }
        for label, (store, blocked, message) in cases.items():
            with self.subTest(label):
                # When
                problems = trust.trust_problems(store, blocked, self.expected)

                # Then
                self.assertTrue(any(message in problem for problem in problems), (label, problems))

    # ==================== COMMAND LINE ====================

    def run_main(self, store, blocked, status=0):
        with tempfile.TemporaryDirectory() as directory:
            fake = Path(directory) / 'docker'
            (Path(directory) / 'store').write_text(store)
            (Path(directory) / 'blocked').write_text(blocked)
            fake.write_text('#!/usr/bin/env bash\n'
                            'here=$(dirname "$0")\n'
                            f'[ "{status}" = 0 ] || exit {status}\n'
                            'case " $* " in\n'
                            '*" --entrypoint keytool "*) cat "$here/store" ;;\n'
                            '*" --entrypoint /bin/bash "*) cat "$here/blocked" ;;\n'
                            '*) echo "fake docker: unexpected $*" >&2; exit 99 ;;\n'
                            'esac\n')
            fake.chmod(0o755)
            return subprocess.run([sys.executable, str(SCRIPT), '--image', 'hookrelay-keycloak:local'],
                                  capture_output=True, text=True, timeout=60, check=False,
                                  env=dict(os.environ, PATH=f'{directory}:{os.environ["PATH"]}'))

    def test_givenACleanImage_whenRun_thenExitsZero(self):
        # When
        result = self.run_main(listing(), self.blocked)

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('trusts no eMudhra root', result.stdout)

    def test_givenAnImageThatStillTrustsEmudhra_whenRun_thenExitsOne(self):
        # When
        result = self.run_main(listing(EMUDHRA_ROOT), self.blocked)

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('eMudhra', result.stderr)

    def test_givenDockerFails_whenRun_thenNotVerified(self):
        # When
        result = self.run_main(listing(), self.blocked, status=125)

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('not verified', result.stderr)


if __name__ == '__main__':
    unittest.main()
