"""Integration tests of scripts/backup/restore-point.sh (and of pgbackrest.sh info) against a real
PostgreSQL with pgBackRest (game day 3, R9.2-GD3-GD4-RP-TIMEOUT): the manifest is exactly the state of the
restore point although the counting runs after the locks are gone, writers never wait longer than the
bound, and in a deadlock a transaction that starts to wait during the attempt is not the victim.

Set HOOKRELAY_RESTORE_POINT_IMAGE to a hookrelay-postgres image (deploy/postgres/Dockerfile) to run them;
they need Docker. Every ordering is forced (an open transaction, a commit held by a missing synchronous
standby, a count held by an advisory lock), none depends on timing or load. The proof of exactness is a
real pgBackRest restore to the named point. Containers without a network; synthetic data only.
"""
import json
import os
import secrets
import shutil
import subprocess
import tempfile
import threading
import time
import unittest
import uuid
from pathlib import Path

BACKUP = Path(os.environ.get('HOOKRELAY_TEST_RESTORE_POINT_SCRIPT',
                             Path(__file__).resolve().parent / 'backup' / 'restore-point.sh')).resolve().parent
IMAGE = os.environ.get('HOOKRELAY_RESTORE_POINT_IMAGE', '')
SCHEMA = '''
CREATE TABLE flyway_schema_history (installed_rank int PRIMARY KEY, version text, success boolean NOT NULL);
INSERT INTO flyway_schema_history VALUES (1, '1', true);
CREATE TABLE deliveries (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, note text);
CREATE TABLE events (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, note text);
CREATE TABLE outbox_messages (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, note text);
INSERT INTO deliveries (note) SELECT 'seed' FROM generate_series(1, 3);
INSERT INTO events (note) SELECT 'seed' FROM generate_series(1, 5);
'''
# Holds the counting: manifest.sql of a copied script directory starts with this.
HELD_COUNT = 'DO $$ BEGIN PERFORM pg_advisory_lock(42); END $$;\n'
# docker compose exec -T postgres CMD... -> docker exec; docker compose config -> the service's roles.
SHIM = '''#!/usr/bin/env bash
if [ "$1" = config ]; then
  echo '{"services": {"postgres": {"environment": {"POSTGRES_USER": "postgres", "POSTGRES_DB": "hookrelay"}}}}'
  exit 0
fi
[ "$1 $2 $3" = "exec -T postgres" ] || exit 99
shift 3
exec docker exec -i CONTAINER "$@"
'''


def docker(*arguments, check=True, **options):
    return subprocess.run(['docker', *arguments], check=check, capture_output=True, text=True, **options)


class Session:
    """One psql session, driven statement by statement."""

    def __init__(self, container):
        self.process = subprocess.Popen(['docker', 'exec', '-i', container, 'bash', '-c', 'exec psql -U postgres -d hookrelay -qAt 2>&1'],
                                        stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)

    def send(self, sql):
        self.process.stdin.write(sql + ';\n\\echo ::done\n')
        self.process.stdin.flush()

    def result(self):
        lines = []
        while (line := self.process.stdout.readline()) and line != '::done\n':
            lines.append(line.rstrip('\n'))
        return '\n'.join(lines)

    def run(self, sql):
        self.send(sql)
        return self.result()

    def close(self):
        self.process.stdin.close()
        self.process.stdout.close()
        self.process.wait(timeout=30)


@unittest.skipUnless(IMAGE and shutil.which('docker'),
                     'set HOOKRELAY_RESTORE_POINT_IMAGE to a hookrelay-postgres image, with Docker, to run it')
