"""Unit tests for scripts/bench/ingest_load.py (remediation step R5.4, benchmark B3; game day
defects R9.2-D7 and R9.2-D8).

A local ThreadingHTTPServer stands in for the backend; no Docker and no HookRelay instance are
needed, so CI's `python3 -m unittest discover -s scripts -p 'test_*.py'` runs these. The server can
answer a given request with another status, drop its connection without an answer or hold it
unanswered, which is how the request records, the error classes and --fail-fast are tested.
"""
import contextlib
import http.client
import http.server
import importlib.util
import io
import json
import os
import random
import re
import signal
import socket
import socketserver
import ssl
import subprocess
import sys
import tempfile
import threading
import time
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
        if status == 'hang':
            self.server.release.wait(10)
        if status in ('drop', 'hang'):
            # No answer: the server closes the connection, the client sees it closed
            self.close_connection = True
            return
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
    """A loopback HTTP/1.1 server whose status codes come from `statuses`, cycled. `script` maps
    the 0-based number of a request (in arrival order) to another answer: a status, 'drop' (close
    the connection without an answer) or 'hang' (hold it unanswered until the server stops).
    `record=False` keeps only the count of requests."""

    def __init__(self, statuses=(202,), script=None, record=True):
        self.statuses = list(statuses)
        self.script = dict(script or {})
        self.record = record
        self.requests = []
        self.count = 0
        self.answers = []
        self.lock = threading.Lock()
        self.httpd = _LoopbackHTTPServer(('127.0.0.1', 0), _Handler)
        self.httpd.daemon_threads = True
        self.httpd.reply = self.reply
        self.httpd.release = threading.Event()
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)

    def reply(self, handler, body):
        with self.lock:
            number = self.count
            self.count += 1
            if self.record:
                self.requests.append((dict(handler.headers), body))
            answer = self.script.get(number, self.statuses[number % len(self.statuses)])
            if self.record:
                self.answers.append(answer)
            return answer

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *exc):
        self.httpd.release.set()
        self.httpd.shutdown()
        self.httpd.server_close()

    @property
    def base(self):
        return f'http://127.0.0.1:{self.httpd.server_address[1]}'


def _closed_port():
    with socket.socket() as probe:
        probe.bind(('127.0.0.1', 0))
        return probe.getsockname()[1]


def _run(base, rate, duration, concurrency=8, payload_bytes=64, idempotency='unique',
         timeout=2.0):
    return ingest_load.run_load(ingest_load.Target.parse(base), API_KEY, rate, duration,
                                concurrency, payload_bytes, idempotency, timeout, 'bench.unit')


def _main(*arguments):
    """ingest_load.main with the test key from the environment; (exit status, stderr text)."""
    with unittest.mock.patch.dict('os.environ', {'BENCH_TEST_KEY': API_KEY}), \
            contextlib.redirect_stderr(io.StringIO()) as stderr:
        status = ingest_load.main(['--key-env', 'BENCH_TEST_KEY', *arguments])
    return status, stderr.getvalue()


def _records(path):
    return [json.loads(line) for line in path.read_text(encoding='utf-8').splitlines()]


UTC_MILLISECONDS = re.compile(r'\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z')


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


# ==================== REQUEST RECORDS AND FAIL-FAST (R9.2-D7) ====================

