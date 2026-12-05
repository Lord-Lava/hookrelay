"""Tests of the encryption rules of scripts/backup/pg-dump.sh (remediation step R8.5).

Every refusal happens before the script touches Docker, so these tests need no infrastructure.
"""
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


if __name__ == '__main__':
    unittest.main()
