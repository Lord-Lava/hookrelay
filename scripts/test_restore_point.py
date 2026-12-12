"""Tests for scripts/backup/restore-point.sh (remediation steps R8.5 and R9.2): the restore point
and its manifest come from one transaction that holds SHARE locks on every table, and nothing is
written or archived when that transaction fails.

HOOKRELAY_COMPOSE points at a fake `docker compose` that records its arguments and standard input
(pgbackrest.sh uses the same variable), answers psql with a manifest line and the restore point's
LSN, and fails the step named in FAKE_FAIL. No Docker.
"""
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

# A mutation run (red-first evidence) points this at an edited copy next to copies of its siblings.
SCRIPT = Path(os.environ.get('HOOKRELAY_TEST_RESTORE_POINT_SCRIPT',
                             Path(__file__).resolve().parent / 'backup' / 'restore-point.sh'))
MANIFEST_LINE = json.dumps({'tables': {'events': 67}, 'flyway': {'installed_rank': 35, 'version': '35'}})
FAKE_COMPOSE = '''#!/usr/bin/env python3
import json, os, sys
arguments = sys.argv[1:]
stdin = sys.stdin.read() if '-f' in arguments else None
with open(os.environ['FAKE_LOG'], 'a') as log:
    log.write(json.dumps({'arguments': arguments, 'stdin': stdin}) + '\\n')
fail = os.environ.get('FAKE_FAIL', '')
if stdin is not None:
    if fail == 'psql':
        print('ERROR:  canceling statement due to lock timeout', file=sys.stderr)
        sys.exit(3)
    print(os.environ['FAKE_MANIFEST_LINE'])
    print('0/A08BF78 2026-12-12T10:15:00.123456Z')
elif 'pgbackrest' in arguments and fail == 'check':
    sys.exit(1)
'''


class Run:

    def __init__(self, directory, result):
        self.returncode, self.stdout, self.stderr = result.returncode, result.stdout, result.stderr
        log = directory / 'compose.log'
        self.calls = [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []
        manifest = directory / 'm.json'
        self.manifest = manifest.read_text() if manifest.exists() else None


def run(*arguments, fail=''):
    with tempfile.TemporaryDirectory() as temporary:
        directory = Path(temporary)
        fake = directory / 'compose'
        fake.write_text(FAKE_COMPOSE)
        fake.chmod(0o755)
        environment = {'PATH': os.environ['PATH'], 'HOME': temporary, 'HOOKRELAY_COMPOSE': str(fake),
                       'FAKE_LOG': str(directory / 'compose.log'), 'FAKE_FAIL': fail,
                       'FAKE_MANIFEST_LINE': MANIFEST_LINE}
        command = ['bash', str(SCRIPT)] + [str(directory / 'm.json') if argument == '{manifest}' else argument
                                           for argument in arguments]
        result = subprocess.run(command, env=environment, stdin=subprocess.DEVNULL, capture_output=True, text=True,
                                timeout=30, check=False)
        return Run(directory, result)


class RestorePointTest(unittest.TestCase):

    # ==================== USAGE ====================

    def test_givenInvalidName_whenRun_thenUsageErrorBeforeTheDatabase(self):
        for name in ('', '-leading-dash', 'a' * 64, "rp'; SELECT 1; --", 'two words', 'name/with/slash'):
            with self.subTest(name=name):
                # Given a name PostgreSQL or the restore script would not take
                # When the script starts
                result = run('--name', name, '--manifest', '{manifest}')

                # Then it is a usage error and nothing reaches the database
                self.assertEqual(2, result.returncode, result.stderr)
                self.assertEqual([], result.calls)

    # ==================== ONE TRANSACTION ====================

    def test_givenRestorePoint_whenRun_thenLocksCountsAndCreatesItInOneTransaction(self):
        # Given / When: a restore point
        result = run('--name', 'gd4-tb', '--manifest', '{manifest}')

        # Then one psql session runs, in this order: lock timeout, BEGIN, SHARE locks, manifest, point, COMMIT
        self.assertEqual(0, result.returncode, result.stderr)
        session = result.calls[0]
        self.assertIn('ON_ERROR_STOP=1', session['arguments'])
        statements = session['stdin']
        order = ["SET lock_timeout = '30s';", 'BEGIN;', " IN SHARE MODE' FROM pg_tables WHERE schemaname = 'public' \\gexec",
                 'json_build_object(', "pg_create_restore_point(:'point')", 'COMMIT;']
        positions = [statements.index(part) for part in order]
        self.assertEqual(sorted(positions), positions)
        # and the name is a psql variable, never part of the SQL text
        self.assertIn('point=gd4-tb', session['arguments'])
        self.assertNotIn('gd4-tb', statements)

    def test_givenRestorePoint_whenCreated_thenManifestWrittenThenWalSwitchedAndArchived(self):
        # Given / When: a restore point
        result = run('--name', 'gd4-tb', '--manifest', '{manifest}', '--lock-timeout', '10')

        # Then the manifest is exactly the counts of the locked transaction
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(MANIFEST_LINE + '\n', result.manifest)
        self.assertIn("SET lock_timeout = '10s';", result.calls[0]['stdin'])
        # and the WAL is switched and checked into the repository afterwards
        self.assertIn('SELECT pg_switch_wal()', result.calls[1]['arguments'])
        self.assertEqual(['--stanza=hookrelay', 'check'], result.calls[2]['arguments'][-2:])
        self.assertIn('restore-point: created gd4-tb at 0/A08BF78 (2026-12-12T10:15:00.123456Z)', result.stdout)

    # ==================== FAILURES ====================

    def test_givenLockTimeout_whenRun_thenExitOneNoManifestAndNothingArchived(self):
        # Given a transaction that fails (a lock wait above --lock-timeout)
        # When the script runs
        result = run('--name', 'gd4-tb', '--manifest', '{manifest}', fail='psql')

        # Then it exits 1, writes no manifest and neither switches nor checks WAL
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('no restore point was created', result.stderr)
        self.assertIsNone(result.manifest)
        self.assertEqual(1, len(result.calls))

    def test_givenArchiveCheckFails_whenRun_thenExitOneNamingTheCreatedPoint(self):
        # Given a repository check that fails after the point was created
        # When the script runs
        result = run('--name', 'gd4-tb', '--manifest', '{manifest}', fail='check')

        # Then it exits 1 and says the point exists but may not be archived
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('restore point gd4-tb was created at 0/A08BF78, but pgbackrest.sh check failed', result.stderr)


if __name__ == '__main__':
    unittest.main()
