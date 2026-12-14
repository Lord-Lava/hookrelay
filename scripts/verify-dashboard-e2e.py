#!/usr/bin/env python3
"""Run the dashboard's Playwright end-to-end tests against the full stack (FRONTEND_PLAN step F.3).

  python3 scripts/verify-dashboard-e2e.py --image hookrelay-review:local \\
      --keycloak-image hookrelay-keycloak:local --frontend-image hookrelay-frontend:local \\
      [--project chromium] [--project firefox] [--shard N]
  python3 scripts/verify-dashboard-e2e.py --check-shards

Starts deploy/compose.prod.yml with deploy/compose.smoke.yml and a generated receiver override as a
uniquely named project: Caddy with
its internal CA (tls internal) for api.localhost, auth.localhost and app.localhost on an ephemeral
loopback port, secrets generated per run and rendered by deploy/bin/render-secrets.sh, the realm
rendered by deploy/keycloak/bin/render-realm.py and configured by configure-realm.sh with a temporary
bootstrap administrator (the procedure of docs/runbooks/keycloak-operations.md). It then runs the
tests of frontend/e2e in the digest-pinned Playwright image of the same version as @playwright/test,
in Caddy's network namespace, so the browsers reach every *.localhost site on 127.0.0.1:443, and
Keycloak's Admin REST API on the internal edge network for the global setup's test users (a set per
browser project), with a hosts file that maps the *.localhost names to that loopback for the test
runner's own HTTP client. The override adds the webhook receiver of the delivery journeys
(FRONTEND_PLAN F.6 L; the R7.3 mechanism of scripts/verify-compose.py --e2e): scripts/smoke-receiver.py
serves HTTPS on 443 as receiver.smoke.test (/hook/ok 200, /hook/gone 410, ...) on its own internal
network with a globally routable /24 that no Docker network on the host overlaps, the backend joins that
network, trusts the run's ephemeral CA through the JVM's standard trust-store properties and runs the
dispatcher, so the backend's SSRF and TLS rules apply unchanged. A second generated override puts
scripts/keycloak-admin-fault-proxy.py between the backend's Keycloak admin client and Keycloak
(FRONTEND_PLAN F.7 J, M.3): it answers 503 to the first lookup of each deletion-pending test user,
so A.7 answers 202 DELETION_PENDING for that user, and the offboarding job waits an hour, so it does
not complete that deletion during the run. A third override, shared with verify-compose-prod.py
--live (fake_resend_override), enables transactional email as the console requires under prod
(CFG-21, docs/EMAIL_PLAN.md E3): scripts/fake-resend.py answers as api.resend.com on an internal
network with a leaf of the same ephemeral CA, the backend's Resend adapter runs unchanged and ticks
every second, and the journeys read the emailed invitation links from the fake's mailbox, mounted
read-only into the Playwright container (HOOKRELAY_E2E_MAILBOX_DIR); every emailed token joins the
log-leak check. Before the tests it inserts each
project's sixty-member paging organization (59 synthetic members and an invitation for that project's
paging user) with psql:
  phase main          every test except @backend-401, in each selected browser project
  phase backend-401   the backend recreated with an OIDC audience no dashboard token carries, so every
                      console call answers 401: the loop-breaker test (@backend-401)
--project selects a browser project of frontend/playwright.config.ts (chromium or firefox; repeat it
for both); without it the run covers both. --shard N runs only shard N's *.spec.ts files from
frontend/e2e-shards.txt; --check-shards validates that shard plan without Docker. CI runs one job
per browser and shard, each with its own stack, so the Playwright run, its expected-test count, its
JUnit suites check and the log scan hold per browser shard; only shards whose specs declare
@backend-401 tests recreate the backend for phase backend-401. The paging seed and the global
setup's test users still cover every project (the global setup requires both). A phase passes only
when Playwright exits 0 and its JUnit report has exactly the selected projects, each with the phase's
number of tests and exact spec suites (counted from the test declarations of the shard's
*.spec.ts files), and no failure, error or skipped test. Caddy's output is streamed into a
file the tests read (the access-log test). Afterwards it records evidence (the frontend's memory
from docker stats, the image size, the response headers of /organizations) and asserts that no
generated secret, test password, token or API key secret a test created (the tests append each to a
state file) reached a container log: every service's log is captured
before the backend-401 phase recreates the backend (which discards the main phase's backend log)
and again at the end, and both captures are scanned. Each Playwright container is named after the
project and removed after its phase, also when the docker CLI timed out. The project is always
removed with its volumes, and the generated secrets and test users with it; a failed removal fails
the run and names the project.

Reports (Playwright HTML report, JUnit XML, evidence) go to --report-dir, by default
frontend/build/reports/playwright/ (git-ignored; CI uploads it). The script deletes that directory
first, so it must lie below frontend/build/ or the temporary directory (tempfile.gettempdir()).
frontend/node_modules must hold the locked @playwright/test (npm ci --ignore-scripts); its version
must equal the Playwright image's. Standard library only. Exit status 0 when every check passes, 1
on a failure, 2 when a prerequisite is missing or --report-dir is outside those bounds.
"""
import argparse
import hashlib
import importlib.util
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import urllib.parse
import threading
import uuid
import xml.etree.ElementTree as ElementTree
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
FRONTEND = ROOT / 'frontend'
# The official Playwright image (Ubuntu 24.04 with the browsers of this Playwright release), pinned by
# its multi-platform index digest; its version must equal frontend/package.json's @playwright/test
# (scripts/check-stack-versions.py). Resolved 2026-12-07 (docs/dependency-review.md).
PLAYWRIGHT_IMAGE = 'mcr.microsoft.com/playwright:v1.65.2-noble@sha256:d25b33f3d4d72b7cdc149823ebe8ced8df5d9cd2ceb543cfc92e1bfac071d2e5'
PLAYWRIGHT_CLI = 'node_modules/@playwright/test/cli.js'
# The state file the tests append each API key secret they create to (frontend/e2e/support.ts
# recordCreatedSecret): the log scan looks for every one, so a secret in any container log fails the run.
CREATED_SECRETS_FILE = 'created-secrets.txt'
BACKEND_401_TAG = '@backend-401'
# The audience the backend demands in the backend-401 phase; the dashboard's tokens carry hookrelay-api.
MISMATCHED_AUDIENCE = 'hookrelay-api-e2e-mismatch'
ADMIN_USER = 'e2e-admin'
# The receiver of the delivery journeys (FRONTEND_PLAN F.6 L): its Compose service and network, and
# where the backend reads the run's trust store (the ephemeral CA's certificate only, no password).
RECEIVER_SERVICE = 'receiver'
RECEIVER_NETWORK = 'webhooks'
RECEIVER_TRUSTSTORE = '/run/e2e-receiver/truststore.p12'
# Keycloak's HTTP listener on edge, by the alias the backend and the frontend use.
KEYCLOAK_EDGE_URL = 'http://keycloak-edge:8080'
# The receiver's host name (scripts/verify-compose.py RECEIVER_HOST), which endpoints of the tests use.
RECEIVER_HOST = 'receiver.smoke.test'
# The Keycloak admin fault proxy of the deletion-pending journey (FRONTEND_PLAN F.7 J, M.3): the
# backend's admin client calls Keycloak through it, and it answers 503 to the first lookup of each
# user whose email matches FAULT_EMAILS (global-setup.ts's address of the deletionPending label),
# so A.7 answers 202 DELETION_PENDING for that user only. A fixed edge address, beside the static
# ones of deploy/compose.prod.yml and never one of them: 172.30.0.50 became Prometheus's edge address
# with ADR-040, and the clash ("Address already in use") kept Prometheus and Caddy from starting.
FAULT_SERVICE = 'keycloak-admin-fault'
FAULT_SCRIPT = ROOT / 'scripts' / 'keycloak-admin-fault-proxy.py'
FAULT_ADDRESS = '172.30.0.250'
FAULT_EMAILS = r'^e2e-[a-z]+-deletionpending-[0-9a-f]{12}@example\.test$'
DELAY_DELETE_EMAILS = r'^e2e-[a-z]+-deletiondelayed-[0-9a-f]{12}@example\.test$'
FAULT_DELAY_SECONDS = '2.8'
# The offboarding job's interval in the e2e stack: its first run is one interval after start-up, so
# with an hour (A.7's maximum) it never completes the pending deletion while the test inspects
# Keycloak; the run takes minutes.
OFFBOARDING_RETRY_INTERVAL = '1h'
ASSERTIONS = ('e2e-stack-healthy', 'e2e-realm-configured', 'e2e-paging-seeded', 'e2e-playwright-main',
              'e2e-backend-401-recreated', 'e2e-playwright-backend-401', 'e2e-no-secrets-in-logs')
