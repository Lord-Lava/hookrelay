#!/usr/bin/env python3
"""A fake of Resend's send API for the disposable stacks (docs/EMAIL_PLAN.md Section 18, E3).

scripts/verify-compose-prod.py --live and scripts/verify-dashboard-e2e.py run it as the network
alias api.resend.com on an internal network of the run, over HTTPS with a leaf certificate of the
run's ephemeral CA, which the backend trusts through the JVM's standard trust-store properties. The
backend's Resend adapter therefore runs unchanged against its production base URL
(https://api.resend.com, guard rule CFG-20); nothing reaches the real provider.

Semantics (Resend's documented behaviour, as backend/src/test/.../FakeResendServer.java):

- POST /emails with "Authorization: Bearer <key>" (the key file of --api-key-file, compared in
  constant time) and a User-Agent; a missing or wrong key answers 401, a missing User-Agent 403.
- The first request of an Idempotency-Key is delivered: one mailbox file and 200 {"id": ...}. A
  repeat with the same body answers the same ID without a new file; one with another body answers
  409 invalid_idempotent_request.
- Every other method or path answers 404 or 405; a body above 1 MiB answers 413.

The mailbox is a directory of one JSON file per delivered message, <id>.json, written atomically
(a temporary file renamed into place), with id, idempotencyKey, receivedAt, from, to, subject,
text and html. The end-to-end journeys read the invitation links from it. Bodies carry invitation
tokens, so this process never logs a body, a header value or an address: only the method, the
path and the status.
"""

import argparse
import hashlib
import hmac
import http.server
import json
import os
import signal
import ssl
import sys
import threading
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path

MAX_BODY_BYTES = 1024 * 1024


class Mailbox:
    """The delivered messages: idempotency state in memory, one file per message on disk."""

    def __init__(self, directory):
        self.directory = Path(directory)
        self.lock = threading.Lock()
        self.by_key = {}

    def deliver(self, key, body):
        """(status, response) for a well-formed request body of `key` (None without a key)."""
        digest = hashlib.sha256(body).hexdigest()
        with self.lock:
            if key is not None and key in self.by_key:
                known_digest, known_id = self.by_key[key]
                if known_digest != digest:
                    return 409, {'statusCode': 409, 'name': 'invalid_idempotent_request',
                                 'message': 'The same idempotency key was used with a different payload.'}
                return 200, {'id': known_id}
            message_id = str(uuid.uuid4())
            if key is not None:
                self.by_key[key] = (digest, message_id)
        payload = json.loads(body)
        record = {'id': message_id, 'idempotencyKey': key,
                  'receivedAt': datetime.now(timezone.utc).isoformat(timespec='milliseconds'),
                  'from': payload.get('from'), 'to': payload.get('to'), 'subject': payload.get('subject'),
                  'text': payload.get('text'), 'html': payload.get('html')}
        temporary = self.directory / f'.{message_id}.tmp'
        temporary.write_text(json.dumps(record), encoding='utf-8')
        temporary.chmod(0o644)
        os.replace(temporary, self.directory / f'{message_id}.json')
        return 200, {'id': message_id}


def handler_class(api_key, mailbox):
    expected = f'Bearer {api_key}'.encode()

    class Handler(http.server.BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.1'
        server_version = 'fake-resend'
        sys_version = ''

        def log_message(self, format, *args):  # noqa: A002 - the base class's name
            pass

        def answer(self, status, body):
            data = json.dumps(body).encode()
            self.send_response(status)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            print(f'{self.command} {self.path.split("?", 1)[0][:64]} {status}', flush=True)

        def error(self, status, name, message):
            self.answer(status, {'statusCode': status, 'name': name, 'message': message})

        def do_GET(self):  # noqa: N802 - http.server's name
            self.error(404, 'not_found', 'Not found')

        def do_POST(self):  # noqa: N802 - http.server's name
            if self.path != '/emails':
                self.error(404, 'not_found', 'Not found')
                return
            length = self.headers.get('Content-Length')
            if length is None or not length.isdigit():
                self.error(411, 'missing_required_field', 'Content-Length is required')
                return
            if int(length) > MAX_BODY_BYTES:
                self.close_connection = True
                self.error(413, 'payload_too_large', 'The body is too large')
                return
            body = self.rfile.read(int(length))
            authorization = (self.headers.get('Authorization') or '').encode()
            if not hmac.compare_digest(authorization, expected):
                self.error(401, 'missing_api_key' if not authorization else 'invalid_api_key', 'API key is invalid')
                return
            if not self.headers.get('User-Agent'):
                self.error(403, 'missing_user_agent', 'A User-Agent header is required')
                return
            try:
                payload = json.loads(body)
            except ValueError:
                self.error(422, 'validation_error', 'The body is not JSON')
                return
            if not isinstance(payload, dict) or not all(payload.get(field) for field in ('from', 'to', 'subject')):
                self.error(422, 'validation_error', 'from, to and subject are required')
                return
            status, response = mailbox.deliver(self.headers.get('Idempotency-Key'), body)
            self.answer(status, response)

        def do_PUT(self):  # noqa: N802 - http.server's name
            self.error(405, 'method_not_allowed', 'Method not allowed')

        do_DELETE = do_PATCH = do_PUT  # noqa: N815 - http.server's names

    return Handler


class TlsServer(http.server.ThreadingHTTPServer):
    """TLS per connection, in the connection's thread: a client that stalls its handshake never
    blocks the accept loop."""

    daemon_threads = True

    def __init__(self, address, handler, context):
        super().__init__(address, handler)
        self.context = context

    def finish_request(self, request, client_address):
        request.settimeout(30)
        with self.context.wrap_socket(request, server_side=True) as tls:
            super().finish_request(tls, client_address)

    def handle_error(self, request, client_address):
        print(f'connection error: {sys.exc_info()[0].__name__}', flush=True)


def stop_on_signals(server):
    """Shuts server down on SIGTERM or SIGINT (from the main thread). PID 1 in a container ignores
    SIGTERM unless it installs a handler: without this, docker compose down waited its whole
    --timeout (30 s in the stacks) for this container and then killed it."""
    def stop(signum, frame):
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--cert', required=True, help='the leaf certificate for api.resend.com (PEM)')
    parser.add_argument('--key', required=True, help='its private key (PEM)')
    parser.add_argument('--api-key-file', required=True, help='the file holding the accepted API key')
    parser.add_argument('--mailbox', required=True, help='the directory of the delivered messages')
    parser.add_argument('--port', type=int, default=443)
    args = parser.parse_args(argv)
    api_key = Path(args.api_key_file).read_text(encoding='utf-8').strip()
    if not api_key:
        print('the API key file is empty', file=sys.stderr, flush=True)
        return 2
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(args.cert, args.key)
    server = TlsServer(('0.0.0.0', args.port), handler_class(api_key, Mailbox(args.mailbox)), context)
    stop_on_signals(server)
    print(f'fake Resend listening on {args.port} at {time.strftime("%H:%M:%S")}', flush=True)
    try:
        server.serve_forever()
    finally:
        server.server_close()
    return 0


if __name__ == '__main__':
    sys.exit(main())
