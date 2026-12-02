"""Unit tests for scripts/bench/ingest_load.py (remediation step R5.4, benchmark B3).

A local ThreadingHTTPServer stands in for the backend; no Docker and no HookRelay instance are
needed, so CI's `python3 -m unittest discover -s scripts -p 'test_*.py'` runs these.
"""
import contextlib
import http.server
import importlib.util
import io
import json
import socket
import socketserver
import ssl
import tempfile
import threading
import unittest
import unittest.mock
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    'ingest_load', Path(__file__).with_name('bench') / 'ingest_load.py')
ingest_load = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ingest_load)

API_KEY = 'hr_live_unittest_' + 'f' * 48


class _Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def do_POST(self):
        length = int(self.headers.get('Content-Length', '0'))
        body = self.rfile.read(length)
        status = self.server.reply(self, body)
        payload = b'{}'
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *arguments):
        pass


class _LoopbackHTTPServer(http.server.ThreadingHTTPServer):
    """HTTPServer.server_bind resolves the bound address with socket.getfqdn, a reverse DNS
    lookup that can take tens of seconds on a restricted network; the tests need no name. The
    listen backlog is raised from socketserver's 5 so that a run's workers can all connect at once."""

    request_queue_size = 64

    def server_bind(self):
        socketserver.TCPServer.server_bind(self)
        self.server_name, self.server_port = self.server_address[:2]


class _Server:
    """A loopback HTTP/1.1 server whose status codes come from `statuses`, cycled."""

    def __init__(self, statuses=(202,)):
        self.statuses = list(statuses)
        self.requests = []
        self.lock = threading.Lock()
        self.httpd = _LoopbackHTTPServer(('127.0.0.1', 0), _Handler)
        self.httpd.daemon_threads = True
        self.httpd.reply = self.reply
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)

    def reply(self, handler, body):
        with self.lock:
            self.requests.append((dict(handler.headers), body))
            return self.statuses[(len(self.requests) - 1) % len(self.statuses)]

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *exc):
        self.httpd.shutdown()
        self.httpd.server_close()

    @property
    def base(self):
        return f'http://127.0.0.1:{self.httpd.server_address[1]}'


def _closed_port():
    with socket.socket() as probe:
        probe.bind(('127.0.0.1', 0))
        return probe.getsockname()[1]


def _run(base, rate, duration, concurrency=8, payload_bytes=64, idempotency='unique'):
    return ingest_load.run_load(ingest_load.Target.parse(base), API_KEY, rate, duration,
                                concurrency, payload_bytes, idempotency, 2.0, 'bench.unit')


class NearestRankTest(unittest.TestCase):

    def test_percentiles_are_nearest_rank(self):
        five = [40, 15, 50, 20, 35]
        cases = {5: 15, 20: 15, 30: 20, 40: 20, 50: 35, 60: 35, 95: 50, 100: 50}
        for percentile, expected in cases.items():
            with self.subTest(percentile=percentile):
                self.assertEqual(ingest_load.nearest_rank(five, percentile), expected)
        twenty = list(range(20, 0, -1))
        self.assertEqual(ingest_load.nearest_rank(twenty, 95), 19)  # exact: 95 * 20 / 100 = 19
        self.assertEqual(ingest_load.nearest_rank(twenty, 99.9), 20)

    def test_invalid_percentiles_and_empty_samples_are_rejected(self):
        for percentile in (0, -1, 100.5):
            with self.subTest(percentile=percentile), self.assertRaises(ValueError):
                ingest_load.nearest_rank([1], percentile)
        with self.assertRaises(ValueError):
            ingest_load.nearest_rank([], 50)

    def test_median_is_middle_value_or_mean_of_middles(self):
        self.assertEqual(ingest_load.median([3, 1, 2]), 2)
        self.assertEqual(ingest_load.median([4, 1, 3, 2]), 2.5)


class EventBodyTest(unittest.TestCase):

    def test_data_object_has_the_requested_size(self):
        for size in (64, 1024, 262000):
            with self.subTest(size=size):
                event = json.loads(ingest_load.event_body('bench.unit', size, 12345))
                data = json.dumps(event['data'], separators=(',', ':'))
                self.assertEqual(len(data.encode()), size)
                self.assertEqual(event['eventType'], 'bench.unit')


class LoadTest(unittest.TestCase):

    def test_pacing_hits_target_rate_within_tolerance(self):
        with _Server() as server:
            result = _run(server.base, rate=200, duration=1.5)
        self.assertEqual(result['requests'], 300)
        self.assertEqual(result['statusHistogram'], {'202': 300})
        self.assertAlmostEqual(result['achievedSendRate'], 200, delta=20)
        self.assertEqual(len(server.requests), 300)

    def test_unique_idempotency_keys_and_api_key_header_are_sent(self):
        with _Server() as server:
            _run(server.base, rate=100, duration=0.3, idempotency='unique')
            keys = [headers.get('Idempotency-Key') for headers, _ in server.requests]
            self.assertEqual(len(set(keys)), len(keys))
            self.assertTrue(all(headers.get('X-Api-Key') == API_KEY
                                for headers, _ in server.requests))
        with _Server() as server:
            _run(server.base, rate=100, duration=0.2, idempotency='none')
            self.assertTrue(all('Idempotency-Key' not in headers
                                for headers, _ in server.requests))

    def test_non_2xx_responses_are_counted_not_raised(self):
        with _Server(statuses=(202, 400, 429, 500, 503)) as server:
            result = _run(server.base, rate=100, duration=0.5)
        self.assertEqual(result['statusHistogram'],
                         {'202': 10, '400': 10, '429': 10, '500': 10, '503': 10})
        self.assertEqual(result['errorCount'], 0)
        self.assertEqual(result['serverErrors'], 20)
        self.assertEqual(result['rateLimited'], 10)
        self.assertEqual(result['accepted'], 10)

    def test_connection_failures_are_counted_as_errors_not_raised(self):
        result = _run(f'http://127.0.0.1:{_closed_port()}', rate=50, duration=0.2, concurrency=2)
        self.assertEqual(result['requests'], 10)
        self.assertEqual(result['answered'], 0)
        self.assertEqual(result['errorCount'], 10)
        self.assertEqual(result['errors'], {'ConnectionRefusedError': 10})
        self.assertIsNone(result['latencyMs'])


