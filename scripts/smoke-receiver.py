#!/usr/bin/env python3
"""Disposable webhook receiver for the Compose end-to-end smoke and the staging game day.

Remediation step R7.3 (audit H-11, Phase 3 Step 10; ruling X-18). Standard library only. It
answers by path and records every request; it never verifies signatures, so verification in the
orchestrating script stays independent of the receiver:

    POST /hook/ok        200
    POST /hook/gone      410 (permanent failure)
    POST /hook/flaky     503 for the first request of a webhook-id, 200 for every later one
    POST /hook/http503   503 with Retry-After: 5, always
    POST /hook/slowdrip  200 headers, then one body byte every 4.9 s for --slowdrip-seconds
    POST /hook/hold      reads the request and never answers (until the client gives up)

Any other path answers 404, any other method 405. Each request is appended to
<log-dir>/requests.jsonl as one JSON object: path, lower-case headers, base64 body, received_at.
A body above 1 MiB is refused with 413 without being read. A response sent without reading the
request body (405, 411, 413) carries Connection: close and ends the connection, so unread body
bytes are never parsed as another request. Bodies are never printed.

By default the receiver serves HTTPS (TLS 1.2 or later) with --cert and --key. --plain-http PORT
serves plain HTTP instead, for a TLS-terminating proxy in front of it (remediation step R8.3's
staging receiver reuses this script unchanged). Nothing here relaxes HookRelay's own outbound
policy: the backend still requires HTTPS on 443, a public address and a certificate whose name
matches the endpoint's hostname.
"""
import argparse
import base64
import json
import signal
import ssl
import sys
import threading
import time
from datetime import UTC, datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

MAX_BODY_BYTES = 1024 * 1024
DRIP_INTERVAL_SECONDS = 4.9
HANDSHAKE_TIMEOUT_SECONDS = 10
REQUEST_LOG = 'requests.jsonl'


class Recorder:
    """Appends one JSON line per request; thread-safe."""

    def __init__(self, directory):
        self._path = Path(directory) / REQUEST_LOG
        self._lock = threading.Lock()

    def record(self, path, headers, body):
        entry = {
            'path': path,
            'headers': {name.lower(): value for name, value in headers.items()},
            'body_b64': base64.b64encode(body).decode('ascii'),
            'received_at': datetime.now(UTC).isoformat(timespec='milliseconds'),
        }
        line = json.dumps(entry, separators=(',', ':')) + '\n'
        with self._lock, self._path.open('a', encoding='utf-8') as log:
            log.write(line)
            log.flush()


class FlakyState:
    """Remembers the webhook-ids that already received their one 503."""

    def __init__(self):
        self._seen = set()
        self._lock = threading.Lock()

    def first_request(self, webhook_id):
        with self._lock:
            if webhook_id in self._seen:
                return False
            self._seen.add(webhook_id)
            return True


