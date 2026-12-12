"""Tests for scripts/backup/restore-drill.sh: its argument rules and the containers it starts.

A fake `docker` first on PATH records every call: its arguments, its standard input and, for a
`run` that mounts /run/secrets, the files of the mounted directory at that moment. `network inspect`
finds no network, `network`, `volume`, `rm` and `run --rm` (the pgBackRest restore) succeed and `run -d` (the PostgreSQL server)
fails, so the drill stops at its server container and writes a FAIL report. The tests read the
recorded calls: which restore type pgBackRest gets, and which password files the entrypoint of the
server is told to read. With server_up=True the fake plays a healthy server and backend instead
(psql answers, readiness 200), so the drill runs to its PASS report. No Docker.
"""
import json
import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / 'backup' / 'restore-drill.sh'
MANIFEST = {'tables': {'events': 2, 'deliveries': 2}, 'flyway': {'installed_rank': 30, 'version': '30'}}
FAKE_DOCKER = '''#!/usr/bin/env python3
import json, os, sys
arguments = sys.argv[1:]
stdin = sys.stdin.read() if arguments[:1] == ['exec'] and '-i' in arguments else None
secrets = None
for argument in arguments:
    if argument.endswith(':/run/secrets:ro'):
        directory = argument[:-len(':/run/secrets:ro')]
        secrets = {name: open(os.path.join(directory, name)).read() for name in sorted(os.listdir(directory))
                   if os.path.isfile(os.path.join(directory, name))}
with open(os.environ['FAKE_DOCKER_LOG'], 'a') as log:
    log.write(json.dumps({'arguments': arguments, 'stdin': stdin, 'secrets': secrets}) + '\\n')
server_up = os.environ.get('FAKE_DOCKER_SERVER') == 'up'
command = arguments[0]
if arguments[:2] == ['network', 'inspect']:
    sys.exit(1)  # no restore network exists yet
if command == 'run' and '-d' in arguments[:2] and not server_up:
    sys.exit(1)
if command == 'run' and any('/dev/tcp/' in argument for argument in arguments):
    print('200')
elif command == 'inspect':
    print('true')
elif command == 'exec':
    text = (stdin or '') + ' '.join(arguments)
    if 'pg_is_in_recovery()' in text and 'json_build_object' not in text:
        print('t')
    elif "'tables'" in text:
        print(os.environ['FAKE_MANIFEST'])
    elif "'in_recovery'" in text:
        print(json.dumps({'in_recovery': False, 'failed_migrations': 0, 'in_progress_deliveries': 0,
                          'in_flight_outbox_rows': 0}))
    elif 'FROM pg_database' in text:
        print('0')
'''
PASSWORD_FILE_SETTINGS = ('POSTGRES_PASSWORD_FILE=', 'HOOKRELAY_DB_APP_PASSWORD_FILE=',
                          'HOOKRELAY_KEYCLOAK_DB_PASSWORD_FILE=')
THROWAWAY = re.compile(r'[0-9a-f]{48}\n')