class RequestRecordTest(unittest.TestCase):

    def test_givenServerAnswers202ThenOnce503_whenRunToTheEnd_thenEveryRequestHasExactlyOneRecord(self):
        # Given: a server that answers 202, except the 31st request (503)
        with _Server(script={30: 503}) as server, tempfile.TemporaryDirectory() as directory:
            out = Path(directory) / 'gen-gd1-a.json'

            # When
            status, stderr = _main('--base', server.base, '--rate', '100', '--duration', '0.8',
                                   '--concurrency', '4', '--tenant', 'a', '--out', str(out))
            records = _records(Path(directory) / 'gen-gd1-a.requests.jsonl')
            report = json.loads(out.read_text(encoding='utf-8'))
            texts = (out.read_text(encoding='utf-8'),
                     (Path(directory) / 'gen-gd1-a.requests.jsonl').read_text(encoding='utf-8'))
            answers = sorted(map(str, server.answers))

        # Then: one record per request the server received, in schedule order 0..79, the same
        # dispositions, the run complete; neither file nor stderr holds the key
        self.assertEqual(status, 0)
        self.assertEqual(len(records), 80)
        self.assertEqual(sorted(record['seq'] for record in records), list(range(80)))
        self.assertEqual(sorted(str(record['status']) for record in records), answers)
        self.assertEqual([record['status'] for record in records].count(503), 1)
        self.assertEqual(report['status'], 'complete')
        self.assertIsNone(report['stop'])
        self.assertEqual(report['statusHistogram'], {'202': 79, '503': 1})
        self.assertEqual(report['runs'][0]['requests'], 80)
        self.assertEqual(report['configuration']['requestsFile'], 'gen-gd1-a.requests.jsonl')
        for text in (*texts, stderr):
            self.assertNotIn(API_KEY, text)

    def test_givenRecords_whenRead_thenTimesAreUtcMillisecondsAndEveryFieldIsPresent(self):
        # Given / When: a short run
        with _Server() as server, tempfile.TemporaryDirectory() as directory:
            out = Path(directory) / 'report.json'
            requests = Path(directory) / 'custom.jsonl'
            before = time.time()
            status, _ = _main('--base', server.base, '--rate', '50', '--duration', '0.2',
                              '--tenant', 'b', '--out', str(out), '--requests-out', str(requests))
            after = time.time()
            records = _records(requests)

        # Then
        self.assertEqual(status, 0)
        self.assertEqual(len(records), 10)
        for record in records:
            with self.subTest(seq=record['seq']):
                self.assertEqual(set(record), {'seq', 'run', 'tenant', 'scheduledAt', 'startedAt',
                                               'durationMs', 'status', 'errorClass', 'error'})
                self.assertRegex(record['scheduledAt'], UTC_MILLISECONDS)
                self.assertRegex(record['startedAt'], UTC_MILLISECONDS)
                started = ingest_load.datetime.fromisoformat(
                    record['startedAt'].replace('Z', '+00:00')).timestamp()
                self.assertGreaterEqual(started, before - 0.01)
                self.assertLessEqual(started, after + 0.01)
                self.assertGreaterEqual(record['startedAt'], record['scheduledAt'][:-5])
                self.assertGreaterEqual(record['durationMs'], 0)
                self.assertEqual((record['run'], record['tenant'], record['status']), (0, 'b', 202))
                self.assertIsNone(record['errorClass'])
                self.assertIsNone(record['error'])

    def test_givenFailFast_whenServerAnswers503Once_thenStopsThereExitsThreeAndRecordsTheStop(self):
        # Given: one worker, so the 21st request (seq 20) is the 21st the server sees
        with _Server(script={20: 503}) as server, tempfile.TemporaryDirectory() as directory:
            out = Path(directory) / 'gen-gd1-a.json'

            # When
            status, stderr = _main('--base', server.base, '--rate', '100', '--duration', '2',
                                   '--concurrency', '1', '--tenant', 'a', '--fail-fast',
                                   '--out', str(out))
            records = _records(Path(directory) / 'gen-gd1-a.requests.jsonl')
            report = json.loads(out.read_text(encoding='utf-8'))
            received = server.count
            texts = (out.read_text(encoding='utf-8'),
                     (Path(directory) / 'gen-gd1-a.requests.jsonl').read_text(encoding='utf-8'))

        # Then: nothing after the 503 was sent, one STOP line names it, the report says why
        self.assertEqual(status, ingest_load.EXIT_STOPPED)
        self.assertEqual(received, 21)
        self.assertEqual([record['seq'] for record in records], list(range(21)))
        self.assertEqual(records[-1]['status'], 503)
        stops = [line for line in stderr.splitlines() if 'STOP' in line]
        self.assertEqual(len(stops), 1)
        self.assertIn('seq=20 ', stops[0])
        self.assertIn('class=http_503', stops[0])
        self.assertIn('tenant=a', stops[0])
        self.assertIn(f'startedAt={records[-1]["startedAt"]}', stops[0])
        self.assertEqual(report['status'], 'stopped')
        self.assertEqual(report['stop'], {'reason': 'fail-fast', 'seq': 20, 'run': 0,
                                          'startedAt': records[-1]['startedAt'],
                                          'class': 'http_503', 'status': 503})
        self.assertEqual(report['runs'][0]['requests'], 21)
        self.assertEqual(report['runs'][0]['planned'], 200)
        self.assertEqual(report['statusHistogram'], {'202': 20, '503': 1})
        for text in (*texts, stderr):
            self.assertNotIn(API_KEY, text)

    def test_givenFailFast_whenServerDropsOneConnection_thenStopsWithConnectionResetClass(self):
        # Given: the 11th request's connection is closed without an answer
        with _Server(script={10: 'drop'}) as server, tempfile.TemporaryDirectory() as directory:
            out = Path(directory) / 'gen-gd1-b.json'

            # When
            status, stderr = _main('--base', server.base, '--rate', '100', '--duration', '2',
                                   '--concurrency', '1', '--tenant', 'b', '--fail-fast',
                                   '--out', str(out))
            records = _records(Path(directory) / 'gen-gd1-b.requests.jsonl')
            report = json.loads(out.read_text(encoding='utf-8'))

        # Then: the request without a status is recorded with its class and a fixed message
        self.assertEqual(status, ingest_load.EXIT_STOPPED)
        self.assertEqual(len(records), 11)
        dropped = records[-1]
        self.assertEqual((dropped['seq'], dropped['status'], dropped['errorClass']),
                         (10, None, 'connection_reset'))
        self.assertEqual(dropped['error'],
                         'RemoteDisconnected: remote end closed connection without response')
        self.assertIn('class=connection_reset', stderr)
        self.assertEqual(report['errorClasses'], {'connection_reset': 1})
        self.assertEqual(report['runs'][0]['errors'], {'RemoteDisconnected': 1})
        self.assertNotIn(API_KEY, stderr)

    def test_givenNoFailFast_whenServerDropsOneConnection_thenRunGoesOnAndRecordsIt(self):
        # Given / When: the 6th connection dropped, no --fail-fast
        with _Server(script={5: 'drop'}) as server:
            result = _run(server.base, rate=100, duration=0.3, concurrency=1)

        # Then
        self.assertEqual(result['requests'], 30)
        self.assertEqual(result['errorClasses'], {'connection_reset': 1})
        self.assertEqual(result['statusHistogram'], {'202': 29})

    def test_givenGeneratorKilled_whenRequestFileRead_thenEveryRecordIsWholeAndAReportExists(self):
        # Given: a generator in its own process, offering 100 requests per second for 30 s
        with _Server(record=False) as server, tempfile.TemporaryDirectory() as directory:
            out = Path(directory) / 'gen-kill-a.json'
            requests = Path(directory) / 'gen-kill-a.requests.jsonl'
            process = subprocess.Popen(
                [sys.executable, str(Path(ingest_load.__file__)), '--base', server.base,
                 '--key-env', 'BENCH_TEST_KEY', '--rate', '100', '--duration', '30',
                 '--concurrency', '2', '--tenant', 'a', '--out', str(out)],
                env=dict(os.environ, BENCH_TEST_KEY=API_KEY), stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL)
            try:
                deadline = time.monotonic() + 20
                while time.monotonic() < deadline and (
                        not requests.exists() or requests.read_text().count('\n') < 50):
                    time.sleep(0.05)

                # When: it is killed (as by the slice's memory cap: no handler runs)
                process.kill()
            finally:
                process.wait(10)
            lines = requests.read_text(encoding='utf-8').splitlines()
            records = [json.loads(line) for line in lines]
            report = json.loads(out.read_text(encoding='utf-8'))
            received = server.count

        # Then: every record written survives whole; at most the two in flight are missing
        self.assertEqual(process.returncode, -signal.SIGKILL)
        self.assertGreaterEqual(len(records), 50)
        self.assertEqual(len({record['seq'] for record in records}), len(records))
        self.assertLessEqual(received - len(records), 2)
        self.assertGreaterEqual(received - len(records), 0)
        self.assertEqual(report['status'], 'running')

    def test_givenCheckpointInterval_whenRunLasts_thenReportIsRewrittenWhileRunning(self):
        # Given: a 0.2 s checkpoint interval; a report reader on the side
        with _Server() as server, tempfile.TemporaryDirectory() as directory, \
                unittest.mock.patch.object(ingest_load, 'CHECKPOINT_SECONDS', 0.2):
            out = Path(directory) / 'report.json'
            seen = []
            done = threading.Event()

            def read_reports():
                while not done.is_set():
                    with contextlib.suppress(OSError, ValueError):
                        report = json.loads(out.read_text(encoding='utf-8'))
                        seen.append((report['status'], sum(run['requests']
                                                           for run in report['runs'])))
                    time.sleep(0.05)

            reader = threading.Thread(target=read_reports)
            reader.start()
            try:
                # When
                status, _ = _main('--base', server.base, '--rate', '50', '--duration', '1.5',
                                  '--out', str(out))
            finally:
                done.set()
                reader.join()
            final = json.loads(out.read_text(encoding='utf-8'))

        # Then: running reports with a growing count before the complete one
        self.assertEqual(status, 0)
        running = [count for state, count in seen if state == 'running']
        self.assertTrue(any(0 < count < 75 for count in running), seen[:20])
        self.assertEqual(running, sorted(running))
        self.assertEqual((final['status'], final['runs'][0]['requests']), ('complete', 75))

    def test_givenSigint_whenRunning_thenRunStopsAndReportIsInterrupted(self):
        # Given: SIGINT once the generator has written its first report
        with _Server() as server, tempfile.TemporaryDirectory() as directory:
            out = Path(directory) / 'report.json'

            def interrupt():
                deadline = time.monotonic() + 10
                while not out.exists() and time.monotonic() < deadline:
                    time.sleep(0.02)
                time.sleep(0.3)
                os.kill(os.getpid(), signal.SIGINT)

            sender = threading.Thread(target=interrupt)
            sender.start()
            try:
                # When
                status, stderr = _main('--base', server.base, '--rate', '50', '--duration', '20',
                                       '--out', str(out))
            finally:
                sender.join()
            report = json.loads(out.read_text(encoding='utf-8'))
            records = _records(Path(directory) / 'report.requests.jsonl')

        # Then
        self.assertEqual(status, 128 + signal.SIGINT)
        self.assertEqual(report['status'], 'interrupted')
        self.assertEqual(report['stop']['reason'], 'signal')
        self.assertEqual(report['stop']['signal'], 'SIGINT')
        self.assertLess(len(records), 1000)
        self.assertEqual(report['runs'][0]['requests'], len(records))
        self.assertIn('status interrupted', stderr)

    def test_givenKeyWithLineBreakOrSpace_whenRun_thenExitsTwoWithoutPrintingIt(self):
        # Given: keys a header cannot carry (a CRLF key file, a pasted space); http.client would
        # raise an exception whose message holds the key
        for key in (API_KEY + '\r', API_KEY + '\r\n', 'hr live ' + API_KEY):
            with self.subTest(key=repr(key[-3:])), _Server() as server, \
                    tempfile.TemporaryDirectory() as directory, \
                    unittest.mock.patch.dict('os.environ', {'BENCH_TEST_KEY': key}), \
                    contextlib.redirect_stderr(io.StringIO()) as stderr:
                # When
                status = ingest_load.main(['--base', server.base, '--key-env', 'BENCH_TEST_KEY',
                                           '--rate', '20', '--duration', '0.2',
                                           '--out', str(Path(directory) / 'report.json')])

                # Then: refused before any request, and neither the key nor its parts printed
                self.assertEqual(status, 2)
                self.assertEqual(server.count, 0)
                self.assertNotIn(API_KEY, stderr.getvalue())
                self.assertIn('API key', stderr.getvalue())

    def test_givenInternalErrorCarryingTheKey_whenRun_thenReportFailedAndStderrWithoutTheKey(self):
        # Given: an unexpected failure on a worker whose message holds the key
        def explode(*arguments):
            raise RuntimeError('unexpected ' + API_KEY)

        with _Server() as server, tempfile.TemporaryDirectory() as directory, \
                unittest.mock.patch.object(ingest_load.Sender, 'send', explode):
            out = Path(directory) / 'report.json'

            # When
            status, stderr = _main('--base', server.base, '--rate', '50', '--duration', '0.2',
                                   '--out', str(out))
            text = out.read_text(encoding='utf-8')

        # Then: a failed report, exit 1, the exception's class and place but never its message
        self.assertEqual(status, 1)
        self.assertEqual(json.loads(text)['status'], 'failed')
        self.assertIn('internal error RuntimeError at ', stderr)
        self.assertNotIn(API_KEY, stderr)
        self.assertNotIn(API_KEY, text)

    def test_givenInvalidTenantOrSamePaths_whenParsed_thenRejected(self):
        for arguments in (['--tenant', 'a b'], ['--tenant', 'x' * 33], ['--tenant', 'a;rm'],
                          ['--requests-out', 'report.json']):
            with self.subTest(arguments=arguments), self.assertRaises(SystemExit), \
                    contextlib.redirect_stderr(io.StringIO()):
                ingest_load.parse_arguments(['--base', 'http://127.0.0.1:1', '--key', 'k',
                                             '--rate', '1', '--duration', '1',
                                             '--out', 'report.json', *arguments])

    def test_givenReportPath_whenSidecarDerived_thenItSitsNextToTheReport(self):
        self.assertEqual(ingest_load.requests_path(Path('/g/gen-gd1-a.json')),
                         Path('/g/gen-gd1-a.requests.jsonl'))
        self.assertEqual(ingest_load.requests_path(Path('/g/report')),
                         Path('/g/report.requests.jsonl'))


