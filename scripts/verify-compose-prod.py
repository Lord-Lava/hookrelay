#!/usr/bin/env python3
"""Verify the private-beta deployment topology of deploy/ statically and, with --live, in Docker.

Remediation step R8.3 (decision D-13, ADR-024; audit sections F and H). Standard library only.

Static mode (default) resolves deploy/compose.prod.yml with deploy/.env.prod.example through
`docker compose config --format json` (placeholder secret files in a temporary directory) and checks:
  published-ports       only caddy publishes ports, exactly 80/tcp, 443/tcp and 443/udp, on IPv4 only
                        (host_ip 0.0.0.0: no Docker listener on [::]); no service uses the host's
                        network, PID or IPC namespace
  internal-networks     edge and data are internal; ingress and egress are not; every network has
                        IPv6 off, its fixed subnet and its fixed bridge name (the host policy keys on
                        them)
  static-addresses      every service has its fixed address on every network it joins
  service-networks      each service joins exactly its networks (PostgreSQL and RabbitMQ: data only)
  secret-in-environment no service environment carries a secret (SIGNING_ENCRYPTION_KEY,
                        SPRING_DATASOURCE_PASSWORD, SPRING_RABBITMQ_PASSWORD, POSTGRES_PASSWORD,
                        RABBITMQ_DEFAULT_PASS, HOOKRELAY_DEV_API_KEY, SPRING_APPLICATION_JSON, or any
                        name with PASS, SECRET, TOKEN, KEY or CREDENTIAL that is not a *_FILE
                        reference) and no relaxed binding of hookrelay.signing.* (a name that starts
                        with HOOKRELAY_SIGNING once upper-cased with dots and dashes read as
                        underscores, such as HOOKRELAY_SIGNING_ENCRYPTIONKEY,
                        HOOKRELAY_SIGNING_DECRYPTIONKEYS_V1 or HOOKRELAY_SIGNING_KEYVERSION): it
                        would outrank the rendered secret files (SigningPropertiesBindingTest); the
                        signing group is set by those files and the SIGNING_* placeholders only
  secret-files          the backend's secrets are mounted under /run/secrets/ named after their
                        property: three files and the key-ring directory of retired signing keys;
                        PostgreSQL reads its passwords from mounted secret files
  backend-hardening     read-only root filesystem, every capability dropped and none added,
                        no-new-privileges, a /tmp tmpfs, a memory limit, stop_grace_period >= 30 s,
                        SPRING_PROFILES_ACTIVE=prod, both operator switches true or false, no trust
                        store override, not privileged
  container-hardening   every service: read-only, no capability, no-new-privileges, a memory limit,
                        json-file logs with max-size and max-file, a restart policy, a non-root user
  image-digest          every image is <name>[:<tag>]@sha256:<digest>
  postgres-logging      PostgreSQL logs statements without bound parameter values
  postgres-readiness    PostgreSQL's health check connects over TCP to 127.0.0.1:5432 (never the Unix
                        socket, on which the entrypoint's temporary initialisation server also
                        answers) and the backend starts only once that check passes (service_healthy)
  caddy-edge            the effective Caddyfile (imports resolved) answers 404 for /actuator and
                        /actuator/*, sends HSTS (max-age >= 1 year), nosniff and no-referrer, removes
                        the Server banner, caps request bodies between the application's cap and
                        1 MiB, sets the slow-client timeouts and header cap, disables the admin API,
                        proxies only to backend:8080 and strips client forwarded headers; the smoke
                        Caddyfile shares the same site snippet
  egress-policy         deploy/egress/hookrelay-egress.nft matches the topology: the bogon set
                        holds every special-purpose IPv4 range, IPv6 is dropped from the egress
                        bridge, only TCP 443 leaves it, the data rules name the fixed addresses, and
                        every path into Caddy (forward and input chain) passes the edge admission
                        before 80/443 is accepted, which admits only the edge sources' IPv4 ranges
  staging-receiver      deploy/staging-receiver/compose.yml: hardened services, only its Caddy
                        publishes 80/443, the receiver runs --plain-http, no production network
  deploy-scripts        every shell script under deploy/ is executable and parses (bash -n)
--live --image REF additionally starts the topology with deploy/compose.smoke.yml (Caddy on an
ephemeral loopback 443 with its internal CA, HOOKRELAY_PUBLIC_HOST=localhost, generated secrets)
as a uniquely named project, asserts the runtime properties below, and always removes the project
with its volumes:
  live-readiness-not-init-server
                              before the stack starts: a container of the PostgreSQL image whose
                              initialisation script blocks; while its temporary server runs, the
                              v0.1.0 socket check passes and the health check of compose.prod.yml
                              fails; after the release the health check passes on the permanent server
  live-stack-healthy          every service running; backend, PostgreSQL and RabbitMQ healthy
  live-fresh-start            on the new, empty volumes (PostgreSQL ran its initialisation): no
                              container restarted, the backend log has no HikariCP, Flyway or JDBC
                              connection failure, and the backend started after the permanent server
                              listened on TCP
  live-published-ports        only Caddy has a host binding (the loopback 443); 8080, 9090, 5432,
                              5672 and 15672 have none
  live-tls-401-hsts           GET /v1/endpoints over TLS verified for localhost against Caddy's CA:
                              401 with HSTS, nosniff, no-referrer, no Server or Via header
  live-edge-hides-management  /actuator, /actuator/health[/liveness|/readiness], /prometheus, /info
                              answer 404 at the edge
  live-liveness-unpublished   the liveness probe answers 200 inside the backend container and 9090
                              has no host binding (that only Caddy may open it over edge is the
                              host policy's job, proved by deploy/egress/verify-egress.sh)
  live-read-only              touch /app/probe fails in the backend, /tmp is writable, and every
                              container has a read-only root filesystem
  live-prod-profile           the backend log says the prod profile is active
  live-secrets-as-files       the backend's /run/secrets holds the three files and the key-ring
                              directory, rendered by deploy/bin/render-secrets.sh; no generated secret
                              value appears in docker inspect of any container; the running backend's
                              environment has no variable that rule secret-in-environment refuses
  live-least-privilege        the PostgreSQL application role is no superuser, owns the database
                              and ran the migrations; RabbitMQ has only the tag-less application user
                              with ^hookrelay\\. permissions
  live-ingest-through-edge    an event posted through Caddy is accepted (202) and fanned out through
                              RabbitMQ; a spoofed X-Forwarded-Prefix does not reach the application
  live-broker-policies        rabbitmqctl import_definitions applies the two queue policies
  live-no-secrets-in-logs     no generated secret or the API key appears in any container log
Each assertion prints [PASS]/[FAIL]; the first failure stops the run and the rest are listed as NOT
VERIFIED. Secret values are generated per run, kept in mode-0444 files of a 0700 temporary directory
and never printed.
"""
import argparse
import base64
import hashlib
import http.client
import importlib.util
import json
import os
import re
import secrets
import shlex
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import uuid
from collections import namedtuple
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEPLOY = ROOT / 'deploy'
COMPOSE_FILE = DEPLOY / 'compose.prod.yml'
SMOKE_FILE = DEPLOY / 'compose.smoke.yml'
ENV_EXAMPLE = DEPLOY / '.env.prod.example'
CADDYFILE = DEPLOY / 'caddy' / 'Caddyfile'
SMOKE_CADDYFILE = DEPLOY / 'caddy' / 'Caddyfile.smoke'
SITE_SNIPPET = 'hookrelay-site.caddy'
EGRESS_POLICY = DEPLOY / 'egress' / 'hookrelay-egress.nft'
STAGING_COMPOSE = DEPLOY / 'staging-receiver' / 'compose.yml'
STAGING_ENV_EXAMPLE = DEPLOY / 'staging-receiver' / '.env.example'

Violation = namedtuple('Violation', 'rule detail')

RULES = ('published-ports', 'internal-networks', 'static-addresses', 'service-networks',
         'secret-in-environment', 'secret-files', 'backend-hardening', 'container-hardening',
         'image-digest', 'postgres-logging', 'postgres-readiness', 'caddy-edge', 'egress-policy',
         'staging-receiver', 'deploy-scripts')

# The topology the host policy keys on (deploy/compose.prod.yml header).
NETWORKS = {
    'ingress': {'internal': False, 'subnet': '172.27.0.0/24', 'bridge': 'hr-ingress'},
    'edge': {'internal': True, 'subnet': '172.30.0.0/24', 'bridge': 'hr-edge'},
    'data': {'internal': True, 'subnet': '172.29.0.0/24', 'bridge': 'hr-data'},
    'egress': {'internal': False, 'subnet': '172.28.0.0/24', 'bridge': 'hr-egress'},
    'backup': {'internal': False, 'subnet': '172.31.0.0/24', 'bridge': 'hr-backup'},
}
ADDRESSES = {
    'caddy': {'ingress': '172.27.0.10', 'edge': '172.30.0.10'},
    'backend': {'edge': '172.30.0.20', 'data': '172.29.0.20', 'egress': '172.28.0.20'},
    'postgres': {'data': '172.29.0.10', 'backup': '172.31.0.10'},
    'rabbitmq': {'data': '172.29.0.11'},
}
CADDY_PORTS = {(80, 'tcp'), (443, 'tcp'), (443, 'udp')}
IPV4_ANY = '0.0.0.0'
EDGE_PORTS = frozenset({'80', '443'})
KEYRING_SECRET = 'hookrelay.signing.decryption-keys'
BACKEND_SECRETS = ('hookrelay.signing.encryption-key', KEYRING_SECRET, 'spring.datasource.password',
                   'spring.rabbitmq.password')
