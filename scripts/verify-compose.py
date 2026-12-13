#!/usr/bin/env python3
"""Build-artifact smoke test in disposable Compose services; optional end-to-end and Newman runs.

Never connects to the developer's normal Compose project or database volumes. Every run creates a
uniquely named Compose project and always removes it with its volumes, and the temporary directory
with every credential, key and certificate, in a finally block.

Modes:
  (default)   image contract (non-root user, revision label, HEALTHCHECK on the management port
              only; --expect-revision pins the label) and container health under a read-only root
              filesystem without capabilities, then readiness, auth, signing, tenant isolation,
              ingestion, private management port, Prometheus scrape and plain-text logs of the
              packaged image.
  --fanout    reviewed fan-out enabled; proves accepted event -> outbox -> RabbitMQ -> committed
              PENDING delivery (no dispatcher).
  --e2e       remediation step R7.3 (audit H-11, Phase 3 Step 10). Implies --fanout and enables the
              dispatcher. A separate receiver container (scripts/smoke-receiver.py) serves HTTPS on
              443 at receiver.smoke.test; the backend reaches it through its production SSRF and
              TLS rules unchanged:
                - the Compose network uses a globally routable IPv4 block, shadowed only inside
                  this disposable bridge, so the address policy accepts the receiver's address at
                  registration and at connection time. Each run picks a /24 of 11.111.0.0/16 that
                  no Docker network on the host overlaps (an earlier or concurrent run's network
                  does not block it); --smoke-subnet sets the block and is refused when it
                  overlaps an existing Docker network;
                - an ephemeral CA (EC P-256, 1 day) signs a leaf for receiver.smoke.test only and
                  is trusted through the JVM's standard javax.net.ssl.trustStore properties
                  (JAVA_TOOL_OPTIONS of the backend service). No application property is set or
                  relaxed. wrong.smoke.test resolves to the same receiver but is not in the
                  certificate, so hostname verification must dead-letter it as TLS_FAILURE.
              Delivery outcomes are read through the public read API (GET /v1/events/{id}/
              deliveries, /v1/deliveries/{id}, /attempts, /cycles) and replay. Signatures are
              verified here, independently of the receiver and of the backend's signer.
  --newman-image REF / --newman BIN
              run the smoke, the comprehensive and the read-only Postman collection with Newman:
              REF is a container image attached to the Compose network (CI builds
              postman/newman/Dockerfile); BIN is a locally installed Newman executable. JUnit XML
              goes to backend/build/reports/newman/. First the run guard is proven: the smoke
              collection with environment_kind=beta must fail without sending a request or changing
              a row. The mutating collections read delivery rows, so either option implies
              --fanout; the dispatcher stays off unless --e2e is given.

Each runtime assertion prints one [PASS] or [FAIL] line; the first failure stops the run and the
remaining assertions are reported as NOT VERIFIED. Polling is bounded by monotonic deadlines with a
250 ms interval: no probe starts after its deadline, and each probe bounds its HTTP and docker
calls by the remaining budget (at least 1 s); nothing sleeps unconditionally. Secrets are held in memory, in mode-0600 files of
the temporary directory or in the disposable containers' environment, and are never printed.
"""
import argparse
import base64
import binascii
import hashlib
import hmac
import ipaddress
import json
import os
import random
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import uuid
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEFINITIONS = ROOT / 'config' / 'rabbitmq' / 'definitions.json'
RECEIVER_SCRIPT = ROOT / 'scripts' / 'smoke-receiver.py'
NEWMAN_REPORTS = ROOT / 'backend' / 'build' / 'reports' / 'newman'

# The receiver runs the standard library only; the image is pinned by tag and index digest
# (docs/stack-versions.md, docs/dependency-review.md; scripts/check-stack-versions.py).
RECEIVER_IMAGE = 'python:3.13.18-alpine@sha256:758d04216452bb905dc25d2c34792b88c111eb4306b754a4cabb655293fca8a5'
# Each --e2e run takes a free /24 of this globally routable block (see smoke_network).
SMOKE_SUBNET_POOL = '11.111.0.0/16'
SMOKE_SUBNET_PREFIX = 24
RECEIVER_HOST = 'receiver.smoke.test'
WRONG_HOST = 'wrong.smoke.test'
RECEIVER_HOST_OFFSET = 10
SIGNATURE_TOLERANCE_SECONDS = 300
POLL_INTERVAL_SECONDS = 0.25
HTTP_TIMEOUT_SECONDS = 10
MIN_CALL_TIMEOUT_SECONDS = 1
DELIVERY_DEADLINE_SECONDS = 60
# The flaky delivery must be DELIVERED within 45 s of acceptance, measured on the server's
# timestamps (event createdAt to delivery terminalAt); observing that result has its own polling
# deadline, so a slow earlier assertion cannot fail this one.
RETRY_DEADLINE_SECONDS = 45
E2E_EVENT_TYPE = 'smoke.e2e'
TERMINAL = ('DELIVERED', 'DEAD_LETTERED', 'CANCELLED')
NEWMAN_COLLECTIONS = (('newman-smoke', 'HookRelay%20Smoke%20Tests'), ('newman-api', 'HookRelay%20API'),
                      ('newman-readonly', 'HookRelay%20Read-only%20Smoke'))
# The run guard of the mutating collections (postman/README.md): with a beta environment the smoke
# collection must stop before its first request. Rows that only API calls create show any leak.
GUARD_COLLECTION = 'HookRelay%20Smoke%20Tests'
GUARD_ENVIRONMENT_KIND = 'beta'
GUARD_STATE_QUERY = ('SELECT (SELECT count(*) FROM endpoints), (SELECT count(*) FROM endpoint_subscriptions),'
                     ' (SELECT count(*) FROM events);')
# The comprehensive collection's capacity test creates and deletes 1,000 endpoints in a few
# seconds (about 2,000 requests). The disposable stack raises the project request quota through
# its documented deployment variable so that test does not meet the 1,000-per-60-s default;
# the quota itself is proven by the backend's HTTP tests (HttpSecurityIntegrationTest and
# ApiStatusContractIntegrationTest, 429 on every operation).
SMOKE_REQUESTS_PER_WINDOW = '100000'
# The packaged image's contract (remediation step R8.2, docs/release-process.md): it runs as the
# non-root user, carries the build commit as an OCI label and declares a HEALTHCHECK that probes the
# private management listener only, never the public API listener (guarantee G15).
IMAGE_USER = '10001:app'
REVISION_LABEL = 'org.opencontainers.image.revision'
MANAGEMENT_PROBE_TARGET = '127.0.0.1/9090'
PUBLIC_PORT = '8080'
ASSERTIONS = ('image-contract', 'container-healthy',
              'e2e-delivered', 'e2e-signature', 'e2e-attempt', 'e2e-dead-letter', 'e2e-replay',
              'e2e-replay-idempotent', 'e2e-retry', 'e2e-tls-mismatch',
              'ssrf-private-registration-400', 'management-not-exposed', 'newman-guard',
              'newman-smoke', 'newman-api', 'newman-readonly')


class SmokeFailure(Exception):
    """An assertion failed; its [FAIL] line has been printed."""


class Report:
    """Prints one [PASS]/[FAIL] line per named assertion; the first failure stops the run."""

    def __init__(self, names, out=sys.stdout):
        self.pending = list(names)
        self.out = out

    def check(self, name, condition, detail):
        if name in self.pending:
            self.pending.remove(name)
        print(f'[{"PASS" if condition else "FAIL"}] {name}: {detail}', file=self.out, flush=True)
        if not condition:
            raise SmokeFailure(name)

    def not_verified(self):
        for name in self.pending:
            print(f'[NOT VERIFIED] {name}', file=self.out, flush=True)


# ==================== PURE HELPERS (unit-tested in scripts/test_verify_compose.py) ====================

def yaml_str(value):
    """Renders a Compose model. JSON is a subset of YAML 1.2, so the text means exactly what
    json.loads reads back; Compose parses it as YAML."""
    return json.dumps(value, indent=2, sort_keys=False) + '\n'


