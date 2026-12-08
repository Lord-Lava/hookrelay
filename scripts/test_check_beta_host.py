"""Unit tests for scripts/check-beta-host.py (the scheduled beta host check, decision 5 of R8.4b).

classify() is tested for every branch as a pure function. probe() runs against loopback servers
started by the test (plain HTTP behind an identity TLS wrapper, a plain server behind the real TLS
wrapper, a closed port, a silent server) and against injected resolvers and connectors for the
failures a loopback socket cannot produce. main() runs with an injected prober. No real network.
"""
import contextlib
import errno
import http.server
import importlib.util
import io
import socket
import ssl
import threading
import time
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location('check_beta_host', Path(__file__).with_name('check-beta-host.py'))
check = importlib.util.module_from_spec(spec)
spec.loader.exec_module(check)

HOST = 'api.example.test'
RUNBOOK = 'docs/runbooks/host-unlock.md'


def identity_wrap(sock, host):
    return sock


class StatusHandler(http.server.BaseHTTPRequestHandler):
    status = 401
    requests = []

    def do_GET(self):  # noqa: N802 (http.server's method name)
        type(self).requests.append((self.command, self.path, dict(self.headers.items())))
        self.send_response(self.status)
        self.send_header('Content-Length', '0')
        self.end_headers()

    def log_message(self, format, *args):  # noqa: A002 (signature of the base class)
        pass


class LoopbackServer:
    """A loopback HTTP server answering every GET with one status."""

    def __init__(self, status):
        handler = type('Handler', (StatusHandler,), {'status': status, 'requests': []})
        self.handler = handler
        self.server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), handler)
        self.thread = threading.Thread(target=self.server.serve_forever, kwargs={'poll_interval': 0.05},
                                       daemon=True)

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *exc):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(5)

    @property
    def port(self):
        return self.server.server_address[1]

    def resolve(self, host, port, *args, **kwargs):
        return [(socket.AF_INET, socket.SOCK_STREAM, socket.IPPROTO_TCP, '', ('127.0.0.1', self.port))]


class RawServer:
    """A loopback TCP server that accepts, sends the given (delay in seconds, bytes) chunks, and then
    either stays silent or closes at once."""

    def __init__(self, close_at_once, send=()):
        self.listener = socket.create_server(('127.0.0.1', 0))
        self.close_at_once = close_at_once
        self.send = send
        self.stop = threading.Event()
        self.thread = threading.Thread(target=self.serve, daemon=True)

    def serve(self):
        connection, _ = self.listener.accept()
        with connection:
            for delay, chunk in self.send:
                if self.stop.wait(delay):
                    return
                connection.sendall(chunk)
            if not self.close_at_once:
                self.stop.wait(10)

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *exc):
        self.stop.set()
        self.listener.close()
        self.thread.join(5)

    def resolve(self, host, port, *args, **kwargs):
        return [(socket.AF_INET, socket.SOCK_STREAM, socket.IPPROTO_TCP, '', self.listener.getsockname())]


def loopback(port):
    def resolve(host, service, *args, **kwargs):
        return [(socket.AF_INET, socket.SOCK_STREAM, socket.IPPROTO_TCP, '', ('127.0.0.1', port))]
    return resolve


def failing_connect(error):
    def connect(family, address, timeout):
        raise error
    return connect


def closed_port():
    with socket.create_server(('127.0.0.1', 0)) as listener:
        return listener.getsockname()[1]