RENDER_SECRETS = DEPLOY / 'bin' / 'render-secrets.sh'
FORBIDDEN_ENVIRONMENT = frozenset({
    'SIGNING_ENCRYPTION_KEY', 'SPRING_DATASOURCE_PASSWORD', 'SPRING_RABBITMQ_PASSWORD',
    'POSTGRES_PASSWORD', 'RABBITMQ_DEFAULT_PASS', 'RABBITMQ_DEFAULT_PASS_FILE',
    'HOOKRELAY_DEV_API_KEY', 'SPRING_APPLICATION_JSON'})
SECRET_NAME = re.compile(r'(PASS|SECRET|TOKEN|CREDENTIAL|(^|_)KEY($|_))')
# Variables whose name matches SECRET_NAME but whose value is not secret.
NOT_SECRET = frozenset({'SIGNING_KEY_VERSION'})
# Relaxed binding of hookrelay.signing.* from the environment (HOOKRELAY_SIGNING_ENCRYPTIONKEY,
# HOOKRELAY_SIGNING_DECRYPTIONKEYS_<V>, HOOKRELAY_SIGNING_KEYVERSION, ...). Such a variable outranks
# the rendered configuration-tree file (SigningPropertiesBindingTest), so it would put the master key
# into docker inspect or silently replace a file or a placeholder. Matched after relaxed_name().
RELAXED_SIGNING = re.compile(r'^HOOKRELAY_SIGNING($|_)')
OPERATOR_SWITCHES = ('FANOUT_ENABLED', 'DELIVERY_DISPATCHER_ENABLED')
# One-shot jobs of a master-key rotation (remediation step R8.4); false unless the runbook says so.
ROTATION_SWITCHES = ('SIGNING_REENCRYPT_ON_STARTUP', 'SIGNING_VERIFY_ON_STARTUP')
MIN_STOP_GRACE_SECONDS = 30
PINNED_IMAGE = re.compile(r'^[a-z0-9][a-z0-9._/:-]*@sha256:[0-9a-f]{64}$')
APPLICATION_BODY_CAP = 270_336
BOGONS_V4 = ('0.0.0.0/8', '10.0.0.0/8', '100.64.0.0/10', '127.0.0.0/8', '169.254.0.0/16',
             '172.16.0.0/12', '192.0.0.0/24', '192.0.2.0/24', '192.88.99.0/24', '192.168.0.0/16',
             '198.18.0.0/15', '198.51.100.0/24', '203.0.113.0/24', '224.0.0.0/4', '240.0.0.0/4')


# ==================== COMPOSE POLICY (pure; scripts/test_verify_compose_prod.py) ====================

def parse_duration(text):
    """Seconds of a Go/Compose duration such as 30s, 1m0s or 1h0m0s."""
    parts = re.findall(r'(\d+(?:\.\d+)?)(ms|h|m|s)', str(text))
    if not parts or ''.join(number + unit for number, unit in parts) != str(text):
        raise ValueError(f'not a duration: {text!r}')
    scale = {'h': 3600, 'm': 60, 's': 1, 'ms': 0.001}
    total = sum(float(number) * scale[unit] for number, unit in parts)
    return int(total) if total == int(total) else total


def environment_of(service):
    environment = service.get('environment') or {}
    if isinstance(environment, list):
        return dict(item.split('=', 1) if '=' in item else (item, None) for item in environment)
    return environment


def memory_limit(service):
    limits = ((service.get('deploy') or {}).get('resources') or {}).get('limits') or {}
    value = limits.get('memory') or service.get('mem_limit')
    try:
        return int(value) if value is not None else None
    except ValueError:
        return None


def has_capability_free_profile(service):
    return ('ALL' in (service.get('cap_drop') or []) and not service.get('cap_add')
            and 'no-new-privileges:true' in (service.get('security_opt') or []))


def check_ports(config):
    found = []
    for name, service in config.get('services', {}).items():
        for namespace in ('network_mode', 'pid', 'ipc'):
            if service.get(namespace) == 'host':
                found.append(Violation('published-ports', f'{name} uses the host {namespace}'))
        ports = service.get('ports') or []
        if name != 'caddy':
            if ports:
                found.append(Violation('published-ports', f'{name} publishes {ports}'))
            continue
        published = {(int(port.get('target')), port.get('protocol', 'tcp')) for port in ports}
        same = all(str(port.get('published')) == str(port.get('target')) for port in ports)
        if published != CADDY_PORTS or len(ports) != len(CADDY_PORTS) or not same:
            found.append(Violation('published-ports',
                                   f'caddy publishes {sorted(published)}, expected 80/tcp, 443/tcp, 443/udp'))
        # Without host_ip 0.0.0.0 Docker also listens on [::] through docker-proxy: a second path
        # into Caddy, through the host's input chain instead of Docker's DNAT and the forward chain.
        other = sorted({str(port.get('host_ip', '')) for port in ports} - {IPV4_ANY})
        if other:
            found.append(Violation('published-ports',
                                   f'caddy publishes on host addresses {other}, expected {IPV4_ANY} only (IPv4)'))
    return found


def check_networks(config):
    found = []
    networks = config.get('networks') or {}
    for name, expected in NETWORKS.items():
        network = networks.get(name)
        if network is None:
            found.append(Violation('internal-networks', f'network {name} is missing'))
            continue
        if bool(network.get('internal')) != expected['internal']:
            found.append(Violation('internal-networks',
                                   f'network {name} internal={bool(network.get("internal"))}, '
                                   f'expected {expected["internal"]}'))
        if network.get('enable_ipv6'):
            found.append(Violation('internal-networks', f'network {name} has IPv6 enabled'))
        subnets = [item.get('subnet') for item in ((network.get('ipam') or {}).get('config') or [])]
        if subnets != [expected['subnet']]:
            found.append(Violation('internal-networks', f'network {name} subnets {subnets}, expected {expected["subnet"]}'))
        bridge = (network.get('driver_opts') or {}).get('com.docker.network.bridge.name')
        if bridge != expected['bridge'] or network.get('driver', 'bridge') != 'bridge':
            found.append(Violation('internal-networks', f'network {name} bridge {bridge!r}, expected {expected["bridge"]}'))
    for name in sorted(set(networks) - set(NETWORKS)):
        found.append(Violation('internal-networks', f'unexpected network {name}'))
    for service, attachments in ADDRESSES.items():
        joined = (config.get('services', {}).get(service) or {}).get('networks') or {}
        if set(joined) != set(attachments):
            found.append(Violation('service-networks', f'{service} joins {sorted(joined)}, expected {sorted(attachments)}'))
        for network, address in attachments.items():
            actual = (joined.get(network) or {}).get('ipv4_address')
            if actual != address:
                found.append(Violation('static-addresses', f'{service} on {network} has {actual}, expected {address}'))
    return found


def relaxed_name(variable):
    """The name as Spring's relaxed binding reads it: upper case, dots and dashes as underscores."""
    return re.sub(r'[.-]', '_', variable.upper())


def secret_variables(variables):
    """The variable names that rule secret-in-environment refuses, in their given order."""
    refused = []
    for variable in variables:
        upper = variable.upper()
        secret_like = SECRET_NAME.search(upper) and not upper.endswith('_FILE') and upper not in NOT_SECRET
        if upper in FORBIDDEN_ENVIRONMENT or secret_like or RELAXED_SIGNING.match(relaxed_name(variable)):
            refused.append(variable)
    return refused


def check_secrets(config):
    found = []
    for name, service in config.get('services', {}).items():
        for variable in secret_variables(environment_of(service)):
            found.append(Violation('secret-in-environment', f'{name} sets {variable} in its environment'))
    backend = config.get('services', {}).get('backend') or {}
    targets = {item.get('target') for item in backend.get('secrets') or []}
    for secret in BACKEND_SECRETS:
        if f'/run/secrets/{secret}' not in targets:
            found.append(Violation('secret-files', f'backend does not mount /run/secrets/{secret}'))
    postgres = config.get('services', {}).get('postgres') or {}
    mounted = {item.get('target') for item in postgres.get('secrets') or []}
    for variable, value in environment_of(postgres).items():
        if variable.endswith('PASSWORD_FILE') and value not in mounted:
            found.append(Violation('secret-files', f'postgres {variable}={value} is not a mounted secret'))
    if 'POSTGRES_PASSWORD_FILE' not in environment_of(postgres):
        found.append(Violation('secret-files', 'postgres has no POSTGRES_PASSWORD_FILE'))
    for name, secret in (config.get('secrets') or {}).items():
        if not secret.get('file'):
            found.append(Violation('secret-files', f'secret {name} is not file-based'))
    return found


