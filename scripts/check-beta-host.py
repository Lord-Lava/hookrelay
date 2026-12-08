#!/usr/bin/env python3
"""Probe the beta API once and say whether its host is serving, off, or locked (paging until Prometheus).

Maintainer decision 5 of remediation step R8.4b (2026-12-08): until Prometheus and Alertmanager run
for the beta, the scheduled workflow .github/workflows/beta-host-check.yml runs this script every 15
minutes, and a failed run is the page (GitHub's failed-workflow notification). docs/observability.md,
"Host lock state", describes what it can and cannot see.

It sends one GET https://<host>/v1/endpoints without any credential (no API key, no cookie), with
the system's trust store, certificate and hostname verification, no proxy and no redirect, under a
connect timeout per address and a total deadline, and classifies the outcome:

  HTTP 401                                 healthy: Caddy and the backend answer       exit 0
  connection refused, connect timeout,     read as "VM off (expected under the nightly
  no route to the address                  auto-shutdown)"; a notice                   exit 0
  HTTP 502, 503 or 504                     the host is locked or the backend is down:
                                           docs/runbooks/host-unlock.md                exit 1
  any other status, a TLS failure, a DNS   an error. A DNS failure is never "off": the
  failure, a connection that never         static address keeps the A record valid
  answers, any other error                 while the VM is deallocated                 exit 1

The host comes from --host or the BETA_API_HOST environment variable (the workflow passes the
repository variable of that name). When neither is set the script probes nothing and exits 0 with a
notice, so a fork or an unconfigured repository never sends a request. A value that is not a plain
DNS name (a scheme, path, port, credentials or an IP address) is refused with exit status 2.
Inside GitHub Actions (GITHUB_ACTIONS=true) notices and errors are workflow annotations.
Standard library only.
"""
import argparse
import errno
import http.client
import os
import re
import socket
import ssl
import sys
import threading
import time
from dataclasses import dataclass

PATH = '/v1/endpoints'
RUNBOOK = 'docs/runbooks/host-unlock.md'
TITLE = 'Beta host check'
USER_AGENT = 'hookrelay-beta-host-check/1'

DNS_FAILURE = 'dns-failure'
REFUSED = 'connection-refused'
CONNECT_TIMEOUT = 'connect-timeout'
NO_ROUTE = 'no-route'
CONNECT_ERROR = 'connect-error'
TLS_FAILURE = 'tls-failure'
RESPONSE_TIMEOUT = 'response-timeout'
PROTOCOL_ERROR = 'protocol-error'

VM_OFF_FAILURES = frozenset({REFUSED, CONNECT_TIMEOUT, NO_ROUTE})
GATEWAY_STATUSES = frozenset({502, 503, 504})
NO_ROUTE_ERRNOS = frozenset({errno.EHOSTUNREACH, errno.ENETUNREACH})
# When every address fails, the most telling failure is reported: an unexplained error before a
# refusal, a refusal (something answered) before a timeout, a timeout before an unroutable address
# (an IPv6 address on a runner without IPv6).
CONNECT_FAILURE_PRECEDENCE = (CONNECT_ERROR, REFUSED, CONNECT_TIMEOUT, NO_ROUTE)

LABEL = re.compile(r'^(?!-)[a-z0-9-]{1,63}(?<!-)$')


@dataclass(frozen=True)
class Observation:
    """What one probe saw: an HTTP status, or the kind of failure that prevented one."""
    status: int | None = None
    failure: str | None = None
    detail: str = ''


@dataclass(frozen=True)
class Verdict:
    exit_code: int
    level: str  # 'ok', 'notice' or 'error'
    message: str


