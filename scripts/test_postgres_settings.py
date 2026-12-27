"""The PostgreSQL command line of deploy/compose.prod.yml in a real container (maintainer decision 530 of
2026-12-27): the memory and checkpoint settings are active inside the service's memory limit, WAL
archiving keeps its own bound, and a killed server recovers every committed row with them.

Set HOOKRELAY_RESTORE_POINT_IMAGE to a hookrelay-postgres image (deploy/postgres/Dockerfile) to run it; it
needs Docker. No load: a few rows, one kill, one start. No network, synthetic data only.
"""
import os
import re
import secrets
import shutil
import subprocess
import tempfile
import time
import unittest
import uuid
from pathlib import Path

COMPOSE = Path(__file__).resolve().parent.parent / 'deploy' / 'compose.prod.yml'
IMAGE = os.environ.get('HOOKRELAY_RESTORE_POINT_IMAGE', '')


def docker(*arguments, check=True, **options):
    return subprocess.run(['docker', *arguments], check=check, capture_output=True, text=True, **options)


def service():
    """(command, memory limit, shm_size) of service postgres, read from the file's fixed layout."""
    text = re.search(r'^  postgres:\n(.*?)^  \w', COMPOSE.read_text(), re.M | re.S).group(1)
    command = re.findall(r'^      - (.+)$', re.search(r'^    command:\n(.*?)^    \w', text, re.M | re.S).group(1), re.M)
    return command, re.search(r'^          memory: (\w+)$', text, re.M).group(1), re.search(r'^    shm_size: (\w+)$', text, re.M).group(1)


@unittest.skipUnless(IMAGE and shutil.which('docker'),
                     'set HOOKRELAY_RESTORE_POINT_IMAGE to a hookrelay-postgres image, with Docker, to run it')
class PostgresSettingsTest(unittest.TestCase):

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        directory = Path(temporary.name)
        directory.chmod(0o755)
        for name in ('postgres-superuser-password', 'pgbackrest-repo1-cipher-pass'):
            (directory / name).write_text(secrets.token_urlsafe(48))
            (directory / name).chmod(0o444)
        self.name = f'hr-postgres-settings-{uuid.uuid4().hex[:8]}'
        self.addCleanup(docker, 'volume', 'rm', '-f', self.name, check=False)
        self.addCleanup(docker, 'rm', '-f', self.name, check=False)
        command, memory, shm = service()
        docker('run', '-d', '--name', self.name, '--network', 'none', '--memory', memory, '--shm-size', shm,
               '-v', f'{self.name}:/var/lib/postgresql', '-v', f'{directory}:/run/secrets:ro',
               '--tmpfs', '/run/pgbackrest:uid=999,gid=999,mode=0700,size=16m', '-e', 'HOOKRELAY_PGBACKREST_REPO_TYPE=posix',
               '-e', 'POSTGRES_PASSWORD_FILE=/run/secrets/postgres-superuser-password', IMAGE, *command)
        self.wait_ready()
        docker('exec', self.name, 'pgbackrest', '--stanza=hookrelay', 'stanza-create')

    def sql(self, statement, check=True):
        return docker('exec', self.name, 'psql', '-h', '127.0.0.1', '-U', 'postgres', '-qAt', '-v', 'ON_ERROR_STOP=1', '-c', statement,
                      check=check).stdout.strip()

    def wait_ready(self):
        deadline = time.monotonic() + 120
        while self.sql('SELECT 1', check=False) != '1':
            self.assertLess(time.monotonic(), deadline, 'PostgreSQL did not answer over TCP')
            time.sleep(0.2)

    def test_givenTheProductionCommand_whenStarted_thenTheDecidedSettingsAreActive(self):
        # When
        active = dict(line.split('|') for line in self.sql(
            "SELECT name, current_setting(name) || ' ' || source FROM pg_settings WHERE name IN "
            "('shared_buffers', 'checkpoint_timeout', 'max_wal_size', 'archive_timeout', 'shared_memory_type')").splitlines())

        # Then: the decided values, the image's bound of WAL archiving, and shared buffers outside /dev/shm
        self.assertEqual({'shared_buffers': '256MB command line', 'checkpoint_timeout': '15min command line',
                          'max_wal_size': '4GB command line', 'archive_timeout': '1min command line',
                          'shared_memory_type': 'mmap default'}, active)
        used = int(docker('exec', self.name, 'df', '-k', '--output=used', '/dev/shm').stdout.split()[-1])
        self.assertLess(used, 8 * 1024)

    def test_givenCommittedRowsNotYetInTheDataFiles_whenTheServerIsKilled_thenRecoveryRestoresThem(self):
        # Given: rows committed after the last checkpoint, and a transaction that never commits
        self.sql('CREATE TABLE probe (id int PRIMARY KEY)')
        self.sql('CHECKPOINT')
        self.sql('INSERT INTO probe SELECT generate_series(1, 1000)')
        open_transaction = subprocess.Popen(
            ['docker', 'exec', '-i', self.name, 'psql', '-h', '127.0.0.1', '-U', 'postgres', '-qAt'], stdin=subprocess.PIPE,
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
        open_transaction.stdin.write('BEGIN;\nINSERT INTO probe VALUES (-1);\n\\echo open\n')
        open_transaction.stdin.flush()
        self.assertEqual('open\n', open_transaction.stdout.readline())

        # When
        docker('kill', '--signal', 'KILL', self.name)
        open_transaction.communicate()
        docker('start', self.name)
        self.wait_ready()

        # Then: crash recovery ran from the checkpoint, and exactly the committed rows are there
        log = docker('logs', self.name).stderr
        self.assertIn('database system was not properly shut down; automatic recovery in progress', log)
        self.assertIn('redo done at', log)
        self.assertEqual('1000|1', self.sql('SELECT count(*), min(id) FROM probe'))
        self.assertEqual('4GB', self.sql('SHOW max_wal_size'))


if __name__ == '__main__':
    unittest.main()