def check_backend(config):
    found = []
    backend = config.get('services', {}).get('backend')
    if backend is None:
        return [Violation('backend-hardening', 'no backend service')]

    def problem(detail):
        found.append(Violation('backend-hardening', detail))

    if backend.get('read_only') is not True:
        problem('backend root filesystem is writable')
    if not has_capability_free_profile(backend):
        problem('backend must drop ALL capabilities, add none, and set no-new-privileges:true')
    if backend.get('privileged'):
        problem('backend is privileged')
    if not any(str(entry).split(':', 1)[0] == '/tmp' for entry in backend.get('tmpfs') or []):
        problem('backend has no /tmp tmpfs')
    if memory_limit(backend) is None:
        problem('backend has no memory limit')
    try:
        grace = parse_duration(backend.get('stop_grace_period', '10s'))
    except ValueError:
        grace = 0
    if grace < MIN_STOP_GRACE_SECONDS:
        problem(f'backend stop_grace_period is {backend.get("stop_grace_period", "10s (default)")}, '
                f'expected >= {MIN_STOP_GRACE_SECONDS}s')
    environment = environment_of(backend)
    if environment.get('SPRING_PROFILES_ACTIVE') != 'prod':
        problem(f'backend SPRING_PROFILES_ACTIVE is {environment.get("SPRING_PROFILES_ACTIVE")!r}, expected prod')
    for switch in OPERATOR_SWITCHES + ROTATION_SWITCHES:
        if environment.get(switch) not in ('true', 'false'):
            problem(f'backend {switch} is {environment.get(switch)!r}, expected true or false')
    if (environment.get('LOGGING_STRUCTURED_FORMAT_CONSOLE') or 'ecs') != 'ecs':
        problem('backend logs are not ECS JSON')
    for variable in ('JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', 'JAVA_OPTS'):
        if 'trustStore' in (environment.get(variable) or ''):
            problem(f'backend {variable} overrides the JDK trust store')
    if (backend.get('user') or '').split(':', 1)[0] in ('0', 'root'):
        problem('backend runs as root')
    return found


def check_containers(config):
    found = []
    for name, service in config.get('services', {}).items():
        def problem(detail, service_name=name):
            found.append(Violation('container-hardening', f'{service_name} {detail}'))

        if service.get('read_only') is not True:
            problem('root filesystem is writable')
        if not has_capability_free_profile(service):
            problem('must drop ALL capabilities, add none, and set no-new-privileges:true')
        if service.get('privileged'):
            problem('is privileged')
        if memory_limit(service) is None:
            problem('has no memory limit')
        options = (service.get('logging') or {}).get('options') or {}
        if (service.get('logging') or {}).get('driver') != 'json-file' or not options.get('max-size') or not options.get('max-file'):
            problem('has no bounded json-file logging (max-size, max-file)')
        if service.get('restart') not in ('unless-stopped', 'always'):
            problem(f'restart policy is {service.get("restart")!r}')
        if name != 'backend' and (service.get('user') or '0').split(':', 1)[0] in ('0', 'root'):
            problem('runs as root')
    return found


def check_images(config):
    return [Violation('image-digest', f'{name} image {service.get("image")!r} is not pinned by digest')
            for name, service in config.get('services', {}).items()
            if not PINNED_IMAGE.match(service.get('image') or '')]


def check_postgres(config):
    command = ' '.join((config.get('services', {}).get('postgres') or {}).get('command') or [])
    return [Violation('postgres-logging', f'postgres command lacks {setting}')
            for setting in ('log_parameter_max_length=0', 'log_parameter_max_length_on_error=0')
            if setting not in command]


# Shell syntax the readiness rule cannot reason about: lists and pipelines (; & && | ||), redirections,
# subshells, command substitution and line breaks. A CMD-SHELL check that uses any of them is refused,
# because "pg_isready -h 127.0.0.1 || true" would pass whatever the server does.
SHELL_CONTROL = re.compile(r'[;&|<>()`\n]|\$\(')
# libpq settings in the container environment that redirect a client command line which names
# -h 127.0.0.1 (a numeric address for the host, a connection service file).
LIBPQ_REDIRECTS = ('PGHOSTADDR', 'PGSERVICE', 'PGSERVICEFILE')
POSTGRES_PORT = '5432'


def healthcheck_command(test):
    """The argument list of a Compose healthcheck test (CMD, or a CMD-SHELL string without shell
    control syntax), or []."""
    test = list(test or [])
    if test[:1] == ['CMD']:
        return test[1:]
    if test[:1] == ['CMD-SHELL'] and len(test) == 2 and not SHELL_CONTROL.search(test[1]):
        return shlex.split(test[1])
    return []


def option_value(arguments, short, long):
    """The value of a libpq client option (-p 5432, -p5432, --port 5432, --port=5432), or None."""
    for index, argument in enumerate(arguments):
        if argument in (short, long) and index + 1 < len(arguments):
            return arguments[index + 1]
        if argument.startswith(long + '='):
            return argument.split('=', 1)[1]
        if argument.startswith(short) and len(argument) > len(short) and not argument.startswith('--'):
            return argument[len(short):]
    return None


def tcp_host(arguments):
    """The --host/-h value of a libpq client command line (pg_isready, psql), or None."""
    return option_value(arguments, '-h', '--host')


def check_readiness(config):
    """PostgreSQL is ready only when its permanent server answers over TCP on 127.0.0.1:5432
    (v0.1.1). The official entrypoint runs the initialisation scripts on a temporary server with
    listen_addresses='', which answers on the Unix socket only: a socket check reports that server
    ready. The check must be one plain psql or pg_isready command whose host and port the rule can
    read: no shell control syntax, no connection string, nothing in the environment that moves it."""
    services = config.get('services', {})
    postgres = services.get('postgres') or {}
    healthcheck = postgres.get('healthcheck') or {}
    test = healthcheck.get('test')
    environment = environment_of(postgres)
    arguments = healthcheck_command(test)
    found = []

    def problem(detail):
        found.append(Violation('postgres-readiness', detail))

    if healthcheck.get('disable'):
        problem('postgres health check is disabled (disable: true runs no check, whatever test says)')
    if not arguments or os.path.basename(arguments[0]) not in ('psql', 'pg_isready'):
        problem(f'postgres health check {test!r} is not one psql or pg_isready command without shell control syntax')
    else:
        if tcp_host(arguments) != '127.0.0.1':
            problem(f'postgres health check uses host {tcp_host(arguments)!r}, expected TCP to 127.0.0.1 '
                    '(the Unix socket also answers for the temporary initialisation server)')
        port = option_value(arguments, '-p', '--port')
        if port is not None and port != POSTGRES_PORT:
            problem(f'postgres health check uses port {port!r}, expected {POSTGRES_PORT}')
        database = option_value(arguments, '-d', '--dbname') or ''
        if '=' in database or '://' in database:
            problem('postgres health check passes a connection string as the database, which can override host and port')
    if str(environment.get('PGPORT', POSTGRES_PORT)) != POSTGRES_PORT:
        problem(f'postgres sets PGPORT={environment.get("PGPORT")}: the server and the health check would leave '
                f'{POSTGRES_PORT}, where the backend connects')
    for variable in LIBPQ_REDIRECTS:
        if variable in environment:
            problem(f'postgres sets {variable}, which can send the health check somewhere other than 127.0.0.1')
    condition = (((services.get('backend') or {}).get('depends_on') or {}).get('postgres') or {}).get('condition')
    if condition != 'service_healthy':
        problem(f'backend depends on postgres with {condition!r}, expected service_healthy')
    return found


def check_config(config):
    """Every compose-level rule; returns the list of violations (empty = compliant)."""
    return (check_ports(config) + check_networks(config) + check_secrets(config) + check_backend(config)
            + check_containers(config) + check_images(config) + check_postgres(config)
            + check_readiness(config))


# ==================== CADDYFILE ====================

def strip_comments(text):
    return '\n'.join(re.sub(r'(^|\s)#.*$', '', line) for line in text.splitlines())


def resolve_imports(text, read):
    """Inlines `import <path>` lines; read(path) returns the imported file's text."""
    lines = []
    for line in strip_comments(text).splitlines():
        match = re.match(r'^\s*import\s+(\S+)\s*$', line)
        lines.extend(resolve_imports(read(match.group(1)), read).splitlines() if match else [line])
    return '\n'.join(lines)


def size_bytes(text):
    match = re.fullmatch(r'(\d+)\s*(B|KB|KiB|MB|MiB|GB|GiB)?', text, re.IGNORECASE)
    if not match:
        return None
    units = {'b': 1, 'kb': 1000, 'kib': 1024, 'mb': 1000 ** 2, 'mib': 1024 ** 2, 'gb': 1000 ** 3,
             'gib': 1024 ** 3}
    return int(match.group(1)) * units[(match.group(2) or 'b').lower()]