def decode_secret(secret):
    """Returns the HMAC key of a whsec_ secret: standard base64, or the legacy URL-safe alphabet
    when the material contains - or _ (ADR-015, decision D-09); mixed alphabets are refused."""
    if not secret.startswith('whsec_'):
        raise ValueError('signing secret must start with whsec_')
    material = secret[len('whsec_'):]
    url_safe = '-' in material or '_' in material
    if url_safe and ('+' in material or '/' in material):
        raise ValueError('signing secret mixes base64 alphabets')
    padded = material + '=' * (-len(material) % 4)
    try:
        key = base64.b64decode(padded, altchars=b'-_' if url_safe else None, validate=True)
    except binascii.Error as error:
        raise ValueError('signing secret is not base64') from error
    if len(key) != 32:
        raise ValueError('signing key must decode to 32 bytes')
    return key


def webhook_signature(key, webhook_id, timestamp, body):
    """The v1 signature value: standard base64 of HMAC-SHA256(key, id.timestamp.body)."""
    signed = webhook_id.encode() + b'.' + timestamp.encode() + b'.' + body
    return base64.b64encode(hmac.new(key, signed, hashlib.sha256).digest()).decode('ascii')


def verify_webhook_signature(secret, headers, body, now=None,
                             tolerance=SIGNATURE_TOLERANCE_SECONDS):
    """Receiver-side verification as docs/receiving-webhooks.md sections 4 to 6 specify. headers
    are lower-case; body is the raw bytes. Returns True only for a fresh, matching v1 item."""
    webhook_id = headers.get('webhook-id', '')
    timestamp = headers.get('webhook-timestamp', '')
    if not webhook_id or not timestamp.isdigit():
        return False
    current = time.time() if now is None else now
    if abs(current - int(timestamp)) > tolerance:
        return False
    expected = webhook_signature(decode_secret(secret), webhook_id, timestamp, body)
    return any(item.startswith('v1,') and hmac.compare_digest(item[3:], expected)
               for item in headers.get('webhook-signature', '').split(' '))


def poll_until(probe, timeout, interval=POLL_INTERVAL_SECONDS, clock=time.monotonic,
               sleep=time.sleep):
    """Calls probe(remaining) until it returns a truthy value; returns that value, or the last
    falsy one once timeout seconds have passed. The first probe always runs; no later probe starts
    at or after the deadline. remaining is the budget left in seconds, which the probe passes to
    its blocking calls (call_timeout). Sleeps only between probes, never past the deadline."""
    deadline = clock() + timeout
    result = probe(max(0.0, deadline - clock()))
    while not result:
        remaining = deadline - clock()
        if remaining <= 0:
            return result
        sleep(min(interval, remaining))
        remaining = deadline - clock()
        if remaining <= 0:
            return result
        result = probe(remaining)
    return result


def call_timeout(remaining):
    """The timeout of one blocking call made by a probe with remaining seconds of budget."""
    return min(HTTP_TIMEOUT_SECONDS, max(MIN_CALL_TIMEOUT_SECONDS, remaining))


def parse_instant(text):
    """An ISO-8601 instant of the API (UTC, 'Z' or an offset, up to nanoseconds) as an aware
    datetime; digits beyond microseconds are dropped."""
    date_time, dot, rest = text.partition('.')
    if dot:
        digits = len(rest) - len(rest.lstrip('0123456789'))
        if not 1 <= digits <= 9:
            raise ValueError(f'not an ISO-8601 instant: {text!r}')
        text = f'{date_time}.{rest[:min(digits, 6)]}{rest[digits:]}'
    value = datetime.fromisoformat(text.replace('Z', '+00:00'))
    if value.tzinfo is None:
        raise ValueError(f'instant without offset: {text!r}')
    return value


def parse_args(argv=None):
    """Command-line options with their implications: --e2e and either Newman option imply
    --fanout (the mutating collections wait for delivery rows); only --e2e enables the dispatcher."""
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--image', default='hookrelay-review:local')
    parser.add_argument('--expect-revision',
                        help='Commit the image\'s org.opencontainers.image.revision label must equal '
                             '(default: any non-empty value)')
    parser.add_argument('--fanout', action='store_true',
                        help='Enable reviewed fan-out in this disposable deployment and verify durable delivery creation')
    parser.add_argument('--e2e', action='store_true',
                        help='Also enable the dispatcher and prove delivery to a TLS receiver container (implies --fanout)')
    parser.add_argument('--smoke-subnet',
                        help='Globally routable IPv4 block of /25 or larger for the disposable --e2e network '
                             f'(default: a free /{SMOKE_SUBNET_PREFIX} of {SMOKE_SUBNET_POOL})')
    newman = parser.add_mutually_exclusive_group()
    newman.add_argument('--newman', help='Path to an externally installed Newman binary (implies --fanout)')
    newman.add_argument('--newman-image', help='Newman container image run on the Compose network (implies --fanout)')
    args = parser.parse_args(argv)
    if args.e2e or args.newman or args.newman_image:
        args.fanout = True
    return args


def smoke_network(subnet):
    """The IPAM block, the receiver's fixed address and the dynamic range of the other services.
    The block must be globally routable unicast: the backend's SSRF policy rejects private,
    reserved and multicast ranges, which is exactly what this smoke must not relax. (Python's
    is_global is true for most of 224.0.0.0/4, so multicast is refused explicitly.)"""
    network = ipaddress.ip_network(subnet, strict=True)
    if (network.version != 4 or not network.is_global or network.is_multicast
            or network.prefixlen > 25):
        raise ValueError('--smoke-subnet must be a globally routable unicast IPv4 block of /25 or larger')
    lower, upper = network.subnets(prefixlen_diff=1)
    receiver = network.network_address + RECEIVER_HOST_OFFSET
    assert receiver in lower and receiver.is_global and not receiver.is_multicast
    return str(network), str(receiver), str(upper)


def choose_smoke_subnet(requested, existing, rng=None):
    """The block of this run's --e2e network. existing maps each Docker network's name to its IPv4
    subnets. A requested block is validated and refused when it overlaps one of them; otherwise a
    random /24 of SMOKE_SUBNET_POOL that overlaps none is taken, so an active run or a network left
    by a killed run does not block the next one."""
    taken = [(name, subnet) for name, subnets in existing.items() for subnet in subnets]
    if requested is not None:
        smoke_network(requested)
        network = ipaddress.ip_network(requested)
        clash = next(((name, subnet) for name, subnet in taken if network.overlaps(subnet)), None)
        if clash:
            raise ValueError(f'--smoke-subnet {network} overlaps Docker network {clash[0]} ({clash[1]}); '
                             'choose another block or remove that network')
        return str(network)
    candidates = list(ipaddress.ip_network(SMOKE_SUBNET_POOL).subnets(new_prefix=SMOKE_SUBNET_PREFIX))
    (rng or random.SystemRandom()).shuffle(candidates)
    free = next((c for c in candidates if not any(c.overlaps(subnet) for _, subnet in taken)), None)
    if free is None:
        raise ValueError(f'every /{SMOKE_SUBNET_PREFIX} of {SMOKE_SUBNET_POOL} overlaps a Docker network; '
                         'remove stale hookrelay-verify-* networks or pass --smoke-subnet')
    return str(free)


