"""Tests for scripts/backup/restore-point.sh (remediation steps R8.5 and R9.2): the restore point
and the snapshot of its manifest come from one bounded barrier of SHARE locks on every table, the locks
are gone before the rows are counted, a lock wait or a deadlock is retried, nothing is written or
archived when no point was made, and the point's WAL segment is read back from the
repository before the script reports success.

HOOKRELAY_COMPOSE points at a fake `docker compose` that records its arguments and standard input
(pgbackrest.sh uses the same variable), resolves the postgres service's environment for `config`,
answers psql with a manifest line and the restore point's LSN, and fails the step named in FAKE_FAIL.
FAKE_ERRORS are the errors of the first sessions, one per attempt.
scripts/test_restore_point_postgres.py runs the script against a real PostgreSQL.
One test leaves HOOKRELAY_COMPOSE unset and puts a fake `docker` first on PATH to see the default
Compose command. No Docker.
"""
import json
import os
import shlex
import subprocess
import tempfile
import unittest
from pathlib import Path

# A mutation run (red-first evidence) points this at an edited copy next to copies of its siblings.
SCRIPT = Path(os.environ.get('HOOKRELAY_TEST_RESTORE_POINT_SCRIPT',
                             Path(__file__).resolve().parent / 'backup' / 'restore-point.sh'))
DEPLOY = SCRIPT.resolve().parent.parent.parent / 'deploy'
MANIFEST_LINE = json.dumps({'tables': {'events': 67}, 'flyway': {'installed_rank': 35, 'version': '35'}})
LSN = '0/A08BF78'
WALFILE = '00000001000000000000000A'
# The fake reads its settings from settings.json next to itself: the default Compose command runs
# under `env -i`, which passes PATH and HOME only.
FAKE_COMPOSE = '''#!/usr/bin/env python3
import json, os, sys
here = os.path.dirname(os.path.abspath(__file__))
settings = json.load(open(os.path.join(here, 'settings.json')))
arguments = sys.argv[1:]
if arguments[:1] == ['compose']:
    arguments = arguments[1:]
if 'exec' in arguments and '-f' not in arguments:
    sys.stdin.read()  # docker compose exec -T forwards standard input
stdin = sys.stdin.read() if '-f' in arguments and '-' in arguments else None
with open(os.path.join(here, 'compose.log'), 'a') as log:
    log.write(json.dumps({'arguments': sys.argv[1:], 'stdin': stdin}) + '\\n')
fail = settings.get('FAKE_FAIL', '')
text = ' '.join(arguments)
if 'config' in arguments:
    environment = json.loads(settings.get('FAKE_POSTGRES_ENVIRONMENT', '{}'))
    print(json.dumps({'name': 'hookrelay-prod', 'services': {'postgres': {'environment': environment}}}))
elif stdin is not None:
    sessions = sum(1 for line in open(os.path.join(here, 'compose.log')) if json.loads(line)['stdin'] is not None)
    errors = settings.get('FAKE_ERRORS', [])
    if sessions <= len(errors):
        print('psql:<stdin>:7: ' + errors[sessions - 1], file=sys.stderr)
        sys.exit(3)
    print(settings.get('FAKE_POINT', 'LSN 2026-12-12T10:15:00.123456Z'))
    if fail == 'count':
        print('psql:<stdin>:9: ERROR:  57014', file=sys.stderr)
        sys.exit(3)
    print(settings['FAKE_MANIFEST_LINE'])
    print(settings.get('FAKE_SAME_TABLES', 't'))
elif 'pg_walfile_name' in text:
    if fail == 'walfile':
        sys.exit(1)
    print(settings.get('FAKE_WALFILE', 'WALFILE'))
elif 'pg_switch_wal()' in text:
    if fail == 'switch':
        sys.exit(1)
elif 'archive-get' in text:
    if fail == 'archive-get':
        sys.exit(1)
elif 'pgbackrest' in arguments and fail == 'check':
    sys.exit(1)
'''.replace('LSN', LSN).replace("'WALFILE'", repr(WALFILE))