def global_options_block(body):
    """Return the leading Caddyfile global options `{ ... }` block, or empty string."""
    stripped = body.lstrip()
    if not stripped.startswith('{'):
        return ''
    depth = 0
    for index, char in enumerate(stripped):
        if char == '{':
            depth += 1
        elif char == '}':
            depth -= 1
            if depth == 0:
                return stripped[:index + 1]
    return ''


def log_filter_blocks(text):
    """Extract top-level `log ... { ... }` blocks by brace matching."""
    blocks = []
    for match in re.finditer(r'^\s*log(?:\s+default)?\s*\{', text, re.MULTILINE):
        start = match.end() - 1
        depth = 0
        for index in range(start, len(text)):
            if text[index] == '{':
                depth += 1
            elif text[index] == '}':
                depth -= 1
                if depth == 0:
                    blocks.append(text[match.start():index + 1])
                    break
    return blocks


def caddy_redacts_secrets(block):
    return (re.search(r'\bformat\s+filter\b', block) is not None
            and re.search(r'\bwrap\s+json\b', block) is not None
            and all(re.search(rf'request>headers>{header}\s+delete\b', block) is not None
                    for header in ('X-Api-Key', 'Authorization', 'Proxy-Authorization', 'Cookie')))


def check_caddyfile(text):
    """Edge rules of an effective (imports resolved) production Caddyfile."""
    found = []
    body = strip_comments(text)

    def require(condition, detail):
        if not condition:
            found.append(Violation('caddy-edge', detail))

    matchers = {name: paths.split() for name, paths in re.findall(r'@(\w+)\s+path\s+([^\n{]+)', body)}
    blocked = [name for name, paths in matchers.items()
               if '/actuator/*' in paths and '/actuator' in paths
               and re.search(rf'^\s*respond\s+@{name}\s+404\s*$', body, re.MULTILINE)]
    require(blocked, 'no "respond @<matcher> 404" for a path matcher covering /actuator and /actuator/*')
    hsts = re.search(r'Strict-Transport-Security\s+"?max-age=(\d+)', body)
    require(hsts and int(hsts.group(1)) >= 31_536_000, 'no Strict-Transport-Security with max-age >= 31536000')
    require(re.search(r'X-Content-Type-Options\s+"?nosniff', body), 'no X-Content-Type-Options nosniff')
    require(re.search(r'Referrer-Policy\s+"?no-referrer', body), 'no Referrer-Policy no-referrer')
    require(re.search(r'^\s*-Server\s*$', body, re.MULTILINE), 'the Server banner is not removed')
    cap = re.search(r'request_body\s*\{[^}]*max_size\s+(\S+)', body)
    size = size_bytes(cap.group(1)) if cap else None
    require(size is not None and APPLICATION_BODY_CAP <= size <= 1024 ** 2,
            f'request_body max_size must lie between the application cap ({APPLICATION_BODY_CAP} bytes) and 1MB')
    for setting in ('read_body', 'read_header', 'idle'):
        require(re.search(rf'timeouts\s*\{{[^}}]*\b{setting}\s+\S+', body), f'servers timeouts lack {setting}')
    require(re.search(r'max_header_size\s+\S+', body), 'servers max_header_size is not set')
    require(re.search(r'^\s*admin\s+off\s*$', body, re.MULTILINE), 'the admin API is not off')
    upstreams = re.findall(r'reverse_proxy\s+([^\s{]+)', body)
    require(upstreams == ['backend:8080'], f'reverse_proxy upstreams {upstreams}, expected only backend:8080')
    for header in ('X-Forwarded-Prefix', 'Forwarded'):
        require(re.search(rf'header_up\s+-{header}\s*$', body, re.MULTILINE),
                f'client {header} is not removed before proxying')
    global_block = global_options_block(body)
    require(any(caddy_redacts_secrets(block) for block in log_filter_blocks(global_block)),
            'the global log options do not redact X-Api-Key and credentials (default error log)')
    site_body = body[body.find(global_block) + len(global_block):] if global_block else body
    require(any(caddy_redacts_secrets(block) for block in log_filter_blocks(site_body)),
            'the site log does not redact X-Api-Key and credentials')
    return found


def check_smoke_caddyfile(prod_text, smoke_text):
    found = []
    for name, text in (('Caddyfile', prod_text), ('Caddyfile.smoke', smoke_text)):
        if not re.search(rf'^\s*import\s+/etc/caddy/{re.escape(SITE_SNIPPET)}\s*$', strip_comments(text), re.MULTILINE):
            found.append(Violation('caddy-edge', f'{name} does not import the shared {SITE_SNIPPET}'))
    if not any(caddy_redacts_secrets(block)
               for block in log_filter_blocks(global_options_block(strip_comments(smoke_text)))):
        found.append(Violation('caddy-edge', 'Caddyfile.smoke global log does not redact X-Api-Key and credentials'))
    if re.search(r'^\s*tls\s+internal', strip_comments(prod_text), re.MULTILINE):
        found.append(Violation('caddy-edge', 'the production Caddyfile uses tls internal'))
    return found


# ==================== EGRESS POLICY ====================

def nft_set(text, name):
    match = re.search(rf'set\s+{name}\s*\{{.*?elements\s*=\s*\{{([^}}]*)\}}', text, re.DOTALL)
    return {item.strip() for item in match.group(1).replace('\n', ',').split(',') if item.strip()} if match else set()


def nft_chain(text, name):
    match = re.search(rf'chain\s+{name}\s*\{{(.*?)\n\s*\}}', text, re.DOTALL)
    return strip_comments(match.group(1)) if match else ''


def check_egress_policy(text):
    found = []

    def require(condition, detail):
        if not condition:
            found.append(Violation('egress-policy', detail))

    require(re.search(r'table\s+inet\s+hookrelay_egress\s*\{', text), 'no table inet hookrelay_egress')
    require(re.search(r'hook\s+forward\s+priority\s+-10\s*;\s*policy\s+accept', text),
            'the forward chain is not at priority -10 with policy accept')
    missing = sorted(set(BOGONS_V4) - nft_set(text, 'bogons_v4'))
    require(not missing, f'bogons_v4 lacks {missing}')
    forward = nft_chain(text, 'forward')
    require(re.search(r'iifname\s+"hr-egress"\s+jump\s+from_egress', forward), 'hr-egress is not filtered')
    require(re.search(r'iifname\s+"hr-data"\s+jump\s+from_data', forward), 'hr-data is not filtered')
    require(re.search(r'iifname\s+"hr-backup"\s+jump\s+from_backup', forward), 'hr-backup egress is not filtered')
    require(re.search(r'oifname\s+"hr-backup"\s+ct\s+state\s+new\b.*\bdrop\b', forward),
            'new inbound connections into hr-backup are not dropped')
    egress = nft_chain(text, 'from_egress')
    require(re.search(r'^\s*meta\s+nfproto\s+ipv6\b.*\bdrop\s*$', egress, re.MULTILINE),
            'IPv6 from the egress bridge is not dropped')
    require(re.search(r'ip\s+saddr\s+!=\s+172\.28\.0\.0/24\b.*\bdrop', egress), 'egress source subnet is not enforced')
    require(re.search(r'ip\s+daddr\s+@bogons_v4\b.*\bdrop', egress), 'egress does not drop special-purpose destinations')
    accepted_ports = re.findall(r'^\s*tcp\s+dport\s+(\S.*?)\s+accept\s*$', egress, re.MULTILINE)
    require(accepted_ports == ['443'], f'egress accepts TCP ports {accepted_ports}, expected only 443')
    require(re.search(r'^\s*(?:limit\s.*\s)?counter\b[^\n]*\bdrop\s*$', egress.strip().splitlines()[-1] if egress.strip() else '', re.MULTILINE),
            'the egress chain does not end with a drop')
    data = nft_chain(text, 'from_data')
    for address, port in (('172.29.0.10', 5432), ('172.29.0.11', 5672)):
        require(re.search(rf'ip\s+saddr\s+172\.29\.0\.20\s+ip\s+daddr\s+{re.escape(address)}\s+tcp\s+dport\s+{port}\s+accept', data),
                f'from_data does not allow the backend to {address}:{port}')
    require(data.strip().splitlines()[-1].strip().endswith('drop') if data.strip() else False,
            'the data chain does not end with a drop')
    backup = nft_chain(text, 'from_backup')
    require(re.search(r'^\s*meta\s+nfproto\s+ipv6\b.*\bdrop\s*$', backup, re.MULTILINE),
            'IPv6 from the backup bridge is not dropped')
    require(re.search(r'ip\s+saddr\s+!=\s+172\.31\.0\.10\b.*\bdrop', backup),
            'from_backup does not restrict source to PostgreSQL 172.31.0.10')
    require(re.search(r'ip\s+daddr\s+@bogons_v4\b.*\bdrop', backup),
            'from_backup does not drop special-purpose destinations')
    require(re.search(r'ip\s+daddr\s+@platform_v4\b.*\bdrop', backup),
            'from_backup does not drop the platform address')
    backup_ports = re.findall(r'^\s*tcp\s+dport\s+(\S.*?)\s+accept\s*$', backup, re.MULTILINE)
    require(backup_ports == ['443'], f'from_backup accepts TCP ports {backup_ports}, expected only 443')
    require(backup.strip().splitlines()[-1].strip().endswith('drop') if backup.strip() else False,
            'the backup chain does not end with a drop')
    backup_targets = nft_chain(text, 'backup_targets_only')
    require(re.search(r'ip\s+daddr\s+@backup_endpoints_v4\s+tcp\s+dport\s+443\s+accept', backup_targets)
            and (backup_targets.strip().splitlines()[-1].strip().endswith('drop') if backup_targets.strip() else False),
            'backup_targets_only must admit only @backup_endpoints_v4 on TCP 443 and end with a drop')
    found.extend(check_edge_admission(text))
    return found