JWT = re.compile(r'eyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]+')
# The forms of the secrets a test creates or reads at run time, which the harness cannot know in
# advance: a JWS (ID and access tokens), an API key, an endpoint signing secret (as written or
# percent-encoded) and an invitation token. The run's own output is redacted of them (F.7 tests
# review T9: a failed assertion printed a Caddy log line with an ID token).
SECRET_SHAPES = re.compile(JWT.pattern + r'|hr_live_[A-Za-z0-9]{12}_[A-Za-z0-9_-]{43}|whsec_[A-Za-z0-9+/%]{20,}|hri_[A-Za-z0-9_-]{43}')
# The browser projects of frontend/playwright.config.ts; each runs every test of a phase.
PROJECTS = ('chromium', 'firefox')
# Committed shard plan assigning frontend/e2e/*.spec.ts files across CI browser shards.
E2E_SHARDS_FILE = 'e2e-shards.txt'
E2E_SPEC_NAME = re.compile(r'[A-Za-z0-9._-]+\.spec\.ts')
# A test declaration of a spec file: test('<name>', [{ tag: '@backend-401' },] async ...). The
# suite's names are plain given_when_then literals; a declaration this misses makes the phase fail.
TEST_DECLARATION = re.compile(r"(?<![.\w])test\(\s*'(given\w+)'\s*,\s*(\{\s*tag:\s*'([^']+)'\s*\})?")
# Every call that declares or skips a test. A spec passes the shard check only when each of these is a
# TEST_DECLARATION, so no test can run uncounted and no spec can drop out of a shard's file filter.
TEST_CALL = re.compile(r"(?<![.\w])test(?:\.(?:skip|only|fixme|fail))?\(")
# Members seeded into each project's paging organization; the test user who accepts the seeded
# invitation is the sixtieth (FRONTEND_PLAN F.4 J, givenSixtyMembers_whenPaging_thenEachShownOnceInOrder).
PAGING_SEEDED_MEMBERS = 59
# The host names of the end-to-end stack, which the Playwright container resolves to Caddy's loopback
# listener: the browsers map them themselves (playwright.config.ts), the test runner's own HTTP client
# (APIRequestContext) reads this hosts file. Docker accepts a user-provided /etc/hosts for a container
# that joins another's network namespace (it refuses --add-host there).
E2E_HOSTS = ('app.localhost', 'auth.localhost', 'api.localhost', 'evil.localhost')


def hosts_file():
    """The /etc/hosts of the Playwright container: localhost and the e2e hosts on the loopback."""
    return f'127.0.0.1\tlocalhost {" ".join(E2E_HOSTS)}\n::1\tlocalhost\n'


def paging_seed(project, random=secrets):
    """One project's paging organization: 59 synthetic members (the first an owner) with distinct join
    times, and an open viewer invitation for the address the global setup gives that project's paging
    user. IDs, names and the token come from random hex and UUIDs only, so the SQL needs no quoting."""
    suffix = random.token_hex(4)
    members = [{'id': str(uuid.uuid4()), 'name': f'Paging member {index:02d}',
                'email': f'paging-{index:02d}-{suffix}@example.test'} for index in range(1, PAGING_SEEDED_MEMBERS + 1)]
    token = 'hri_' + random.token_urlsafe(32)[:43].ljust(43, 'A')
    return {'project': project, 'organizationId': str(uuid.uuid4()), 'organizationName': f'E2E paging {project} {suffix}',
            'invitationId': str(uuid.uuid4()), 'email': f'e2e-paging-{project}-{suffix}@example.test', 'token': token,
            'members': members}


def paging_seed_sql(seed):
    """One transaction that inserts a seed's users, organization, memberships and invitation (the token
    is stored as its lower-case SHA-256 hex, as the backend stores it)."""
    owner = seed['members'][0]['id']
    users = ',\n'.join(
        f"('{member['id']}', 'e2e-seed-{member['id']}', '{member['email']}', '{member['email']}', TRUE, "
        f"'{member['name']}', 'ACTIVE', now() - interval '2 days')" for member in seed['members'])
    memberships = ',\n'.join(
        f"('{seed['organizationId']}', '{member['id']}', '{'owner' if index == 0 else 'viewer'}', "
        f"now() - interval '1 day' + interval '1 second' * {index}, now() - interval '1 day' + interval '1 second' * {index})"
        for index, member in enumerate(seed['members']))
    token_hash = hashlib.sha256(seed['token'].encode('ascii')).hexdigest()
    return ('BEGIN;\n'
            'INSERT INTO users (id, subject, email, email_normalized, email_verified, display_name, status, created_at) VALUES\n'
            f'{users};\n'
            'INSERT INTO organizations (id, name, created_at, created_by_user_id) VALUES '
            f"('{seed['organizationId']}', '{seed['organizationName']}', now() - interval '2 days', '{owner}');\n"
            'INSERT INTO organization_memberships (organization_id, user_id, role, created_at, updated_at) VALUES\n'
            f'{memberships};\n'
            'INSERT INTO organization_invitations (id, organization_id, email_normalized, role, token_hash, created_by_user_id, '
            'created_at, expires_at) VALUES '
            f"('{seed['invitationId']}', '{seed['organizationId']}', '{seed['email']}', 'viewer', '{token_hash}', '{owner}', "
            "now(), now() + interval '1 day');\n"
            'COMMIT;\n')


# The audit paging organization of each browser project (FRONTEND_PLAN F.7 J; F.7 tests review T2 and
# T4): 55 events of one project, enough for a second page of 50 with the filter applied, then the
# other actors and the widest row of the contract. Inserted directly: an organization's console
# changes are rate-limited, and the stack has no console path for the operator and system actors.
# The test user joins as an admin through the seeded invitation, which adds two events.
AUDIT_PROJECT_EVENTS = 55
AUDIT_OTHER_EVENTS = 5
# The widest row: an actor email of 320 characters, a 48-character unknown action, a 24-character
# target type, a 64-character request ID and seven 48-character keys with 200-character values
# (the database allows 2,048 bytes of details).
AUDIT_WIDE_DETAIL_PAIRS = 7


def audit_seed(project, random=secrets):
    """One project's audit paging organization: an owner, two projects, the events and an open admin
    invitation for the address the global setup gives that project's audit paging user. IDs, names
    and the token come from random hex and UUIDs only, so the SQL needs no quoting."""
    suffix = random.token_hex(4)
    local = f'wide-{suffix}'.ljust(64, 'w')
    wide_email = local + '@' + 'd' * (320 - len(local) - 1 - len('.test')) + '.test'
    return {'project': project, 'organizationId': str(uuid.uuid4()), 'organizationName': f'E2E audit paging {project} {suffix}',
            'ownerId': str(uuid.uuid4()), 'ownerEmail': f'audit-owner-{suffix}@example.test',
            'wideActorId': str(uuid.uuid4()), 'wideActorEmail': wide_email,
            'projectId': str(uuid.uuid4()), 'projectName': f'audit-paging-{suffix}',
            'otherProjectId': str(uuid.uuid4()), 'otherProjectName': f'audit-other-{suffix}',
            'invitationId': str(uuid.uuid4()), 'email': f'e2e-audit-paging-{project}-{suffix}@example.test',
            'token': 'hri_' + random.token_urlsafe(32)[:43].ljust(43, 'A'),
            'projectTargets': [str(uuid.uuid4()) for _ in range(AUDIT_PROJECT_EVENTS)],
            'otherTargets': [str(uuid.uuid4()) for _ in range(AUDIT_OTHER_EVENTS)]}