class RestorePointPostgresTest(unittest.TestCase):
    LOCK_WAITS = "SELECT count(*) FROM pg_locks WHERE NOT granted AND mode = 'ShareLock'"

    @classmethod
    def setUpClass(cls):
        cls.temporary = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.temporary.cleanup)
        cls.work = Path(cls.temporary.name)
        cls.secrets = cls.work / 'secrets'
        cls.secrets.mkdir()
        for name in ('postgres-superuser-password', 'pgbackrest-repo1-cipher-pass'):
            (cls.secrets / name).write_text(secrets.token_urlsafe(48))
            (cls.secrets / name).chmod(0o444)
        cls.work.chmod(0o755)
        cls.name = f'hr-restore-point-{uuid.uuid4().hex[:8]}'
        # a standby that does not exist: only a session that asks for synchronous_commit = on waits for it
        cls.start(cls.name, 'data', command=('postgres', '-c', 'synchronous_standby_names=missing', '-c', 'synchronous_commit=local'))
        cls.wait(lambda: cls.sql("SELECT pg_postmaster_start_time() IS NOT NULL", check=False) == 't'
                 and 'listening on IPv4' in docker('logs', cls.name).stderr, 'PostgreSQL')
        cls.sql(SCHEMA)
        for command in (('stanza-create',), ('--type=full', 'backup')):
            docker('exec', cls.name, 'pgbackrest', '--stanza=hookrelay', *command)
        cls.shim = cls.work / 'compose'
        cls.shim.write_text(SHIM.replace('CONTAINER', cls.name))
        cls.shim.chmod(0o755)

    @classmethod
    def run_options(cls, data):
        for volume in (f'{cls.name}-{data}', f'{cls.name}-repo'):
            docker('volume', 'create', volume)
            cls.addClassCleanup(docker, 'volume', 'rm', '-f', volume, check=False)
        return ('--network', 'none', '-v', f'{cls.name}-{data}:/var/lib/postgresql', '-v', f'{cls.name}-repo:/var/lib/pgbackrest',
                '-v', f'{cls.secrets}:/run/secrets:ro', '--tmpfs', '/run/pgbackrest:uid=999,gid=999,mode=0700,size=16m',
                '-e', 'POSTGRES_DB=hookrelay', '-e', 'POSTGRES_PASSWORD_FILE=/run/secrets/postgres-superuser-password',
                '-e', 'HOOKRELAY_PGBACKREST_REPO_TYPE=posix')

    @classmethod
    def start(cls, name, data, *options, command=()):
        arguments = cls.run_options(data)
        docker('run', '-d', '--name', name, *arguments, *options, IMAGE, *command)
        cls.addClassCleanup(docker, 'rm', '-f', name, check=False)

    @staticmethod
    def wait(condition, what, seconds=120):
        deadline = time.monotonic() + seconds
        while not condition():
            if time.monotonic() > deadline:
                raise AssertionError(f'{what}: not within {seconds} s')
            time.sleep(0.05)

    @classmethod
    def sql(cls, statement, container=None, check=True):
        return docker('exec', '-i', container or cls.name, 'psql', '-U', 'postgres', '-d', 'hookrelay', '-qAt', '-v', 'ON_ERROR_STOP=1',
                      '-f', '-', input=statement, check=check).stdout.strip()

    def setUp(self):
        self.point = f'rp-{uuid.uuid4().hex[:8]}'
        self.manifest = self.work / f'{self.point}.json'

    def session(self):
        session = Session(self.name)
        self.addCleanup(session.close)
        return session

    def script(self, *options, directory=BACKUP):
        """restore-point.sh in the background; the returned function waits for (exit status, output)."""
        process = subprocess.Popen(['bash', str(directory / 'restore-point.sh'), '--name', self.point, '--manifest', str(self.manifest), *options],
                                   stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, stdin=subprocess.DEVNULL,
                                   env={'PATH': os.environ['PATH'], 'HOME': os.environ['HOME'], 'HOOKRELAY_COMPOSE': str(self.shim)})

        def finished():
            output, _ = process.communicate(timeout=180)
            return process.returncode, output
        return finished

    def held_count(self):
        """A copy of scripts/backup whose manifest.sql waits for advisory lock 42 before it counts."""
        directory = self.work / self.point / 'scripts' / 'backup'
        shutil.copytree(BACKUP, directory)
        (directory / 'manifest.sql').write_text(HELD_COUNT + (BACKUP / 'manifest.sql').read_text())
        return directory

    def counts(self):
        return json.loads(self.manifest.read_text())['tables']

    def points_in_log(self):
        return docker('logs', self.name).stderr.count(f'restore point "{self.point}" created')

    def waiting(self, event_type, event):
        return self.sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = '%s' AND wait_event = '%s'" % (event_type, event)) != '0'

    def restored_counts(self, point=None):
        """The row counts after a pgBackRest restore to the point into a new volume, without archiving."""
        point = point or self.point
        data = f'restore-{point}'
        docker('run', '--rm', *self.run_options(data), '--user', '999:999', '--entrypoint', 'bash', IMAGE, '-c',
               'render-pgbackrest.sh && exec pgbackrest --stanza=hookrelay --type=name --target="$1" --target-action=promote restore',
               'restore', point)
        name = f'{self.name}-{data}'
        self.start(name, data, '-e', 'HOOKRELAY_ARCHIVE=off')
        self.wait(lambda: self.sql('SELECT NOT pg_is_in_recovery()', container=name, check=False) == 't', 'the restored server')
        return json.loads(self.sql((BACKUP / 'manifest.sql').read_text(), container=name))['tables']

    # ==================== EXACTNESS ====================

    def test_givenWritesBetweenThePointAndTheCount_whenRestoredToThePoint_thenTheManifestIsExact(self):
        # Given: the point exists and its count is held; the locks are gone
        holder, writer = self.session(), self.session()
        holder.run('SELECT pg_advisory_lock(42)')
        before = {table: int(self.sql(f'SELECT count(*) FROM {table}')) for table in ('events', 'deliveries', 'outbox_messages')}
        finished = self.script(directory=self.held_count())
        self.wait(lambda: self.points_in_log() == 1 and self.waiting('Lock', 'advisory'), 'the held count')

        # When: writers insert and delete before the count runs, synchronously and asynchronously
        written = writer.run("SET lock_timeout = '1s'; INSERT INTO events (note) VALUES ('after'), ('after');\n"
                             "SET synchronous_commit = off; INSERT INTO outbox_messages (note) VALUES ('after');\n"
                             "DELETE FROM deliveries WHERE id = (SELECT min(id) FROM deliveries);")
        truncated = writer.run('TRUNCATE outbox_messages')
        now = {table: int(self.sql(f'SELECT count(*) FROM {table}')) for table in before}
        holder.run('SELECT pg_advisory_unlock(42)')
        status, output = finished()

        # Then: no writer waited, the manifest is the state before them, and so is the restored database.
        # (TRUNCATE is not MVCC-safe, PostgreSQL documentation 13.6: the count's locks refuse it.)
        self.assertEqual('', written)
        self.assertIn('lock timeout', truncated)
        self.assertEqual(0, status, output)
        self.assertEqual({'events': before['events'] + 2, 'deliveries': before['deliveries'] - 1,
                          'outbox_messages': before['outbox_messages'] + 1}, now)
        self.assertEqual(before, {table: self.counts()[table] for table in before})
        self.assertEqual(self.counts(), self.restored_counts())

    def test_givenCommitRecordWrittenButNotVisible_whenRun_thenNoPointUntilTheCommitIsInTheSnapshot(self):
        # Given: a commit that has written its WAL record and waits for a synchronous standby that does not
        # exist (a slow WAL flush holds it at the same place): other sessions do not see its row yet
        events = int(self.sql('SELECT count(*) FROM events'))
        writer = self.session()
        writer.run('SET synchronous_commit = on')
        writer.send("INSERT INTO events (note) VALUES ('committing')")
        self.wait(lambda: self.waiting('IPC', 'SyncRep'), 'the stalled commit')

        # When: a point with a snapshot but without locks, and the script
        naive = self.sql("BEGIN ISOLATION LEVEL REPEATABLE READ;\nSELECT count(*) FROM events;\n"
                         f"SELECT pg_create_restore_point('naive-{self.point}');\nCOMMIT;")
        status, output = self.script('--timeout', '1')()

        # Then: the snapshot alone misses the row; the script makes no point
        self.assertEqual(str(events), naive.splitlines()[0])
        self.assertEqual(1, status, output)
        self.assertIn('no restore point was created', output)
        self.assertEqual(0, self.points_in_log())
        self.assertFalse(self.manifest.exists())

        # When: the commit ends and the same command runs again
        self.sql("SELECT pg_cancel_backend(pid) FROM pg_stat_activity WHERE wait_event = 'SyncRep'")
        self.assertIn('already committed locally', writer.result())
        status, output = self.script()()

        # Then
        self.assertEqual(0, status, output)
        self.assertEqual(events + 1, self.counts()['events'])
        self.assertEqual(self.counts(), self.restored_counts())
        # and the row's commit record did precede the point made without locks: a restore to it has the row
        self.assertEqual(events + 1, self.restored_counts(f'naive-{self.point}')['events'])

    def test_givenCommitWhileTheLocksAreAwaited_whenTheyAreGranted_thenTheSnapshotHoldsIt(self):
        # Given: an open transaction, and the script waiting for its lock
        application, observer = self.session(), self.session()
        application.run("BEGIN; INSERT INTO events (note) VALUES ('open')")
        finished = self.script('--lock-wait', '900')
        self.wait(lambda: observer.run(self.LOCK_WAITS) != '0', 'the waiting script')

        # When: it commits while the script waits
        application.run('COMMIT')
        status, output = finished()

        # Then: the snapshot was taken after the wait, not when the transaction began
        self.assertEqual(0, status, output)
        self.assertEqual(int(self.sql('SELECT count(*) FROM events')), self.counts()['events'])

    # ==================== WRITERS ====================

    def test_givenOpenTransaction_whenTheLocksAreRetried_thenOtherWritersWaitAtMostTheBound(self):
        # Given: a transaction that keeps its lock on the last table, so every attempt fails
        blocker, writer = self.session(), self.session()
        blocker.run("BEGIN; INSERT INTO outbox_messages (note) VALUES ('open')")
        finished = self.script('--timeout', '4', '--lock-wait', '250')
        stop, errors, writes = threading.Event(), [], []

        # When: a writer of the tables that each attempt has already locked writes all the time
        def write():
            while not stop.is_set():
                answer = writer.run("SET lock_timeout = '900ms'; INSERT INTO events (note) VALUES ('meanwhile')")
                (errors if answer else writes).append(answer)
                time.sleep(0.01)
        thread = threading.Thread(target=write)
        thread.start()
        status, output = finished()
        stop.set()
        thread.join()

        # Then: the script gives up without a point, and no write waited 900 ms
        self.assertEqual(1, status, output)
        self.assertIn('no restore point was created', output)
        self.assertGreaterEqual(output.count('the writers were released'), 2, output)
        self.assertEqual(0, self.points_in_log())
        self.assertEqual([], errors)
        self.assertGreater(len(writes), 0)
        blocker.run('COMMIT')

    def test_givenLockOrderOfADeadlock_whenBothWait_thenTheApplicationsTransactionCommits(self):
        # Given: a transaction that holds events while the script holds deliveries and waits for events
        application, observer = self.session(), self.session()
        application.run("BEGIN; INSERT INTO events (note) VALUES ('first')")
        finished = self.script('--lock-wait', '900')
        self.wait(lambda: observer.run(self.LOCK_WAITS) != '0', 'the waiting script')

        # When: it now needs deliveries, the reverse order
        answer = application.run("INSERT INTO deliveries (note) VALUES ('second'); COMMIT;")
        status, output = finished()

        # Then: this transaction is not the victim (it starts to wait during the attempt; one that has waited
        # for most of deadlock_timeout before it can be), and the script succeeds on a later attempt with its rows
        self.assertEqual('', answer)
        self.assertEqual(0, status, output)
        self.assertEqual(int(self.sql('SELECT count(*) FROM deliveries')), self.counts()['deliveries'])
        self.assertEqual(1, self.points_in_log())

    # ==================== THE REPOSITORY'S LIST ====================

    def test_givenBackup_whenInfoAsJson_thenItIsOneJsonDocumentWithTheNewestLabel(self):
        # When: the wrapper lists the repository as JSON and as text
        texts = [subprocess.run(['bash', str(BACKUP / 'pgbackrest.sh'), 'info', *options], check=True, capture_output=True, text=True,
                                env={'PATH': os.environ['PATH'], 'HOOKRELAY_COMPOSE': str(self.shim)}).stdout for options in (['--output=json'], [])]

        # Then
        label = json.loads(texts[0])[0]['backup'][-1]['label']
        self.assertRegex(label, r'^[0-9]{8}-[0-9]{6}F$')
        self.assertIn(f'full backup: {label}', texts[1])

    # ==================== FAILURES AFTER THE POINT ====================

    def test_givenTheCountFails_whenThePointExists_thenNoManifestNoRetryAndANewNameIsAskedFor(self):
        # Given: a count that ends with an error after the point
        directory = self.held_count()
        (directory / 'manifest.sql').write_text('SELECT 1 / 0;\n')

        # When
        status, output = self.script(directory=directory)()

        # Then
        self.assertEqual(1, status, output)
        self.assertIn('choose a new name', output)
        self.assertEqual(1, self.points_in_log())
        self.assertFalse(self.manifest.exists())


if __name__ == '__main__':
    unittest.main()
