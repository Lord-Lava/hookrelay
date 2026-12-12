"""Tests for scripts/backup/restore-host.sh (remediation steps R8.5 and R8.6): its guards, the restore
target it hands to pgBackRest, the volume it keeps, and its failures.

Each test copies scripts/backup into a temporary checkout (with a fake deploy/bin/deploy.sh) and puts
a fake `docker` first on PATH. The fake plays the deployment: `compose config` prints a resolved
Compose model, `compose ps` lists the running services, volumes are directories of a fake Docker data
root, the pgBackRest container restores by writing a data directory into its volume, and the volume
swap renames directories exactly as restore-host.sh's mover does. Every call is recorded with its
arguments, its standard input and the secret files mounted at /run/secrets. No Docker, no root.
"""
import fcntl
import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
BACKUP = REPOSITORY / 'scripts' / 'backup'
# A mutation run (red-first evidence of a guard) points this at an edited copy of restore-host.sh.
SCRIPT = Path(os.environ.get('HOOKRELAY_TEST_RESTORE_SCRIPT', BACKUP / 'restore-host.sh'))
NODE = os.uname().nodename
VOLUME = 'hookrelay-prod_postgres_data'
LABEL = '20261212-013000F'
SHA = 'ab' * 32
CIPHER = 'synthetic-cipher-pass-0123456789-abcdefghijklmnop'
AZURE = 'sv=2026-01-01&sr=c&sig=synthetic-azure-token'
APP_PASSWORD = 'synthetic-app-password-0123456789abcdef'
MANIFEST = {'tables': {'events': 120, 'deliveries': 120}, 'flyway': {'installed_rank': 30, 'version': '30'}}
FRONT = ['caddy', 'frontend', 'backend', 'keycloak']
CONFIG = {
    'name': 'hookrelay-prod',
    'services': {
        **{name: {'image': f'{name}:pinned'} for name in FRONT + ['rabbitmq']},
        'postgres': {
            'image': 'ghcr.io/lord-lava/hookrelay-postgres@sha256:' + 'cd' * 32,
            'environment': {'POSTGRES_DB': 'hookrelay', 'POSTGRES_USER': 'postgres', 'HOOKRELAY_DB_APP_ROLE': 'hookrelay',
                            'HOOKRELAY_PGBACKREST_REPO_TYPE': 'azure', 'HOOKRELAY_PGBACKREST_AZURE_ACCOUNT': 'examplebackups',
                            'HOOKRELAY_PGBACKREST_REPO_PATH': '/hookrelay'},
            'volumes': [{'type': 'volume', 'source': 'postgres_data', 'target': '/var/lib/postgresql'},
                        {'type': 'bind', 'source': '/opt/hookrelay/deploy/postgres/initdb',
                         'target': '/docker-entrypoint-initdb.d'}],
        },
    },
    'volumes': {'postgres_data': {'name': VOLUME}},
}