def build_compose(image, password, environment, e2e=None):
    """The disposable Compose model. e2e, when given, holds receiver/TLS settings:
    subnet, receiver_address, ip_range, user, receiver_script, cert, key, log_dir, truststore."""
    backend_environment = dict(environment)
    services = {
        'postgres': {
            'image': 'postgres:18.7-alpine',
            'environment': {'POSTGRES_DB': 'hookrelay', 'POSTGRES_USER': 'hookrelay',
                            'POSTGRES_PASSWORD': password},
            # TCP, as docker-compose.yml: the temporary initialisation server answers only on the socket.
            'healthcheck': {'test': ['CMD', 'psql', '--no-psqlrc', '--no-password', '--quiet', '--host=127.0.0.1',
                                     '--port=5432', '--username=hookrelay', '--dbname=hookrelay',
                                     '--tuples-only', '--command=SELECT 1'],
                            'interval': '2s', 'timeout': '3s', 'retries': 30}},
        'rabbitmq': {
            'image': 'rabbitmq:4.4.1-management',
            'environment': {'RABBITMQ_DEFAULT_USER': 'hookrelay', 'RABBITMQ_DEFAULT_PASS': password},
            'healthcheck': {'test': ['CMD', 'rabbitmq-diagnostics', '-q', 'ping'],
                            'interval': '5s', 'timeout': '5s', 'retries': 30}},
        'backend': {
            'image': image,
            # The verifier publishes the API and the management port on ephemeral loopback ports
            # for itself only; docker-compose.yml never publishes 9090 (ADR-022).
            'ports': ['127.0.0.1::8080', '127.0.0.1::9090'],
            'environment': backend_environment,
            # The runtime shape of a deployment (R8.2/R8.3): read-only root filesystem with a
            # private /tmp (Tomcat's work directory, JVM performance data), no capabilities, no
            # privilege escalation. The image's HEALTHCHECK must pass under it.
            'read_only': True,
            'tmpfs': ['/tmp:rw,nosuid,nodev,noexec,size=64m'],
            'cap_drop': ['ALL'],
            'security_opt': ['no-new-privileges:true'],
            'depends_on': {'postgres': {'condition': 'service_healthy'},
                           'rabbitmq': {'condition': 'service_healthy'}}},
    }
    compose = {'services': services}
    if e2e is None:
        return compose
    # Trust the ephemeral CA through the JVM's standard trust-store properties. The trust store
    # holds only the public CA certificate and has no password, so the JVM's "Picked up
    # JAVA_TOOL_OPTIONS" line carries nothing secret.
    backend_environment['JAVA_TOOL_OPTIONS'] = (
        '-Djavax.net.ssl.trustStore=/run/smoke/truststore.p12 -Djavax.net.ssl.trustStoreType=PKCS12')
    services['backend']['volumes'] = [f'{e2e["truststore"]}:/run/smoke/truststore.p12:ro']
    services['backend']['depends_on']['receiver'] = {'condition': 'service_healthy'}
    services['receiver'] = {
        'image': RECEIVER_IMAGE,
        # Non-root (the invoking user's uid, so it can write the bind-mounted log directory);
        # binding 443 is allowed by the namespaced sysctl below, no capability is needed.
        'user': e2e['user'],
        'command': ['python3', '/opt/receiver/smoke-receiver.py',
                    '--cert', '/run/smoke/receiver.crt', '--key', '/run/smoke/receiver.key',
                    '--log-dir', '/var/log/receiver'],
        'volumes': [f'{e2e["receiver_script"]}:/opt/receiver/smoke-receiver.py:ro',
                    f'{e2e["cert"]}:/run/smoke/receiver.crt:ro',
                    f'{e2e["key"]}:/run/smoke/receiver.key:ro',
                    f'{e2e["log_dir"]}:/var/log/receiver'],
        'environment': {'PYTHONDONTWRITEBYTECODE': '1', 'PYTHONUNBUFFERED': '1'},
        'read_only': True,
        'cap_drop': ['ALL'],
        'security_opt': ['no-new-privileges:true'],
        'sysctls': {'net.ipv4.ip_unprivileged_port_start': '443'},
        # Never published: only the backend and Newman reach it, inside the bridge.
        'networks': {'smoke': {'ipv4_address': e2e['receiver_address'],
                               'aliases': [RECEIVER_HOST, WRONG_HOST]}},
        'healthcheck': {'test': ['CMD', 'python3', '-c',
                                 "import socket; socket.create_connection(('127.0.0.1', 443), 2).close()"],
                        'interval': '1s', 'timeout': '3s', 'retries': 30},
    }
    for name in ('postgres', 'rabbitmq', 'backend'):
        services[name]['networks'] = ['smoke']
    compose['networks'] = {'smoke': {'ipam': {'config': [
        {'subnet': e2e['subnet'], 'ip_range': e2e['ip_range']}]}}}
    return compose


def image_contract_problems(config, expected_revision=None):
    """Checks the image configuration (docker image inspect's .Config) against the release
    contract. Returns the list of problems; empty means the image conforms."""
    problems = []
    if config.get('User') != IMAGE_USER:
        problems.append(f'user is {config.get("User")!r}, expected {IMAGE_USER!r}')
    healthcheck = config.get('Healthcheck') or {}
    test = healthcheck.get('Test') or []
    if not test or test[0] not in ('CMD', 'CMD-SHELL'):
        problems.append('no HEALTHCHECK command')
    else:
        command = ' '.join(test[1:])
        if MANAGEMENT_PROBE_TARGET not in command or '/actuator/health/liveness' not in command:
            problems.append('HEALTHCHECK does not probe liveness on the management port 9090')
        if PUBLIC_PORT in command:
            problems.append('HEALTHCHECK references the public listener port 8080')
    revision = (config.get('Labels') or {}).get(REVISION_LABEL, '')
    if not revision:
        problems.append(f'label {REVISION_LABEL} is missing or empty')
    elif expected_revision is not None and revision != expected_revision:
        problems.append(f'label {REVISION_LABEL} is {revision!r}, expected {expected_revision!r}')
    return problems


def newman_environment(base_url, management_url, destination_base_url, api_key, other_api_key,
                       project_id, delivery_receiver, environment_kind='local'):
    """A Postman environment file. delivery_receiver 'true' tells the collections that the
    dispatcher runs and destination_base_url is the smoke receiver (scripts/smoke-receiver.py).
    The disposable stack is a local environment; the mutating collections refuse beta and production."""
    values = {'base_url': base_url, 'management_url': management_url,
              'destination_base_url': destination_base_url, 'api_key': api_key,
              'other_api_key': other_api_key, 'project_id': project_id,
              'delivery_receiver': 'true' if delivery_receiver else 'false',
              'environment_kind': environment_kind}
    return {'name': 'HookRelay disposable smoke',
            'values': [{'key': key, 'value': value, 'enabled': True} for key, value in values.items()]}


def redact(text, secret_values):
    for value in secret_values:
        if value:
            text = text.replace(value, '<redacted>')
    return text


# ==================== TLS MATERIAL ====================

def tool(name):
    """keytool from JAVA_HOME when set (setup-java on the CI runner), otherwise from PATH."""
    java_home = os.environ.get('JAVA_HOME')
    candidate = Path(java_home) / 'bin' / name if java_home else None
    found = str(candidate) if candidate and candidate.is_file() else shutil.which(name)
    if not found:
        raise RuntimeError(f'NOT VERIFIED: {name} is required for --e2e and was not found')
    return found