def classify(host, observation):
    """Maps one observation to the verdict of the decision table in the module docstring."""
    url = f'https://{host}{PATH}'
    status, failure, detail = observation.status, observation.failure, observation.detail
    if status == 401:
        return Verdict(0, 'ok', f'{url} answered HTTP 401: the host is unlocked and the backend serves')
    if status in GATEWAY_STATUSES:
        return Verdict(1, 'error',
                       f'{url} answered HTTP {status}: the beta host is locked (it booted and nobody ran '
                       f'the unlock) or its backend is down; follow {RUNBOOK}')
    if status is not None:
        return Verdict(1, 'error', f'{url} answered HTTP {status}, expected 401 (the API without credentials)')
    if failure in VM_OFF_FAILURES:
        return Verdict(0, 'notice',
                       f'no connection to {host}:443 ({failure}: {detail}): VM off (expected under the '
                       'nightly auto-shutdown); a running VM whose Caddy is down looks the same')
    if failure == DNS_FAILURE:
        return Verdict(1, 'error',
                       f'{host} does not resolve ({detail}): the static address keeps the name valid '
                       'while the VM is off, so this is a DNS problem, not a stopped VM')
    if failure == TLS_FAILURE:
        return Verdict(1, 'error', f'TLS with {host}:443 failed ({detail}): certificate, name or protocol')
    if failure == RESPONSE_TIMEOUT:
        return Verdict(1, 'error', f'{host}:443 accepted the connection but did not answer in time ({detail})')
    if failure == PROTOCOL_ERROR:
        return Verdict(1, 'error', f'{host}:443 did not send a valid HTTP response ({detail})')
    return Verdict(1, 'error', f'probing {url} failed ({failure}: {detail})')


def tls_context():
    """The system trust store with certificate and hostname verification, TLS 1.2 or later."""
    context = ssl.create_default_context()
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    return context


def tls_wrap(sock, host):
    return tls_context().wrap_socket(sock, server_hostname=host)


def tcp_connect(family, address, timeout):
    sock = socket.socket(family, socket.SOCK_STREAM)
    try:
        sock.settimeout(timeout)
        sock.connect(address)
        return sock
    except BaseException:
        sock.close()
        raise


def connect_failure(error):
    if isinstance(error, ConnectionRefusedError):
        return REFUSED
    if isinstance(error, TimeoutError):
        return CONNECT_TIMEOUT
    if isinstance(error, OSError) and error.errno in NO_ROUTE_ERRNOS:
        return NO_ROUTE
    return CONNECT_ERROR


def describe(error):
    text = getattr(error, 'verify_message', None) or getattr(error, 'reason', None) or str(error)
    return f'{type(error).__name__}: {text}' if text else type(error).__name__


def resolve_bounded(resolve, host, port, timeout):
    """Runs the resolver in a daemon thread and waits at most timeout seconds: getaddrinfo has no
    timeout of its own. Raises TimeoutError when the resolver has not answered in time."""
    outcome = {}

    def run():
        try:
            outcome['addresses'] = resolve(host, port, type=socket.SOCK_STREAM)
        except BaseException as error:  # handed to the caller's thread, which re-raises it
            outcome['error'] = error

    resolver = threading.Thread(target=run, daemon=True)
    resolver.start()
    resolver.join(max(0.0, timeout))
    if resolver.is_alive():
        raise TimeoutError('no DNS answer before the deadline')
    if 'error' in outcome:
        raise outcome['error']
    return outcome['addresses']


def probe(host, *, port=443, connect_timeout=5.0, total_timeout=15.0, resolve=socket.getaddrinfo,
          connect=tcp_connect, wrap=tls_wrap, resolve_within=resolve_bounded):
    """Sends GET https://<host>/v1/endpoints once and returns what it saw; never raises for a
    network outcome. resolve, connect, wrap and resolve_within are the seams of the unit tests."""
    deadline = time.monotonic() + total_timeout
    try:
        addresses = resolve_within(resolve, host, port, total_timeout)
    except (socket.gaierror, UnicodeError, TimeoutError) as error:
        return Observation(failure=DNS_FAILURE, detail=describe(error))
    if not addresses:
        return Observation(failure=DNS_FAILURE, detail='no address')

    failures = []
    sock = None
    for family, _, _, _, address in addresses:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            if not failures:
                # Resolution used the whole deadline: nothing was tried, so this is not a VM that is off.
                return Observation(failure=DNS_FAILURE, detail='name resolution used the whole deadline')
            failures.append((CONNECT_TIMEOUT, 'total deadline reached'))
            break
        try:
            sock = connect(family, address, min(connect_timeout, remaining))
            break
        except OSError as error:
            failures.append((connect_failure(error), describe(error)))
    if sock is None:
        failure = min(failures, key=lambda item: CONNECT_FAILURE_PRECEDENCE.index(item[0]))
        return Observation(failure=failure[0], detail='; '.join(detail for _, detail in failures))
    return exchange(host, port, sock, deadline, wrap)