FAKE_DOCKER = r'''#!/usr/bin/env python3
import json, os, shutil, sys
arguments = sys.argv[1:]
home = os.environ['FAKE_DOCKER_HOME']
root = os.path.join(home, 'docker-root')
state_path = os.path.join(home, 'state.json')
state = json.load(open(state_path))
fail = set(filter(None, os.environ.get('FAKE_FAIL', '').split(',')))
stdin = sys.stdin.read() if (arguments[:1] == ['exec'] and '-i' in arguments) or 'psql' in arguments else None
secrets = None
for argument in arguments:
    if argument.endswith(':/run/secrets:ro'):
        directory = argument[:-len(':/run/secrets:ro')]
        secrets = {name: open(os.path.join(directory, name)).read() for name in sorted(os.listdir(directory))}
with open(os.path.join(home, 'docker.log'), 'a') as log:
    log.write(json.dumps({'arguments': arguments, 'stdin': stdin, 'secrets': secrets}) + '\n')

def save():
    json.dump(state, open(state_path, 'w'))

def data(volume):
    return os.path.join(root, 'volumes', volume, '_data')

def mounted(target):
    for argument in arguments:
        if argument.endswith(':' + target):
            return argument[:-len(':' + target)]
    return None

command = arguments[0]
if command == 'compose':
    words = [word for word in arguments[1:] if word in ('config', 'ps', 'stop', 'exec', 'up', 'logs', 'start')]
    sub = words[0]
    rest = arguments[arguments.index(sub) + 1:]
    if sub == 'config':
        print(os.environ['FAKE_COMPOSE_CONFIG'])
    elif sub == 'ps':
        print('\n'.join(state['running']))
    elif sub == 'stop':
        if 'stop' in fail:
            sys.exit(1)
        state['running'] = [name for name in state['running'] if name not in rest]
        save()
    elif sub == 'up':
        if 'up' in fail:
            sys.exit(1)
        services = ['postgres'] if 'postgres' in rest else ['postgres', 'rabbitmq', 'keycloak', 'backend', 'frontend', 'caddy']
        state['running'] = sorted(set(state['running']) | set(services))
        save()
    elif sub == 'logs':
        print('{"message":"Successfully validated 30 migrations (execution time 00:00.031s)"}')
    elif sub == 'exec':
        text = ' '.join(rest) + (stdin or '')
        if ' pgbackrest ' in f' {text} ':
            if 'check' in rest and 'check' in fail:
                print('ERROR: [fake] archive check failed', file=sys.stderr)
                sys.exit(1)
            if 'backup' in rest and 'backup' in fail:
                sys.exit(1)
        elif 'readiness' in text:
            print('200')
        elif 'flyway_schema_history' in text:
            print('0 30')
        elif 'ALTER ROLE' in text and 'passwords' in fail:
            sys.exit(1)
elif command == 'info':
    print(root)
elif command == 'volume':
    sub, rest = arguments[1], arguments[2:]
    name = rest[-1]
    if sub == 'inspect':
        if not os.path.isdir(os.path.join(root, 'volumes', name)):
            sys.exit(1)
        layout = state.get('layout', {}).get(name, f'local 0 {data(name)}')
        print(layout if '--format' in rest else json.dumps([{'Name': name}]))
    elif sub == 'create':
        os.makedirs(data(name))
        labels = [rest[index + 1] for index, word in enumerate(rest) if word == '--label']
        state.setdefault('labels', {})[name] = labels
        save()
    elif sub == 'rm':
        shutil.rmtree(os.path.join(root, 'volumes', name), ignore_errors=True)
elif command == 'network':
    pass
elif command == 'ps':
    pass
elif command == 'run':
    name = arguments[arguments.index('--name') + 1]
    if name.endswith('-pgbackrest'):
        script = arguments[arguments.index('-c') + 1]
        options = arguments[arguments.index('-c') + 3:]
        if 'info' in options:
            if 'info' in fail:
                print('ERROR: [fake] repository unreachable', file=sys.stderr)
                sys.exit(1)
            print(json.dumps([{'name': 'hookrelay', 'backup': [{'label': '20261205-013000F', 'info': {'size': 1000}},
                                                                {'label': LABEL, 'info': {'size': 2000}}]}]))
        elif 'restore' in options:
            if 'restore' in fail:
                print('P00  ERROR: [fake] unable to restore: archive unreachable')
                sys.exit(1)
            directory = os.path.join(data(mounted('/var/lib/postgresql')), '18', 'docker')
            os.makedirs(directory)
            open(os.path.join(directory, 'PG_VERSION'), 'w').write('18\n')
            open(os.path.join(directory, 'MARKER'), 'w').write('restored\n')
            print(f'P00   INFO: repo1: restore backup set {LABEL}, recovery will start at 2026-12-12 01:30:00')
        elif 'verify' in options:
            if 'verify' in fail:
                print('P00  ERROR: [fake] verify found 1 invalid WAL file')
                sys.exit(1)
        elif 'repo-get' in script:
            print(f'{SHA}  -')
    elif name.endswith('-empty'):
        print('empty' if not os.listdir(data(arguments[-1])) else 'data')
    elif name.endswith('-swap') or name.endswith('-space'):
        if name.endswith('-swap'):
            index = arguments.index('swap')
            volume, scratch, kept = arguments[index + 1:index + 4]
            if 'swap' in fail:
                sys.exit(1)
            if kept != '-':
                os.rmdir(data(kept))
                os.rename(data(volume), data(kept))
            else:
                os.rmdir(data(volume))
            os.rename(data(scratch), data(volume))
            os.makedirs(data(scratch))
            print('swapped')
        else:
            print(str(10 ** 12))
    elif arguments[1] == '-d':
        state.setdefault('containers', []).append(name)
        save()
elif command == 'exec':
    text = (stdin or '') + ' '.join(arguments)
    if 'pg_is_in_recovery()' in text and 'json_build_object' not in text:
        print('t')
    elif "'tables'" in text:
        print(os.environ['FAKE_MANIFEST'])
    elif "'in_recovery'" in text:
        print(json.dumps({'in_recovery': False, 'failed_migrations': 0, 'in_progress_deliveries': 0, 'in_flight_outbox_rows': 0}))
    elif 'FROM pg_database' in text:
        print('0')
elif command == 'inspect':
    print('0' if 'ExitCode' in ' '.join(arguments) else 'true')
'''.replace('LABEL', repr(LABEL)).replace('SHA', repr(SHA))