def generate_tls_material(directory, extra_hosts=()):
    """Ephemeral CA and leaf (EC P-256, 1 day) for receiver.smoke.test, one more leaf of the same CA
    for each of extra_hosts (for example api.resend.com for the fake email provider of
    scripts/fake-resend.py), and a PKCS12 trust store holding the CA certificate. Keys are mode
    0600; the trust store and the certificates are 0644 so the backend (uid 10001), the receiver and
    the fake can read them. The result's 'leaves' maps each extra host to its cert and key."""
    openssl, keytool = tool('openssl'), tool('keytool')
    directory.mkdir(mode=0o700)
    ca_key, ca_cert = directory / 'ca.key', directory / 'ca.crt'

    def run(*command):
        subprocess.run(command, check=True, capture_output=True)

    def leaf(host, stem):
        key, csr, cert = directory / f'{stem}.key', directory / f'{stem}.csr', directory / f'{stem}.crt'
        extensions = directory / f'{stem}.ext'
        extensions.write_text(f'subjectAltName=DNS:{host}\nbasicConstraints=critical,CA:FALSE\n'
                              'keyUsage=critical,digitalSignature\nextendedKeyUsage=serverAuth\n')
        run(openssl, 'req', '-new', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256', '-nodes',
            '-keyout', str(key), '-out', str(csr), '-subj', f'/CN={host}')
        run(openssl, 'x509', '-req', '-in', str(csr), '-CA', str(ca_cert), '-CAkey', str(ca_key),
            '-set_serial', '0x' + secrets.token_hex(16), '-days', '1', '-sha256',
            '-extfile', str(extensions), '-out', str(cert))
        for path in (key, csr):
            path.chmod(0o600)
        cert.chmod(0o644)
        return {'cert': cert, 'key': key}

    run(openssl, 'req', '-x509', '-new', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256',
        '-nodes', '-keyout', str(ca_key), '-out', str(ca_cert), '-days', '1',
        '-subj', '/CN=HookRelay disposable smoke CA',
        '-addext', 'basicConstraints=critical,CA:TRUE', '-addext', 'keyUsage=critical,keyCertSign')
    ca_key.chmod(0o600)
    receiver = leaf(RECEIVER_HOST, 'receiver')
    leaves = {host: leaf(host, host.replace('.', '-')) for host in extra_hosts}
    truststore = directory / 'truststore.p12'
    # No password: the store protects no secret, and the JVM echoes JAVA_TOOL_OPTIONS to stderr.
    # keytool still needs one to run; it reads it from its environment, never from argv.
    run_env = dict(os.environ, HR_SMOKE_STOREPASS=secrets.token_hex(16))
    subprocess.run([keytool, '-J-Dkeystore.pkcs12.certProtectionAlgorithm=NONE',
                    '-J-Dkeystore.pkcs12.macAlgorithm=NONE', '-importcert', '-noprompt',
                    '-trustcacerts', '-alias', 'hookrelay-smoke-ca', '-file', str(ca_cert),
                    '-keystore', str(truststore), '-storetype', 'PKCS12',
                    '-storepass:env', 'HR_SMOKE_STOREPASS'],
                   check=True, capture_output=True, env=run_env)
    truststore.chmod(0o644)
    return {'cert': receiver['cert'], 'key': receiver['key'], 'truststore': truststore, 'leaves': leaves}


# ==================== RUNTIME ====================

class Smoke:
    """The running disposable deployment: HTTP helpers bound to its published ports."""

    def __init__(self, command):
        self.command = command
        self.base = None
        self.management = None

    def run(self, *arguments, **kwargs):
        return subprocess.run(self.command + list(arguments), check=True, text=True, **kwargs)

    def fetch(self, method, url, key=None, body=None, headers=None, timeout=HTTP_TIMEOUT_SECONDS):
        sent = {'Content-Type': 'application/json'}
        if key:
            sent['X-Api-Key'] = key
        sent.update(headers or {})
        data = None if body is None else json.dumps(body).encode()
        request = urllib.request.Request(url, data=data, headers=sent, method=method)
        try:
            response = urllib.request.urlopen(request, timeout=timeout)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            return response.status, response.headers, response.read()

    def request(self, method, path, key=None, body=None, headers=None, timeout=HTTP_TIMEOUT_SECONDS):
        status, response_headers, payload = self.fetch(method, self.base + path, key, body, headers, timeout)
        return status, response_headers, json.loads(payload) if payload else None

    def scrape(self):
        status, _, payload = self.fetch('GET', self.management + '/actuator/prometheus')
        assert status == 200, status
        return payload.decode()


def docker_network_subnets():
    """Every Docker network's IPv4 subnets by name (the --e2e network must overlap none)."""
    names = subprocess.run(['docker', 'network', 'ls', '--format', '{{.Name}}'], check=True, text=True,
                           capture_output=True, timeout=30).stdout.split()
    if not names:
        return {}
    lines = subprocess.run(['docker', 'network', 'inspect', '--format',
                            '{{.Name}}{{range .IPAM.Config}} {{.Subnet}}{{end}}'] + names,
                           check=True, text=True, capture_output=True, timeout=30).stdout.splitlines()
    existing = {}
    for line in lines:
        name, *subnets = line.split()
        for subnet in subnets:
            try:
                network = ipaddress.ip_network(subnet, strict=False)
            except ValueError:
                continue
            if network.version == 4:
                existing.setdefault(name, []).append(network)
    return existing


def wait_for_readiness(smoke):
    def ready(remaining):
        try:
            return smoke.fetch('GET', smoke.management + '/actuator/health/readiness',
                               timeout=call_timeout(remaining))[0] == 200
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            return False
    if not poll_until(ready, 90, interval=0.5):
        raise RuntimeError('Backend readiness deadline exceeded')


def receiver_requests(log_dir, path=None, webhook_id=None):
    log = log_dir / 'requests.jsonl'
    entries = []
    if log.exists():
        for line in log.read_text(encoding='utf-8').splitlines():
            entry = json.loads(line)
            if path and entry['path'] != path:
                continue
            if webhook_id and entry['headers'].get('webhook-id') != webhook_id:
                continue
            entry['body'] = base64.b64decode(entry['body_b64'])
            entries.append(entry)
    return entries


