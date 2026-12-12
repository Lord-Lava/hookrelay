"""Unit tests for deploy/bin/unlock.sh (remediation step R8.4b, ADR-025).

Each test copies the real unlock.sh and render-secrets.sh into a temporary checkout, next to fakes of
check-secret-storage.py, deploy.sh and host-state.py that record how they were called, and puts a
fake `sops` first on PATH. The fake sops records its arguments, its whole environment and the mode,
directory mode and SHA-256 of the identity file it was given, then prints a synthetic store. The
identity is synthetic and asserted never to appear in an argument list, an environment, a trace or
the output, and its file to be gone after every exit path. No Docker, no root, no real sops or age.
"""
import base64
import fcntl
import hashlib
import json
import os
import pty
import secrets
import shutil
import signal
import stat
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
BIN = REPOSITORY / 'deploy' / 'bin'
BECH32 = 'QPZRY9X8GF2TVDW0S3JN54KHCE6MUA7L'
BASH_MAJOR = int(subprocess.run(['bash', '-c', 'echo "${BASH_VERSINFO[0]}"'], capture_output=True, text=True,
                                check=True).stdout.strip())

# render-secrets.sh runs sops with a clean environment, so the log directory is written into the script.
FAKE_SOPS = '''#!/bin/sh
FAKE_LOG_DIR='@LOG_DIR@'
log="$FAKE_LOG_DIR/sops.json"
python3 - "$log" "$SOPS_AGE_KEY_FILE" "$@" <<'PY'
import hashlib, json, os, stat, sys
log, key, arguments = sys.argv[1], sys.argv[2], sys.argv[3:]
record = {'arguments': arguments, 'environment': dict(os.environ), 'key_file': key}
try:
    record['key_mode'] = oct(stat.S_IMODE(os.lstat(key).st_mode))
    record['key_dir_mode'] = oct(stat.S_IMODE(os.lstat(os.path.dirname(key)).st_mode))
    record['key_sha256'] = hashlib.sha256(open(key, 'rb').read()).hexdigest()
except OSError as error:
    record['key_error'] = str(error)
with open(log, 'w') as file:
    json.dump(record, file)
PY
[ -e "$FAKE_LOG_DIR/sops.sleep" ] && { touch "$FAKE_LOG_DIR/sops.started"; sleep 30; }
[ -e "$FAKE_LOG_DIR/sops.fail" ] && exit 128
cat "$FAKE_LOG_DIR/store.json"
'''
# A recording fake of a Python helper (called as python3 <path> ...): its name, arguments, the
# environment, and whether an unlock identity directory exists at that moment.
FAKE_PYTHON_HELPER = '''import fcntl, glob, json, os, sys
name = os.path.basename(sys.argv[0])
log_dir = os.environ['FAKE_LOG_DIR']
parent = os.environ['FAKE_SECRETS_PARENT']
deploy_lock_free = None
if os.path.exists(os.environ['FAKE_DEPLOY_LOCK']):
    with open(os.environ['FAKE_DEPLOY_LOCK'], 'a') as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            deploy_lock_free = True
        except BlockingIOError:
            deploy_lock_free = False
with open(os.path.join(log_dir, 'calls.jsonl'), 'a') as file:
    file.write(json.dumps({'name': name, 'arguments': sys.argv[1:], 'environment': dict(os.environ),
                           'identity_dirs': glob.glob(os.path.join(parent, '.unlock.*')),
                           'identity_files': glob.glob(os.path.join(parent, '.unlock.*', '*')),
                           'deploy_lock_free': deploy_lock_free}) + '\\n')
status_file = os.path.join(log_dir, name + '.status')
sys.exit(int(open(status_file).read()) if os.path.exists(status_file) else 0)
'''
FAKE_DEPLOY = '''#!/bin/sh
python3 "$FAKE_LOG_DIR/record.py" deploy.sh "$@"
'''
RECORD = '''import fcntl, glob, json, os, sys, time
log_dir = os.environ['FAKE_LOG_DIR']
parent = os.environ['FAKE_SECRETS_PARENT']
deploy_lock = os.environ['FAKE_DEPLOY_LOCK']
name = sys.argv[1]


def free(path):
    """Whether another process could take the lock now (a new open file description)."""
    if not os.path.exists(path):
        return None
    with open(path, 'a') as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            return True
        except BlockingIOError:
            return False


try:
    inherited = os.path.samestat(os.fstat(9), os.stat(deploy_lock))
except OSError:
    inherited = False
own_lock = None
if name == 'deploy.sh' and not inherited:
    # as deploy.sh's take_deploy_lock: open and take the lock, refused while another holds it
    own_lock = open(deploy_lock, 'a')
    try:
        fcntl.flock(own_lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        print('deploy: another deployment is running', file=sys.stderr)
        sys.exit(1)
record = {'name': name, 'arguments': sys.argv[2:], 'environment': dict(os.environ),
          'identity_dirs': glob.glob(os.path.join(parent, '.unlock.*')),
          'unlock_lock_free': free(os.path.join(parent, 'unlock.lock')),
          'deploy_lock_free': free(deploy_lock), 'deploy_lock_on_fd_9': inherited}
with open(os.path.join(log_dir, 'calls.jsonl'), 'a') as file:
    file.write(json.dumps(record) + '\\n')
if os.path.exists(os.path.join(log_dir, name + '.block')):
    # a long deployment: runs until the test releases it (bounded, so a broken test cannot hang)
    open(os.path.join(log_dir, name + '.started'), 'w').close()
    deadline = time.monotonic() + 60
    while not os.path.exists(os.path.join(log_dir, name + '.release')) and time.monotonic() < deadline:
        time.sleep(0.05)
status_file = os.path.join(log_dir, name + '.status')
sys.exit(int(open(status_file).read()) if os.path.exists(status_file) else 0)
'''


