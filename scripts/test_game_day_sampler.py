"""Tests of the backend sampler of docs/operations/staging-game-day.md, section 3, "Host (root)".

The test runs the documented snippet itself: the snap function, the metric pattern and the body of
the sampling loop, extracted from the document. Only the container is replaced: docker exec runs
the snippet's bash -c locally, and the management port is a local stub server that answers like
Spring Boot's actuator, whose health bodies end without a line feed (R9.2-GD2-SAMPLER).
"""
import re
import socket
import socketserver
import subprocess
import threading
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
GAME_DAY = ROOT / 'docs' / 'operations' / 'staging-game-day.md'
MANAGEMENT_ADDRESS = '/dev/tcp/127.0.0.1/9090'
LOOP_START = 'while sleep 5; do'
LOOP_END = 'done | tee -a "$GD_DIR/sampler.log"'
# docker exec CONTAINER COMMAND... runs COMMAND here; compose ps -q backend names a container.
CONTAINER_STUBS = '''compose() { echo backend-container; }
docker() { [ "$1" = exec ] || return 1; shift 2; "$@"; }
'''
TIMESTAMP = r'\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ'
METRICS = ('# HELP hookrelay_outbox_backlog Rows of the outbox not yet published\n'
           '# TYPE hookrelay_outbox_backlog gauge\n'
           'hookrelay_outbox_backlog 3.0\n'
           'jvm_threads_live_threads 41.0\n'
           'hookrelay_broker_connected 1.0')


def sampler_block():
    """The first bash block after "**Host (root):**" in section 3 of the game-day procedure."""
    text = GAME_DAY.read_text(encoding='utf-8')
    for marker in ('\n## 3. Session setup\n', '**Host (root):**'):
        if marker not in text:
            raise AssertionError(f'{GAME_DAY.name} has no {marker.strip()!r} any more')
        text = text[text.index(marker):]
    match = re.search(r'^```bash\n(.*?)^```', text, re.S | re.M)
    if match is None or 'snap()' not in match.group(1):
        raise AssertionError('no bash block with snap() after **Host (root):** in section 3')
    return match.group(1)


def sampler_once(port):
    """The documented sampler as one bash script that takes one sample from 127.0.0.1:port."""
    block = sampler_block()
    for marker in (LOOP_START, LOOP_END):
        if block.count(marker) != 1:
            raise AssertionError(f'the sampler block names {marker!r} {block.count(marker)} times')
    setup, loop = block.split(LOOP_START + '\n')
    body = loop.split(LOOP_END)[0]
    if setup.count(MANAGEMENT_ADDRESS) != 1:
        raise AssertionError(f'the sampler names {MANAGEMENT_ADDRESS} {setup.count(MANAGEMENT_ADDRESS)} times')
    setup = setup.replace(MANAGEMENT_ADDRESS, f'/dev/tcp/127.0.0.1/{port}')
    return CONTAINER_STUBS + setup + body


class ActuatorStub(socketserver.ThreadingTCPServer):
    """Answers GET PATH HTTP/1.0 with responses[PATH] = (status, body) and closes the connection."""
    daemon_threads = True

    def __init__(self, responses):
        super().__init__(('127.0.0.1', 0), ActuatorHandler)
        self.responses = responses


class ActuatorHandler(socketserver.StreamRequestHandler):
    def handle(self):
        request = b''
        while b'\r\n\r\n' not in request:
            chunk = self.request.recv(4096)
            if not chunk:
                return
            request += chunk
        path = request.split(b' ')[1].decode('ascii')
        status, body = self.server.responses.get(path, (404, ''))
        content = body.encode('utf-8')
        self.wfile.write(f'HTTP/1.1 {status} \r\nContent-Type: application/json\r\n'
                         f'Content-Length: {len(content)}\r\nConnection: close\r\n\r\n'.encode('ascii')
                         + content)


class GameDaySamplerTest(unittest.TestCase):
    def run_sampler(self, port):
        result = subprocess.run(['bash', '-c', sampler_once(port)],
                                capture_output=True, text=True, timeout=30, check=False)
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout

    def sample(self, responses):
        server = ActuatorStub(responses)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            return self.run_sampler(server.server_address[1])
        finally:
            server.shutdown()
            server.server_close()

    def test_givenHealthBodiesWithoutTrailingNewline_whenSampled_thenReportsReadinessAndLivenessSeparately(self):
        cases = {
            'readiness down, liveness up': ((503, '{"status":"OUT_OF_SERVICE"}'), (200, '{"status":"UP"}'),
                                            'readiness=503 liveness=200'),
            'readiness up, liveness down': ((200, '{"status":"UP"}'), (503, '{"status":"DOWN"}'),
                                            'readiness=200 liveness=503'),
            'both up': ((200, '{"status":"UP"}'), (200, '{"status":"UP"}'), 'readiness=200 liveness=200'),
        }
        for name, (readiness, liveness, expected) in cases.items():
            with self.subTest(name):
                # Given actuator bodies that end without a line feed, as Spring Boot's do
                responses = {'/actuator/health/readiness': readiness,
                             '/actuator/health/liveness': liveness,
                             '/actuator/prometheus': (200, METRICS)}

                # When the documented sampler takes one sample
                output = self.sample(responses)

                # Then the line has both statuses and the selected metrics
                self.assertRegex(output, rf'\A{TIMESTAMP} {expected} hookrelay_outbox_backlog 3\.0 '
                                         r'hookrelay_broker_connected 1\.0\n\Z')

    def test_givenMetricsBodyWithTrailingNewline_whenSampled_thenReportsTheSameLine(self):
        # Given a metrics body that ends with a line feed, as the Prometheus text format does
        responses = {'/actuator/health/readiness': (200, '{"status":"UP"}'),
                     '/actuator/health/liveness': (200, '{"status":"UP"}'),
                     '/actuator/prometheus': (200, METRICS + '\n')}

        # When the documented sampler takes one sample
        output = self.sample(responses)

        # Then the line is unchanged by the trailing line feed
        self.assertRegex(output, rf'\A{TIMESTAMP} readiness=200 liveness=200 hookrelay_outbox_backlog 3\.0 '
                                 r'hookrelay_broker_connected 1\.0\n\Z')

    def test_givenManagementPortClosed_whenSampled_thenReportsNoStatus(self):
        # Given no listener on the management port (a free port: bound once, then closed; a socket
        # that stays bound without listening makes macOS time out the connect instead of refusing it)
        with socket.socket() as probe:
            probe.bind(('127.0.0.1', 0))
            port = probe.getsockname()[1]

        # When the documented sampler takes one sample
        output = self.run_sampler(port)

        # Then it reports neither status rather than a stale or guessed one
        self.assertRegex(output, rf'\A{TIMESTAMP} readiness=none liveness=none\n\Z')


if __name__ == '__main__':
    unittest.main()