def run_e2e(smoke, report, key_a, key_b, log_dir, secret_sink):
    """The R7.3 flow (spec section D.4) through the public API and the receiver log. Each signing
    secret is appended to secret_sink as soon as it is returned, so a later failure still redacts
    it from the printed backend log."""
    endpoints, secrets_by_name = {}, {}
    for name, url in (('ok', f'https://{RECEIVER_HOST}/hook/ok'),
                      ('gone', f'https://{RECEIVER_HOST}/hook/gone'),
                      ('flaky', f'https://{RECEIVER_HOST}/hook/flaky'),
                      ('wrong', f'https://{WRONG_HOST}/hook/ok')):
        status, _, created = smoke.request('POST', '/v1/endpoints', key_a,
                                           {'url': url, 'description': f'compose e2e {name}'})
        if status != 201:
            raise RuntimeError(f'endpoint {name} not created: HTTP {status}')
        endpoints[name] = created['id']
        secrets_by_name[name] = created['signingSecret']
        secret_sink.append(created['signingSecret'])
        status = smoke.request('PUT', f'/v1/endpoints/{created["id"]}/subscriptions/{E2E_EVENT_TYPE}',
                               key_a)[0]
        if status not in (200, 201):
            raise RuntimeError(f'subscription for {name} not created: HTTP {status}')
    status, _, accepted = smoke.request('POST', '/v1/events', key_a,
                                        {'eventType': E2E_EVENT_TYPE, 'data': {'synthetic': True}},
                                        {'Idempotency-Key': 'compose-e2e-' + secrets.token_hex(8)})
    accepted_at = time.monotonic()
    if status != 202:
        raise RuntimeError(f'e2e event not accepted: HTTP {status}')
    event_id = accepted['eventId']

    def deliveries(timeout=HTTP_TIMEOUT_SECONDS):
        status, _, page = smoke.request('GET', f'/v1/events/{event_id}/deliveries?limit=10', key_a,
                                        timeout=timeout)
        assert status == 200, status
        return {item['endpointId']: item for item in page['deliveries']}

    def delivery(name, predicate=lambda item: item['status'] in TERMINAL, timeout=DELIVERY_DEADLINE_SECONDS):
        def probe(remaining):
            item = deliveries(call_timeout(remaining)).get(endpoints[name])
            return item if item and predicate(item) else None
        return poll_until(probe, timeout)

    def history(delivery_id, resource):
        status, _, page = smoke.request('GET', f'/v1/deliveries/{delivery_id}/{resource}', key_a)
        assert status == 200, (resource, status)
        return page[resource]

    # OK: delivered, signature verified independently, one SUCCEEDED/200 attempt.
    ok = delivery('ok')
    report.check('e2e-delivered', ok is not None and ok['status'] == 'DELIVERED',
                 f'OK endpoint delivery {ok and ok["id"]} is {ok and ok["status"]} '
                 f'({time.monotonic() - accepted_at:.1f} s after acceptance)')
    received = receiver_requests(log_dir, '/hook/ok', ok['id'])
    entry = received[0] if len(received) == 1 else None
    body = json.loads(entry['body']) if entry else {}
    verified = entry is not None and verify_webhook_signature(secrets_by_name['ok'], entry['headers'],
                                                              entry['body'])
    foreign = entry is not None and verify_webhook_signature(secrets_by_name['gone'],
                                                             entry['headers'], entry['body'])
    report.check('e2e-signature',
                 verified and not foreign and entry['headers']['webhook-id'] == ok['id']
                 and body.get('eventId') == event_id and body.get('eventType') == E2E_EVENT_TYPE
                 and body.get('data', {}).get('synthetic') is True,
                 f'{len(received)} request(s) at /hook/ok; v1 HMAC-SHA256 verified with the endpoint '
                 f'secret (hmac.compare_digest, timestamp within {SIGNATURE_TOLERANCE_SECONDS} s), '
                 f'rejected with another endpoint\'s secret; webhook-id = delivery id; '
                 f'body eventId = accepted event; data.synthetic = true')
    attempts = history(ok['id'], 'attempts')
    report.check('e2e-attempt',
                 [(a['outcome'], a.get('httpStatus')) for a in attempts] == [('SUCCEEDED', 200)]
                 and ok['attemptCount'] == 1,
                 f'attempts {[(a["outcome"], a.get("httpStatus")) for a in attempts]}')

    # GONE: permanent 410 -> dead letter -> replay -> second cycle dead-lettered again.
    gone = delivery('gone')
    gone_attempts = history(gone['id'], 'attempts') if gone else []
    report.check('e2e-dead-letter',
                 gone is not None and gone['status'] == 'DEAD_LETTERED'
                 and gone.get('lastErrorCode') == 'HTTP_4XX'
                 and [(a['outcome'], a.get('httpStatus'), a.get('errorCode')) for a in gone_attempts]
                 == [('PERMANENT_FAILURE', 410, 'HTTP_4XX')]
                 and len(receiver_requests(log_dir, '/hook/gone', gone['id'])) == 1,
                 f'GONE delivery {gone and gone["status"]} lastErrorCode {gone and gone.get("lastErrorCode")}; '
                 f'attempts {[(a["outcome"], a.get("httpStatus")) for a in gone_attempts]}')
    status, _, dead_page = smoke.request('GET', f'/v1/deliveries?status=DEAD_LETTERED&eventId={event_id}',
                                         key_a)
    listed_dead = {item['id'] for item in dead_page['deliveries']} if status == 200 else set()
    replay_key = 'compose-replay-' + secrets.token_hex(8)
    replay_path = f'/v1/deliveries/{gone["id"]}/replay'
    reason = {'reason': 'compose-smoke'}
    status, _, replay = smoke.request('POST', replay_path, key_a, reason, {'Idempotency-Key': replay_key})
    replayed = delivery('gone', lambda item: item['cycleNumber'] == 1 and item['status'] in TERMINAL)
    cycles = history(gone['id'], 'cycles') if replayed else []
    gone_attempts = history(gone['id'], 'attempts') if replayed else []
    gone_requests = receiver_requests(log_dir, '/hook/gone', gone['id'])
    report.check('e2e-replay',
                 gone['id'] in listed_dead and status == 202 and replay.get('replayed') is True
                 and replay.get('cycleNumber') == 1 and replayed is not None
                 and replayed['status'] == 'DEAD_LETTERED' and replayed['attemptCount'] == 2
                 and [(c['cycleNumber'], c.get('terminalStatus')) for c in cycles]
                 == [(0, 'DEAD_LETTERED'), (1, 'DEAD_LETTERED')]
                 and [(a['cycleNumber'], a['outcome']) for a in gone_attempts]
                 == [(0, 'PERMANENT_FAILURE'), (1, 'PERMANENT_FAILURE')]
                 and len(gone_requests) == 2 and gone_requests[0]['body'] == gone_requests[1]['body'],
                 f'listed by status=DEAD_LETTERED; replay HTTP {status} cycleNumber '
                 f'{replay and replay.get("cycleNumber")}; delivery {replayed and replayed["status"]} '
                 f'with {replayed and replayed["attemptCount"]} attempts; cycles '
                 f'{[(c["cycleNumber"], c.get("terminalStatus")) for c in cycles]}; '
                 f'{len(gone_requests)} receiver requests with one webhook-id and identical bodies')
    repeat_status, _, repeat = smoke.request('POST', replay_path, key_a, reason,
                                             {'Idempotency-Key': replay_key})
    conflict_status = smoke.request('POST', replay_path, key_a, {'reason': 'another-reason'},
                                    {'Idempotency-Key': replay_key})[0]
    after = history(gone['id'], 'cycles')
    report.check('e2e-replay-idempotent',
                 repeat_status == 200 and repeat.get('replayed') is False
                 and repeat.get('cycleNumber') == 1 and repeat.get('replayedAt') == replay.get('replayedAt')
                 and conflict_status == 409 and len(after) == 2,
                 f'same key and reason HTTP {repeat_status} (replayed false, same cycle and replayedAt); '
                 f'same key, other reason HTTP {conflict_status}; still {len(after)} cycles')

    # FLAKY: 503 then 200 for the same webhook-id, DELIVERED within 45 s of acceptance (first step
    # 10 s +-50 %). The 45 s are measured from the event's createdAt to the delivery's terminalAt,
    # both server timestamps, not to the moment this verifier reads the result: the earlier replay
    # assertions may take longer than that. Observing the result has its own polling deadline.
    flaky = delivery('flaky')
    status, _, event = smoke.request('GET', f'/v1/events/{event_id}', key_a)
    if status != 200:
        raise RuntimeError(f'e2e event not readable: HTTP {status}')
    completed = None
    if flaky is not None and flaky.get('terminalAt'):
        completed = (parse_instant(flaky['terminalAt']) - parse_instant(event['createdAt'])).total_seconds()
    completed_text = 'not set' if completed is None else f'{completed:.1f} s'
    flaky_attempts = history(flaky['id'], 'attempts') if flaky else []
    flaky_requests = receiver_requests(log_dir, '/hook/flaky', flaky['id']) if flaky else []
    report.check('e2e-retry',
                 flaky is not None and flaky['status'] == 'DELIVERED'
                 and completed is not None and 0 <= completed <= RETRY_DEADLINE_SECONDS
                 and [(a['outcome'], a.get('httpStatus'), a.get('errorCode')) for a in flaky_attempts]
                 == [('RETRYABLE_FAILURE', 503, 'HTTP_5XX'), ('SUCCEEDED', 200, None)]
                 and len(flaky_requests) == 2 and flaky_requests[0]['body'] == flaky_requests[1]['body']
                 and all(verify_webhook_signature(secrets_by_name['flaky'], r['headers'], r['body'])
                         for r in flaky_requests),
                 f'FLAKY {flaky and flaky["status"]}, terminalAt {completed_text} after the event '
                 f'createdAt (limit {RETRY_DEADLINE_SECONDS} s), attempts '
                 f'{[(a["outcome"], a.get("httpStatus")) for a in flaky_attempts]}; both requests '
                 f'signed afresh and verified, same webhook-id and body')

    # WRONG: same receiver and address, name absent from the certificate -> TLS_FAILURE.
    wrong = delivery('wrong')
    wrong_attempts = history(wrong['id'], 'attempts') if wrong else []
    report.check('e2e-tls-mismatch',
                 wrong is not None and wrong['status'] == 'DEAD_LETTERED'
                 and wrong.get('lastErrorCode') == 'TLS_FAILURE'
                 and [(a['outcome'], a.get('errorCode'), a.get('httpStatus')) for a in wrong_attempts]
                 == [('PERMANENT_FAILURE', 'TLS_FAILURE', None)]
                 and not receiver_requests(log_dir, webhook_id=wrong['id']),
                 f'{WRONG_HOST} delivery {wrong and wrong["status"]} lastErrorCode '
                 f'{wrong and wrong.get("lastErrorCode")}; no HTTP request reached the receiver')

    status = smoke.request('POST', '/v1/endpoints', key_a, {'url': 'https://10.0.0.5/x'})[0]
    report.check('ssrf-private-registration-400', status == 400,
                 f'https://10.0.0.5/x registration answered HTTP {status}')
    # The delivery history is tenant-scoped: project B sees none of it.
    foreign_status = smoke.request('GET', f'/v1/deliveries/{ok["id"]}', key_b)[0]
    if foreign_status != 404:
        raise RuntimeError(f'project B read project A\'s delivery: HTTP {foreign_status}')
    for endpoint_id in endpoints.values():
        if smoke.request('DELETE', f'/v1/endpoints/{endpoint_id}', key_a)[0] != 204:
            raise RuntimeError('e2e endpoint cleanup failed')


