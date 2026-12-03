"""Tests for scripts/smoke-receiver.py (remediation step R7.3, ruling X-18).

The receiver runs in-process on a loopback port in plain-HTTP mode (the --plain-http code path
R8.3 reuses) and is driven with real HTTP requests; the HTTPS mode is exercised by the Compose
end-to-end smoke. No Docker.
"""
import base64
import http.client
import importlib.util
import json
import socket
import tempfile
import threading
import unittest
import unittest.mock
from pathlib import Path

spec = importlib.util.spec_from_file_location('smoke_receiver', Path(__file__).with_name('smoke-receiver.py'))
receiver = importlib.util.module_from_spec(spec)
spec.loader.exec_module(receiver)


class SmokeReceiverTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.stopping = threading.Event()
        # The slow-drip body byte waits for this latch instead of 4.9 s.
        self.drip_release = threading.Event()

        def drip_wait():
            self.drip_release.wait(10)
            return self.stopping.is_set()

        handler = receiver.make_handler(receiver.Recorder(self.directory.name), receiver.FlakyState(),
                                        slowdrip_seconds=4.9, hold_seconds=5, stopping=self.stopping,
                                        drip_wait=drip_wait)
        self.server = receiver.Server(('127.0.0.1', 0), handler, None)
        self.thread = threading.Thread(target=self.server.serve_forever, kwargs={'poll_interval': 0.05},
                                       daemon=True)
        self.thread.start()
        self.port = self.server.server_address[1]

    def tearDown(self):
        self.stopping.set()
        self.drip_release.set()
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(5)
        self.directory.cleanup()

    def post(self, path, body=b'{"eventId":"e"}', headers=None, method='POST'):
        connection = http.client.HTTPConnection('127.0.0.1', self.port, timeout=10)
        try:
            connection.request(method, path, body=body, headers=headers or {})
            response = connection.getresponse()
            return response.status, dict(response.getheaders()), response.read()
        finally:
            connection.close()

    def logged(self):
        log = Path(self.directory.name) / receiver.REQUEST_LOG
        return [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []

    # ==================== ROUTE TESTS ====================

    def test_given_route_when_posting_then_status_by_path(self):
        cases = [('/hook/ok', 200), ('/hook/gone', 410), ('/hook/ok?run=1', 200), ('/hook/unknown', 404)]
        for path, expected in cases:
            with self.subTest(path):
                # When
                status, _, _ = self.post(path)

                # Then
                self.assertEqual(expected, status)

    def test_given_same_webhook_id_when_posting_flaky_twice_then_503_then_200(self):
        # When
        first = self.post('/hook/flaky', headers={'webhook-id': 'd-1'})[0]
        second = self.post('/hook/flaky', headers={'webhook-id': 'd-1'})[0]
        other = self.post('/hook/flaky', headers={'webhook-id': 'd-2'})[0]

        # Then
        self.assertEqual((503, 200, 503), (first, second, other))

    def test_given_http503_route_when_posting_then_503_with_retry_after(self):
        # When
        status, headers, _ = self.post('/hook/http503')

        # Then
        self.assertEqual(503, status)
        self.assertEqual('5', headers['Retry-After'])

    def test_given_non_post_method_when_requesting_then_405(self):
        # When
        status, headers, _ = self.post('/hook/ok', body=None, method='GET')

        # Then
        self.assertEqual(405, status)
        self.assertEqual('POST', headers['Allow'])

    # ==================== CONNECTION REUSE TESTS ====================

    def test_given_refused_request_with_unread_body_when_answered_then_connection_closed_and_body_not_parsed(self):
        # CodeRabbit PR #35 M20: the unread body is a complete second request; on a reused
        # connection the receiver would parse it, record it and answer it.
        smuggled = b'POST /hook/ok HTTP/1.1\r\nHost: receiver\r\nContent-Length: 0\r\n\r\n'
        cases = [('PUT with a body', b'PUT /hook/ok HTTP/1.1\r\nHost: receiver\r\nContent-Length: '
                  + str(len(smuggled)).encode() + b'\r\n\r\n', 405),
                 ('POST without Content-Length', b'POST /hook/ok HTTP/1.1\r\nHost: receiver\r\n\r\n', 411)]
        for label, head, expected in cases:
            with self.subTest(label):
                # Given
                with socket.create_connection(('127.0.0.1', self.port), timeout=5) as client:
                    client.sendall(head + smuggled)

                    # When
                    received = b''
                    while chunk := client.recv(65536):
                        received += chunk

                # Then: one response, announced as closing; the server closed the connection
                self.assertEqual(1, received.count(b'HTTP/1.1 '), received)
                self.assertTrue(received.startswith(f'HTTP/1.1 {expected} '.encode()), received)
                self.assertIn(b'\r\nConnection: close\r\n', received)
                self.assertEqual([], self.logged())

    def test_given_valid_post_when_answered_then_connection_stays_reusable(self):
        # Given
        connection = http.client.HTTPConnection('127.0.0.1', self.port, timeout=10)
        try:
            # When
            statuses = []
            for _ in range(2):
                connection.request('POST', '/hook/ok', body=b'{}')
                response = connection.getresponse()
                response.read()
                statuses.append((response.status, response.getheader('Connection')))
        finally:
            connection.close()

        # Then
        self.assertEqual([(200, None), (200, None)], statuses)
        self.assertEqual(2, len(self.logged()))

    def test_given_body_above_one_mebibyte_when_posting_then_413_and_not_recorded(self):
        # Given: only the headers are sent; the receiver must answer without reading the body
        connection = http.client.HTTPConnection('127.0.0.1', self.port, timeout=10)
        connection.putrequest('POST', '/hook/ok')
        connection.putheader('Content-Length', str(receiver.MAX_BODY_BYTES + 1))
        connection.endheaders()

        # When
        response = connection.getresponse()
        status = response.status
        connection.close()

        # Then
        self.assertEqual(413, status)
        self.assertEqual([], self.logged())

    # ==================== RECORDING TESTS ====================

    def test_given_webhook_when_posting_then_recorded_with_lower_case_headers_and_raw_body(self):
        # Given
        body = b'{"eventId":"0f8fad5b","data":{"synthetic":true}}'

        # When
        self.post('/hook/ok', body=body, headers={'Webhook-Id': 'd-9', 'webhook-signature': 'v1,abc'})

        # Then
        [entry] = self.logged()
        self.assertEqual('/hook/ok', entry['path'])
        self.assertEqual('d-9', entry['headers']['webhook-id'])
        self.assertEqual('v1,abc', entry['headers']['webhook-signature'])
        self.assertEqual(body, base64.b64decode(entry['body_b64']))
        self.assertRegex(entry['received_at'], r'^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}\+00:00$')

    # ==================== GAME-DAY MODE TESTS ====================

    def test_given_slowdrip_route_when_posting_then_headers_first_and_body_after_the_wait(self):
        # Given: CodeRabbit PR #35 M15; the body byte waits for the drip latch
        connection = http.client.HTTPConnection('127.0.0.1', self.port, timeout=10)
        result = {}
        read_done = threading.Event()
        try:
            # When
            connection.request('POST', '/hook/slowdrip', body=b'{}')
            response = connection.getresponse()

            def read_body():
                try:
                    result['body'] = response.read()
                except BaseException as exc:  # pragma: no cover - surfaced in assertions below
                    result['error'] = exc
                finally:
                    read_done.set()

            reader = threading.Thread(target=read_body, daemon=True)
            reader.start()
            completed_before_release = read_done.wait(0.05)
            self.drip_release.set()
            reader.join(5)
        finally:
            self.drip_release.set()
            connection.close()

        # Then: status line arrived while body read remained pending until release, then b'.' followed
        self.assertFalse(completed_before_release)
        self.assertTrue(read_done.is_set())
        self.assertNotIn('error', result)
        self.assertEqual(200, response.status)
        self.assertEqual('1', response.getheader('Content-Length'))
        self.assertEqual(b'.', result.get('body'))

    def test_given_hold_route_when_posting_then_no_status_line_within_client_timeout(self):
        # Given
        connection = http.client.HTTPConnection('127.0.0.1', self.port, timeout=1)

        # When & Then
        connection.request('POST', '/hook/hold', body=b'{}')
        with self.assertRaises((socket.timeout, TimeoutError)):
            connection.getresponse()
        connection.close()
        self.assertEqual(['/hook/hold'], [entry['path'] for entry in self.logged()])

    # ==================== ARGUMENT TESTS ====================

    def test_given_https_mode_without_certificate_when_parsing_arguments_then_refused(self):
        # When & Then
        with self.assertRaises(SystemExit):
            with open('/dev/null', 'w') as sink, unittest.mock.patch('sys.stderr', sink):
                receiver.parse_args(['--log-dir', self.directory.name])

    def test_given_plain_http_mode_when_parsing_arguments_then_no_certificate_needed(self):
        # When
        args = receiver.parse_args(['--plain-http', '8080', '--log-dir', self.directory.name])

        # Then
        self.assertEqual(8080, args.plain_http)
        self.assertIsNone(args.cert)


if __name__ == '__main__':
    unittest.main()
