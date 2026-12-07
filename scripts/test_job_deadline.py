"""Tests of the in-container deadline of the backup job scripts (PR #51 review, maintainer comment 2).

deploy/bin/host-state.py sets HOOKRELAY_JOB_DEADLINE (Unix time) for a scheduled job. Killing the
`docker compose exec` client on the host does not stop the process inside the container, so each
script runs its in-container command under `timeout -k 60 <seconds left>` (scripts/backup/deadline.sh).
HOOKRELAY_COMPOSE points at a fake that records its arguments and prints what the scripts read.
No Docker, no database.
"""
import os
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
BACKUP = REPOSITORY / 'scripts' / 'backup'

FAKE_COMPOSE = '''#!/bin/sh
printf '%s\\n' "$*" >> "$FAKE_LOG"
case "$*" in
*"pg_database"*) echo 0 ;;
*" psql "*) echo '{}' ;;
*" pg_dump "*) echo synthetic-dump ;;
*"export_definitions"*) echo '{"users": []}' ;;
esac
'''


class JobDeadlineTest(unittest.TestCase):

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.work = Path(self.temporary.name)
        self.log = self.work / 'compose.log'
        self.compose = self.work / 'compose'
        self.compose.write_text(FAKE_COMPOSE)
        self.compose.chmod(0o755)

    def tearDown(self):
        self.temporary.cleanup()

    def run_script(self, *arguments, deadline=None):
        environment = {name: value for name, value in os.environ.items() if name != 'HOOKRELAY_JOB_DEADLINE'}
        environment.update(HOOKRELAY_COMPOSE=str(self.compose), FAKE_LOG=str(self.log))
        if deadline is not None:
            environment['HOOKRELAY_JOB_DEADLINE'] = str(deadline)
        return subprocess.run(['bash', *map(str, arguments)], capture_output=True, text=True, timeout=60,
                              env=environment, check=False)

    def execs(self, program):
        lines = self.log.read_text().splitlines() if self.log.exists() else []
        return [line.split() for line in lines if f' {program} ' in f' {line} ']

    def assertBounded(self, words, program, budget):
        prefix = words[:words.index(program)]
        self.assertEqual(['timeout', '-k', '60'], prefix[-4:-1], words)
        self.assertTrue(budget - 5 <= int(prefix[-1]) <= budget, words)

    # ==================== WITH A DEADLINE ====================

    def test_givenDeadline_whenEachJobScriptRuns_thenItsInContainerCommandRunsUnderTimeout(self):
        cases = ((BACKUP / 'pgbackrest.sh', ('backup', 'full'), 'pgbackrest'),
                 (BACKUP / 'pgbackrest.sh', ('verify',), 'pgbackrest'),
                 (BACKUP / 'pg-dump.sh', ('--plaintext-local-only', '--out-dir', 'OUT'), 'pg_dump'),
                 (BACKUP / 'rabbitmq-export-definitions.sh', ('--out-dir', 'OUT'), 'rabbitmqctl'))
        for script, arguments, program in cases:
            with self.subTest(script=script.name, arguments=arguments):
                # Given an hour left of the job's budget
                self.log.unlink(missing_ok=True)
                arguments = [str(self.work / 'out') if part == 'OUT' else part for part in arguments]

                # When
                result = self.run_script(script, *arguments, deadline=int(time.time()) + 3600)

                # Then
                self.assertEqual(0, result.returncode, result.stderr)
                commands = self.execs(program)
                self.assertTrue(commands, self.log.read_text())
                for words in commands:
                    self.assertBounded(words, program, 3600)

    def test_givenDeadline_whenPgDumpReadsItsManifest_thenThePsqlCallsAreBoundedToo(self):
        # Given
        # When
        result = self.run_script(BACKUP / 'pg-dump.sh', '--plaintext-local-only', '--out-dir', self.work / 'out',
                                 deadline=int(time.time()) + 600)

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        psql = self.execs('psql')
        self.assertEqual(3, len(psql))
        for words in psql:
            self.assertBounded(words, 'psql', 600)

    # ==================== WITHOUT OR WITH A BROKEN DEADLINE ====================

    def test_givenNoDeadline_whenRunByHand_thenNoTimeout(self):
        # Given an operator's run outside host-state.py
        # When
        result = self.run_script(BACKUP / 'pgbackrest.sh', 'check')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([['exec', '-T', 'postgres', 'pgbackrest', '--stanza=hookrelay', 'check']],
                         self.execs('pgbackrest'))

    def test_givenPassedDeadline_whenRun_thenFailsWithoutStartingAnything(self):
        # Given
        # When
        result = self.run_script(BACKUP / 'pgbackrest.sh', 'backup', 'diff', deadline=int(time.time()) - 1)

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn("the job's deadline has passed", result.stderr)
        self.assertFalse(self.log.exists())

    def test_givenMalformedDeadline_whenRun_thenUsageError(self):
        for value in ('soon', '-5', '12.5', ''):
            with self.subTest(value=value):
                # Given
                self.log.unlink(missing_ok=True)

                # When
                result = self.run_script(BACKUP / 'rabbitmq-export-definitions.sh', '--out-dir', self.work / 'out',
                                         deadline=value)

                # Then
                if value == '':
                    self.assertEqual(0, result.returncode, result.stderr)
                else:
                    self.assertEqual(2, result.returncode)
                    self.assertIn('HOOKRELAY_JOB_DEADLINE must be a Unix time', result.stderr)
                    self.assertFalse(self.log.exists())


if __name__ == '__main__':
    unittest.main()