def assert_image_contract_and_health(smoke, report, image, expected_revision):
    """The image under test conforms to the release contract, and Compose's up --wait returned
    because the backend container's own HEALTHCHECK reported healthy (remediation step R8.2)."""
    config = json.loads(subprocess.run(['docker', 'image', 'inspect', '--format', '{{json .Config}}', image],
                                       check=True, text=True, capture_output=True).stdout)
    problems = image_contract_problems(config, expected_revision)
    labels = config.get('Labels') or {}
    report.check('image-contract', not problems,
                 '; '.join(problems) if problems else
                 f'user {config["User"]}, HEALTHCHECK on {MANAGEMENT_PROBE_TARGET} liveness, '
                 f'{REVISION_LABEL}={labels[REVISION_LABEL]}'
                 + ('' if expected_revision is None else ' (as expected)'))
    container = smoke.run('ps', '-q', 'backend', capture_output=True).stdout.strip()
    health = json.loads(subprocess.run(['docker', 'inspect', '--format', '{{json .State.Health}}', container],
                                       check=True, text=True, capture_output=True).stdout)
    status = (health or {}).get('Status')
    report.check('container-healthy', status == 'healthy',
                 f'backend container health {status or "absent"} after up --wait '
                 '(read-only root filesystem, no capabilities)')


def assert_management_not_exposed(smoke, report, key_a, compose_ports):
    """Public listener serves no Actuator path; 9090 is published only on loopback for this
    verifier, and the repository's docker-compose.yml never publishes it (ADR-016, ADR-022)."""
    for actuator in ['/actuator/health', '/actuator/health/readiness', '/actuator/metrics',
                     '/actuator/prometheus', '/actuator/info']:
        status, headers, _ = smoke.request('GET', actuator)
        assert status == 401 and headers['WWW-Authenticate'] == 'ApiKey realm="hookrelay"', (actuator, status)
        assert headers['Cache-Control'] == 'no-store'
        assert headers['X-Request-Id'], actuator
        assert smoke.request('GET', actuator, key_a)[0] == 404, actuator
    assert smoke.fetch('GET', smoke.management + '/v1/endpoints', key_a)[0] == 404
    with tempfile.TemporaryDirectory(prefix='hookrelay-compose-config-') as scratch:
        empty_env = Path(scratch) / 'empty.env'
        empty_env.write_text('')
        # Throwaway values for the variables the file requires; only the ports are read and
        # nothing is started. The empty --env-file keeps a developer's .env out of it.
        placeholders = dict(os.environ, SIGNING_ENCRYPTION_KEY=base64.b64encode(secrets.token_bytes(32)).decode(),
                            POSTGRES_PASSWORD=secrets.token_hex(16), RABBITMQ_DEFAULT_PASS=secrets.token_hex(16))
        resolved = json.loads(subprocess.run(
            ['docker', 'compose', '--env-file', str(empty_env), '-f', str(ROOT / 'docker-compose.yml'),
             'config', '--format', 'json'], check=True, text=True, capture_output=True, env=placeholders).stdout)
    repository_ports = [str(port.get('target')) for port in
                        resolved['services']['backend'].get('ports', [])]
    report.check('management-not-exposed',
                 '9090' not in repository_ports and compose_ports.startswith('127.0.0.1:'),
                 'public listener: 401 without a key and 404 with one on every Actuator path; '
                 f'docker-compose.yml backend publishes {repository_ports or "nothing"} (no 9090); '
                 f'this verifier reaches 9090 only on {compose_ports}')


def newman_command(args, compose_name, collection, env_file, options, report_file):
    """Newman run of one collection: in the image on the Compose network, or the local binary.
    report_file is the export of the last reporter in options (junit or json); the image writes it
    through a mount of its directory."""
    reporter = options[options.index('--reporters') + 1].split(',')[-1]
    if args.newman_image:
        network = f'{compose_name}_{"smoke" if args.e2e else "default"}'
        return ['docker', 'run', '--rm', '--network', network,
                '--user', f'{os.getuid()}:{os.getgid()}', '--read-only', '--tmpfs', '/tmp',
                '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges:true',
                '-e', 'HOME=/tmp',
                '-v', f'{ROOT / "postman"}:/etc/newman/collections:ro',
                '-v', f'{env_file}:/etc/newman/environment.json:ro',
                '-v', f'{report_file.parent}:/reports',
                args.newman_image, 'run', f'/etc/newman/collections/{collection}.postman_collection.json',
                '-e', '/etc/newman/environment.json'] + options + [
                f'--reporter-{reporter}-export', f'/reports/{report_file.name}']
    newman = shutil.which(args.newman)
    if not newman:
        raise RuntimeError('NOT VERIFIED: requested Newman executable not found')
    return [newman, 'run', str(ROOT / 'postman' / f'{collection}.postman_collection.json'),
            '-e', str(env_file)] + options + [f'--reporter-{reporter}-export', str(report_file)]


def guard_run_problems(returncode, summary, rows_before, rows_after):
    """Why a mutating collection's run with a beta environment did not prove the run guard: it
    must fail, send no request, report the guard's refusal and leave the rows unchanged."""
    run = summary.get('run', {})
    sent = run.get('stats', {}).get('requests', {}).get('total')
    messages = [failure.get('error', {}).get('message', '') for failure in run.get('failures', [])]
    problems = []
    if returncode == 0:
        problems.append('Newman exited 0')
    if sent is None:
        problems.append('no request count in the Newman JSON export')
    elif sent != 0:
        problems.append(f'{sent} requests sent')
    if not any('environment_kind' in message for message in messages):
        problems.append('no run-guard failure reported')
    if rows_before != rows_after:
        problems.append(f'rows changed from {rows_before} to {rows_after}')
    return problems


def write_environment(path, environment):
    path.write_text(json.dumps(environment))
    path.chmod(0o600)
    return path


def run_newman(report, compose_name, args, environment, temp, state_rows):
    NEWMAN_REPORTS.mkdir(parents=True, exist_ok=True)
    guard_environment = dict(environment, values=[
        dict(entry, value=GUARD_ENVIRONMENT_KIND) if entry['key'] == 'environment_kind' else entry
        for entry in environment['values']])
    guard_file = write_environment(temp / 'postman-guard-environment.json', guard_environment)
    # The JSON export contains the environment, so it stays in the private temporary directory.
    guard_directory = temp / 'newman-guard'
    guard_directory.mkdir(mode=0o700)
    guard_report = guard_directory / 'newman-guard.json'
    rows_before = state_rows()
    # Without --bail, as a manual Postman run would be: the guard alone must stop the run.
    result = subprocess.run(newman_command(args, compose_name, GUARD_COLLECTION, guard_file,
                                           ['--timeout-request', '15000', '--reporters', 'cli,json'], guard_report))
    summary = json.loads(guard_report.read_text()) if guard_report.exists() else {}
    problems = guard_run_problems(result.returncode, summary, rows_before, state_rows())
    report.check('newman-guard', not problems,
                 f'{GUARD_COLLECTION} with environment_kind={GUARD_ENVIRONMENT_KIND} exited {result.returncode}, '
                 'sent no request and changed no row (endpoints, subscriptions, events)'
                 if not problems else '; '.join(problems))
    env_file = write_environment(temp / 'postman-environment.json', environment)
    for name, collection in NEWMAN_COLLECTIONS:
        report_file = NEWMAN_REPORTS / f'{name}.xml'
        options = ['--bail', '--timeout-request', '15000', '--delay-request', '250', '--reporters', 'cli,junit']
        result = subprocess.run(newman_command(args, compose_name, collection, env_file, options, report_file))
        report.check(name, result.returncode == 0,
                     f'{collection} exited {result.returncode}; JUnit XML {report_file.relative_to(ROOT)}')