# ==================== ERROR CLASSES (R9.2-D7) ====================

class ErrorClassTest(unittest.TestCase):

    def test_givenEachFailureKind_whenClassified_thenItHasItsDocumentedClass(self):
        cases = (
            (socket.gaierror(-2, 'Name or service not known'), 'connect', 'dns'),
            (ssl.SSLError(1, 'wrong version number'), 'connect', 'tls'),
            (ssl.SSLCertVerificationError(1, 'certificate verify failed'), 'connect', 'tls'),
            (TimeoutError('timed out'), 'connect', 'connect_timeout'),
            (TimeoutError('timed out'), 'exchange', 'read_timeout'),
            (ConnectionRefusedError(111, 'Connection refused'), 'connect', 'connection_refused'),
            (ConnectionResetError(104, 'Connection reset by peer'), 'exchange', 'connection_reset'),
            (BrokenPipeError(32, 'Broken pipe'), 'exchange', 'connection_reset'),
            (ConnectionAbortedError(103, 'Software caused connection abort'), 'exchange',
             'connection_reset'),
            (http.client.RemoteDisconnected('Remote end closed connection without response'),
             'exchange', 'connection_reset'),
            (OSError(101, 'Network is unreachable'), 'connect', 'other'),
            (http.client.IncompleteRead(b'partial'), 'exchange', 'other'),
            (http.client.BadStatusLine('garbage'), 'exchange', 'other'),
        )
        for failure, phase, expected in cases:
            with self.subTest(failure=type(failure).__name__, phase=phase):
                self.assertEqual(ingest_load.classify_failure(failure, phase), expected)
                self.assertIn(expected, ingest_load.ERROR_CLASSES)

    def test_givenFailuresCarryingPeerBytes_whenMessageBuilt_thenOnlyTypeAndFixedReasonRemain(self):
        marker = 'peer-bytes-' + API_KEY
        cases = (
            (http.client.BadStatusLine(marker), 'BadStatusLine'),
            (http.client.IncompleteRead(marker.encode()), 'IncompleteRead'),
            (http.client.LineTooLong(marker), 'LineTooLong'),
            (ConnectionRefusedError(111, 'Connection refused'),
             'ConnectionRefusedError: Connection refused'),
            (TimeoutError('timed out'), 'TimeoutError: timed out'),
            (socket.gaierror(-2, 'Name or service not known'),
             'gaierror: Name or service not known'),
        )
        for failure, expected in cases:
            with self.subTest(failure=type(failure).__name__):
                message = ingest_load.failure_message(failure)
                self.assertEqual(message, expected)
                self.assertNotIn(marker, message)
                self.assertLessEqual(len(message), ingest_load.MAX_ERROR_MESSAGE)

    def test_givenRefusedConnection_whenRunLoads_thenErrorClassIsConnectionRefused(self):
        result = _run(f'http://127.0.0.1:{_closed_port()}', rate=50, duration=0.1, concurrency=1)
        self.assertEqual(result['errorClasses'], {'connection_refused': 5})

    def test_givenServerThatNeverAnswersOnce_whenRequestTimesOut_thenErrorClassIsReadTimeout(self):
        with _Server(script={3: 'hang'}) as server:
            result = _run(server.base, rate=50, duration=0.2, concurrency=1, timeout=0.3)
        self.assertEqual(result['errorClasses'], {'read_timeout': 1})
        self.assertEqual(result['statusHistogram'], {'202': 9})

    def test_givenConnectTimesOut_whenRunLoads_thenErrorClassIsConnectTimeout(self):
        with _Server() as server, unittest.mock.patch.object(
                http.client.HTTPConnection, 'connect', side_effect=TimeoutError('timed out')):
            result = _run(server.base, rate=50, duration=0.1, concurrency=1)
        self.assertEqual(result['errorClasses'], {'connect_timeout': 5})

    def test_givenHttpsToPlainHttpServer_whenRunLoads_thenErrorClassIsTls(self):
        with _Server() as server:
            base = server.base.replace('http://', 'https://')
            result = _run(base, rate=50, duration=0.1, concurrency=1)
        self.assertEqual(result['errorClasses'], {'tls': 5})

    def test_givenUnresolvableHost_whenRunLoads_thenErrorClassIsDns(self):
        failure = socket.gaierror(-2, 'Name or service not known')
        with _Server() as server, unittest.mock.patch.object(
                http.client.socket, 'create_connection', side_effect=failure):
            result = _run(server.base, rate=50, duration=0.1, concurrency=1)
        self.assertEqual(result['errorClasses'], {'dns': 5})