FAKE_DEPLOY = '''#!/usr/bin/env python3
import os, sys
lock = os.environ['HOOKRELAY_DEPLOY_LOCK']
with open(os.path.join(os.environ['FAKE_DOCKER_HOME'], 'deploy.log'), 'a') as log:
    log.write('deploy.sh env-file=%s lock-on-fd9=%s\\n' % (
        os.environ.get('HOOKRELAY_ENV_FILE'), os.path.samestat(os.fstat(9), os.stat(lock))))
'''


class Run:

    def __init__(self, home, result):
        self.home = home
        self.returncode = result.returncode
        self.stdout = result.stdout
        self.stderr = result.stderr
        log = home / 'docker.log'
        self.calls = [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []
        report = home / 'report.json'
        self.report = json.loads(report.read_text()) if report.exists() else None
        deploy = home / 'deploy.log'
        self.deploy_log = deploy.read_text() if deploy.exists() else ''
        self.state = json.loads((home / 'state.json').read_text())
        # The data directories as they are at the end of the run (the home is deleted afterwards).
        root = home / 'docker-root' / 'volumes'
        self.markers = {path.name: (path / '_data' / '18' / 'docker' / 'MARKER').read_text()
                        if (path / '_data' / '18' / 'docker' / 'MARKER').exists() else None
                        for path in root.iterdir()} if root.exists() else {}

    def compose(self, sub):
        return [call['arguments'] for call in self.calls if call['arguments'][0] == 'compose' and sub in call['arguments']]

    def runs(self, suffix):
        return [call for call in self.calls if call['arguments'][0] == 'run'
                and call['arguments'][call['arguments'].index('--name') + 1].endswith(suffix)]

    def pgbackrest(self, operation):
        return next((call for call in self.runs('-pgbackrest')
                     if operation in call['arguments'][call['arguments'].index('-c') + 3:]), None)

    def marker(self, volume):
        return self.markers.get(volume)

    def volumes(self):
        return sorted(self.markers)

    def removed_volumes(self):
        return [call['arguments'][-1] for call in self.calls if call['arguments'][:2] == ['volume', 'rm']]


def restore(arguments, running=('rabbitmq', 'postgres'), env=None, secret_files=None, fail='', confirm=NODE,
            volume_exists=True, volume_empty=False, layout=None, hold=None, manifest=None, expected=None, config=None, env_mode=0o600):
    """Run restore-host.sh in a fresh temporary home; returns a Run."""
    temporary = tempfile.mkdtemp()
    try:
        home = Path(temporary)
        checkout = home / 'checkout'
        shutil.copytree(BACKUP, checkout / 'scripts' / 'backup', ignore=shutil.ignore_patterns('__pycache__'))
        shutil.copy(SCRIPT, checkout / 'scripts' / 'backup' / 'restore-host.sh')
        (checkout / 'deploy' / 'bin').mkdir(parents=True)
        deploy = checkout / 'deploy' / 'bin' / 'deploy.sh'
        deploy.write_text(FAKE_DEPLOY)
        deploy.chmod(0o755)
        bin_directory = home / 'bin'
        bin_directory.mkdir()
        docker = bin_directory / 'docker'
        docker.write_text(FAKE_DOCKER)
        docker.chmod(0o755)
        (home / 'state.json').write_text(json.dumps({'running': list(running), 'layout': layout or {}}))
        if volume_empty:
            (home / 'docker-root' / 'volumes' / VOLUME / '_data').mkdir(parents=True)
        elif volume_exists:
            old = home / 'docker-root' / 'volumes' / VOLUME / '_data' / '18' / 'docker'
            old.mkdir(parents=True)
            (old / 'PG_VERSION').write_text('18\n')
            (old / 'MARKER').write_text('original\n')
        else:
            (home / 'docker-root' / 'volumes').mkdir(parents=True)
        secrets = home / 'run' / 'secrets'
        secrets.mkdir(parents=True, mode=0o700)
        files = {'pgbackrest-repo1-cipher-pass': CIPHER, 'pgbackrest-repo1-azure-key': AZURE,
                 'spring.datasource.password': APP_PASSWORD} if secret_files is None else secret_files
        for file_name, content in files.items():
            (secrets / file_name).write_text(content + '\n')
            (secrets / file_name).chmod(0o600)
        settings = {'HOOKRELAY_HOST_NAME': NODE, 'HOOKRELAY_SECRETS_DIR': str(secrets), **(env or {})}
        env_file = home / 'env.prod'
        env_file.write_text(''.join(f'{key}={value}\n' for key, value in settings.items() if value is not None))
        env_file.chmod(env_mode)
        command = ['bash', str(checkout / 'scripts' / 'backup' / 'restore-host.sh'), '--env-file', str(env_file),
                   '--report', str(home / 'report.json'), '--start-with', 'compose']
        if confirm is not None:
            command += ['--confirm-host', confirm]
        if expected is not None:
            (home / 'expected.json').write_text(json.dumps(expected))
            command += ['--expected', str(home / 'expected.json')]
        command += arguments
        environment = {
            'PATH': f'{bin_directory}{os.pathsep}{os.environ["PATH"]}',
            'HOME': temporary,
            'FAKE_DOCKER_HOME': temporary,
            'FAKE_FAIL': fail,
            'FAKE_MANIFEST': json.dumps(manifest or MANIFEST),
            'FAKE_COMPOSE_CONFIG': json.dumps(config or CONFIG),
            'HOOKRELAY_COMPOSE': 'docker compose -p hookrelay-prod -f /opt/hookrelay/deploy/compose.prod.yml',
            'HOOKRELAY_DEPLOY_LOCK': str(home / 'deploy.lock'),
            'HOOKRELAY_JOBS_LOCK': str(home / 'state' / 'jobs.lock'),
        }
        held = None
        if hold:
            (home / 'state').mkdir(exist_ok=True)
            held = open(environment[hold], 'a')
            fcntl.flock(held, fcntl.LOCK_EX | fcntl.LOCK_NB)
        try:
            result = subprocess.run(command, env=environment, stdin=subprocess.DEVNULL, capture_output=True,
                                    text=True, timeout=120, check=False)
        finally:
            if held:
                held.close()
        run = Run(home, result)
        run.leftovers = sorted(path.name for path in secrets.parent.iterdir() if path.name.startswith('.restore.'))
        return run
    finally:
        shutil.rmtree(temporary, ignore_errors=True)


NAME = ['--target-name', 'gd4-tb']


class RestoreGuardTest(unittest.TestCase):

    # ==================== GUARDS: NOTHING CHANGES ====================

    def assertRefusedBeforeDocker(self, run, message):
        """Exit 3 with the message, and no call that stops, starts, runs or creates anything."""
        self.assertEqual(3, run.returncode, run.stderr)
        self.assertIn(message, run.stderr)
        self.assertIn('nothing was stopped or changed', run.stderr)
        mutating = [call['arguments'] for call in run.calls
                    if call['arguments'][0] in ('run', 'stop', 'rm', 'exec')
                    or call['arguments'][:2] in (['volume', 'create'], ['volume', 'rm'])
                    or (call['arguments'][0] == 'compose' and {'stop', 'up', 'start', 'exec'} & set(call['arguments']))]
        self.assertEqual([], mutating)
        self.assertEqual('original\n', run.marker(VOLUME))

    def test_givenEnvFileOfAnotherHost_whenRestore_thenRefusedBeforeDocker(self):
        # Given the environment file of another host
        # When the restore starts on this machine
        run = restore(NAME, env={'HOOKRELAY_HOST_NAME': 'hr-elsewhere'}, confirm='hr-elsewhere')

        # Then it refuses before any Docker call
        self.assertRefusedBeforeDocker(run, f"this machine is '{NODE}', but")
        self.assertEqual([], run.calls)

    def test_givenEnvFileWithoutHostName_whenRestore_thenRefusedBeforeDocker(self):
        # Given an environment file without HOOKRELAY_HOST_NAME
        # When the restore starts
        run = restore(NAME, env={'HOOKRELAY_HOST_NAME': None})

        # Then it refuses before any Docker call
        self.assertRefusedBeforeDocker(run, 'HOOKRELAY_HOST_NAME')
        self.assertEqual([], run.calls)

    def test_givenNoConfirmationAndNoTerminal_whenRestore_thenRefusedBeforeDocker(self):
        # Given no --confirm and a standard input that is not a terminal
        # When the restore starts
        run = restore(NAME, confirm=None)

        # Then it refuses before any Docker call
        self.assertRefusedBeforeDocker(run, f"give --confirm-host {NODE}, or run on a terminal and type 'restore {NODE}'")
        self.assertEqual([], run.calls)

    def test_givenConfirmHostOfAnotherHost_whenRestore_thenRefusedBeforeDocker(self):
        for host in ('hr-beta', f'{NODE}x', f'restore {NODE}', f'{NODE} ', 'localhost'):
            with self.subTest(host=host):
                # Given a --confirm-host that is not exactly this host's configured name
                # When the restore starts
                run = restore(NAME, confirm=host)

                # Then it refuses before any Docker call
                self.assertRefusedBeforeDocker(run, f"is not this host, '{NODE}'")
                self.assertEqual([], run.calls)

    def test_givenRunningFrontService_whenRestoreWithoutStopServices_thenRefusedAndNothingStopped(self):
        for service in FRONT:
            with self.subTest(service=service):
                # Given that service still running
                # When the restore starts without --stop-services
                run = restore(NAME, running=('rabbitmq', 'postgres', service))

                # Then it refuses, names the service, stops nothing and leaves the volume as it was
                self.assertRefusedBeforeDocker(run, f'running: {service}')
                self.assertEqual([], run.compose('stop'))
                self.assertEqual([], [call for call in run.calls if call['arguments'][0] in ('run', 'volume')])

    def test_givenLockedHost_whenRestore_thenRefusedBeforeDocker(self):
        # Given a secrets directory without the rendered backup secrets (a locked host)
        # When the restore starts
        run = restore(NAME, secret_files={})

        # Then it refuses and points at the unlock
        self.assertRefusedBeforeDocker(run, 'the host is locked')
        self.assertEqual([], run.calls)

    def test_givenEnvFileWritableByGroup_whenRestore_thenRefusedBeforeDocker(self):
        # Given an environment file that group members could edit
        # When the restore starts
        run = restore(NAME, env_mode=0o620)

        # Then it refuses
        self.assertRefusedBeforeDocker(run, 'writable by group or others')
        self.assertEqual([], run.calls)

    def test_givenHeldLock_whenRestore_thenRefusedAndNothingStopped(self):
        for lock, message in (('HOOKRELAY_DEPLOY_LOCK', 'a deployment, an unlock or another restore is running'),
                              ('HOOKRELAY_JOBS_LOCK', 'a scheduled backup job is running')):
            with self.subTest(lock=lock):
                # Given a deployment (or unlock) or a scheduled job holding its lock
                # When the restore starts
                run = restore(NAME + ['--stop-services'], running=('postgres', 'backend'), hold=lock)

                # Then it refuses and stops nothing
                self.assertRefusedBeforeDocker(run, message)
                self.assertEqual([], run.compose('stop'))

    def test_givenVolumeOfAnotherDriver_whenRestore_thenRefused(self):
        # Given a data volume that is not a plain local volume (it could not be kept by renaming)
        # When the restore starts
        run = restore(NAME, layout={VOLUME: 'local 3 /mnt/nfs/postgres'})

        # Then it refuses before anything is stopped
        self.assertRefusedBeforeDocker(run, 'is not a plain local volume')

    def test_givenUnreadableRepository_whenRestore_thenRefusedWithReportBeforeAnyStop(self):
        # Given a repository that pgBackRest cannot read
        # When the restore runs its pre-flight
        run = restore(NAME + ['--stop-services'], running=('postgres', 'backend'), fail='info')

        # Then it refuses (exit 3) with a REFUSED report and the log, and stops nothing
        self.assertEqual(3, run.returncode, run.stderr)
        self.assertEqual('REFUSED', run.report['status'])
        self.assertIn('repository unreachable', run.stderr)
        self.assertEqual([], run.compose('stop'))

    # ==================== USAGE ====================

    def test_givenInvalidArguments_whenRestore_thenUsageErrorBeforeDocker(self):
        for arguments in ([], ['--latest', '--target-name', 'x'], ['--target-time', '2026-12-12 10:15:00+00', '--latest'],
                          ['--target-name'], ['--target-time', 'yesterday'], ['--target-time', '2026-12-12 10:15:00'],
                          ['--type', 'name', '--target', 'x'], NAME + ['--set', 'latest'], NAME + ['--lower', 'a.json'],
                          NAME + ['--start-with', 'systemd'], ['--target-name', "rp'; DROP TABLE events; --"],
                          NAME + ['--bogus'], ['--latest=yes'], NAME + ['--target-timeline', '0'],
                          NAME + ['--target-timeline', '1; rm -rf /']):
            with self.subTest(arguments=arguments):
                # Given an invalid combination
                # When the restore starts
                run = restore(arguments)

                # Then it is a usage error before any Docker call
                self.assertEqual(2, run.returncode, run.stderr)
                self.assertEqual([], run.calls)


class RestoreRunTest(unittest.TestCase):

    # ==================== TARGETS ====================

    def test_givenNamedRestorePoint_whenRestore_thenPgbackrestGetsTheNameAsArguments(self):
        # Given a named restore point and a backup set
        # When the restore runs
        run = restore(NAME + ['--set', LABEL, '--target-timeline', '1'])

        # Then pgBackRest restores to that name and promotes, from that set
        self.assertEqual(0, run.returncode, run.stderr)
        call = run.pgbackrest('restore')['arguments']
        options = call[call.index('-c') + 3:]
        self.assertEqual(['--log-level-console=info', 'restore', '--type=name', '--target=gd4-tb',
                          '--target-action=promote', f'--set={LABEL}', '--target-timeline=1'], options)
        # and the target is an argument, never spliced into the container's shell command
        self.assertNotIn('gd4-tb', call[call.index('-c') + 1])
        self.assertEqual('name', run.report['mode'])
        self.assertEqual('gd4-tb', run.report['recovery_target'])

    def test_givenOtherTargets_whenRestore_thenRestoreOptionsMatch(self):
        for arguments, options, mode, recovery_target in (
                (['--latest'], ['--type=default'], 'latest', 'latest'),
                (['--target-time=2026-12-12 10:15:00+00'], ['--type=time', '--target=2026-12-12 10:15:00+00', '--target-action=promote'],
                 'time', '2026-12-12 10:15:00+00')):
            with self.subTest(arguments=arguments):
                # Given / When: a restore of that type
                run = restore(arguments)

                # Then pgBackRest gets exactly these options
                self.assertEqual(0, run.returncode, run.stderr)
                call = run.pgbackrest('restore')['arguments']
                self.assertEqual(['--log-level-console=info', 'restore'] + options, call[call.index('-c') + 3:])
                self.assertEqual((mode, recovery_target), (run.report['mode'], run.report['recovery_target']))

    # ==================== STOP ORDER AND NETWORK ====================

    def test_givenStopServices_whenRestore_thenStopsFrontServicesInOrderThenPostgres(self):
        # Given every service running and --stop-services
        # When the restore runs
        run = restore(NAME + ['--stop-services'], running=('rabbitmq', 'postgres', 'backend', 'keycloak', 'caddy', 'frontend'))

        # Then it stops caddy, frontend, backend and keycloak in that order, archives WAL, then stops postgres
        self.assertEqual(0, run.returncode, run.stderr)
        self.assertEqual(['caddy', 'frontend', 'backend', 'keycloak', 'postgres'], [call[-1] for call in run.compose('stop')])
        stops = [index for index, call in enumerate(run.calls) if 'stop' in call['arguments'] and call['arguments'][0] == 'compose']
        switch = next(index for index, call in enumerate(run.calls) if 'SELECT pg_switch_wal()' in call['arguments'])
        self.assertLess(stops[3], switch)
        self.assertLess(switch, stops[4])
        self.assertNotIn('rabbitmq', [call[-1] for call in run.compose('stop')])

    def test_givenRestore_whenContainersRun_thenDedicatedNetworkForArchiveGetAndNoneOnlyForTheSwap(self):
        # Given / When: a restore
        run = restore(NAME)

        # Then the restore and the verifying server share a dedicated, non-internal network
        self.assertEqual(0, run.returncode, run.stderr)
        created = [call['arguments'] for call in run.calls if call['arguments'][:2] == ['network', 'create']]
        self.assertEqual(1, len(created))
        self.assertNotIn('--internal', created[0])
        network = created[0][-1]
        for call in run.runs('-pgbackrest') + run.runs('-verify'):
            arguments = call['arguments']
            self.assertEqual(network, arguments[arguments.index('--network') + 1])
            self.assertIn('HOOKRELAY_ARCHIVE=off', arguments) if call in run.runs('-verify') else None
        # and only the volume swap, which reads no WAL, runs without a network
        for call in run.runs('-swap'):
            self.assertEqual('none', call['arguments'][call['arguments'].index('--network') + 1])

    # ==================== THE OLD VOLUME IS KEPT ====================

    def test_givenSuccessfulRestore_whenFinished_thenOriginalKeptRestoredInPlaceAndNothingRemoved(self):
        # Given / When: a successful restore
        run = restore(NAME, expected=MANIFEST)

        # Then the deployment's volume holds the restored data directory
        self.assertEqual(0, run.returncode, run.stderr)
        self.assertEqual('restored\n', run.marker(VOLUME))
        # and the original one is kept, unchanged, in a labelled -pre-restore- volume
        kept = run.report['kept_volume']
        self.assertRegex(kept, rf'^{VOLUME}-pre-restore-[0-9]{{8}}T[0-9]{{6}}Z$')
        self.assertEqual('original\n', run.marker(kept))
        self.assertIn('com.hookrelay.restore.role=kept', run.state['labels'][kept])
        # and neither volume is ever removed; only the emptied scratch volume is
        removed = run.removed_volumes()
        self.assertNotIn(VOLUME, removed)
        self.assertNotIn(kept, removed)
        self.assertEqual([VOLUME, kept], run.volumes())
        self.assertIn(f'remove it only after the maintainer confirms the restore', run.stdout)
        # and the report records the evidence
        self.assertEqual('PASS', run.report['status'])
        self.assertEqual(LABEL, run.report['backup_label'])
        self.assertEqual(SHA, run.report['backup_manifest_sha256'])
        self.assertTrue(run.report['repository_verified'])
        self.assertEqual('exact', run.report['comparison'])
        self.assertEqual(MANIFEST['tables'], run.report['counts'])
        self.assertEqual(200, run.report['app_readiness_http_status'])
        self.assertTrue(run.report['flyway_validated'])

    def test_givenEmptyVolume_whenRestore_thenFilledAndNothingKept(self):
        # Given a deployment volume that exists but is empty (compose create after a loss)
        # When the restore runs
        run = restore(NAME, volume_empty=True)

        # Then the volume holds the restored data and no volume is kept or created
        self.assertEqual(0, run.returncode, run.stderr)
        self.assertEqual('restored\n', run.marker(VOLUME))
        self.assertIsNone(run.report['kept_volume'])
        self.assertEqual([VOLUME], run.volumes())
        swap = run.runs('-swap')[0]['arguments']
        self.assertEqual('-', swap[-1])

    def test_givenLostVolume_whenRestore_thenCreatedForComposeAndNothingKept(self):
        # Given a deployment whose data volume is gone
        # When the restore runs
        run = restore(NAME, volume_exists=False)

        # Then the volume is created with Compose's labels and holds the restored data; nothing is kept
        self.assertEqual(0, run.returncode, run.stderr)
        self.assertEqual('restored\n', run.marker(VOLUME))
        self.assertIn('com.docker.compose.project=hookrelay-prod', run.state['labels'][VOLUME])
        self.assertIn('com.docker.compose.volume=postgres_data', run.state['labels'][VOLUME])
        self.assertIsNone(run.report['kept_volume'])
        self.assertEqual([VOLUME], run.volumes())

    # ==================== FAILURES ====================

    def test_givenFailureBeforeTheSwap_whenRestore_thenExitOneOriginalUntouchedAndLogPrinted(self):
        for fail, log_line in (('restore', 'unable to restore: archive unreachable'),
                               ('verify', 'verify found 1 invalid WAL file')):
            with self.subTest(fail=fail):
                # Given a restore whose pgBackRest step fails
                # When the restore runs
                run = restore(NAME + ['--stop-services'], running=('postgres', 'backend'), fail=fail)

                # Then it exits 1 with the step's log and says the original volume is untouched
                self.assertEqual(1, run.returncode, run.stderr)
                self.assertIn(log_line, run.stderr)
                self.assertIn(f"the deployment's volume {VOLUME} is UNTOUCHED", run.stderr)
                self.assertEqual('FAIL', run.report['status'])
                # and nothing was swapped: the original data is where it was, the scratch volume is gone
                self.assertEqual([], run.runs('-swap'))
                self.assertEqual('original\n', run.marker(VOLUME))
                self.assertEqual([VOLUME], run.volumes())
                self.assertEqual([], run.compose('up'))

    def test_givenCountsDifferFromExpected_whenRestore_thenExitOneAndNothingSwapped(self):
        # Given an expected manifest that the restored database does not match
        expected = {'tables': {'events': 121, 'deliveries': 120}, 'flyway': MANIFEST['flyway']}

        # When the restore runs
        run = restore(NAME, expected=expected)

        # Then it fails before the swap and names the table
        self.assertEqual(1, run.returncode, run.stderr)
        self.assertIn('table events: expected 121 rows, restored 120', run.stderr)
        self.assertEqual([], run.runs('-swap'))
        self.assertEqual('original\n', run.marker(VOLUME))

    def test_givenFailureAfterTheSwap_whenRestore_thenExitOneAndStateNamesBothVolumes(self):
        for fail in ('check', 'backup', 'passwords', 'up'):
            with self.subTest(fail=fail):
                # Given a step after the swap that fails
                # When the restore runs
                run = restore(NAME, fail=fail)

                # Then it exits 1, says where the restored and the original data are, and keeps both
                self.assertEqual(1, run.returncode, run.stderr)
                self.assertEqual('FAIL', run.report['status'])
                kept = run.report['kept_volume']
                self.assertIn(f'{VOLUME} holds the RESTORED database and {kept} the original one', run.stderr)
                self.assertEqual('restored\n', run.marker(VOLUME))
                self.assertEqual('original\n', run.marker(kept))

    def test_givenSwapFails_whenRestore_thenExitOneAndNoVolumeRemoved(self):
        # Given a volume swap that fails (the restored data may sit in either volume)
        # When the restore runs
        run = restore(NAME, fail='swap')

        # Then it exits 1, says the swap did not finish, and removes no volume, the scratch one included
        self.assertEqual(1, run.returncode, run.stderr)
        self.assertIn('the volume swap did not finish', run.stderr)
        self.assertEqual([], run.removed_volumes())
        self.assertEqual('restored\n', run.marker(run.report['kept_volume'].replace('-pre-restore-', '-restore-')))
        self.assertEqual('original\n', run.marker(VOLUME))
        self.assertEqual([], run.compose('up'))

    # ==================== START ====================

    def test_givenNoStart_whenRestore_thenOnlyPostgresStartsWithBackupsReestablished(self):
        # Given --no-start (the outbox reconciliation of the runbook comes next)
        # When the restore runs
        run = restore(NAME + ['--no-start'])

        # Then only postgres is started, checked and backed up; the backend is never touched
        self.assertEqual(0, run.returncode, run.stderr)
        self.assertEqual([['postgres']], [call[-1:] for call in run.compose('up')])
        pgbackrest = [call['arguments'][-2:] for call in run.calls if 'pgbackrest' in call['arguments'] and call['arguments'][0] == 'compose']
        # (the first check archives the last WAL segment of the old cluster before postgres stops)
        self.assertEqual([['--stanza=hookrelay', 'check']] * 2 + [['--type=full', 'backup']], pgbackrest)
        self.assertEqual([], [call for call in run.calls if 'backend' in call['arguments'][-3:]])
        self.assertFalse(run.report['started'])
        self.assertEqual('', run.deploy_log)

    def test_givenStartWithDeploy_whenRestore_thenDeployScriptTakesTheLockOver(self):
        # Given the default start, deploy/bin/deploy.sh
        # When the restore runs
        run = restore(NAME + ['--start-with', 'deploy'])

        # Then deploy.sh runs with the environment file and the deployment lock on descriptor 9
        self.assertEqual(0, run.returncode, run.stderr)
        self.assertIn(f"env-file={run.home / 'env.prod'} lock-on-fd9=True", run.deploy_log)

    # ==================== SECRETS ====================

    def test_givenSecretsDir_whenRestore_thenOnlyBackupFilesMountedNothingPrintedAndCopiesDeleted(self):
        # Given a secrets directory with the backup files and the application password
        # When the restore runs
        run = restore(NAME)

        # Then the containers mount only the two pgBackRest files
        self.assertEqual(0, run.returncode, run.stderr)
        for call in run.runs('-pgbackrest') + run.runs('-verify'):
            self.assertEqual(['pgbackrest-repo1-azure-key', 'pgbackrest-repo1-cipher-pass'], sorted(call['secrets']))
        # and no secret value appears in an argument, an input or the output
        for value in (CIPHER, AZURE, APP_PASSWORD):
            self.assertNotIn(value, run.stdout + run.stderr)
            for call in run.calls:
                self.assertNotIn(value, ' '.join(call['arguments']) + (call['stdin'] or ''))
        # and the copies are deleted
        self.assertEqual([], run.leftovers)

    def test_givenRestoredCluster_whenPostgresStarts_thenPasswordsFromMountedFilesWithLoggingOff(self):
        # Given / When: a restore reaching the deployment's postgres
        run = restore(NAME)

        # Then psql sets both passwords from the mounted files after turning statement logging off
        self.assertEqual(0, run.returncode, run.stderr)
        alter = next(call for call in run.calls if 'ALTER ROLE' in (call['stdin'] or ''))
        self.assertIn('app_file=/run/secrets/spring.datasource.password', alter['arguments'])
        self.assertIn('superuser_file=/run/secrets/postgres-superuser-password', alter['arguments'])
        statements = alter['stdin']
        for setting in ("SET log_statement = 'none';", "SET log_min_error_statement = 'panic';",
                        'SET log_min_duration_statement = -1;'):
            self.assertLess(statements.index(setting), statements.index('ALTER ROLE'), setting)


if __name__ == '__main__':
    unittest.main()