def chain_rules(text, name):
    """The rules of a chain, one per line, with whitespace normalised."""
    return [' '.join(line.split()) for line in nft_chain(text, name).splitlines() if line.strip()]


def check_edge_admission(text):
    """Every path into Caddy passes the edge admission (decision D-07): the forward chain (Docker's
    DNAT of IPv4 clients) and the input chain (clients a Docker host listener, docker-proxy, relays)
    both jump to edge_admission before anything accepts 80/443; edge_sources_only, which the loader
    jumps to from there, admits only the edge provider's IPv4 ranges and drops everyone else."""
    found = []

    def require(condition, detail):
        if not condition:
            found.append(Violation('egress-policy', detail))

    require(re.search(r'chain\s+edge_admission\s*\{', text), 'no edge_admission chain')
    require('oifname "hr-ingress" ct state new jump edge_admission' in chain_rules(text, 'forward'),
            'new connections forwarded to Caddy do not pass the edge admission')
    rules = chain_rules(text, 'input')
    for index, rule in enumerate(rules):
        accepted = re.search(r'\b(tcp|udp|th)\s+dport\s+(.+?)\s+accept$', rule)
        if not accepted or not EDGE_PORTS & set(re.findall(r'\d+', accepted.group(2))):
            continue
        admission = f'{accepted.group(1)} dport {accepted.group(2)} jump edge_admission'
        require(accepted.group(1) != 'th' and admission in rules[:index],
                f'the input chain accepts "{rule}" without "{admission}" before it')
    sources_only = chain_rules(text, 'edge_sources_only')
    passing = [rule for rule in sources_only if re.search(r'\b(return|accept)$', rule)]
    require(passing == ['ip saddr @edge_sources_v4 return'] and sources_only[-1].endswith('drop'),
            'edge_sources_only must admit only ip saddr @edge_sources_v4 and drop every other client, IPv6 included')
    return found


def check_all(config, caddyfile, egress_policy):
    return check_config(config) + check_caddyfile(caddyfile) + check_egress_policy(egress_policy)


# ==================== STAGING RECEIVER AND SCRIPTS ====================

def check_staging_receiver(config):
    """The staging receiver project (ruling X-20): hardened like the production services, only its
    Caddy publishes 80/443, and it never joins a production network."""
    services = config.get('services') or {}
    found = [Violation('staging-receiver', violation.detail) for violation in
             check_ports(config) + check_containers(config) + check_images(config)]
    if set(services) != {'receiver', 'caddy'}:
        found.append(Violation('staging-receiver', f'services {sorted(services)}, expected caddy and receiver'))
    networks = set(config.get('networks') or {})
    if networks != {'receiver'}:
        found.append(Violation('staging-receiver', f'networks {sorted(networks)}, expected only receiver'))
    for name, service in services.items():
        joined = set(service.get('networks') or {})
        if joined != {'receiver'}:
            found.append(Violation('staging-receiver', f'{name} joins {sorted(joined)}, expected only receiver'))
    command = (services.get('receiver') or {}).get('command') or []
    if '--plain-http' not in command:
        found.append(Violation('staging-receiver', 'the receiver does not run in --plain-http mode behind Caddy'))
    return found


def check_scripts(paths, syntax_ok):
    """Every deploy/ shell script is executable and parses (syntax_ok(path) runs bash -n)."""
    found = []
    for path in paths:
        if not os.access(path, os.X_OK):
            found.append(Violation('deploy-scripts', f'{path} is not executable'))
        if not syntax_ok(path):
            found.append(Violation('deploy-scripts', f'{path} does not parse (bash -n)'))
    return found


def bash_syntax_ok(path):
    return subprocess.run(['bash', '-n', str(path)], capture_output=True).returncode == 0


# ==================== LIVE HELPERS (pure) ====================

def host_bindings(ports):
    """(port, host address, host port) of every published port in docker inspect's Ports map."""
    return [(port, binding.get('HostIp'), binding.get('HostPort'))
            for port, bindings in sorted((ports or {}).items()) for binding in bindings or []]


def profile_active(lines, profile):
    marker = f'The following 1 profile is active: "{profile}"'
    for line in lines:
        try:
            message = json.loads(line).get('message', '')
        except (ValueError, AttributeError):
            continue
        if marker in message:
            return True
    return False


# Startup failures of the database connection in the backend log (v0.1.1: the first start on the
# Azure host failed in HikariCP's connection setup and Docker restarted the backend).
CONNECTION_FAILURE = re.compile(
    r'(Default transaction isolation level detection failed|Exception during pool initialization|'
    r'PoolInitializationException|FlywaySqlUnableToConnectToDbException|Unable to obtain connection|'
    r'This connection has been closed|An I/O error occurred while sending to the backend|'
    r'Connection to \S+ refused|the database system is (starting up|shutting down))')


def connection_failures(lines):
    """The backend log lines that report a database connection failure."""
    return [line for line in lines if CONNECTION_FAILURE.search(line)]


def docker_time(text):
    """A Docker timestamp (RFC 3339, nanoseconds) as an aware datetime (verify-compose.py's parser)."""
    return load_compose_helpers().parse_instant(text.strip())


def tcp_listening_at(timestamped_lines):
    """When the permanent server listened on TCP: the Docker timestamp of the first 'listening on
    IPv4 address' line of `docker logs --timestamps` (the temporary server never listens on TCP)."""
    for line in timestamped_lines:
        stamp, _, message = line.partition(' ')
        if 'listening on IPv4 address' in message:
            return docker_time(stamp)
    return None


def find_leaks(texts, values):
    """[(secret label, text label)] for every secret value that occurs in a text."""
    return [(label, where) for label, value in values.items() if value
            for where, text in texts.items() if value in text]


# ==================== STATIC MODE ====================

def compose_command(files, env_file, project=None):
    command = ['docker', 'compose']
    if project:
        command += ['--project-name', project]
    command += ['--env-file', str(env_file)]
    for file in files:
        command += ['-f', str(file)]
    return command


EXTRA_DEPLOYMENT_VARS = ('HOOKRELAY_ARCHIVE', 'HOOKRELAY_BACKUP_AZURE_CONTAINER',
                           'HOOKRELAY_BACKUP_EGRESS_V4')


def deployment_env_variables():
    """Every interpolation variable in deploy/.env.prod.example plus Compose deployment overrides."""
    names = set(EXTRA_DEPLOYMENT_VARS)
    if ENV_EXAMPLE.is_file():
        for line in ENV_EXAMPLE.read_text(encoding='utf-8').splitlines():
            match = re.match(r'^([A-Z][A-Z0-9_]*)=', line)
            if match:
                names.add(match.group(1))
    return names


def isolated_compose_env(base_env=None, **overrides):
    """Copy base_env keeping Docker connection settings while removing deployment/Compose overrides."""
    env = dict(os.environ if base_env is None else base_env)
    for name in list(env):
        if name in deployment_env_variables() or name.startswith('COMPOSE_'):
            env.pop(name, None)
    env.update(overrides)
    return env


def resolved_config(files, env_file, secrets_dir):
    environment = isolated_compose_env(HOOKRELAY_SECRETS_DIR=str(secrets_dir))
    result = subprocess.run(compose_command(files, env_file) + ['config', '--format', 'json'],
                            check=True, text=True, capture_output=True, env=environment)
    return json.loads(result.stdout)


def secret_names():
    """The secret file names of compose.prod.yml's top-level secrets block."""
    text = COMPOSE_FILE.read_text(encoding='utf-8')
    block = text.split('\nsecrets:\n', 1)[1].split('\nvolumes:\n', 1)[0]
    return re.findall(r'^  ([A-Za-z0-9._-]+):\s*$', block, re.MULTILINE)


def caddy_reader(path):
    prefix = '/etc/caddy/'
    if not path.startswith(prefix):
        raise ValueError(f'import outside /etc/caddy: {path}')
    return (DEPLOY / 'caddy' / path[len(prefix):]).read_text(encoding='utf-8')


