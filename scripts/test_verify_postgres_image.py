"""Unit tests for scripts/verify-postgres-image.py (v0.1.1, the CA bundle of hookrelay-postgres).

The pure helpers run without Docker: fixture pinning, output classification of openssl and pgBackRest,
and the hardened `docker run` arguments. The container checks themselves run against the built image
in CI (`verify-postgres-image.py --image hookrelay-postgres:local`).
"""
import importlib.util
import shutil
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    'verify_postgres_image', Path(__file__).with_name('verify-postgres-image.py'))
verify = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verify)


class FixtureTest(unittest.TestCase):
    # ==================== FIXTURE PINNING TESTS ====================

    def test_givenCommittedFixtures_whenChecked_thenFingerprintsMatchAndNoPrivateKey(self):
        self.assertEqual(verify.fixture_problems(verify.FIXTURES), [])

    def test_givenCommittedChain_whenFingerprinted_thenLeafAndBothCaCertificatesInOrder(self):
        intermediates = (verify.FIXTURES / 'intermediates.crt').read_text(encoding='ascii')
        self.assertEqual(verify.pem_fingerprints(intermediates), verify.FIXTURE_FINGERPRINTS['intermediates.crt'])
        self.assertEqual(len(verify.FIXTURE_FINGERPRINTS['leaf.crt']), 1)

    def test_givenSwappedFixtureFile_whenChecked_thenFingerprintMismatchReported(self):
        with tempfile.TemporaryDirectory() as directory:
            shutil.copy(verify.FIXTURES / 'intermediates.crt', Path(directory) / 'leaf.crt')
            shutil.copy(verify.FIXTURES / 'intermediates.crt', Path(directory) / 'intermediates.crt')
            problems = verify.fixture_problems(directory)
        self.assertEqual(len(problems), 1)
        self.assertIn('leaf.crt fingerprints', problems[0])

    def test_givenMissingFixture_whenChecked_thenReportedMissing(self):
        with tempfile.TemporaryDirectory() as directory:
            self.assertIn('leaf.crt is missing', verify.fixture_problems(directory))

    def test_givenFixtureWithPrivateKey_whenChecked_thenRefused(self):
        with tempfile.TemporaryDirectory() as directory:
            text = (verify.FIXTURES / 'leaf.crt').read_text(encoding='ascii')
            (Path(directory) / 'leaf.crt').write_text(text + '-----BEGIN PRIVATE KEY-----\n')
            problems = verify.fixture_problems(directory, {'leaf.crt': verify.FIXTURE_FINGERPRINTS['leaf.crt']})
        self.assertEqual(problems, ['leaf.crt contains a private key'])