def audit_seed_sql(seed):
    """One transaction that inserts an audit seed's users, organization, membership, projects, events
    and invitation. The project's events are the oldest, one second apart; the other actors' and the
    widest row follow, so they are on the first page."""
    org, owner, wide = seed['organizationId'], seed['ownerId'], seed['wideActorId']
    first, other = seed['projectId'], seed['otherProjectId']
    at = lambda second: f"now() - interval '2 hours' + interval '1 second' * {second}"
    rows = [f"('{uuid.uuid4()}', '{org}', '{first}', 'USER', '{owner}', 'API_KEY_CREATED', 'API_KEY', '{target}', '{{}}', NULL, {at(index)})"
            for index, target in enumerate(seed['projectTargets'])]
    base = len(rows)
    details = '{' + ', '.join(f'"k{index}' + 'x' * 46 + '": "' + 'v' * 200 + '"' for index in range(AUDIT_WIDE_DETAIL_PAIRS)) + '}'
    o1, o2, o3, o4, o5 = seed['otherTargets']
    rows += [f"('{uuid.uuid4()}', '{org}', '{other}', 'USER', '{owner}', 'API_KEY_CREATED', 'API_KEY', '{o1}', '{{}}', NULL, {at(base)})",
             f"('{uuid.uuid4()}', '{org}', '{other}', 'USER', '{owner}', 'API_KEY_REVOKED', 'API_KEY', '{o2}', '{{}}', NULL, {at(base + 1)})",
             f"('{uuid.uuid4()}', '{org}', NULL, 'SYSTEM', NULL, 'MEMBERSHIP_REMOVED', 'MEMBERSHIP', '{o3}', '{{}}', NULL, {at(base + 2)})",
             f"('{uuid.uuid4()}', '{org}', NULL, 'OPERATOR', NULL, 'ORGANIZATION_RENAMED', 'ORGANIZATION', '{org}', '{{}}', NULL, {at(base + 3)})",
             f"('{uuid.uuid4()}', '{org}', NULL, 'USER', '{wide}', '{'Z' * 48}', '{'T' * 24}', '{o4}', '{details}', '{'r' * 64}', {at(base + 4)})"]
    token_hash = hashlib.sha256(seed['token'].encode('ascii')).hexdigest()
    user = lambda identifier, email, name: (f"('{identifier}', 'e2e-seed-{identifier}', '{email}', '{email.lower()}', TRUE, '{name}', 'ACTIVE', "
                                            "now() - interval '1 day')")
    return ('BEGIN;\n'
            'INSERT INTO users (id, subject, email, email_normalized, email_verified, display_name, status, created_at) VALUES\n'
            f"{user(owner, seed['ownerEmail'], 'Audit owner')},\n{user(wide, seed['wideActorEmail'], 'Audit wide actor')};\n"
            'INSERT INTO organizations (id, name, created_at, created_by_user_id) VALUES '
            f"('{org}', '{seed['organizationName']}', now() - interval '1 day', '{owner}');\n"
            'INSERT INTO organization_memberships (organization_id, user_id, role, created_at, updated_at) VALUES '
            f"('{org}', '{owner}', 'owner', now() - interval '1 day', now() - interval '1 day');\n"
            'INSERT INTO projects (id, organization_id, name, environment, created_at, created_by_user_id) VALUES '
            f"('{first}', '{org}', '{seed['projectName']}', 'production', now() - interval '1 day', '{owner}'), "
            f"('{other}', '{org}', '{seed['otherProjectName']}', 'staging', now() - interval '1 day', '{owner}');\n"
            'INSERT INTO organization_audit_events (id, organization_id, project_id, actor_type, actor_user_id, action, target_type, '
            'target_id, details, request_id, created_at) VALUES\n' + ',\n'.join(rows) + ';\n'
            'INSERT INTO organization_invitations (id, organization_id, email_normalized, role, token_hash, created_by_user_id, '
            'created_at, expires_at) VALUES '
            f"('{seed['invitationId']}', '{org}', '{seed['email']}', 'admin', '{token_hash}', '{owner}', "
            "now(), now() + interval '1 day');\n"
            'COMMIT;\n')


def user_passwords(users):
    """{label: password} of every test user of the global setup's users file (both browser projects)."""
    found = {}
    for project, labels in (users or {}).items():
        for label, user in (labels or {}).items():
            if isinstance(user, dict) and user.get('password'):
                found[f'test user {project} {label} password'] = user['password']
    return found


def created_secrets(text):
    """{label: secret} of the secrets the tests created and recorded, API keys and endpoint signing
    secrets (the state file the tests append to, one per line), so the log scan looks for each."""
    return {f'secret {index} created by a test (an API key or a signing secret)': line.strip()
            for index, line in enumerate((text or '').splitlines(), start=1) if line.strip()}


def load_verify_compose_prod():
    """scripts/verify-compose-prod.py: the stack, secrets and HTTPS helpers (one implementation)."""
    location = Path(__file__).with_name('verify-compose-prod.py')
    module_spec = importlib.util.spec_from_file_location('verify_compose_prod', location)
    module = importlib.util.module_from_spec(module_spec)
    module_spec.loader.exec_module(module)
    return module


def image_version(reference):
    """The Playwright version of a mcr.microsoft.com/playwright:v<version>-<os>@sha256:... reference."""
    match = re.match(r'^mcr\.microsoft\.com/playwright:v([0-9]+\.[0-9]+\.[0-9]+)-[a-z]+@sha256:[0-9a-f]{64}$', reference)
    return match.group(1) if match else None


def installed_playwright(frontend):
    """The version of frontend/node_modules/@playwright/test, or None when it is not installed."""
    manifest = Path(frontend) / 'node_modules' / '@playwright' / 'test' / 'package.json'
    try:
        return json.loads(manifest.read_text(encoding='utf-8')).get('version')
    except (OSError, ValueError):
        return None


def backend_override(audience=MISMATCHED_AUDIENCE):
    """The Compose override of the backend-401 phase (a temporary file, never committed)."""
    return json.dumps({'services': {'backend': {'environment': {'HOOKRELAY_OIDC_AUDIENCE': audience}}}}, indent=2) + '\n'


def receiver_override(helpers, subnet, material, log_dir, uid_gid):
    """The Compose override (a temporary file, never committed) that adds the R7.3 receiver to the
    stack: scripts/smoke-receiver.py over HTTPS on 443 as receiver.smoke.test, non-root, read-only and
    without capabilities, on an internal network whose globally routable block the backend's address
    policy accepts unchanged; the backend joins it, trusts the run's ephemeral CA through the JVM's
    standard trust-store properties (no application property is set or relaxed) and runs the
    dispatcher. subnet is (block, receiver address, dynamic range) from verify-compose.py's
    smoke_network."""
    network, receiver_address, ip_range = subnet
    return json.dumps({
        'services': {
            'backend': {
                'environment': {
                    'DELIVERY_DISPATCHER_ENABLED': 'true',
                    'JAVA_TOOL_OPTIONS': f'-Djavax.net.ssl.trustStore={RECEIVER_TRUSTSTORE} -Djavax.net.ssl.trustStoreType=PKCS12',
                },
                'volumes': [f'{material["truststore"]}:{RECEIVER_TRUSTSTORE}:ro'],
                'networks': {RECEIVER_NETWORK: {}},
                'depends_on': {RECEIVER_SERVICE: {'condition': 'service_healthy'}},
            },
            RECEIVER_SERVICE: {
                'image': helpers.RECEIVER_IMAGE,
                'user': uid_gid,
                'command': ['python3', '/opt/receiver/smoke-receiver.py', '--cert', '/run/e2e-receiver/receiver.crt',
                            '--key', '/run/e2e-receiver/receiver.key', '--log-dir', '/var/log/receiver'],
                'volumes': [f'{helpers.RECEIVER_SCRIPT}:/opt/receiver/smoke-receiver.py:ro',
                            f'{material["cert"]}:/run/e2e-receiver/receiver.crt:ro',
                            f'{material["key"]}:/run/e2e-receiver/receiver.key:ro',
                            f'{log_dir}:/var/log/receiver'],
                'environment': {'PYTHONDONTWRITEBYTECODE': '1', 'PYTHONUNBUFFERED': '1'},
                'read_only': True,
                'cap_drop': ['ALL'],
                'security_opt': ['no-new-privileges:true'],
                'sysctls': {'net.ipv4.ip_unprivileged_port_start': '443'},
                'networks': {RECEIVER_NETWORK: {'ipv4_address': receiver_address, 'aliases': [helpers.RECEIVER_HOST]}},
                'healthcheck': {'test': ['CMD', 'python3', '-c',
                                         "import socket; socket.create_connection(('127.0.0.1', 443), 2).close()"],
                                'interval': '1s', 'timeout': '3s', 'retries': 30},
                'deploy': {'resources': {'limits': {'memory': '128m', 'pids': 128}}},
            },
        },
        'networks': {RECEIVER_NETWORK: {'driver': 'bridge', 'internal': True, 'enable_ipv6': False,
                                        'ipam': {'config': [{'subnet': network, 'ip_range': ip_range}]}}},
    }, indent=2) + '\n'