class ReportTest(unittest.TestCase):

    def test_report_json_contains_environment_fingerprint(self):
        with _Server() as server, tempfile.TemporaryDirectory() as directory:
            out = Path(directory) / 'ingest.json'
            with contextlib.redirect_stderr(io.StringIO()):
                status = ingest_load.main(['--base', server.base, '--key', API_KEY, '--rate', '50',
                                           '--duration', '0.4', '--warmup', '0.2', '--runs', '3',
                                           '--payload-bytes', '128', '--out', str(out)])
            text = out.read_text(encoding='utf-8')
        self.assertEqual(status, 0)
        self.assertNotIn(API_KEY, text)
        report = json.loads(text)
        environment = report['environment']
        for key in ('capturedAt', 'commit', 'cpu', 'memoryBytes', 'os', 'python', 'docker', 'ci'):
            with self.subTest(key=key):
                self.assertIn(key, environment)
        self.assertIn('model', environment['cpu'])
        self.assertIn('sha', environment['commit'])
        self.assertEqual(report['schemaVersion'], ingest_load.SCHEMA_VERSION)
        self.assertEqual(report['configuration']['target'], server.base)
        self.assertEqual([run['warmup'] for run in report['runs']], [True, False, False, False])
        self.assertEqual(report['statusHistogram'], {'202': 60})
        for key in ('median', 'medianAcceptedRate', 'p50', 'p95', 'p99', 'errorCount'):
            with self.subTest(key=key):
                self.assertIn(key, report)

    def test_key_env_reads_the_key_and_missing_key_fails(self):
        with _Server() as server, tempfile.TemporaryDirectory() as directory:
            out = Path(directory) / 'ingest.json'
            with unittest.mock.patch.dict('os.environ', {'BENCH_TEST_KEY': API_KEY}), \
                    contextlib.redirect_stderr(io.StringIO()):
                status = ingest_load.main(['--base', server.base, '--key-env', 'BENCH_TEST_KEY',
                                           '--rate', '20', '--duration', '0.2', '--out', str(out)])
            self.assertEqual(status, 0)
            self.assertTrue(all(headers.get('X-Api-Key') == API_KEY
                                for headers, _ in server.requests))
            with unittest.mock.patch.dict('os.environ', {}, clear=True), \
                    contextlib.redirect_stderr(io.StringIO()):
                missing = ingest_load.main(['--base', server.base, '--key-env', 'BENCH_TEST_KEY',
                                            '--rate', '20', '--duration', '0.2', '--out', str(out)])
            self.assertEqual(missing, 2)

    def test_plain_http_to_a_non_loopback_host_is_rejected_before_any_request(self):
        for base in ('http://192.168.1.50:8080', 'http://10.0.0.7', 'http://backend:8080',
                     'http://bench.example.com', 'http://[2001:db8::1]:8080',
                     'http://localhost.example.com:8080', 'http://[::ffff:192.168.1.50]'):
            with self.subTest(base=base), self.assertRaises(ValueError):
                ingest_load.Target.parse(base)
        with unittest.mock.patch.object(ingest_load.Sender, 'send') as send, \
                tempfile.TemporaryDirectory() as directory, \
                contextlib.redirect_stderr(io.StringIO()) as stderr:
            status = ingest_load.main(['--base', 'http://192.168.1.50:8080', '--key', API_KEY,
                                       '--rate', '20', '--duration', '0.2',
                                       '--out', str(Path(directory) / 'ingest.json')])
        self.assertEqual(status, 2)
        send.assert_not_called()
        self.assertIn('https://', stderr.getvalue())
        self.assertNotIn(API_KEY, stderr.getvalue())

    def test_plain_http_to_loopback_and_https_anywhere_are_accepted(self):
        for base, label in (('http://127.0.0.1:8080', 'http://127.0.0.1:8080'),
                            ('http://127.10.0.1:8080', 'http://127.10.0.1:8080'),
                            ('http://localhost:8080', 'http://localhost:8080'),
                            ('http://LOCALHOST', 'http://localhost:80'),
                            ('http://[::1]:8080', 'http://::1:8080'),
                            ('https://192.168.1.50:8443', 'https://192.168.1.50:8443'),
                            ('https://bench.example.com', 'https://bench.example.com:443')):
            with self.subTest(base=base):
                self.assertEqual(ingest_load.Target.parse(base).label(), label)

    def test_https_connections_verify_certificate_and_host_name(self):
        connection = ingest_load.Target.parse('https://bench.example.com').connect(5)
        try:
            self.assertEqual(connection._context.verify_mode, ssl.CERT_REQUIRED)
            self.assertTrue(connection._context.check_hostname)
        finally:
            connection.close()

    def test_base_url_with_query_is_rejected(self):
        with self.assertRaises(ValueError):
            ingest_load.Target.parse('http://127.0.0.1:8080/?key=secret')
        self.assertEqual(ingest_load.Target.parse('http://user:pw@127.0.0.1:8080').label(),
                         'http://127.0.0.1:8080')


if __name__ == '__main__':
    unittest.main()