class ClassificationTest(unittest.TestCase):
    # ==================== OPENSSL OUTPUT TESTS ====================

    def test_givenStoreutlOutput_whenParsed_thenTotalReturned(self):
        self.assertEqual(verify.storeutl_total('147: Certificate\nTotal found: 148\n'), 148)
        self.assertIsNone(verify.storeutl_total('Error loading file\n'))

    def test_givenVerifiedHandshake_whenClassified_thenPass(self):
        output = 'CONNECTION ESTABLISHED\nProtocol version: TLSv1.3\nVerification: OK\nDONE'
        self.assertEqual(verify.classify_s_client(0, output), verify.PASS)

    def test_givenVerifyError_whenClassified_thenFail(self):
        output = 'verify error:num=20:unable to get local issuer certificate\nconnect:errno=0'
        self.assertEqual(verify.classify_s_client(1, output), verify.FAIL)

    def test_givenUnresolvableHost_whenClassified_thenSkip(self):
        output = 'BIO_lookup_ex:system lib:Temporary failure in name resolution\nconnect:errno=0'
        self.assertEqual(verify.classify_s_client(1, output), verify.SKIP)

    def test_givenSilentTimeoutKill_whenClassified_thenSkipNotFail(self):
        # timeout(1) exits 124 when it kills an s_client that never got an answer, often silently
        self.assertEqual(verify.classify_s_client(verify.TIMED_OUT, ''), verify.SKIP)

    def test_givenVerifyErrorBeforeTimeoutKill_whenClassified_thenStillFail(self):
        output = 'verify error:num=20:unable to get local issuer certificate'
        self.assertEqual(verify.classify_s_client(verify.TIMED_OUT, output), verify.FAIL)

    def test_givenUnexplainedFailure_whenClassified_thenFail(self):
        self.assertEqual(verify.classify_s_client(1, 'something else'), verify.FAIL)

    # ==================== PGBACKREST OUTPUT TESTS ====================

    def test_givenHttp403FromAzure_whenClassified_thenTlsVerifiedPass(self):
        output = 'P00  ERROR: [039]: HTTP request failed with 403 (Server failed to authenticate the request.)'
        self.assertEqual(verify.classify_pgbackrest(39, output), verify.PASS)

    def test_givenProductionCertificateError_whenClassified_thenFail(self):
        output = ("P00  ERROR: [095]: unable to verify certificate presented by 'x.blob.core.windows.net:443': "
                  '[20] unable to get local issuer certificate')
        self.assertEqual(verify.classify_pgbackrest(95, output), verify.FAIL)

    def test_givenUnreachableHost_whenClassified_thenSkip(self):
        output = "P00  ERROR: [049]: unable to get address for 'x.blob.core.windows.net': [-3] Temporary failure"
        self.assertEqual(verify.classify_pgbackrest(49, output), verify.SKIP)

    def test_givenSilentTimeout_whenClassified_thenSkip(self):
        self.assertEqual(verify.classify_pgbackrest(verify.TIMED_OUT, ''), verify.SKIP)

    def test_givenCertificateErrorBeforeTimeout_whenClassified_thenFail(self):
        output = "P00  ERROR: [095]: unable to verify certificate presented by 'x.blob.core.windows.net:443'"
        self.assertEqual(verify.classify_pgbackrest(verify.TIMED_OUT, output), verify.FAIL)

    def test_givenOtherFailureWithoutOutput_whenClassified_thenFail(self):
        self.assertEqual(verify.classify_pgbackrest(1, ''), verify.FAIL)

    # ==================== MODE AND DOCKER ARGUMENT TESTS ====================

    def test_givenModes_whenCheckedForWorldRead_thenOnlyOtherReadBitCounts(self):
        self.assertTrue(verify.world_readable('-rw-r--r--'))
        self.assertFalse(verify.world_readable('-rw-r-----'))
        self.assertFalse(verify.world_readable('drwxr-xr-x'))

    def test_givenRenderedRepositoryPaths_whenJudged_thenPassOnlyForDefaultSettingAndRefusal(self):
        default, configured = (0, 'repo1-path=/hookrelay'), (0, f'repo1-path={verify.REPOSITORY_PATH}')
        refused = (1, 'render-pgbackrest: HOOKRELAY_PGBACKREST_REPO_PATH must be an absolute path')
        self.assertEqual(verify.repository_path_verdict(default, configured, refused), verify.PASS)
        # the setting ignored, the default changed, or the bad path rendered
        self.assertEqual(verify.repository_path_verdict(default, default, refused), verify.FAIL)
        self.assertEqual(verify.repository_path_verdict((0, 'repo1-path=/other'), configured, refused), verify.FAIL)
        self.assertEqual(verify.repository_path_verdict(default, configured, (0, 'repo1-path=/hookrelay/../x')),
                         verify.FAIL)

    def test_givenCheck_whenDockerArgumentsBuilt_thenRunsLikeComposeProd(self):
        arguments = verify.hardened_run('hookrelay-postgres:test', 'true')
        self.assertEqual(arguments[arguments.index('--user') + 1], '999:999')
        for flag in ('--read-only', '--rm'):
            self.assertIn(flag, arguments)
        self.assertEqual(arguments[arguments.index('--cap-drop') + 1], 'ALL')
        self.assertEqual(arguments[arguments.index('--network') + 1], 'none')
        self.assertEqual(arguments[arguments.index('--security-opt') + 1], 'no-new-privileges')
        self.assertEqual(arguments[-4:], ['bash', 'hookrelay-postgres:test', '-c', 'true'])

    def test_givenLiveHostsOutsideTheRendererContract_whenMainRuns_thenUsageError(self):
        for host in ('example.com', 'smokebackups-secondary.blob.core.windows.net',
                     'ab.blob.core.windows.net', 'a' * 25 + '.blob.core.windows.net',
                     'Smokebackups.blob.core.windows.net', 'smokebackups.blob.core.windows.net.evil.example',
                     'x.smokebackups.blob.core.windows.net', ''):
            with self.subTest(host=host):
                self.assertEqual(verify.main(['--image', 'x', '--live-tls', host]), 2)

    def test_givenPrimaryBlobEndpoint_whenAccountRead_thenRendererCompatibleName(self):
        self.assertEqual(verify.blob_account('azureopendatastorage.blob.core.windows.net'), 'azureopendatastorage')
        self.assertEqual(verify.blob_account('abc.blob.core.windows.net'), 'abc')
        self.assertIsNone(verify.blob_account('smokebackups-secondary.blob.core.windows.net'))


if __name__ == '__main__':
    unittest.main()
