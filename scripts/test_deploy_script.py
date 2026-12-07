"""Tests of deploy/bin/deploy.sh's host and Keycloak checks (PR #48 review, comments 4, 13 and 25).

deploy.sh defines its functions and stops when it is sourced (`source deploy/bin/deploy.sh`), so
each test runs one check function in bash against fakes first on PATH: `nft` prints a canned table
listing, `systemctl` reports the unit active, and `docker` plays `docker compose ps` and `exec` of a
running Keycloak from files next to it (compose() scrubs the environment, so the fake cannot read
variables). No test needs root, Docker or a kernel firewall.
"""
import fcntl
import hashlib
import os
import secrets
import subprocess
import tempfile
import unittest
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
DEPLOY_SCRIPT = REPOSITORY / 'deploy' / 'bin' / 'deploy.sh'
POLICY = REPOSITORY / 'deploy' / 'egress' / 'hookrelay-egress.nft'
TRIVY_IGNORE = REPOSITORY / 'deploy' / 'keycloak' / 'trivyignore.yaml'

FAKE_NFT = """#!/usr/bin/env bash
listing=$(dirname "$0")/state/nft-listing
if [ "$*" = "list table inet hookrelay_egress" ] && [ -f "$listing" ]; then cat "$listing"; exit 0; fi
echo "Error: No such file or directory" >&2
exit 1
"""
FAKE_SYSTEMCTL = """#!/usr/bin/env bash
[ "$1" = is-active ] && exit 0
exit 1
"""
# docker compose ... ps --status running --quiet keycloak: an id when state/keycloak-running exists;
# docker compose ... exec -T keycloak cat /run/secrets/keycloak.conf: the mounted file the running
# Keycloak started with (state/mounted-keycloak.conf), or a failure when it is absent.
FAKE_DOCKER = """#!/usr/bin/env bash
state=$(dirname "$0")/state
case " $* " in
*" ps --status running --quiet keycloak "*) [ -f "$state/keycloak-running" ] && echo 0123456789ab; exit 0 ;;
*" exec -T keycloak cat /run/secrets/keycloak.conf "*)
  [ -f "$state/mounted-keycloak.conf" ] || { echo "service keycloak is not running" >&2; exit 1; }
  cat "$state/mounted-keycloak.conf" ;;
*) echo "fake docker: unexpected $*" >&2; exit 99 ;;
esac
"""
# flock(1) of util-linux, `flock -n FD`, emulated with Python (macOS has no flock command).
FAKE_FLOCK = """#!/usr/bin/env python3
import fcntl, sys
assert sys.argv[1] == '-n', sys.argv
try:
    fcntl.flock(int(sys.argv[2]), fcntl.LOCK_EX | fcntl.LOCK_NB)
except BlockingIOError:
    sys.exit(1)
"""
LISTING = 'table inet hookrelay_egress {{\n{comment}\tchain forward {{\n\t}}\n}}\n'


def keycloak_conf():
    return 'db-password=' + secrets.token_hex(24)