def make_handler(recorder, flaky, slowdrip_seconds, hold_seconds, stopping, drip_wait=None):
    """drip_wait() pauses before each slow-drip body byte and returns True to stop dripping; the
    default waits DRIP_INTERVAL_SECONDS or until the receiver stops (tests pass a latch)."""
    if drip_wait is None:
        def drip_wait():
            return stopping.wait(DRIP_INTERVAL_SECONDS)

    class Handler(BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.1'
        server_version = 'hookrelay-smoke-receiver'
        sys_version = ''

        def log_message(self, format, *args):  # noqa: A002 - signature of the base class
            # One terse line per request; no headers, no body.
            sys.stderr.write('receiver: ' + (format % args) + '\n')

        def handle_expect_100(self):
            # Refuse an oversized body before the client sends it.
            length = self.headers.get('Content-Length', '')
            if length.isdigit() and int(length) > MAX_BODY_BYTES:
                self.answer(413, close=True)
                return False
            return super().handle_expect_100()

        def do_POST(self):
            path = self.path.split('?', 1)[0]
            length = self.headers.get('Content-Length')
            if length is None or not length.isdigit():
                return self.answer(411, close=True)
            if int(length) > MAX_BODY_BYTES:
                return self.answer(413, close=True)
            body = self.rfile.read(int(length))
            recorder.record(self.path, self.headers, body)
            if path == '/hook/ok':
                return self.answer(200)
            if path == '/hook/gone':
                return self.answer(410)
            if path == '/hook/flaky':
                webhook_id = self.headers.get('webhook-id', '')
                return self.answer(503 if flaky.first_request(webhook_id) else 200)
            if path == '/hook/http503':
                return self.answer(503, {'Retry-After': '5'})
            if path == '/hook/slowdrip':
                return self.drip()
            if path == '/hook/hold':
                return self.hold()
            return self.answer(404)

        def do_GET(self):
            # The body of a refused method is never read: close rather than parse it as a request.
            self.answer(405, {'Allow': 'POST'}, close=True)

        do_PUT = do_PATCH = do_DELETE = do_HEAD = do_OPTIONS = do_GET

        def answer(self, status, headers=None, close=False):
            self.send_response(status)
            for name, value in (headers or {}).items():
                self.send_header(name, value)
            self.send_header('Content-Length', '0')
            if close:
                # send_header also sets close_connection for this value.
                self.send_header('Connection', 'close')
            self.end_headers()

        def drip(self):
            count = max(1, int(slowdrip_seconds / DRIP_INTERVAL_SECONDS))
            self.send_response(200)
            self.send_header('Content-Type', 'text/plain')
            self.send_header('Content-Length', str(count))
            self.end_headers()
            self.wfile.flush()
            for _ in range(count):
                if drip_wait():
                    break
                try:
                    self.wfile.write(b'.')
                    self.wfile.flush()
                except OSError:
                    break
            self.close_connection = True

        def hold(self):
            # Never answers: wait until the client closes the connection, the hold limit passes
            # or the receiver stops, then drop the connection without a status line.
            deadline = time.monotonic() + hold_seconds
            self.connection.settimeout(1)
            while not stopping.is_set() and time.monotonic() < deadline:
                try:
                    if self.connection.recv(1) == b'':
                        break
                except (TimeoutError, ssl.SSLWantReadError):
                    continue
                except OSError:
                    break
            self.close_connection = True

    return Handler


class Server(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, address, handler, tls_context):
        super().__init__(address, handler)
        self.tls_context = tls_context

    def finish_request(self, request, client_address):
        # The TLS handshake runs in the request's own thread, so a slow or failing client never
        # blocks accept(). A client that rejects the certificate (wrong.smoke.test) ends here.
        if self.tls_context is not None:
            request.settimeout(HANDSHAKE_TIMEOUT_SECONDS)
            try:
                request = self.tls_context.wrap_socket(request, server_side=True)
            except (ssl.SSLError, OSError):
                return
            request.settimeout(None)
        super().finish_request(request, client_address)

    def handle_error(self, request, client_address):
        # Disconnects and resets are normal for this fixture; keep the log free of tracebacks.
        sys.stderr.write(f'receiver: connection error from {client_address[0]}\n')


def tls_context(cert, key):
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(cert, key)
    return context


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--cert', help='PEM certificate chain (HTTPS mode)')
    parser.add_argument('--key', help='PEM private key (HTTPS mode)')
    parser.add_argument('--port', type=int, default=443, help='HTTPS port (default 443)')
    parser.add_argument('--plain-http', type=int, metavar='PORT',
                        help='serve plain HTTP on PORT behind a TLS-terminating proxy')
    parser.add_argument('--bind', default='0.0.0.0', help='listen address (default 0.0.0.0)')
    parser.add_argument('--log-dir', required=True, help='directory for requests.jsonl')
    parser.add_argument('--slowdrip-seconds', type=float, default=60.0,
                        help='how long /hook/slowdrip keeps sending its body (default 60)')
    parser.add_argument('--hold-seconds', type=float, default=600.0,
                        help='upper bound for /hook/hold (default 600)')
    args = parser.parse_args(argv)
    if args.plain_http is None and not (args.cert and args.key):
        parser.error('HTTPS mode needs --cert and --key (or use --plain-http PORT)')
    return args


def main(argv=None):
    args = parse_args(argv)
    stopping = threading.Event()
    handler = make_handler(Recorder(args.log_dir), FlakyState(), args.slowdrip_seconds,
                           args.hold_seconds, stopping)
    if args.plain_http is not None:
        server = Server((args.bind, args.plain_http), handler, None)
        mode = f'plain HTTP on {args.bind}:{args.plain_http}'
    else:
        server = Server((args.bind, args.port), handler, tls_context(args.cert, args.key))
        mode = f'HTTPS on {args.bind}:{args.port}'

    def stop(signum, frame):
        stopping.set()
        threading.Thread(target=server.shutdown, daemon=True).start()

    # PID 1 in a container ignores SIGTERM unless it installs a handler.
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    sys.stderr.write(f'receiver: serving {mode}\n')
    sys.stderr.flush()
    try:
        server.serve_forever(poll_interval=0.25)
    finally:
        server.server_close()
    return 0


if __name__ == '__main__':
    sys.exit(main())
