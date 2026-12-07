"""Tests of deploy/bin/deploy.sh's host and Keycloak checks (PR #48 review, comments 4, 13 and 25).

deploy.sh defines its functions and stops when it is sourced (`source deploy/bin/deploy.sh`), so
each test runs one check function in bash against fakes first on PATH: `nft` prints a canned table
listing, `systemctl` reports the unit active, and `docker` plays `docker compose ps` and `exec` of a
running Keycloak from files next to it (compose() scrubs the environment, so the fake cannot read
variables). No test needs root, Docker or a kernel firewall.
"""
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

if __name__ == '__main__':
    unittest.main()
