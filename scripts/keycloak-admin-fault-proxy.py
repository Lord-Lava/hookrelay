#!/usr/bin/env python3
"""Keycloak admin fault proxy of the dashboard's end-to-end stack (FRONTEND_PLAN step F.7, J and M.3).

Never deployed: scripts/verify-dashboard-e2e.py starts it in its per-run Compose override only, and
points the backend's Keycloak admin client (docs/AUTH_PLAN.md A.7, HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL)
at it. It forwards every request unchanged to Keycloak's HTTP listener (--upstream, with the Host
header the backend would have sent there), except one: the first answer to
GET /admin/realms/hookrelay/users/{id} whose user document has an email matching --fail-once-email
(the test users of the deletion-pending journey) becomes 503 instead. That makes A.7's live address
check of account deletion fail once, so DELETE /v1/console/me answers 202 DELETION_PENDING for that
user: the deterministic way to reach the 202 path with the real backend and Keycloak. Every later
request about that user, and every request about any other user, is forwarded, so the backend's
offboarding job can still complete the deletion (the harness sets its interval to an hour, so that
it does not run while the test inspects Keycloak).

  python3 keycloak-admin-fault-proxy.py --upstream keycloak-edge:8080 --port 8080 \\
      --fail-once-email '^e2e-[a-z]+-deletionpending-[0-9a-f]{12}@example\\.test$'

Standard library only. It logs one line per injected fault and nothing else: never a path, a
header, a token, a body or a user ID. Bodies are limited to 1 MiB each way; a larger one is 502.
"""
import argparse
import http.client
import json
import math
import re
import signal
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MAX_BODY_BYTES = 1024 * 1024
UPSTREAM_TIMEOUT_SECONDS = 10
DEFAULT_FAULT_DELAY_SECONDS = 2.8
USER_PATH = re.compile(r'^/admin/realms/hookrelay/users/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$')
# Hop-by-hop headers (RFC 9110 section 7.6.1) and the ones this proxy sets itself.
HOP_BY_HOP = {'connection', 'keep-alive', 'proxy-authenticate', 'proxy-authorization', 'proxy-connection', 'te',
              'trailer', 'transfer-encoding', 'upgrade', 'host', 'content-length'}


class FailOnce:
    """Injects Keycloak admin faults: immediate lookup 503 (--fail-once-email), or delayed lookup
    followed by a delayed DELETE 503 (--delay-lookup-fail-delete-email)."""

    def __init__(self, email_pattern, delay_lookup_fail_delete_email='', delay_seconds=DEFAULT_FAULT_DELAY_SECONDS):
        if isinstance(delay_seconds, bool) or not math.isfinite(delay_seconds) or delay_seconds < 0:
            raise ValueError(f'delay_seconds must be a finite non-negative number, got {delay_seconds!r}')
        self._pattern = re.compile(email_pattern)
        self._delay_delete_pattern = (
            re.compile(delay_lookup_fail_delete_email) if delay_lookup_fail_delete_email else None)
        self.delay_seconds = float(delay_seconds)
        self._failed = set()
        self._delayed_lookups = set()
        self._awaiting_delete = set()
        self._lock = threading.Lock()

    @staticmethod
    def _matched_user(method, path, status, body, pattern):
        if pattern is None or method != 'GET' or status != 200:
            return None
        match = USER_PATH.match(path)
        if match is None:
            return None
        try:
            document = json.loads(body)
        except ValueError:
            return None
        email = document.get('email') if isinstance(document, dict) else None
        if not isinstance(email, str) or pattern.fullmatch(email) is None:
            return None
        return match.group(1)

    def should_fail(self, method, path, status, body):
        """True once per user ID for a 200 to GET .../users/{id} whose `email` matches --fail-once-email."""
        user_id = self._matched_user(method, path, status, body, self._pattern)
        if user_id is None:
            return False
        with self._lock:
            if user_id in self._failed:
                return False
            self._failed.add(user_id)
            return True

    def should_delay_lookup(self, method, path, status, body):
        """True once per user ID for a 200 GET matching --delay-lookup-fail-delete-email; arms DELETE 503."""
        user_id = self._matched_user(method, path, status, body, self._delay_delete_pattern)
        if user_id is None:
            return False
        with self._lock:
            if user_id in self._delayed_lookups:
                return False
            self._delayed_lookups.add(user_id)
            self._awaiting_delete.add(user_id)
            return True

    def should_fail_delete(self, method, path):
        """True once for a DELETE .../users/{id} whose delayed lookup already armed a 503."""
        if method != 'DELETE':
            return False
        match = USER_PATH.match(path)
        if match is None:
            return False
        user_id = match.group(1)
        with self._lock:
            if user_id not in self._awaiting_delete:
                return False
            self._awaiting_delete.remove(user_id)
            return True


def forwarded_headers(headers, upstream):
    """The request headers to send upstream: the end-to-end ones, with Host set to the upstream."""
    kept = [(name, value) for name, value in headers.items() if name.lower() not in HOP_BY_HOP]
    return [('Host', upstream), *kept]