def run_static():
    with tempfile.TemporaryDirectory(prefix='hookrelay-prod-static-') as scratch:
        secrets_dir = Path(scratch)
        for name in secret_names():
            if name == KEYRING_SECRET:
                (secrets_dir / name).mkdir()
            else:
                (secrets_dir / name).write_text('placeholder')
        config = resolved_config([COMPOSE_FILE], ENV_EXAMPLE, secrets_dir)
    staging = json.loads(subprocess.run(
        compose_command([STAGING_COMPOSE], STAGING_ENV_EXAMPLE) + ['config', '--format', 'json'],
        check=True, text=True, capture_output=True).stdout)
    scripts = sorted(path.relative_to(ROOT) for path in DEPLOY.rglob('*.sh'))
    prod = CADDYFILE.read_text(encoding='utf-8')
    smoke = SMOKE_CADDYFILE.read_text(encoding='utf-8')
    groups = {
        'compose': check_config(config),
        'caddy': check_caddyfile(resolve_imports(prod, caddy_reader)) + check_smoke_caddyfile(prod, smoke),
        'egress': check_egress_policy(EGRESS_POLICY.read_text(encoding='utf-8')),
        'staging': check_staging_receiver(staging),
        'scripts': check_scripts([ROOT / path for path in scripts], bash_syntax_ok),
    }
    violations = [violation for group in groups.values() for violation in group]
    failing = {violation.rule for violation in violations}
    for rule in RULES:
        print(f'[{"FAIL" if rule in failing else "PASS"}] {rule}', flush=True)
    for violation in violations:
        print(f'  {violation.rule}: {violation.detail}', flush=True)
    print(f'Static policy: {len(RULES) - len(failing)} of {len(RULES)} rules pass over '
          f'{len(config["services"])} services, {len(config["networks"])} networks and '
          f'{len(config.get("secrets", {}))} file secrets of {COMPOSE_FILE.relative_to(ROOT)}, the '
          f'{len(staging["services"])} services of {STAGING_COMPOSE.relative_to(ROOT)} and '
          f'{len(scripts)} shell scripts under deploy/.', flush=True)
    return 1 if violations else 0


# ==================== LIVE MODE ====================

def load_compose_helpers():
    """Report, SmokeFailure, poll_until and redact from scripts/verify-compose.py (one implementation)."""
    location = Path(__file__).with_name('verify-compose.py')
    module_spec = importlib.util.spec_from_file_location('verify_compose', location)
    module = importlib.util.module_from_spec(module_spec)
    module_spec.loader.exec_module(module)
    return module


LIVE_ASSERTIONS = ('live-readiness-not-init-server', 'live-stack-healthy', 'live-fresh-start', 'live-published-ports', 'live-tls-401-hsts',
                   'live-edge-hides-management', 'live-liveness-unpublished', 'live-read-only',
                   'live-prod-profile', 'live-secrets-as-files', 'live-least-privilege',
                   'live-ingest-through-edge', 'live-broker-policies', 'live-no-secrets-in-logs')
SMOKE_PROJECT_ID = 'dddddddd-dddd-4ddd-8ddd-dddddddddddd'
SMOKE_ORGANIZATION_ID = 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee'
# The health check of deploy/compose.prod.yml in v0.1.0: pg_isready over the Unix socket.
SOCKET_CHECK = ('pg_isready', '-U', 'postgres', '-d', 'hookrelay')
# Holds the entrypoint's temporary initialisation server until /tmp/release-init exists (at most 120 s).
BLOCKING_INIT_SCRIPT = """#!/bin/sh
touch /tmp/init-blocked
attempt=0
while [ ! -e /tmp/release-init ]; do
	attempt=$((attempt + 1))
	[ "$attempt" -le 600 ] || exit 1
	sleep 0.2
done
"""
LIVENESS_PROBE = ("exec 3<>/dev/tcp/127.0.0.1/9090 && printf 'GET /actuator/health/liveness HTTP/1.0\\r\\n"
                  "Host: localhost\\r\\n\\r\\n' >&3 && head -n 1 <&3")


def generate_secrets(directory):
    """Fresh secrets rendered into directory by deploy/bin/render-secrets.sh from a plain store, as
    the beta host renders them (files 0444, the key ring 0555, the directory 0700). The store holds
    one synthetic retired signing key, so the key-ring directory binds through the prod profile."""
    values = {
        'hookrelay.signing.encryption-key': base64.b64encode(secrets.token_bytes(32)).decode(),
        f'{KEYRING_SECRET}.v0': base64.b64encode(secrets.token_bytes(32)).decode(),
        'spring.datasource.password': secrets.token_hex(32),
        'spring.rabbitmq.password': secrets.token_hex(32),
        'postgres-superuser-password': secrets.token_hex(32),
        # Never used for a real repository: the smoke stack starts PostgreSQL with archiving off.
        'pgbackrest-repo1-azure-key': 'si=smoke&sv=2025-11-05&sr=c&sig=' + secrets.token_hex(16),
        'pgbackrest-repo1-cipher-pass': secrets.token_urlsafe(48),
    }
    store = directory.with_name(directory.name + '-store')
    store.mkdir(mode=0o700)
    for name, content in values.items():
        path = store / name
        path.write_text(content)
        path.chmod(0o600)
    rendered = subprocess.run(['bash', str(RENDER_SECRETS), '--provider', 'file', '--source', str(store),
                               '--target', str(directory)], text=True, capture_output=True, check=False)
    shutil.rmtree(store)
    if rendered.returncode != 0:
        raise RuntimeError('render-secrets.sh failed: ' + rendered.stderr.strip()[-300:])
    return values


def smoke_env_file(path, image, secrets_dir, postgres_image):
    overrides = {'HOOKRELAY_IMAGE': image, 'HOOKRELAY_POSTGRES_IMAGE': postgres_image,
                 'HOOKRELAY_BACKUP_AZURE_ACCOUNT': 'smokebackups', 'HOOKRELAY_ARCHIVE': 'off', 'HOOKRELAY_PUBLIC_HOST': 'localhost',
                 'ACME_EMAIL': 'smoke@example.invalid', 'HOOKRELAY_SECRETS_DIR': str(secrets_dir),
                 'FANOUT_ENABLED': 'true', 'FANOUT_ROLLOUT_REVIEWED': 'true',
                 'FANOUT_ACCEPT_EVENTS_FROM': '2000-01-01T00:00:00Z',
                 'DELIVERY_DISPATCHER_ENABLED': 'false', 'RETENTION_ENABLED': 'false',
                 'HOOKRELAY_ENVIRONMENT': 'smoke'}
    lines = []
    for line in ENV_EXAMPLE.read_text(encoding='utf-8').splitlines():
        key = line.split('=', 1)[0]
        lines.append(f'{key}={overrides.pop(key)}' if key in overrides and not line.startswith('#') else line)
    lines.extend(f'{key}={value}' for key, value in overrides.items())
    path.write_text('\n'.join(lines) + '\n')
    path.chmod(0o600)


class Live:
    """The running smoke project: compose, inspect and HTTPS helpers."""

    def __init__(self, project, env_file):
        self.command = compose_command([COMPOSE_FILE, SMOKE_FILE], env_file, project)
        self.environment = isolated_compose_env()
        self.port = None
        self.cafile = None

    def compose(self, *arguments, check=True, input=None, timeout=None):
        return subprocess.run(self.command + list(arguments), check=check, text=True,
                              capture_output=True, env=self.environment, input=input, timeout=timeout)

    def container(self, service):
        return self.compose('ps', '-a', '-q', service).stdout.strip()

    def inspect(self, service):
        return json.loads(subprocess.run(['docker', 'inspect', self.container(service)], check=True,
                                         text=True, capture_output=True).stdout)[0]

    def exec(self, service, *arguments, check=False, input=None, timeout=None):
        return self.compose('exec', '-T', service, *arguments, check=check, input=input, timeout=timeout)

    def psql(self, sql, user='postgres', timeout=None):
        result = self.exec('postgres', 'psql', '-U', user, '-d', 'hookrelay', '-At', '-v',
                           'ON_ERROR_STOP=1', input=sql, timeout=timeout)
        if result.returncode != 0:
            raise RuntimeError(f'psql failed: {result.stderr.strip()[:300]}')
        return result.stdout.strip()

    def https(self, method, path, headers=None, body=None, timeout=10):
        """A TLS request through Caddy that verifies its certificate for localhost against the
        internal CA's root; returns (status, headers, body)."""
        context = ssl.create_default_context(cafile=str(self.cafile))
        raw = socket.create_connection(('127.0.0.1', self.port), timeout=timeout)
        connection = http.client.HTTPSConnection('localhost', self.port, context=context, timeout=timeout)
        connection.sock = context.wrap_socket(raw, server_hostname='localhost')
        try:
            data = None if body is None else json.dumps(body).encode()
            sent = dict(headers or {})
            if data is not None:
                sent['Content-Type'] = 'application/json'
            connection.request(method, path, body=data, headers=sent)
            response = connection.getresponse()
            return response.status, {k.lower(): v for k, v in response.getheaders()}, response.read()
        finally:
            connection.close()