def keycloak_admin_fault_override(helpers, uid_gid):
    """The Compose override (a temporary file, never committed) of the deletion-pending journey: the
    fault proxy of scripts/keycloak-admin-fault-proxy.py on edge, non-root, read-only and without
    capabilities, in front of Keycloak's edge alias; the backend's Keycloak admin client points at
    it, and its offboarding job waits an hour. Nothing else of the backend changes: its admin client,
    CFG-16 (an http:// base URL needs a dotless internal host) and A.7's logic run unchanged."""
    return json.dumps({
        'services': {
            'backend': {
                'environment': {
                    'HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL': f'http://{FAULT_SERVICE}:8080',
                    'HOOKRELAY_CONSOLE_OFFBOARDING_RETRYINTERVAL': OFFBOARDING_RETRY_INTERVAL,
                },
                'depends_on': {FAULT_SERVICE: {'condition': 'service_healthy'}},
            },
            FAULT_SERVICE: {
                'image': helpers.RECEIVER_IMAGE,
                'user': uid_gid,
                'command': ['python3', '/opt/fault/keycloak-admin-fault-proxy.py', '--upstream', f'{KEYCLOAK_EDGE_URL.split("//", 1)[1]}',
                            # $$ is Compose's escape of a literal $ (the pattern's end anchor).
                            '--port', '8080', '--fail-once-email', FAULT_EMAILS.replace('$', '$$'),
                            '--delay-lookup-fail-delete-email', DELAY_DELETE_EMAILS.replace('$', '$$'),
                            '--fault-delay-seconds', FAULT_DELAY_SECONDS],
                'volumes': [f'{FAULT_SCRIPT}:/opt/fault/keycloak-admin-fault-proxy.py:ro'],
                'environment': {'PYTHONDONTWRITEBYTECODE': '1', 'PYTHONUNBUFFERED': '1'},
                'read_only': True,
                'cap_drop': ['ALL'],
                'security_opt': ['no-new-privileges:true'],
                'networks': {'edge': {'ipv4_address': FAULT_ADDRESS}},
                'healthcheck': {'test': ['CMD', 'python3', '-c',
                                         "import socket; socket.create_connection(('127.0.0.1', 8080), 2).close()"],
                                'interval': '1s', 'timeout': '3s', 'retries': 30},
                'deploy': {'resources': {'limits': {'memory': '64m', 'pids': 64}}},
            },
        },
    }, indent=2) + '\n'


def use_private_alerts(env_file):
    """The run's environment file with Alertmanager's private receivers (ADR-040): no SMTP relay, no
    dead man's switch, and compose.alert-private.yml's Alertmanager without the egress network. The
    renderer allows private mode on the staging host only, so the run is named staging; nothing of
    the dashboard's journeys reads the name."""
    settings = {'HOOKRELAY_ALERT_RECEIVER': 'private', 'HOOKRELAY_ENVIRONMENT': 'staging'}
    lines = []
    for line in env_file.read_text(encoding='utf-8').splitlines():
        key = line.split('=', 1)[0]
        lines.append(f'{key}={settings.pop(key)}' if key in settings and not line.startswith('#') else line)
    lines.extend(f'{key}={value}' for key, value in settings.items())
    env_file.write_text('\n'.join(lines) + '\n')


def prepare_receiver(helpers, temp, material):
    """Writes the receiver override of this run into temp and returns its path: a free /24 of
    verify-compose.py's globally routable pool (so an earlier or concurrent run's network never
    blocks this one), the ephemeral CA's leaf for receiver.smoke.test (material, whose CA the fake
    email provider's leaf shares, so the backend trusts both through one trust store), and the
    request log directory, owned by the invoking user like the receiver's process."""
    subnet = helpers.smoke_network(helpers.choose_smoke_subnet(None, helpers.docker_network_subnets()))
    log_dir = temp / 'receiver-log'
    log_dir.mkdir(mode=0o700)
    override = temp / 'compose.receiver.yml'
    override.write_text(receiver_override(helpers, subnet, material, log_dir,
                                          f'{os.getuid() or 65534}:{os.getgid() or 65534}'))
    return override


INVITATION_TOKEN = re.compile(r'hri_[A-Za-z0-9_-]{43}')


def mailbox_tokens(messages):
    """The invitation tokens in the fake provider's delivered messages, for the log-leak check."""
    return {f'emailed invitation token {index}': token
            for index, token in enumerate(sorted({token for message in messages
                                                  for part in (message.get('text') or '', message.get('html') or '')
                                                  for token in INVITATION_TOKEN.findall(part)}))}


def selected_projects(requested):
    """The browser projects to run, in the order of PROJECTS: every project when none is requested."""
    return tuple(project for project in PROJECTS if not requested or project in requested)


def parse_shard_plan(text):
    """Returns (problems, count, assignments) of frontend/e2e-shards.txt; assignments are (line, shard, spec)."""
    count = None
    assignments = []
    problems = []
    for number, raw in enumerate(text.splitlines(), start=1):
        line = raw.split('#', 1)[0].strip()
        if not line:
            continue
        fields = line.split()
        if fields[0] == 'shards' and len(fields) == 2 and fields[1].isdigit():
            if count is not None:
                problems.append(f'{E2E_SHARDS_FILE}:{number}: a second "shards" line')
            count = int(fields[1])
        elif len(fields) == 2 and fields[0].isdigit():
            assignments.append((number, int(fields[0]), fields[1]))
        else:
            problems.append(f'{E2E_SHARDS_FILE}:{number}: unreadable line "{line}"')
    if count is None:
        problems.append(f'{E2E_SHARDS_FILE}: no "shards N" line')
    elif count < 2:
        problems.append(f'{E2E_SHARDS_FILE}: "shards {count}" must be at least 2')
    return problems, count, assignments


def discover_e2e_specs(e2e_dir):
    """Returns (direct *.spec.ts filenames, nested *.spec.ts relative paths) under e2e_dir."""
    base = Path(e2e_dir)
    if not base.is_dir():
        return [], []
    direct = sorted(path.name for path in base.glob('*.spec.ts') if path.is_file())
    nested = sorted(path.relative_to(base).as_posix() for path in base.rglob('*.spec.ts') if path.parent != base)
    return direct, nested


def check_shard_plan(frontend_dir=FRONTEND):
    """Validates frontend/e2e-shards.txt against frontend/e2e/*.spec.ts; returns (problems, count, planned)."""
    root = Path(frontend_dir)
    plan_path = root / E2E_SHARDS_FILE
    e2e_dir = root / 'e2e'
    problems = []
    if not e2e_dir.is_dir():
        problems.append(f'{e2e_dir}: no e2e directory')
    if not plan_path.is_file():
        problems.append(f'{plan_path}: missing shard plan file')
        return problems, None, {}
    direct, nested = discover_e2e_specs(e2e_dir)
    if nested:
        problems.append(f'{e2e_dir}: nested *.spec.ts files are not allowed ({", ".join(nested)})')
    if e2e_dir.is_dir() and not direct:
        problems.append(f'{e2e_dir}: no *.spec.ts files found')
    for spec in direct:
        text = (e2e_dir / spec).read_text(encoding='utf-8')
        calls, declared = len(TEST_CALL.findall(text)), len(TEST_DECLARATION.findall(text))
        if declared == 0 or calls != declared:
            problems.append(f'{spec}: {declared} counted test declaration(s) of {calls} test call(s); declare every '
                            "test as test('given…', …) with single quotes, and none with test.skip, .only, "
                            '.fixme or .fail')
    parse_problems, count, assignments = parse_shard_plan(plan_path.read_text(encoding='utf-8'))
    problems.extend(parse_problems)
    if count is None or count < 2:
        return problems, count, {}
    direct_set = set(direct)
    seen = {}
    planned = {shard: [] for shard in range(1, count + 1)}
    for number, shard, spec in assignments:
        if shard < 1 or shard >= count:
            problems.append(f'{E2E_SHARDS_FILE}:{number}: shard {shard} must be in 1..{count - 1} '
                            f'(shard {count} runs every remaining spec)')
        elif not E2E_SPEC_NAME.fullmatch(spec):
            problems.append(f'{E2E_SHARDS_FILE}:{number}: "{spec}" must be a plain *.spec.ts filename')
        elif spec not in direct_set:
            problems.append(f'{E2E_SHARDS_FILE}:{number}: unknown spec "{spec}" (not in {e2e_dir})')
        elif spec in seen:
            problems.append(f'{E2E_SHARDS_FILE}:{number}: "{spec}" already assigned on line {seen[spec]}')
        else:
            seen[spec] = number
            planned[shard].append(spec)
    planned[count] = [spec for spec in direct if spec not in seen]
    ordered = {}
    for shard in range(1, count + 1):
        ordered[shard] = tuple(sorted(planned[shard]))
        if not ordered[shard]:
            problems.append(f'{E2E_SHARDS_FILE}: shard {shard} has no spec files')
        elif sum(expected_tests(e2e_dir, ordered[shard]).values()) == 0:
            problems.append(f'{E2E_SHARDS_FILE}: shard {shard} has no declared tests')
    return problems, count, ordered