def make_handler(upstream, faults, timeout=UPSTREAM_TIMEOUT_SECONDS, sleep=time.sleep):
    host, _, port = upstream.rpartition(':')

    class Handler(BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.1'

        def log_message(self, *_args):
            # No access log: a path holds a user ID, and headers hold tokens.
            return

        def _reply(self, status, body=b'', headers=()):
            self.send_response(status)
            for name, value in headers:
                self.send_header(name, value)
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            if self.command != 'HEAD':
                self.wfile.write(body)

        def _forward(self):
            length = self.headers.get('Content-Length')
            if length is not None and (not length.isdigit() or int(length) > MAX_BODY_BYTES):
                self.close_connection = True
                self._reply(413, b'request body too large\n', [('Content-Type', 'text/plain'), ('Connection', 'close')])
                return
            if self.headers.get('Transfer-Encoding') is not None:
                self.close_connection = True
                self._reply(411, b'length required\n', [('Content-Type', 'text/plain'), ('Connection', 'close')])
                return
            body = self.rfile.read(int(length)) if length else b''
            if faults.should_fail_delete(self.command, self.path):
                if faults.delay_seconds > 0:
                    sleep(faults.delay_seconds)
                print('keycloak-admin-fault-proxy: answered 503 after delay to the first delete of a marked user',
                      flush=True)
                self._reply(503, b'fault injected by the end-to-end stack\n', [('Content-Type', 'text/plain')])
                return
            connection = http.client.HTTPConnection(host, int(port), timeout=timeout)
            try:
                connection.putrequest(self.command, self.path, skip_host=True, skip_accept_encoding=True)
                for name, value in forwarded_headers(self.headers, upstream):
                    connection.putheader(name, value)
                connection.putheader('Content-Length', str(len(body)))
                connection.endheaders(body)
                response = connection.getresponse()
                answer = response.read(MAX_BODY_BYTES + 1)
                if len(answer) > MAX_BODY_BYTES:
                    self._reply(502, b'upstream body too large\n', [('Content-Type', 'text/plain')])
                    return
                if faults.should_fail(self.command, self.path, response.status, answer):
                    print('keycloak-admin-fault-proxy: answered 503 to the first lookup of a marked user', flush=True)
                    self._reply(503, b'fault injected by the end-to-end stack\n', [('Content-Type', 'text/plain')])
                    return
                if faults.should_delay_lookup(self.command, self.path, response.status, answer):
                    if faults.delay_seconds > 0:
                        sleep(faults.delay_seconds)
                    print('keycloak-admin-fault-proxy: delayed lookup of a marked user', flush=True)
                headers = [(name, value) for name, value in response.getheaders() if name.lower() not in HOP_BY_HOP]
                self._reply(response.status, answer, headers)
            except (OSError, http.client.HTTPException):
                self._reply(502, b'upstream unavailable\n', [('Content-Type', 'text/plain')])
            finally:
                connection.close()

        do_GET = do_POST = do_PUT = do_DELETE = do_HEAD = _forward

    return Handler


class ProxyServer(ThreadingHTTPServer):
    """A threading server whose errors are one line with the exception's class, never a traceback."""

    daemon_threads = True

    def handle_error(self, request, client_address):
        print(f'keycloak-admin-fault-proxy: connection error {sys.exc_info()[0].__name__}', file=sys.stderr, flush=True)


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--upstream', required=True, help='host:port of Keycloak\'s HTTP listener')
    parser.add_argument('--port', type=int, default=8080)
    parser.add_argument('--bind', default='0.0.0.0')
    parser.add_argument('--fail-once-email', required=True, help='regular expression of the marked users\' emails')
    parser.add_argument('--delay-lookup-fail-delete-email', default='',
                        help='regular expression of users whose lookup is delayed and first DELETE returns 503')
    parser.add_argument('--fault-delay-seconds', type=float, default=DEFAULT_FAULT_DELAY_SECONDS,
                        help='seconds to delay each step of --delay-lookup-fail-delete-email')
    args = parser.parse_args(argv)
    if re.fullmatch(r'[A-Za-z0-9.-]+:[0-9]{1,5}', args.upstream) is None:
        parser.error('--upstream must be host:port')
    if not math.isfinite(args.fault_delay_seconds) or args.fault_delay_seconds < 0:
        parser.error('--fault-delay-seconds must be a finite non-negative number')
    re.compile(args.fail_once_email)
    if args.delay_lookup_fail_delete_email:
        re.compile(args.delay_lookup_fail_delete_email)
    return args


def main(argv=None):
    args = parse_args(argv)
    faults = FailOnce(args.fail_once_email, args.delay_lookup_fail_delete_email, args.fault_delay_seconds)
    server = ProxyServer((args.bind, args.port), make_handler(args.upstream, faults))
    signal.signal(signal.SIGTERM, lambda *_: threading.Thread(target=server.shutdown, daemon=True).start())
    print(f'keycloak-admin-fault-proxy: listening on {args.port}', flush=True)
    server.serve_forever()
    return 0


if __name__ == '__main__':
    sys.exit(main())