class DeployScriptTest(unittest.TestCase):

    def setUp(self):
        self.work = Path(tempfile.mkdtemp(prefix='deploy-script-test-'))
        self.bin = self.work / 'bin'
        self.state = self.bin / 'state'
        self.state.mkdir(parents=True)
        for name, text in (('nft', FAKE_NFT), ('systemctl', FAKE_SYSTEMCTL), ('docker', FAKE_DOCKER)):
            (self.bin / name).write_text(text)
            (self.bin / name).chmod(0o755)
        self.secrets_dir = self.work / 'secrets'
        self.secrets_dir.mkdir()
        self.env_file = self.work / 'env'
        self.settings(KEYCLOAK_SMTP_ENABLED='false')

    def tearDown(self):
        subprocess.run(['rm', '-rf', str(self.work)], check=True)

    def settings(self, **values):
        lines = {'HOOKRELAY_SECRETS_DIR': str(self.secrets_dir), **values}
        self.env_file.write_text(''.join(f'{key}={value}\n' for key, value in lines.items()))

    def run_function(self, function, *assignments):
        """Sources deploy.sh, sets env_file and the given NAME=VALUE globals, then runs function."""
        script = ('set -euo pipefail; deploy=$1; settings=$2; shift 2; assignments=("$@"); set --; '
                  'source "$deploy"; env_file=$settings; image=example; '
                  'for assignment in ${assignments[@]+"${assignments[@]}"}; do eval "$assignment"; done; ' + function)
        environment = dict(os.environ, PATH=f'{self.bin}:{os.environ["PATH"]}')
        environment.pop('HOOKRELAY_IMAGE', None)
        return subprocess.run(['bash', '-c', script, 'test', str(DEPLOY_SCRIPT), str(self.env_file), *assignments],
                              capture_output=True, text=True, timeout=60, env=environment, check=False)

    # ==================== SOURCING ====================

    def test_givenDeployScriptSourced_whenLoaded_thenOnlyFunctionsAreDefinedAndNothingRuns(self):
        # When: not root, no lock directory and no environment file: the main flow would fail at once
        result = self.run_function('declare -F check_host_policy check_smtp_premises check_keycloak_password_rotation')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['check_host_policy', 'check_smtp_premises', 'check_keycloak_password_rotation'],
                         result.stdout.split())

    # ==================== HOST POLICY VERSION (comment 4) ====================

    def test_givenLoadedPolicyIsTheCheckoutsFile_whenHostPolicyChecked_thenAccepted(self):
        # Given
        digest = hashlib.sha256(POLICY.read_bytes()).hexdigest()
        (self.state / 'nft-listing').write_text(
            LISTING.format(comment=f'\tcomment "hookrelay-egress-policy sha256:{digest}"\n'))

        # When
        result = self.run_function('check_host_policy')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenLoadedPolicyPredatesTheCheckout_whenHostPolicyChecked_thenDeployRefused(self):
        cases = {'pre-A.1 policy without a marker': '',
                 'older policy': '\tcomment "hookrelay-egress-policy sha256:' + 'c' * 64 + '"\n'}
        for label, comment in cases.items():
            with self.subTest(label):
                # Given
                (self.state / 'nft-listing').write_text(LISTING.format(comment=comment))

                # When
                result = self.run_function('check_host_policy')

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn('systemctl reload hookrelay-egress', result.stderr)
                self.assertIn('deploy: ', result.stderr)

    def test_givenNoLoadedPolicy_whenHostPolicyChecked_thenDeployRefused(self):
        # When
        result = self.run_function('check_host_policy')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('the host firewall is not loaded', result.stderr)

    # ==================== SMTP AND THE TRIVY EXCEPTION (comment 25) ====================

    def test_givenSmtpEnabledWhileTheNoEgressExceptionExists_whenChecked_thenRefusedNamingTheEntry(self):
        # Given
        self.assertIn('Re-review before SMTP is enabled', TRIVY_IGNORE.read_text(encoding='utf-8'))
        self.settings(KEYCLOAK_SMTP_ENABLED='true')

        # When
        result = self.run_function('check_smtp_premises')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('CVE-2026-91403', result.stderr)
        self.assertIn('deploy/keycloak/trivyignore.yaml', result.stderr)
        self.assertIn('re-review', result.stderr)

    def test_givenSmtpDisabled_whenChecked_thenTheExceptionDoesNotMatter(self):
        # When
        result = self.run_function('check_smtp_premises')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenSmtpEnabledAfterTheExceptionWasReReviewed_whenChecked_thenAccepted(self):
        # Given: a checkout whose exception no longer rests on "SMTP is off"
        deploy_copy = self.work / 'deploy'
        (deploy_copy / 'keycloak').mkdir(parents=True)
        (deploy_copy / 'keycloak' / 'trivyignore.yaml').write_text(
            TRIVY_IGNORE.read_text(encoding='utf-8').replace(' Re-review before SMTP is enabled.', '')
            + '  # A comment that quotes "Re-review before SMTP is enabled" is no statement.\n')
        self.settings(KEYCLOAK_SMTP_ENABLED='true')

        # When
        result = self.run_function('check_smtp_premises', f'deploy_dir={deploy_copy}')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    # ==================== KEYCLOAK DATABASE PASSWORD ROTATION (comment 13) ====================

    def running_keycloak(self, mounted, current):
        (self.state / 'keycloak-running').write_text('')
        if mounted is not None:
            (self.state / 'mounted-keycloak.conf').write_text(mounted)
        (self.secrets_dir / 'keycloak.conf').write_text(current)

    def test_givenRotatedPasswordWithRunningKeycloak_whenDeployedWithoutRecreate_thenRefusedBeforeAnyChange(self):
        # Given
        self.running_keycloak(keycloak_conf(), keycloak_conf())

        # When
        result = self.run_function('check_keycloak_password_rotation')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('--recreate-keycloak', result.stderr)
        self.assertNotIn('db-password=', result.stdout + result.stderr)

    def test_givenRotatedPassword_whenDeployedWithRecreateKeycloak_thenAccepted(self):
        # Given
        self.running_keycloak(keycloak_conf(), keycloak_conf())

        # When
        result = self.run_function('check_keycloak_password_rotation', 'recreate_keycloak=true')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('--recreate-keycloak', result.stdout)

    def test_givenUnchangedPasswordWithRunningKeycloak_whenChecked_thenAccepted(self):
        # Given: render-secrets.sh replaced the file with the same content
        conf = keycloak_conf()
        self.running_keycloak(conf, conf)

        # When
        result = self.run_function('check_keycloak_password_rotation')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('', result.stdout)

    def test_givenNoRunningKeycloak_whenChecked_thenAcceptedBecauseItStartsWithTheNewFile(self):
        # Given
        (self.secrets_dir / 'keycloak.conf').write_text(keycloak_conf())

        # When
        result = self.run_function('check_keycloak_password_rotation')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenRunningKeycloakWhoseConfigurationCannotBeRead_whenChecked_thenRefused(self):
        # Given
        self.running_keycloak(None, keycloak_conf())

        # When
        result = self.run_function('check_keycloak_password_rotation')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('could not be read', result.stderr)


    # ==================== DUMP RECIPIENT (PR #51 review, maintainer comment 9) ====================

    def check_dump_recipient(self, recipient, timer_installed):
        units = self.work / 'systemd-system'
        units.mkdir(exist_ok=True)
        timer = units / 'hookrelay-logical-dump.timer'
        if timer_installed:
            timer.write_text('[Timer]\n')
        else:
            timer.unlink(missing_ok=True)
        self.settings(HOOKRELAY_DUMP_RECIPIENT=recipient)
        return self.run_function('check_dump_recipient', f'systemd_unit_dir={units}')

    def test_givenNoRecipientAndTheDumpTimerInstalled_whenChecked_thenDeployRefused(self):
        # Given / When: every night's dump would fail, and every unlock end with exit status 3
        result = self.check_dump_recipient('', timer_installed=True)

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('HOOKRELAY_DUMP_RECIPIENT is not set', result.stderr)

    def test_givenNoRecipientBeforeTheTimersAreInstalled_whenChecked_thenAccepted(self):
        # Given the first deployment of a new host (deploy/README.md, steps 5 and 9) / When
        result = self.check_dump_recipient('', timer_installed=False)

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenRecipient_whenChecked_thenOnlyAnAgeRecipientIsAccepted(self):
        for recipient, accepted in (('age1' + 'q' * 58, True), ('age1yubikey1' + 'q' * 60, True),
                                    ('AGE-SECRET-KEY-1' + 'Q' * 58, False), ('ssh-ed25519 AAAA', False),
                                    ('age1' + 'q' * 10, False)):
            with self.subTest(recipient=recipient[:20]):
                # Given / When
                result = self.check_dump_recipient(recipient, timer_installed=True)

                # Then
                self.assertEqual(0 if accepted else 1, result.returncode, result.stderr)
                if not accepted:
                    self.assertIn('is not an age recipient', result.stderr)
                    self.assertNotIn(recipient, result.stderr)

    # ==================== UNLOCK RECORD (PR #51 review, comment 1) ====================

    def test_givenSelectedEnvironmentFile_whenTheUnlockIsRecorded_thenHostStateGetsThatFile(self):
        # Given a fake python3 that records its arguments
        log = self.work / 'python3.log'
        (self.bin / 'python3').write_text(f'#!/bin/sh\nprintf "%s\\n" "$@" > "{log}"\n')
        (self.bin / 'python3').chmod(0o755)

        # When
        result = self.run_function('record_unlocked')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([str(DEPLOY_SCRIPT.parent / 'host-state.py'), '--env-file', str(self.env_file),
                          'mark-unlocked'], log.read_text().splitlines())

    # ==================== DEPLOYMENT LOCK (PR #51 review, comment 3) ====================

    def take_deploy_lock(self, inherit=None):
        """Runs take_deploy_lock, then reports whether another process could take the lock meanwhile;
        with inherit, an open file description of the lock that the caller already locked is fd 9."""
        (self.bin / 'flock').write_text(FAKE_FLOCK)
        (self.bin / 'flock').chmod(0o755)
        probe = ("python3 -c 'import fcntl, sys; f = open(sys.argv[1], \"a\"); "
                 "fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)' \"$deploy_lock\" 2>/dev/null "
                 "&& echo free || echo held")
        script = ('set -euo pipefail; deploy=$1; lock=$2; set --; source "$deploy"; deploy_lock=$lock; '
                  'take_deploy_lock; echo taken; ' + probe)
        environment = dict(os.environ, PATH=f'{self.bin}:{os.environ["PATH"]}')
        options = {}
        if inherit is not None:
            options = {'pass_fds': (9,)}
        return subprocess.run(['bash', '-c', script, 'test', str(DEPLOY_SCRIPT), str(self.lock_path)],
                              capture_output=True, text=True, timeout=60, env=environment, check=False, **options)

    def test_givenFreeLock_whenTaken_thenHeldUntilTheDeploymentEnds(self):
        # Given
        self.lock_path = self.work / 'hookrelay-deploy.lock'

        # When
        result = self.take_deploy_lock()

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['taken', 'held'], result.stdout.split())

    def test_givenLockHeldByAnotherDeployment_whenTaken_thenRefused(self):
        # Given
        self.lock_path = self.work / 'hookrelay-deploy.lock'
        lock = open(self.lock_path, 'a')
        self.addCleanup(lock.close)
        fcntl.flock(lock, fcntl.LOCK_EX)

        # When
        result = self.take_deploy_lock()

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('another deployment is running', result.stderr)

    def test_givenUnlockHandsItsLockOnFd9_whenTaken_thenAcceptedAndStillHeld(self):
        # Given unlock.sh's lock, taken before its render and inherited on file descriptor 9
        self.lock_path = self.work / 'hookrelay-deploy.lock'
        lock = open(self.lock_path, 'a')
        self.addCleanup(lock.close)
        fcntl.flock(lock, fcntl.LOCK_EX)
        if lock.fileno() != 9:
            os.dup2(lock.fileno(), 9)
            self.addCleanup(os.close, 9)

        # When
        result = self.take_deploy_lock(inherit=True)

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['taken', 'held'], result.stdout.split())

    def test_givenFd9OnAnotherFile_whenTaken_thenTheLockFileIsStillRequired(self):
        # Given a file descriptor 9 that is not the deployment lock, and the lock held elsewhere
        self.lock_path = self.work / 'hookrelay-deploy.lock'
        other = open(self.work / 'other.lock', 'a')
        self.addCleanup(other.close)
        fcntl.flock(other, fcntl.LOCK_EX)
        os.dup2(other.fileno(), 9)
        self.addCleanup(os.close, 9)
        lock = open(self.lock_path, 'a')
        self.addCleanup(lock.close)
        fcntl.flock(lock, fcntl.LOCK_EX)

        # When
        result = self.take_deploy_lock(inherit=True)

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('another deployment is running', result.stderr)

if __name__ == '__main__':
    unittest.main()
