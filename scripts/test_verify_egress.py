"""Tests of deploy/egress/verify-egress.sh's probe evaluation (CodeRabbit review of PR #95).

verify-egress.sh runs on a host with the policy loaded and is not sourceable, so these tests take
the pieces they need out of the script's own text: the Python TCP probe (the heredoc tcp_probe) and
the shell functions outcome_of, expect_no_route and alert_probe_targets, and run them alone.

  - comment 4897865855: a refusal (TCP reset) means the packets reached the destination, so
    expect_no_route accepts only "timeout" and "unreachable" (ENETUNREACH or EHOSTUNREACH);
  - comment 4897865861: the positive probe of the SMTP relay is HOOKRELAY_ALERT_SMTP_HOST in both
    modes, never the base address of a pinned CIDR, and the restriction probes stay; the address
    that proves the pinning is the first candidate outside every pinned element, or the probe is
    reported as NOT VERIFIED when every candidate is pinned (or an element cannot be read).
"""
import json
import re
import subprocess
import unittest
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
SCRIPT = REPOSITORY / 'deploy' / 'egress' / 'verify-egress.sh'


def script_text():
    return SCRIPT.read_text(encoding='utf-8')


def shell_function(name):
    """The definition of a top-level shell function of verify-egress.sh, up to its closing brace."""
    match = re.search(rf'^{name}\(\) {{.*?^}}$', script_text(), re.MULTILINE | re.DOTALL)
    if not match:
        raise AssertionError(f'verify-egress.sh defines no function {name}')
    return match.group(0)


def tcp_probe_source():
    match = re.search(r"^read -r -d '' tcp_probe <<'PY'\n(.*?)^PY$", script_text(), re.MULTILINE | re.DOTALL)
    if not match:
        raise AssertionError('verify-egress.sh has no tcp_probe heredoc')
    return match.group(1)


def run_shell(body):
    helpers = ('failures=0\npass() { echo "[PASS] $*"; }\n'
               'failed() { echo "[FAIL] $*"; failures=$((failures + 1)); }\n')
    names = ('outcome_of', 'expect_no_route', 'set_elements', 'outside_pins', 'alert_probe_targets')
    script = helpers + '\n'.join(shell_function(name) for name in names)
    return subprocess.run(['bash', '-c', script + '\n' + body], capture_output=True, text=True, timeout=30, check=False)


class TcpProbeTest(unittest.TestCase):

    def outcome(self, error):
        """tcp() of the probe with socket.create_connection raising error."""
        namespace = {'__name__': 'probe'}
        source = tcp_probe_source().split('\nprint(json.dumps(', 1)[0]  # the functions, without the run
        exec(compile(source, 'tcp_probe', 'exec'), namespace)

        def refuse(*_arguments):
            raise error
        namespace['socket'].create_connection, original = refuse, namespace['socket'].create_connection
        try:
            return namespace['tcp']('192.0.2.1', '443')
        finally:
            namespace['socket'].create_connection = original

    def test_givenConnectErrors_whenProbed_thenOnlyNoRouteErrorsReadAsUnreachable(self):
        import errno
        import socket
        cases = {
            'no route to the network': (OSError(errno.ENETUNREACH, 'Network is unreachable'), 'unreachable'),
            'no route to the host': (OSError(errno.EHOSTUNREACH, 'No route to host'), 'unreachable'),
            'a reset from the destination': (ConnectionRefusedError(errno.ECONNREFUSED, 'refused'), 'refused'),
            'no answer': (socket.timeout('timed out'), 'timeout'),
            'another error': (OSError(errno.EACCES, 'Permission denied'), 'error:PermissionError'),
        }
        for label, (error, expected) in cases.items():
            with self.subTest(label):
                # When / Then
                self.assertEqual(expected, self.outcome(error))


class ExpectNoRouteTest(unittest.TestCase):

    def test_givenProbeOutcomes_whenNoRouteIsExpected_thenOnlyTimeoutAndUnreachablePass(self):
        cases = {'timeout': True, 'unreachable': True, 'refused': False, 'connected': False,
                 'error:OSError': False, 'error:PermissionError': False}
        for outcome, passes in cases.items():
            with self.subTest(outcome):
                # Given
                probe = json.dumps({'172.30.0.20:9090': outcome})

                # When
                result = run_shell(f"expect_no_route '{probe}' Grafana 172.30.0.20:9090; echo failures=$failures")

                # Then: a refusal is a reset from the destination, so its packets got there
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn('[PASS]' if passes else '[FAIL]', result.stdout)
                self.assertIn('failures=0' if passes else 'failures=1', result.stdout)

    def test_givenNoOutcomeForTheTarget_whenNoRouteIsExpected_thenFailed(self):
        # When
        result = run_shell("expect_no_route '{}' Grafana 172.30.0.20:9090; echo failures=$failures")

        # Then
        self.assertIn('failures=1', result.stdout)


