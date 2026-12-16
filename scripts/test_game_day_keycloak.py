"""Tests of scripts/game-day/gd-keycloak.py: the temporary Keycloak administrator of P11 (item 3,
amended 2026-12-16, accepted by the maintainer) with its password file-captured. On the host the
password is read from standard input, exported for one bootstrap-admin or kcadm.sh command only
(--password:env, KC_CLI_PASSWORD) and unset right after.

GdKeycloakTest runs the real remote scripts with fake ssh, sudo, uname and docker shims (bash on
the test machine). GdKeycloakLiveTest runs them against the pinned Keycloak 26.8.2 image in a local
container (no network) when HOOKRELAY_GD_KEYCLOAK_LIVE=1 and Docker are available; the remote
scripts run inside that container, whose docker shim turns `docker compose ... exec` into a local
command, so kcadm.sh and kc.sh are the real ones. Every value is a synthetic sentinel."""
import hashlib
import json
import os
import shutil
import subprocess
import sys
import unittest
import uuid
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent / 'fixtures' / 'game-day'))
import case  # noqa: E402

fakes = case.fakes
KEYCLOAK_IMAGE = 'quay.io/keycloak/keycloak:26.8.2@sha256:b12c63c23040beff917078db3d32acfefae21383dc96362cd4b47dd7a9e3ec43'


