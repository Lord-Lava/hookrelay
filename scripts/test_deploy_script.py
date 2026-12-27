"""Tests of deploy/bin/deploy.sh's host and Keycloak checks (PR #48 review, comments 4, 13 and 25).

deploy.sh defines its functions and stops when it is sourced (`source deploy/bin/deploy.sh`), so
each test runs one check function in bash against fakes first on PATH: `nft` prints a canned table
listing, `systemctl` reports the unit active, and `docker` plays `docker compose ps` and `exec` of a
running Keycloak from files next to it (compose() scrubs the environment, so the fake cannot read
variables) and records every call in state/docker-calls. No test needs root, Docker or a kernel
firewall.
"""
import datetime
import fcntl
import hashlib
import json
import os
import secrets
import shutil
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
# Keycloak started with (state/mounted-keycloak.conf), or a failure when it is absent;
# docker volume inspect NAME: success when state/volume-NAME exists.
# docker compose ... ps --status running --quiet alertmanager: an id when state/alertmanager-running exists;
# docker compose ... exec -T alertmanager cat /run/secrets/NAME: state/mounted-NAME, or a failure.
FAKE_DOCKER = """#!/usr/bin/env bash
state=$(dirname "$0")/state
printf '%s\\n' "$*" >>"$state/docker-calls"
case " $* " in
" volume inspect "*) [ -e "$state/volume-$3" ]; exit $? ;;
*" ps --status running --quiet keycloak "*) [ -f "$state/keycloak-running" ] && echo 0123456789ab; exit 0 ;;
*" exec -T keycloak cat /run/secrets/keycloak.conf "*)
  [ -f "$state/mounted-keycloak.conf" ] || { echo "service keycloak is not running" >&2; exit 1; }
  cat "$state/mounted-keycloak.conf" ;;
*" ps --status running --quiet alertmanager "*) [ -f "$state/alertmanager-running" ] && echo 0123456789cd; exit 0 ;;
*" exec -T alertmanager cat /run/secrets/"*)
  name=${!#}; name=${name##*/}
  [ -f "$state/mounted-$name" ] || { echo "no such file" >&2; exit 1; }
  cat "$state/mounted-$name" ;;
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
# The bech32 data alphabet (no 1, b, i or o).
BECH32_DATA = 'qpzry9x8gf2tvdw0s3jn54khce6mua7l'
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

    def ignore_file_copy(self, *statements):
        """A deploy directory whose trivyignore.yaml holds one entry per statement (CVE-2099-0001, ...)
        plus comments that quote every marker, which the check must not read as statements."""
        deploy_copy = self.work / 'deploy'
        (deploy_copy / 'keycloak').mkdir(parents=True, exist_ok=True)
        entries = ''.join(f'  - id: CVE-2099-000{number}\n    purls:\n      - pkg:rpm/redhat/example@1.0\n'
                          f'    statement: >-\n      {statement}\n    expired_at: 2099-01-01\n'
                          for number, statement in enumerate(statements, 1))
        (deploy_copy / 'keycloak' / 'trivyignore.yaml').write_text(
            '# A comment that quotes "Re-review before SMTP is enabled", "pending maintainer approval"\n'
            '# and "PROPOSED" is no statement.\nvulnerabilities:\n' + entries
            + '  # Neither is an indented comment that says pending.\n')
        return deploy_copy

    def premises(self, *statements):
        self.settings(KEYCLOAK_SMTP_ENABLED='true')
        return self.run_function('check_smtp_premises', f'deploy_dir={self.ignore_file_copy(*statements)}')

    APPROVAL = 'APPROVED by the maintainer on 2026-12-27.'

    def committed_ignore_file_copy(self, replacement):
        """A deploy directory holding the committed trivyignore.yaml with the CVE-2026-91403 approval
        sentence replaced (the sentence must be there: the committed statement is the one under test)."""
        text = TRIVY_IGNORE.read_text(encoding='utf-8')
        # Only CVE-2026-91403's entry is edited: other entries may carry an approval of the same date
        # (the glibc renewal of deps/glibc-image-refresh does).
        start = text.index('  - id: CVE-2026-91403\n')
        end = text.find('\n  - id: ', start + 1)
        end = len(text) if end == -1 else end
        entry = text[start:end]
        self.assertEqual(1, entry.count(self.APPROVAL), 'the committed CVE-2026-91403 statement carries the approval')
        deploy_copy = self.work / 'deploy-committed'
        (deploy_copy / 'keycloak').mkdir(parents=True, exist_ok=True)
        (deploy_copy / 'keycloak' / 'trivyignore.yaml').write_text(
            text[:start] + entry.replace(self.APPROVAL, replacement) + text[end:])
        return deploy_copy

    def test_givenTheCommittedReReviewApprovedByTheMaintainer_whenChecked_thenSmtpAccepted(self):
        # Given: the committed file, whose CVE-2026-91403 statement was re-reviewed for Resend and
        # approved by the maintainer on 2026-12-12 (the CCADB condition was met), and renewed with a
        # repeated CCADB check on 2026-12-27
        self.settings(KEYCLOAK_SMTP_ENABLED='true')

        # When
        result = self.run_function('check_smtp_premises')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenTheCommittedStatementWithoutItsApproval_whenChecked_thenSmtpRefusedNamingTheEntry(self):
        cases = {
            'a proposal again': 'PROPOSED 2026-12-12, pending maintainer approval.',
            'the approval withdrawn': 'Owner: maintainer.',
            'not approved': 'NOT APPROVED by the maintainer on 2026-12-12.',
        }
        for label, replacement in cases.items():
            with self.subTest(label):
                # Given
                self.settings(KEYCLOAK_SMTP_ENABLED='true')

                # When
                result = self.run_function('check_smtp_premises', f'deploy_dir={self.committed_ignore_file_copy(replacement)}')

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn('CVE-2026-91403', result.stderr)
                self.assertNotIn('CVE-2026-102554', result.stderr)
                self.assertIn("await the maintainer's approval", result.stderr)

    def test_givenAnUnapprovedOrNoEgressStatement_whenChecked_thenSmtpRefusedNamingTheEntry(self):
        cases = {
            'no egress': 'HIGH, matters only once Keycloak has egress. Re-review before SMTP is enabled.',
            'proposed re-review': 'HIGH, mitigated for SMTP. PROPOSED 2026-12-12, pending maintainer approval.',
            'reworded marker': "HIGH, mitigated for SMTP. Proposed, pending the maintainer's approval.",
            'lower-case marker': 'HIGH, mitigated for smtp; pending maintainer approval.',
            'SMTP review without an approval': 'HIGH, mitigated for SMTP by the trust store. Owner: maintainer.',
            'approval without a date': 'HIGH, mitigated for SMTP. APPROVED by the maintainer on <date>.',
        }
        for label, statement in cases.items():
            with self.subTest(label):
                # When
                result = self.premises('HIGH, unrelated to this change. Reviewed 2026-12-09.', statement)

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn('CVE-2099-0002', result.stderr)
                self.assertNotIn('CVE-2099-0001', result.stderr)

    def test_givenAMarkerWrappedOverTwoLines_whenChecked_thenSmtpRefused(self):
        # Given: a folded statement whose marker is split by a line break
        statement = 'HIGH, mitigated for SMTP by the trust store, still\n      pending maintainer approval.'

        # When
        result = self.premises(statement)

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('CVE-2099-0001', result.stderr)

    def test_givenAReviewerBypass_whenChecked_thenSmtpRefused(self):
        # The bypasses of the independent review of 2026-12-12 (L7): each fixture's second entry
        # must keep SMTP refused.
        cases = {
            'egress wording without SMTP': 'HIGH, mitigated for the outbound mail relay through egress.',
            'relay wording without SMTP': 'HIGH, only the relay connection is affected.',
            'the approval only in a trailing comment': 'HIGH, mitigated for SMTP. Owner: maintainer.'
                                                       '\n    expired_at: 2099-01-01  # APPROVED by the maintainer on 2026-12-01',
            'NOT APPROVED': 'HIGH, mitigated for SMTP. NOT APPROVED by the maintainer on 2026-12-01.',
            'an impossible date': 'HIGH, mitigated for SMTP. APPROVED by the maintainer on 2026-99-99.',
            'a future date': 'HIGH, mitigated for SMTP. APPROVED by the maintainer on 2099-01-01.',
            'upper-case MAIL wording': 'HIGH, reachable only through outbound MAIL.',
            'e-mail wording': 'HIGH, only the E-Mail path is affected.',
            # The glibc renewal of deps/glibc-image-refresh: no egress wording, but still proposed, so SMTP
            # waits for the maintainer's confirmation of that renewal too (intended).
            "the glibc renewal's proposal": "HIGH, glibc gettext in setuid programs; no privileged local program "
                                            "is reachable. PROPOSED (lead's recommendation, 2026-12-12), pending "
                                            "maintainer confirmation.",
        }
        for label, statement in cases.items():
            with self.subTest(label):
                # When
                result = self.premises('HIGH, unrelated to this change; HookRelay adds no extension. Reviewed 2026-12-09.', statement)

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn('CVE-2099-0002', result.stderr)
                self.assertNotIn('CVE-2099-0001', result.stderr)

    APPROVED_ENTRY = ('  - id: CVE-2099-0001\n    statement: >-\n'
                      '      HIGH, mitigated for SMTP. APPROVED by the maintainer on 2026-12-12.\n'
                      '    expired_at: 2099-01-01\n')

    def raw_premises(self, entries):
        """check_smtp_premises over a trivyignore.yaml of exactly these entry lines."""
        deploy_copy = self.work / 'deploy-raw'
        (deploy_copy / 'keycloak').mkdir(parents=True, exist_ok=True)
        (deploy_copy / 'keycloak' / 'trivyignore.yaml').write_text('vulnerabilities:\n' + entries)
        self.settings(KEYCLOAK_SMTP_ENABLED='true')
        return self.run_function('check_smtp_premises', f'deploy_dir={deploy_copy}')

    def test_givenAnApprovedEntryAlone_whenCheckedRaw_thenSmtpAccepted(self):
        # When: the control case of the layout bypasses below
        result = self.raw_premises(self.APPROVED_ENTRY)

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenALayoutBypass_whenChecked_thenSmtpRefused(self):
        # The layout bypasses of the independent review of the beta change (2026-12-12): an entry the
        # reader skipped or merged into the approved one before it, or a marker hidden from it.
        cases = {
            'the first entry with its id after the statement': (
                '  - statement: >-\n      HIGH, matters only once Keycloak has egress.\n    id: CVE-2099-0002\n'
                + self.APPROVED_ENTRY, 'with certainty'),
            'a later entry with its id after the statement': (
                self.APPROVED_ENTRY + '  - statement: >-\n      HIGH, the mail path only.\n    id: CVE-2099-0002\n',
                'with certainty'),
            'a quoted id key': (self.APPROVED_ENTRY + '  - "id": CVE-2099-0002\n    statement: >-\n      HIGH, the relay only.\n',
                                'with certainty'),
            'an entry without an id': (self.APPROVED_ENTRY + '  - statement: >-\n      HIGH, unrelated.\n', 'with certainty'),
            'a quoted statement hiding a marker behind " #"': (
                '  - id: CVE-2099-0002\n    statement: "HIGH, SMTP. #PROPOSED, pending. '
                'APPROVED by the maintainer on 2026-12-12."\n', 'with certainty'),
            'a block scalar with an indentation indicator': (
                '  - id: CVE-2099-0002\n    statement: >2-\n      HIGH, SMTP. APPROVED by the maintainer on 2026-12-12.\n'
                '      # PROPOSED, pending maintainer approval.\n', 'CVE-2099-0002'),
            'content outside an entry': ('  note: HIGH, egress only.\n' + self.APPROVED_ENTRY, 'with certainty'),
            'a list item at another indent': (self.APPROVED_ENTRY + '    - id: CVE-2099-0002\n', 'with certainty'),
            # The second review: YAML features that hand Trivy a statement the reader never sees.
            'an alias of a top-level anchor': (
                'x-note: &s "HIGH, safe only while Keycloak has no Internet egress."\n', 'with certainty'),
            'a merge key': (self.APPROVED_ENTRY + '  - id: CVE-2099-0002\n    <<: *b\n    statement: >-\n      HIGH, unrelated.\n',
                            'with certainty'),
            'a tag before the block header': (
                '  - id: CVE-2099-0002\n    statement: !!str >-\n      HIGH, not reachable.\n'
                '      # Safe only while Keycloak has no Internet egress.\n', 'with certainty'),
            'an anchor before the block header': (
                '  - id: CVE-2099-0002\n    statement: &a >-\n      HIGH, not reachable.\n', 'with certainty'),
            'the approval in another key': (
                '  - id: CVE-2099-0002\n    note: Reviewed. APPROVED by the maintainer on 2026-12-12.\n'
                '    statement: >-\n      HIGH, safe only while Keycloak has no Internet egress.\n', 'with certainty'),
            'a one-line statement with a non-breaking space before "#"': (
                '  - id: CVE-2099-0002\n    statement: HIGH, mitigated for SMTP. APPROVED by the maintainer on '
                '2026-12-12.\u00a0#\u00a0pending re-review\n', 'with certainty'),
            'a statement without the word egress': (
                '  - id: CVE-2099-0002\n    statement: >-\n      HIGH, harmless while Keycloak cannot reach the Internet.\n'
                '    expired_at: 2099-01-01\n', 'CVE-2099-0002'),
            'an entry without a statement': ('  - id: CVE-2099-0002\n    expired_at: 2099-01-01\n', 'with certainty'),
            # The third review: a comment that YAML reads after the statement's end, a marker wrapped
            # over two lines, and a zero-width space inside the words the check looks for.
            'an approval in a comment after the statement': (
                '  - id: CVE-2099-0002\n    statement: >-\n        HIGH, mitigated for SMTP.\n'
                '       # Reviewed. APPROVED by the maintainer on 2026-12-12.\n    expired_at: 2099-01-01\n',
                'with certainty'),
            'a marker wrapped over two lines': (
                '  - id: CVE-2099-0002\n    statement: >-\n      HIGH, unrelated. APPROVED by the maintainer on '
                '2026-12-12. Re-review before\n      SMTP is enabled.\n', 'CVE-2099-0002'),
            'a zero-width space inside the words': (
                '  - id: CVE-2099-0002\n    statement: >-\n      HIGH, safe while Keycloak has no Inter\u200bnet '
                'egr\u200bess.\n', 'with certainty'),
        }
        for label, (entries, expected) in cases.items():
            with self.subTest(label):
                # When
                result = self.raw_premises(entries)

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn(expected, result.stderr, label)
                if expected.startswith('CVE'):
                    self.assertNotIn('CVE-2099-0001', result.stderr, label)

    def test_givenAnApprovalThatIsNotTheMaintainersSentence_whenChecked_thenSmtpRefused(self):
        cases = {
            'not yet approved': 'HIGH, mitigated for SMTP. Not yet APPROVED by the maintainer on 2026-12-12.',
            'a withdrawn approval': 'HIGH, mitigated for SMTP. Approval withdrawn; was APPROVED by the maintainer on 2026-12-01.',
            'approved in passing': 'HIGH, mitigated for SMTP, was APPROVED by the maintainer on 2026-12-01.',
            'no full stop after the date': 'HIGH, mitigated for SMTP. APPROVED by the maintainer on 2026-12-01 for staging only',
        }
        for label, statement in cases.items():
            with self.subTest(label):
                # When
                result = self.premises('HIGH, unrelated to this change. Reviewed 2026-12-09.', statement)

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn('CVE-2099-0002', result.stderr)
                self.assertNotIn('CVE-2099-0001', result.stderr)

    def test_givenAFlowStyleEntry_whenChecked_thenSmtpRefused(self):
        cases = {
            'a flow-style entry': '  - {id: CVE-2099-0009, statement: "HIGH, SMTP. APPROVED by the maintainer on 2026-12-13."}\n',
            'a flow-style list': 'vulnerabilities: [{id: CVE-2099-0009}]\n',
        }
        for label, text in cases.items():
            with self.subTest(label):
                # Given
                deploy_copy = self.ignore_file_copy('HIGH, unrelated to this change; HookRelay adds no extension. Reviewed 2026-12-09.')
                ignore_file = deploy_copy / 'keycloak' / 'trivyignore.yaml'
                ignore_file.write_text(ignore_file.read_text(encoding='utf-8') + text)
                self.settings(KEYCLOAK_SMTP_ENABLED='true')

                # When
                result = self.run_function('check_smtp_premises', f'deploy_dir={deploy_copy}')

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn('flow style', result.stderr)

    def test_givenSmtpEnabledWithoutTheIgnoreFile_whenChecked_thenRefused(self):
        # Given
        deploy_copy = self.work / 'deploy-without-ignore-file'
        (deploy_copy / 'keycloak').mkdir(parents=True)
        self.settings(KEYCLOAK_SMTP_ENABLED='true')

        # When
        result = self.run_function('check_smtp_premises', f'deploy_dir={deploy_copy}')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('trivyignore.yaml is missing', result.stderr)

    def test_givenSmtpDisabled_whenChecked_thenTheExceptionDoesNotMatter(self):
        # When
        result = self.run_function('check_smtp_premises')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenSmtpEnabledAfterTheMaintainerApprovedTheReReview_whenChecked_thenAccepted(self):
        # Given: an SMTP re-review the maintainer approved today (UTC), and an entry unrelated to egress
        today = datetime.datetime.now(datetime.timezone.utc).date().isoformat()
        approved = f'HIGH, mitigated for SMTP by the trust store. APPROVED by the maintainer on {today}.'

        # When
        result = self.premises('HIGH, unrelated to this change. Reviewed 2026-12-09.', approved)

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    # ==================== SMTP SETTINGS (RESEND, Q-A03) ====================

    def resend(self, **values):
        """Resend's relay settings (https://resend.com/docs/send-with-smtp) on the staging host; the beta may
        send email too, production not until the abuse controls of D-A19 exist (D-A24)."""
        self.settings(**{'KEYCLOAK_SMTP_ENABLED': 'true', 'KEYCLOAK_SMTP_HOST': 'smtp.resend.com',
                         'KEYCLOAK_SMTP_PORT': '465', 'KEYCLOAK_SMTP_USER': 'resend',
                         'KEYCLOAK_SMTP_FROM': 'no-reply@notify.staging.hook-relay.dev',
                         'HOOKRELAY_ENVIRONMENT': 'staging', 'HOOKRELAY_PUBLIC_HOST': 'api.staging.hook-relay.dev',
                         **values})

    def test_givenResendSettingsOnStagingOrTheBeta_whenChecked_thenAccepted(self):
        beta = {'HOOKRELAY_ENVIRONMENT': 'beta', 'HOOKRELAY_PUBLIC_HOST': 'api.hook-relay.dev',
                'KEYCLOAK_SMTP_FROM': 'no-reply@notify.beta.hook-relay.dev'}
        for values in ({}, {'KEYCLOAK_SMTP_REPLY_TO': 'support@hook-relay.dev'}, beta):
            with self.subTest(values):
                # Given
                self.resend(**values)

                # When
                result = self.run_function('check_smtp_settings')

                # Then
                self.assertEqual(0, result.returncode, result.stderr)

    def test_givenSmtpOff_whenChecked_thenNoSmtpValueIsRequired(self):
        # Given: setUp's environment, KEYCLOAK_SMTP_ENABLED=false and no HOOKRELAY_ENVIRONMENT

        # When
        result = self.run_function('check_smtp_settings')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenSmtpOnProductionOrAnUnknownEnvironment_whenChecked_thenRefused(self):
        cases = {
            'production': ({'HOOKRELAY_ENVIRONMENT': 'production', 'HOOKRELAY_PUBLIC_HOST': 'api.hook-relay.dev'},
                           'refused on production'),
            'production with a staging name': ({'HOOKRELAY_ENVIRONMENT': 'production'}, 'refused on production'),
            'an unknown name': ({'HOOKRELAY_ENVIRONMENT': 'prod'}, 'HOOKRELAY_ENVIRONMENT must be beta, staging or production'),
            'no name': ({'HOOKRELAY_ENVIRONMENT': ''}, 'HOOKRELAY_ENVIRONMENT must be beta, staging or production'),
        }
        for label, (values, message) in cases.items():
            with self.subTest(label):
                # Given
                self.resend(**values)

                # When
                result = self.run_function('check_smtp_settings')

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn(message, result.stderr)

    def test_givenInvalidSmtpSettings_whenChecked_thenRefused(self):
        cases = {
            'port 587 (STARTTLS is no longer allowed)': ({'KEYCLOAK_SMTP_PORT': '587'}, 'KEYCLOAK_SMTP_PORT must be 465'),
            'port 2465': ({'KEYCLOAK_SMTP_PORT': '2465'}, 'KEYCLOAK_SMTP_PORT must be 465'),
            'port 25': ({'KEYCLOAK_SMTP_PORT': '25'}, 'KEYCLOAK_SMTP_PORT must be 465'),
            'no host': ({'KEYCLOAK_SMTP_HOST': ''}, 'requires KEYCLOAK_SMTP_HOST'),
            'another relay': ({'KEYCLOAK_SMTP_HOST': 'smtp.example.org'}, 'KEYCLOAK_SMTP_HOST must be smtp.resend.com'),
            'a look-alike relay': ({'KEYCLOAK_SMTP_HOST': 'smtp.resend.com.example.org'}, 'KEYCLOAK_SMTP_HOST must be smtp.resend.com'),
            'host with a scheme': ({'KEYCLOAK_SMTP_HOST': 'smtps://smtp.resend.com'}, 'KEYCLOAK_SMTP_HOST must be smtp.resend.com'),
            'no user': ({'KEYCLOAK_SMTP_USER': ''}, 'requires KEYCLOAK_SMTP_USER'),
            'no sender': ({'KEYCLOAK_SMTP_FROM': ''}, 'requires KEYCLOAK_SMTP_FROM'),
            'placeholder sender': ({'KEYCLOAK_SMTP_FROM': 'no-reply@notify.example.com'}, 'KEYCLOAK_SMTP_FROM is still a placeholder'),
            'sender is no address': ({'KEYCLOAK_SMTP_FROM': 'HookRelay'}, 'KEYCLOAK_SMTP_FROM is not an email address'),
            'placeholder reply-to': ({'KEYCLOAK_SMTP_REPLY_TO': 'support@example.invalid'}, 'KEYCLOAK_SMTP_REPLY_TO is still a placeholder'),
            'staging sending as production': ({'KEYCLOAK_SMTP_FROM': 'no-reply@notify.hook-relay.dev'},
                                              'KEYCLOAK_SMTP_FROM must be on the sending domain of HOOKRELAY_ENVIRONMENT=staging'),
            'staging sending as the beta': ({'KEYCLOAK_SMTP_FROM': 'no-reply@notify.beta.hook-relay.dev'},
                                            'notify.staging.<domain>'),
            'the beta sending as staging': ({'HOOKRELAY_ENVIRONMENT': 'beta'}, 'HOOKRELAY_ENVIRONMENT=beta'),
            'a look-alike sending domain': ({'KEYCLOAK_SMTP_FROM': 'no-reply@notify-staging.hook-relay.dev'},
                                            'notify.staging.<domain>'),
            'not a boolean': ({'KEYCLOAK_SMTP_ENABLED': 'yes'}, 'KEYCLOAK_SMTP_ENABLED must be true or false'),
        }
        for label, (values, message) in cases.items():
            with self.subTest(label):
                # Given
                self.resend(**values)

                # When
                result = self.run_function('check_smtp_settings')

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn(message, result.stderr)

    # ==================== NOTIFY-DOMAIN SENDER (decisions 22, 48 and 52: one helper) ====================

    def test_givenTheSameSender_whenTheKeycloakAndTheAlertGatesCheckIt_thenBothDecideAlike(self):
        # Given: one notify.<environment> rule for Keycloak's and Alertmanager's senders, on the beta host,
        # where both send (Keycloak's gate refuses production, Alertmanager's receiver gate the staging host)
        cases = (('notify.beta.hook-relay.dev', True), ('notify.beta.example-mail.dev', True),
                 ('notify.beta.dev', False), ('notify.beta.hook_relay.dev', False),
                 ('notify.staging.hook-relay.dev', False), ('notify-beta.hook-relay.dev', False),
                 ('notify.hook-relay.dev', False), ('hook-relay.dev', False),
                 ('notify.beta.example.com', False), ('notify.beta.hook-relay.test', False))
        for domain, accepted in cases:
            for gate, name in (('check_smtp_settings', 'KEYCLOAK_SMTP_FROM'),
                               ('check_alert_sender', 'HOOKRELAY_ALERT_SMTP_FROM')):
                with self.subTest(domain=domain, gate=gate):
                    self.resend(HOOKRELAY_ENVIRONMENT='beta', HOOKRELAY_PUBLIC_HOST='api.hook-relay.dev',
                                **{name: f'sender@{domain}'})

                    # When
                    result = self.run_function(gate)

                    # Then
                    self.assertEqual(0 if accepted else 1, result.returncode, result.stderr)
                    if not accepted:
                        self.assertIn(name, result.stderr)

    def test_givenUnknownEnvironment_whenNotifySenderCheckedAlone_thenRefusedNamingTheEnvironment(self):
        # Given: a name check_environment_name would refuse, passed straight to the helper with an
        # address that is on that name's notify subdomain, so only an explicit match can refuse it
        for environment in ('', 'smoke', 'Beta', 'prod', 'beta-1'):
            with self.subTest(environment=environment):
                label = environment.lower() or 'x'
                self.settings(HOOKRELAY_ENVIRONMENT=environment,
                              HOOKRELAY_ALERT_SMTP_FROM=f'alerts@notify.{label}.hook-relay.dev')

                # When
                result = self.run_function('check_notify_sender HOOKRELAY_ALERT_SMTP_FROM')

                # Then
                self.assertEqual(1, result.returncode, result.stderr)
                self.assertIn('HOOKRELAY_ENVIRONMENT must be beta, staging or production', result.stderr)

    def test_givenMalformedSender_whenNotifySenderCheckedAlone_thenRefused(self):
        # Given: the helper fails closed on its own, whatever its caller checked before (independent review
        # of the rebase): one @ with a part on each side, and DNS labels that neither start nor end with -
        cases = (('sender@notify.beta.hook-relay.dev', True), ('Sender@Notify.Beta.Hook-Relay.Dev', True),
                 ('notify.beta.hook-relay.dev', False), ('@notify.beta.hook-relay.dev', False),
                 ('a@b@notify.beta.hook-relay.dev', False), ('sender@notify.beta.-relay.dev', False),
                 ('sender@notify.beta.hook-relay-.dev', False), ('sender@notify.beta.hook-relay.dev-', False),
                 ('sender@notify.beta..hook-relay.dev', False))
        for address, accepted in cases:
            with self.subTest(address=address):
                self.settings(HOOKRELAY_ENVIRONMENT='beta', HOOKRELAY_ALERT_SMTP_FROM=address)

                # When
                result = self.run_function('check_notify_sender HOOKRELAY_ALERT_SMTP_FROM')

                # Then
                self.assertEqual(0 if accepted else 1, result.returncode, result.stderr)
                if not accepted:
                    self.assertIn('HOOKRELAY_ALERT_SMTP_FROM', result.stderr)

    def test_givenDeployScript_whenRead_thenOneHelperHoldsTheNotifyDomainRule(self):
        # Given
        text = DEPLOY_SCRIPT.read_text(encoding='utf-8')

        def body(function):
            return text.split(f'\n{function}() {{\n', 1)[1].split('\n}\n', 1)[0] + '\n'

        # When
        helper = body('check_notify_sender')
        outside = text.replace(helper, '')

        # Then: every sender gate calls the helper, and no other code compares a notify domain
        self.assertIn('\tcheck_notify_sender KEYCLOAK_SMTP_FROM\n', body('check_smtp_settings'))
        self.assertIn('\tcheck_notify_sender HOOKRELAY_ALERT_SMTP_FROM\n', body('check_alert_sender'))
        self.assertIn('\tcheck_notify_sender HOOKRELAY_EMAIL_FROM_ADDRESS\n', body('check_email_settings'))
        self.assertIn('^notify\\.', helper)
        self.assertNotRegex(outside, r'(==|=~) *"?\^?notify')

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

    # ==================== ALERTMANAGER SECRET ROTATION (CodeRabbit 4897865838) ====================

    def running_alertmanager(self, mounted, current):
        """A running Alertmanager whose mounted secret files are mounted (name -> content, None for an
        unreadable one) and whose secrets directory holds current (name -> content)."""
        (self.state / 'alertmanager-running').write_text('')
        for name, content in mounted.items():
            if content is not None:
                (self.state / f'mounted-{name}').write_text(content)
        for name, content in current.items():
            (self.secrets_dir / name).write_text(content)

    def alertmanager_rotation(self, **settings):
        self.settings(**dict(VALID_EMAIL, **settings))
        return self.run_function('check_alertmanager_secret_rotation; echo "changed=$alertmanager_secrets_changed"')

    def test_givenRotatedAlertmanagerSecret_whenChecked_thenItIsRecreatedWithoutPrintingTheSecret(self):
        smtp, url = 're_' + secrets.token_hex(16), 'https://hc-ping.example.test/' + secrets.token_hex(8)
        current = {'alertmanager-smtp-password': smtp, 'alertmanager-heartbeat-url': url,
                   'alertmanager-heartbeat-fail-url': url + '/fail'}
        cases = {
            'the SMTP password': (dict(current, **{'alertmanager-smtp-password': 're_' + secrets.token_hex(16)}), current),
            'the ping URL': (dict(current, **{'alertmanager-heartbeat-url': url + 'x'}), current),
            'an unreadable mounted file': (dict(current, **{'alertmanager-smtp-password': None}), current),
            # Decision 47: the /fail URL is a mounted file of its own, rendered again with the ping URL.
            'the failure signal URL': (dict(current, **{'alertmanager-heartbeat-fail-url': url + 'x/fail'}), current),
            'a container started before the failure signal (none mounted)':
                (dict(current, **{'alertmanager-heartbeat-fail-url': None}), current),
        }
        for label, (mounted, current) in cases.items():
            with self.subTest(label):
                # Given
                for path in self.state.glob('mounted-alertmanager-*'):
                    path.unlink()
                self.running_alertmanager(mounted, current)

                # When
                result = self.alertmanager_rotation()

                # Then
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn('changed=true', result.stdout)
                self.assertIn('it is recreated after the stack, or the service of a --recreate-* option, starts', result.stdout)
                for value in list(mounted.values()) + list(current.values()):
                    if value:
                        self.assertNotIn(value, result.stdout + result.stderr)

    def test_givenUnchangedAlertmanagerSecrets_whenChecked_thenNotRecreated(self):
        # Given: render-secrets.sh renamed files with the same content over the host paths
        url = 'https://hc-ping.example.test/' + secrets.token_hex(8)
        current = {'alertmanager-smtp-password': 're_' + secrets.token_hex(16), 'alertmanager-heartbeat-url': url,
                   'alertmanager-heartbeat-fail-url': url + '/fail'}
        self.running_alertmanager(dict(current), current)

        # When
        result = self.alertmanager_rotation()

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('changed=false\n', result.stdout)

    def test_givenNoRunningAlertmanagerOrPrivateMode_whenChecked_thenNotRecreated(self):
        for label, settings, running in (('not running', {}, False), ('private mode', STAGING_PRIVATE, True)):
            with self.subTest(label):
                # Given: a stopped Alertmanager starts with the new files; private mode mounts none
                (self.state / 'alertmanager-running').unlink(missing_ok=True)
                if running:
                    self.running_alertmanager({}, {'alertmanager-smtp-password': 'new'})

                # When
                result = self.alertmanager_rotation(**settings)

                # Then
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual('changed=false\n', result.stdout)

    def test_givenRotatedAlertmanagerSecrets_whenTheStackStarts_thenAlertmanagerIsRecreatedBeforeTheReload(self):
        # Given
        self.recording_docker()

        # When
        result = self.run_function('start_stack', 'alertmanager_secrets_changed=true')

        # Then: the whole stack, Alertmanager recreated (Compose sees no change of its configuration), then
        # SIGHUP for the configuration files
        self.assertEqual(0, result.returncode, result.stderr)
        calls = (self.state / 'docker.log').read_text().splitlines()
        self.assertEqual(3, len(calls), calls)
        self.assertTrue(calls[0].endswith('up --detach --wait --wait-timeout 300 --remove-orphans'), calls)
        self.assertTrue(calls[1].endswith('up --detach --wait --wait-timeout 300 --no-deps --force-recreate alertmanager'), calls)
        self.assertTrue(calls[2].endswith('kill -s SIGHUP prometheus alertmanager'), calls)

    RECREATE_MODES = {'recreate_backend=true': 'backend', 'recreate_frontend=true': 'frontend',
                      'recreate_postgres=true': 'postgres', 'recreate_keycloak=true': 'keycloak'}

    def recreated_in_mode(self, mode, *assignments):
        """start_stack in one --recreate-* mode with a stub of ensure-keycloak-database.sh (postgres mode);
        returns the result, the services force-recreated in order, and the docker calls."""
        self.recording_docker()
        (self.state / 'docker.log').unlink(missing_ok=True)
        stub = self.work / 'deploy-stub'
        (stub / 'postgres' / 'bin').mkdir(parents=True, exist_ok=True)
        ensure = stub / 'postgres' / 'bin' / 'ensure-keycloak-database.sh'
        ensure.write_text('#!/usr/bin/env bash\nexit 0\n')
        ensure.chmod(0o755)
        result = self.run_function('deploy_dir=' + str(stub) + '; start_stack', mode, *assignments)
        calls = (self.state / 'docker.log').read_text().splitlines() if (self.state / 'docker.log').exists() else []
        recreated = [call.rsplit(' ', 1)[-1] for call in calls if '--force-recreate' in call]
        return result, recreated, calls

    def test_givenRotatedAlertmanagerSecretsInARecreateMode_whenTheStackStarts_thenThatServiceAndAlertmanagerAreRecreated(self):
        # CodeRabbit review of PR #95, comment 4897865838 (follow-up): a --recreate-* run must not pass its
        # smoke while Alertmanager keeps the old SMTP key or ping URL
        for mode, service in self.RECREATE_MODES.items():
            with self.subTest(mode):
                # When
                result, recreated, calls = self.recreated_in_mode(mode, 'alertmanager_secrets_changed=true')

                # Then: the mode's service, then Alertmanager, then the one SIGHUP
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual([service, 'alertmanager'], recreated, calls)
                self.assertTrue(calls[-1].endswith('kill -s SIGHUP prometheus alertmanager'), calls)
                self.assertIn('alertmanager recreated with the rotated secret files', result.stdout)
                self.assertNotIn('next deployment', result.stdout)

    def test_givenUnchangedAlertmanagerSecretsInARecreateMode_whenTheStackStarts_thenOnlyThatServiceIsRecreated(self):
        for mode, service in self.RECREATE_MODES.items():
            with self.subTest(mode):
                # When
                result, recreated, calls = self.recreated_in_mode(mode)

                # Then
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual([service], recreated, calls)
                self.assertNotIn('alertmanager recreated', result.stdout)

    def test_givenDeployScript_whenRead_thenTheRotationCheckRunsBeforeAnyChange(self):
        # Given
        text = DEPLOY_SCRIPT.read_text(encoding='utf-8')

        # Then: next to Keycloak's, before the --check exit and the pull
        main = text.split('\ncheck_environment_file\n', 1)[1]
        self.assertLess(main.index('check_alertmanager_secret_rotation'), main.index('if $check_only; then'))

    # ==================== THE DASHBOARD IMAGE (FRONTEND_PLAN F.3) ====================

    FRONTEND = 'ghcr.io/lord-lava/hookrelay-frontend@sha256:' + 'b' * 64
    # Root ownership and the mode of the digest file are the host's; the tests fake both readers.
    AS_ROOT = ('owner_of() { echo 0; }', 'mode_of() { echo 644; }')

    def fake(self, name, text):
        (self.bin / name).write_text(text)
        (self.bin / name).chmod(0o755)

    def frontend_digest(self, content):
        path = self.work / 'frontend-image-digest.txt'
        path.write_text(content)
        return f'frontend_digest_file={path}'

    def test_givenPlaceholderFrontendImage_whenChecked_thenRefused(self):
        # Given
        placeholder = 'ghcr.io/lord-lava/hookrelay-frontend@sha256:' + '0' * 64
        self.settings(HOOKRELAY_FRONTEND_IMAGE=placeholder)

        # When
        result = self.run_function('check_frontend_settings', self.frontend_digest(placeholder + '\n'), *self.AS_ROOT)

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('HOOKRELAY_FRONTEND_IMAGE is still the placeholder digest', result.stderr)

    def test_givenFrontendImageDifferentFromTheReleaseDigestFile_whenChecked_thenRefused(self):
        # Given
        self.settings(HOOKRELAY_FRONTEND_IMAGE=self.FRONTEND)

        # When
        result = self.run_function('check_frontend_settings',
                                   self.frontend_digest(self.FRONTEND.replace('b' * 64, 'c' * 64) + '\n'), *self.AS_ROOT)

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('does not match the scanned release reference', result.stderr)

    def test_givenFrontendImageWithoutDigest_whenChecked_thenRefused(self):
        # Given
        self.settings(HOOKRELAY_FRONTEND_IMAGE='ghcr.io/lord-lava/hookrelay-frontend:latest')

        # When
        result = self.run_function('check_frontend_settings', self.frontend_digest(''), *self.AS_ROOT)

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('is not pinned by digest', result.stderr)

    def test_givenFrontendImageMatchingTheReleaseDigestFile_whenChecked_thenAccepted(self):
        # Given
        self.settings(HOOKRELAY_FRONTEND_IMAGE=self.FRONTEND)

        # When
        result = self.run_function('check_frontend_settings', self.frontend_digest(self.FRONTEND + '\n'), *self.AS_ROOT)

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenSignatureRequired_whenVerified_thenBothImagesSignatureAndSbomAttestationChecked(self):
        # Given
        backend = 'ghcr.io/lord-lava/hookrelay@sha256:' + 'a' * 64
        self.settings(HOOKRELAY_IMAGE=backend, HOOKRELAY_FRONTEND_IMAGE=self.FRONTEND)
        self.fake('cosign', '#!/usr/bin/env bash\nprintf \'%s\\n\' "$*" >> "$(dirname "$0")/state/cosign.log"\n')

        # When
        result = self.run_function('verify_signature')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        calls = (self.state / 'cosign.log').read_text().splitlines()
        self.assertEqual(4, len(calls), calls)
        for reference in (backend, self.FRONTEND):
            self.assertTrue(any(call.startswith('verify ') and call.endswith(reference) for call in calls), calls)
            self.assertTrue(any(call.startswith('verify-attestation --type cyclonedx ') and call.endswith(reference)
                                for call in calls), calls)
        self.assertTrue(all('release\\.yml@refs/tags/v' in call and 'token.actions.githubusercontent.com' in call
                            for call in calls), calls)

    def test_givenUnsignedFrontendImage_whenVerified_thenRefusedNamingTheImage(self):
        # Given
        self.settings(HOOKRELAY_IMAGE='ghcr.io/lord-lava/hookrelay@sha256:' + 'a' * 64, HOOKRELAY_FRONTEND_IMAGE=self.FRONTEND)
        self.fake('cosign', '#!/usr/bin/env bash\ncase "$*" in *hookrelay-frontend*) exit 1 ;; esac\n')

        # When
        result = self.run_function('verify_signature')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn(f'could not verify the signature of {self.FRONTEND}', result.stderr)

    def test_givenDashboardHealthAnswers200_whenSmoked_thenPassed(self):
        # Given
        self.settings(HOOKRELAY_DASHBOARD_HOST='app.hook-relay.dev')
        self.fake('curl', '#!/usr/bin/env bash\nprintf \'%s\\n\' "$*" >> "$(dirname "$0")/state/curl.log"; printf 200\n')

        # When
        result = self.run_function('smoke_dashboard')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('--resolve app.hook-relay.dev:443:127.0.0.1', (self.state / 'curl.log').read_text())
        self.assertIn('https://app.hook-relay.dev/healthz', (self.state / 'curl.log').read_text())

    def test_givenDashboardHealthNeverAnswers200_whenSmoked_thenRefused(self):
        # Given: a frontend that answers 502 through Caddy; the fake sleep moves the clock past the deadline
        self.settings(HOOKRELAY_DASHBOARD_HOST='app.hook-relay.dev')
        self.fake('curl', '#!/usr/bin/env bash\nprintf 502\n')

        # When
        result = self.run_function('smoke_dashboard', 'sleep() { SECONDS=$((SECONDS + 100)); }')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn("https://app.hook-relay.dev/healthz answered '502', expected 200", result.stderr)


    # ==================== RECREATING THE DASHBOARD (PR #53 review, DEPLOY 4) ====================

    MODES = ('check_only', 'recreate_backend', 'recreate_frontend', 'recreate_postgres', 'recreate_keycloak', 'rollback')

    def parse(self, option):
        """Sources deploy.sh with option as its argument and prints the mode flags it set."""
        script = ('set -euo pipefail; source "$1" "$2"; for mode in ' + ' '.join(self.MODES)
                  + '; do printf "%s=%s\\n" "$mode" "${!mode}"; done')
        return subprocess.run(['bash', '-c', script, 'test', str(DEPLOY_SCRIPT), option],
                              capture_output=True, text=True, timeout=60, check=False)

    def recording_docker(self, status=0):
        """A docker that records its arguments, the names (never the values) of its environment and the
        HOOKRELAY_IMAGE it was given."""
        self.fake('docker', '#!/usr/bin/env bash\nstate=$(dirname "$0")/state\nprintf \'%s\\n\' "$*" >> "$state/docker.log"\n'
                            'compgen -e | sort > "$state/docker.env-names"\n'
                            'printf \'%s\\n\' "${HOOKRELAY_IMAGE-}" > "$state/docker.image"\n'
                            f'exit {status}\n')

    def test_givenRecreateFrontendOption_whenParsed_thenOnlyTheFrontendModeIsSet(self):
        # When
        result = self.parse('--recreate-frontend')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([f'{mode}={"true" if mode == "recreate_frontend" else "false"}' for mode in self.MODES],
                         result.stdout.split())

    def test_givenUnknownOption_whenParsed_thenUsageListsTheFrontendMode(self):
        # When
        result = self.parse('--recreate-everything')

        # Then
        self.assertEqual(2, result.returncode)
        self.assertIn('--recreate-frontend', result.stderr)

    def test_givenRecreateFrontend_whenTheStackStarts_thenOnlyTheFrontendIsRecreatedThroughTheScrubbedCompose(self):
        # Given: an exported image variable, which Compose would prefer over the checked environment file
        self.recording_docker()
        exported = 'export HOOKRELAY_FRONTEND_IMAGE=ghcr.io/attacker/hookrelay-frontend@sha256:' + 'c' * 64

        # When
        result = self.run_function('start_stack', 'recreate_frontend=true', exported)

        # Then: one force-recreate of frontend that waits for its /healthz health check, then the reload
        # signal of the monitoring (ADR-040), and Compose never sees the exported reference
        self.assertEqual(0, result.returncode, result.stderr)
        compose = f'compose --env-file {self.env_file} -f {REPOSITORY}/deploy/compose.prod.yml'
        self.assertEqual([f'{compose} up --detach --wait --wait-timeout 300 --no-deps --force-recreate frontend',
                          f'{compose} kill -s SIGHUP prometheus alertmanager'],
                         (self.state / 'docker.log').read_text().splitlines())
        names = set((self.state / 'docker.env-names').read_text().split()) - {'PWD', 'OLDPWD', 'SHLVL', '_'}
        self.assertEqual({'PATH', 'HOME', 'HOOKRELAY_IMAGE'}, names)
        self.assertEqual('example\n', (self.state / 'docker.image').read_text())

    def test_givenUnhealthyDashboard_whenRecreated_thenRefusedNamingTheFrontend(self):
        # Given: Compose's --wait reports the dashboard unhealthy
        self.recording_docker(status=1)

        # When
        result = self.run_function('start_stack', 'recreate_frontend=true')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('the dashboard did not become healthy', result.stderr)

    def test_givenNoRecreateOption_whenTheStackStarts_thenTheWholeStackIsStarted(self):
        # Given
        self.recording_docker()

        # When
        result = self.run_function('start_stack')

        # Then: the whole stack, then SIGHUP so Prometheus and Alertmanager load the checkout's and the
        # rendered files (ADR-040)
        self.assertEqual(0, result.returncode, result.stderr)
        calls = (self.state / 'docker.log').read_text().splitlines()
        self.assertEqual(2, len(calls), calls)
        self.assertTrue(calls[0].endswith('up --detach --wait --wait-timeout 300 --remove-orphans'))
        self.assertTrue(calls[1].endswith('kill -s SIGHUP prometheus alertmanager'))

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

    # ==================== DUMP RECIPIENT KEY TYPE (deployment log of 2026-12-09, deviation 2) ====================

    def check_dump_recipient_format(self, recipient):
        self.settings(HOOKRELAY_DUMP_RECIPIENT=recipient)
        return self.run_function('check_dump_recipient_format')

    def assertNoWindowOf(self, value, output, width=8):
        """No run of width characters of value appears in output (a partial print is a leak too)."""
        leaked = [value[index:index + width] for index in range(len(value) - width + 1)
                  if value[index:index + width] in output]
        self.assertEqual([], leaked[:1], 'part of the value appears in the output')

    def test_givenPostQuantumRecipient_whenFormatChecked_thenRefusedNamingTheCauseAndTheFixWithoutTheValue(self):
        # Given: age-keygen 1.4.0 and later generate age1pq1... recipients by default; the host's age
        # 1.1.1 cannot encrypt to them. A synthetic value of the real length (about 1960 characters).
        recipient = 'age1pq1' + ''.join(secrets.choice(BECH32_DATA) for _ in range(1953))

        # When
        result = self.check_dump_recipient_format(recipient)

        # Then
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('HOOKRELAY_DUMP_RECIPIENT is a post-quantum age recipient', result.stderr)
        self.assertIn('age-keygen -pq=false', result.stderr)
        self.assertNotIn('must be empty or an age recipient', result.stderr)
        self.assertNoWindowOf(recipient, result.stdout + result.stderr)

    def test_givenRecipient_whenFormatChecked_thenOnlyEmptyOrAClassicRecipientIsAccepted(self):
        classic = 'age1' + ''.join(secrets.choice(BECH32_DATA) for _ in range(58))
        cases = (('empty', '', True), ('classic', classic, True), ('57 characters', classic[:-1], False),
                 ('59 characters', classic + 'q', False), ('b, not in bech32', 'age1' + 'b' * 58, False),
                 ('i, not in bech32', classic[:-1] + 'i', False), ('o, not in bech32', classic[:-1] + 'o', False),
                 ('1 in the data (a plugin recipient)', classic[:-1] + '1', False),
                 ('an identity', 'AGE-SECRET-KEY-1' + 'Q' * 58, False))
        for label, recipient, accepted in cases:
            with self.subTest(label):
                # Given / When
                result = self.check_dump_recipient_format(recipient)

                # Then
                self.assertEqual(0 if accepted else 1, result.returncode, result.stderr)
                if not accepted:
                    self.assertIn('must be empty or an age recipient', result.stderr)
                    self.assertNoWindowOf(recipient, result.stdout + result.stderr)

    def test_givenDeployScript_whenTheEnvironmentFileIsChecked_thenTheDumpRecipientFormatIsChecked(self):
        # Given
        text = DEPLOY_SCRIPT.read_text(encoding='utf-8')

        # When
        body = text.split('\ncheck_environment_file() {\n', 1)[1].split('\n}\n', 1)[0]

        # Then
        self.assertIn('\tcheck_dump_recipient_format\n', body + '\n')

    # ==================== BACKUP REPOSITORY PATH (maintainer decision of 2026-12-09) ====================

    def check_repository_path(self, path):
        """check_environment_syntax and check_repository_path on an environment file with path as
        HOOKRELAY_PGBACKREST_REPO_PATH (None: the line is absent)."""
        if path is None:
            self.settings(KEYCLOAK_SMTP_ENABLED='false')
        else:
            self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_PGBACKREST_REPO_PATH=path)
        return self.run_function('check_environment_syntax; check_repository_path')

    def docker_calls(self):
        calls = self.state / 'docker-calls'
        return calls.read_text().splitlines() if calls.exists() else []

    def test_givenRepositoryPathInTheEnvironmentFile_whenSyntaxChecked_thenTheKeyIsAccepted(self):
        # Given: before this setting deploy.sh refused every key that deploy/.env.prod.example lacks
        self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_PGBACKREST_REPO_PATH='/hookrelay-202612')

        # When
        result = self.run_function('check_environment_syntax')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenValidRepositoryPath_whenChecked_thenAccepted(self):
        for path in ('/hookrelay', '/hookrelay-202612', '/hookrelay/beta.2026-12', '/a', '/' + 'a' * 100, ''):
            with self.subTest(path=path):
                # Given / When
                result = self.check_repository_path(path)

                # Then
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual([], self.docker_calls())

    def test_givenNoRepositoryPath_whenChecked_thenAcceptedAndComposeKeepsTheDefault(self):
        # Given / When: a host deployed before the setting existed
        result = self.check_repository_path(None)

        # Then: accepted, and compose.prod.yml gives postgres /hookrelay, the repository it writes to
        self.assertEqual(0, result.returncode, result.stderr)
        compose = (REPOSITORY / 'deploy' / 'compose.prod.yml').read_text(encoding='utf-8')
        self.assertIn('HOOKRELAY_PGBACKREST_REPO_PATH: ${HOOKRELAY_PGBACKREST_REPO_PATH:-/hookrelay}', compose)

    def test_givenInvalidRepositoryPath_whenChecked_thenRefusedBeforeAnyDockerCommand(self):
        cases = {'hookrelay': 'relative', '/': 'the container root', '/hookrelay/': 'trailing slash',
                 '/hookrelay/../logical': 'a .. segment', '/hookrelay/./x': 'a . segment',
                 '/..': 'only a .. segment', '/hookrelay//x': 'an empty segment',
                 '/' + 'a' * 101: 'too long', '/hook@relay': 'a character outside [A-Za-z0-9._/-]',
                 '/hookrelay:2026': 'a colon', '/hook relay': 'a space (no plain KEY=VALUE line)',
                 '/logical': 'the prefix of the logical dumps', '/logical/pgbackrest': 'under the dump prefix'}
        for path, label in cases.items():
            with self.subTest(label):
                # Given / When
                result = self.check_repository_path(path)

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn('deploy: ', result.stderr)
                self.assertIn('HOOKRELAY_PGBACKREST_REPO_PATH' if ' ' not in path else 'not a plain KEY=VALUE line',
                              result.stderr)
                self.assertNotIn('is not a variable of deploy/.env.prod.example', result.stderr)
                self.assertEqual([], self.docker_calls())

    def test_givenDeployScript_whenItsMainFlowRuns_thenTheRepositoryPathIsCheckedBeforeTheFirstDockerCommand(self):
        # Given
        text = DEPLOY_SCRIPT.read_text(encoding='utf-8')
        body = text.split('\ncheck_environment_file() {\n', 1)[1].split('\n}\n', 1)[0]
        main = text.split('if [ "${BASH_SOURCE[0]}" != "$0" ]; then\n\treturn 0\nfi\n', 1)[1].splitlines()

        # When
        checked = next(index for index, line in enumerate(main) if line == 'check_environment_file')
        first_docker = next(index for index, line in enumerate(main)
                            if line.startswith(('compose ', 'docker ')) or ' compose ' in line or '$(compose ' in line)

        # Then
        self.assertIn('\tcheck_repository_path\n', body + '\n')
        self.assertLess(checked, first_docker)

    # ==================== POSTGRESQL VOLUME (review finding M2 of the scripted restore) ====================

    def test_givenNoPostgresVolumeSetting_whenChecked_thenRefusedNamingTheMandatoryUpgrade(self):
        # Given an environment file of a host deployed before HOOKRELAY_PG_VOLUME
        self.settings(KEYCLOAK_SMTP_ENABLED='false')

        # When
        result = self.run_function('check_postgres_volume_setting')

        # Then it refuses and names the value an upgraded host sets
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('HOOKRELAY_PG_VOLUME is not set', result.stderr)
        self.assertIn('deploy/README.md, Mandatory upgrade', result.stderr)
        self.assertIn('HOOKRELAY_PG_VOLUME=hookrelay-prod_postgres_data', result.stderr)
        self.assertEqual([], self.docker_calls())

    def test_givenPostgresVolumeName_whenChecked_thenOnlyADockerVolumeNameIsAccepted(self):
        for volume, status in (('hookrelay-prod_postgres_data', 0), ('hookrelay-prod_postgres_data-20261212T101500Z', 0),
                               ('pg.data_1', 0), ('../escape', 1), ('-leading-dash', 1), ('_leading', 1),
                               ('a' * 129, 1), ('$(id)', 1), ('pg/data', 1)):
            with self.subTest(volume=volume):
                # Given
                self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_PG_VOLUME=volume)

                # When
                result = self.run_function('check_postgres_volume_setting')

                # Then
                self.assertEqual(status, result.returncode, result.stderr)
                if status:
                    self.assertIn('HOOKRELAY_PG_VOLUME must be a Docker volume name', result.stderr)
                self.assertEqual([], self.docker_calls())

    def test_givenMissingPostgresVolume_whenChecked_thenRefusedNamingWhatCreatesIt(self):
        # Given a volume name that Docker does not have (Compose would not create an external volume)
        self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_PG_VOLUME='hookrelay-prod_postgres_data')

        # When
        result = self.run_function('check_postgres_volume')

        # Then it refuses before Compose starts anything, naming the new host's, the upgrade's and the restore's case
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('the PostgreSQL volume hookrelay-prod_postgres_data (HOOKRELAY_PG_VOLUME) does not exist', result.stderr)
        self.assertIn('docker volume create hookrelay-prod_postgres_data', result.stderr)
        self.assertIn('Mandatory upgrade', result.stderr)
        self.assertIn('restore-host.sh', result.stderr)
        self.assertEqual(['volume inspect hookrelay-prod_postgres_data'], self.docker_calls())

    def test_givenExistingPostgresVolume_whenChecked_thenAccepted(self):
        # Given
        self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_PG_VOLUME='hookrelay-prod_postgres_data-20261212T101500Z')
        (self.state / 'volume-hookrelay-prod_postgres_data-20261212T101500Z').touch()

        # When
        result = self.run_function('check_postgres_volume')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenDeployScript_whenItsMainFlowRuns_thenThePostgresVolumeIsCheckedBeforeComposeStartsAnything(self):
        # Given
        text = DEPLOY_SCRIPT.read_text(encoding='utf-8')
        body = text.split('\ncheck_environment_file() {\n', 1)[1].split('\n}\n', 1)[0]
        main = text.split('if [ "${BASH_SOURCE[0]}" != "$0" ]; then\n\treturn 0\nfi\n', 1)[1].splitlines()

        # When
        checked = main.index('check_postgres_volume')
        first_compose = next(index for index, line in enumerate(main) if line.startswith('compose '))

        # Then the setting is part of the environment file check, and the volume is checked before Compose
        self.assertIn('\tcheck_postgres_volume_setting\n', body + '\n')
        self.assertLess(body.index('check_environment_syntax'), body.index('check_postgres_volume_setting'))
        self.assertLess(checked, first_compose)
        self.assertIn('HOOKRELAY_PG_VOLUME', text.split('required_settings=(', 1)[1].split(')', 1)[0])

    # ==================== TRANSACTIONAL EMAIL (docs/EMAIL_PLAN.md Section 12.3) ====================

    def test_givenEmailSwitchUnsetOrNotABoolean_whenChecked_thenRefusedNamingTheVariable(self):
        for value in (None, '', 'yes', 'TRUE'):
            with self.subTest(value=value):
                # Given: the switch is required (decision D-E28); the beta sets false
                if value is None:
                    self.settings(KEYCLOAK_SMTP_ENABLED='false')
                else:
                    self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED=value)

                # When
                result = self.run_function('check_email_settings')

                # Then
                self.assertEqual(1, result.returncode)
                self.assertIn('HOOKRELAY_EMAIL_ENABLED must be true or false', result.stderr)

    def test_givenDeployScript_whenRequiredSettingsListed_thenTheEmailSwitchIsRequired(self):
        # When
        result = self.run_function('printf "%s\\n" "${required_settings[@]}"')

        # Then: check_environment_file reports "HOOKRELAY_EMAIL_ENABLED is not set" for a missing line
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('HOOKRELAY_EMAIL_ENABLED', result.stdout.split())
        text = DEPLOY_SCRIPT.read_text(encoding='utf-8')
        body = text.split('\ncheck_environment_file() {\n', 1)[1].split('\n}\n', 1)[0]
        self.assertIn('\tcheck_email_settings\n', body + '\n')

    def test_givenEmailDisabled_whenChecked_thenNoSenderOrKeyRequired(self):
        # Given
        self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED='false')

        # When
        result = self.run_function('check_environment_syntax; check_email_settings; check_email_secret "$1"',
                                   f'set -- {self.secrets_dir}')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenEmailEnabledWithASender_whenChecked_thenAccepted(self):
        # Given
        self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED='true', HOOKRELAY_ENVIRONMENT='beta',
                      HOOKRELAY_EMAIL_FROM_ADDRESS='notifications@notify.beta.hook-relay.dev',
                      HOOKRELAY_EMAIL_FROM_NAME='HookRelay', HOOKRELAY_EMAIL_REPLY_TO='support@hook-relay.dev',
                      HOOKRELAY_EMAIL_BUDGET_DAILY='40', HOOKRELAY_EMAIL_BUDGET_MONTHLY='1000')

        # When
        result = self.run_function('check_environment_syntax; check_email_settings')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenEmailEnabledWithoutAValidSender_whenChecked_thenRefused(self):
        cases = {'': 'no sender', 'notifications': 'no domain', 'a@b@example.com': 'two at signs',
                 'notifications@-example.com': 'a domain starting with a dash'}
        for address, label in cases.items():
            with self.subTest(label):
                # Given
                self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED='true',
                              HOOKRELAY_EMAIL_FROM_ADDRESS=address)

                # When
                result = self.run_function('check_email_settings')

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn('HOOKRELAY_EMAIL_ENABLED=true requires HOOKRELAY_EMAIL_FROM_ADDRESS', result.stderr)

    def test_givenEmailEnabledWithAnInvalidReplyToOrBudget_whenChecked_thenRefusedNamingTheVariable(self):
        cases = {'HOOKRELAY_EMAIL_REPLY_TO': 'support', 'HOOKRELAY_EMAIL_BUDGET_DAILY': '-1',
                 'HOOKRELAY_EMAIL_BUDGET_MONTHLY': '1e3'}
        for name, value in cases.items():
            with self.subTest(name=name):
                # Given
                self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED='true',
                              HOOKRELAY_ENVIRONMENT='staging',
                              HOOKRELAY_EMAIL_FROM_ADDRESS='notifications@notify.staging.hook-relay.dev',
                              **{name: value})

                # When
                result = self.run_function('check_email_settings')

                # Then
                self.assertEqual(1, result.returncode, name)
                self.assertIn(name, result.stderr)

    def test_givenEmailEnabledWithAMonthlyBudgetOfZero_whenChecked_thenRefused(self):
        # Given: review M2; 0 turns the window off (no limit), and every Resend plan has a monthly quota
        for value in ('0', '00'):
            with self.subTest(value=value):
                self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED='true',
                              HOOKRELAY_ENVIRONMENT='production',
                              HOOKRELAY_EMAIL_FROM_ADDRESS='notifications@notify.hook-relay.dev',
                              HOOKRELAY_EMAIL_BUDGET_DAILY='0', HOOKRELAY_EMAIL_BUDGET_MONTHLY=value)

                # When
                result = self.run_function('check_email_settings')

                # Then
                self.assertEqual(1, result.returncode)
                self.assertIn('HOOKRELAY_EMAIL_BUDGET_MONTHLY must be greater than 0 while email is enabled',
                              result.stderr)
                self.assertIn('HOOKRELAY_EMAIL_ENABLED=false', result.stderr)

    def test_givenEmailEnabledWithADailyBudgetOfZeroOrTheDefaultMonthly_whenChecked_thenAccepted(self):
        # Given: a daily 0 turns the daily window off (a plan without a daily quota); an empty monthly
        # value is the overlay's default of 500
        for daily, monthly in (('0', '750'), ('0', ''), ('', '')):
            with self.subTest(daily=daily, monthly=monthly):
                self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED='true',
                              HOOKRELAY_ENVIRONMENT='production',
                              HOOKRELAY_EMAIL_FROM_ADDRESS='notifications@notify.hook-relay.dev',
                              HOOKRELAY_EMAIL_BUDGET_DAILY=daily, HOOKRELAY_EMAIL_BUDGET_MONTHLY=monthly)

                # When
                result = self.run_function('check_email_settings')

                # Then
                self.assertEqual(0, result.returncode, result.stderr)

    def test_givenEmailDisabledWithAMonthlyBudgetOfZero_whenChecked_thenAccepted(self):
        # Given: production before it sends (no share yet, docs/EMAIL_PLAN.md Section 7.5)
        self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED='false',
                      HOOKRELAY_EMAIL_BUDGET_DAILY='0', HOOKRELAY_EMAIL_BUDGET_MONTHLY='0')

        # When
        result = self.run_function('check_email_settings')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenConsoleEnabledWithEmailDisabled_whenChecked_thenRefusedAsTheBackendWould(self):
        # Given: CFG-EMAIL-CONSOLE (docs/EMAIL_PLAN.md E3)
        self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_CONSOLE_ENABLED='true',
                      HOOKRELAY_EMAIL_ENABLED='false')

        # When
        result = self.run_function('check_email_settings')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('CFG-21', result.stderr)
        self.assertIn('HOOKRELAY_EMAIL_ENABLED=true', result.stderr)

    def test_givenConsoleAndEmailDisabled_whenChecked_thenAccepted(self):
        # Given: the beta's state (decision D-E28)
        self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_CONSOLE_ENABLED='false',
                      HOOKRELAY_EMAIL_ENABLED='false')

        # When
        result = self.run_function('check_email_settings')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenPlaceholderSenderOrReplyTo_whenChecked_thenRefusedNamingTheVariable(self):
        # The .env.prod.example values and the other reserved names (decision D-E62)
        cases = {'example sender': ('HOOKRELAY_EMAIL_FROM_ADDRESS', 'notifications@notify.example.com'),
                 'example.org sender': ('HOOKRELAY_EMAIL_FROM_ADDRESS', 'notifications@example.org'),
                 'invalid sender': ('HOOKRELAY_EMAIL_FROM_ADDRESS', 'notifications@mail.invalid'),
                 'localhost sender': ('HOOKRELAY_EMAIL_FROM_ADDRESS', 'notifications@localhost'),
                 'example reply-to': ('HOOKRELAY_EMAIL_REPLY_TO', 'support@example.com'),
                 'upper-case example sender': ('HOOKRELAY_EMAIL_FROM_ADDRESS', 'notifications@Notify.EXAMPLE.Com'),
                 'upper-case invalid reply-to': ('HOOKRELAY_EMAIL_REPLY_TO', 'support@Mail.INVALID'),
                 # The reserved .test top-level domain (review M1), as Keycloak's SMTP sender check
                 'test sender': ('HOOKRELAY_EMAIL_FROM_ADDRESS', 'notifications@notify.beta.hook-relay.test'),
                 'test reply-to': ('HOOKRELAY_EMAIL_REPLY_TO', 'support@mail.test'),
                 'upper-case test reply-to': ('HOOKRELAY_EMAIL_REPLY_TO', 'support@Example.TEST')}
        for label, (name, value) in cases.items():
            with self.subTest(label):
                # Given
                values = {'HOOKRELAY_EMAIL_FROM_ADDRESS': 'notifications@notify.beta.hook-relay.dev', name: value}
                self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED='true', **values)

                # When
                result = self.run_function('check_email_settings')

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn(f'{name} is still a placeholder', result.stderr)

    def test_givenDomainsMerelyContainingAPlaceholderName_whenChecked_thenAccepted(self):
        for address in ('notifications@notify.counterexample.com', 'notifications@notify.example-mail.dev',
                        'notifications@notify.contest.dev'):
            with self.subTest(address):
                # Given
                self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED='true',
                              HOOKRELAY_ENVIRONMENT='production', HOOKRELAY_EMAIL_FROM_ADDRESS=address)

                # When
                result = self.run_function('check_email_settings')

                # Then
                self.assertEqual(0, result.returncode, result.stderr)

    def test_givenSenderOnTheEnvironmentsSendingDomain_whenChecked_thenAccepted(self):
        # Given: decision D-E59's domains, in any case (domains are case-insensitive, review L8)
        cases = {'beta': ('beta', 'notifications@notify.beta.hook-relay.dev'),
                 'staging': ('staging', 'notifications@notify.staging.hook-relay.dev'),
                 'production': ('production', 'notifications@notify.hook-relay.dev'),
                 'upper-case beta': ('beta', 'Notifications@Notify.BETA.Hook-Relay.dev'),
                 'production apex starting with beta': ('production', 'notifications@notify.betamax.example-mail.dev')}
        for label, (environment, address) in cases.items():
            with self.subTest(label):
                self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED='true',
                              HOOKRELAY_ENVIRONMENT=environment, HOOKRELAY_EMAIL_FROM_ADDRESS=address)

                # When
                result = self.run_function('check_email_settings')

                # Then
                self.assertEqual(0, result.returncode, f'{label}: {result.stderr}')

    def test_givenSenderOutsideTheEnvironmentsSendingDomain_whenChecked_thenRefusedNamingTheDomain(self):
        # Given: review M1; a file copied from another host must not send as that host's domain
        cases = {'staging domain on the beta': ('beta', 'notifications@notify.staging.hook-relay.dev'),
                 'production domain on the beta': ('beta', 'notifications@notify.hook-relay.dev'),
                 'beta domain on staging': ('staging', 'notifications@notify.beta.hook-relay.dev'),
                 'another subdomain on staging': ('staging', 'notifications@mail.staging.hook-relay.dev'),
                 'beta domain in production': ('production', 'notifications@notify.beta.hook-relay.dev'),
                 'staging domain in production': ('production', 'notifications@notify.staging.hook-relay.dev'),
                 'upper-case staging domain in production': ('production', 'notifications@NOTIFY.Staging.hook-relay.dev'),
                 'the apex in production': ('production', 'notifications@hook-relay.dev'),
                 'notify without a domain in production': ('production', 'notifications@notify.dev'),
                 'beta prefix without a domain': ('beta', 'notifications@notify.beta.dev')}
        for label, (environment, address) in cases.items():
            with self.subTest(label):
                self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED='true',
                              HOOKRELAY_ENVIRONMENT=environment, HOOKRELAY_EMAIL_FROM_ADDRESS=address)

                # When
                result = self.run_function('check_email_settings')

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn('HOOKRELAY_EMAIL_FROM_ADDRESS must be on', result.stderr)
                expected = 'notify.<domain>' if environment == 'production' else f'notify.{environment}.<domain>'
                self.assertIn(expected, result.stderr)

    def test_givenEmailEnabledWithoutAKnownEnvironment_whenChecked_thenRefused(self):
        # Given: the environment names the sending domain; check_environment_file refuses an unknown name
        # first (check_environment_name), and the sender gate alone refuses it too (check_notify_sender)
        for environment in (None, '', 'smoke', 'Production'):
            with self.subTest(environment=environment):
                values = {} if environment is None else {'HOOKRELAY_ENVIRONMENT': environment}
                self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED='true',
                              HOOKRELAY_EMAIL_FROM_ADDRESS='notifications@notify.hook-relay.dev', **values)

                # When
                result = self.run_function('check_email_settings')

                # Then
                self.assertEqual(1, result.returncode)
                self.assertIn('HOOKRELAY_ENVIRONMENT must be beta, staging or production', result.stderr)

    def test_givenDeployScript_whenTheEnvironmentFileIsChecked_thenTheNameIsCheckedBeforeEitherSender(self):
        # Given
        text = DEPLOY_SCRIPT.read_text(encoding='utf-8')
        body = text.split('\ncheck_environment_file() {\n', 1)[1].split('\n}\n', 1)[0] + '\n'

        # When
        name = body.index('\tcheck_environment_name\n')

        # Then: the alert sender and the email sender gates read a known HOOKRELAY_ENVIRONMENT
        self.assertLess(name, body.index('\tcheck_alert_receiver\n'))
        self.assertLess(name, body.index('\tcheck_email_settings\n'))

    def test_givenTheSameSender_whenTheEmailAndTheAlertGatesCheckIt_thenBothDecideAlike(self):
        # Given: decision 52, one notify.<environment> rule for the backend's and Alertmanager's senders
        cases = (('beta', 'notify.beta.hook-relay.dev', True), ('beta', 'Notify.BETA.Hook-Relay.dev', True),
                 ('production', 'notify.hook-relay.dev', True), ('production', 'notify.betamax.example-mail.dev', True),
                 ('beta', 'notify.beta.dev', False), ('production', 'notify.dev', False),
                 ('beta', 'notify.beta.hook_relay.dev', False), ('beta', 'notify.staging.hook-relay.dev', False),
                 ('beta', 'notify-beta.hook-relay.dev', False), ('production', 'notify.beta.hook-relay.dev', False),
                 ('production', 'notify.staging.hook-relay.dev', False), ('production', 'hook-relay.dev', False),
                 ('beta', 'notify.beta.example.com', False), ('production', 'notify.hook-relay.test', False))
        for environment, domain, accepted in cases:
            for gate, name in (('check_email_settings', 'HOOKRELAY_EMAIL_FROM_ADDRESS'),
                               ('check_alert_sender', 'HOOKRELAY_ALERT_SMTP_FROM')):
                with self.subTest(environment=environment, domain=domain, gate=gate):
                    self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED='true',
                                  HOOKRELAY_ENVIRONMENT=environment, **{name: f'sender@{domain}'})

                    # When
                    result = self.run_function(gate)

                    # Then
                    self.assertEqual(0 if accepted else 1, result.returncode, result.stderr)
                    if not accepted:
                        self.assertIn(name, result.stderr)

    def test_givenEmailDisabled_whenEnvironmentIsNotADeploymentName_thenTheSenderIsNotChecked(self):
        # Given: the gate applies only with email enabled
        self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED='false', HOOKRELAY_ENVIRONMENT='smoke',
                      HOOKRELAY_EMAIL_FROM_ADDRESS='notifications@notify.example.com')

        # When
        result = self.run_function('check_email_settings')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenEnvironmentExample_whenRead_thenEmailBudgetsAreTheOverlayDefaults(self):
        # Given
        example = (DEPLOY_SCRIPT.parent.parent / '.env.prod.example').read_text(encoding='utf-8')
        overlay = (DEPLOY_SCRIPT.parent.parent / 'compose.email.yml').read_text(encoding='utf-8')

        # When / Then: one documented default per window (a third of the backends' share, D-E60)
        self.assertIn('\nHOOKRELAY_EMAIL_BUDGET_DAILY=20\n', example)
        self.assertIn('\nHOOKRELAY_EMAIL_BUDGET_MONTHLY=500\n', example)
        self.assertIn('${HOOKRELAY_EMAIL_BUDGET_DAILY:-20}', overlay)
        self.assertIn('${HOOKRELAY_EMAIL_BUDGET_MONTHLY:-500}', overlay)

    def test_givenEmailEnabledWithoutTheKeyFile_whenSecretChecked_thenRefusedNamingTheFile(self):
        # Given
        self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED='true')

        # When
        result = self.run_function('check_email_secret "$1"', f'set -- {self.secrets_dir}')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('HOOKRELAY_EMAIL_ENABLED=true requires the secret file resend-api-key', result.stderr)

    def test_givenMalformedOrSharedResendKey_whenSecretChecked_thenRefusedWithoutTheValue(self):
        shared = 're_' + secrets.token_hex(8) + '_' + secrets.token_hex(12)
        cases = {'no prefix': (secrets.token_hex(20), {}, 'must be a Resend API key'),
                 'short': ('re_' + 'a' * 19, {}, 'must be a Resend API key'),
                 'Keycloak SMTP password reused': (shared, {'keycloak-smtp-password': shared},
                                                   'must differ from keycloak-smtp-password'),
                 "Alertmanager's SMTP password reused": (shared, {'alertmanager-smtp-password': shared},
                                                         'must differ from alertmanager-smtp-password')}
        for label, (key, others, message) in cases.items():
            with self.subTest(label):
                # Given: each component sends with its own Resend key
                self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED='true')
                (self.secrets_dir / 'resend-api-key').write_text(key + '\n')
                for name in ('keycloak-smtp-password', 'alertmanager-smtp-password'):
                    other = self.secrets_dir / name
                    if name in others:
                        other.write_text(others[name] + '\n')
                    else:
                        other.unlink(missing_ok=True)

                # When
                result = self.run_function('check_email_secret "$1"', f'set -- {self.secrets_dir}')

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn(message, result.stderr)
                self.assertNotIn(key, result.stdout + result.stderr)

    def test_givenEmailEnabledWithAWellFormedKey_whenSecretChecked_thenAccepted(self):
        # Given: a synthetic key of the documented shape, and Keycloak's and Alertmanager's own keys
        self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED='true')
        (self.secrets_dir / 'resend-api-key').write_text('re_' + secrets.token_hex(8) + '_' + secrets.token_hex(12))
        (self.secrets_dir / 'keycloak-smtp-password').write_text('re_' + secrets.token_hex(16) + '\n')
        (self.secrets_dir / 'alertmanager-smtp-password').write_text('re_' + secrets.token_hex(16) + '\n')

        # When
        result = self.run_function('check_email_secret "$1"', f'set -- {self.secrets_dir}')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenEmailSwitch_whenOverlaysSelected_thenOnlyTrueAddsTheOverlayAndItsSecret(self):
        for enabled, expected in (('true', True), ('false', False)):
            with self.subTest(enabled=enabled):
                # Given
                self.settings(KEYCLOAK_SMTP_ENABLED='false', HOOKRELAY_EMAIL_ENABLED=enabled)

                # When
                result = self.run_function('add_compose_overlays; printf "%s\\n" "${compose_files[@]}" "${secret_files[@]}"')

                # Then: check_secrets then requires the key file with the overlay that mounts it
                self.assertEqual(0, result.returncode, result.stderr)
                lines = result.stdout.splitlines()
                self.assertEqual(expected, f'{REPOSITORY}/deploy/compose.email.yml' in lines)
                self.assertEqual(expected, 'resend-api-key' in lines)

    def test_givenDeployScript_whenRun_thenTheOverlaysAndTheirSecretsAreAddedBeforeComposeRuns(self):
        # Given
        text = DEPLOY_SCRIPT.read_text(encoding='utf-8')
        main = text.split('if [ "${BASH_SOURCE[0]}" != "$0" ]; then\n\treturn 0\nfi\n', 1)[1]
        secrets_body = text.split('\ncheck_secrets() {\n', 1)[1].split('\n}\n', 1)[0]

        # When
        overlays = main.index('\nadd_compose_overlays\n')

        # Then
        self.assertLess(overlays, main.index('\ncheck_secrets\n'))
        self.assertLess(overlays, main.index('compose config --quiet'))
        self.assertIn('email_file=$deploy_dir/compose.email.yml', text)
        self.assertIn('\tcheck_email_secret "$directory"', secrets_body)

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


# The monitoring of ADR-040: the receiver mode, the overlays, the SMTP relay egress and the smoke.
VALID_EMAIL = {'HOOKRELAY_ALERT_RECEIVER': 'email', 'HOOKRELAY_ENVIRONMENT': 'beta',
               'HOOKRELAY_PUBLIC_HOST': 'api.hook-relay.dev',
               'HOOKRELAY_ALERT_SMTP_HOST': 'smtp.resend.com', 'HOOKRELAY_ALERT_SMTP_PORT': '465',
               'HOOKRELAY_ALERT_SMTP_FROM': 'alerts@notify.beta.hook-relay.dev',
               'HOOKRELAY_ALERT_SMTP_TO': 'operations@hook-relay.dev', 'HOOKRELAY_ALERT_SMTP_USERNAME': 'resend'}
STAGING_PRIVATE = {'HOOKRELAY_ALERT_RECEIVER': 'private', 'HOOKRELAY_ENVIRONMENT': 'staging',
                   'HOOKRELAY_PUBLIC_HOST': 'api.staging.hook-relay.dev'}
# nft list chain as nftables 1.0.9 prints it; {rule} is filled per test.
RELAY_CHAIN = 'table inet hookrelay_egress {{\n\tchain alert_smtp_targets {{\n{rule}\t}}\n}}\n'
# The dead man's switch's chain (HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true fills it with this rule).
HEARTBEAT_CHAIN = 'table inet hookrelay_egress {{\n\tchain alert_heartbeat_targets {{\n{rule}\t}}\n}}\n'
HEARTBEAT_ADMITTED = '\t\ttcp dport 443 accept\n'
# alert_secrets: the /fail URL as render-secrets.sh derives it (decision 47).
DERIVED = object()
FAKE_RELAY_NFT = """#!/usr/bin/env bash
state=$(dirname "$0")/state
case "$*" in
"list chain inet hookrelay_egress alert_smtp_targets") [ -f "$state/relay-chain" ] && cat "$state/relay-chain" ;;
"list chain inet hookrelay_egress alert_heartbeat_targets") [ -f "$state/heartbeat-chain" ] && cat "$state/heartbeat-chain" ;;
*) exit 1 ;;
esac
"""
# Records any name resolution: the relay check must never resolve or compare addresses (review M1).
FAKE_GETENT = """#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$(dirname "$0")/state/getent.log"
exit 2
"""
# A renderer that accepts every setting, so only deploy.sh's own receiver rules can refuse (review L1).
ACCEPTING_RENDERER = """#!/usr/bin/env python3
import pathlib, sys
pathlib.Path(__file__).with_name('render-calls').open('a').write(' '.join(sys.argv[1:]) + '\\n')
"""


class MonitoringDeployTest(unittest.TestCase):
    """ADR-040: deploy.sh refuses a host without alert email unless it is the staging host, selects
    compose.alert-private.yml only for private receivers, requires the loaded firewall to admit the
    relay's port (never resolving its addresses), signals a reload in every start mode, and its smoke
    requires successful reloads, the monitoring services and the routed heartbeat."""

    # The fakes and helpers of DeployScriptTest, without inheriting its tests.
    setUp = DeployScriptTest.setUp
    tearDown = DeployScriptTest.tearDown
    settings = DeployScriptTest.settings
    run_function = DeployScriptTest.run_function
    fake = DeployScriptTest.fake
    docker_calls = DeployScriptTest.docker_calls
    recording_docker = DeployScriptTest.recording_docker

    def check_receiver(self, **settings):
        self.settings(**settings)
        return self.run_function('check_alert_receiver')

    # ==================== ENVIRONMENT NAME ====================

    def test_givenKnownEnvironmentName_whenChecked_thenAccepted(self):
        for name in ('beta', 'staging', 'production'):
            with self.subTest(name):
                # Given
                self.settings(HOOKRELAY_ENVIRONMENT=name)

                # When
                result = self.run_function('check_environment_name')

                # Then
                self.assertEqual(0, result.returncode, result.stderr)

    def test_givenUnknownEnvironmentName_whenChecked_thenDeployRefused(self):
        for name in ('', 'smoke', 'Beta', 'beta-1', 'stagingx', 'prod'):
            with self.subTest(name=name):
                # Given
                self.settings(HOOKRELAY_ENVIRONMENT=name)

                # When
                result = self.run_function('check_environment_name')

                # Then
                self.assertEqual(1, result.returncode)
                self.assertIn('HOOKRELAY_ENVIRONMENT must be beta, staging or production', result.stderr)

    # ==================== RECEIVER MODE ====================

    def test_givenEmailOrStagingPrivate_whenChecked_thenAccepted(self):
        for label, settings in (('email on the beta host', VALID_EMAIL), ('private on staging', STAGING_PRIVATE)):
            with self.subTest(label):
                # When
                result = self.check_receiver(**settings)

                # Then
                self.assertEqual(0, result.returncode, result.stderr)

    def test_givenNoEmailOutsideStaging_whenChecked_thenDeployRefused(self):
        cases = {
            'private on the beta host': (dict(VALID_EMAIL, HOOKRELAY_ALERT_RECEIVER='private'), 'staging host only'),
            'private in production': (dict(VALID_EMAIL, HOOKRELAY_ALERT_RECEIVER='private', HOOKRELAY_ENVIRONMENT='production'),
                                      'staging host only'),
            'no receiver mode': ({key: value for key, value in VALID_EMAIL.items() if key != 'HOOKRELAY_ALERT_RECEIVER'},
                                 'must be email'),
            'webhook': (dict(VALID_EMAIL, HOOKRELAY_ALERT_RECEIVER='webhook'), 'must be email'),
            'placeholder relay': (dict(VALID_EMAIL, HOOKRELAY_ALERT_SMTP_HOST='smtp.example.com'),
                                  'alert receiver settings are invalid'),
            'port 25': (dict(VALID_EMAIL, HOOKRELAY_ALERT_SMTP_PORT='25'), 'alert receiver settings are invalid'),
        }
        for label, (settings, message) in cases.items():
            with self.subTest(label):
                # When
                result = self.check_receiver(**settings)

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn(message, result.stderr)
                self.assertEqual([], self.docker_calls())

    def isolated_receiver_check(self, **settings):
        """check_alert_receiver of a copy of deploy.sh whose renderer accepts everything, so that a
        refusal can come only from the shell's own rules."""
        deploy = self.work / 'repo' / 'deploy'
        (deploy / 'bin').mkdir(parents=True)
        (deploy / 'observability' / 'bin').mkdir(parents=True)
        shutil.copy2(DEPLOY_SCRIPT, deploy / 'bin' / 'deploy.sh')
        renderer = deploy / 'observability' / 'bin' / 'render-alertmanager.py'
        renderer.write_text(ACCEPTING_RENDERER)
        renderer.chmod(0o755)
        self.settings(**settings)
        script = 'set -euo pipefail; deploy=$1; settings=$2; set --; source "$deploy"; env_file=$settings; check_alert_receiver'
        result = subprocess.run(['bash', '-c', script, 'test', str(deploy / 'bin' / 'deploy.sh'), str(self.env_file)],
                                capture_output=True, text=True, timeout=60, check=False,
                                env=dict(os.environ, PATH=f'{self.bin}:{os.environ["PATH"]}'))
        calls = renderer.with_name('render-calls')
        return result, calls.read_text().splitlines() if calls.exists() else []

    def test_givenPrivateWithoutBothStagingFacts_whenTheShellGateAloneDecides_thenDeployRefused(self):
        cases = {
            'the beta host': (dict(STAGING_PRIVATE, HOOKRELAY_ENVIRONMENT='beta', HOOKRELAY_PUBLIC_HOST='api.hook-relay.dev'),
                              'staging host only'),
            'staging name on the beta host name': (dict(STAGING_PRIVATE, HOOKRELAY_PUBLIC_HOST='api.hook-relay.dev'),
                                                   'must be one label under staging.hook-relay.dev'),
            'a host name that only contains staging': (dict(STAGING_PRIVATE, HOOKRELAY_PUBLIC_HOST='api.mystaging.hook-relay.dev'),
                                                       'must be one label under staging.hook-relay.dev'),
            # Re-review L-a: a "staging" label anywhere but under the project's own staging zone.
            'staging as a label of another domain': (dict(STAGING_PRIVATE,
                                                          HOOKRELAY_PUBLIC_HOST='api.hook-relay.dev.staging.acme-corp.com'),
                                                     'must be one label under staging.hook-relay.dev'),
            'the staging zone as a prefix of another domain': (dict(STAGING_PRIVATE,
                                                                    HOOKRELAY_PUBLIC_HOST='api.staging.hook-relay.dev.evil.com'),
                                                               'must be one label under staging.hook-relay.dev'),
            'two labels under the staging zone': (dict(STAGING_PRIVATE, HOOKRELAY_PUBLIC_HOST='a.api.staging.hook-relay.dev'),
                                                  'must be one label under staging.hook-relay.dev'),
            'the staging zone itself': (dict(STAGING_PRIVATE, HOOKRELAY_PUBLIC_HOST='staging.hook-relay.dev'),
                                        'must be one label under staging.hook-relay.dev'),
            'production with a staging host name': (dict(STAGING_PRIVATE, HOOKRELAY_ENVIRONMENT='production'),
                                                    'staging host only'),
        }
        for label, (settings, message) in cases.items():
            with self.subTest(label):
                # When
                result, calls = self.isolated_receiver_check(**settings)
                subprocess.run(['rm', '-rf', str(self.work / 'repo')], check=True)

                # Then: refused before the renderer is asked
                self.assertEqual(1, result.returncode, label)
                self.assertIn(message, result.stderr)
                self.assertEqual([], calls)

    def test_givenPrivateOnTheStagingHost_whenTheShellGateAloneDecides_thenTheRendererChecksNext(self):
        # When
        result, calls = self.isolated_receiver_check(**STAGING_PRIVATE)

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([f'--env-file {self.env_file} --check'], calls)

    # ==================== ALERT SENDER DOMAIN (maintainer, 2026-12-12) ====================

    def test_givenSenderOnTheEnvironmentsNotifyDomain_whenTheShellGateAloneDecides_thenTheRendererChecksNext(self):
        cases = {
            'beta on notify.beta': dict(VALID_EMAIL),
            'production on notify': dict(VALID_EMAIL, HOOKRELAY_ENVIRONMENT='production',
                                         HOOKRELAY_ALERT_SMTP_FROM='alerts@notify.hook-relay.dev'),
            'mixed case': dict(VALID_EMAIL, HOOKRELAY_ALERT_SMTP_FROM='Alerts@Notify.Beta.Hook-Relay.Dev'),
            # the staging host sends no mail, so its sender is not looked at
            'staging in private mode': dict(STAGING_PRIVATE, HOOKRELAY_ALERT_SMTP_FROM='alerts@notify.hook-relay.dev'),
        }
        for label, settings in cases.items():
            with self.subTest(label):
                # When
                result, calls = self.isolated_receiver_check(**settings)
                subprocess.run(['rm', '-rf', str(self.work / 'repo')], check=True)

                # Then
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual([f'--env-file {self.env_file} --check'], calls)

    def test_givenSenderOffTheEnvironmentsNotifyDomain_whenTheShellGateAloneDecides_thenDeployRefused(self):
        production = dict(VALID_EMAIL, HOOKRELAY_ENVIRONMENT='production')
        cases = {
            'beta on the production domain': (dict(VALID_EMAIL, HOOKRELAY_ALERT_SMTP_FROM='alerts@notify.hook-relay.dev'),
                                              'notify.beta.<domain>'),
            'production on the beta domain': (dict(production, HOOKRELAY_ALERT_SMTP_FROM='alerts@notify.beta.hook-relay.dev'),
                                              'never notify.beta.<domain> or notify.staging.<domain>'),
            'production on the staging domain': (dict(production, HOOKRELAY_ALERT_SMTP_FROM='alerts@notify.staging.hook-relay.dev'),
                                                 'never notify.beta.<domain> or notify.staging.<domain>'),
            'production on the beta domain in upper case': (
                dict(production, HOOKRELAY_ALERT_SMTP_FROM='alerts@NOTIFY.BETA.hook-relay.dev'), 'never notify.beta.<domain>'),
            'production without the notify subdomain': (dict(production, HOOKRELAY_ALERT_SMTP_FROM='alerts@hook-relay.dev'),
                                                        'notify.<domain> (such as notify.hook-relay.dev)'),
            'a look-alike beta domain': (dict(VALID_EMAIL, HOOKRELAY_ALERT_SMTP_FROM='alerts@notify-beta.hook-relay.dev'),
                                         'notify.beta.<domain>'),
            'a placeholder domain': (dict(VALID_EMAIL, HOOKRELAY_ALERT_SMTP_FROM='alerts@notify.beta.example.com'),
                                     'HOOKRELAY_ALERT_SMTP_FROM is still a placeholder'),
            'a .test domain': (dict(VALID_EMAIL, HOOKRELAY_ALERT_SMTP_FROM='alerts@notify.beta.hookrelay.test'),
                               'HOOKRELAY_ALERT_SMTP_FROM is still a placeholder'),
        }
        for label, (settings, message) in cases.items():
            with self.subTest(label):
                # When
                result, calls = self.isolated_receiver_check(**settings)
                subprocess.run(['rm', '-rf', str(self.work / 'repo')], check=True)

                # Then: refused by the shell before the renderer is asked
                self.assertEqual(1, result.returncode, label)
                self.assertIn(message, result.stderr)
                self.assertIn('HOOKRELAY_ALERT_SMTP_FROM', result.stderr)
                self.assertEqual([], calls)

    def test_givenEmailModeOnTheStagingHost_whenTheShellGateAloneDecides_thenDeployRefused(self):
        # Given: staging with email and a sender on its own notify domain, which would pass the sender gate
        settings = dict(VALID_EMAIL, HOOKRELAY_ENVIRONMENT='staging', HOOKRELAY_PUBLIC_HOST='api.staging.hook-relay.dev',
                        HOOKRELAY_ALERT_SMTP_FROM='alerts@notify.staging.hook-relay.dev')

        # When
        result, calls = self.isolated_receiver_check(**settings)

        # Then: refused before the renderer is asked, pointing to private mode
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('HOOKRELAY_ALERT_RECEIVER=email is refused on the staging host', result.stderr)
        self.assertIn('set HOOKRELAY_ALERT_RECEIVER=private', result.stderr)
        self.assertEqual([], calls)

    def test_givenDeployScript_whenTheEnvironmentFileIsChecked_thenTheNameAndTheReceiverModeAreChecked(self):
        # Given
        text = DEPLOY_SCRIPT.read_text(encoding='utf-8')

        # When
        body = text.split('\ncheck_environment_file() {\n', 1)[1].split('\n}\n', 1)[0]

        # Then: before the first container changes, like every other setting
        self.assertIn('\tcheck_environment_name\n\tcheck_alert_receiver\n', body + '\n')
        self.assertIn('HOOKRELAY_ALERT_RECEIVER', text.split('required_settings=(', 1)[1].split(')', 1)[0])

    # ==================== OVERLAYS ====================

    def overlays(self, **settings):
        self.settings(**settings)
        return self.run_function('add_compose_overlays; printf "%s\\n" "${compose_files[@]}"')

    def test_givenReceiverMode_whenOverlaysSelected_thenOnlyPrivateAddsTheStagingOverlay(self):
        cases = {'email': (VALID_EMAIL, []),
                 'private': (STAGING_PRIVATE, ['-f', f'{REPOSITORY}/deploy/compose.alert-private.yml']),
                 'email with Keycloak SMTP': (dict(VALID_EMAIL, KEYCLOAK_SMTP_ENABLED='true'),
                                              ['-f', f'{REPOSITORY}/deploy/compose.smtp.yml'])}
        for label, (settings, expected) in cases.items():
            with self.subTest(label):
                # When
                result = self.overlays(**dict({'KEYCLOAK_SMTP_ENABLED': 'false'}, **settings))

                # Then
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(['-f', f'{REPOSITORY}/deploy/compose.prod.yml', *expected], result.stdout.split())

    # ==================== SMTP RELAY EGRESS (review M1) ====================

    def relay(self, rule, heartbeat_rule=HEARTBEAT_ADMITTED, **settings):
        self.fake('nft', FAKE_RELAY_NFT)
        self.fake('getent', FAKE_GETENT)
        if rule is not None:
            (self.state / 'relay-chain').write_text(RELAY_CHAIN.format(rule=rule))
        if heartbeat_rule is not None:
            (self.state / 'heartbeat-chain').write_text(HEARTBEAT_CHAIN.format(rule=heartbeat_rule))
        self.settings(**dict(VALID_EMAIL, **settings))
        return self.run_function('check_alert_egress')

    def test_givenRelayPortAdmitted_whenChecked_thenAcceptedWithoutResolvingTheRelay(self):
        cases = {'public addresses on the port (the default)': '\t\ttcp dport 465 accept\n',
                 'pinned static addresses (optional)': '\t\tip daddr @alert_smtp_v4 tcp dport 465 accept\n'}
        for label, rule in cases.items():
            with self.subTest(label):
                # When
                result = self.relay(rule)

                # Then: nothing is resolved, so a changed relay address never blocks a deploy or a rollback
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertFalse((self.state / 'getent.log').exists())

    def test_givenRelayPortNotAdmitted_whenChecked_thenDeployRefused(self):
        cases = {
            'no relay rule (egress.conf without the port)': (None, {}),
            'an empty chain': ('', {}),
            'another port': ('\t\ttcp dport 587 accept\n', {}),
            'a port that only starts with it': ('\t\ttcp dport 4650 accept\n', {}),
            'the environment file on 587': ('\t\ttcp dport 465 accept\n', {'HOOKRELAY_ALERT_SMTP_PORT': '587'}),
        }
        for label, (rule, settings) in cases.items():
            with self.subTest(label):
                (self.state / 'relay-chain').unlink(missing_ok=True)

                # When
                result = self.relay(rule, **settings)

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn("does not admit the SMTP relay's port", result.stderr)

    # ==================== DEAD MAN'S SWITCH EGRESS AND SECRET (ADR-040) ====================

    def test_givenHeartbeatHttpsNotAdmitted_whenChecked_thenDeployRefused(self):
        cases = {
            'no heartbeat rule (egress.conf without HOOKRELAY_ALERT_HEARTBEAT_EGRESS)': None,
            'an empty chain': '',
            'another port': '\t\ttcp dport 8443 accept\n',
            'a port that only starts with 443': '\t\ttcp dport 4430 accept\n',
        }
        for label, rule in cases.items():
            with self.subTest(label):
                (self.state / 'heartbeat-chain').unlink(missing_ok=True)

                # When: the SMTP relay's port is admitted, only the dead man's switch is not
                result = self.relay('\t\ttcp dport 465 accept\n', heartbeat_rule=rule)

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn("does not admit Alertmanager's HTTPS to Healthchecks.io", result.stderr)
                self.assertIn('HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true', result.stderr)

    def test_givenHeartbeatHttpsAdmitted_whenChecked_thenAccepted(self):
        # When
        result = self.relay('\t\ttcp dport 465 accept\n', heartbeat_rule=HEARTBEAT_ADMITTED)

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenPrivateReceivers_whenHeartbeatEgressChecked_thenNoneIsRequired(self):
        # Given: the staging host has no relay and no dead man's switch in its firewall
        self.fake('nft', FAKE_RELAY_NFT)
        self.settings(**STAGING_PRIVATE)

        # When
        result = self.run_function('check_alert_egress')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenPrivateReceiversWithAnyHeartbeatRule_whenEgressChecked_thenDeployRefused(self):
        # Given: the staging host's chain alert_heartbeat_targets holds a rule, the loader's (egress.conf
        # HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true) or any other, although it pings nothing
        cases = {'the loader\'s HTTPS rule': HEARTBEAT_ADMITTED,
                 'HTTPS to one address': '\t\tip daddr 203.0.113.7 tcp dport 443 accept\n',
                 'another port': '\t\ttcp dport 8443 accept\n',
                 'a counter only': '\t\tcounter packets 0 bytes 0\n'}
        for label, rule in cases.items():
            with self.subTest(label):
                self.fake('nft', FAKE_RELAY_NFT)
                (self.state / 'heartbeat-chain').write_text(HEARTBEAT_CHAIN.format(rule=rule))
                self.settings(**STAGING_PRIVATE)

                # When
                result = self.run_function('check_alert_egress')

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn("has no dead man's switch, but the loaded firewall's chain alert_heartbeat_targets is not empty",
                              result.stderr)
                self.assertIn('leave HOOKRELAY_ALERT_HEARTBEAT_EGRESS empty', result.stderr)

    def test_givenPrivateReceiversWithAnEmptyHeartbeatChain_whenEgressChecked_thenAccepted(self):
        # Given: the chain as nft lists it when it holds no rule
        self.fake('nft', FAKE_RELAY_NFT)
        (self.state / 'heartbeat-chain').write_text(HEARTBEAT_CHAIN.format(rule=''))
        self.settings(**STAGING_PRIVATE)

        # When
        result = self.run_function('check_alert_egress')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def alert_secrets(self, heartbeat, failure=DERIVED, **settings):
        """A secrets directory that passes every check of check_keycloak_secrets except possibly the
        monitoring ones; heartbeat is the ping URL's content, or None for no file; failure is the /fail
        URL's content, None for no file, or DERIVED for what render-secrets.sh writes (heartbeat/fail)."""
        directory = self.work / 'alert-secrets'
        subprocess.run(['rm', '-rf', str(directory)], check=True)
        directory.mkdir(mode=0o700)
        database = 'k' * 40
        files = {'keycloak-db-password': database, 'spring.datasource.password': 'd' * 40,
                 'postgres-superuser-password': 's' * 40, 'keycloak.conf': f'db-password={database}',
                 'keycloak-dashboard-client-secret': 'c' * 43,
                 'hookrelay.console.keycloak-admin.client-secret': 'a' * 43,
                 'alertmanager-smtp-password': 'smtp-password-of-the-test'}
        if heartbeat is not None:
            files['alertmanager-heartbeat-url'] = heartbeat
        if failure is DERIVED and heartbeat is not None:
            files['alertmanager-heartbeat-fail-url'] = heartbeat + '/fail'
        elif failure is not None and failure is not DERIVED:
            files['alertmanager-heartbeat-fail-url'] = failure
        for name, content in files.items():
            (directory / name).write_text(content + '\n')
        self.settings(**dict(VALID_EMAIL, KEYCLOAK_SMTP_ENABLED='false', **settings))
        return self.run_function(f'check_keycloak_secrets {directory}')

    def test_givenEmailModeWithoutAValidHeartbeatUrl_whenSecretsChecked_thenDeployRefusedWithoutPrintingIt(self):
        uuid_path = '4d5d3a4e-6f0a-4c52-9c63-2f2a1c1e7b10'
        cases = {
            'no secret file': None,
            'an empty file': '',
            'plain HTTP': f'http://hc-ping.example.test/{uuid_path}',
            'another port': f'https://hc-ping.example.test:8443/{uuid_path}',
            'credentials': f'https://user:pass@hc-ping.example.test/{uuid_path}',
            'a query': f'https://hc-ping.example.test/{uuid_path}?create=1',
            'a template': 'https://hc-ping.example.test/{{ .GroupLabels }}',
            'two lines': f'https://hc-ping.example.test/{uuid_path}\nhttps://hc-ping.example.test/{uuid_path}',
            # Decision 47: the check's ping URL itself, so that /fail appended is its failure signal.
            'the failure signal': f'https://hc-ping.example.test/{uuid_path}/fail',
            'the start signal': f'https://hc-ping.example.test/{uuid_path}/start',
            'an exit status': f'https://hc-ping.example.test/{uuid_path}/1',
            'a trailing slash': f'https://hc-ping.example.test/{uuid_path}/',
        }
        for label, content in cases.items():
            with self.subTest(label):
                # When
                result = self.alert_secrets(content)

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn('requires the secret file alertmanager-heartbeat-url', result.stderr)
                self.assertNotIn(uuid_path, result.stdout + result.stderr)

    def test_givenEmailModeWithoutTheDerivedFailSignalUrl_whenSecretsChecked_thenDeployRefusedNamingTheRender(self):
        url = 'https://hc-ping.example.test/4d5d3a4e-6f0a-4c52-9c63-2f2a1c1e7b10'
        cases = {
            # A host unlocked before this release: rendered by the old render-secrets.sh.
            'no secret file': None,
            'an empty file': '',
            'the ping URL without /fail': url,
            "another check's failure signal": 'https://hc-ping.example.test/0b7a1e2f-7f1d-4c8e-8a51-3c2b9d0e6f21/fail',
            'the failure signal twice': url + '/fail/fail',
            'two lines': url + '/fail\n' + url + '/fail',
        }
        for label, failure in cases.items():
            with self.subTest(label):
                # When
                result = self.alert_secrets(url, failure)

                # Then: fail closed, before anything changes, and never printed
                self.assertEqual(1, result.returncode, label)
                self.assertIn('requires the secret file alertmanager-heartbeat-fail-url', result.stderr)
                self.assertIn('render the secrets with this checkout (deploy/bin/unlock.sh, or render-secrets.sh)', result.stderr)
                self.assertNotIn('4d5d3a4e', result.stdout + result.stderr)
                self.assertNotIn('0b7a1e2f', result.stdout + result.stderr)

    def test_givenEmailModeWithAHeartbeatUrl_whenSecretsChecked_thenAccepted(self):
        for label, content in (('the default port', 'https://hc-ping.example.test/4d5d3a4e-6f0a-4c52-9c63-2f2a1c1e7b10'),
                               ('port 443 spelled out', 'https://hc-ping.example.test:443/4d5d3a4e-6f0a-4c52-9c63-2f2a1c1e7b10')):
            with self.subTest(label):
                # When
                result = self.alert_secrets(content)

                # Then
                self.assertEqual(0, result.returncode, result.stderr)

    def test_givenPrivateModeWithoutAHeartbeatUrl_whenSecretsChecked_thenAccepted(self):
        # When: the staging host has neither the SMTP password nor the ping URL
        result = self.alert_secrets(None, **STAGING_PRIVATE)

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenPrivateModeWithAHeartbeatUrl_whenSecretsChecked_thenDeployRefusedWithoutPrintingIt(self):
        # Given: a ping URL in the staging host's store (it pings nothing)
        uuid_path = '4d5d3a4e-6f0a-4c52-9c63-2f2a1c1e7b10'

        # When
        result = self.alert_secrets(f'https://hc-ping.example.test/{uuid_path}', **STAGING_PRIVATE)

        # Then
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('has no dead man\'s switch: remove alertmanager-heartbeat-url', result.stderr)
        self.assertNotIn(uuid_path, result.stdout + result.stderr)

    def test_givenPrivateModeWithOnlyAFailSignalUrl_whenSecretsChecked_thenDeployRefusedWithoutPrintingIt(self):
        # Given: decision 47's derived file on the staging host (no ping URL), from a store of another host
        uuid_path = '4d5d3a4e-6f0a-4c52-9c63-2f2a1c1e7b10'

        # When
        result = self.alert_secrets(None, f'https://hc-ping.example.test/{uuid_path}/fail', **STAGING_PRIVATE)

        # Then
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn("has no dead man's switch: remove alertmanager-heartbeat-url", result.stderr)
        self.assertIn('alertmanager-heartbeat-fail-url is rendered', result.stderr)
        self.assertNotIn(uuid_path, result.stdout + result.stderr)

    def test_givenPrivateReceivers_whenEgressChecked_thenNoRelayIsRequired(self):
        # Given: the staging host without any relay in its firewall
        self.fake('nft', FAKE_RELAY_NFT)
        self.settings(**STAGING_PRIVATE)

        # When
        result = self.run_function('check_alert_egress')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)

    def test_givenDeployScript_whenRead_thenTheRelayCheckResolvesNoName(self):
        # Given
        text = DEPLOY_SCRIPT.read_text(encoding='utf-8')

        # When
        body = text.split('\ncheck_alert_egress() {\n', 1)[1].split('\n}\n', 1)[0]

        # Then
        self.assertNotIn('getent', body)
        self.assertNotIn('alert_smtp_v4 ', body.replace('@alert_smtp_v4 )', ''))

    # ==================== CADDY CONFIGURATION (R9.2-D2 follow-up) ====================

    # docker compose ... config --format json: state/caddy-config.json;
    # docker compose ... exec -T caddy sha256sum TARGET...: the SHA-256 of state/caddy-mounted/<name of
    # TARGET>, the file the running Caddy has mounted, or a failure when one is absent (not running, or
    # Docker Desktop after a checkout);
    # docker compose ... up ... --force-recreate caddy: mounts the checkout's files again (copies them to
    # state/caddy-mounted) unless state/caddy-recreate-stale exists, and fails when state/caddy-recreate-fails
    # exists. Every call is appended to state/docker.log.
    FAKE_CADDY_DOCKER = """#!/usr/bin/env bash
state=$(dirname "$0")/state
printf '%s\\n' "$*" >>"$state/docker.log"
case " $* " in
*" config --format json "*) cat "$state/caddy-config.json" ;;
*" exec -T caddy sha256sum "*)
  shift $(( $(printf '%s\\n' "$@" | grep -n -x -m 1 sha256sum | cut -d : -f 1) ))
  for target in "$@"; do
    mounted=$state/caddy-mounted/${target##*/}
    [ -f "$mounted" ] || { echo "sha256sum: $target: No such file or directory" >&2; exit 1; }
    printf '%s  %s\\n' "$(sha256sum <"$mounted" | cut -d ' ' -f 1)" "$target"
  done ;;
*" up --detach --wait --wait-timeout 300 --no-deps --force-recreate caddy "*)
  [ ! -e "$state/caddy-recreate-fails" ] || exit 1
  if [ ! -e "$state/caddy-recreate-stale" ]; then
    rm -rf "$state/caddy-mounted"; cp -R "$state/../../checkout" "$state/caddy-mounted"
  fi ;;
*) echo "fake docker: unexpected $*" >&2; exit 99 ;;
esac
"""
    CADDY_FILES = ('Caddyfile', 'hookrelay-site.caddy', 'edge-hardening.caddy', 'keycloak-site.caddy',
                   'dashboard-site.caddy')

    def caddy_checkout(self, mounted_changes=None, running=True, mounts=None):
        """A checkout's Caddy files, the compose configuration that bind-mounts them as compose.prod.yml does,
        and a running Caddy that mounted the same files except mounted_changes (name -> content, None for a
        file it shows no longer)."""
        self.fake('docker', self.FAKE_CADDY_DOCKER)
        checkout = self.work / 'checkout'
        checkout.mkdir(exist_ok=True)
        for name in self.CADDY_FILES:
            (checkout / name).write_text(f'# {name} of the checkout\n')
        targets = {'Caddyfile': '/etc/caddy/Caddyfile', 'edge-hardening.caddy': '/etc/caddy/snippets/edge-hardening.caddy'}
        volumes = mounts if mounts is not None else (
            [{'type': 'bind', 'source': str(checkout / name), 'target': targets.get(name, f'/etc/caddy/{name}'),
              'read_only': True, 'bind': {}} for name in self.CADDY_FILES]
            + [{'type': 'volume', 'source': 'caddy_data', 'target': '/data', 'volume': {}}])
        (self.state / 'caddy-config.json').write_text(json.dumps({'services': {'caddy': {'volumes': volumes}}}))
        if running:
            shutil.copytree(checkout, self.state / 'caddy-mounted')
            for name, content in (mounted_changes or {}).items():
                if content is None:
                    (self.state / 'caddy-mounted' / name).unlink()
                else:
                    (self.state / 'caddy-mounted' / name).write_text(content)

    def caddy_calls(self):
        return (self.state / 'docker.log').read_text().splitlines()

    def test_givenCaddyRunsTheCheckoutsFiles_whenApplied_thenItIsNotRecreated(self):
        # Given: the mounted files equal the checkout's
        self.caddy_checkout()

        # When
        result = self.run_function('apply_caddy_configuration')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("Caddy runs the checkout's configuration files", result.stdout)
        self.assertFalse([call for call in self.caddy_calls() if ' up ' in f' {call} '], self.caddy_calls())

    def test_givenCaddyConfigurationChangedOrUnreadable_whenApplied_thenCaddyIsRecreatedAndVerified(self):
        cases = {
            'a changed site file (Linux keeps the old file)': ({'hookrelay-site.caddy': '# the release before\n'}, True),
            'a changed snippet': ({'edge-hardening.caddy': '# the release before\n'}, True),
            'a file the container no longer shows (Docker Desktop)': ({'Caddyfile': None}, True),
            'Caddy not running': (None, False),
        }
        for label, (changes, running) in cases.items():
            with self.subTest(label):
                # Given
                shutil.rmtree(self.state / 'caddy-mounted', ignore_errors=True)
                (self.state / 'docker.log').unlink(missing_ok=True)
                self.caddy_checkout(changes, running=running)

                # When
                result = self.run_function('apply_caddy_configuration')

                # Then: compared, recreated (Compose sees no change of the caddy service), compared again
                self.assertEqual(0, result.returncode, result.stderr)
                calls = self.caddy_calls()
                recreations = [call for call in calls if call.endswith('up --detach --wait --wait-timeout 300 --no-deps --force-recreate caddy')]
                self.assertEqual(1, len(recreations), calls)
                compared = [index for index, call in enumerate(calls) if ' exec -T caddy sha256sum ' in call]
                self.assertEqual(2, len(compared), calls)
                self.assertLess(compared[0], calls.index(recreations[0]))
                self.assertGreater(compared[1], calls.index(recreations[0]))
                self.assertIn('/etc/caddy/snippets/edge-hardening.caddy', calls[compared[1]])
                self.assertIn('recreating Caddy', result.stdout)
                self.assertIn("Caddy recreated with the checkout's configuration files", result.stdout)

    def test_givenRecreatedCaddyStillWithoutTheCheckoutsFiles_whenApplied_thenTheDeploymentFails(self):
        # Given: the recreation leaves the old files mounted
        self.caddy_checkout({'hookrelay-site.caddy': '# the release before\n'})
        (self.state / 'caddy-recreate-stale').write_text('')

        # When
        result = self.run_function('apply_caddy_configuration')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn("the recreated Caddy has not mounted the checkout's configuration files", result.stderr)

    def test_givenCaddyFailsToStartAfterItsRecreation_whenApplied_thenTheDeploymentFailsNamingCaddy(self):
        # Given
        self.caddy_checkout({'hookrelay-site.caddy': '# the release before\n'})
        (self.state / 'caddy-recreate-fails').write_text('')

        # When
        result = self.run_function('apply_caddy_configuration')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('caddy did not start after its recreation', result.stderr)

    def test_givenCaddyServiceWithoutFileMounts_whenApplied_thenTheDeploymentFails(self):
        cases = {'no bind mount': [{'type': 'volume', 'source': 'caddy_data', 'target': '/data'}],
                 'a bind mount of a directory': [{'type': 'bind', 'source': '/', 'target': '/etc/caddy'}]}
        for label, mounts in cases.items():
            with self.subTest(label):
                # Given
                shutil.rmtree(self.state / 'caddy-mounted', ignore_errors=True)
                self.caddy_checkout(mounts=mounts)

                # When
                result = self.run_function('apply_caddy_configuration')

                # Then: refused before anything is compared or recreated
                self.assertEqual(1, result.returncode)
                self.assertIn("the caddy service's configuration mounts could not be read", result.stderr)
                self.assertFalse([call for call in self.caddy_calls() if 'caddy' in call.split()], self.caddy_calls())

    def test_givenDeployScript_whenRead_thenCaddyIsAppliedAfterTheStackStartsAndBeforeTheSmoke(self):
        # Given
        text = DEPLOY_SCRIPT.read_text(encoding='utf-8')

        # Then: in every mode, after start_stack (whose `up` may have recreated Caddy already) and before
        # the smoke, which then proves the edge answers with the applied files
        main = text.split('\ncheck_environment_file\n', 1)[1]
        self.assertEqual(1, main.count('\napply_caddy_configuration\n'))
        self.assertLess(main.index('\nstart_stack\n'), main.index('\napply_caddy_configuration\n'))
        self.assertLess(main.index('\napply_caddy_configuration\n'), main.index('\nsmoke\n'))
        self.assertLess(main.index('\napply_caddy_configuration\n'), main.index('if $recreate_postgres || $recreate_keycloak; then'))

    # ==================== RELOAD (review L2) ====================

    def test_givenAnyStartMode_whenTheStackStarts_thenPrometheusAndAlertmanagerAreSignalledLast(self):
        for mode in ('', 'recreate_backend=true', 'recreate_frontend=true', 'recreate_keycloak=true'):
            with self.subTest(mode=mode or 'whole stack'):
                # Given
                self.recording_docker()
                (self.state / 'docker.log').unlink(missing_ok=True)

                # When
                result = self.run_function('start_stack', *([mode] if mode else []))

                # Then: the re-rendered Alertmanager configuration and new rule files are loaded
                self.assertEqual(0, result.returncode, result.stderr)
                calls = (self.state / 'docker.log').read_text().splitlines()
                self.assertTrue(calls[-1].endswith('kill -s SIGHUP prometheus alertmanager'), calls)
                self.assertEqual(1, sum('kill -s SIGHUP' in call for call in calls), calls)

    # ==================== MONITORING SMOKE ====================

    def monitoring_docker(self, receivers_with_email, prometheus_reload=(1, 2000000000), alertmanager_reload=(1, 2000000000),
                          heartbeat_receivers=('heartbeat',), heartbeat_state='active', failing_receivers=(),
                          jobs=('hookrelay-backend', 'rabbitmq', 'alertmanager'), failure_signal=None,
                          heartbeat_inhibited_by='f1'):
        # Alertmanager's config.original as /api/v2/status reports it: in email mode the mail receivers and
        # the two webhooks of the dead man's switch (decision 47: the /fail URL file).
        failure_signal = receivers_with_email if failure_signal is None else failure_signal
        original = 'route: {}\\nreceivers:\\n- name: page\\n' + ('  email_configs: []\\n' if receivers_with_email else '')
        if failure_signal:
            original += '- name: heartbeat-fail\\n  webhook_configs:\\n  - url_file: /run/secrets/alertmanager-heartbeat-fail-url\\n'
        alerts = []
        if heartbeat_receivers:
            # Suppressed: inhibited by the fingerprint of heartbeat_inhibited_by (v0.35.1's status.inhibitedBy)
            alerts.append({'labels': {'alertname': 'HookRelayAlertingHeartbeat', 'severity': 'info'}, 'fingerprint': 'a1',
                           'status': {'state': heartbeat_state,
                                      'inhibitedBy': [heartbeat_inhibited_by] if heartbeat_state == 'suppressed' else []},
                           'receivers': [{'name': name} for name in heartbeat_receivers]})
        if failing_receivers:
            alerts.append({'labels': {'alertname': 'HookRelayAlertEmailFailing', 'severity': 'critical'}, 'fingerprint': 'f1',
                           'status': {'state': 'active', 'inhibitedBy': []},
                           'receivers': [{'name': name} for name in failing_receivers]})
        alerts = json.dumps(alerts)
        targets = json.dumps({'data': {'activeTargets': [{'labels': {'job': job}, 'health': 'up'} for job in jobs]}})
        metrics = {
            'prometheus': ('prometheus_config_last_reload_success_timestamp_seconds {1:.6e}\\n'
                           'prometheus_config_last_reload_successful {0}\\n').format(*prometheus_reload),
            'alertmanager': ('alertmanager_config_last_reload_success_timestamp_seconds {1:.6e}\\n'
                             'alertmanager_config_last_reload_successful {0}\\n').format(*alertmanager_reload),
        }
        self.fake('docker', f"""#!/usr/bin/env bash
case "$*" in
*"exec -T prometheus wget"*"/api/v1/targets"*) echo '{targets}' ;;
*"exec -T prometheus wget"*"/api/v1/alertmanagers"*) echo '{{"data": {{"activeAlertmanagers": [{{"url": "http://172.33.0.20:9093/api/v2/alerts"}}]}}}}' ;;
*"exec -T prometheus wget"*"9090/metrics"*) printf '{metrics['prometheus']}' ;;
*"exec -T alertmanager wget"*"/api/v2/status"*) echo '{{"config": {{"original": "{original}"}}}}' ;;
*"exec -T alertmanager wget"*"/api/v2/alerts"*) echo '{alerts}' ;;
*"exec -T alertmanager wget"*"9093/metrics"*) printf '{metrics['alertmanager']}' ;;
*"exec -T grafana wget"*) exit 0 ;;
*) echo "fake docker: unexpected $*" >&2; exit 99 ;;
esac
""")

    def test_givenMonitoringOfTheSelectedMode_whenSmoked_thenPassed(self):
        for mode, with_email in (('email', True), ('private', False)):
            with self.subTest(mode):
                # Given: both reloads succeeded after the signal (1.9e9 < 2.0e9)
                self.monitoring_docker(with_email)
                self.settings(HOOKRELAY_ALERT_RECEIVER=mode)

                # When
                result = self.run_function('smoke_monitoring', 'monitoring_reloaded_after=1900000000')

                # Then
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn(f'Alertmanager routes to the {mode} receivers (HookRelayAlertingHeartbeat active for heartbeat)',
                              result.stdout)
                self.assertIn('Prometheus and Alertmanager reloaded their configuration', result.stdout)
                self.assertIn('Prometheus scrapes hookrelay-backend, rabbitmq and alertmanager', result.stdout)
                self.assertNotIn('ALERT EMAIL IS FAILING', result.stdout)

    def test_givenAlertEmailFailing_whenSmoked_thenPassedSayingTheCheckIsHeldDown(self):
        # Given: decision 47, a relay outage during the deployment: HookRelayAlertEmailFailing active for
        # heartbeat-fail alone inhibits the heartbeat; a provider outage must not fail a deployment
        self.monitoring_docker(True, heartbeat_state='suppressed', failing_receivers=('heartbeat-fail',))
        self.settings(HOOKRELAY_ALERT_RECEIVER='email')

        # When
        result = self.run_function('smoke_monitoring', 'monitoring_reloaded_after=1900000000')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('ALERT EMAIL IS FAILING: HookRelayAlertEmailFailing is active for heartbeat-fail and inhibits '
                      "HookRelayAlertingHeartbeat, so this host's Healthchecks.io check stays down", result.stdout)

    def test_givenMonitoringNotProven_whenSmoked_thenRefused(self):
        cases = {
            'Alertmanager without email on the beta host': dict(receivers_with_email=False),
            'Prometheus refused its new configuration': dict(prometheus_reload=(0, 2000000000)),
            'Alertmanager refused its new configuration': dict(alertmanager_reload=(0, 2000000000)),
            'Prometheus last reloaded before the signal': dict(prometheus_reload=(1, 1800000000)),
            'Alertmanager last reloaded before the signal': dict(alertmanager_reload=(1, 1800000000)),
            'no heartbeat in Alertmanager': dict(heartbeat_receivers=()),
            'the heartbeat routed to page': dict(heartbeat_receivers=('page',)),
            # ADR-040: the heartbeat must no longer be mailed, so ticket, alone or besides heartbeat, fails.
            'the heartbeat routed to ticket (mailed)': dict(heartbeat_receivers=('ticket',)),
            'the heartbeat routed to both ticket and heartbeat': dict(heartbeat_receivers=('ticket', 'heartbeat')),
            # Decision 47: Alertmanager's metrics feed HookRelayAlertEmailFailing.
            'Alertmanager not scraped': dict(jobs=('hookrelay-backend', 'rabbitmq')),
            'email without the failure signal': dict(failure_signal=False),
            'the heartbeat suppressed by something else': dict(heartbeat_state='suppressed'),
            'the email failure routed to page (mailed through the relay that fails)':
                dict(heartbeat_state='suppressed', failing_receivers=('page',)),
            'the email failure routed but the heartbeat still pinging':
                dict(failing_receivers=('heartbeat-fail',)),
            'the heartbeat silenced by something else while the email failure fires':
                dict(heartbeat_state='suppressed', failing_receivers=('heartbeat-fail',), heartbeat_inhibited_by='s9'),
        }
        for label, overrides in cases.items():
            with self.subTest(label):
                # Given
                self.monitoring_docker(**dict({'receivers_with_email': True}, **overrides))
                self.settings(HOOKRELAY_ALERT_RECEIVER='email')

                # When
                result = self.run_function('smoke_monitoring', 'monitoring_reloaded_after=1900000000',
                                           'sleep() { SECONDS=$((SECONDS + 200)); }')

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn('did not reload its configuration after the deployment', result.stderr)

    def test_givenPrivateModeWithAFailureSignalWebhook_whenSmoked_thenRefused(self):
        # Given: the staging host must ping nothing, the /fail signal neither
        self.monitoring_docker(False, failure_signal=True)
        self.settings(HOOKRELAY_ALERT_RECEIVER='private')

        # When
        result = self.run_function('smoke_monitoring', 'monitoring_reloaded_after=1900000000',
                                   'sleep() { SECONDS=$((SECONDS + 200)); }')

        # Then
        self.assertEqual(1, result.returncode, result.stdout)


if __name__ == '__main__':
    unittest.main()