class AlertProbeTargetsTest(unittest.TestCase):

    def targets(self, relay_port, pinned, relay_host, heartbeat, *pins):
        quoted = ' '.join(f'"{pin}"' for pin in pins)
        result = run_shell(f'alert_probe_targets "{relay_port}" {pinned} "{relay_host}" {heartbeat} {quoted}; '
                           'printf "reached=%s\\n" "${reached[*]-}"; printf "blocked=%s\\n" "${blocked[*]}"; '
                           'printf "https=%s\\n" "${https_reached[*]-}"')
        self.assertEqual(0, result.returncode, result.stderr)
        values = dict(line.split('=', 1) for line in result.stdout.splitlines() if re.match(r'^\w+=', line))
        values['report'] = '\n'.join(line for line in result.stdout.splitlines() if not re.match(r'^\w+=', line))
        return values

    def test_givenPinnedOrPublicRelay_whenTargetsChosen_thenTheConfiguredRelayIsTheOnePositiveProbe(self):
        for pinned in ('false', 'true'):
            with self.subTest(pinned=pinned):
                # When
                targets = self.targets('465', pinned, 'smtp.resend.com', 'true')

                # Then: never an address taken from the pinned set (a CIDR's base address)
                self.assertEqual('smtp.resend.com:465', targets['reached'])
                self.assertEqual('1.1.1.1:443', targets['https'])

    def test_givenPinnedRelay_whenTargetsChosen_thenAnAddressOutsideThePinsStaysBlocked(self):
        # When
        pinned = self.targets('587', 'true', 'smtp.resend.com', 'false').get('blocked', '').split()
        public = self.targets('587', 'false', 'smtp.resend.com', 'false').get('blocked', '').split()

        # Then
        self.assertIn('1.1.1.1:587', pinned)
        self.assertNotIn('1.1.1.1:587', public)
        for target in ('169.254.169.254:587', '10.0.0.1:587', '1.1.1.1:465', '1.1.1.1:443', '168.63.129.16:443'):
            self.assertIn(target, pinned)

    # CodeRabbit review of PR #95, comment 4897865861 (follow-up): the address that proves the pinning
    # must lie outside every pinned element, or the probe tests nothing.

    def test_givenPinsThatCoverNoCandidate_whenTargetsChosen_thenTheFirstCandidateIsBlocked(self):
        # When
        targets = self.targets('587', 'true', 'smtp.resend.com', 'false', '192.0.2.25', '198.51.100.0/28')

        # Then
        self.assertIn('1.1.1.1:587', targets['blocked'].split())
        self.assertNotIn('NOT VERIFIED', targets['report'])

    def test_givenPinsThatCoverTheFirstCandidate_whenTargetsChosen_thenTheNextOutsideIsBlocked(self):
        for pins in (('1.1.1.0/24',), ('1.1.1.1',), ('192.0.2.25', '1.0.0.0-1.255.255.255')):
            with self.subTest(pins=pins):
                # When
                blocked = self.targets('587', 'true', 'smtp.resend.com', 'false', *pins)['blocked'].split()

                # Then
                self.assertIn('8.8.8.8:587', blocked)
                self.assertNotIn('1.1.1.1:587', blocked)

    def test_givenPinsThatCoverEveryCandidate_whenTargetsChosen_thenTheProbeIsNotVerified(self):
        cases = {
            'every candidate pinned': ('1.0.0.0/7', '8.8.8.0/24', '9.9.9.9'),
            'an element that cannot be read': ('192.0.2.25', 'smtp.resend.com'),
        }
        for label, pins in cases.items():
            with self.subTest(label):
                # When
                targets = self.targets('587', 'true', 'smtp.resend.com', 'false', *pins)

                # Then: reported, not skipped silently, and no pinned address is expected to be dropped
                self.assertIn('[NOT VERIFIED]', targets['report'])
                self.assertIn('HOOKRELAY_ALERT_SMTP_V4', targets['report'])
                for candidate in ('1.1.1.1', '8.8.8.8', '9.9.9.9'):
                    self.assertNotIn(f'{candidate}:587', targets['blocked'].split(), label)

    def test_givenPublicRelay_whenTargetsChosen_thenNoPinningIsProbedOrReported(self):
        # When
        targets = self.targets('465', 'false', 'smtp.resend.com', 'false', '1.1.1.1')

        # Then
        self.assertNotIn('1.1.1.1:465', targets['blocked'].split())
        self.assertEqual('', targets['report'])

    def test_givenNftSetListing_whenElementsRead_thenEachElementOnItsOwnLine(self):
        listing = ('table inet hookrelay_egress {\n\tset alert_smtp_v4 {\n\t\ttype ipv4_addr\n\t\tflags interval\n'
                   '\t\telements = { 192.0.2.25, 198.51.100.0/28,\n\t\t\t     203.0.113.0/24 }\n\t}\n}\n')
        for label, text, expected in (('two lines', listing, ['192.0.2.25', '198.51.100.0/28', '203.0.113.0/24']),
                                      ('an empty set', listing.split('\t\telements', 1)[0] + '\t}\n}\n', [])):
            with self.subTest(label):
                # When
                result = subprocess.run(['bash', '-c', shell_function('set_elements') + '\nset_elements'], input=text,
                                        capture_output=True, text=True, timeout=30, check=False)

                # Then
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(expected, result.stdout.split())

    def test_givenNoRelayHost_whenTargetsChosen_thenNothingIsProbedAsTheRelay(self):
        # When
        targets = self.targets('465', 'true', '', 'false')

        # Then
        self.assertEqual('', targets['reached'])


if __name__ == '__main__':
    unittest.main()