class GdKeycloakTest(case.GameDayCase):

    def setUp(self):
        super().setUp()
        self.init_values()
        self.bin, self.fake_env = fakes.fake_bin(self.tmp / 'fake')

    def with_password(self):
        password = self.put('kc-admin-password', case.token(43))
        self.fake_env['FAKE_KC_PASSWORD_SHA256'] = hashlib.sha256(password.encode()).hexdigest()
        return password

    def docker_calls(self):
        return [call for call in fakes.calls(self.fake_env) if call['tool'] == 'docker']

    def assertNotAnArgument(self, value):
        for call in fakes.calls(self.fake_env):
            self.assertFalse(value in ' '.join(call['argv']), f'a value is an argument of {call["tool"]}')

    # ==================== CREATE ====================

    def test_givenNoAdministrator_whenCreateAdmin_thenPasswordFileAndPasswordEnvByNameOnly(self):
        # When
        result = self.run_script('gd-keycloak.py', 'create-admin', env=self.fake_env)
        password = self.remember('kc-admin-password', self.read(self.values / 'kc-admin-password'))

        # Then
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertQuiet(result)
        self.assertPrivateFile(self.values / 'kc-admin-password')
        self.assertGreaterEqual(len(password), 40)
        self.assertNotAnArgument(password)
        [ssh] = [call for call in fakes.calls(self.fake_env) if call['tool'] == 'ssh']
        self.assertTrue(ssh['stdin'] == password + '\n', 'the password travels on standard input')
        digest = hashlib.sha256(password.encode()).hexdigest()
        run = [call for call in self.docker_calls() if 'bootstrap-admin' in call['argv']]
        self.assertEqual(len(run), 1)
        argv = run[0]['argv']
        self.assertEqual(argv[argv.index('--password:env') + 1], 'HR_GD_TMP_ADMIN_PASSWORD')
        self.assertIn('-e', argv)
        self.assertEqual(run[0]['env'].get('HR_GD_TMP_ADMIN_PASSWORD'), digest)
        later = self.docker_calls()[self.docker_calls().index(run[0]) + 1:]
        self.assertTrue(later and all('HR_GD_TMP_ADMIN_PASSWORD' not in call['env'] for call in later), 'unset right after')
        self.assertIn('tmp-admin created; Keycloak healthy', result.stdout)
        self.assertRegex(self.read(self.root / 'values.log'), r'Z generated kc-admin-password\n')

    def test_givenPasswordFileExists_whenCreateAdmin_thenRefused(self):
        # Given
        self.with_password()

        # When
        result = self.run_script('gd-keycloak.py', 'create-admin', env=self.fake_env)

        # Then
        self.assertEqual(result.returncode, 1)
        self.assertIn('kc-admin-password exists', result.stderr)
        self.assertEqual(fakes.calls(self.fake_env), [])

    # ==================== KCADM ====================

    def test_givenPassword_whenKcadm_thenSignInByEnvironmentNameAndOutputRedacted(self):
        # Given
        password = self.with_password()
        member = self.put('gd-member-address', f'gd-member-{case.token(6).lower()}@mailbox.example.invalid')
        listing = json.dumps([{'username': 'gd-member', 'email': member}])

        # When
        result = self.run_script('gd-keycloak.py', 'kcadm', '--', 'get', 'users', '-r', 'hookrelay', '-q', 'username=gd-',
                                 env=dict(self.fake_env, FAKE_KCADM_OUTPUT=listing))

        # Then
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('[redacted:gd-member-address]', result.stdout)
        self.assertNotAnArgument(password)
        docker = self.docker_calls()
        sign_in = [call for call in docker if 'credentials' in call['argv']]
        self.assertEqual(len(sign_in), 1)
        self.assertEqual(sign_in[0]['env'].get('KC_CLI_PASSWORD'), hashlib.sha256(password.encode()).hexdigest())
        self.assertIn('KC_CLI_PASSWORD', sign_in[0]['argv'])
        others = [call for call in docker if call is not sign_in[0]]
        self.assertTrue(others and all('KC_CLI_PASSWORD' not in call['env'] for call in others), 'exported for one command')
        command = [call for call in docker if 'get' in call['argv'] and 'username=gd-' in call['argv']]
        self.assertEqual(len(command), 1)
        self.assertEqual(command[0]['argv'][-2:], ['--config', '/tmp/kcadm.config'])
        self.assertTrue(any(call['argv'][-3:] == ['rm', '-f', '/tmp/kcadm.config'] for call in docker), 'config removed')

    def test_givenWrongPassword_whenKcadm_thenSignInFailsAndCommandNotRun(self):
        # Given
        self.with_password()
        self.fake_env['FAKE_KC_PASSWORD_SHA256'] = 'other'

        # When
        result = self.run_script('gd-keycloak.py', 'kcadm', '--', 'get', 'users', '-r', 'master', env=self.fake_env)

        # Then
        self.assertEqual(result.returncode, 1)
        self.assertIn('sign-in as tmp-admin failed', result.stderr)
        self.assertFalse(any('get' in call['argv'] for call in self.docker_calls()))

    def test_givenPasswordOption_whenKcadm_thenRefusedBeforeSsh(self):
        # Given
        self.with_password()

        for arguments in (['set-password', '-r', 'hookrelay', '--username', 'x'], ['config', 'credentials', '--password', 'p'],
                          ['update', 'users/x', '-s', 'credentials=[]'], ['create', 'users', '--new-password=p'],
                          ['get', 'clients', '-r', 'hookrelay'], ['get', 'clients/0a0a0a0a-0000-4000-8000-000000000001', '-r', 'hookrelay'],
                          ['get', 'clients/x/installation/providers/keycloak-oidc-keycloak-json'], ['get', 'realms/hookrelay'],
                          ['get', 'users', '-r', 'hookrelay', '--fields', 'id,credentials'], ['get', 'users', '-r', 'other'],
                          ['update', 'users/11111111-2222-3333-4444-555555555555', '-r', 'hookrelay', '-s', 'enabled=false'],
                          ['delete', 'users/11111111-2222-3333-4444-555555555555', '-r', 'hookrelay'],
                          ['delete', 'users/11111111-2222-3333-4444-555555555555', '-r', 'master']):
            with self.subTest(arguments=arguments[0]):
                # When
                result = self.run_script('gd-keycloak.py', 'kcadm', '--', *arguments, env=self.fake_env)

                # Then
                self.assertEqual(result.returncode, 2)
                self.assertEqual(fakes.calls(self.fake_env), [])

    def test_givenRunbookForms_whenKcadm_thenAllowed(self):
        # Given
        self.with_password()
        user = '11111111-2222-3333-4444-555555555555'

        for arguments in (['get', 'users', '-r', 'master', '-q', 'username=tmp-admin', '-q', 'exact=true', '--fields', 'id',
                           '--format', 'csv', '--noquotes'],
                          ['get', 'users', '-r', 'hookrelay', '-q', 'username=gd-'],
                          ['get', 'users', '-r', 'hookrelay', '-q', 'email=gd-owner@mailbox.example.invalid', '-q', 'exact=true',
                           '--fields', 'id,username,email,emailVerified,requiredActions'],
                          ['update', f'users/{user}', '-r', 'hookrelay', '-s', 'emailVerified=true', '-s', 'requiredActions=[]']):
            with self.subTest(arguments=' '.join(arguments[:2])):
                # When
                result = self.run_script('gd-keycloak.py', 'kcadm', '--', *arguments, env=self.fake_env)

                # Then
                self.assertEqual(result.returncode, 0, result.stderr)

    def test_givenShellMetacharacters_whenKcadm_thenPassedAsOneArgument(self):
        # Given
        self.with_password()

        # When
        result = self.run_script('gd-keycloak.py', 'kcadm', '--', 'get', 'users', '-r', 'hookrelay', '-q', 'username=a;touch /tmp/x$(id)',
                                 env=self.fake_env)

        # Then
        self.assertEqual(result.returncode, 0, result.stderr)
        [command] = [call for call in self.docker_calls() if 'get' in call['argv']]
        self.assertIn('username=a;touch /tmp/x$(id)', command['argv'])

    def test_givenNoPasswordFile_whenKcadm_thenNamesTheFile(self):
        # When
        result = self.run_script('gd-keycloak.py', 'kcadm', '--', 'get', 'users', '-r', 'master', env=self.fake_env)

        # Then
        self.assertEqual(result.returncode, 2)
        self.assertIn('value kc-admin-password is missing', result.stderr)

    # ==================== CONFIGURE-REALM ====================

    def test_givenPassword_whenConfigureRealm_thenPasswordOnStandardInput(self):
        # Given
        password = self.with_password()

        # When
        result = self.run_script('gd-keycloak.py', 'configure-realm', env=self.fake_env)

        # Then
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('hookrelay-dashboard: client secret set', result.stdout)
        self.assertNotAnArgument(password)

    # ==================== DELETE ====================

    def test_givenAdministrator_whenDeleteAdmin_thenDeletedCountZeroAndPasswordFileGone(self):
        # Given
        self.with_password()

        # When
        result = self.run_script('gd-keycloak.py', 'delete-admin', env=self.fake_env)

        # Then
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('tmp-admin users in the master realm: 0', result.stdout)
        self.assertFalse((self.values / 'kc-admin-password').exists())
        docker = self.docker_calls()
        self.assertTrue(any(call['argv'][-5:-3] == ['delete', 'users/11111111-2222-3333-4444-555555555555'] for call in docker)
                        or any('users/11111111-2222-3333-4444-555555555555' in call['argv'] for call in docker))
        count = [call for call in docker if any('SELECT count(*)' in arg for arg in call['argv'])]
        self.assertEqual(len(count), 1)
        self.assertTrue(any(arg.endswith('/deploy/compose.alert-private.yml') for arg in count[0]['argv']))

    def test_givenAdministratorRemains_whenDeleteAdmin_thenFailsAndKeepsPasswordFile(self):
        # Given
        self.with_password()

        # When
        result = self.run_script('gd-keycloak.py', 'delete-admin', env=dict(self.fake_env, FAKE_TMP_ADMIN_COUNT='1'))

        # Then
        self.assertEqual(result.returncode, 1)
        self.assertIn('tmp-admin users in the master realm: 1', result.stdout)
        self.assertTrue((self.values / 'kc-admin-password').exists())