class ClassifyTest(unittest.TestCase):

    # ==================== HEALTHY TESTS ====================

    def test_givenStatus401_whenClassify_thenHealthyExitZero(self):
        # When
        verdict = check.classify(HOST, check.Observation(status=401))

        # Then
        self.assertEqual(0, verdict.exit_code)
        self.assertEqual('ok', verdict.level)
        self.assertIn('401', verdict.message)

    # ==================== VM OFF TESTS ====================

    def test_givenNoConnection_whenClassify_thenVmOffNoticeExitZero(self):
        for failure in (check.REFUSED, check.CONNECT_TIMEOUT, check.NO_ROUTE):
            with self.subTest(failure):
                # When
                verdict = check.classify(HOST, check.Observation(failure=failure, detail='x'))

                # Then
                self.assertEqual(0, verdict.exit_code)
                self.assertEqual('notice', verdict.level)
                self.assertIn('VM off (expected under the nightly auto-shutdown)', verdict.message)

    # ==================== LOCKED OR BACKEND DOWN TESTS ====================

    def test_givenGatewayStatus_whenClassify_thenErrorPointsToUnlockRunbook(self):
        for status in (502, 503, 504):
            with self.subTest(status):
                # When
                verdict = check.classify(HOST, check.Observation(status=status))

                # Then
                self.assertEqual(1, verdict.exit_code)
                self.assertEqual('error', verdict.level)
                self.assertIn(RUNBOOK, verdict.message)
                self.assertIn(f'HTTP {status}', verdict.message)
                self.assertIn('locked', verdict.message)

    # ==================== UNEXPECTED ANSWER TESTS ====================

    def test_givenOtherStatus_whenClassify_thenErrorExitOne(self):
        for status in (200, 204, 301, 403, 404, 429, 500):
            with self.subTest(status):
                # When
                verdict = check.classify(HOST, check.Observation(status=status))

                # Then
                self.assertEqual(1, verdict.exit_code)
                self.assertEqual('error', verdict.level)
                self.assertIn(f'HTTP {status}', verdict.message)
                self.assertNotIn(RUNBOOK, verdict.message)

    def test_givenDnsFailure_whenClassify_thenErrorNotVmOff(self):
        # When
        verdict = check.classify(HOST, check.Observation(failure=check.DNS_FAILURE, detail='gaierror'))

        # Then
        self.assertEqual(1, verdict.exit_code)
        self.assertEqual('error', verdict.level)
        self.assertIn('does not resolve', verdict.message)
        self.assertNotIn('VM off', verdict.message)

    def test_givenTlsFailure_whenClassify_thenErrorExitOne(self):
        # When
        verdict = check.classify(HOST, check.Observation(failure=check.TLS_FAILURE, detail='expired'))

        # Then
        self.assertEqual(1, verdict.exit_code)
        self.assertIn('TLS', verdict.message)
        self.assertIn('expired', verdict.message)

    def test_givenConnectedButNoAnswerOrUnknownError_whenClassify_thenErrorExitOne(self):
        for failure in (check.RESPONSE_TIMEOUT, check.PROTOCOL_ERROR, check.CONNECT_ERROR):
            with self.subTest(failure):
                # When
                verdict = check.classify(HOST, check.Observation(failure=failure, detail='d'))

                # Then
                self.assertEqual(1, verdict.exit_code)
                self.assertEqual('error', verdict.level)

    def test_givenUnknownFailureKind_whenClassify_thenErrorExitOne(self):
        # When
        verdict = check.classify(HOST, check.Observation(failure='something-new'))

        # Then
        self.assertEqual(1, verdict.exit_code)