DEPLOY_LOCK_LINE = 'deploy_lock=/run/lock/hookrelay-deploy.lock\n'
SYSTEMD_DIR_LINE = 'systemd_dir=/run/systemd/system\n'
# systemd-run without --wait, as unlock.sh calls it: records the unit, its properties and environment
# and starts the command in a session of its own (a unit of PID 1 does not get the SSH session's
# signals), with a minimal environment plus --setenv, its output into <unit>.log (the journal) and
# its exit status into <unit>.status once it ended.
FAKE_SYSTEMD_RUN = '''#!/usr/bin/env python3
import json, os, subprocess, sys
state = os.environ['FAKE_SYSTEMD']
arguments = sys.argv[1:]
unit, properties, setenv = None, [], {}
while arguments and arguments[0].startswith('--'):
    option = arguments.pop(0)
    name, _, value = option.partition('=')
    if name == '--unit':
        unit = value
    elif name == '--property':
        properties.append(value)
    elif name == '--setenv':
        key, _, setting = value.partition('=')
        setenv[key] = setting
    elif name not in ('--quiet', '--description'):
        sys.exit('fake systemd-run: unexpected ' + option)
with open(os.path.join(state, 'systemd-run.jsonl'), 'a') as log:
    log.write(json.dumps({'unit': unit, 'properties': properties, 'setenv': setenv, 'command': arguments}) + '\\n')
environment = {name: value for name, value in os.environ.items() if name == 'PATH' or name.startswith('FAKE_')}
environment.update(setenv)
runner = 'import subprocess, sys; status = subprocess.run(sys.argv[2:]).returncode; open(sys.argv[1], "w").write(str(status))'
with open(os.path.join(state, unit + '.log'), 'w') as output:
    subprocess.Popen([sys.executable, '-c', runner, os.path.join(state, unit + '.status'), *arguments],
                     env=environment, stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.STDOUT,
                     start_new_session=True, close_fds=True)
'''
# systemctl show --property=ActiveState|ExecMainStatus --value <unit> and reset-failed <unit>.
FAKE_SYSTEMCTL = '''#!/bin/sh
state=$FAKE_SYSTEMD
unit=$(eval echo "\\${$#}")
case "$1 $2" in
"show --property=ActiveState")
  if [ -f "$state/$unit.status" ]; then
    [ "$(cat "$state/$unit.status")" = 0 ] && echo inactive || echo failed
  elif [ -f "$state/$unit.log" ]; then echo active; else echo inactive; fi ;;
"show --property=ExecMainStatus") cat "$state/$unit.status" 2>/dev/null || echo 0 ;;
"reset-failed $unit") [ -f "$state/$unit.status" ] && rm -f "$state/$unit.status" "$state/$unit.log"; exit 0 ;;
*) echo "fake systemctl: unexpected $*" >&2; exit 1 ;;
esac
'''
# journalctl --unit <unit> --follow --output=cat --since @<time>: the unit's output, followed.
FAKE_JOURNALCTL = '''#!/bin/sh
exec tail -n +1 -f "$FAKE_SYSTEMD/$2.log"
'''


def identity_text():
    key = 'AGE-SECRET-KEY-1' + ''.join(secrets.choice(BECH32) for _ in range(58))
    return key, f'# created: 2026-12-07T08:00:00Z\n# public key: age1{"q" * 58}\n{key}\n'


def store_values():
    def alphanumeric(length=40):
        return ''.join(secrets.choice('ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789')
                       for _ in range(length))
    return {
        'hookrelay.signing.encryption-key': base64.b64encode(secrets.token_bytes(32)).decode(),
        'spring.datasource.password': secrets.token_hex(32),
        'spring.rabbitmq.password': secrets.token_hex(32),
        'postgres-superuser-password': secrets.token_hex(32),
        'pgbackrest-repo1-azure-key': 'si=hookrelay-backups-2026q4&sv=2025-11-05&sr=c&sig=c3ludGhldGlj%3D',
        'pgbackrest-repo1-cipher-pass': secrets.token_urlsafe(48),
        'keycloak-db-password': alphanumeric(),
        'keycloak-dashboard-client-secret': secrets.token_urlsafe(32),
        'hookrelay.console.keycloak-admin.client-secret': secrets.token_urlsafe(32),
        'grafana-admin-password': alphanumeric(),
    }


def mode(path):
    return stat.S_IMODE(os.lstat(path).st_mode)


