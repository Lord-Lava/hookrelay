"""Tests for scripts/backup/restore-host.sh (remediation steps R8.5 and R8.6): its guards, the restore
target it hands to pgBackRest, the switch of HOOKRELAY_PG_VOLUME to the new volume (the previous one
untouched), the timeline history it archives, and its failures.

Each test copies scripts/backup into a temporary checkout (with a fake deploy/bin/deploy.sh) and puts
a fake `docker` first on PATH. The fake plays the deployment: `compose config` resolves the postgres
volume from HOOKRELAY_PG_VOLUME of the environment file named by --env-file (as Compose does with the
external volume of compose.prod.yml), `compose ps` lists the running services, volumes are
directories, networks a list, and the pgBackRest container restores by writing a data directory into
the volume it mounts. Every call is recorded with its arguments, its standard input and the secret
files mounted at /run/secrets. No Docker, no root.
"""
import fcntl
import json
import os
import pty
import shutil
import signal
import subprocess
import sys
import tempfile
import time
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
NAME = ['--target-name', 'gd4-tb']

FAKE_DOCKER = r'''#!/usr/bin/env python3
import json, os, re, shutil, sys, time
arguments = sys.argv[1:]
home = os.environ['FAKE_DOCKER_HOME']
volumes = os.path.join(home, 'volumes')
state_path = os.path.join(home, 'state.json')
state = json.load(open(state_path))
fail = set(filter(None, os.environ.get('FAKE_FAIL', '').split(',')))
# (a terminal's standard input is never read: the confirmation tests run the script on a pty)
reads = (arguments[:1] == ['exec'] and '-i' in arguments) or 'psql' in arguments
stdin = sys.stdin.read() if reads and not sys.stdin.isatty() else None
secrets = None
for argument in arguments:
    if argument.endswith(':/run/secrets:ro'):
        directory = argument[:-len(':/run/secrets:ro')]
        secrets = {name: open(os.path.join(directory, name)).read() for name in sorted(os.listdir(directory))}

def save():
    json.dump(state, open(state_path, 'w'))

def env_value(name):
    path = arguments[arguments.index('--env-file') + 1]
    values = [line.split('=', 1)[1].strip() for line in open(path) if line.startswith(name + '=')]
    return values[-1] if values else None

def mounted(target):
    for argument in arguments:
        if argument.endswith(':' + target):
            return argument[:-len(':' + target)]
    return None

record = {'arguments': arguments, 'stdin': stdin, 'secrets': secrets}
command = arguments[0]
if command == 'compose':
    record['pg_volume'] = env_value('HOOKRELAY_PG_VOLUME')
with open(os.path.join(home, 'docker.log'), 'a') as log:
    log.write(json.dumps(record) + '\n')

if command == 'compose':
    sub = next(word for word in arguments[1:] if word in ('config', 'ps', 'stop', 'exec', 'up', 'logs', 'start'))
    rest = arguments[arguments.index(sub) + 1:]
    if sub == 'config':
        config = json.loads(os.environ['FAKE_COMPOSE_CONFIG'])
        declared = config['volumes']['postgres_data']
        if declared.get('external'):
            declared['name'] = env_value('HOOKRELAY_PG_VOLUME') or ''
        print(json.dumps(config))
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
        if 'archive-push' in text:
            if 'history' in fail:
                print('P00  ERROR: [fake] archive-push of the history file failed', file=sys.stderr)
                sys.exit(1)
            print('pushed 00000002.history')
        elif 'archive-get' in text:
            if 'history-get' in fail:
                sys.exit(1)
        elif ' pgbackrest ' in f' {text} ':
            if 'check' in rest and 'check' in fail:
                print('ERROR: [fake] archive check failed', file=sys.stderr)
                sys.exit(1)
            if 'backup' in rest and 'backup' in fail:
                sys.exit(1)
        elif 'pg_control_checkpoint' in text:
            print(os.environ.get('FAKE_TIMELINE', '2'))
        elif 'pg_stat_archiver' in text:
            # last_archived_wal and last_failed_wal: a segment of the restored timeline by default
            timeline = int(os.environ.get('FAKE_TIMELINE', '2'))
            print(os.environ.get('FAKE_ARCHIVER', '%08X0000000000000005 none' % timeline))
        elif 'readiness' in text:
            print('200')
        elif 'flyway_schema_history' in text:
            print('0 30')
        elif 'ALTER ROLE' in text and 'passwords' in fail:
            sys.exit(1)
elif command == 'volume':
    sub, name = arguments[1], arguments[-1]
    if sub == 'inspect':
        sys.exit(0 if os.path.isdir(os.path.join(volumes, name)) else 1)
    elif sub == 'create':
        os.makedirs(os.path.join(volumes, name))
        state.setdefault('labels', {})[name] = [arguments[index + 1] for index, word in enumerate(arguments) if word == '--label']
        save()
    elif sub == 'rm':
        shutil.rmtree(os.path.join(volumes, name), ignore_errors=True)
elif command == 'network':
    sub, name = arguments[1], arguments[-1]
    if sub == 'inspect':
        sys.exit(0 if name in state['networks'] else 1)
    elif sub == 'create':
        state['networks'].append(name)
        save()
    elif sub == 'rm':
        state['networks'] = [network for network in state['networks'] if network != name]
        save()
elif command == 'run':
    name = arguments[arguments.index('--name') + 1]
    if name.endswith('-space'):
        print('Filesystem     1-blocks       Used  Available Capacity Mounted on')
        print('/dev/fake 2000000000000 10 ' + os.environ.get('FAKE_FREE', str(10 ** 12)) + ' 1% /volume')
    elif name.endswith('-pgbackrest'):
        script = arguments[arguments.index('-c') + 1]
        options = arguments[arguments.index('-c') + 3:]
        if 'info' in options:
            if 'info' in fail:
                print('ERROR: [fake] repository unreachable', file=sys.stderr)
                sys.exit(1)
            print(json.dumps([{'name': 'hookrelay', 'backup': [{'label': '20261205-013000F', 'info': {'size': 1000}},
                                                                {'label': LABEL, 'info': {'size': 2000}}]}]))
        elif 'restore' in options:
            open(os.path.join(home, 'restore-started'), 'w').write('started')
            if os.environ.get('FAKE_SLEEP') == 'restore':
                time.sleep(30)
            if 'restore' in fail:
                print('P00  ERROR: [fake] unable to restore: archive unreachable')
                sys.exit(1)
            directory = os.path.join(volumes, mounted('/var/lib/postgresql'), '18', 'docker')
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
        elif 'repo-ls' in script:
            print(os.environ.get('FAKE_ARCHIVE_LIST', '\n'.join([
                '18-1', '18-1/0000000100000000', '18-1/0000000100000000/000000010000000000000001-0a1b.zst',
                '18-1/0000000100000000/000000010000000000000002-2c3d.zst', 'archive.info', 'archive.info.copy'])))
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
    elif 'pg_walfile_name(pg_current_wal_lsn())' in text:
        print('%08X' % int(os.environ.get('FAKE_TIMELINE', '2')))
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


# A python3 first on PATH for the faults of the switch step (FAKE_SWITCH): fail-after runs the step
# and then exits 1, as a failure after the rename would; term-before sends TERM to the restore script
# first; short-write runs the step with a file object that writes half and reports all of it.
SHORT_WRITE = """import os as _fault_os
_fault_fdopen = _fault_os.fdopen
class _FaultShortWriter:
    def __init__(self, handle):
        self._handle = handle
    def __enter__(self):
        self._handle.__enter__()
        return self
    def __exit__(self, *details):
        return self._handle.__exit__(*details)
    def write(self, data):
        self._handle.write(data[:len(data) // 2])
        return len(data)
    def __getattr__(self, name):
        return getattr(self._handle, name)
_fault_os.fdopen = lambda *arguments, **keywords: _FaultShortWriter(_fault_fdopen(*arguments, **keywords))
"""
FAKE_PYTHON = '''#!/bin/bash
real=REAL
if [ "${1:-}" = - ]; then
	script=$(cat)
	if [[ $script == *'os.replace(temporary, path)'* ]]; then
		case ${FAKE_SWITCH:-} in
		fail-after) "$real" - "${@:2}" <<<"$script" || exit $?; exit 1 ;;
		term-before) kill -TERM "$PPID"; sleep 0.3; exec "$real" - "${@:2}" <<<"$script" ;;
		short-write) exec "$real" - "${@:2}" <<<"$(cat "$(dirname "$0")/short-write.py")