class ProbeTest(unittest.TestCase):

    # ==================== HTTP ANSWER TESTS ====================

    def test_givenServerAnswers401_whenProbe_thenStatusAndRequestCarriesNoCredentials(self):
        with LoopbackServer(401) as server:
            # When
            observation = check.probe(HOST, port=server.port, resolve=server.resolve, wrap=identity_wrap)

            # Then
            self.assertEqual(check.Observation(status=401), observation)
            [(method, path, headers)] = server.handler.requests
            self.assertEqual(('GET', '/v1/endpoints'), (method, path))
            self.assertTrue(headers['Host'].startswith(HOST))
            names = {name.lower() for name in headers}
            self.assertFalse(names & {'authorization', 'cookie', 'x-api-key', 'proxy-authorization'})

    def test_givenServerAnswers503_whenProbe_thenStatus503(self):
        with LoopbackServer(503) as server:
            # When
            observation = check.probe(HOST, port=server.port, resolve=server.resolve, wrap=identity_wrap)

            # Then
            self.assertEqual(503, observation.status)

    def test_givenFirstAddressRefusesAndSecondAnswers_whenProbe_thenSecondAddressUsed(self):
        refused_port = closed_port()
        with LoopbackServer(401) as server:
            def resolve(host, port, *args, **kwargs):
                return loopback(refused_port)(host, port) + server.resolve(host, port)

            # When
            observation = check.probe(HOST, port=server.port, resolve=resolve, wrap=identity_wrap)

            # Then
            self.assertEqual(401, observation.status)

    # ==================== NO CONNECTION TESTS ====================

    def test_givenClosedPort_whenProbe_thenRefused(self):
        # When
        observation = check.probe(HOST, resolve=loopback(closed_port()), wrap=identity_wrap)

        # Then
        self.assertEqual(check.REFUSED, observation.failure)

    def test_givenConnectErrors_whenProbe_thenClassifiedFailure(self):
        cases = [
            (TimeoutError('timed out'), check.CONNECT_TIMEOUT),
            (OSError(errno.EHOSTUNREACH, 'No route to host'), check.NO_ROUTE),
            (OSError(errno.ENETUNREACH, 'Network is unreachable'), check.NO_ROUTE),
            (OSError(errno.EACCES, 'Permission denied'), check.CONNECT_ERROR),
        ]
        for error, expected in cases:
            with self.subTest(expected=expected, error=error):
                # When
                observation = check.probe(HOST, resolve=loopback(443), connect=failing_connect(error))

                # Then
                self.assertEqual(expected, observation.failure)

    def test_givenUnknownErrorOnOneAddressAndTimeoutOnAnother_whenProbe_thenUnknownErrorWins(self):
        # Given
        errors = iter([TimeoutError('timed out'), OSError(errno.EACCES, 'Permission denied')])

        def connect(family, address, timeout):
            raise next(errors)

        def resolve(host, port, *args, **kwargs):
            return loopback(1)(host, port) + loopback(2)(host, port)

        # When
        observation = check.probe(HOST, resolve=resolve, connect=connect)

        # Then
        self.assertEqual(check.CONNECT_ERROR, observation.failure)

    # ==================== DNS TESTS ====================

    def test_givenNameDoesNotResolve_whenProbe_thenDnsFailure(self):
        # Given
        def resolve(host, port, *args, **kwargs):
            raise socket.gaierror(socket.EAI_NONAME, 'Name or service not known')

        # When
        observation = check.probe(HOST, resolve=resolve, connect=failing_connect(AssertionError('no connect')))

        # Then
        self.assertEqual(check.DNS_FAILURE, observation.failure)

    def test_givenResolverSlowerThanTotalTimeout_whenProbe_thenDnsFailureWithinDeadlineNotVmOff(self):
        # Given
        release = threading.Event()
        self.addCleanup(release.set)

        def resolve(host, port, *args, **kwargs):
            release.wait(5)
            return loopback(closed_port())(host, port)

        # When
        started = time.monotonic()
        observation = check.probe(HOST, resolve=resolve, connect=failing_connect(AssertionError('no connect')),
                                  total_timeout=0.3)

        # Then
        self.assertEqual(check.DNS_FAILURE, observation.failure)
        self.assertLess(time.monotonic() - started, 2)
        self.assertEqual(1, check.classify(HOST, observation).exit_code)

    def test_givenResolverAnswersAfterTotalTimeout_whenProbe_thenDnsFailureAndNoConnectAttempt(self):
        # Given
        def resolve(host, port, *args, **kwargs):
            time.sleep(0.2)  # a resolver that answers, but only after the whole deadline
            return loopback(closed_port())(host, port)

        def resolve_within(resolver, host, port, timeout):
            return resolver(host, port)  # unbounded, so the answer arrives after the deadline

        # When
        observation = check.probe(HOST, resolve=resolve, connect=failing_connect(AssertionError('no connect')),
                                  total_timeout=0.1, resolve_within=resolve_within)

        # Then
        self.assertEqual(check.DNS_FAILURE, observation.failure)

    def test_givenResolverReturnsNoAddress_whenProbe_thenDnsFailure(self):
        # When
        observation = check.probe(HOST, resolve=lambda *args, **kwargs: [])

        # Then
        self.assertEqual(check.DNS_FAILURE, observation.failure)

    # ==================== TLS TESTS ====================

    def test_givenPlainHttpServerBehindRealTlsWrapper_whenProbe_thenTlsFailure(self):
        with LoopbackServer(401) as server:
            # When
            observation = check.probe(HOST, port=server.port, resolve=server.resolve)

            # Then
            self.assertEqual(check.TLS_FAILURE, observation.failure)
            self.assertEqual([], server.handler.requests)

    def test_givenCertificateVerificationFails_whenProbe_thenTlsFailureWithReason(self):
        # Given
        def wrap(sock, host):
            error = ssl.SSLCertVerificationError(1, 'certificate verify failed')
            error.verify_message = 'certificate has expired'
            raise error

        with LoopbackServer(401) as server:
            # When
            observation = check.probe(HOST, port=server.port, resolve=server.resolve, wrap=wrap)

            # Then
            self.assertEqual(check.TLS_FAILURE, observation.failure)
            self.assertIn('certificate has expired', observation.detail)

    def test_givenDefaultTlsContext_whenBuilt_thenVerifiesCertificateAndHostname(self):
        # When
        context = check.tls_context()

        # Then
        self.assertEqual(ssl.CERT_REQUIRED, context.verify_mode)
        self.assertTrue(context.check_hostname)
        self.assertGreaterEqual(context.minimum_version, ssl.TLSVersion.TLSv1_2)

    # ==================== CONNECTED BUT NO ANSWER TESTS ====================

    def test_givenSilentServer_whenProbe_thenResponseTimeoutWithinTotalTimeout(self):
        with RawServer(close_at_once=False) as server:
            # When
            observation = check.probe(HOST, resolve=server.resolve, wrap=identity_wrap,
                                      connect_timeout=1, total_timeout=0.5)

            # Then
            self.assertEqual(check.RESPONSE_TIMEOUT, observation.failure)

    def test_givenStatusLineThenStall_whenProbe_thenResponseTimeoutNotHealthy(self):
        # Given: the status line at once, one header line 0.3 s later, then nothing; the read of the
        # next header line starts after 0.3 s, so its socket timeout outlasts the 0.5 s deadline and
        # only the deadline timer ends it
        chunks = ((0, b'HTTP/1.1 401 Unauthorized\r\n'), (0.3, b'Content-Type: application/problem+json\r\n'))
        with RawServer(close_at_once=False, send=chunks) as server:
            # When
            observation = check.probe(HOST, resolve=server.resolve, wrap=identity_wrap,
                                      connect_timeout=1, total_timeout=0.5)

            # Then
            self.assertEqual(check.RESPONSE_TIMEOUT, observation.failure)
            self.assertIsNone(observation.status)

    def test_givenServerClosesWithoutAnswer_whenProbe_thenProtocolError(self):
        with RawServer(close_at_once=True) as server:
            # When
            observation = check.probe(HOST, resolve=server.resolve, wrap=identity_wrap)

            # Then
            self.assertEqual(check.PROTOCOL_ERROR, observation.failure)