def playwright_specs(specs):
    """Playwright positional CLI file filters anchored to the exact direct child spec paths."""
    return [f'e2e/{re.escape(spec)}$' for spec in specs]


def playwright_command(caddy_container, uid_gid, frontend, state, logs, output, phase, image=PLAYWRIGHT_IMAGE, *,
                       name, mailbox, projects=PROJECTS, specs=None):
    """docker run of the Playwright CLI in Caddy's network namespace, as container `name` (so it can
    be removed when the docker CLI is killed), for the browser projects `projects`. Secrets are never
    arguments or environment values: the administrator's password and the test users are files of the
    state directory, and the invitation links are read from the fake email provider's mailbox
    (read-only, docs/EMAIL_PLAN.md E3). The repository's frontend/ is mounted read-only."""
    selection = ['--grep', BACKEND_401_TAG] if phase == 'backend-401' else ['--grep-invert', BACKEND_401_TAG]
    project_arguments = [argument for project in projects for argument in ('--project', project)]
    spec_arguments = playwright_specs(specs) if specs else []
    # No --read-only: Docker cannot switch a read-only container that joins another's network namespace
    # to that namespace's DNS configuration (it remounts /etc/resolv.conf).
    return ['docker', 'run', '--rm', '--network', f'container:{caddy_container}', '--user', uid_gid, '--name', name,
            '--tmpfs', '/tmp:rw,exec,size=1g', '--shm-size', '1g', '--cap-drop', 'ALL',
            '--security-opt', 'no-new-privileges:true',
            '-v', f'{frontend}:/work:ro', '-v', f'{state}:/e2e-state', '-v', f'{logs}:/e2e-logs:ro',
            '-v', f'{state}/hosts:/etc/hosts:ro',
            '-v', f'{output}:/e2e-output', '-v', f'{mailbox}:/e2e-mailbox:ro', '-w', '/work',
            '-e', 'HOME=/tmp', '-e', 'CI=1', '-e', f'HOOKRELAY_E2E_OUTPUT_DIR=/e2e-output/{phase}',
            '-e', 'HOOKRELAY_E2E_USERS_FILE=/e2e-state/users.json', '-e', 'HOOKRELAY_E2E_PAGING_FILE=/e2e-state/paging.json',
            '-e', f'HOOKRELAY_E2E_SECRETS_FILE=/e2e-state/{CREATED_SECRETS_FILE}',
            '-e', f'HOOKRELAY_E2E_ADMIN_USER={ADMIN_USER}',
            '-e', 'HOOKRELAY_E2E_ADMIN_PASSWORD_FILE=/e2e-state/admin-password',
            '-e', f'HOOKRELAY_E2E_KEYCLOAK_URL={KEYCLOAK_EDGE_URL}', '-e', 'HOOKRELAY_E2E_CADDY_LOG=/e2e-logs/caddy.log',
            '-e', f'HOOKRELAY_E2E_RECEIVER_URL=https://{RECEIVER_HOST}', '-e', 'HOOKRELAY_E2E_MAILBOX_DIR=/e2e-mailbox',
            image, 'node', PLAYWRIGHT_CLI, 'test', '--config', 'playwright.config.ts', *project_arguments,
            *selection, *spec_arguments]


def junit_totals(path):
    """({tests, failures, errors, skipped}, the same per browser project) of a Playwright JUnit report;
    Playwright writes one testsuite per file and project, and names the project in its hostname."""
    root = ElementTree.parse(path).getroot()
    totals = {}
    for suite in root.iter('testsuite'):
        entry = totals.setdefault(suite.get('hostname') or 'unknown', {'tests': 0, 'failures': 0, 'errors': 0, 'skipped': 0})
        for case in suite.iter('testcase'):
            entry['tests'] += 1
            entry['failures'] += len(case.findall('failure'))
            entry['errors'] += len(case.findall('error'))
            entry['skipped'] += len(case.findall('skipped'))
    overall = {key: sum(entry[key] for entry in totals.values()) for key in ('tests', 'failures', 'errors', 'skipped')}
    return overall, totals


def junit_suites(path):
    """{project: sorted tuple of testsuite names that ran at least one testcase} of a Playwright JUnit report."""
    root = ElementTree.parse(path).getroot()
    suites = {}
    for suite in root.iter('testsuite'):
        project = suite.get('hostname') or 'unknown'
        name = suite.get('name') or ''
        if name and next(suite.iter('testcase'), None) is not None:
            suites.setdefault(project, set()).add(name)
    return {project: tuple(sorted(names)) for project, names in suites.items()}


def redact_output(text, values):
    """`text` without any of the known sensitive `values` (helpers' redact) and without anything of
    the form of a run-time secret (SECRET_SHAPES), for the lines the harness prints."""
    redacted = text
    for value in values:
        if value:
            redacted = redacted.replace(value, '[redacted]')
    return SECRET_SHAPES.sub('[redacted]', redacted)


def copy_redacted(stream, values, out=None):
    """Copies a process's output line by line to `out` (standard output), each line redacted."""
    target = out or sys.stdout
    for line in stream:
        target.write(redact_output(line, values))
        target.flush()


def playwright_container_name(compose_project, phase):
    """The Playwright container of a phase, named after the run's Compose project (its identifier), so
    a leftover container is traced to its run."""
    return f'{compose_project}-playwright-{phase}'