def probe_init_readiness(helpers, postgres_image, health_test, name, scratch):
    """(socket check passed during the temporary server, health check passed during it, health check
    passed after the release) for a hardened container of postgres_image whose init script blocks."""
    initdb = scratch / 'initdb-blocking'
    initdb.mkdir(mode=0o755)
    (initdb / '00-block.sh').write_text(BLOCKING_INIT_SCRIPT)
    (initdb / '00-block.sh').chmod(0o755)
    # As Docker runs it: the argument list of CMD, or the CMD-SHELL string through sh -c.
    health = ['sh', '-c', health_test[1]] if list(health_test[:1]) == ['CMD-SHELL'] else list(health_test[1:])
    docker = ['docker', 'run', '--detach', '--name', name, '--user', '999:999', '--read-only', '--cap-drop', 'ALL',
              '--security-opt', 'no-new-privileges', '--network', 'none',
              '--tmpfs', '/run/postgresql:uid=999,gid=999', '--tmpfs', '/tmp',
              '--tmpfs', '/var/lib/postgresql:uid=999,gid=999', '-e', 'HOOKRELAY_ARCHIVE=off',
              '-e', 'POSTGRES_DB=hookrelay', '-e', 'POSTGRES_USER=postgres',
              '-e', 'POSTGRES_PASSWORD=' + secrets.token_hex(24),
              '-v', f'{initdb}:/docker-entrypoint-initdb.d:ro', postgres_image]

    def succeeds(*command, timeout=10):
        try:
            return subprocess.run(['docker', 'exec', name, *command], capture_output=True,
                                  timeout=timeout).returncode == 0
        except subprocess.TimeoutExpired:
            return False

    def temporary_server_up(remaining):
        timeout = helpers.call_timeout(remaining)
        return succeeds('test', '-e', '/tmp/init-blocked', timeout=timeout) and succeeds(*SOCKET_CHECK, timeout=timeout)

    def permanent_server_ready(remaining):
        return succeeds(*health, timeout=helpers.call_timeout(remaining))

    subprocess.run(docker, check=True, capture_output=True, text=True)
    try:
        if not helpers.poll_until(temporary_server_up, 120, interval=0.5):
            raise RuntimeError('the temporary initialisation server did not start within 120 s')
        socket_during = succeeds(*SOCKET_CHECK)
        # Three tries, as Compose would retry; the init script still holds the temporary server.
        health_during = any(succeeds(*health, timeout=5) for _ in range(3))
        if succeeds('test', '-e', '/tmp/release-init') or not succeeds('test', '-e', '/tmp/init-blocked'):
            raise RuntimeError('the initialisation script was not holding the temporary server')
        succeeds('touch', '/tmp/release-init')
        health_after = bool(helpers.poll_until(permanent_server_ready, 120, interval=0.5))
        return socket_during, health_during, health_after
    finally:
        subprocess.run(['docker', 'rm', '--force', '--volumes', name], capture_output=True)


