"""Unit tests for scripts/keycloak-admin-fault-proxy.py (FRONTEND_PLAN step F.7, M.3).

The decision of which answer becomes a 503 (once per marked user, only for a successful user
lookup), and the proxy itself between a real HTTP client and a stub Keycloak on loopback: every
other request is forwarded with its method, path, body and Authorization header and with the
upstream's Host, answers come back unchanged, and nothing but the fault line is printed.
"""
import contextlib
import http.client
import importlib.util
import io
import json
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

SCRIPT = Path(__file__).with_name('keycloak-admin-fault-proxy.py')
_spec = importlib.util.spec_from_file_location('keycloak_admin_fault_proxy', SCRIPT)
proxy = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(proxy)

MARKED = '^e2e-[a-z]+-deletionpending-[0-9a-f]{12}@example\\.test$'
DELAY_DELETE = '^e2e-[a-z]+-deletiondelayed-[0-9a-f]{12}@example\\.test$'
DELAY_DELETE_ID = '33333333-4444-4555-8666-777777777777'
PENDING_ID = '0f1e2d3c-4b5a-4968-8776-655443322110'
OTHER_ID = '11111111-2222-4333-8444-555555555555'
USERS = {
    PENDING_ID: 'e2e-chromium-deletionpending-0123456789ab@example.test',
    DELAY_DELETE_ID: 'e2e-chromium-deletiondelayed-0123456789ab@example.test',
    OTHER_ID: 'e2e-chromium-deleter-0123456789ab@example.test',
}


class StubKeycloak(BaseHTTPRequestHandler):
    """Answers a user lookup with its document, a token request with a token, anything else 204."""

    protocol_version = 'HTTP/1.1'
    seen = []

    def log_message(self, *_args):
        return

    def _answer(self, status, body=b'', content_type='application/json'):
        self.send_response(status)
        self.send_header('Content-Type', content_type)
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _handle(self):
        length = int(self.headers.get('Content-Length') or 0)
        body = self.rfile.read(length) if length else b''
        StubKeycloak.seen.append((self.command, self.path, self.headers.get('Host'), self.headers.get('Authorization'), body))
        user = self.path.rsplit('/', 1)[-1]
        if self.command == 'GET' and user in USERS:
            self._answer(200, json.dumps({'id': user, 'email': USERS[user], 'emailVerified': True}).encode())
        elif self.command == 'POST':
            self._answer(200, b'{"access_token":"token-value","expires_in":300}')
        else:
            self._answer(204)

    do_GET = do_POST = do_DELETE = _handle