class UnlockFixture(unittest.TestCase):

    def setUp(self):
        self.work = Path(tempfile.mkdtemp(prefix='unlock-test-')).resolve()
        self.work.chmod(0o700)
        self.repo = self.work / 'repo'
        bin_dir = self.repo / 'deploy' / 'bin'
        bin_dir.mkdir(parents=True)
        for name in ('unlock.sh', 'unlock-deploy.sh', 'render-secrets.sh'):
            shutil.copy2(BIN / name, bin_dir / name)
        # deploy.sh's lock, /run/lock/hookrelay-deploy.lock on the host, and systemd's runtime
        # directory, /run/systemd/system, moved into the test directory. Without that directory the
        # second phase runs in the unlock's session (the fallback); UnlockDetachedTest creates it.
        self.deploy_lock = self.work / 'hookrelay-deploy.lock'
        self.systemd_dir = self.work / 'systemd-runtime'
        unlock_text = (bin_dir / 'unlock.sh').read_text()
        for line in (DEPLOY_LOCK_LINE, SYSTEMD_DIR_LINE):
            self.assertEqual(1, unlock_text.count(line))
        unlock_text = unlock_text.replace(DEPLOY_LOCK_LINE, f"deploy_lock='{self.deploy_lock}'\n")
        (bin_dir / 'unlock.sh').write_text(unlock_text.replace(SYSTEMD_DIR_LINE, f"systemd_dir='{self.systemd_dir}'\n"))
        self.logs = self.work / 'logs'
        self.logs.mkdir()
        (self.logs / 'record.py').write_text(RECORD)
        for name in ('check-secret-storage.py', 'host-state.py'):
            (bin_dir / name).write_text(FAKE_PYTHON_HELPER)
        (bin_dir / 'deploy.sh').write_text(FAKE_DEPLOY)
        (bin_dir / 'deploy.sh').chmod(0o755)
        self.run_dir = self.work / 'run'
        self.run_dir.mkdir(mode=0o755)
        self.parent = self.run_dir / 'hookrelay'
        self.secrets = self.parent / 'secrets'
        self.env_file = self.repo / 'deploy' / '.env.prod'
        self.env_file.write_text(f'HOOKRELAY_SECRETS_DIR={self.secrets}\nSIGNING_KEY_VERSION=v1\n')
        self.env_file.chmod(0o600)
        self.fake_bin = self.work / 'bin'
        self.fake_bin.mkdir()
        (self.fake_bin / 'sops').write_text(FAKE_SOPS.replace('@LOG_DIR@', str(self.logs)))
        (self.fake_bin / 'sops').chmod(0o755)
        self.store = self.work / 'hookrelay.prod.enc.yaml'
        self.store.write_text('stub: encrypted\n')
        self.store.chmod(0o600)
        self.values = store_values()
        (self.logs / 'store.json').write_text(json.dumps(self.values))
        self.key, self.identity = identity_text()

    def tearDown(self):
        for path in [self.work, *self.work.rglob('*')]:
            if path.is_dir() and not path.is_symlink():
                path.chmod(0o700)
        shutil.rmtree(self.work)

    def environment(self):
        inherited = {name: value for name, value in os.environ.items() if name != 'HOOKRELAY_ENV_FILE'}
        return dict(inherited, PATH=f'{self.fake_bin}{os.pathsep}{os.environ["PATH"]}',
                    FAKE_LOG_DIR=str(self.logs), FAKE_SECRETS_PARENT=str(self.parent),
                    FAKE_DEPLOY_LOCK=str(self.deploy_lock), FAKE_SYSTEMD=str(self.systemd_dir))

    def unlock(self, *arguments, stdin=None, trace=False, environment=None):
        command = ['bash'] + (['-x'] if trace else []) + [str(self.repo / 'deploy' / 'bin' / 'unlock.sh'),
                                                         '--store', str(self.store), *arguments]
        return subprocess.run(command, input=self.identity if stdin is None else stdin, text=True,
                              capture_output=True, timeout=120, check=False,
                              env=dict(self.environment(), **(environment or {})))

    def calls(self, name=None):
        log = self.logs / 'calls.jsonl'
        records = [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []
        return [record for record in records if name is None or record['name'] == name]

    def sops(self):
        log = self.logs / 'sops.json'
        return json.loads(log.read_text()) if log.exists() else None

    def fail_with(self, name, status):
        (self.logs / f'{name}.status').write_text(f'{status}\n')

    def assertIdentityGone(self):
        self.assertEqual([], sorted(str(path) for path in self.parent.glob('.unlock.*')),
                         'an identity directory is left on tmpfs')
        record = self.sops()
        if record:
            self.assertFalse(os.path.lexists(record['key_file']), 'the identity file is left')

    def assertIdentityNeverExposed(self, *outputs):
        texts = list(outputs)
        record = self.sops()
        if record:
            texts += record['arguments'] + [f'{name}={value}' for name, value in record['environment'].items()]
        for call in self.calls():
            texts += call['arguments'] + [f'{name}={value}' for name, value in call['environment'].items()]
        for text in texts:
            self.assertNotIn(self.key, text)
            self.assertNotIn(self.key[len('AGE-SECRET-KEY-1'):], text)


class UnlockSuccessTest(UnlockFixture):

    # ==================== SUCCESSFUL UNLOCK ====================

    def test_givenIdentityOnStdin_whenUnlocked_thenRenderedThroughAPrivateTmpfsFileThatIsDeleted(self):
        # Given a booted host: no secrets directory yet
        # When
        result = self.unlock()

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        record = self.sops()
        self.assertEqual(['--decrypt', '--output-type', 'json', str(self.store)], record['arguments'])
        key_file = Path(record['key_file'])
        self.assertEqual(self.parent, key_file.parent.parent)
        self.assertTrue(key_file.parent.name.startswith('.unlock.'))
        self.assertEqual('0o600', record['key_mode'])
        self.assertEqual('0o700', record['key_dir_mode'])
        self.assertEqual(hashlib.sha256(self.identity.encode()).hexdigest(), record['key_sha256'])
        self.assertIdentityGone()
        self.assertEqual(self.values['spring.datasource.password'],
                         (self.secrets / 'spring.datasource.password').read_text())
        self.assertEqual(0o700, mode(self.secrets))

    def test_givenUnlock_whenItRuns_thenStorageCheckedBeforeTheIdentityIsReadAndDeployFollowsTheDeletion(self):
        # Given
        # When
        result = self.unlock()

        # Then: storage check on both directories, deploy without the identity present, then the overdue jobs
        self.assertEqual(0, result.returncode, result.stderr)
        names = [call['name'] for call in self.calls()]
        self.assertEqual(['check-secret-storage.py', 'check-secret-storage.py', 'deploy.sh', 'host-state.py'], names)
        target_check, identity_check = self.calls('check-secret-storage.py')
        identity_dir = str(Path(self.sops()['key_file']).parent)
        self.assertEqual(['--path', str(self.secrets), '--unlock'], target_check['arguments'])
        self.assertEqual([], target_check['identity_dirs'], 'a directory was created before the storage check')
        self.assertEqual(['--path', identity_dir], identity_check['arguments'])
        self.assertEqual([identity_dir], identity_check['identity_dirs'])
        self.assertEqual([], identity_check['identity_files'], 'the identity was read before the storage check')
        self.assertEqual([], self.calls('deploy.sh')[0]['arguments'])
        self.assertEqual([], self.calls('deploy.sh')[0]['identity_dirs'])
        self.assertEqual(['run-overdue'], self.calls('host-state.py')[0]['arguments'])
        self.assertIn('unlock: unlocked', result.stdout)

    def test_givenIdentity_whenUnlocked_thenNeverInArgumentsEnvironmentsOrOutput(self):
        # Given
        # When
        result = self.unlock()

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIdentityNeverExposed(result.stdout, result.stderr)
        for value in self.values.values():
            self.assertNotIn(value, result.stdout + result.stderr)

    def test_givenTracingShell_whenUnlocked_thenTheIdentityIsNotInTheTrace(self):
        # Given bash -x around the script (the script switches tracing off itself)
        # When
        result = self.unlock(trace=True)

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIdentityNeverExposed(result.stdout, result.stderr)

    def test_givenUnlockedHost_whenUnlockedAgain_thenRenderedInPlaceAndRedeployed(self):
        # Given
        first = self.unlock()
        inode = self.secrets.stat().st_ino

        # When
        second = self.unlock()

        # Then
        self.assertEqual((0, 0), (first.returncode, second.returncode), second.stderr)
        self.assertEqual(inode, self.secrets.stat().st_ino)
        self.assertEqual(2, len(self.calls('deploy.sh')))
        self.assertIdentityGone()

    def test_givenRecreateOption_whenUnlocked_thenPassedToDeploy(self):
        for option in ('--recreate-backend', '--recreate-postgres', '--recreate-keycloak'):
            with self.subTest(option=option):
                # Given
                (self.logs / 'calls.jsonl').unlink(missing_ok=True)

                # When
                result = self.unlock(option)

                # Then
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual([option], self.calls('deploy.sh')[0]['arguments'])

    def test_givenSelectedEnvironmentFile_whenUnlocked_thenDeployAndTheOverdueJobsGetTheSameFile(self):
        for label, selected in (('HOOKRELAY_ENV_FILE', True), ('the default file', False)):
            with self.subTest(label):
                # Given
                (self.logs / 'calls.jsonl').unlink(missing_ok=True)
                env_file = self.work / 'selected.env' if selected else self.env_file
                if selected:
                    shutil.copy2(self.env_file, env_file)

                # When
                result = self.unlock(environment={'HOOKRELAY_ENV_FILE': str(env_file)} if selected else {})

                # Then: deploy.sh records it (host-state.py mark-unlocked) and run-overdue reads it
                self.assertEqual(0, result.returncode, result.stderr)
                for name in ('deploy.sh', 'host-state.py'):
                    self.assertEqual(str(env_file), self.calls(name)[0]['environment'].get('HOOKRELAY_ENV_FILE'))

    def test_givenDeferOverdue_whenUnlocked_thenDeployedAndNoJobStartsAndTheLaterCommandIsPrinted(self):
        for arguments in (('--defer-overdue',), ('--defer-overdue', '--recreate-postgres'),
                          ('--recreate-postgres', '--defer-overdue')):
            with self.subTest(arguments=arguments):
                # Given a first deployment: no job unit installed and no stanza yet (PR #51 review, comment 4)
                (self.logs / 'calls.jsonl').unlink(missing_ok=True)

                # When
                result = self.unlock(*arguments)

                # Then
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual([[arg for arg in arguments if arg != '--defer-overdue']],
                                 [call['arguments'] for call in self.calls('deploy.sh')])
                self.assertEqual([], self.calls('host-state.py'))
                self.assertIn('overdue jobs deferred', result.stdout)
                self.assertIn('host-state.py run-overdue', result.stdout)
                self.assertIdentityGone()

    def test_givenRenderOnly_whenUnlocked_thenRenderedWithoutDeployAndTheNextCommandsArePrinted(self):
        # Given
        # When
        result = self.unlock('--render-only')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([], self.calls('deploy.sh'))
        self.assertEqual([], self.calls('host-state.py'))
        self.assertIn('deploy.sh [--recreate-backend', result.stdout)
        self.assertTrue((self.secrets / 'spring.datasource.password').exists())
        self.assertIdentityGone()


class UnlockLeftoverTest(UnlockFixture):

    # ==================== LEFTOVERS OF A KILLED UNLOCK AND THE UNLOCK LOCK ====================

    def leftovers(self):
        """What an unlock and a render killed by SIGKILL leave, and what else lives next to them."""
        stale_identity = self.parent / '.unlock.Ab12Cd34'
        stale_render = self.parent / '.render-secrets.Ef56Gh78'
        for directory in (stale_identity, stale_render, self.parent / 'state', self.parent / 'drill-secrets'):
            directory.mkdir(parents=True, mode=0o700)
        (stale_identity / 'age.key').write_text(identity_text()[1])
        (stale_render / 'spring.datasource.password').write_text(secrets.token_hex(32))
        (self.parent / 'state' / 'state.json').write_text('{}\n')
        (self.parent / 'drill-secrets' / 'pgbackrest-repo1-cipher-pass').write_text('synthetic\n')
        return stale_identity, stale_render

    def test_givenLeftoversOfAKilledUnlock_whenUnlocked_thenRemovedBeforeTheIdentityIsRead(self):
        # Given an identity directory and a decrypted render directory left in tmpfs by SIGKILL
        stale_identity, stale_render = self.leftovers()

        # When
        result = self.unlock()

        # Then both are gone, and were gone before the new private directory was checked
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse(stale_identity.exists())
        self.assertFalse(stale_render.exists())
        self.assertEqual([], sorted(str(path) for path in self.parent.glob('.render-secrets.*')))
        identity_check = self.calls('check-secret-storage.py')[1]
        self.assertEqual([str(Path(self.sops()['key_file']).parent)], identity_check['identity_dirs'])
        self.assertIdentityGone()
        # and nothing else next to them is touched
        self.assertTrue((self.parent / 'state' / 'state.json').exists())
        self.assertTrue((self.parent / 'drill-secrets' / 'pgbackrest-repo1-cipher-pass').exists())

    def test_givenAnotherUnlockHoldsTheLock_whenUnlocked_thenRefusedBeforeReadingAndItsFilesAreKept(self):
        # Given an unlock in progress: its lock held and its identity directory present
        live_identity, _ = self.leftovers()
        lock = open(self.parent / 'unlock.lock', 'a')
        self.addCleanup(lock.close)
        fcntl.flock(lock, fcntl.LOCK_EX)

        # When
        result = self.unlock()

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('another unlock.sh is running on this host', result.stderr)
        self.assertTrue((live_identity / 'age.key').exists(), 'the running unlock lost its identity file')
        self.assertIsNone(self.sops())
        self.assertEqual(1, len(self.calls('check-secret-storage.py')))
        self.assertEqual([], self.calls('deploy.sh'))

    def test_givenUnlock_whenDeployRuns_thenTheUnlockLockIsReleasedAndTheDeploymentLockHandedToDeploy(self):
        # Given
        # When
        result = self.unlock()

        # Then: deploy.sh runs under the deployment lock that unlock.sh took before its render, on fd 9
        self.assertEqual(0, result.returncode, result.stderr)
        deploy = self.calls('deploy.sh')[0]
        self.assertIs(True, deploy['unlock_lock_free'])
        self.assertEqual((False, True), (deploy['deploy_lock_free'], deploy['deploy_lock_on_fd_9']))
        self.assertEqual(0o600, mode(self.parent / 'unlock.lock'))
        # and the overdue jobs run without it: a deployment may start while a backup runs for hours
        self.assertIs(True, self.calls('host-state.py')[0]['deploy_lock_free'])


class UnlockDetachedTest(UnlockFixture):

    # ==================== THE DEPLOYMENT DETACHED FROM THE SSH SESSION (maintainer comment 5) ====================

    def setUp(self):
        super().setUp()
        self.systemd_dir.mkdir()
        for name, text in (('systemd-run', FAKE_SYSTEMD_RUN), ('systemctl', FAKE_SYSTEMCTL),
                           ('journalctl', FAKE_JOURNALCTL)):
            (self.fake_bin / name).write_text(text)
            (self.fake_bin / name).chmod(0o755)

    def units(self):
        log = self.systemd_dir / 'systemd-run.jsonl'
        return [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []

    def test_givenSystemd_whenUnlocked_thenDeployAndTheOverdueJobsRunInTheTransientUnit(self):
        for arguments, phase in (((), []), (('--recreate-postgres', '--defer-overdue'),
                                            ['--defer-overdue', '--recreate-postgres'])):
            with self.subTest(arguments=arguments):
                # Given
                (self.logs / 'calls.jsonl').unlink(missing_ok=True)
                (self.systemd_dir / 'systemd-run.jsonl').unlink(missing_ok=True)

                # When
                result = self.unlock(*arguments)

                # Then: started after the identity was deleted, with the environment file and no core dumps
                self.assertEqual(0, result.returncode, result.stderr)
                unit, = self.units()
                self.assertEqual('hookrelay-unlock-deploy.service', unit['unit'])
                self.assertEqual([str(self.repo / 'deploy' / 'bin' / 'unlock-deploy.sh'), *phase], unit['command'])
                self.assertEqual({'HOOKRELAY_ENV_FILE': str(self.env_file)}, unit['setenv'])
                self.assertEqual(['UMask=0077', 'LimitCORE=0'], unit['properties'])
                deploy, = self.calls('deploy.sh')
                self.assertEqual([], deploy['identity_dirs'])
                self.assertEqual([arg for arg in arguments if arg != '--defer-overdue'], deploy['arguments'])
                self.assertEqual(str(self.env_file), deploy['environment']['HOOKRELAY_ENV_FILE'])
                # deploy.sh holds the lock itself (the unit inherits no descriptor)
                self.assertEqual((False, False), (deploy['deploy_lock_free'], deploy['deploy_lock_on_fd_9']))
                self.assertEqual([] if arguments else [['run-overdue']],
                                 [call['arguments'] for call in self.calls('host-state.py')])
                self.assertIn('unlock: unlocked', result.stdout)
                self.assertIdentityGone()
                self.assertIdentityNeverExposed(result.stdout, result.stderr)

    def test_givenSystemd_whenTheSessionHangsUpDuringTheDeploy_thenTheDeploymentAndTheJobsComplete(self):
        # Given an unlock whose deploy.sh runs for a while
        (self.logs / 'deploy.sh.block').touch()
        process = subprocess.Popen(['bash', str(self.repo / 'deploy' / 'bin' / 'unlock.sh'), '--store',
                                    str(self.store)], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                   stderr=subprocess.PIPE, text=True, env=self.environment(),
                                   start_new_session=True)
        process.stdin.write(self.identity)
        process.stdin.close()
        deadline = time.monotonic() + 60
        while not (self.logs / 'deploy.sh.started').exists() and time.monotonic() < deadline:
            time.sleep(0.05)
        self.assertTrue((self.logs / 'deploy.sh.started').exists(), 'deploy.sh never started')

        # When the SSH session ends (its whole process group gets SIGHUP)
        os.killpg(process.pid, signal.SIGHUP)
        process.wait(timeout=60)
        process.stdout.close()
        process.stderr.close()
        (self.logs / 'deploy.sh.release').touch()

        # Then the unlock is gone, but its deployment and the overdue jobs run to the end
        self.assertNotEqual(0, process.returncode)
        deadline = time.monotonic() + 60
        status = self.systemd_dir / 'hookrelay-unlock-deploy.service.status'
        while not status.exists() and time.monotonic() < deadline:
            time.sleep(0.05)
        self.assertEqual('0', status.read_text())
        self.assertEqual([['run-overdue']], [call['arguments'] for call in self.calls('host-state.py')])
        self.assertIdentityGone()

    def test_givenSystemd_whenAnOverdueJobOrDeployFails_thenTheUnitsStatusIsTheUnlocksResult(self):
        for name, status, expected, text in (('host-state.py', 1, 3, 'an overdue job did not succeed'),
                                             ('deploy.sh', 1, 1, 'deploy.sh failed (above)')):
            with self.subTest(failing=name):
                # Given
                for path in self.logs.glob('*.status'):
                    path.unlink()
                (self.logs / 'calls.jsonl').unlink(missing_ok=True)
                self.fail_with(name, status)

                # When
                result = self.unlock()

                # Then
                self.assertEqual(expected, result.returncode, result.stdout + result.stderr)
                self.assertIn(text, result.stderr)
                self.assertFalse((self.systemd_dir / 'hookrelay-unlock-deploy.service.status').exists(),
                                 'the failed unit was not reset')

    def test_givenTheUnitOfAnEarlierUnlockStillRuns_whenUnlocked_thenNoSecondDeploymentStarts(self):
        # Given (a deployment detached from an earlier, dropped session)
        (self.systemd_dir / 'hookrelay-unlock-deploy.service.log').write_text('')
        before = {path.name: path.read_text() for path in self.secrets.iterdir() if path.is_file()} if self.secrets.exists() else {}

        # When
        result = self.unlock()

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('the deployment of an earlier unlock is still running', result.stderr)
        self.assertIsNone(self.sops(), 'the unlock decrypted the store while the earlier unit ran')
        after = {path.name: path.read_text() for path in self.secrets.iterdir() if path.is_file()} if self.secrets.exists() else {}
        self.assertEqual(before, after)
        self.assertEqual([], self.units())
        self.assertIdentityGone()

    def test_givenSystemdUnlockDeploying_whenASecondUnlockRuns_thenRefusedWithoutDecryptingOrStartingSecondUnit(self):
        # Given unlock A holding its deployment inside the transient systemd unit
        (self.logs / 'deploy.sh.block').touch()
        first = subprocess.Popen(['bash', str(self.repo / 'deploy' / 'bin' / 'unlock.sh'), '--store',
                                  str(self.store)], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                 stderr=subprocess.PIPE, text=True, env=self.environment())
        first.stdin.write(self.identity)
        first.stdin.close()
        first.stdin = None
        deadline = time.monotonic() + 60
        while not (self.logs / 'deploy.sh.started').exists() and time.monotonic() < deadline:
            time.sleep(0.05)
        self.assertTrue((self.logs / 'deploy.sh.started').exists(), 'the first deploy.sh never started')
        rendered = {path.name: path.read_text() for path in self.secrets.iterdir() if path.is_file()}
        (self.logs / 'sops.json').unlink()
        (self.logs / 'store.json').write_text(json.dumps(store_values()))

        # When unlock B runs while unlock A's transient unit is deploying
        (self.logs / 'deploy.sh.block').unlink()
        second = self.unlock()
        (self.logs / 'deploy.sh.release').touch()
        _, first_stderr = first.communicate(timeout=120)

        # Then B is refused before decrypting or rendering secrets, and only one unit ran
        self.assertEqual(1, second.returncode)
        self.assertIsNone(self.sops(), 'the second unlock decrypted the store during detached deploy')
        self.assertEqual(rendered, {path.name: path.read_text() for path in self.secrets.iterdir() if path.is_file()})
        self.assertEqual(1, len(self.units()))
        self.assertEqual(0, first.returncode, first_stderr)
        self.assertIdentityGone()


class UnlockConcurrencyTest(UnlockFixture):

    # ==================== RENDER AND DEPLOYMENT NEVER OVERLAP (PR #51 review, comment 3) ====================

    def test_givenRunningDeployment_whenUnlockedOrRendered_thenRefusedBeforeReadingAndNothingReplaced(self):
        for arguments in ((), ('--render-only',), ('--recreate-backend',)):
            with self.subTest(arguments=arguments):
                # Given a deploy.sh in progress: it holds its lock
                rendered = self.unlock()
                self.assertEqual(0, rendered.returncode, rendered.stderr)
                before = {path.name: path.read_text() for path in self.secrets.iterdir() if path.is_file()}
                (self.logs / 'calls.jsonl').unlink()
                (self.logs / 'sops.json').unlink()
                (self.logs / 'store.json').write_text(json.dumps(store_values()))
                lock = open(self.deploy_lock, 'a')
                fcntl.flock(lock, fcntl.LOCK_EX)

                # When
                try:
                    result = self.unlock(*arguments)
                finally:
                    lock.close()

                # Then
                self.assertEqual(1, result.returncode)
                self.assertIn('a deployment is running', result.stderr)
                self.assertIsNone(self.sops(), 'the store was decrypted during a deployment')
                self.assertEqual(before, {path.name: path.read_text() for path in self.secrets.iterdir()
                                          if path.is_file()})
                self.assertEqual([], self.calls('deploy.sh'))
                self.assertIdentityGone()

    def test_givenUnlockDeploying_whenASecondUnlockRuns_thenTheSecondNeitherRendersNorDeploys(self):
        for arguments in ((), ('--render-only',)):
            with self.subTest(arguments=arguments):
                # Given unlock A in the middle of its deploy.sh
                (self.logs / 'calls.jsonl').unlink(missing_ok=True)
                (self.logs / 'deploy.sh.release').unlink(missing_ok=True)
                (self.logs / 'deploy.sh.started').unlink(missing_ok=True)
                (self.logs / 'deploy.sh.block').touch()
                first = subprocess.Popen(['bash', str(self.repo / 'deploy' / 'bin' / 'unlock.sh'), '--store',
                                          str(self.store)], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                         stderr=subprocess.PIPE, text=True, env=self.environment())
                first.stdin.write(self.identity)
                first.stdin.close()
                # Clear the closed stdin reference before communicate() so Python 3.12 does not flush it.
                first.stdin = None
                deadline = time.monotonic() + 60
                while not (self.logs / 'deploy.sh.started').exists() and time.monotonic() < deadline:
                    time.sleep(0.05)
                self.assertTrue((self.logs / 'deploy.sh.started').exists(), 'the first deploy.sh never started')
                rendered = {path.name: path.read_text() for path in self.secrets.iterdir() if path.is_file()}
                (self.logs / 'sops.json').unlink()
                (self.logs / 'store.json').write_text(json.dumps(store_values()))

                # When unlock B runs (another session, the same or the next store revision)
                (self.logs / 'deploy.sh.block').unlink()
                second = self.unlock(*arguments)
                (self.logs / 'deploy.sh.release').touch()
                first_stdout, first_stderr = first.communicate(timeout=120)

                # Then B is refused before it reads its identity; A's deployment kept one generation
                self.assertEqual(1, second.returncode)
                self.assertIn('a deployment is running', second.stderr)
                self.assertIsNone(self.sops(), 'the second unlock decrypted the store')
                self.assertEqual(rendered, {path.name: path.read_text() for path in self.secrets.iterdir()
                                            if path.is_file()})
                self.assertEqual(1, len(self.calls('deploy.sh')))
                self.assertEqual(0, first.returncode, first_stderr)
                self.assertIdentityGone()

    def test_givenFinishedUnlock_whenUnlockedAgain_thenTheDeploymentLockIsFreeAgain(self):
        # Given
        self.assertEqual(0, self.unlock().returncode)

        # When
        lock = open(self.deploy_lock, 'a')
        self.addCleanup(lock.close)

        # Then
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)


class UnlockFailureTest(UnlockFixture):

    # ==================== FAILURE PATHS ====================

    def test_givenSopsFailure_whenUnlocked_thenIdentityDeletedAndNothingDeployed(self):
        # Given
        (self.logs / 'sops.fail').touch()

        # When
        result = self.unlock()

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('render-secrets.sh refused or failed', result.stderr)
        self.assertIsNotNone(self.sops(), 'sops did not run')
        self.assertIdentityGone()
        self.assertEqual([], self.calls('deploy.sh'))
        self.assertFalse(self.secrets.exists())
        self.assertIdentityNeverExposed(result.stdout, result.stderr)

    def test_givenDeployFailure_whenUnlocked_thenIdentityAlreadyDeletedAndNoJobsRun(self):
        # Given
        self.fail_with('deploy.sh', 1)

        # When
        result = self.unlock()

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('deploy.sh failed', result.stderr)
        self.assertIdentityGone()
        self.assertEqual([], self.calls('host-state.py'))

    def test_givenOverdueJobFailure_whenUnlocked_thenExitThreeAndTheHostIsReportedUnlocked(self):
        # Given
        self.fail_with('host-state.py', 1)

        # When
        result = self.unlock()

        # Then
        self.assertEqual(3, result.returncode)
        self.assertIn('the host is unlocked and deployed, but an overdue job did not succeed', result.stderr)
        self.assertIdentityGone()

    def test_givenStorageRefusal_whenUnlocked_thenNothingIsReadOrRendered(self):
        # Given a secrets directory that is not on tmpfs, unencrypted swap or an identity on disk
        self.fail_with('check-secret-storage.py', 1)

        # When
        result = self.unlock()

        # Then nothing was created either: the target is checked before the private directory exists
        self.assertEqual(1, result.returncode)
        self.assertIsNone(self.sops())
        self.assertFalse(self.parent.exists())
        self.assertEqual(1, len(self.calls('check-secret-storage.py')))
        self.assertEqual([], self.calls('deploy.sh'))

    def test_givenNoIdentityOnStdin_whenUnlocked_thenRefusedWithoutEchoingTheInput(self):
        for label, text in (('empty', ''), ('a recipient instead of an identity', f'age1{"q" * 58}\n'),
                            ('a password', 'synthetic-not-an-identity-0123456789\n'),
                            ('a truncated identity', 'AGE-SECRET-KEY-1QPZRY9X8GF\n')):
            with self.subTest(label):
                # Given
                # When
                result = self.unlock(stdin=text)

                # Then
                self.assertEqual(1, result.returncode)
                self.assertIn('standard input holds no age identity', result.stderr)
                if text.strip():
                    self.assertNotIn(text.strip(), result.stdout + result.stderr)
                self.assertIsNone(self.sops())
                self.assertIdentityGone()

    def test_givenPostQuantumIdentityOnStdin_whenUnlocked_thenRefusedNamingTheCauseAndTheFixWithoutTheValue(self):
        # Given: age-keygen 1.4.0 and later create a post-quantum identity unless given -pq=false
        data = ''.join(secrets.choice(BECH32) for _ in range(58))
        key = 'AGE-SECRET-KEY-PQ-1' + data
        text = f'# created: 2026-12-09T08:00:00Z\n# public key: age1pq1{"q" * 60}\n{key}\n'

        # When
        result = self.unlock(stdin=text)

        # Then
        output = result.stdout + result.stderr
        self.assertEqual(1, result.returncode)
        self.assertIn('standard input holds a post-quantum age identity', result.stderr)
        self.assertIn('age-keygen -pq=false', result.stderr)
        self.assertNotIn('standard input holds no age identity', result.stderr)
        # no 8-character run of the key's secret data (the type prefix is named in the message)
        self.assertEqual([], [data[index:index + 8] for index in range(len(data) - 7) if data[index:index + 8] in output][:1])
        self.assertIsNone(self.sops())
        self.assertIdentityGone()
        self.assertEqual([], self.calls('deploy.sh'))

    def test_givenOversizedInput_whenUnlocked_thenRefused(self):
        # Given an identity followed by more than 16 KiB
        # When
        result = self.unlock(stdin=self.identity + '#' * 20000 + '\n')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('longer than an age identity file', result.stderr)
        self.assertIdentityGone()

    def test_givenTerminalOnStdin_whenUnlocked_thenRefusedBeforeReading(self):
        # Given a pseudo-terminal as standard input
        controller, terminal = pty.openpty()
        self.addCleanup(os.close, controller)

        # When
        try:
            result = subprocess.run(['bash', str(self.repo / 'deploy' / 'bin' / 'unlock.sh'), '--store',
                                     str(self.store)], stdin=terminal, capture_output=True, text=True,
                                    timeout=60, check=False, env=self.environment())
        finally:
            os.close(terminal)

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('refusing to read it from a terminal', result.stderr)
        self.assertFalse(self.parent.exists())

    def test_givenEnvironmentFileWritableByOthers_whenUnlocked_thenRefused(self):
        # Given
        self.env_file.chmod(0o666)

        # When
        result = self.unlock()

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('writable by group or others', result.stderr)
        self.assertIsNone(self.sops())

    def test_givenSessionHangsUpDuringTheRender_whenUnlockEnds_thenNoIdentityOrDecryptedStoreIsLeft(self):
        for name, number in (('SIGHUP', signal.SIGHUP), ('SIGTERM', signal.SIGTERM), ('SIGINT', signal.SIGINT)):
            with self.subTest(signal=name):
                # Given sops blocked in the middle of the render
                (self.logs / 'sops.sleep').touch()
                (self.logs / 'sops.started').unlink(missing_ok=True)
                process = subprocess.Popen(['bash', str(self.repo / 'deploy' / 'bin' / 'unlock.sh'), '--store',
                                            str(self.store)], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                           stderr=subprocess.PIPE, text=True, env=self.environment(),
                                           start_new_session=True)
                process.stdin.write(self.identity)
                process.stdin.close()
                deadline = time.monotonic() + 30
                while not (self.logs / 'sops.started').exists() and time.monotonic() < deadline:
                    time.sleep(0.1)
                self.assertTrue((self.logs / 'sops.started').exists(), 'sops never started')

                # When the SSH session ends (the whole process group gets the signal)
                os.killpg(process.pid, number)
                process.wait(timeout=60)
                process.stdout.close()
                process.stderr.close()

                # Then
                self.assertNotEqual(0, process.returncode)
                self.assertIdentityGone()
                self.assertEqual([], self.calls('deploy.sh'))
                if BASH_MAJOR >= 4:
                    # render-secrets.sh's own EXIT trap removes its decrypted work directory. Bash 4 and
                    # later (the host's 5.2) run it when a signal ends the shell; macOS's bash 3.2 does
                    # not reliably, which is not a platform the script runs on.
                    self.assertEqual([], sorted(str(path) for path in self.parent.glob('.render-secrets.*')))


class UnlockUsageTest(UnlockFixture):

    # ==================== USAGE ====================

    def test_givenConflictingOrUnknownOptions_whenUnlocked_thenUsageErrorBeforeReading(self):
        for arguments in (['--render-only', '--recreate-backend'], ['--recreate-backend', '--recreate-postgres'],
                          ['--recreate-backend', '--render-only'], ['--deploy'], ['--store'],
                          ['--render-only', '--defer-overdue'], ['--defer-overdue', '--render-only'],
                          ['--defer-overdue', '--defer-overdue']):
            with self.subTest(arguments=arguments):
                # Given
                # When
                result = subprocess.run(['bash', str(self.repo / 'deploy' / 'bin' / 'unlock.sh'), *arguments],
                                        input=self.identity, text=True, capture_output=True, timeout=60,
                                        check=False, env=self.environment())

                # Then
                self.assertEqual(2, result.returncode, result.stderr)
                self.assertIn('usage: unlock.sh', result.stderr)
                self.assertFalse(self.parent.exists())

    def test_givenScript_whenRead_thenStrictModeNoTracingAndNoCoreDumps(self):
        # Given
        text = (BIN / 'unlock.sh').read_text(encoding='utf-8')

        # When
        lines = text.splitlines()

        # Then
        for line in ('set -euo pipefail', 'set +o xtrace', 'umask 077', 'ulimit -c 0', 'trap cleanup EXIT'):
            self.assertIn(line, lines)
        # the cleanup ignores further signals before it deletes: a signal trap's exit would end it first
        cleanup = text[text.index('cleanup() {'):text.index('\n}\n', text.index('cleanup() {'))].splitlines()
        commands = [line.strip() for line in cleanup[1:] if line.strip() and not line.strip().startswith('#')]
        self.assertEqual("trap '' HUP INT TERM", commands[0])
        self.assertTrue(os.access(BIN / 'unlock.sh', os.X_OK), 'unlock.sh is not executable')


if __name__ == '__main__':
    unittest.main()
