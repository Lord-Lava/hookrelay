"""Tests for scripts/backup/restore-drill.sh: its argument rules and the container it starts.

A fake `docker` first on PATH records every call; `network`, `volume` and `rm` succeed and every
`run` fails, so the drill stops at its first container and writes a FAIL report. The tests read the
recorded `docker run` arguments: which restore type pgBackRest gets, and which password files the
PostgreSQL entrypoint is told to read. No Docker.
"""
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / 'backup' / 'restore-drill.sh'
FAKE_DOCKER = '''#!/usr/bin/env bash
python3 -c 'import json, sys; print(json.dumps(sys.argv[1:]))' "$@" >> "$FAKE_DOCKER_LOG"
[ "$1" = run ] && exit 1
exit 0
'''
PASSWORD_FILE_SETTINGS = ('POSTGRES_PASSWORD_FILE=', 'HOOKRELAY_DB_APP_PASSWORD_FILE=',
                          'HOOKRELAY_KEYCLOAK_DB_PASSWORD_FILE=')


class DrillRun:

    def __init__(self, directory, returncode, stderr):
        self.returncode = returncode
        self.stderr = stderr
        log = directory / 'docker.log'
        self.docker_calls = [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []
        report = directory / 'report.json'
        self.report = json.loads(report.read_text()) if report.exists() else None

    def first_run(self):
        runs = [call for call in self.docker_calls if call[0] == 'run']
        return runs[0] if runs else None


def run_drill(arguments, secret_files=()):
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
        }
        command = ['bash', str(SCRIPT), '--image', 'hookrelay-postgres:local', '--expected',
                   str(directory / 'expected.json'), '--report', str(directory / 'report.json')]
        command += [str(secrets) if argument == '{secrets}' else argument for argument in arguments]
        result = subprocess.run(command, env=environment, capture_output=True, text=True, timeout=60,
                                check=False)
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

    def test_givenAppCheckAfterRepositoryRestoreWithoutAppPassword_whenStarted_thenUsageErrorBeforeDocker(self):
        # Given a drill-only secrets directory and --app-check, which logs in as the restored role
        # When the drill starts
        result = run_drill(['--latest', '--secrets-dir', '{secrets}', '--app-check', 'hookrelay:local'],
                           ['pgbackrest-repo1-cipher-pass', 'pgbackrest-repo1-azure-key'])

        # Then it asks for the application role's real password before creating anything
        self.assertEqual(2, result.returncode, result.stderr)
        self.assertIn('needs spring.datasource.password in --secrets-dir', result.stderr)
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

    def test_givenDrillOnlySecretsDir_whenLatestRestoreRuns_thenTypeDefaultWithoutPasswordFiles(self):
        # Given the drill-only secrets directory the operations guide prescribes (token and passphrase)
        # When the drill reaches the restore
        result = run_drill(['--latest', '--secrets-dir', '{secrets}'],
                           ['pgbackrest-repo1-cipher-pass', 'pgbackrest-repo1-azure-key'])

        # Then pgBackRest restores to the end of the archive and no password file is required
        restore = result.first_run()
        self.assertIsNotNone(restore, result.stderr)
        self.assertEqual(['restore', '--type=default'], restore[-2:])
        self.assertEqual([], password_file_settings(restore))
        self.assertEqual('FAIL', result.report['status'])
        self.assertEqual('latest', result.report['mode'])
        self.assertEqual('latest', result.report['recovery_target'])
        self.assertIn('pgbackrest restore failed', ' '.join(result.report['problems']))

    def test_givenDrillOnlySecretsDir_whenPitrRestoreRuns_thenTimeTargetWithoutPasswordFiles(self):
        # Given a point-in-time target and the drill-only secrets directory
        target = '2026-12-06 14:47:02+00'

        # When the drill reaches the restore
        result = run_drill(['--pitr', target, '--secrets-dir', '{secrets}'],
                           ['pgbackrest-repo1-cipher-pass', 'pgbackrest-repo1-azure-key'])

        # Then pgBackRest restores to that time and promotes, and no password file is required
        restore = result.first_run()
        self.assertIsNotNone(restore, result.stderr)
        self.assertEqual(['restore', '--type=time', f'--target={target}', '--target-action=promote'], restore[-4:])
        self.assertEqual([], password_file_settings(restore))
        self.assertEqual('pitr', result.report['mode'])
        self.assertEqual(target, result.report['recovery_target'])

    def test_givenRestoreCommand_whenInspected_thenOptionsArePositionalArguments(self):
        # Given a point-in-time drill
        # When the restore container's command is read
        restore = run_drill(['--pitr', '2026-12-06 14:47:02+00', '--secrets-dir', '{secrets}'],
                            ['pgbackrest-repo1-cipher-pass']).first_run()

        # Then the target reaches pgBackRest as an argument, never spliced into the shell command
        command = restore[restore.index('-c') + 1]
        self.assertEqual('render-pgbackrest.sh && exec pgbackrest --stanza=hookrelay "$@" restore', command)
        self.assertNotIn('2026', command)

    # ==================== DUMP DRILL ====================

    def test_givenDumpDrill_whenFreshServerStarts_thenEntrypointGetsEveryPasswordFile(self):
        # Given a dump drill, which initialises a fresh server
        # When the drill starts the server
        result = run_drill(['--dump', 'hookrelay.dump'])

        # Then the superuser, application and Keycloak roles get (throwaway) password files
        server = result.first_run()
        self.assertIsNotNone(server, result.stderr)
        self.assertIn('-d', server)
        self.assertEqual(['HOOKRELAY_DB_APP_PASSWORD_FILE=/run/secrets/spring.datasource.password',
                          'HOOKRELAY_KEYCLOAK_DB_PASSWORD_FILE=/run/secrets/keycloak-db-password',
                          'POSTGRES_PASSWORD_FILE=/run/secrets/postgres-superuser-password'],
                         sorted(password_file_settings(server)))
        self.assertEqual('dump', result.report['mode'])
        self.assertIsNone(result.report['recovery_target'])


if __name__ == '__main__':
    unittest.main()