def exchange(host, port, sock, deadline, wrap):
    """TLS and the HTTP request on a connected socket, bounded by the deadline: a timer shuts the
    socket down when it passes, so a server that answers byte by byte cannot hold the probe."""
    expired = threading.Event()
    current = {'sock': sock}

    def expire():
        expired.set()
        try:
            current['sock'].shutdown(socket.SHUT_RDWR)
        except (OSError, ValueError):
            pass

    timer = threading.Timer(max(0.0, deadline - time.monotonic()), expire)
    timer.daemon = True
    timer.start()
    connection = None
    try:
        sock.settimeout(max(0.001, deadline - time.monotonic()))
        try:
            tls = wrap(sock, host)
        except ssl.SSLError as error:
            if expired.is_set():
                return Observation(failure=RESPONSE_TIMEOUT, detail='TLS handshake past the deadline')
            return Observation(failure=TLS_FAILURE, detail=describe(error))
        current['sock'] = tls
        connection = http.client.HTTPSConnection(host, port)
        connection.sock = tls
        connection.putrequest('GET', PATH, skip_accept_encoding=True)
        connection.putheader('User-Agent', USER_AGENT)
        connection.putheader('Accept', 'application/problem+json, application/json')
        connection.putheader('Connection', 'close')
        connection.endheaders()
        response = connection.getresponse()
        if expired.is_set():
            # The deadline shut the socket down while the headers were being read; http.client takes
            # that end of stream for the end of the headers, so the status is not a complete answer.
            return Observation(failure=RESPONSE_TIMEOUT, detail='the answer was incomplete at the deadline')
        return Observation(status=response.status)
    except TimeoutError as error:
        return Observation(failure=RESPONSE_TIMEOUT, detail=describe(error))
    except (http.client.HTTPException, OSError, ValueError) as error:
        if expired.is_set():
            return Observation(failure=RESPONSE_TIMEOUT, detail='no complete answer before the deadline')
        return Observation(failure=PROTOCOL_ERROR, detail=describe(error))
    finally:
        timer.cancel()
        if connection is not None:
            connection.close()
        current['sock'].close()


def normalize_host(value):
    """Returns the lower-case DNS name, or None when the value is not a plain DNS name."""
    host = value.strip().lower().removesuffix('.')
    labels = host.split('.')
    if len(host) > 253 or len(labels) < 2 or labels[-1].isdigit():
        return None
    if not all(LABEL.match(label) for label in labels):
        return None
    return host


def annotation(level, message, *, in_actions):
    if not in_actions or level == 'ok':
        return f'{level}: {message}'
    escaped = message.replace('%', '%25').replace('\r', '%0D').replace('\n', '%0A')
    return f'::{level} title={TITLE}::{escaped}'


def main(argv=None, environ=None, prober=probe):
    environ = os.environ if environ is None else environ
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--host', help='the API host name (default: $BETA_API_HOST)')
    parser.add_argument('--connect-timeout', type=float, default=5.0, help='seconds per address (default 5)')
    parser.add_argument('--timeout', type=float, default=15.0, help='total seconds (default 15)')
    args = parser.parse_args(argv)
    in_actions = environ.get('GITHUB_ACTIONS') == 'true'

    value = args.host if args.host is not None else environ.get('BETA_API_HOST', '')
    if not value.strip():
        print(annotation('notice', 'BETA_API_HOST is not set: nothing probed (set the repository variable '
                                   'to the beta API host, see deploy/azure/README.md)', in_actions=in_actions))
        return 0
    host = normalize_host(value)
    if host is None:
        print(annotation('error', 'BETA_API_HOST is not a plain DNS name (no scheme, path, port or IP '
                                  'address): nothing probed', in_actions=in_actions))
        return 2

    verdict = classify(host, prober(host, connect_timeout=args.connect_timeout, total_timeout=args.timeout))
    print(annotation(verdict.level, verdict.message, in_actions=in_actions))
    return verdict.exit_code


if __name__ == '__main__':
    sys.exit(main())