# ==================== LATENCY SKETCH (R9.2-D8) ====================

class LatencySketchTest(unittest.TestCase):

    def test_givenRandomSamples_whenSketched_thenPercentilesWithinTheRelativeAccuracy(self):
        generator = random.Random(20261213)
        samples = [generator.lognormvariate(3, 1.5) for _ in range(20000)]
        sketch = ingest_load.LatencySketch()
        for sample in samples:
            sketch.add(sample)
        for percentile in (1, 25, 50, 90, 95, 99, 99.9, 100):
            with self.subTest(percentile=percentile):
                exact = ingest_load.nearest_rank(samples, percentile)
                self.assertLessEqual(abs(sketch.percentile(percentile) - exact),
                                     exact * ingest_load.SKETCH_RELATIVE_ACCURACY * 1.0001)
        summary = sketch.summary()
        self.assertEqual(summary['count'], 20000)
        self.assertEqual(summary['min'], round(min(samples), 3))
        self.assertEqual(summary['max'], round(max(samples), 3))
        self.assertEqual(summary['mean'], round(sum(samples) / len(samples), 3))

    def test_givenEdgeSamples_whenSketched_thenExtremesSingleValuesAndTinyValuesAreExact(self):
        cases = {'single value': [1225.0], 'all equal': [42.5] * 7,
                 'below the low bound': [0.0, -0.0004, 0.0009], 'mixed': [0.0, 3.0, 1000.0]}
        for name, samples in cases.items():
            sketch = ingest_load.LatencySketch()
            for sample in samples:
                sketch.add(sample)
            with self.subTest(case=name):
                self.assertEqual(sketch.percentile(100), max(samples))
                self.assertEqual(sketch.percentile(0.1), min(samples))
                if name != 'mixed':
                    self.assertAlmostEqual(sketch.percentile(50),
                                           ingest_load.nearest_rank(samples, 50),
                                           delta=ingest_load.SKETCH_LOW_MS + 1e-9
                                           + 0.001 * abs(ingest_load.nearest_rank(samples, 50)))
        self.assertIsNone(ingest_load.LatencySketch().summary())

    def test_givenManySamplesInOneRange_whenSketched_thenBucketCountDependsOnTheRangeOnly(self):
        sketch = ingest_load.LatencySketch()
        generator = random.Random(9)
        for _ in range(200000):
            sketch.add(generator.uniform(1, 10000))
        # ln(10000) / ln((1 + a) / (1 - a)) buckets cover 1 ms to 10 s
        bound = math_ceil_log_range(1, 10000, ingest_load.SKETCH_RELATIVE_ACCURACY) + 2
        self.assertLessEqual(len(sketch._buckets), bound)