class Run:

    def __init__(self, directory, result):
        self.returncode, self.stdout, self.stderr = result.returncode, result.stdout, result.stderr
        log = directory / 'compose.log'
        self.calls = [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []
        manifest = directory / 'm.json'
        self.manifest = manifest.read_text() if manifest.exists() else None

    def session(self):
        return next(call for call in self.calls if call['stdin'] is not None)


def run(*arguments, fail='', extra=None, compose=True, env_text=None, piped=False):
    with tempfile.TemporaryDirectory() as temporary:
        directory = Path(temporary)
        fake = directory / ('compose' if compose else 'docker')
        fake.write_text(FAKE_COMPOSE)
        fake.chmod(0o755)
        (directory / 'settings.json').write_text(json.dumps({'FAKE_FAIL': fail, 'FAKE_MANIFEST_LINE': MANIFEST_LINE,
                                                              **(extra or {})}))
        environment = {'PATH': os.environ['PATH'], 'HOME': temporary}
        if compose:
            environment['HOOKRELAY_COMPOSE'] = str(fake)
        else:
            environment['PATH'] = f'{directory}{os.pathsep}{environment["PATH"]}'
        if env_text is not None:
            (directory / 'env.prod').write_text(env_text)
        substitutions = {'{manifest}': str(directory / 'm.json'), '{env}': str(directory / 'env.prod')}
        command = ['bash', str(SCRIPT)] + [substitutions.get(argument, argument) for argument in arguments]
        script = ''
        if piped:  # the script is a line of a script piped to `bash -s`
            command, script = ['bash', '-s'], f'{shlex.join(command)}\necho AFTER\n'
        result = subprocess.run(command, env=environment, input=script, capture_output=True, text=True,
                                timeout=30, check=False)
        return Run(directory, result)


POINT = ('--name', 'gd4-tb', '--manifest', '{manifest}')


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

    def test_givenInvalidTimeout_whenRun_thenUsageErrorBeforeTheDatabase(self):
        for timeout in ('0', '-1', '10000', '5s', "5'; SELECT 1; --", ''):
            with self.subTest(timeout=timeout):
                # Given a timeout that is not 1 to 9999 seconds
                # When the script starts
                result = run(*POINT, '--timeout', timeout)

                # Then it is a usage error and nothing reaches the database
                self.assertEqual(2, result.returncode, result.stderr)
                self.assertEqual([], result.calls)

    def test_givenInvalidLockWait_whenRun_thenUsageErrorBeforeTheDatabase(self):
        for lock_wait in ('0', '9', '901', '1000', '250ms', ''):
            with self.subTest(lock_wait=lock_wait):
                # Given a bound that is not 10 to 900 ms (from 1 s on, the deadlock check of a transaction it blocks runs)
                # When the script starts
                result = run(*POINT, '--lock-wait', lock_wait)

                # Then it is a usage error and nothing reaches the database
                self.assertEqual(2, result.returncode, result.stderr)
                self.assertEqual([], result.calls)

    # ==================== ONE BOUNDED BARRIER ====================

    def test_givenRestorePoint_whenRun_thenThePointIsMadeUnderTheLocksAndTheCountAfterThem(self):
        # Given / When: a restore point with the defaults
        result = run(*POINT)

        # Then one psql session runs: the bound, the locks, the point, their release, and only then the count
        self.assertEqual(0, result.returncode, result.stderr)
        session = result.session()
        self.assertIn('ON_ERROR_STOP=1', session['arguments'])
        statements = session['stdin']
        # Keep this order assertion: the tests against a real PostgreSQL alone do not catch a point that is
        # created after the locks are released, because no writer hits that gap of microseconds there.
        order = ["SET deadlock_timeout = '50ms';", " FROM pg_tables WHERE schemaname = 'public' \\gset",
                 'BEGIN ISOLATION LEVEL REPEATABLE READ;', "SET LOCAL statement_timeout = '250ms';",
                 'LOCK TABLE :tables IN ACCESS SHARE MODE;', 'SAVEPOINT barrier', 'LOCK TABLE :tables IN SHARE MODE',
                 'SET LOCAL statement_timeout = 0', "pg_create_restore_point(:'point')", 'ROLLBACK TO SAVEPOINT barrier;',
                 'json_build_object(', 'COMMIT;']
        positions = [statements.index(part) for part in order]
        self.assertEqual(sorted(positions), positions)
        # and the barrier is one query string: no statement ends it between the savepoint and the release
        barrier = statements[statements.index('SAVEPOINT barrier'):statements.index('ROLLBACK TO SAVEPOINT barrier;')]
        self.assertEqual(barrier.count(';'), barrier.count('\\;'))
        # and no query before the locks can freeze the snapshot
        before = statements[statements.index('BEGIN ISOLATION'):statements.index('LOCK TABLE :tables IN SHARE MODE')]
        self.assertNotIn('SELECT', before)
        # and the name is a psql variable, never part of the SQL text
        self.assertIn('point=gd4-tb', session['arguments'])
        self.assertNotIn('gd4-tb', statements)

    def test_givenLockWait_whenRun_thenItBoundsTheLocks(self):
        # Given / When: --lock-wait 900
        result = run(*POINT, '--lock-wait', '900')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("SET LOCAL statement_timeout = '900ms';", result.session()['stdin'])

    # ==================== RETRIES ====================

    def test_givenLockTimeoutAndDeadlock_whenRun_thenRetriedUntilTheLocksAreHeld(self):
        # Given two attempts that fail before the point
        # When the script runs
        result = run(*POINT, extra={'FAKE_ERRORS': ['ERROR:  57014', 'ERROR:  40P01']})

        # Then the third one makes the point, and each failed one was reported
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(3, len([call for call in result.calls if call['stdin'] is not None]))
        self.assertIn('attempt 1: a transaction kept a lock for more than 250 ms; the writers were released', result.stderr)
        self.assertIn('attempt 2: a deadlock with a running transaction; the writers were released', result.stderr)
        self.assertEqual(MANIFEST_LINE + '\n', result.manifest)

    def test_givenErrorThatIsNoLockFailure_whenRun_thenNoRetryAndANewNameIsAskedFor(self):
        for error in ('ERROR:  42P01', 'server closed the connection unexpectedly'):
            with self.subTest(error=error):
                # Given a session whose end does not say whether the point exists
                # When the script runs
                result = run(*POINT, extra={'FAKE_ERRORS': [error] * 5})

                # Then it stops at once
                self.assertEqual(1, result.returncode, result.stderr)
                self.assertEqual(1, len([call for call in result.calls if call['stdin'] is not None]))
                self.assertIn('choose a new name', result.stderr)
                self.assertNotIn('no restore point was created', result.stderr)
                self.assertIsNone(result.manifest)

    def test_givenDeploymentRoles_whenRun_thenPsqlUsesTheSuperuserAndDatabaseOfTheComposeConfig(self):
        # Given a postgres service with its own POSTGRES_USER and POSTGRES_DB
        environment = json.dumps({'POSTGRES_USER': 'hr_admin', 'POSTGRES_DB': 'hr_main'})

        # When the script runs
        result = run(*POINT, extra={'FAKE_POSTGRES_ENVIRONMENT': environment})

        # Then every psql call connects as that superuser to that database
        self.assertEqual(0, result.returncode, result.stderr)
        for call in result.calls:
            if 'psql' in call['arguments']:
                arguments = call['arguments']
                self.assertEqual(('hr_admin', 'hr_main'), (arguments[arguments.index('-U') + 1], arguments[arguments.index('-d') + 1]))

    def test_givenUnexpectedRoleNames_whenRun_thenExitOneBeforeTheDatabase(self):
        for environment in ({'POSTGRES_USER': 'admin; DROP'}, {'POSTGRES_DB': 'Hook Relay'}):
            with self.subTest(environment=environment):
                # Given a postgres service whose roles are not plain identifiers
                # When the script runs
                result = run(*POINT, extra={'FAKE_POSTGRES_ENVIRONMENT': json.dumps(environment)})

                # Then it fails before any psql call
                self.assertEqual(1, result.returncode, result.stderr)
                self.assertIn('unexpected POSTGRES_USER or POSTGRES_DB', result.stderr)
                self.assertEqual([], [call for call in result.calls if 'psql' in call['arguments']])

    # ==================== AFTER THE POINT: SWITCH, CHECK, READ BACK ====================

    def test_givenRestorePoint_whenCreated_thenManifestWrittenWalSwitchedArchivedAndReadBack(self):
        # Given / When: a restore point
        result = run(*POINT)

        # Then the manifest is exactly the counts of the point's snapshot
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(MANIFEST_LINE + '\n', result.manifest)
        # and afterwards, in this order: the segment's name, the WAL switch, the repository check, and
        # archive-get of that segment from the repository
        steps = [call['arguments'] for call in result.calls if call['stdin'] is None and 'config' not in call['arguments']]
        self.assertIn(f"SELECT pg_walfile_name('{LSN}')", steps[0])
        self.assertIn('SELECT pg_switch_wal()', steps[1])
        self.assertEqual(['--stanza=hookrelay', 'check'], steps[2][-2:])
        self.assertIn('archive-get', ' '.join(steps[3]))
        self.assertEqual(WALFILE, steps[3][-1])
        self.assertEqual(4, len(steps))
        self.assertIn(f'restore-point: created gd4-tb at {LSN} (2026-12-12T10:15:00.123456Z), manifest', result.stdout)
        self.assertIn(f'segment {WALFILE} archived', result.stdout)

    def test_givenNoComposeOverride_whenRun_thenTheDeploymentsComposeCommandWithItsSmtpFile(self):
        # Given the deployment's environment file with Keycloak SMTP on, and no HOOKRELAY_COMPOSE
        # When the script runs
        result = run(*POINT, '--env-file', '{env}', compose=False, env_text='KEYCLOAK_SMTP_ENABLED=true\n')

        # Then every Compose call reads that file and both Compose files of the deployment, as
        # restore-host.sh builds the command
        self.assertEqual(0, result.returncode, result.stderr)
        for call in result.calls:
            arguments = call['arguments']
            self.assertEqual(['compose', '--env-file'], arguments[:2])
            self.assertTrue(arguments[2].endswith('env.prod'))
            self.assertEqual(['-f', str(DEPLOY / 'compose.prod.yml'), '-f', str(DEPLOY / 'compose.smtp.yml')], arguments[3:7])

    def test_givenMissingEnvFileAndNoComposeOverride_whenRun_thenUsageError(self):
        # Given / When: no HOOKRELAY_COMPOSE and an environment file that does not exist
        result = run(*POINT, '--env-file', '{env}', compose=False)

        # Then it is a usage error before any Compose call
        self.assertEqual(2, result.returncode, result.stderr)
        self.assertIn('is missing (give --env-file)', result.stderr)
        self.assertEqual([], result.calls)

    # ==================== FAILURES ====================

    def test_givenNoAttemptGetsItsLocks_whenTheTimeoutEnds_thenExitOneNoManifestAndNothingArchived(self):
        # Given every attempt fails before the point
        # When the script runs with a timeout of 1 s
        result = run(*POINT, '--timeout', '1', extra={'FAKE_ERRORS': ['ERROR:  57014'] * 50})

        # Then it exits 1, writes no manifest and neither switches nor checks WAL
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('no restore point was created', result.stderr)
        self.assertIsNone(result.manifest)
        self.assertEqual([], [call for call in result.calls if call['stdin'] is None and 'config' not in call['arguments']])

    def test_givenNoUsableCountAfterThePoint_whenRun_thenExitOneNoRetryAndANewNameIsAskedFor(self):
        for fail, extra, message in (('count', {}, 'its rows were not counted'),
                                     ('', {'FAKE_SAME_TABLES': 'f'}, 'the tables of schema public changed'),
                                     ('', {'FAKE_SAME_TABLES': 't\nmore'}, 'unexpected output from psql')):
            with self.subTest(message=message):
                # Given a point that exists, without a manifest that belongs to it
                # When the script runs
                result = run(*POINT, fail=fail, extra=extra)

                # Then
                self.assertEqual(1, result.returncode, result.stderr)
                self.assertIn(message, result.stderr)
                self.assertIn('choose a new name', result.stderr)
                self.assertEqual(1, len([call for call in result.calls if call['stdin'] is not None]))
                self.assertIsNone(result.manifest)

    def test_givenUnexpectedPointLocation_whenRun_thenExitOneAndNoManifest(self):
        # Given psql output whose first line is not an LSN and a time
        # When the script runs
        result = run(*POINT, extra={'FAKE_POINT': 'X/Y 2026-12-12T10:15:00Z'})

        # Then it exits 1 and writes no manifest
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('unexpected restore point location', result.stderr)
        self.assertIsNone(result.manifest)

    def test_givenStepAfterThePointFails_whenRun_thenExitOneNamingTheCreatedPoint(self):
        cases = (('walfile', {}, 'its WAL segment name could not be read'),
                 ('', {'FAKE_WALFILE': '0000000100000000'}, 'its WAL segment name is unexpected'),
                 ('switch', {}, 'but the WAL switch failed'),
                 ('check', {}, 'but pgbackrest.sh check failed'),
                 ('archive-get', {}, f'but its WAL segment {WALFILE} cannot be read from the repository'))
        for fail, extra, message in cases:
            with self.subTest(fail=fail or extra):
                # Given a step after the restore point that fails
                # When the script runs
                result = run(*POINT, fail=fail, extra=extra)

                # Then it exits 1, says the point exists, and keeps its manifest
                self.assertEqual(1, result.returncode, result.stderr)
                self.assertIn(f'restore point gd4-tb was created at {LSN}', result.stderr)
                self.assertIn(message, result.stderr)
                self.assertEqual(MANIFEST_LINE + '\n', result.manifest)
                self.assertNotIn('restore-point: created', result.stdout)

    # ==================== STANDARD INPUT ====================

    def test_givenScriptPipedToBash_whenRun_thenTheLinesAfterItStillRun(self):
        # Given a script on standard input that calls restore-point.sh
        # When it runs
        result = run(*POINT, piped=True)

        # Then the line after the call runs as well
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertRegex(result.stdout, r'restore-point: created gd4-tb .*\nAFTER\n\Z')


if __name__ == '__main__':
    unittest.main()