class MainTest(unittest.TestCase):

    def run_main(self, argv, environ, observation=None):
        calls = []

        def prober(host, **kwargs):
            calls.append((host, kwargs))
            return observation

        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            status = check.main(argv, environ=environ, prober=prober)
        return status, out.getvalue(), calls

    # ==================== CONFIGURATION TESTS ====================

    def test_givenHostUnset_whenMain_thenNoticeAndNothingProbed(self):
        for environ in ({}, {'BETA_API_HOST': ''}, {'BETA_API_HOST': '  '}):
            with self.subTest(environ=environ):
                # When
                status, output, calls = self.run_main([], {**environ, 'GITHUB_ACTIONS': 'true'})

                # Then
                self.assertEqual(0, status)
                self.assertEqual([], calls)
                self.assertTrue(output.startswith('::notice'))
                self.assertIn('BETA_API_HOST', output)

    def test_givenInvalidHost_whenMain_thenErrorExitTwoAndNothingProbed(self):
        for value in ('https://api.example.test', 'api.example.test/v1', 'api.example.test:443', 'localhost',
                      '-api.example.test', 'api..example.test', 'api example.test', 'user@api.example.test',
                      '127.0.0.1', 'a' * 64 + '.example.test'):
            with self.subTest(value=value):
                # When
                status, output, calls = self.run_main([], {'BETA_API_HOST': value, 'GITHUB_ACTIONS': 'true'})

                # Then
                self.assertEqual(2, status)
                self.assertEqual([], calls)
                self.assertTrue(output.startswith('::error'))

    def test_givenHostArgumentAndVariable_whenMain_thenArgumentWinsAndTimeoutsPassed(self):
        # When
        status, _, calls = self.run_main(['--host', 'API.Example.Test.', '--connect-timeout', '3', '--timeout', '9'],
                                         {'BETA_API_HOST': 'other.example.test'}, check.Observation(status=401))

        # Then
        self.assertEqual(0, status)
        self.assertEqual([('api.example.test', {'connect_timeout': 3.0, 'total_timeout': 9.0})], calls)

    # ==================== OUTPUT TESTS ====================

    def test_givenVerdicts_whenMainInActions_thenAnnotationsAndExitCodes(self):
        cases = [
            (check.Observation(status=401), 0, 'ok: '),
            (check.Observation(failure=check.CONNECT_TIMEOUT, detail='timed out'), 0, '::notice title='),
            (check.Observation(status=503), 1, '::error title='),
            (check.Observation(failure=check.DNS_FAILURE, detail='nx'), 1, '::error title='),
        ]
        for observation, expected_status, prefix in cases:
            with self.subTest(observation=observation):
                # When
                status, output, _ = self.run_main([], {'BETA_API_HOST': HOST, 'GITHUB_ACTIONS': 'true'}, observation)

                # Then
                self.assertEqual(expected_status, status)
                self.assertTrue(output.startswith(prefix), output)

    def test_givenVerdictOutsideActions_whenMain_thenPlainLines(self):
        # When
        status, output, _ = self.run_main([], {'BETA_API_HOST': HOST}, check.Observation(status=503))

        # Then
        self.assertEqual(1, status)
        self.assertTrue(output.startswith('error: '))
        self.assertNotIn('::', output)

    def test_givenMessageWithNewlineAndPercent_whenAnnotation_thenEscaped(self):
        # When
        line = check.annotation('error', '50% done\r\nnext', in_actions=True)

        # Then
        self.assertEqual('::error title=Beta host check::50%25 done%0D%0Anext', line)


if __name__ == '__main__':
    unittest.main()