def math_ceil_log_range(low, high, accuracy):
    import math
    return math.ceil(math.log(high / low) / math.log((1 + accuracy) / (1 - accuracy)))


# ==================== BOUNDED MEMORY (R9.2-D8) ====================

PEAK_RSS_PROBE = """
import resource, runpy, sys
sys.argv = sys.argv[1:]
try:
    runpy.run_path(sys.argv[0], run_name='__main__')
except SystemExit as stopped:
    if stopped.code:
        raise
peak = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
print('PEAK', peak if sys.platform == 'darwin' else peak * 1024)
"""


class BoundedMemoryTest(unittest.TestCase):

    def _peak_rss(self, server, directory, requests):
        rate = 2000
        completed = subprocess.run(
            [sys.executable, '-c', PEAK_RSS_PROBE, str(Path(ingest_load.__file__)),
             '--base', server.base, '--key-env', 'BENCH_TEST_KEY', '--rate', str(rate),
             '--duration', str(requests / rate), '--concurrency', '8',
             '--out', str(Path(directory) / f'memory-{requests}.json')],
            env=dict(os.environ, BENCH_TEST_KEY=API_KEY), capture_output=True, text=True,
            timeout=120, check=True)
        report = json.loads((Path(directory) / f'memory-{requests}.json').read_text())
        self.assertEqual(report['statusHistogram'], {'202': requests})
        return int(completed.stdout.split('PEAK')[-1])

    def test_givenTwelveTimesMoreRequests_whenGeneratorRuns_thenPeakRssGrowsByLessThanFourMebibytes(
            self):
        # Given: the same generator for 500 and for 6,000 requests (R9.2-D8: 21,000 in GD-1)
        with _Server(record=False) as server, tempfile.TemporaryDirectory() as directory:
            # When
            small = self._peak_rss(server, directory, 500)
            large = self._peak_rss(server, directory, 6000)

        # Then: memory does not grow with the number of requests (it grew about 2 KB per request)
        self.assertLess(large - small, 4 * 1024 * 1024, (small, large))


if __name__ == '__main__':
    unittest.main()
