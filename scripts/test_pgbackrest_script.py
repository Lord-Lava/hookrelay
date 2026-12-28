"""Tests of the arguments of scripts/backup/pgbackrest.sh: `info --output=json` reaches pgBackRest (it was
dropped, so the text output was read as JSON in game day 3), and an argument the wrapper does not know is a
usage error. HOOKRELAY_COMPOSE is a fake that prints its arguments. No Docker.
"""
import os
import shlex
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / 'backup' / 'pgbackrest.sh'


class PgbackrestScriptTest(unittest.TestCase):

    def run_script(self, *arguments):
        with tempfile.TemporaryDirectory() as directory:
            fake = Path(directory) / 'compose'
            fake.write_text('#!/bin/sh\necho "$@"\n')
            fake.chmod(0o755)
            environment = {'PATH': os.environ['PATH'], 'HOOKRELAY_COMPOSE': str(fake)}
            return subprocess.run(['bash', str(SCRIPT), *arguments], capture_output=True, text=True, timeout=30,
                                  env=environment, check=False)

    def test_givenKnownArguments_whenRun_thenTheyReachPgbackrest(self):
        cases = ((('stanza-create',), 'stanza-create'), (('check',), 'check'), (('verify',), 'verify'),
                 (('backup', 'full'), '--type=full backup'), (('backup', 'diff'), '--type=diff backup'),
                 (('info',), 'info'), (('info', '--output=json'), 'info --output=json'),
                 (('info', '--output=text', '--set=20261227-013001F_20261227-083343D'),
                  'info --output=text --set=20261227-013001F_20261227-083343D'))
        for arguments, command in cases:
            with self.subTest(arguments=arguments):
                # When
                result = self.run_script(*arguments)

                # Then
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(f'exec -T postgres pgbackrest --stanza=hookrelay {command}\n', result.stdout)

    def test_givenScriptPipedToBash_whenRun_thenTheLinesAfterItStillRun(self):
        with tempfile.TemporaryDirectory() as directory:
            # Given a compose that reads its standard input, as `docker compose exec -T` does
            fake = Path(directory) / 'compose'
            fake.write_text('#!/bin/sh\ncat >/dev/null\n')
            fake.chmod(0o755)

            # When
            result = subprocess.run(['bash', '-s'], input=f'bash {shlex.quote(str(SCRIPT))} check\necho AFTER\n',
                                    capture_output=True, text=True, timeout=30, check=False,
                                    env={'PATH': os.environ['PATH'], 'HOOKRELAY_COMPOSE': str(fake)})

            # Then
            self.assertEqual('AFTER\n', result.stdout, result.stderr)

    def test_givenUnknownArgument_whenRun_thenUsageErrorAndNothingRuns(self):
        for arguments in ((), ('restore',), ('backup',), ('backup', 'incr'), ('backup', 'full', '--dry-run'), ('check', 'now'),
                          ('verify', '--output=text'), ('info', 'json'), ('info', '--output=yaml'), ('info', '--output', 'json'),
                          ('info', '--config=/tmp/x'), ('info', '--set=latest')):
            with self.subTest(arguments=arguments):
                # When
                result = self.run_script(*arguments)

                # Then
                self.assertEqual(2, result.returncode)
                self.assertIn('usage: pgbackrest.sh', result.stderr)
                self.assertEqual('', result.stdout)


if __name__ == '__main__':
    unittest.main()
