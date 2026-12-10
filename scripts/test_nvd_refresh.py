"""Unit tests for scripts/nvd-refresh.sh, the shared update, stamp and verify of the NVD cache."""
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name('nvd-refresh.sh')
SYNTHETIC_KEY = 'synthetic-nvd-key-for-tests'

# A stand-in for ./gradlew. It records its arguments and facts about its environment (never a
# value), then plays "outcome": "ok" writes a database, "lock" also leaves an H2 lock file behind,
# anything else fails.
STUB = '''#!/usr/bin/env bash
echo "$*" >> calls
[ -n "${NVD_API_KEY:-}" ] && echo key-present >> facts
[ "${HOOKRELAY_DEPENDENCY_CHECK_AUTO_UPDATE:-}" = true ] && echo auto-update-on >> facts
case "$(cat outcome)" in
  ok) printf 'synthetic-h2-mvstore' > "$HOOKRELAY_DEPENDENCY_CHECK_DATA_DIR/odc.mv.db"; exit 0 ;;
  lock) printf 'synthetic-h2-mvstore' > "$HOOKRELAY_DEPENDENCY_CHECK_DATA_DIR/odc.mv.db"
        touch "$HOOKRELAY_DEPENDENCY_CHECK_DATA_DIR/odc.mv.db.lock.db"; exit 0 ;;
  *) echo "BUILD FAILED"; exit 3 ;;
esac
'''


class NvdRefreshTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.gradle_dir = self.root / 'backend'
        self.gradle_dir.mkdir()
        (self.gradle_dir / 'gradlew').write_text(STUB)
        (self.gradle_dir / 'gradlew').chmod(0o755)
        for name in ('calls', 'facts'):
            (self.gradle_dir / name).touch()
        self.data_dir = self.root / 'nvd-data'
        self.data_dir.mkdir()
        self.stamp = self.data_dir / 'hookrelay-nvd-meta.json'

    def tearDown(self):
        self.tmp.cleanup()

    def _run(self, outcome, *arguments, key=SYNTHETIC_KEY):
        (self.gradle_dir / 'outcome').write_text(outcome)
        environment = {name: value for name, value in os.environ.items()
                       if not name.startswith(('NVD_', 'HOOKRELAY_', 'GITHUB_'))}
        environment.update(HOOKRELAY_GRADLE_DIR=str(self.gradle_dir), RUNNER_TEMP=str(self.root),
                           HOOKRELAY_DEPENDENCY_CHECK_DATA_DIR=str(self.data_dir))
        if key is not None:
            environment['NVD_API_KEY'] = key
        result = subprocess.run(['bash', str(SCRIPT), *(arguments or ('nvd-test',))], env=environment,
                                capture_output=True, text=True, check=False, timeout=60)
        calls = (self.gradle_dir / 'calls').read_text().splitlines()
        facts = (self.gradle_dir / 'facts').read_text().split()
        return result, calls, facts

    def _plant_old_stamp(self):
        self.stamp.write_text('{"schema_version": 1, "planted": true}\n')

    # ==================== SUCCESS TESTS ====================

    def test_givenUpdateSucceeds_whenRefreshed_thenUpdatesLiveAndWritesAFreshVerifiedStamp(self):
        # Given
        self._plant_old_stamp()

        # When
        result, calls, facts = self._run('ok')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['--no-daemon dependencyCheckUpdate'], calls)
        self.assertEqual(['key-present', 'auto-update-on'], facts)
        stamp = json.loads(self.stamp.read_text())
        self.assertNotIn('planted', stamp)
        self.assertEqual('odc.mv.db', stamp['db_file'])
        self.assertIn('Verified NVD cache', result.stdout)
        self.assertIn('(<= 1.0h)', result.stdout)
        self.assertFalse(SYNTHETIC_KEY in result.stdout + result.stderr, 'the key was printed')

    # ==================== FAIL-CLOSED TESTS ====================

    def test_givenRestoredDatabaseAndUpdateFails_whenRefreshed_thenFailsAndNeverStampsTheOldDatabase(self):
        # Given: a restored cache, database and stamp, that stamp could vouch for if the failure were ignored
        restored = b'synthetic-restored-h2-mvstore'
        database = self.data_dir / 'odc.mv.db'
        database.write_bytes(restored)
        self._plant_old_stamp()

        # When
        result, calls, _ = self._run('fail')

        # Then
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(['--no-daemon dependencyCheckUpdate'], calls)
        self.assertFalse(self.stamp.exists())
        self.assertEqual(restored, database.read_bytes())
        self.assertNotIn('Stamped NVD cache', result.stdout)

    def test_givenUpdateLeavesALockFile_whenRefreshed_thenStampRefusesAndNoStampExists(self):
        # When
        result, _, _ = self._run('lock')

        # Then
        self.assertNotEqual(0, result.returncode)
        self.assertIn('lock files', result.stderr)
        self.assertFalse(self.stamp.exists())

    def test_givenMissingKeyOrBadLogName_whenRefreshed_thenExitsTwoBeforeGradle(self):
        cases = {
            'no key': ((), None),
            'empty key': ((), ''),
            'bad log name': (('NVD Update',), SYNTHETIC_KEY),
            'extra argument': (('nvd-test', 'more'), SYNTHETIC_KEY),
        }
        for case, (arguments, key) in cases.items():
            with self.subTest(case):
                # Given
                self._plant_old_stamp()

                # When
                result, calls, _ = self._run('ok', *arguments, key=key)

                # Then
                self.assertEqual(2, result.returncode)
                self.assertEqual([], calls)
                self.assertTrue(self.stamp.exists())


if __name__ == '__main__':
    unittest.main()