def run_live(image, postgres_image):
    helpers = load_compose_helpers()
    report = helpers.Report(LIVE_ASSERTIONS)
    project = 'hookrelay-prod-smoke-' + secrets.token_hex(4)
    api_key = 'hr_live_prodsmke_' + secrets.token_hex(24)
    failed = False
    with tempfile.TemporaryDirectory(prefix='hookrelay-prod-live-') as scratch:
        temp = Path(scratch)
        temp.chmod(0o700)
        values = generate_secrets(temp / 'secrets')
        sensitive = dict(values, **{'api key': api_key})
        env_file = temp / 'env'
        smoke_env_file(env_file, image, temp / 'secrets', postgres_image)
        live = Live(project, env_file)
        try:
            health_test = json.loads(live.compose('config', '--format', 'json').stdout)['services']['postgres']['healthcheck']['test']
            socket_during, health_during, health_after = probe_init_readiness(
                helpers, postgres_image, health_test, project + '-initprobe', temp)
            report.check('live-readiness-not-init-server', socket_during and not health_during and health_after,
                         f'while the temporary initialisation server ran: v0.1.0 socket check '
                         f'{"passed" if socket_during else "failed"} (expected passed: the defect), '
                         f'compose.prod.yml health check {"passed" if health_during else "failed"} (expected failed); '
                         f'after the release on the permanent server: {"passed" if health_after else "failed"}')

            started = live.compose('up', '-d', '--wait', '--wait-timeout', '300', check=False)
            states = {service: live.inspect(service)['State'] for service in ADDRESSES}
            healthy = (started.returncode == 0 and all(state['Status'] == 'running' for state in states.values())
                       and all((states[name].get('Health') or {}).get('Status') == 'healthy'
                               for name in ('backend', 'postgres', 'rabbitmq')))
            report.check('live-stack-healthy', healthy,
                         ', '.join(f'{name} {state["Status"]}/{(state.get("Health") or {}).get("Status", "no healthcheck")}'
                                   for name, state in states.items())
                         + ('' if started.returncode == 0 else f'; up failed: {started.stderr.strip()[-300:]}'))

            inspected_start = {service: live.inspect(service) for service in ADDRESSES}
            restarts = {service: data.get('RestartCount', 0) for service, data in inspected_start.items()}
            postgres_log = live.compose('logs', '--no-color', '--no-log-prefix', '--timestamps', 'postgres').stdout.splitlines()
            backend_log = live.compose('logs', '--no-color', '--no-log-prefix', 'backend').stdout.splitlines()
            initialised = any('PostgreSQL init process complete' in line for line in postgres_log)
            listening = tcp_listening_at(postgres_log)
            backend_started = docker_time(inspected_start['backend']['State']['StartedAt'])
            failures = connection_failures(backend_log)
            report.check('live-fresh-start',
                         initialised and not any(restarts.values()) and not failures
                         and listening is not None and backend_started > listening,
                         f'empty volumes initialised: {initialised}; restart counts {restarts}; backend '
                         f'connection failures: {len(failures)}'
                         + (f' (first: {helpers.redact(failures[0], list(sensitive.values()))[:160]})' if failures else '')
                         + f'; permanent server on TCP at {listening and listening.isoformat()}, backend started '
                         f'{"%.1f s later" % (backend_started - listening).total_seconds() if listening else "(no TCP listener)"}')

            bindings = {service: host_bindings(live.inspect(service)['NetworkSettings']['Ports'])
                        for service in ADDRESSES}
            caddy_bindings = bindings.pop('caddy')
            report.check('live-published-ports',
                         not any(bindings.values()) and len(caddy_bindings) == 1
                         and caddy_bindings[0][:2] == ('443/tcp', '127.0.0.1'),
                         f'caddy {caddy_bindings}; backend, postgres, rabbitmq publish '
                         f'{[b for b in bindings.values() if b] or "nothing"} (8080, 9090, 5432, 5672, 15672 unpublished)')
            live.port = int(caddy_bindings[0][2])

            live.cafile = temp / 'caddy-root.crt'
            # helpers.poll_until passes each probe the remaining budget, which bounds its calls.
            def root_certificate(remaining):
                try:
                    result = live.exec('caddy', 'cat', '/data/caddy/pki/authorities/local/root.crt',
                                       timeout=helpers.call_timeout(remaining))
                except subprocess.TimeoutExpired:
                    return None
                return result.stdout if result.returncode == 0 and 'BEGIN CERTIFICATE' in result.stdout else None
            certificate = helpers.poll_until(root_certificate, 30, interval=0.5)
            if not certificate:
                raise RuntimeError('Caddy internal CA root not available')
            live.cafile.write_text(certificate)

            def edge_ready(remaining):
                try:
                    return live.https('GET', '/v1/endpoints', timeout=helpers.call_timeout(remaining))[0] == 401
                except (OSError, ssl.SSLError, http.client.HTTPException):
                    return False
            if not helpers.poll_until(edge_ready, 120, interval=0.5):
                raise RuntimeError('the edge did not answer 401 on /v1/endpoints within 120 s')
            status, headers, body = live.https('GET', '/v1/endpoints')
            hsts = headers.get('strict-transport-security', '')
            max_age = re.search(r'max-age=(\d+)', hsts)
            report.check('live-tls-401-hsts',
                         status == 401 and max_age is not None and int(max_age.group(1)) >= 31_536_000
                         and headers.get('www-authenticate') == 'ApiKey realm="hookrelay"'
                         and headers.get('x-content-type-options') == 'nosniff'
                         and headers.get('referrer-policy') == 'no-referrer'
                         and 'server' not in headers and 'via' not in headers,
                         f'GET https://localhost/v1/endpoints (certificate verified against the internal CA '
                         f'for localhost): HTTP {status}, Strict-Transport-Security "{hsts}", '
                         f'X-Content-Type-Options {headers.get("x-content-type-options")}, Referrer-Policy '
                         f'{headers.get("referrer-policy")}, Server {headers.get("server", "absent")}, '
                         f'Via {headers.get("via", "absent")}')

            edge = {path: live.https('GET', path)[0] for path in
                    ('/actuator/health', '/actuator/health/liveness', '/actuator/health/readiness',
                     '/actuator/prometheus', '/actuator/info', '/actuator')}
            report.check('live-edge-hides-management', all(code == 404 for code in edge.values()),
                         'at the edge: ' + ', '.join(f'{path} {code}' for path, code in edge.items()))

            inside = live.exec('backend', 'bash', '-c', LIVENESS_PROBE)
            status_line = inside.stdout.strip()
            report.check('live-liveness-unpublished',
                         re.match(r'^HTTP/1\.[01] 200\b', status_line) is not None and not bindings['backend'],
                         f'inside the backend container 127.0.0.1:9090/actuator/health/liveness: '
                         f'{status_line or inside.stderr.strip()[:120]}; 9090 has no host binding '
                         f'(on edge only Caddy may open it: host policy, not exercised here; verify-egress.sh)')

            touch = live.exec('backend', 'touch', '/app/probe')
            tmp_write = live.exec('backend', 'bash', '-c', 'echo probe > /tmp/probe && rm /tmp/probe')
            read_only = {service: live.inspect(service)['HostConfig']['ReadonlyRootfs'] for service in ADDRESSES}
            report.check('live-read-only',
                         touch.returncode != 0 and 'Read-only file system' in touch.stderr
                         and tmp_write.returncode == 0 and all(read_only.values()),
                         f'touch /app/probe in backend: "{touch.stderr.strip()}"; /tmp writable '
                         f'(tmpfs); ReadonlyRootfs {read_only}')

            logs = live.compose('logs', '--no-color', '--no-log-prefix', 'backend').stdout.splitlines()
            report.check('live-prod-profile', profile_active(logs, 'prod'),
                         'backend log: The following 1 profile is active: "prod"')

            mounted = live.exec('backend', 'ls', '/run/secrets').stdout.split()
            retired = live.exec('backend', 'ls', f'/run/secrets/{KEYRING_SECRET}').stdout.split()
            inspected = {service: json.dumps(live.inspect(service)) for service in ADDRESSES}
            refused = secret_variables(item.split('=', 1)[0] for item in live.inspect('backend')['Config']['Env'])
            report.check('live-secrets-as-files',
                         sorted(mounted) == sorted(BACKEND_SECRETS) and retired == ['v0']
                         and not find_leaks(inspected, values) and not refused,
                         f'backend /run/secrets: {sorted(mounted)}, key ring {retired} (rendered by '
                         f'render-secrets.sh); no generated secret value in docker inspect of any container; '
                         f'secret or HOOKRELAY_SIGNING_* variables in the backend environment: {refused or "none"}')

            role = live.psql("SELECT rolsuper, rolcreaterole, rolcreatedb FROM pg_roles WHERE rolname = 'hookrelay';"
                             "SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname = 'hookrelay';"
                             "SELECT count(*) > 0 FROM flyway_schema_history WHERE success;")
            users = live.exec('rabbitmq', 'rabbitmqctl', '-q', 'list_users', '--formatter', 'json').stdout
            permissions = live.exec('rabbitmq', 'rabbitmqctl', '-q', 'list_permissions', '-p', '/',
                                    '--formatter', 'json').stdout
            users = {user['user']: user['tags'] for user in json.loads(users or '[]')}
            permissions = json.loads(permissions or '[]')
            report.check('live-least-privilege',
                         role.splitlines() == ['f|f|f', 'hookrelay', 't'] and users == {'hookrelay': []}
                         and permissions == [{'user': 'hookrelay', 'configure': '^hookrelay\\.',
                                              'write': '^hookrelay\\.', 'read': '^hookrelay\\.'}],
                         f'PostgreSQL role hookrelay: not superuser, owns database hookrelay, ran the migrations; '
                         f'RabbitMQ users {users}, permissions on / {[(p["user"], p["configure"]) for p in permissions]}')

            key_hash = hashlib.sha256(api_key.encode()).hexdigest()
            live.psql(f"""INSERT INTO organizations(id, name) VALUES ('{SMOKE_ORGANIZATION_ID}', 'Smoke');
INSERT INTO projects(id, organization_id, name, environment)
VALUES ('{SMOKE_PROJECT_ID}', '{SMOKE_ORGANIZATION_ID}', 'Smoke', 'staging');
INSERT INTO api_keys(id, project_id, name, key_prefix, key_hash)
VALUES ('{uuid.uuid4()}', '{SMOKE_PROJECT_ID}', 'Smoke', 'prodsmke', '{key_hash}');""")
            authenticated = {'X-Api-Key': api_key}
            status, _, accepted = live.https('POST', '/v1/events', authenticated,
                                             {'eventType': 'smoke.prod', 'data': {'synthetic': True}})
            event_id = str(uuid.UUID(json.loads(accepted)['eventId'])) if status == 202 else None
            def fanned_out(remaining):
                try:
                    return event_id and live.psql(
                        f"SELECT count(*) FROM event_fanouts WHERE project_id = '{SMOKE_PROJECT_ID}' "
                        f"AND event_id = '{event_id}';", timeout=helpers.call_timeout(remaining)) == '1'
                except subprocess.TimeoutExpired:
                    return False
            fanout = helpers.poll_until(fanned_out, 60, interval=0.5)
            unknown = f'/v1/endpoints/{uuid.uuid4()}'
            status_404, _, problem = live.https('GET', unknown, dict(authenticated, **{
                'X-Forwarded-Prefix': '/injected', 'X-Forwarded-Host': 'attacker.example',
                'Forwarded': 'proto=http;host=attacker.example'}))
            instance = json.loads(problem or b'{}').get('instance')
            report.check('live-ingest-through-edge',
                         status == 202 and bool(fanout) and status_404 == 404 and instance == unknown,
                         f'POST /v1/events through Caddy HTTP {status}; fan-out recorded through RabbitMQ with the '
                         f'restricted user: {bool(fanout)}; spoofed X-Forwarded-Prefix stripped (404 instance '
                         f'{instance == unknown and "unprefixed" or instance})')

            imported = live.exec('rabbitmq', 'rabbitmqctl', '-q', 'import_definitions', '/etc/rabbitmq/definitions.json')
            policies = json.loads(live.exec('rabbitmq', 'rabbitmqctl', '-q', 'list_policies', '-p', '/',
                                            '--formatter', 'json').stdout or '[]')
            report.check('live-broker-policies',
                         imported.returncode == 0 and {p['name'] for p in policies} == {'hookrelay-events', 'hookrelay-dlq'},
                         f'rabbitmqctl import_definitions (as deploy/bin/deploy.sh runs it): policies '
                         f'{sorted(p["name"] for p in policies)}')

            # Force a proxy error with X-Api-Key sent so Caddy's default/error logger is also verified.
            live.compose('stop', 'backend')
            proxy_error_status, _, _ = live.https(
                'POST', '/v1/events', authenticated, {'eventType': 'smoke.proxy.error', 'data': {'synthetic': True}})

            texts = {f'{service} logs': live.compose('logs', '--no-color', service).stdout for service in ADDRESSES}
            leaks = find_leaks(texts, sensitive)
            report.check('live-no-secrets-in-logs', not leaks and proxy_error_status in (502, 503, 504),
                         f'no generated password, signing key or the API key in any container log '
                         f'(forced backend outage HTTP {proxy_error_status})'
                         + (f'; leaked: {leaks}' if leaks else ''))
        except helpers.SmokeFailure:
            failed = True
        except (AssertionError, RuntimeError, subprocess.CalledProcessError, OSError, KeyError, TypeError,
                ValueError, IndexError, http.client.HTTPException) as error:
            failed = True
            print(f'[FAIL] live: {helpers.redact(repr(error), list(sensitive.values()))[:600]}', flush=True)
        finally:
            if failed:
                tail = live.compose('logs', '--no-color', '--tail', '25', check=False).stdout
                for line in tail.splitlines():
                    print('log: ' + helpers.redact(line, list(sensitive.values()))[:300], flush=True)
                report.not_verified()
            live.compose('down', '--volumes', '--remove-orphans', '--timeout', '30', check=False)
    if failed:
        return 1
    print('Production topology live smoke passed.', flush=True)
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--live', action='store_true', help='also start the topology and assert its runtime behaviour')
    parser.add_argument('--image', default='hookrelay-review:local', help='backend image for --live')
    parser.add_argument('--postgres-image', default='hookrelay-postgres:local', help='hookrelay-postgres image for --live')
    args = parser.parse_args(argv)
    if shutil.which('docker') is None:
        print('NOT VERIFIED: docker is required', flush=True)
        return 2
    status = run_static()
    if status or not args.live:
        return status
    return run_live(args.image, args.postgres_image)


if __name__ == '__main__':
    sys.exit(main())