$script" ;;
		esac
	fi
	exec "$real" - "${@:2}" <<<"$script"
fi
exec "$real" "$@"
'''.replace('REAL', sys.executable)

def compose_config(external=True):
    """The resolved Compose model of compose.prod.yml, as `docker compose config --format json` prints it."""
    return {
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
        'volumes': {'postgres_data': {'name': VOLUME, 'external': True} if external else {'name': VOLUME}},
    }


class Run:

    def __init__(self, home, result, env_file):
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
        self.env_text = env_file.read_text()
        self.env_mode = env_file.stat().st_mode & 0o777
        # The data directories as they are at the end of the run (the home is deleted afterwards).
        self.markers = {}
        for path in (home / 'volumes').iterdir():
            marker = path / '18' / 'docker' / 'MARKER'
            self.markers[path.name] = marker.read_text() if marker.exists() else None
        self.leftovers = sorted(path.name for path in (home / 'run').iterdir() if path.name.startswith('.restore.'))
        self.env_temporaries = sorted(path.name for path in env_file.parent.iterdir() if path.name.startswith('.env.prod.'))

    def env(self, key):
        values = [line.split('=', 1)[1] for line in self.env_text.splitlines() if line.startswith(key + '=')]
        return values[-1] if values else None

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

    def index_of(self, predicate):
        return next(index for index, call in enumerate(self.calls) if predicate(call))


class Home:
    """A temporary checkout, fake docker, deployment state and environment file for one run."""

    def __init__(self, running=('rabbitmq', 'postgres'), env=None, secret_files=None, volume_exists=True,
                 pg_volume=VOLUME, env_mode=0o600, networks=(), stale_work=False, env_dir_mode=None, fault_python=False):
        self.directory = tempfile.mkdtemp()
        home = self.home = Path(self.directory)
        self.checkout = home / 'checkout'
        shutil.copytree(BACKUP, self.checkout / 'scripts' / 'backup', ignore=shutil.ignore_patterns('__pycache__'))
        shutil.copy(SCRIPT, self.checkout / 'scripts' / 'backup' / 'restore-host.sh')
        (self.checkout / 'deploy' / 'bin').mkdir(parents=True)
        deploy = self.checkout / 'deploy' / 'bin' / 'deploy.sh'
        deploy.write_text(FAKE_DEPLOY)
        deploy.chmod(0o755)
        self.bin = home / 'bin'
        self.bin.mkdir()
        docker = self.bin / 'docker'
        docker.write_text(FAKE_DOCKER)
        docker.chmod(0o755)
        (home / 'state.json').write_text(json.dumps({'running': list(running), 'networks': list(networks)}))
        (home / 'volumes').mkdir()
        if volume_exists:
            old = home / 'volumes' / pg_volume / '18' / 'docker'
            old.mkdir(parents=True)
            (old / 'PG_VERSION').write_text('18\n')
            (old / 'MARKER').write_text('original\n')
        self.secrets = home / 'run' / 'secrets'
        self.secrets.mkdir(parents=True, mode=0o700)
        files = {'pgbackrest-repo1-cipher-pass': CIPHER, 'pgbackrest-repo1-azure-key': AZURE,
                 'spring.datasource.password': APP_PASSWORD} if secret_files is None else secret_files
        for file_name, content in files.items():
            (self.secrets / file_name).write_text(content + '\n')
            (self.secrets / file_name).chmod(0o600)
        if stale_work:
            stale = home / 'run' / '.restore.STALE123'
            (stale / 'secrets').mkdir(parents=True)
            (stale / 'secrets' / 'pgbackrest-repo1-cipher-pass').write_text(CIPHER)
        settings = {'HOOKRELAY_HOST_NAME': NODE, 'HOOKRELAY_PG_VOLUME': pg_volume,
                    'HOOKRELAY_SECRETS_DIR': str(self.secrets), **(env or {})}
        self.env_dir = home / 'deployment' if env_dir_mode is not None else home
        self.env_dir.mkdir(exist_ok=True)
        self.env_file = self.env_dir / 'env.prod'
        self.env_file.write_text(''.join(f'{key}={value}\n' for key, value in settings.items() if value is not None))
        self.env_file.chmod(env_mode)
        if env_dir_mode is not None:
            self.env_dir.chmod(env_dir_mode)
        if fault_python:
            (self.bin / 'python3').write_text(FAKE_PYTHON)
            (self.bin / 'python3').chmod(0o755)
            (self.bin / 'short-write.py').write_text(SHORT_WRITE)

    def command(self, arguments, confirm=NODE, expected=None):
        command = ['bash', str(self.checkout / 'scripts' / 'backup' / 'restore-host.sh'), '--env-file', str(self.env_file),
                   '--report', str(self.home / 'report.json'), '--start-with', 'compose']
        if confirm is not None:
            command += ['--confirm-host', confirm]
        if expected is not None:
            (self.home / 'expected.json').write_text(json.dumps(expected))
            command += ['--expected', str(self.home / 'expected.json')]
        return command + list(arguments)

    def environment(self, fail='', manifest=None, config=None, compose_override=True, extra=None):
        environment = {
            'PATH': f'{self.bin}{os.pathsep}{os.environ["PATH"]}',
            'HOME': self.directory,
            'FAKE_DOCKER_HOME': self.directory,
            'FAKE_FAIL': fail,
            'FAKE_MANIFEST': json.dumps(manifest or MANIFEST),
            'FAKE_COMPOSE_CONFIG': json.dumps(config or compose_config()),
            'HOOKRELAY_DEPLOY_LOCK': str(self.home / 'deploy.lock'),
            'HOOKRELAY_JOBS_LOCK': str(self.home / 'state' / 'jobs.lock'),
        }
        if compose_override:
            environment['HOOKRELAY_COMPOSE'] = (f'docker compose --env-file {self.env_file} -p hookrelay-prod '
                                                f'-f /opt/hookrelay/deploy/compose.prod.yml')
        return {**environment, **(extra or {})}

    def finish(self, result):
        try:
            self.env_dir.chmod(0o700)
            return Run(self.home, result, self.env_file)
        finally:
            shutil.rmtree(self.directory, ignore_errors=True)


def restore(arguments, running=('rabbitmq', 'postgres'), env=None, secret_files=None, fail='', confirm=NODE,
            volume_exists=True, pg_volume=VOLUME, hold=None, manifest=None, expected=None, config=None, env_mode=0o600,
            networks=(), compose_override=True, extra=None, stale_work=False, env_dir_mode=None, fault_python=False):
    """Run restore-host.sh in a fresh temporary home; returns a Run."""
    home = Home(running, env, secret_files, volume_exists, pg_volume, env_mode, networks, stale_work, env_dir_mode,
                fault_python)
    environment = home.environment(fail, manifest, config, compose_override, extra)
    held = None
    if hold:
        (home.home / 'state').mkdir(exist_ok=True)
        held = open(environment[hold], 'a')
        fcntl.flock(held, fcntl.LOCK_EX | fcntl.LOCK_NB)
    try:
        result = subprocess.run(home.command(arguments, confirm, expected), env=environment, stdin=subprocess.DEVNULL,
                                capture_output=True, text=True, timeout=120, check=False)
    finally:
        if held:
            held.close()
    return home.finish(result)


class RestoreGuardTest(unittest.TestCase):

    # ==================== GUARDS: NOTHING CHANGES ====================

    def assertRefusedBeforeDocker(self, run, message):
        """Exit 3 with the message, and no call that stops, starts, runs or creates anything."""
        self.assertEqual(3, run.returncode, run.stderr)
        self.assertIn(message, run.stderr)
        self.assertIn('nothing was stopped or changed', run.stderr)
        mutating = [call['arguments'] for call in run.calls
                    if call['arguments'][0] in ('run', 'stop', 'rm', 'exec')
                    or call['arguments'][:2] in (['volume', 'create'], ['network', 'create'])
                    or (call['arguments'][0] == 'compose' and {'stop', 'up', 'start', 'exec'} & set(call['arguments']))]
        self.assertEqual([], mutating)
        self.assertEqual('original\n', run.marker(VOLUME))
        self.assertEqual(VOLUME, run.env('HOOKRELAY_PG_VOLUME'))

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
        # Given no --confirm-host and a standard input that is not a terminal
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

    def test_givenDockerHostOrContext_whenRestore_thenRefusedBeforeDocker(self):
        for name in ('DOCKER_HOST', 'DOCKER_CONTEXT'):
            with self.subTest(name=name):
                # Given a Docker client pointed elsewhere than this host's daemon
                # When the restore starts
                run = restore(NAME, extra={name: 'ssh://elsewhere'})

                # Then it refuses before any Docker call
                self.assertRefusedBeforeDocker(run, 'unset DOCKER_HOST and DOCKER_CONTEXT')
                self.assertEqual([], run.calls)

    @unittest.skipIf(os.geteuid() == 0, 'the refusal concerns callers other than root')
    def test_givenTheDeploymentItselfAsNonRoot_whenRestore_thenRefusedBeforeDocker(self):
        # Given the deployment's own Compose command (no HOOKRELAY_COMPOSE) and a caller other than root
        # When the restore starts
        run = restore(NAME, compose_override=False)

        # Then it refuses before anything, so no lock or work directory of the host becomes a user's
        self.assertRefusedBeforeDocker(run, 'run as root (sudo)')
        self.assertEqual([], run.calls)

    def test_givenRunningFrontService_whenRestoreWithoutStopServices_thenRefusedAndNothingStopped(self):
        for service in FRONT:
            with self.subTest(service=service):
                # Given that service still running
                # When the restore starts without --stop-services
                run = restore(NAME, running=('rabbitmq', 'postgres', service))

                # Then it refuses, names the service, stops nothing and creates nothing
                self.assertRefusedBeforeDocker(run, f'running: {service}')
                self.assertEqual([], run.compose('stop'))
                self.assertEqual([VOLUME], run.volumes())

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

    def test_givenNoUsablePostgresVolumeSetting_whenRestore_thenRefusedWithTheUpgradeStep(self):
        cases = {
            'no setting': (dict(env={'HOOKRELAY_PG_VOLUME': None}), 'Mandatory upgrade'),
            'set twice': (dict(env={'HOOKRELAY_RUNTIME_DIR': f'/x\nHOOKRELAY_PG_VOLUME={VOLUME}'}), 'exactly once'),
            'not a volume name': (dict(env={'HOOKRELAY_PG_VOLUME': '../escape'}), 'exactly once'),
            'a volume Compose manages': (dict(config=compose_config(external=False)), 'Compose manages the PostgreSQL volume'),
        }
        for label, (options, message) in cases.items():
            with self.subTest(label):
                # Given an environment file or a Compose file from before HOOKRELAY_PG_VOLUME
                # When the restore starts
                run = restore(NAME, **options)

                # Then it refuses and names the step that fixes it
                self.assertEqual(3, run.returncode, run.stderr)
                self.assertIn(message, run.stderr)
                self.assertEqual([], [call for call in run.calls if call['arguments'][0] in ('run', 'volume', 'network')])

    def test_givenComposeReadingAnotherEnvFile_whenRestore_thenRefused(self):
        # Given a Compose command that resolves the volume from another environment file than the one given
        # When the restore starts
        home = Home()
        other = home.home / 'other.env'
        other.write_text('HOOKRELAY_PG_VOLUME=hookrelay-prod_postgres_data-other\n')
        environment = home.environment(extra={'HOOKRELAY_COMPOSE': f'docker compose --env-file {other} -f /x'})
        run = home.finish(subprocess.run(home.command(NAME), env=environment, stdin=subprocess.DEVNULL,
                                         capture_output=True, text=True, timeout=120, check=False))

        # Then a switch of this file would not reach Compose, so it refuses
        self.assertEqual(3, run.returncode, run.stderr)
        self.assertIn('the Compose command must read this environment file', run.stderr)

    def test_givenFanoutEnabledAndAStart_whenRestore_thenRefusedUntilNoStart(self):
        # Given a deployment with fan-out, whose outbox must be reconciled before the backend starts
        # When the restore would start the stack itself
        run = restore(NAME, env={'FANOUT_ENABLED': 'true'})

        # Then it refuses and asks for --no-start
        self.assertEqual(3, run.returncode, run.stderr)
        self.assertIn('FANOUT_ENABLED=true', run.stderr)
        self.assertIn('give --no-start', run.stderr)
        self.assertEqual([], [call for call in run.calls if call['arguments'][0] in ('run', 'volume', 'network')])
        # and with --no-start it restores
        self.assertEqual(0, restore(NAME + ['--no-start'], env={'FANOUT_ENABLED': 'true'}).returncode)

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

    def test_givenRestoreNetworkInUse_whenRestore_thenRefusedAndNothingStopped(self):
        # Given the network of another restore or drill (or of a killed one)
        # When the restore starts
        run = restore(NAME + ['--stop-services'], running=('postgres', 'backend'), networks=['hookrelay-restore'])

        # Then it refuses (exit 3), stops nothing and leaves that network alone
        self.assertEqual(3, run.returncode, run.stderr)
        self.assertIn('the network hookrelay-restore exists', run.stderr)
        self.assertEqual([], run.compose('stop'))
        self.assertEqual(['hookrelay-restore'], run.state['networks'])

    def test_givenTooLittleFreeSpace_whenRestore_thenRefusedAndTheNewVolumeRemoved(self):
        # Given a file system with less room than the backup plus 10 % and 1 GiB
        # When the restore runs its pre-flight
        run = restore(NAME + ['--stop-services'], running=('postgres', 'backend'), extra={'FAKE_FREE': '1000000'})

        # Then it refuses with a REFUSED report, removes the volume it created and stops nothing
        self.assertEqual(3, run.returncode, run.stderr)
        self.assertIn('the volume file system has 1000000 bytes free', run.stderr)
        self.assertEqual('REFUSED', run.report['status'])
        self.assertEqual([], run.compose('stop'))
        self.assertEqual([VOLUME], run.volumes())
        self.assertEqual(VOLUME, run.env('HOOKRELAY_PG_VOLUME'))
        # and the free space is read in a container that mounts only the new volume, without a network
        space = run.runs('-space')[0]['arguments']
        self.assertEqual('none', space[space.index('--network') + 1])

    def test_givenUnreadableRepository_whenRestore_thenRefusedWithReportBeforeAnyStop(self):
        # Given a repository that pgBackRest cannot read
        # When the restore runs its pre-flight
        run = restore(NAME + ['--stop-services'], running=('postgres', 'backend'), fail='info')

        # Then it refuses (exit 3) with a REFUSED report and the log, and stops nothing
        self.assertEqual(3, run.returncode, run.stderr)
        self.assertEqual('REFUSED', run.report['status'])
        self.assertIn('repository unreachable', run.stderr)
        self.assertEqual([], run.compose('stop'))

    # ==================== CONFIRMATION ON A TERMINAL ====================

    def run_on_terminal(self, typed):
        home = Home()
        main, follower = pty.openpty()
        try:
            process = subprocess.Popen(home.command(NAME, confirm=None), env=home.environment(), stdin=follower,
                                       stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
            os.write(main, (typed + '\n').encode())
            stdout, stderr = process.communicate(timeout=120)
        finally:
            os.close(main)
            os.close(follower)
        return home.finish(subprocess.CompletedProcess(process.args, process.returncode, stdout, stderr))

    def test_givenTheExactPhraseTyped_whenRestoreOnATerminal_thenItRuns(self):
        # Given / When: the operator types "restore <host>" at the prompt that follows the plan
        run = self.run_on_terminal(f'restore {NODE}')

        # Then the restore runs to its end
        self.assertEqual(0, run.returncode, run.stderr)
        self.assertIn(f"type 'restore {NODE}' to continue", run.stderr)
        self.assertEqual('PASS', run.report['status'])

    def test_givenAnotherPhraseTyped_whenRestoreOnATerminal_thenRefusedWithNothingChanged(self):
        # Given / When: the operator types something else
        run = self.run_on_terminal(f'restore {NODE} please')

        # Then it refuses: nothing was stopped, and the volume it created for the restore is removed
        self.assertEqual(3, run.returncode, run.stderr)
        self.assertIn('the confirmation is not the exact phrase', run.stderr)
        self.assertEqual([], run.compose('stop'))
        self.assertEqual([VOLUME], run.volumes())

    # ==================== USAGE ====================

    def test_givenInvalidArchiverWait_whenRestore_thenUsageErrorBeforeDocker(self):
        for wait in ('0', '-1', '10000', '5s', '1; true'):  # (empty is the default, 60 s)
            with self.subTest(wait=wait):
                # Given / When
                run = restore(NAME, extra={'HOOKRELAY_RESTORE_ARCHIVER_WAIT': wait})

                # Then
                self.assertEqual(2, run.returncode, run.stderr)
                self.assertEqual([], run.calls)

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
        # Given a named restore point, a backup set and a timeline
        # When the restore runs
        run = restore(NAME + ['--set', LABEL, '--target-timeline', '1'])

        # Then pgBackRest restores to that name and promotes, from that set, on that timeline
        self.assertEqual(0, run.returncode, run.stderr)
        call = run.pgbackrest('restore')['arguments']
        options = call[call.index('-c') + 3:]
        self.assertEqual(['--log-level-console=info', 'restore', '--type=name', '--target=gd4-tb',
                          '--target-action=promote', f'--set={LABEL}', '--target-timeline=1'], options)
        # and the target is an argument, never spliced into the container's shell command
        self.assertNotIn('gd4-tb', call[call.index('-c') + 1])
        self.assertEqual(('name', 'gd4-tb'), (run.report['mode'], run.report['recovery_target']))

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
        switch = run.index_of(lambda call: 'SELECT pg_switch_wal()' in call['arguments'])
        self.assertLess(stops[3], switch)
        self.assertLess(switch, stops[4])
        self.assertNotIn('rabbitmq', [call[-1] for call in run.compose('stop')])

    def test_givenRestore_whenContainersRun_thenTheFilteredRestoreNetworkForArchiveGet(self):
        # Given / When: a restore
        run = restore(NAME)

        # Then it creates the network of the host firewall's chain from_restore (not internal)
        self.assertEqual(0, run.returncode, run.stderr)
        created = [call['arguments'] for call in run.calls if call['arguments'][:2] == ['network', 'create']]
        self.assertEqual([['network', 'create', '--driver', 'bridge', '--subnet', '172.35.0.0/24', '--opt',
                           'com.docker.network.bridge.name=hr-restore', '--label', 'com.hookrelay.restore.network=true',
                           'hookrelay-restore']], created)
        # and the restore and the verifying server use it (archive-get reads the repository)
        for call in run.runs('-pgbackrest') + run.runs('-verify'):
            arguments = call['arguments']
            self.assertEqual('hookrelay-restore', arguments[arguments.index('--network') + 1])
        self.assertIn('HOOKRELAY_ARCHIVE=off', run.runs('-verify')[0]['arguments'])
        # and it is removed at the end
        self.assertEqual([], run.state['networks'])

    # ==================== THE SWITCH: A NEW VOLUME, THE PREVIOUS ONE UNTOUCHED ====================

    def test_givenSuccessfulRestore_whenFinished_thenEnvNamesTheNewVolumeAndThePreviousIsUntouched(self):
        # Given / When: a successful restore
        run = restore(NAME, expected=MANIFEST)

        # Then HOOKRELAY_PG_VOLUME names a new volume that holds the restored data directory
        self.assertEqual(0, run.returncode, run.stderr)
        new = run.env('HOOKRELAY_PG_VOLUME')
        self.assertRegex(new, rf'^{VOLUME}-[0-9]{{8}}T[0-9]{{6}}Z$')
        self.assertEqual('restored\n', run.marker(new))
        # and the previous volume is untouched and never removed
        self.assertEqual('original\n', run.marker(VOLUME))
        self.assertNotIn(VOLUME, run.removed_volumes())
        self.assertEqual(sorted([VOLUME, new]), run.volumes())
        self.assertIn(f'com.hookrelay.restore.previous={VOLUME}', run.state['labels'][new])
        # and the rest of the environment file and its mode are unchanged
        self.assertEqual(0o600, run.env_mode)
        self.assertEqual(NODE, run.env('HOOKRELAY_HOST_NAME'))
        self.assertEqual(3, len(run.env_text.splitlines()))
        # and postgres starts only after the switch, on the new volume
        switch = run.index_of(lambda call: call.get('pg_volume') == new)
        start = run.index_of(lambda call: call['arguments'][0] == 'compose' and 'up' in call['arguments'])
        self.assertLessEqual(switch, start)
        self.assertEqual(new, run.calls[start]['pg_volume'])
        self.assertIn(f'to go back, set HOOKRELAY_PG_VOLUME={VOLUME}', run.stdout)
        # and the report records the evidence
        report = run.report
        self.assertEqual('PASS', report['status'])
        self.assertEqual((new, VOLUME), (report['volume'], report['previous_volume']))
        self.assertEqual((2, True), (report['timeline'], report['history_archived']))
        self.assertEqual((LABEL, SHA, True), (report['backup_label'], report['backup_manifest_sha256'], report['repository_verified']))
        self.assertEqual(('exact', MANIFEST['tables']), (report['comparison'], report['counts']))
        self.assertEqual((200, True, 'readiness'), (report['app_readiness_http_status'], report['flyway_validated'], report['rto_ends_at']))

    # ==================== THE SWITCH ITSELF (review findings L1 and L2 of the re-review) ====================

    def test_givenSwitchStepFailingAfterTheRename_whenRestore_thenStateFromTheFileKeepsTheNewVolume(self):
        # Given a switch step that rewrites the environment file and then exits 1
        # When the restore runs
        run = restore(NAME, fault_python=True, extra={'FAKE_SWITCH': 'fail-after'})

        # Then the state is read from the file: it names the new volume, so the new volume stays
        self.assertEqual(1, run.returncode, run.stderr)
        new = run.env('HOOKRELAY_PG_VOLUME')
        self.assertNotEqual(VOLUME, new)
        self.assertEqual('restored\n', run.marker(new))
        self.assertEqual('original\n', run.marker(VOLUME))
        self.assertEqual([], run.removed_volumes())
        self.assertIn('the switch step exited with status 1 after', run.stderr)
        self.assertIn(f'HOOKRELAY_PG_VOLUME names the RESTORED volume {new}', run.stderr)
        self.assertEqual('switched', run.report['state'])

    def test_givenTermDuringTheSwitch_whenRestore_thenIgnoredAndTheRestorePasses(self):
        # Given a TERM to the restore script while the switch step runs
        # When the restore runs
        run = restore(NAME, fault_python=True, extra={'FAKE_SWITCH': 'term-before'})

        # Then the signal cannot cut the switch from its state: the restore completes on the new volume
        self.assertEqual(0, run.returncode, run.stderr)
        new = run.env('HOOKRELAY_PG_VOLUME')
        self.assertEqual('restored\n', run.marker(new))
        self.assertEqual('PASS', run.report['status'])

    @unittest.skipIf(os.geteuid() == 0, 'root can open a directory without read permission')
    def test_givenEnvDirectoryThatCannotBeSynced_whenSwitched_thenWarningAndTheRestorePasses(self):
        # Given an environment file whose directory cannot be opened for the fsync after the rename
        # (write and search permission only: the temporary file and the rename still work)
        # When the restore runs
        run = restore(NAME, env_dir_mode=0o300)

        # Then the switch stands and is reported, and the restore completes
        self.assertEqual(0, run.returncode, run.stderr)
        self.assertIn('WARNING', run.stderr)
        self.assertIn('could not be synced', run.stderr)
        self.assertNotEqual(VOLUME, run.env('HOOKRELAY_PG_VOLUME'))
        self.assertEqual('PASS', run.report['status'])

    def test_givenShortWriteOfTheTemporaryFile_whenSwitching_thenEnvFileUnchangedAndNoTemporaryLeft(self):
        # Given a file object that writes half the new environment file and reports all of it
        # When the restore switches
        run = restore(NAME, fault_python=True, extra={'FAKE_SWITCH': 'short-write'})

        # Then the read-back refuses the rename: the file is complete and unchanged, the new volume removed
        self.assertEqual(1, run.returncode, run.stderr)
        self.assertIn('does not hold what was written', run.stderr)
        self.assertEqual(VOLUME, run.env('HOOKRELAY_PG_VOLUME'))
        self.assertEqual(3, len(run.env_text.splitlines()))
        self.assertEqual([], run.env_temporaries)
        self.assertEqual([VOLUME], run.volumes())

    def test_givenAVolumeOfAnEarlierRestore_whenRestore_thenItsStampIsReplaced(self):
        # Given a deployment whose volume an earlier restore created
        earlier = VOLUME + '-20261201T000000Z'

        # When the restore runs
        run = restore(NAME, pg_volume=earlier)

        # Then the new name replaces the stamp instead of adding one, and the earlier volume is kept
        self.assertEqual(0, run.returncode, run.stderr)
        new = run.env('HOOKRELAY_PG_VOLUME')
        self.assertRegex(new, rf'^{VOLUME}-[0-9]{{8}}T[0-9]{{6}}Z$')
        self.assertNotEqual(earlier, new)
        self.assertEqual('original\n', run.marker(earlier))

    def test_givenLostVolume_whenRestore_thenTheNewVolumeIsUsedAndNothingIsKept(self):
        # Given a deployment whose PostgreSQL volume is gone
        # When the restore runs
        run = restore(NAME, volume_exists=False)

        # Then the environment names the restored volume, and there is no previous volume
        self.assertEqual(0, run.returncode, run.stderr)
        new = run.env('HOOKRELAY_PG_VOLUME')
        self.assertEqual('restored\n', run.marker(new))
        self.assertIsNone(run.report['previous_volume'])
        self.assertEqual([new], run.volumes())

    # ==================== THE TIMELINE HISTORY (review finding H1) ====================

    def test_givenRestoredCluster_whenPostgresRuns_thenTheHistoryIsArchivedAndReadBackBeforeTheCheck(self):
        for timeline, history in (('2', '00000002.history'), ('11', '0000000B.history')):
            with self.subTest(timeline=timeline):
                # Given a cluster promoted to that timeline
                # When the restore brings it back under the deployment
                run = restore(NAME, extra={'FAKE_TIMELINE': timeline})

                # Then the history files of pg_wal are pushed and the new one is read back from the repository
                self.assertEqual(0, run.returncode, run.stderr)
                push = run.index_of(lambda call: 'archive-push' in ' '.join(call['arguments']))
                get = run.index_of(lambda call: 'archive-get' in ' '.join(call['arguments']))
                self.assertEqual(history, run.calls[get]['arguments'][-1])
                # before pgBackRest's check and the full backup, after the switch to the new volume
                check = max(index for index, call in enumerate(run.calls) if call['arguments'][-1:] == ['check'])
                archiver = run.index_of(lambda call: 'pg_stat_archiver' in ' '.join(call['arguments']))
                backup = run.index_of(lambda call: call['arguments'][-2:] == ['--type=full', 'backup'])
                self.assertLess(push, get)
                self.assertLess(get, check)
                # and this cluster's own archiver is checked before the full backup
                self.assertLess(check, archiver)
                self.assertLess(archiver, backup)
                self.assertEqual(int(timeline), run.report['timeline'])

    def test_givenArchiverStuckOnTheNewTimeline_whenChecked_thenFailureBeforeTheBackup(self):
        # Given a repository that already holds segments of the new timeline's number from another
        # history: pgbackrest check finds the switched segment's name there, but this cluster's
        # archiver fails on its first segment and archives nothing of the new timeline
        stuck = {'FAKE_ARCHIVER': 'none 00000002000000000000000A', 'HOOKRELAY_RESTORE_ARCHIVER_WAIT': '2'}

        # When the restore checks the archiver after pgbackrest check
        run = restore(NAME, extra=stuck)

        # Then it fails before the full backup and says why
        self.assertEqual(1, run.returncode, run.stderr)
        self.assertIn('PostgreSQL archived no WAL segment of timeline 2 within 2 s', run.stderr)
        self.assertIn('none 00000002000000000000000A', run.stderr)
        self.assertEqual([], [call for call in run.calls if call['arguments'][-2:] == ['--type=full', 'backup']])
        self.assertEqual('FAIL', run.report['status'])

    def test_givenArchiverOnAnOlderTimeline_whenChecked_thenItWaitsForTheNewOne(self):
        # Given an archiver whose last archived segment is of the timeline before the restore
        # When / Then: that is not this cluster's timeline, so the restore fails after the bounded wait
        run = restore(NAME, extra={'FAKE_ARCHIVER': '000000010000000000000009 none', 'HOOKRELAY_RESTORE_ARCHIVER_WAIT': '1'})
        self.assertEqual(1, run.returncode, run.stderr)
        self.assertIn('archived no WAL segment of timeline 2', run.stderr)

    def test_givenClusterStillOnTimelineOne_whenVerified_thenFailureBeforeTheSwitch(self):
        # Given / When: a restored cluster that writes WAL of timeline 1 (it never promoted)
        run = restore(NAME, extra={'FAKE_TIMELINE': '1'})

        # Then the restore fails while the environment file still names the previous volume
        self.assertEqual(1, run.returncode, run.stderr)
        self.assertIn('the restored cluster is on timeline 1, not on a new one', run.stderr)
        self.assertEqual(VOLUME, run.env('HOOKRELAY_PG_VOLUME'))
        self.assertEqual([VOLUME], run.volumes())

    # ==================== THE ARCHIVE ALREADY HOLDS THE NEW TIMELINE (review finding L6) ====================

    def test_givenRepositoryWithWalOfTheNewTimeline_whenRestore_thenFailureWithTheEnvFileUntouched(self):
        for label, entry in (('a segment directory', '18-1/0000000200000000'),
                             ('a segment', '18-1/0000000200000000/000000020000000000000003-4e5f.zst'),
                             ('a history file', '18-1/00000002.history')):
            with self.subTest(label):
                # Given a repository that already holds that item of timeline 2, the restore's new
                # timeline (another history used the number)
                listing = '\n'.join(['18-1', '18-1/0000000100000000', entry, 'archive.info'])

                # When the restore lists the archive before the switch
                run = restore(NAME, extra={'FAKE_ARCHIVE_LIST': listing})

                # Then it fails, names the timeline, and changes nothing of the deployment
                self.assertEqual(1, run.returncode, run.stderr)
                self.assertIn('the repository already holds WAL of timeline 2', run.stderr)
                self.assertIn(entry, run.stderr)
                self.assertEqual(VOLUME, run.env('HOOKRELAY_PG_VOLUME'))
                self.assertEqual([VOLUME], run.volumes())
                self.assertEqual([], run.compose('up'))

    def test_givenRepositoryWithOtherTimelines_whenRestore_thenNoCollision(self):
        # Given segments of timeline 1 whose numbers contain the new timeline's digits, and timeline 3
        listing = '\n'.join(['18-1', '18-1/0000000100000000', '18-1/0000000100000000/000000010000000000000002-2c3d.zst',
                             '18-1/0000000100000002', '18-1/00000003.history', '18-1/0000000300000000', 'archive.info'])

        # When / Then: only items of timeline 2 itself collide
        run = restore(NAME, extra={'FAKE_ARCHIVE_LIST': listing})
        self.assertEqual(0, run.returncode, run.stderr)
        self.assertIn('timeline 2 is new to the repository', run.stdout)

    # ==================== FAILURES ====================

    def test_givenFailureBeforeTheSwitch_whenRestore_thenExitOneEnvUnchangedAndTheNewVolumeRemoved(self):
        cases = (('restore', None, 'unable to restore: archive unreachable'),
                 ('verify', None, 'verify found 1 invalid WAL file'),
                 ('', {'tables': {'events': 121, 'deliveries': 120}, 'flyway': MANIFEST['flyway']},
                  'table events: expected 121 rows, restored 120'))
        for fail, expected, message in cases:
            with self.subTest(fail=fail or 'counts'):
                # Given a restore whose pgBackRest step or count comparison fails
                # When the restore runs
                run = restore(NAME + ['--stop-services'], running=('postgres', 'backend'), fail=fail, expected=expected)

                # Then it exits 1 with the reason and says the previous volume is untouched
                self.assertEqual(1, run.returncode, run.stderr)
                self.assertIn(message, run.stderr)
                self.assertIn(f'HOOKRELAY_PG_VOLUME still names {VOLUME}, which is UNTOUCHED', run.stderr)
                self.assertEqual('FAIL', run.report['status'])
                # and the environment file, the previous volume and the services are as the failure left them
                self.assertEqual(VOLUME, run.env('HOOKRELAY_PG_VOLUME'))
                self.assertEqual('original\n', run.marker(VOLUME))
                self.assertEqual([VOLUME], run.volumes())
                self.assertEqual([], run.compose('up'))

    def test_givenFailureAfterTheSwitch_whenRestore_thenExitOneAndStateNamesBothVolumes(self):
        for fail in ('up', 'passwords', 'history', 'history-get', 'check', 'backup'):
            with self.subTest(fail=fail):
                # Given a step after the switch that fails
                # When the restore runs
                run = restore(NAME, fail=fail)

                # Then it exits 1 and says where the restored and the previous data are, keeping both
                self.assertEqual(1, run.returncode, run.stderr)
                self.assertEqual('FAIL', run.report['status'])
                new = run.env('HOOKRELAY_PG_VOLUME')
                self.assertNotEqual(VOLUME, new)
                self.assertIn(f'HOOKRELAY_PG_VOLUME names the RESTORED volume {new}', run.stderr)
                self.assertIn(f'the previous volume {VOLUME} is untouched', run.stderr)
                self.assertEqual('restored\n', run.marker(new))
                self.assertEqual('original\n', run.marker(VOLUME))
                self.assertEqual([], run.removed_volumes())

    def test_givenSignalDuringTheRestore_whenStopped_thenCleanedUpAndTheEnvUnchanged(self):
        # Given a restore whose pgBackRest restore takes long
        home = Home(running=('postgres', 'backend'))
        process = subprocess.Popen(home.command(NAME + ['--stop-services']), env=home.environment(extra={'FAKE_SLEEP': 'restore'}),
                                   stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
                                   start_new_session=True)
        deadline = time.monotonic() + 60
        while not (home.home / 'restore-started').exists() and time.monotonic() < deadline:
            time.sleep(0.1)

        # When the operator's session ends it (TERM to the process group)
        os.killpg(process.pid, signal.SIGTERM)
        stdout, stderr = process.communicate(timeout=120)
        run = home.finish(subprocess.CompletedProcess(process.args, process.returncode, stdout, stderr))

        # Then it fails with a report, the environment file and the previous volume are unchanged, and
        # the new volume, the network and the copies of the secrets are removed
        self.assertEqual(1, run.returncode, run.stderr)
        self.assertEqual('FAIL', run.report['status'])
        # (bash runs the pending TERM trap after the killed step returns, before or within its `|| fail`:
        # the problem names the signal or the interrupted step)
        self.assertRegex(' '.join(run.report['problems']), r'exit status 143|pgbackrest restore failed')
        self.assertEqual(VOLUME, run.env('HOOKRELAY_PG_VOLUME'))
        self.assertEqual([VOLUME], run.volumes())
        self.assertEqual([], run.state['networks'])
        self.assertEqual([], run.leftovers)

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
        self.assertEqual([], [call['arguments'] for call in run.calls if 'backend' in call['arguments']])
        self.assertFalse(run.report['started'])
        self.assertEqual('full_backup', run.report['rto_ends_at'])
        self.assertIn('rto_seconds excludes its time', run.stdout)
        self.assertEqual('', run.deploy_log)

    def test_givenStartWithDeploy_whenRestore_thenDeployScriptTakesTheLockOver(self):
        # Given the default start, deploy/bin/deploy.sh
        # When the restore runs
        run = restore(NAME + ['--start-with', 'deploy'])

        # Then deploy.sh runs with the environment file and the deployment lock on descriptor 9
        self.assertEqual(0, run.returncode, run.stderr)
        self.assertIn('lock-on-fd9=True', run.deploy_log)
        self.assertIn('env.prod', run.deploy_log)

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

    def test_givenWorkDirectoryOfAKilledRun_whenRestore_thenItIsDeletedFirst(self):
        # Given a work directory that a run killed by SIGKILL left next to the secrets (with its copies)
        # When the next restore runs
        run = restore(NAME, stale_work=True)

        # Then the leftover is gone, under the deployment lock, and the restore passes
        self.assertEqual(0, run.returncode, run.stderr)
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
