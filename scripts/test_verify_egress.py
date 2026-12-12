"""Tests of deploy/egress/verify-egress.sh's probe evaluation (CodeRabbit review of PR #95).

verify-egress.sh runs on a host with the policy loaded and is not sourceable, so these tests take
the pieces they need out of the script's own text: the Python TCP probe (the heredoc tcp_probe) and
the shell functions outcome_of and expect_no_route, and run them alone.

  - comment 4897865855: a refusal (TCP reset) means the packets reached the destination, so
    expect_no_route accepts only "timeout" and "unreachable" (ENETUNREACH or EHOSTUNREACH);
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
    script = helpers + '\n'.join(shell_function(name) for name in ('outcome_of', 'expect_no_route'))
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


if __name__ == '__main__':
    unittest.main()