def run_playwright(command, name, values=(), timeout=1800):
    """Runs a Playwright container and returns its exit status; its output (the list reporter's
    lines, failure messages included) is printed through redact_output, so no token or secret a
    failure message might quote reaches the run's log. A timeout kills only the docker CLI, and the
    container would keep running in Caddy's network namespace, so the named container is removed
    afterwards in every case (`docker rm -f` of a container that --rm already removed only reports
    that it does not exist)."""
    process = subprocess.Popen(command, text=True, errors='replace', stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    copier = threading.Thread(target=copy_redacted, args=(process.stdout, tuple(values)), daemon=True)
    copier.start()
    try:
        return process.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait()
        raise
    finally:
        copier.join(timeout=30)
        subprocess.run(['docker', 'rm', '-f', name], text=True, capture_output=True, check=False, timeout=120)


def redact_report(path, values):
    """Rewrites a JUnit report through redact_output: it holds the failure messages too."""
    if path.is_file():
        path.write_text(redact_output(path.read_text(encoding='utf-8', errors='replace'), values), encoding='utf-8')


def phase_verdict(returncode, per_project, expected, projects=PROJECTS, *, ran_specs=None, expected_specs=None):
    """(passed, detail) of a phase: Playwright exited 0 and the JUnit report holds exactly the selected
    `projects`, each with `expected` tests (and `expected_specs` when provided) and no failure, error or skipped test."""
    problems = [] if returncode == 0 else [f'exit {returncode}']
    if sorted(per_project) != sorted(projects):
        problems.append(f'projects {sorted(per_project)} instead of {list(projects)}')
    expected_suite_names = tuple(sorted(expected_specs)) if expected_specs is not None else None
    for project, entry in sorted(per_project.items()):
        if entry['tests'] != expected:
            problems.append(f'{project} ran {entry["tests"]} tests instead of {expected}')
        if expected_suite_names is not None and ran_specs is not None:
            actual_specs = ran_specs.get(project, ())
            if actual_specs != expected_suite_names:
                problems.append(f'{project} ran specs {list(actual_specs)} instead of {list(expected_suite_names)}')
        problems += [f'{project} has {entry[key]} {key}' for key in ('failures', 'errors', 'skipped') if entry[key]]
    return not problems, '; '.join(problems) or f'{expected} test(s) in each of {", ".join(projects)}'


def _spec_phase_counts(e2e_dir, specs=None):
    """{spec_name: {'main': n, 'backend-401': m}} of the requested specs or every direct *.spec.ts."""
    base = Path(e2e_dir)
    paths = [base / name for name in specs] if specs is not None else sorted(base.glob('*.spec.ts'))
    by_spec = {}
    for path in paths:
        counts = {'main': 0, 'backend-401': 0}
        for match in TEST_DECLARATION.finditer(path.read_text(encoding='utf-8')):
            counts['backend-401' if match.group(3) == BACKEND_401_TAG else 'main'] += 1
        by_spec[path.name] = counts
    return by_spec


def expected_tests(e2e_dir, specs=None):
    """{'main': n, 'backend-401': m}: the tests each browser project runs in each phase, counted from
    the test declarations of the *.spec.ts files of e2e_dir (or `specs` when narrowed)."""
    by_spec = _spec_phase_counts(e2e_dir, specs)
    return {phase: sum(entry[phase] for entry in by_spec.values()) for phase in ('main', 'backend-401')}


def phase_specs(e2e_dir, specs, phase):
    """Sorted tuple of spec filenames among `specs` (or all direct *.spec.ts when None) with at least
    one declared test for `phase`."""
    by_spec = _spec_phase_counts(e2e_dir, specs)
    return tuple(sorted(name for name, entry in by_spec.items() if entry[phase] > 0))


def capture_logs(live, services, moment):
    """{'<service> (<moment>)': its log} for every service of the project."""
    return {f'{service} ({moment})': live.compose('logs', '--no-color', service).stdout for service in services}


def request_log_texts(directory):
    """{'receiver request log <file>': its text} of the receiver's request log directory, so the
    log scan covers what the receiver wrote besides its container log."""
    root = Path(directory)
    return {f'receiver request log {path.name}': path.read_text(encoding='utf-8', errors='replace')
            for path in sorted(root.iterdir()) if path.is_file()} if root.is_dir() else {}


def recreate_backend(live, override, services, captured):
    """Recreates the backend with the backend-401 override. The recreate discards the backend's log
    of the main phase, so every service's log is captured into `captured` first."""
    captured.update(capture_logs(live, services, 'main phase'))
    return subprocess.run(
        live.command + ['-f', str(override), 'up', '-d', '--wait', '--wait-timeout', '300', '--no-deps',
                        '--force-recreate', 'backend'],
        text=True, capture_output=True, env=live.environment, check=False, timeout=420)


def postgres_volume(project):
    """The project's external PostgreSQL volume (HOOKRELAY_PG_VOLUME), never the production name."""
    return project + '_postgres_data'


def teardown(live, project):
    """Removes the project with its volumes and its external PostgreSQL volume; prints a failure naming
    the project when that fails, so a leftover stack is reported instead of silently kept."""
    removed = live.compose('down', '--volumes', '--remove-orphans', '--timeout', '30', check=False)
    if removed.returncode != 0:
        print(f'[FAIL] e2e-teardown: docker compose down of {project} exited {removed.returncode}: '
              f'{removed.stderr.strip()[-300:]}; remove it with docker compose --project-name {project} down --volumes',
              flush=True)
    volume = subprocess.run(['docker', 'volume', 'rm', '-f', postgres_volume(project)], text=True,
                            capture_output=True, check=False)
    if volume.returncode != 0:
        print(f'[FAIL] e2e-teardown: docker volume rm {postgres_volume(project)} exited {volume.returncode}', flush=True)
    return removed.returncode == 0 and volume.returncode == 0


def report_dir_allowed(path):
    """Whether the report directory, which the script deletes first, lies strictly below frontend/build
    or the temporary directory."""
    resolved = Path(path).resolve()
    bounds = (FRONTEND / 'build', Path(tempfile.gettempdir()))
    return any(resolved != bound.resolve() and resolved.is_relative_to(bound.resolve()) for bound in bounds)


def encoded_forms(value):
    """The forms a value can take in a log (F.6 tests review T1): as written, percent-encoded as in
    a URL or a Location or Set-Cookie header (upper- and lower-case hex), and form-encoded. A
    signing secret ends in '=' and may hold '+' and '/', which an access log's URI writes encoded."""
    percent = urllib.parse.quote(value, safe='')
    plus = urllib.parse.quote_plus(value, safe='')
    lower = lambda text: re.sub('%[0-9A-F]{2}', lambda escape: escape.group(0).lower(), text)
    return list(dict.fromkeys([value, percent, lower(percent), plus, lower(plus)]))


def log_leaks(texts, values):
    """[(label, service)] for every sensitive value (in any of its encoded forms) or token that
    occurs in a container log."""
    found = [(label, service) for label, value in values.items() if value
             for service, text in texts.items() if any(form in text for form in encoded_forms(value))]
    found += [('a token (JWS)', service) for service, text in texts.items() if JWT.search(text)]
    return found


class LogMirror(threading.Thread):
    """Copies a container's whole log into a file twice a second, replacing the file atomically, so
    a test that reads the file sees every line Docker holds within half a second. A followed log
    (docker logs --follow, docker compose logs --follow) delivered its last lines only when more
    output came or the stream ended, which left the last test of a run waiting for its own lines."""

    def __init__(self, container, path, interval=0.5):
        super().__init__(daemon=True)
        self.container, self.path, self.interval = container, Path(path), interval
        self.stopped = threading.Event()
        self.path.write_text('')

    def copy(self):
        result = subprocess.run(['docker', 'logs', self.container], capture_output=True, check=False, timeout=60)
        partial = self.path.with_name(self.path.name + '.partial')
        partial.write_bytes(result.stdout + result.stderr)
        os.replace(partial, self.path)

    def run(self):
        while not self.stopped.wait(self.interval):
            try:
                self.copy()
            except (OSError, subprocess.SubprocessError):
                continue

    def stop(self):
        self.stopped.set()
        self.join(timeout=60)



def require_containers(started, live, report):
    """After `docker compose up`: when it failed before creating any container (for example a subnet
    or bridge-name conflict with a leftover stack), report Compose's own error and stop, instead of
    inspecting containers that do not exist (which hid the cause behind `docker inspect ''`)."""
    if started.returncode != 0 and not live.compose('ps', '-aq', check=False).stdout.strip():
        report.check('e2e-stack-healthy', False,
                     f'up failed before any container existed: {started.stderr.strip()[-600:]}')
        raise RuntimeError('docker compose up created no container; see e2e-stack-healthy')

def run(args):
    vcp = load_verify_compose_prod()
    helpers = vcp.load_compose_helpers()
    version = image_version(args.playwright_image)
    installed = installed_playwright(args.frontend_dir)
    if version is None or installed != version:
        print(f'NOT VERIFIED: frontend/node_modules has @playwright/test {installed or "missing"} but the image is '
              f'{version or args.playwright_image}; run npm ci --ignore-scripts in frontend/ first', flush=True)
        return 2
    if not report_dir_allowed(args.report_dir):
        print(f'NOT VERIFIED: --report-dir {args.report_dir} is not below {FRONTEND / "build"} or '
              f'{tempfile.gettempdir()}; the script deletes it first', flush=True)
        return 2
    e2e_dir = Path(args.frontend_dir) / 'e2e'
    if args.shard is not None:
        problems, shard_count, planned = check_shard_plan(args.frontend_dir)
        if problems:
            print('NOT VERIFIED: ' + '; '.join(problems), flush=True)
            return 2
        if not 1 <= args.shard <= shard_count:
            print(f'NOT VERIFIED: --shard {args.shard} must be in 1..{shard_count}', flush=True)
            return 2
        active_specs = planned[args.shard]
        all_specs = active_specs
    else:
        all_specs, nested = discover_e2e_specs(e2e_dir)
        if nested:
            print(f'NOT VERIFIED: {e2e_dir} contains nested *.spec.ts files: {", ".join(nested)}', flush=True)
            return 2
        active_specs = None
    expected = expected_tests(e2e_dir, active_specs)
    phases = tuple(phase for phase in ('main', 'backend-401') if expected[phase] > 0)
    if not phases:
        print(f'NOT VERIFIED: no declared tests in {e2e_dir}', flush=True)
        return 2
    report = helpers.Report([name for name in ASSERTIONS if 'backend-401' in phases or 'backend-401' not in name])
    projects = selected_projects(args.projects)
    report_dir = Path(args.report_dir).resolve()
    shutil.rmtree(report_dir, ignore_errors=True)
    report_dir.mkdir(parents=True)
    project = 'hookrelay-dashboard-e2e-' + secrets.token_hex(4)
    admin_password = ''.join(secrets.choice(vcp.ALPHANUMERIC) for _ in range(32))
    failed = False
    streamer = None
    captured = {}
    uid_gid = f'{os.getuid()}:{os.getgid()}'
    with tempfile.TemporaryDirectory(prefix='hookrelay-dashboard-e2e-') as scratch:
        temp = Path(scratch)
        temp.chmod(0o700)
        values = vcp.generate_secrets(temp / 'secrets')
        env_file = temp / 'env'
        vcp.smoke_env_file(env_file, args.image, temp / 'secrets', args.postgres_image, args.keycloak_image,
                           temp / 'runtime', args.frontend_image, postgres_volume(project))
        use_private_alerts(env_file)
        state, logs = temp / 'state', temp / 'logs'
        state.mkdir(mode=0o700)
        logs.mkdir(mode=0o700)
        (state / 'admin-password').write_text(admin_password + '\n')
        (state / 'admin-password').chmod(0o600)
        (state / 'hosts').write_text(hosts_file())
        (state / 'hosts').chmod(0o644)
        override = temp / 'compose.backend-401.yml'
        override.write_text(backend_override())
        try:
            material = helpers.generate_tls_material(temp / 'tls', extra_hosts=(vcp.RESEND_HOST,))
            receiver = prepare_receiver(helpers, temp, material)
            fake_resend, mailbox = vcp.prepare_fake_resend(helpers, temp, temp / 'secrets', material, RECEIVER_TRUSTSTORE)
        except (ValueError, RuntimeError, OSError, subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
            print(f'[FAIL] e2e-receiver: {str(error)[:300]}', flush=True)
            return 1
        fault = temp / 'compose.keycloak-admin-fault.yml'
        fault.write_text(keycloak_admin_fault_override(helpers, f'{os.getuid() or 65534}:{os.getgid() or 65534}'))
        live = vcp.Live(project, env_file)
        live.command = vcp.compose_command([vcp.COMPOSE_FILE, vcp.SMOKE_FILE, vcp.ALERT_PRIVATE_FILE, vcp.EMAIL_FILE,
                                            fake_resend, receiver, fault],
                                           env_file, project)
        # compose.prod.yml mounts an external PostgreSQL volume: created here as on a new host, removed by teardown.
        subprocess.run(['docker', 'volume', 'create', postgres_volume(project)], check=True, capture_output=True)
        sensitive = dict(values, **{'Keycloak bootstrap administrator password': admin_password})
        try:
            rendered = subprocess.run([sys.executable, str(vcp.RENDER_REALM), '--env-file', str(env_file)],
                                      text=True, capture_output=True, check=False)
            if rendered.returncode != 0:
                raise RuntimeError('render-realm.py failed: ' + rendered.stderr.strip()[-300:])
            # compose.prod.yml always runs the monitoring (ADR-040): Alertmanager mounts its rendered
            # configuration from the runtime directory, as on a host (deploy.sh's prepare_monitoring).
            vcp.render_alertmanager(env_file)
            started = live.compose('up', '-d', '--wait', '--wait-timeout', '420', check=False)
            require_containers(started, live, report)
            states = {service: live.inspect(service)['State'] for service in (*vcp.ADDRESSES, RECEIVER_SERVICE, FAULT_SERVICE, vcp.FAKE_RESEND_SERVICE)}
            report.check('e2e-stack-healthy',
                         started.returncode == 0 and all(state_['Status'] == 'running' for state_ in states.values()),
                         ', '.join(f'{name} {state_["Status"]}/{(state_.get("Health") or {}).get("Status", "no healthcheck")}'
                                   for name, state_ in states.items())
                         + ('' if started.returncode == 0 else f'; up failed: {started.stderr.strip()[-300:]}'))

            # docs/runbooks/keycloak-operations.md: a temporary bootstrap administrator, then configure-realm.sh,
            # which sets the dashboard client's secret from the rendered file.
            environment = vcp.isolated_compose_env(HOOKRELAY_COMPOSE=' '.join(live.command))
            live.compose('stop', 'keycloak')
            bootstrap = subprocess.run(live.command + [
                'run', '--rm', '--no-deps', '-T', '-e', 'HR_E2E_ADMIN_PASSWORD', 'keycloak',
                '--config-file=/run/secrets/keycloak.conf', 'bootstrap-admin', 'user', '--optimized',
                '--username', ADMIN_USER, '--password:env', 'HR_E2E_ADMIN_PASSWORD'],
                text=True, capture_output=True, env=dict(environment, HR_E2E_ADMIN_PASSWORD=admin_password),
                check=False, timeout=300)
            live.compose('start', 'keycloak')
            restarted = vcp.wait_healthy(live, helpers, 'keycloak', 300)
            configured = subprocess.run(['bash', str(vcp.CONFIGURE_REALM), '--admin-user', ADMIN_USER], text=True,
                                        capture_output=True, input=admin_password + '\n',
                                        env=dict(environment, HOOKRELAY_ENV_FILE=str(env_file)), check=False,
                                        timeout=600)
            report.check('e2e-realm-configured',
                         bootstrap.returncode == 0 and bool(restarted) and configured.returncode == 0,
                         f'bootstrap-admin exit {bootstrap.returncode}, Keycloak healthy again {bool(restarted)}, '
                         f'configure-realm.sh exit {configured.returncode}'
                         + ('' if configured.returncode == 0 else f': {configured.stderr.strip()[-300:]}'))

            # The sixty-member paging organization of each browser project (FRONTEND_PLAN F.4 J): the
            # console's invitation quota (30 per organization and hour) rules out building it through
            # the API, so its synthetic members are inserted directly; the test user joins through the
            # seeded invitation like any invitee.
            # browser_project, never project: project is the run's Compose project, which the Playwright
            # containers' names and teardown() use (CodeRabbit on #71).
            seeds = {browser_project: paging_seed(browser_project) for browser_project in PROJECTS}
            audits = {browser_project: audit_seed(browser_project) for browser_project in PROJECTS}
            for browser_project in PROJECTS:
                live.psql(paging_seed_sql(seeds[browser_project]), timeout=120)
                live.psql(audit_seed_sql(audits[browser_project]), timeout=120)
            counted = live.psql('SELECT count(*) FROM organization_memberships WHERE organization_id IN ('
                                + ', '.join(f"'{seed['organizationId']}'" for seed in seeds.values()) + ');', timeout=60)
            audited = live.psql('SELECT count(*) FROM organization_audit_events WHERE organization_id IN ('
                                + ', '.join(f"'{seed['organizationId']}'" for seed in audits.values()) + ');', timeout=60)
            (state / 'paging.json').write_text(json.dumps({browser_project: {
                'email': seed['email'], 'token': seed['token'], 'organizationName': seed['organizationName'],
                'members': [member['name'] for member in seed['members']],
                'audit': {key: audits[browser_project][key] for key in ('email', 'token', 'organizationId', 'organizationName', 'projectId',
                                                                'projectName', 'otherProjectName', 'wideActorEmail')}}
                for browser_project, seed in seeds.items()}))
            sensitive.update({f'paging invitation token {browser_project}': seed['token'] for browser_project, seed in seeds.items()})
            sensitive.update({f'audit paging invitation token {browser_project}': seed['token'] for browser_project, seed in audits.items()})
            seeded_events = (AUDIT_PROJECT_EVENTS + AUDIT_OTHER_EVENTS) * len(PROJECTS)
            report.check('e2e-paging-seeded',
                         counted.strip() == str(PAGING_SEEDED_MEMBERS * len(PROJECTS)) and audited.strip() == str(seeded_events),
                         f'{counted.strip()} seeded memberships in {len(seeds)} paging organizations; '
                         f'{audited.strip()} of {seeded_events} audit events in {len(audits)} audit paging organizations')

            caddy = live.container('caddy')
            streamer = LogMirror(caddy, logs / 'caddy.log')
            streamer.start()
            for phase in phases:
                if phase == 'backend-401':
                    recreated = recreate_backend(live, override, (*vcp.ADDRESSES, RECEIVER_SERVICE, FAULT_SERVICE, vcp.FAKE_RESEND_SERVICE), captured)
                    audience = dict(item.split('=', 1) for item in live.inspect('backend')['Config']['Env']
                                    if '=' in item).get('HOOKRELAY_OIDC_AUDIENCE')
                    report.check('e2e-backend-401-recreated', recreated.returncode == 0 and audience == MISMATCHED_AUDIENCE,
                                 f'backend recreated with HOOKRELAY_OIDC_AUDIENCE={audience} (exit {recreated.returncode})')
                phase_expected_specs = phase_specs(e2e_dir, all_specs, phase)
                command_specs = phase_expected_specs if args.shard is not None else None
                name = playwright_container_name(project, phase)
                command = playwright_command(caddy, uid_gid, Path(args.frontend_dir).resolve(), state, logs,
                                             report_dir, phase, args.playwright_image, name=name, mailbox=mailbox,
                                             projects=projects, specs=command_specs)
                shard_note = f', shard {args.shard}' if args.shard is not None else ''
                print(f'Running Playwright ({phase}, {", ".join(projects)}{shard_note}) in {args.playwright_image.split("@")[0]}',
                      flush=True)
                # Output lines are redacted by value and by shape (SECRET_SHAPES covers invitation tokens).
                status = run_playwright(command, name, list(sensitive.values()))
                sensitive.update(mailbox_tokens(vcp.mailbox_messages(mailbox)))
                junit = report_dir / phase / 'junit.xml'
                redact_report(junit, list(sensitive.values()))
                overall, per_project = junit_totals(junit) if junit.is_file() else ({}, {})
                ran_specs = junit_suites(junit) if junit.is_file() else {}
                passed, verdict = phase_verdict(status, per_project, expected[phase], projects,
                                                ran_specs=ran_specs, expected_specs=phase_expected_specs)
                report.check(f'e2e-playwright-{phase}', passed,
                             f'{verdict}; exit {status}; JUnit {overall or "missing"}; per project {per_project}')

            # Evidence (FRONTEND_PLAN F.3 L): the frontend's memory, the image size, the headers of /organizations.
            stats = subprocess.run(['docker', 'stats', '--no-stream', '--format',
                                    '{{.Name}} {{.MemUsage}} {{.MemPerc}} {{.CPUPerc}} {{.PIDs}}', live.container('frontend')],
                                   text=True, capture_output=True, check=False).stdout.strip()
            # Docker Desktop's docker stats shows the VM's memory as the limit; the container's own limit is
            # HostConfig.Memory.
            limits = subprocess.run(['docker', 'inspect', '--format', '{{.HostConfig.Memory}} {{.HostConfig.PidsLimit}}',
                                     live.container('frontend')], text=True, capture_output=True, check=False).stdout.split()
            size = subprocess.run(['docker', 'image', 'inspect', '--format', '{{.Size}}', args.frontend_image],
                                  text=True, capture_output=True, check=False).stdout.strip()
            bindings = vcp.host_bindings(live.inspect('caddy')['NetworkSettings']['Ports'])
            live.port = int(bindings[0][2])
            live.cafile = temp / 'caddy-root.crt'
            live.cafile.write_text(live.exec('caddy', 'cat', '/data/caddy/pki/authorities/local/root.crt').stdout)
            status, headers, _ = live.https('HEAD', '/organizations', host=vcp.DASHBOARD_HOST)
            dump = [f'HEAD https://{vcp.DASHBOARD_HOST}/organizations (no session) -> HTTP {status}']
            dump += [f'{name}: {value}' for name, value in sorted(headers.items())]
            limit = f'memory limit {limits[0] if limits else "?"} bytes, pids limit {limits[1] if len(limits) > 1 else "?"}'
            (report_dir / 'evidence.txt').write_text('\n'.join([f'docker stats (frontend): {stats}', f'frontend {limit}',
                                                                  f'image size of {args.frontend_image}: {size} bytes',
                                                                  *dump]) + '\n')
            print(f'docker stats (frontend): {stats}; {limit}; image size {size} bytes', flush=True)

            users = json.loads((state / 'users.json').read_text()) if (state / 'users.json').is_file() else {}
            sensitive.update(user_passwords(users))
            created = state / CREATED_SECRETS_FILE
            keys = created_secrets(created.read_text() if created.is_file() else '')
            sensitive.update(keys)
            captured.update(capture_logs(live, (*vcp.ADDRESSES, RECEIVER_SERVICE, FAULT_SERVICE, vcp.FAKE_RESEND_SERVICE), 'end of run'))
            captured.update(request_log_texts(temp / 'receiver-log'))
            leaks = log_leaks(captured, sensitive)
            capture_moment = ('before the backend recreate and at the end' if 'backend-401' in phases
                              else 'at the end of the run')
            report.check('e2e-no-secrets-in-logs', not leaks,
                         'no generated secret, test password, administrator password, token, created API key or '
                         'signing secret, as written or encoded, in any container log or the receiver\'s request log '
                         f'({len(captured)} captures: every service and the receiver {capture_moment}, '
                         f'and the receiver\'s request log files; '
                         f'{len(keys)} secrets created by the tests, API keys and signing secrets)'
                         + (f'; leaked: {leaks}' if leaks else ''))
        except helpers.SmokeFailure:
            failed = True
        except (RuntimeError, subprocess.CalledProcessError, subprocess.TimeoutExpired, OSError, KeyError, IndexError,
                ValueError) as error:
            failed = True
            print(f'[FAIL] e2e: {redact_output(repr(error), list(sensitive.values()))[:600]}', flush=True)
        finally:
            if streamer is not None:
                streamer.stop()
            if failed:
                tail = live.compose('logs', '--no-color', '--tail', '25', check=False).stdout
                for line in tail.splitlines():
                    print('log: ' + redact_output(line, list(sensitive.values()))[:300], flush=True)
                report.not_verified()
            if not teardown(live, project):
                failed = True
    print(f'Reports: {report_dir}', flush=True)
    if failed:
        return 1
    scope = f'{", ".join(projects)} (shard {args.shard})' if args.shard is not None else ", ".join(projects)
    print(f'Dashboard end-to-end tests passed in {scope}: {expected["main"]} (main) and '
          f'{expected["backend-401"]} (backend-401) test(s) in each.', flush=True)
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--image', default='hookrelay-review:local', help='backend image')
    parser.add_argument('--postgres-image', default='hookrelay-postgres:local', help='hookrelay-postgres image')
    parser.add_argument('--keycloak-image', default='hookrelay-keycloak:local', help='hookrelay-keycloak image')
    parser.add_argument('--frontend-image', default='hookrelay-frontend:local', help='hookrelay-frontend image (frontend/Dockerfile)')
    parser.add_argument('--playwright-image', default=PLAYWRIGHT_IMAGE, help='the pinned Playwright image')
    parser.add_argument('--project', dest='projects', action='append', choices=PROJECTS,
                        help='a browser project of frontend/playwright.config.ts to run; repeat it for several '
                             '(default: every project)')
    parser.add_argument('--shard', type=int, default=None,
                        help='1-based shard index from frontend/e2e-shards.txt to run (default: every spec file)')
    parser.add_argument('--check-shards', action='store_true',
                        help='validate frontend/e2e-shards.txt against frontend/e2e/*.spec.ts without running Docker')
    parser.add_argument('--frontend-dir', default=str(FRONTEND), help='frontend/ with node_modules installed')
    parser.add_argument('--report-dir', default=str(FRONTEND / 'build' / 'reports' / 'playwright'),
                        help='where the Playwright reports and the evidence go; deleted first, so it must be below '
                             'frontend/build/ or the temporary directory')
    args = parser.parse_args(argv)
    if args.check_shards:
        problems, count, planned = check_shard_plan(args.frontend_dir)
        for problem in problems:
            print(problem, flush=True)
        if problems:
            print(f'{len(problems)} problem(s) in the e2e shard plan.', flush=True)
            return 1
        e2e_dir = Path(args.frontend_dir) / 'e2e'
        for shard, specs in planned.items():
            counts = expected_tests(e2e_dir, specs)
            print(f'shard {shard}: {len(specs)} specs, {counts["main"]} main, {counts["backend-401"]} backend-401',
                  flush=True)
        totals = expected_tests(e2e_dir)
        print(f'Every one of the {sum(len(specs) for specs in planned.values())} spec files '
              f'({totals["main"]} main, {totals["backend-401"]} backend-401 tests) is in exactly one of '
              f'{count} shards.', flush=True)
        return 0
    if shutil.which('docker') is None:
        print('NOT VERIFIED: docker is required', flush=True)
        return 2
    return run(args)


if __name__ == '__main__':
    sys.exit(main())
