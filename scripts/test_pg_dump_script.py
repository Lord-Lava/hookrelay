"""Tests of scripts/backup/pg-dump.sh (remediation step R8.5): its encryption rules, and that a
failed dump never becomes a final artefact, a checksum or an upload.

Every refusal happens before the script touches Docker. The failure tests put fakes of `docker
compose`, `age` and `curl` first on PATH, so no test needs infrastructure.
"""
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / 'backup' / 'pg-dump.sh'


def run(*arguments):
    with tempfile.TemporaryDirectory() as directory:
        return subprocess.run(['bash', str(SCRIPT), '--out-dir', directory, *arguments],
                              capture_output=True, text=True, timeout=30)


class PgDumpScriptTest(unittest.TestCase):
    def test_givenUploadWithoutRecipient_whenRun_thenRefusedBeforeAnyDump(self):
        result = run('--upload')
        self.assertEqual(result.returncode, 2)
        self.assertIn('without encryption', result.stderr)

    def test_givenUploadWithPlaintextFlag_whenRun_thenRefused(self):
        result = run('--upload', '--plaintext-local-only')
        self.assertEqual(result.returncode, 2)
        self.assertIn('without encryption', result.stderr)

    def test_givenNeitherRecipientNorPlaintextFlag_whenRun_thenRefusesUnencryptedDump(self):
        result = run()
        self.assertEqual(result.returncode, 2)
        self.assertIn('unencrypted', result.stderr)

    def test_givenRecipientAndPlaintextFlag_whenRun_thenRefusedAsAmbiguous(self):
        result = run('--recipient', 'age1examplepublickey', '--plaintext-local-only')
        self.assertEqual(result.returncode, 2)
        self.assertIn('exclude each other', result.stderr)


# HOOKRELAY_COMPOSE points at this fake: psql prints a manifest or the Keycloak database count, and
# pg_dump writes some bytes and then exits 42 for the database named in FAKE_FAILING_DATABASE.
FAKE_COMPOSE = """#!/usr/bin/env bash
case " $* " in
*" pg_dump "*)
  database=${@: -1}
  printf 'PGDMP partial custom-format dump'
  [ "$database" = "${FAKE_FAILING_DATABASE:-}" ] && exit 42
  exit 0 ;;
*" -c "*) printf '%s\\n' "${FAKE_HAS_KEYCLOAK:-0}" ;;
*) cat >/dev/null; printf '{"tables": {}}\\n' ;;
esac
"""
FAKE_AGE = """#!/usr/bin/env bash
while [ $# -gt 0 ]; do [ "$1" = -o ] && output=$2; shift; done
cat >"$output"
"""
FAKE_CURL = """#!/usr/bin/env bash
cat >/dev/null
printf 'upload\\n' >>"$FAKE_CURL_LOG"
"""
RECIPIENT = 'age1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq'


class DumpRun:

    def __init__(self, result, files, uploads):
        self.returncode = result.returncode
        self.stderr = result.stderr
        self.files = files
        self.uploads = uploads


def run_dump(*arguments, failing_database='', has_keycloak=False):
    with tempfile.TemporaryDirectory() as temporary:
        directory = Path(temporary)
        bin_directory, out_dir, secrets = directory / 'bin', directory / 'out', directory / 'secrets'
        for path in (bin_directory, out_dir, secrets):
            path.mkdir()
        for name, text in (('fake-compose', FAKE_COMPOSE), ('age', FAKE_AGE), ('curl', FAKE_CURL)):
            (bin_directory / name).write_text(text)
            (bin_directory / name).chmod(0o755)
        (secrets / 'pgbackrest-repo1-azure-key').write_text('sv=2025-01-01&sig=synthetic\n')
        curl_log = directory / 'curl.log'
        environment = dict(os.environ, PATH=f'{bin_directory}{os.pathsep}{os.environ["PATH"]}',
                           HOOKRELAY_COMPOSE=str(bin_directory / 'fake-compose'),
                           FAKE_FAILING_DATABASE=failing_database, FAKE_HAS_KEYCLOAK='1' if has_keycloak else '0',
                           FAKE_CURL_LOG=str(curl_log), HOOKRELAY_BACKUP_AZURE_ACCOUNT='synthetic',
                           HOOKRELAY_SECRETS_DIR=str(secrets))
        result = subprocess.run(['bash', str(SCRIPT), '--out-dir', str(out_dir), *arguments], env=environment,
                                capture_output=True, text=True, timeout=60, check=False)
        uploads = len(curl_log.read_text().splitlines()) if curl_log.exists() else 0
        return DumpRun(result, sorted(path.name for path in out_dir.iterdir()), uploads)


def suffixes(files):
    return sorted(name.split('-', 1)[0] + ':' + name.split('.', 1)[1] for name in files)


class PgDumpFailureTest(unittest.TestCase):

    # ==================== FAILED DUMP ====================

    def test_givenPgDumpFailingAfterOutput_whenPlaintextDump_thenFailsWithoutArtefactOrChecksum(self):
        # Given a pg_dump that writes bytes and then exits 42
        # When the local plaintext dump runs
        result = run_dump('--plaintext-local-only', failing_database='hookrelay')

        # Then the script fails and leaves no dump, partial file or checksum
        self.assertNotEqual(0, result.returncode, result.stderr)
        self.assertIn('the dump of hookrelay failed', result.stderr)
        self.assertEqual(['hookrelay:manifest.json'], suffixes(result.files))

    def test_givenPgDumpFailingAfterOutput_whenEncryptedUpload_thenNothingFinalAndNothingUploaded(self):
        # Given the same failing pg_dump on the encrypted, uploading nightly path
        # When the dump runs
        result = run_dump('--recipient', RECIPIENT, '--upload', failing_database='hookrelay')

        # Then no encrypted artefact or checksum exists and nothing is uploaded
        self.assertNotEqual(0, result.returncode, result.stderr)
        self.assertIn('the encrypted dump of hookrelay failed', result.stderr)
        self.assertEqual(['hookrelay:manifest.json'], suffixes(result.files))
        self.assertEqual(0, result.uploads)

    def test_givenKeycloakDumpFailingAfterOutput_whenEncryptedUpload_thenNoChecksumAndNothingUploaded(self):
        # Given a cluster with Keycloak's database, whose pg_dump fails after writing bytes
        # When the dump runs
        result = run_dump('--recipient', RECIPIENT, '--upload', failing_database='keycloak', has_keycloak=True)

        # Then the run fails before any checksum or upload, and no Keycloak artefact is final
        self.assertNotEqual(0, result.returncode, result.stderr)
        self.assertIn('the encrypted dump of keycloak failed', result.stderr)
        self.assertNotIn('hookrelay:sha256', suffixes(result.files))
        self.assertFalse(any(name.startswith('keycloak-') for name in result.files), result.files)
        self.assertEqual(0, result.uploads)

    # ==================== SUCCESSFUL DUMP ====================

    def test_givenSuccessfulDumps_whenEncryptedUpload_thenEveryArtefactChecksummedAndUploaded(self):
        # Given working dumps of both databases
        # When the encrypted nightly dump runs with upload
        result = run_dump('--recipient', RECIPIENT, '--upload', has_keycloak=True)

        # Then both dumps, both manifests and the checksum file exist and all five are uploaded
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['hookrelay:dump.age', 'hookrelay:manifest-after.json', 'hookrelay:manifest.json',
                          'hookrelay:sha256', 'keycloak:dump.age'], suffixes(result.files))
        self.assertEqual(5, result.uploads)


if __name__ == '__main__':
    unittest.main()