class DrillRun:

    def __init__(self, directory, returncode, stderr):
        self.returncode = returncode
        self.stderr = stderr
        log = directory / 'docker.log'
        self.docker_calls = [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []
        report = directory / 'report.json'
        self.report = json.loads(report.read_text()) if report.exists() else None
        self.directory = directory
        # what is left next to the secrets directory once the drill ended
        self.leftovers = sorted(path.name for path in directory.iterdir() if path.name.startswith('.drill.'))

    def secret_mounts(self):
        return [argument[:-len(':/run/secrets:ro')] for call in self.runs() for argument in call['arguments']
                if argument.endswith(':/run/secrets:ro')]

    def runs(self):
        return [call for call in self.docker_calls if call['arguments'][0] == 'run']

    def first_run(self):
        runs = self.runs()
        return runs[0]['arguments'] if runs else None

    def restore_run(self):
        return next((call for call in self.runs() if call['arguments'][1] == '--rm'), None)

    def server_run(self):
        return next((call for call in self.runs() if call['arguments'][1] == '-d'), None)

    def container_run(self, suffix):
        return next(call for call in self.runs()
                    if call['arguments'][1] == '-d' and call['arguments'][3].endswith(suffix))


def run_drill(arguments, secret_files=(), server_up=False, settings=None):
    with tempfile.TemporaryDirectory() as temporary:
        directory = Path(temporary)
        bin_directory = directory / 'bin'
        bin_directory.mkdir()
        docker = bin_directory / 'docker'
        docker.write_text(FAKE_DOCKER)
        docker.chmod(0o755)
        secrets = directory / 'drill-secrets'
        secrets.mkdir(mode=0o700)
        for name in secret_files:
            (secrets / name).write_text('synthetic-' + name.replace('.', '-') + '\n')
        environment = {
            'PATH': f'{bin_directory}{os.pathsep}{os.environ["PATH"]}',
            'HOME': temporary,
            'FAKE_DOCKER_LOG': str(directory / 'docker.log'),
            'HOOKRELAY_PGBACKREST_REPO_TYPE': 'posix',
            'FAKE_MANIFEST': json.dumps(MANIFEST),
            **(settings or {}),
        }
        if server_up:
            environment['FAKE_DOCKER_SERVER'] = 'up'
            (directory / 'expected.json').write_text(json.dumps(MANIFEST))
        command = ['bash', str(SCRIPT), '--image', 'hookrelay-postgres:local', '--expected',
                   str(directory / 'expected.json'), '--report', str(directory / 'report.json')]
        command += [str(secrets) if argument == '{secrets}' else argument for argument in arguments]
        result = subprocess.run(command, env=environment, stdin=subprocess.DEVNULL, capture_output=True,
                                text=True, timeout=60, check=False)
        return DrillRun(directory, result.returncode, result.stderr)


def password_file_settings(run_arguments):
    return [argument for argument in run_arguments if argument.startswith(PASSWORD_FILE_SETTINGS)]


class RestoreDrillArgumentTest(unittest.TestCase):

    # ==================== USAGE ERRORS ====================

    def test_givenTwoRestoreSources_whenStarted_thenUsageErrorBeforeDocker(self):
        for arguments in (['--latest', '--pitr', '2026-12-06 14:47:02+00'],
                          ['--latest', '--dump', 'hookrelay.dump'], []):
            with self.subTest(arguments=arguments):
                # Given none or more than one of --dump, --pitr and --latest
                # When the drill starts
                result = run_drill(arguments + ['--secrets-dir', '{secrets}'], ['pgbackrest-repo1-cipher-pass'])

                # Then it stops with a usage error and creates nothing
                self.assertEqual(2, result.returncode, result.stderr)
                self.assertIn('give exactly one of --dump, --pitr and --latest', result.stderr)
                self.assertEqual([], result.docker_calls)

    def test_givenRepositoryRestoreWithoutSecretsDir_whenStarted_thenUsageErrorBeforeDocker(self):
        for arguments in (['--latest'], ['--pitr', '2026-12-06 14:47:02+00']):
            with self.subTest(arguments=arguments):
                # Given a repository restore without the repository's passphrase
                # When the drill starts
                result = run_drill(arguments)

                # Then it stops with a usage error and creates nothing
                self.assertEqual(2, result.returncode, result.stderr)
                self.assertIn('needs --secrets-dir', result.stderr)
                self.assertEqual([], result.docker_calls)

    def test_givenKeycloakDumpWithRepositoryRestore_whenStarted_thenUsageError(self):
        # Given a Keycloak dump next to a --latest restore, which restores the keycloak database already
        # When the drill starts
        result = run_drill(['--latest', '--secrets-dir', '{secrets}', '--keycloak-dump', 'keycloak.dump'],
                           ['pgbackrest-repo1-cipher-pass'])

        # Then it stops with a usage error
        self.assertEqual(2, result.returncode, result.stderr)
        self.assertIn('--keycloak-dump belongs to --dump', result.stderr)

    def test_givenSecretsDirWithoutCipherPass_whenLatest_thenRefusedBeforeRestore(self):
        # Given a secrets directory without the repository passphrase
        # When the drill starts
        result = run_drill(['--latest', '--secrets-dir', '{secrets}'], ['pgbackrest-repo1-azure-key'])

        # Then it refuses before any container runs
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('has no pgbackrest-repo1-cipher-pass', result.stderr)
        self.assertIsNone(result.first_run())

    # ==================== REPOSITORY RESTORE ====================

    def test_givenDrillOnlySecretsDir_whenLatestRestoreRuns_thenTypeDefaultAndServerWithoutPasswordFiles(self):
        # Given the drill-only secrets directory the operations guide prescribes (token and passphrase)
        # When the drill restores and starts the restored server
        result = run_drill(['--latest', '--secrets-dir', '{secrets}'],
                           ['pgbackrest-repo1-cipher-pass', 'pgbackrest-repo1-azure-key'])

        # Then pgBackRest restores to the end of the archive
        restore = result.restore_run()
        self.assertIsNotNone(restore, result.stderr)
        self.assertEqual(['restore', '--type=default'], restore['arguments'][-2:])
        # and the server's entrypoint is told to read no password file, and none is mounted
        server = result.server_run()
        self.assertIsNotNone(server, result.stderr)
        self.assertEqual([], password_file_settings(server['arguments']))
        self.assertEqual(['pgbackrest-repo1-azure-key', 'pgbackrest-repo1-cipher-pass'], sorted(server['secrets']))
        self.assertEqual('FAIL', result.report['status'])
        self.assertEqual('latest', result.report['mode'])
        self.assertEqual('latest', result.report['recovery_target'])
        self.assertNotIn('pgbackrest restore failed', ' '.join(result.report['problems']))

    def test_givenDrillOnlySecretsDir_whenPitrRestoreRuns_thenTimeTargetAndServerWithoutPasswordFiles(self):
        # Given a point-in-time target and the drill-only secrets directory
        target = '2026-12-06 14:47:02+00'

        # When the drill restores and starts the restored server
        result = run_drill(['--pitr', target, '--secrets-dir', '{secrets}'],
                           ['pgbackrest-repo1-cipher-pass', 'pgbackrest-repo1-azure-key'])

        # Then pgBackRest restores to that time and promotes
        restore = result.restore_run()
        self.assertIsNotNone(restore, result.stderr)
        self.assertEqual(['restore', '--type=time', f'--target={target}', '--target-action=promote'],
                         restore['arguments'][-4:])
        # and the server's entrypoint is told to read no password file
        server = result.server_run()
        self.assertIsNotNone(server, result.stderr)
        self.assertEqual([], password_file_settings(server['arguments']))
        self.assertEqual('pitr', result.report['mode'])
        self.assertEqual(target, result.report['recovery_target'])

    def test_givenRestoreCommand_whenInspected_thenOptionsArePositionalArguments(self):
        # Given a point-in-time drill
        # When the restore container's command is read
        restore = run_drill(['--pitr', '2026-12-06 14:47:02+00', '--secrets-dir', '{secrets}'],
                            ['pgbackrest-repo1-cipher-pass']).restore_run()['arguments']

        # Then the target reaches pgBackRest as an argument, never spliced into the shell command
        command = restore[restore.index('-c') + 1]
        self.assertEqual('render-pgbackrest.sh && exec pgbackrest --stanza=hookrelay "$@" restore', command)
        self.assertNotIn('2026', command)

    def test_givenTheHostsRepositorySettings_whenRepositoryDrillRuns_thenRestoreAndServerGetThem(self):
        # Given the settings of the repository the host writes to, read from deploy/.env.prod
        # (docs/operations/backup-restore.md, "The drill"), with a path other than the default
        settings = {'HOOKRELAY_PGBACKREST_REPO_TYPE': 'azure', 'HOOKRELAY_PGBACKREST_AZURE_ACCOUNT': 'examplebackups',
                    'HOOKRELAY_PGBACKREST_REPO_PATH': '/hookrelay-202612'}

        # When a --latest drill restores and starts the restored server
        result = run_drill(['--latest', '--secrets-dir', '{secrets}'], ['pgbackrest-repo1-cipher-pass'],
                           settings=settings)

        # Then both containers render the same repository: that path, not the renderer's default
        for call in (result.restore_run(), result.server_run()):
            self.assertIsNotNone(call, result.stderr)
            for name, value in settings.items():
                self.assertIn(f'{name}={value}', call['arguments'])

    def test_givenNoRepositoryPath_whenRepositoryDrillRuns_thenTheRendererDefaultApplies(self):
        # Given / When: a host without HOOKRELAY_PGBACKREST_REPO_PATH (an empty value is the same)
        result = run_drill(['--latest', '--secrets-dir', '{secrets}'], ['pgbackrest-repo1-cipher-pass'],
                           settings={'HOOKRELAY_PGBACKREST_REPO_PATH': ''})

        # Then no container is given a path, so render-pgbackrest.sh uses /hookrelay (azure) as compose.prod.yml does
        restore = result.restore_run()
        self.assertIsNotNone(restore, result.stderr)
        self.assertFalse(any(argument.startswith('HOOKRELAY_PGBACKREST_REPO_PATH=') for argument in restore['arguments']))

    # ==================== REPOSITORY RESTORE WITH --app-check ====================

    def test_givenDrillOnlySecretsDirAndAppCheck_whenRepositoryRestore_thenPassesValidationAndRestores(self):
        for arguments in (['--latest'], ['--pitr', '2026-12-06 14:47:02+00']):
            with self.subTest(arguments=arguments):
                # Given --app-check and a drill-only secrets directory without spring.datasource.password
                # When the drill starts
                result = run_drill(arguments + ['--secrets-dir', '{secrets}', '--app-check', 'hookrelay:local'],
                                   ['pgbackrest-repo1-cipher-pass', 'pgbackrest-repo1-azure-key'])

                # Then it passes validation, restores and starts the server, with no password file in its entrypoint
                self.assertNotIn('spring.datasource.password', result.stderr)
                self.assertIsNotNone(result.restore_run(), result.stderr)
                server = result.server_run()
                self.assertIsNotNone(server, result.stderr)
                self.assertEqual([], password_file_settings(server['arguments']))
                # and the mounted application password is a throwaway one
                self.assertRegex(server['secrets']['spring.datasource.password'], THROWAWAY)

    def test_givenSecretsDir_whenDrillRuns_thenCopiesLiveNextToItAndAreRemoved(self):
        for arguments in (['--latest'], ['--latest', '--app-check', 'hookrelay:local']):
            with self.subTest(arguments=arguments):
                # Given a secrets directory (on the host the tmpfs /run/hookrelay/drill-secrets)
                # When a repository drill runs
                result = run_drill(arguments + ['--secrets-dir', '{secrets}'],
                                   ['pgbackrest-repo1-cipher-pass', 'pgbackrest-repo1-azure-key'], server_up=True)

                # Then every mounted copy lives in a .drill.XXXXXXXX next to it (the same file system,
                # never the work directory under /tmp), and none is left afterwards
                mounts = result.secret_mounts()
                self.assertTrue(mounts)
                for mount in mounts:
                    self.assertEqual(result.directory.resolve(), Path(mount).resolve().parent.parent, mount)
                    self.assertRegex(Path(mount).parent.name, r'^\.drill\.[A-Za-z0-9]{8}$')
                self.assertEqual([], result.leftovers)

    def test_givenRealAppPasswordInSecretsDir_whenRepositoryRestoreWithAppCheck_thenNeverCopied(self):
        # Given a secrets directory that also holds the production application and superuser passwords
        real_files = ['spring.datasource.password', 'postgres-superuser-password', 'keycloak-db-password']

        # When a --latest drill with --app-check restores and starts the server
        result = run_drill(['--latest', '--secrets-dir', '{secrets}', '--app-check', 'hookrelay:local'],
                           ['pgbackrest-repo1-cipher-pass'] + real_files)

        # Then no container gets a copy of a real password
        for call in result.runs():
            for name, content in (call['secrets'] or {}).items():
                self.assertFalse(content.startswith('synthetic-') and name in real_files, (name, call['arguments'][:4]))
        self.assertRegex(result.server_run()['secrets']['spring.datasource.password'], THROWAWAY)

    def test_givenAppCheck_whenLatestDrillRuns_thenThrowawayPasswordSetWithoutLoggingAndBackendUsesIt(self):
        # Given a healthy restored server and backend, and a drill-only secrets directory
        # When a --latest drill with --app-check runs to its end
        result = run_drill(['--latest', '--secrets-dir', '{secrets}', '--app-check', 'hookrelay:local'],
                           ['pgbackrest-repo1-cipher-pass'], server_up=True)

        # Then it passes with readiness 200
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('PASS', result.report['status'], result.report['problems'])
        self.assertEqual(200, result.report['app_readiness_http_status'])
        # and the superuser sets the server's throwaway password on role hookrelay from the mounted file,
        # with statement logging off first
        password = result.server_run()['secrets']['spring.datasource.password']
        self.assertRegex(password, THROWAWAY)
        alters = [call for call in self.docker_calls_of(result, 'exec') if 'ALTER ROLE' in (call['stdin'] or '')]
        self.assertEqual(1, len(alters))
        alter = alters[0]
        self.assertIn('app_role=hookrelay', alter['arguments'])
        self.assertIn('password_file=/run/secrets/spring.datasource.password', alter['arguments'])
        statements = alter['stdin']
        for setting in ("SET log_statement = 'none';", "SET log_min_error_statement = 'panic';",
                        'SET log_min_duration_statement = -1;'):
            self.assertIn(setting, statements)
            self.assertLess(statements.index(setting), statements.index('ALTER ROLE'), setting)
        self.assertIn("\\set app_password `cat :'password_file'`", statements)
        self.assertIn('ALTER ROLE :"app_role" WITH PASSWORD :\'app_password\';', statements)
        # and the backend logs in as hookrelay with that same password, which no argument or input carries
        app = result.container_run('-app')
        self.assertIn('SPRING_DATASOURCE_USERNAME=hookrelay', app['arguments'])
        self.assertEqual(password, app['secrets']['spring.datasource.password'])
        for call in result.docker_calls:
            self.assertNotIn(password.strip(), ' '.join(call['arguments']) + (call['stdin'] or ''))

    def test_givenNoAppCheck_whenLatestDrillRuns_thenApplicationRoleUntouched(self):
        # Given a healthy restored server and no --app-check
        # When a --latest drill runs to its end
        result = run_drill(['--latest', '--secrets-dir', '{secrets}'], ['pgbackrest-repo1-cipher-pass'],
                           server_up=True)

        # Then it passes without altering a role or mounting an application password
        self.assertEqual('PASS', result.report['status'], result.report['problems'])
        self.assertEqual([], [call for call in result.docker_calls if 'ALTER ROLE' in (call['stdin'] or '')])
        self.assertNotIn('spring.datasource.password', result.server_run()['secrets'])

    @staticmethod
    def docker_calls_of(result, command):
        return [call for call in result.docker_calls if call['arguments'][0] == command]

    # ==================== THE RESTORE NETWORK ====================

    def test_givenRepositoryDrill_whenContainersRun_thenAllUseTheFilteredRestoreNetwork(self):
        # Given / When: a repository drill with the application check, run to its end
        result = run_drill(['--latest', '--secrets-dir', '{secrets}', '--app-check', 'hookrelay:local'],
                           ['pgbackrest-repo1-cipher-pass'], server_up=True)

        # Then the network is the one of the host firewall's chain from_restore
        self.assertEqual('PASS', result.report['status'], result.report['problems'])
        created = [call['arguments'] for call in result.docker_calls if call['arguments'][:2] == ['network', 'create']]
        self.assertEqual([['network', 'create', '--driver', 'bridge', '--subnet', '172.35.0.0/24', '--opt',
                           'com.docker.network.bridge.name=hr-restore', '--label', 'com.hookrelay.restore.network=true',
                           'hookrelay-restore']], created)
        # and every container joins it, the pgBackRest restore included (it reads the repository)
        for call in result.runs():
            arguments = call['arguments']
            self.assertEqual('hookrelay-restore', arguments[arguments.index('--network') + 1], arguments[:4])
        self.assertIn(['network', 'rm', 'hookrelay-restore'], [call['arguments'] for call in result.docker_calls])

    def test_givenAppCheckDrill_whenTornDown_thenContainersGoWithTheirAnonymousVolumes(self):
        # Given / When: a repository drill with the application check, run to its end
        result = run_drill(['--latest', '--secrets-dir', '{secrets}', '--app-check', 'hookrelay:local'],
                           ['pgbackrest-repo1-cipher-pass'], server_up=True)

        # Then the teardown removes the containers together with their anonymous volumes (RabbitMQ's
        # image declares VOLUME /var/lib/rabbitmq), so a drill leaves no volume behind
        self.assertEqual('PASS', result.report['status'], result.report['problems'])
        removals = [call['arguments'] for call in result.docker_calls if call['arguments'][0] == 'rm']
        self.assertTrue(removals, 'the teardown removed no container')
        for arguments in removals:
            self.assertIn('-v', arguments)
        names = [name for arguments in removals for name in arguments if not name.startswith('-')]
        self.assertTrue(any(name.endswith('-rabbit') for name in names), names)

    # ==================== DUMP DRILL ====================

    def test_givenDumpDrill_whenFreshServerStarts_thenEntrypointGetsEveryPasswordFile(self):
        # Given a dump drill, which initialises a fresh server
        # When the drill starts the server
        result = run_drill(['--dump', 'hookrelay.dump'])

        # Then the superuser, application and Keycloak roles get (throwaway) password files
        server = result.server_run()
        self.assertIsNotNone(server, result.stderr)
        self.assertEqual(['HOOKRELAY_DB_APP_PASSWORD_FILE=/run/secrets/spring.datasource.password',
                          'HOOKRELAY_KEYCLOAK_DB_PASSWORD_FILE=/run/secrets/keycloak-db-password',
                          'POSTGRES_PASSWORD_FILE=/run/secrets/postgres-superuser-password'],
                         sorted(password_file_settings(server['arguments'])))
        self.assertIsNone(result.restore_run())
        self.assertEqual('dump', result.report['mode'])
        self.assertIsNone(result.report['recovery_target'])

    def test_givenPartialSecretsDir_whenDumpDrillStartsServer_thenKeepsGivenFilesAndGeneratesOnlyMissingOnes(self):
        # Given a dump drill with a secrets directory holding only the superuser password and no
        # repository passphrase (a dump drill does not read the repository)
        # When the drill starts the fresh server
        result = run_drill(['--dump', 'hookrelay.dump', '--secrets-dir', '{secrets}'],
                           ['postgres-superuser-password'])

        # Then the given file is mounted unchanged and only the missing ones get throwaway passwords
        self.assertNotIn('pgbackrest-repo1-cipher-pass', result.stderr)
        server = result.server_run()
        self.assertIsNotNone(server, result.stderr)
        secrets = server['secrets']
        self.assertEqual(['keycloak-db-password', 'postgres-superuser-password', 'spring.datasource.password'],
                         sorted(secrets))
        self.assertEqual('synthetic-postgres-superuser-password\n', secrets['postgres-superuser-password'])
        self.assertRegex(secrets['spring.datasource.password'], THROWAWAY)
        self.assertRegex(secrets['keycloak-db-password'], THROWAWAY)
        self.assertNotEqual(secrets['spring.datasource.password'], secrets['keycloak-db-password'])


if __name__ == '__main__':
    unittest.main()