def main(argv=None):
    args = parse_args(argv)
    subnet = None
    if args.e2e:
        try:
            subnet = smoke_network(choose_smoke_subnet(args.smoke_subnet, docker_network_subnets()))
        except (ValueError, subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
            print(f'[FAIL] smoke-subnet: {error}', file=sys.stderr, flush=True)
            return 2
        print(f'Compose e2e network: {subnet[0]} (receiver {subnet[1]}).', flush=True)
    key_a = 'hr_live_verifyaa_' + secrets.token_hex(24)
    key_b = 'hr_live_verifybb_' + secrets.token_hex(24)
    password = secrets.token_hex(24)
    signing_key = base64.b64encode(secrets.token_bytes(32)).decode()
    project_a = '22222222-2222-4222-8222-222222222222'
    project_b = str(uuid.uuid4())
    compose_name = 'hookrelay-verify-' + secrets.token_hex(4)
    names = [name for name in ASSERTIONS if args.e2e or not name.startswith(('e2e-', 'ssrf-'))]
    if not (args.newman or args.newman_image):
        names = [name for name in names if not name.startswith('newman-')]
    report = Report(names)
    endpoint_secrets = []
    with tempfile.TemporaryDirectory(prefix='hookrelay-verify-') as directory:
        temp = Path(directory)
        environment = {
            'SPRING_PROFILES_ACTIVE': 'local', 'HOOKRELAY_DEV_API_KEY': key_a,
            'SIGNING_ENCRYPTION_KEY': signing_key,
            'SPRING_DATASOURCE_URL': 'jdbc:postgresql://postgres:5432/hookrelay',
            'SPRING_DATASOURCE_USERNAME': 'hookrelay', 'SPRING_DATASOURCE_PASSWORD': password,
            'SPRING_RABBITMQ_HOST': 'rabbitmq', 'SPRING_RABBITMQ_USERNAME': 'hookrelay',
            'SPRING_RABBITMQ_PASSWORD': password, 'RETENTION_ENABLED': 'true'}
        if args.fanout:
            environment.update({'FANOUT_ENABLED': 'true', 'FANOUT_ROLLOUT_REVIEWED': 'true',
                                'FANOUT_ACCEPT_EVENTS_FROM': '2000-01-01T00:00:00Z'})
        if args.newman or args.newman_image:
            environment['PROJECT_REQUESTS_PER_WINDOW'] = SMOKE_REQUESTS_PER_WINDOW
        e2e = None
        log_dir = temp / 'receiver-log'
        if args.e2e:
            environment['DELIVERY_DISPATCHER_ENABLED'] = 'true'
            material = generate_tls_material(temp / 'tls')
            log_dir.mkdir(mode=0o700)
            network, receiver_address, ip_range = subnet
            e2e = {'subnet': network, 'receiver_address': receiver_address, 'ip_range': ip_range,
                   'user': f'{os.getuid() or 65534}:{os.getgid() or 65534}',
                   'receiver_script': RECEIVER_SCRIPT, 'log_dir': log_dir, **material}
            if os.getuid() == 0:
                log_dir.chmod(0o777)
                material['key'].chmod(0o644)
        config = temp / 'compose.yml'
        config.write_text(yaml_str(build_compose(args.image, password, environment, e2e)))
        config.chmod(0o600)
        smoke = Smoke(['docker', 'compose', '--project-name', compose_name, '-f', str(config)])
        failed = False
        try:
            smoke.run('up', '-d', '--wait', '--wait-timeout', '180')
            assert_image_contract_and_health(smoke, report, args.image, args.expect_revision)
            smoke.base = 'http://' + smoke.run('port', 'backend', '8080', capture_output=True).stdout.strip()
            management_port = smoke.run('port', 'backend', '9090', capture_output=True).stdout.strip()
            smoke.management = 'http://' + management_port
            wait_for_readiness(smoke)
            # Inside the Compose network the service name reaches the management port, which the
            # image binds to 0.0.0.0 (busybox wget of the PostgreSQL image; the backend image has
            # no HTTP client).
            in_network = smoke.run('exec', '-T', 'postgres', 'wget', '-q', '-O', '-',
                                   'http://backend:9090/actuator/health/readiness', capture_output=True).stdout
            readiness = json.loads(in_network)
            assert readiness['status'] == 'UP', in_network
            # Health semantics (R6.2, audit M-02): readiness is the readiness state plus PostgreSQL,
            # and no health response depends on RabbitMQ.
            assert set(readiness.get('components', {})) == {'readinessState', 'db'}, in_network
            status, _, aggregate = smoke.fetch('GET', smoke.management + '/actuator/health')
            aggregate = json.loads(aggregate)
            assert status == 200 and 'db' in aggregate['components'], aggregate
            assert 'rabbit' not in aggregate['components'], aggregate
            print('Compose management port: readiness reachable as backend:9090 on the Compose network;'
                  ' readiness components ' + ', '.join(sorted(readiness['components'])) + '; no rabbit component.', flush=True)
            sql = f"""
INSERT INTO projects(id,organization_id,name,environment)
VALUES ('{project_b}','11111111-1111-4111-8111-111111111111','Verification B','development');
INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash)
VALUES ('{uuid.uuid4()}','{project_b}','Verification B','verifybb','{hashlib.sha256(key_b.encode()).hexdigest()}');
"""
            smoke.run('exec', '-T', 'postgres', 'psql', '-U', 'hookrelay', '-d', 'hookrelay', '-v', 'ON_ERROR_STOP=1',
                      input=sql, capture_output=True)
            assert smoke.request('GET', '/v1/endpoints')[0] == 401
            # With the dispatcher on, this endpoint receives the test.compose event: point it at the
            # receiver, never at a third-party address.
            check_url = f'https://{RECEIVER_HOST}/hook/ok?source=compose-check' if args.e2e else 'https://8.8.8.8/compose-check'
            status, headers, endpoint = smoke.request('POST', '/v1/endpoints', key_a, {'url': check_url})
            assert status == 201 and headers['Cache-Control'] == 'no-store'
            endpoint_secrets.append(endpoint['signingSecret'])
            path = '/v1/endpoints/' + endpoint['id']
            assert smoke.request('GET', path, key_a)[0] == 200
            assert smoke.request('GET', path, key_b)[0] == 404
            if args.fanout:
                assert smoke.request('PUT', path + '/subscriptions/test.compose', key_a)[0] in (200, 201)
            status, headers, accepted = smoke.request('POST', '/v1/events', key_a,
                                                      {'eventType': 'test.compose', 'data': {'synthetic': True}})
            assert status == 202
            # Every response carries a request ID (R6.2); without a client value it is a UUID.
            assert uuid.UUID(headers['X-Request-Id']).version == 4, headers['X-Request-Id']
            # The queues exist once the backend has opened its first broker connection (Spring AMQP
            # declares them then). Without fan-out nothing connects at startup (no health response
            # consults RabbitMQ, ADR-022), so the policies are checked after the first event, which
            # the outbox publisher sends within its 1 s poll interval.
            apply_and_assert_queue_policies(smoke.run)
            event_id = str(uuid.UUID(accepted['eventId']))
            endpoint_id = str(uuid.UUID(endpoint['id']))
            if args.e2e:
                def check_delivery(remaining):
                    page = smoke.request('GET', f'/v1/events/{event_id}/deliveries', key_a,
                                         timeout=call_timeout(remaining))[2]
                    return next((d for d in page['deliveries'] if d['endpointId'] == endpoint_id
                                 and d['status'] in TERMINAL), None)
                delivered = poll_until(check_delivery, DELIVERY_DEADLINE_SECONDS)
                if not delivered or delivered['status'] != 'DELIVERED':
                    raise RuntimeError('test.compose delivery not DELIVERED within the deadline: '
                                       + (f'{delivered["status"]} {delivered.get("lastErrorCode")}'
                                          if delivered else 'not terminal'))
                print('Compose fan-out smoke: accepted event -> outbox -> RabbitMQ -> fan-out -> dispatcher'
                      ' -> HTTPS receiver: DELIVERED (read API).', flush=True)
            elif args.fanout:
                # Without the dispatcher, the smoke stops at a committed PENDING delivery.
                query = f"""SELECT count(*) FROM event_fanouts f
JOIN deliveries d ON d.project_id=f.project_id AND d.event_id=f.event_id
WHERE f.project_id='{project_a}' AND f.event_id='{event_id}'
AND d.endpoint_id='{endpoint_id}' AND f.recipient_count=1 AND d.status='PENDING';"""
                def pending(remaining):
                    try:
                        result = smoke.run('exec', '-T', 'postgres', 'psql', '-U', 'hookrelay', '-d', 'hookrelay',
                                           '-At', '-v', 'ON_ERROR_STOP=1', input=query, capture_output=True,
                                           timeout=call_timeout(remaining))
                    except subprocess.TimeoutExpired:
                        return False
                    return result.stdout.strip() == '1'
                if not poll_until(pending, 30, interval=0.2):
                    raise RuntimeError('Committed fan-out deadline exceeded')
                print('Compose fan-out smoke: accepted event -> outbox -> RabbitMQ -> committed pending delivery passed.', flush=True)
            if args.e2e:
                run_e2e(smoke, report, key_a, key_b, log_dir, endpoint_secrets)
            assert_management_not_exposed(smoke, report, key_a, management_port)
            exposition = smoke.scrape()
            expected = ['hookrelay_events_ingested_total{', 'hookrelay_auth_requests_total{',
                        'hikaricp_connections_active{', 'jvm_memory_used_bytes{']
            if args.fanout:
                expected.append('hookrelay_fanout_messages_total{')
            if args.e2e:
                expected.append('hookrelay_delivery_attempts_total{')
            for metric in expected:
                assert metric in exposition, 'missing from the scrape: ' + metric
            for line in exposition.splitlines():
                if line.startswith(('hookrelay_events_ingested_total{', 'hookrelay_fanout_messages_total{',
                                    'hookrelay_delivery_attempts_total{')):
                    print('scrape: ' + line, flush=True)
            assert smoke.request('DELETE', path, key_a)[0] == 204
            # The local profile prints human-readable lines (R6.2), with the MDC in brackets.
            logs = smoke.run('logs', '--no-color', '--no-log-prefix', 'backend', capture_output=True).stdout.splitlines()
            assert logs and not any(line.lstrip().startswith('{') for line in logs), logs[:5]
            assert any('Event accepted' in line and 'requestId=' in line and 'projectId=' in line for line in logs), \
                'no plain-text "Event accepted" line with requestId and projectId'
            sensitive = [key_a, key_b, password, signing_key] + endpoint_secrets
            assert not any(value in line for line in logs for value in sensitive), \
                'an API key, password, signing key or endpoint secret was logged'
            for line in logs[:5]:
                print('backend log: ' + line[:200], flush=True)
            print('Compose image smoke: readiness, auth, signing, tenant isolation, ingestion, private management port, Prometheus scrape and plain-text local logs passed.', flush=True)
            if args.newman or args.newman_image:
                if args.newman_image:
                    urls = ('http://backend:8080', 'http://backend:9090')
                else:
                    urls = (smoke.base, smoke.management)
                destination = f'https://{RECEIVER_HOST}' if args.e2e else 'https://8.8.8.8'
                def state_rows():
                    return smoke.run('exec', '-T', 'postgres', 'psql', '-U', 'hookrelay', '-d', 'hookrelay',
                                     '-At', '-v', 'ON_ERROR_STOP=1', input=GUARD_STATE_QUERY,
                                     capture_output=True).stdout.strip()
                run_newman(report, compose_name, args,
                           newman_environment(urls[0], urls[1], destination, key_a, key_b, project_a, args.e2e),
                           temp, state_rows)
        except SmokeFailure:
            failed = True
        except (AssertionError, RuntimeError, subprocess.CalledProcessError, urllib.error.URLError,
                KeyError, TypeError, ValueError) as error:
            failed = True
            detail = redact(repr(error), [key_a, key_b, password, signing_key] + endpoint_secrets)
            print(f'[FAIL] smoke: {detail[:600]}', flush=True)
        finally:
            if failed:
                print_backend_tail(smoke, [key_a, key_b, password, signing_key] + endpoint_secrets)
                report.not_verified()
            smoke.run('down', '--volumes', '--remove-orphans', '--timeout', '10')
    if failed:
        return 1
    print('Compose verification passed' + (' (end-to-end delivery)' if args.e2e else '') + '.', flush=True)
    return 0


def print_backend_tail(smoke, secret_values):
    """The last backend log lines help diagnose a failure; known secret values are redacted."""
    try:
        logs = smoke.run('logs', '--no-color', '--no-log-prefix', '--tail', '40', 'backend',
                         capture_output=True).stdout.splitlines()
    except subprocess.CalledProcessError:
        return
    for line in logs:
        print('backend log: ' + redact(line, secret_values)[:300], flush=True)


def apply_and_assert_queue_policies(run):
    """Applies the policies of config/rabbitmq/definitions.json with rabbitmqctl set_policy, as
    an operator would on the broker, then asserts them with rabbitmqctl list_policies and checks
    that the queues the backend declared carry them (remediation step R5.2, audit M-15)."""
    policies = json.loads(DEFINITIONS.read_text())['policies']
    assert {p['name'] for p in policies} == {'hookrelay-events', 'hookrelay-dlq'}
    for policy in policies:
        run('exec', '-T', 'rabbitmq', 'rabbitmqctl', 'set_policy', '-p', policy['vhost'],
            '--apply-to', policy['apply-to'], '--priority', str(policy['priority']),
            policy['name'], policy['pattern'], json.dumps(policy['definition']),
            capture_output=True)
    listed = json.loads(run('exec', '-T', 'rabbitmq', 'rabbitmqctl', '-q', 'list_policies', '-p', '/',
                            '--formatter', 'json', capture_output=True).stdout)
    by_name = {p['name']: p for p in listed}
    for policy in policies:
        actual = by_name.get(policy['name'])
        assert actual is not None, 'policy missing: ' + policy['name']
        assert actual['pattern'] == policy['pattern'] and actual['apply-to'] == policy['apply-to']
        assert json.loads(actual['definition']) == policy['definition'], actual
    assert 'message-ttl' not in by_name['hookrelay-events']['definition'], 'no TTL on the main queue'
    expected = {'hookrelay.events.ingested.v1': 'hookrelay-events',
                'hookrelay.events.ingested.dlq': 'hookrelay-dlq'}

    def effective(remaining):
        try:
            listed_queues = run('exec', '-T', 'rabbitmq', 'rabbitmqctl', '-q', 'list_queues', '-p', '/',
                                'name', 'policy', '--formatter', 'json', capture_output=True,
                                timeout=call_timeout(remaining)).stdout
        except subprocess.TimeoutExpired:
            return False
        queues = json.loads(listed_queues)
        policies_by_queue = {q['name']: q.get('policy') for q in queues}
        return all(policies_by_queue.get(queue) == name for queue, name in expected.items())
    if not poll_until(effective, 30, interval=0.5):
        raise RuntimeError('Queue policies not effective')
    print('Compose broker bounds: hookrelay-events and hookrelay-dlq applied, listed and effective on their queues.', flush=True)


if __name__ == '__main__':
    sys.exit(main())