@unittest.skipUnless(os.environ.get('HOOKRELAY_GD_KEYCLOAK_LIVE') == '1' and shutil.which('docker'),
                     'set HOOKRELAY_GD_KEYCLOAK_LIVE=1 with Docker to run against the pinned Keycloak 26.8.2 image')
class GdKeycloakLiveTest(case.GameDayCase):
    """The remote scripts against the real kc.sh and kcadm.sh 26.8.2 in a local container."""

    SHIM_DOCKER = r'''#!/bin/bash
# docker compose ... exec -T [-e NAME] keycloak CMD...  -> CMD here (inside the Keycloak container)
# docker compose ... run --rm --no-deps -T -e NAME keycloak ARGS -> /opt/keycloak/bin/kc.sh ARGS (dev-file database)
# docker compose ... stop|start keycloak -> stop or start the local server; ps -q / inspect -> healthy
printf '%s\0' "$@" >> /gd/argv.log; printf '\n' >> /gd/argv.log
args=("$@"); i=0
[ "${args[0]}" = inspect ] && { echo healthy; exit 0; }
while [ $i -lt ${#args[@]} ]; do case ${args[$i]} in exec|run|stop|start|ps) break;; esac; i=$((i+1)); done
verb=${args[$i]}; rest=("${args[@]:$((i+1))}")
case $verb in
  ps) echo 0123456789ab; exit 0;;
  stop) pkill -f 'kc.sh start-dev' >/dev/null 2>&1; pkill -f quarkus >/dev/null 2>&1; sleep 3; exit 0;;
  start) (nohup /opt/keycloak/bin/kc.sh start-dev --http-port 8080 >/gd/server.log 2>&1 &);
         for _ in $(seq 1 90); do (exec 3<>/dev/tcp/127.0.0.1/8080) 2>/dev/null && exit 0; sleep 2; done; exit 1;;
esac
while :; do case ${rest[0]} in -T|--rm|--no-deps) rest=("${rest[@]:1}");; -e) rest=("${rest[@]:2}");; *) break;; esac; done
[ "${rest[0]}" = keycloak ] || { echo "shim: unexpected service" >&2; exit 2; }
rest=("${rest[@]:1}")
if [ "$verb" = run ]; then
  filtered=(); for a in "${rest[@]}"; do case $a in --config-file=*|--optimized) ;; *) filtered+=("$a");; esac; done
  exec /opt/keycloak/bin/kc.sh "${filtered[@]}" --db=dev-file
fi
case ${rest[0]} in rm) exec rm "${rest[@]:1}";; esac
exec "${rest[@]}"
'''
    SHIM_SUDO = '#!/bin/bash\n[ "$1" = -n ] && shift\nexec "$@"\n'
    SHIM_UNAME = '#!/bin/bash\n[ "$1" = -n ] && { echo hr-staging; exit 0; }\nexec /usr/bin/uname "$@"\n'

    def setUp(self):
        super().setUp()
        self.init_values()
        self.name = f'gd-kc-live-{uuid.uuid4().hex[:8]}'
        shims = self.tmp / 'shims'
        shims.mkdir()
        for name, text in (('docker', self.SHIM_DOCKER), ('sudo', self.SHIM_SUDO), ('uname', self.SHIM_UNAME)):
            (shims / name).write_text(text)
            (shims / name).chmod(0o755)
        subprocess.run(['docker', 'run', '-d', '--name', self.name, '--network', 'none', '--entrypoint', 'sleep',
                        '-v', f'{shims}:/gd/shims:ro', KEYCLOAK_IMAGE, 'infinity'], check=True, capture_output=True)
        self.addCleanup(subprocess.run, ['docker', 'rm', '-f', self.name], capture_output=True)
        subprocess.run(['docker', 'exec', '-u', 'root', self.name, 'bash', '-c', 'mkdir -p /gd /opt/hookrelay && chmod 777 /gd /opt/hookrelay'],
                       check=True, capture_output=True)
        # ssh: the remote command runs in the container, with the shims first on PATH
        fake_ssh = self.tmp / 'bin' / 'ssh'
        fake_ssh.parent.mkdir()
        fake_ssh.write_text('#!/usr/bin/env python3\nimport os, subprocess, sys\n'
                            f'sys.exit(subprocess.run(["docker", "exec", "-i", "-e", "PATH=/gd/shims:/usr/bin:/bin", {self.name!r}, '
                            '"bash", "-c", sys.argv[-1]], stdin=sys.stdin).returncode)\n')
        fake_ssh.chmod(0o755)
        self.live_env = {'PATH': f'{fake_ssh.parent}{os.pathsep}{os.environ["PATH"]}'}

    def container_argv(self):
        out = subprocess.run(['docker', 'exec', self.name, 'cat', '/gd/argv.log'], capture_output=True, check=False).stdout
        return out.decode('utf-8', 'replace')

    def test_givenPinnedKeycloak_whenCreateAdminAndKcadm_thenPasswordNeverInArgvOrOutput(self):
        # When: the administrator is created (bootstrap-admin --password:env) and signs in through KC_CLI_PASSWORD
        created = self.run_script('gd-keycloak.py', 'create-admin', env=self.live_env, timeout=600)
        password = self.remember('kc-admin-password', self.read(self.values / 'kc-admin-password'))
        self.assertQuiet(created)
        listed = self.run_script('gd-keycloak.py', 'kcadm', '--', 'get', 'users', '-r', 'master', '-q', 'username=tmp-admin',
                                 '--fields', 'username', env=self.live_env, timeout=300)

        # Then
        self.assertEqual(created.returncode, 0, created.stderr[-2000:])
        self.assertEqual(listed.returncode, 0, listed.stderr[-2000:])
        self.assertIn('"username" : "tmp-admin"', listed.stdout)
        self.assertFalse(password in self.container_argv(), 'the password is not in any argv')
        log = subprocess.run(['docker', 'exec', self.name, 'cat', '/gd/server.log'], capture_output=True).stdout.decode('utf-8', 'replace')
        self.assertFalse(password in log, 'the password is not in the server log')


if __name__ == '__main__':
    unittest.main()