class KeycloakAdminFaultProxyTest(unittest.TestCase):

    def setUp(self):
        StubKeycloak.seen = []
        self.upstream = ThreadingHTTPServer(('127.0.0.1', 0), StubKeycloak)
        threading.Thread(target=self.upstream.serve_forever, daemon=True).start()
        upstream = f'127.0.0.1:{self.upstream.server_address[1]}'
        self.printed = io.StringIO()
        self.server = proxy.ProxyServer(('127.0.0.1', 0), proxy.make_handler(upstream, proxy.FailOnce(MARKED), timeout=5))
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.upstream_address = upstream

    def tearDown(self):
        for server in (self.server, self.upstream):
            server.shutdown()
            server.server_close()

    def request(self, method, path, body=None, headers=None):
        connection = http.client.HTTPConnection('127.0.0.1', self.server.server_address[1], timeout=5)
        try:
            with contextlib.redirect_stdout(self.printed):
                connection.request(method, path, body=body, headers={'Host': 'keycloak-admin-fault:8080', **(headers or {})})
                response = connection.getresponse()
                return response.status, response.read()
        finally:
            connection.close()

    # ==================== FAULT DECISION ====================

    def test_givenMarkedUserLookup_whenDecided_thenFailsOnceOnlyAndOnlyForSuccessfulGets(self):
        # Given
        faults = proxy.FailOnce(MARKED)
        document = json.dumps({'id': PENDING_ID, 'email': USERS[PENDING_ID]}).encode()
        path = f'/admin/realms/hookrelay/users/{PENDING_ID}'

        # When / Then
        self.assertFalse(faults.should_fail('DELETE', path, 200, document))
        self.assertFalse(faults.should_fail('GET', path, 404, document))
        self.assertFalse(faults.should_fail('GET', f'{path}/sessions', 200, document))
        self.assertTrue(faults.should_fail('GET', path, 200, document))
        self.assertFalse(faults.should_fail('GET', path, 200, document))

    def test_givenSecondMarkedUser_whenDecided_thenItsFirstLookupFailsOnceToo(self):
        # Given: one marked user per browser project; the state is per user ID, not one flag
        faults = proxy.FailOnce(MARKED)
        second_id = '22222222-3333-4444-8555-666666666666'
        lookups = {PENDING_ID: USERS[PENDING_ID], second_id: 'e2e-firefox-deletionpending-0123456789ab@example.test'}

        # When
        decisions = {user: [faults.should_fail('GET', f'/admin/realms/hookrelay/users/{user}', 200,
                                               json.dumps({'id': user, 'email': email}).encode()) for _ in range(3)]
                     for user, email in lookups.items()}

        # Then: exactly one 503 for each, on its first lookup
        self.assertEqual({PENDING_ID: [True, False, False], second_id: [True, False, False]}, decisions)

    def test_givenUnmarkedOrMalformedDocument_whenDecided_thenForwarded(self):
        # Given
        faults = proxy.FailOnce(MARKED)
        path = f'/admin/realms/hookrelay/users/{OTHER_ID}'

        # When / Then
        for body in (json.dumps({'email': USERS[OTHER_ID]}).encode(), b'not json', b'[]', json.dumps({'email': None}).encode()):
            self.assertFalse(faults.should_fail('GET', path, 200, body), body)

    # ==================== PROXY ====================

    def test_givenMarkedUser_whenLookedUpTwice_thenFirst503SecondForwardedAndOneFaultLine(self):
        # When
        first = self.request('GET', f'/admin/realms/hookrelay/users/{PENDING_ID}', headers={'Authorization': 'Bearer admin-token'})
        second = self.request('GET', f'/admin/realms/hookrelay/users/{PENDING_ID}', headers={'Authorization': 'Bearer admin-token'})

        # Then: A.7's live check fails once, the job's later lookup succeeds
        self.assertEqual(503, first[0])
        self.assertEqual(200, second[0])
        self.assertEqual(USERS[PENDING_ID], json.loads(second[1])['email'])
        self.assertEqual(['keycloak-admin-fault-proxy: answered 503 to the first lookup of a marked user'], self.printed.getvalue().splitlines())
        self.assertNotIn(PENDING_ID, self.printed.getvalue())

    def test_givenOtherRequests_whenProxied_thenForwardedWithUpstreamHostAuthorizationAndBody(self):
        # When
        token = self.request('POST', '/realms/hookrelay/protocol/openid-connect/token', body=b'grant_type=client_credentials',
                             headers={'Authorization': 'Basic Y2xpZW50OnNlY3JldA==', 'Content-Type': 'application/x-www-form-urlencoded'})
        lookup = self.request('GET', f'/admin/realms/hookrelay/users/{OTHER_ID}', headers={'Authorization': 'Bearer admin-token'})
        deleted = self.request('DELETE', f'/admin/realms/hookrelay/users/{PENDING_ID}', headers={'Authorization': 'Bearer admin-token'})

        # Then
        self.assertEqual((200, b'{"access_token":"token-value","expires_in":300}'), token)
        self.assertEqual(200, lookup[0])
        self.assertEqual(204, deleted[0])
        self.assertEqual([
            ('POST', '/realms/hookrelay/protocol/openid-connect/token', self.upstream_address, 'Basic Y2xpZW50OnNlY3JldA==', b'grant_type=client_credentials'),
            ('GET', f'/admin/realms/hookrelay/users/{OTHER_ID}', self.upstream_address, 'Bearer admin-token', b''),
            ('DELETE', f'/admin/realms/hookrelay/users/{PENDING_ID}', self.upstream_address, 'Bearer admin-token', b''),
        ], StubKeycloak.seen)
        self.assertEqual('', self.printed.getvalue())

    def test_givenUpstreamDown_whenProxied_then502(self):
        # Given: a proxy whose upstream port has no listener (a port just bound and released)
        closed = ThreadingHTTPServer(('127.0.0.1', 0), StubKeycloak)
        port = closed.server_address[1]
        closed.server_close()
        down = proxy.ProxyServer(('127.0.0.1', 0), proxy.make_handler(f'127.0.0.1:{port}', proxy.FailOnce(MARKED), timeout=2))
        threading.Thread(target=down.serve_forever, daemon=True).start()
        connection = http.client.HTTPConnection('127.0.0.1', down.server_address[1], timeout=5)
        try:
            # When
            connection.request('GET', f'/admin/realms/hookrelay/users/{OTHER_ID}')
            status = connection.getresponse().status
        finally:
            connection.close()
            down.shutdown()
            down.server_close()

        # Then
        self.assertEqual(502, status)

    def test_givenDeclaredBodyOverOneMebibyte_whenProxied_then413WithoutForwarding(self):
        # Given: a request that declares a body above the limit and sends none of it
        connection = http.client.HTTPConnection('127.0.0.1', self.server.server_address[1], timeout=5)
        try:
            connection.putrequest('POST', '/realms/hookrelay/protocol/openid-connect/token')
            connection.putheader('Content-Length', str(proxy.MAX_BODY_BYTES + 1))
            connection.endheaders()

            # When
            status = connection.getresponse().status
        finally:
            connection.close()

        # Then
        self.assertEqual(413, status)
        self.assertEqual([], StubKeycloak.seen)

    def test_givenDelayedLookupThenDelete503_whenProxied_thenLookupDelayedDeleteBlockedAndRetryForwarded(self):
        # Given: a proxy armed with --delay-lookup-fail-delete-email and a stubbed sleep clock
        sleeps = []
        delayed_proxy = proxy.ProxyServer(
            ('127.0.0.1', 0),
            proxy.make_handler(
                self.upstream_address,
                proxy.FailOnce(MARKED, DELAY_DELETE, delay_seconds=2.8),
                timeout=5,
                sleep=sleeps.append,
            ),
        )
        threading.Thread(target=delayed_proxy.serve_forever, daemon=True).start()
        printed = io.StringIO()
        connection = http.client.HTTPConnection('127.0.0.1', delayed_proxy.server_address[1], timeout=5)
        try:
            with contextlib.redirect_stdout(printed):
                # When: lookup arrives, then DELETE fails once with 503 after delay, then a retry DELETE succeeds
                connection.request('GET', f'/admin/realms/hookrelay/users/{DELAY_DELETE_ID}',
                                   headers={'Authorization': 'Bearer admin-token'})
                lookup_resp = connection.getresponse()
                lookup_body = lookup_resp.read()
                connection.request('DELETE', f'/admin/realms/hookrelay/users/{DELAY_DELETE_ID}',
                                   headers={'Authorization': 'Bearer admin-token'})
                first_delete = connection.getresponse()
                first_delete.read()
                connection.request('DELETE', f'/admin/realms/hookrelay/users/{DELAY_DELETE_ID}',
                                   headers={'Authorization': 'Bearer admin-token'})
                second_delete = connection.getresponse()
                second_delete.read()
        finally:
            connection.close()
            delayed_proxy.shutdown()
            delayed_proxy.server_close()

        # Then: lookup waited 2.8 s and returned the user; first DELETE waited 2.8 s and answered 503
        # without reaching Keycloak; the job's retry DELETE forwarded normally; no PII logged
        self.assertEqual([2.8, 2.8], sleeps)
        self.assertEqual(200, lookup_resp.status)
        self.assertEqual(USERS[DELAY_DELETE_ID], json.loads(lookup_body)['email'])
        self.assertEqual(503, first_delete.status)
        self.assertEqual(204, second_delete.status)
        self.assertEqual([
            ('GET', f'/admin/realms/hookrelay/users/{DELAY_DELETE_ID}', self.upstream_address, 'Bearer admin-token', b''),
            ('DELETE', f'/admin/realms/hookrelay/users/{DELAY_DELETE_ID}', self.upstream_address, 'Bearer admin-token', b''),
        ], StubKeycloak.seen)
        self.assertEqual([
            'keycloak-admin-fault-proxy: delayed lookup of a marked user',
            'keycloak-admin-fault-proxy: answered 503 after delay to the first delete of a marked user',
        ], printed.getvalue().splitlines())
        self.assertNotIn(DELAY_DELETE_ID, printed.getvalue())

    def test_givenArguments_whenParsed_thenUpstreamMustBeHostAndPort(self):
        # When / Then
        parsed = proxy.parse_args(['--upstream', 'keycloak-edge:8080', '--fail-once-email', MARKED,
                                   '--delay-lookup-fail-delete-email', DELAY_DELETE, '--fault-delay-seconds', '2.8'])
        self.assertEqual('keycloak-edge:8080', parsed.upstream)
        self.assertEqual(DELAY_DELETE, parsed.delay_lookup_fail_delete_email)
        self.assertAlmostEqual(2.8, parsed.fault_delay_seconds)
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            proxy.parse_args(['--upstream', 'http://keycloak-edge:8080/', '--fail-once-email', MARKED])
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            proxy.parse_args(['--upstream', 'keycloak-edge:8080', '--fail-once-email', MARKED, '--fault-delay-seconds', '-1'])


if __name__ == '__main__':
    unittest.main()
