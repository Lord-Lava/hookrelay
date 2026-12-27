#!/usr/bin/env python3
"""Run the developer documentation's scripted quickstart, live request samples and dashboard tour.

  python3 scripts/verify-docs-quickstart.py [--image hookrelay-review:local] \\
      [--postgres-image hookrelay-postgres:local] [--keycloak-image hookrelay-keycloak:local] \\
      [--frontend-image hookrelay-frontend:local] [--node-modules DIR] [--report-dir DIR] \\
      [--skip-samples] [--screenshots [--screenshot-dir DIR] [--screenshots-only] [--screenshot-set tour|marketing]]

docs/DEVELOPER_DOCS_PLAN.md step DD.3 (Sections 5.3, 5.5 and 6.5). Starts the end-to-end stack of
scripts/verify-dashboard-e2e.py (deploy/compose.prod.yml with deploy/compose.smoke.yml as a uniquely
named project, secrets generated per run, the realm configured with a temporary bootstrap
administrator), with that harness's receiver (scripts/smoke-receiver.py over HTTPS on 443 on an
internal network with a globally routable /24, the backend trusting the run's ephemeral CA) answering
as receiver.example.com, the documentation's placeholder host, and its fake email provider
(scripts/fake-resend.py as api.resend.com with deploy/compose.email.yml, a leaf of the same CA: the
console requires email under prod, CFG-21). Nothing of HookRelay's own SSRF or TLS
policy is relaxed. Every helper comes from the dashboard harness and scripts/verify-compose-prod.py
(importlib), so the stack is the one that harness proves. Then:

  quickstart   docs-site/e2e-quickstart/quickstart.spec.ts in the digest-pinned Playwright image, in
               Caddy's network namespace: a fresh account follows the BUILT quickstart page, steps 1 to
               3 and 5 in the dashboard, steps 4 and 6 the page's own commands (scripts/lib/
               quickstart.ts); it fails beyond 60 seconds for steps 1 to 6
  samples      every request sample of docs-site/samples/ (curl, Node.js, Python, Go, Java) in its pinned
               toolchain image, in Caddy's network namespace, one language after another through one
               scenario; each sample must get the status its operation documents (the projection's
               2xx responses) for that step, and identifiers come from the samples' own responses
  screenshots  (--screenshots) the dashboard tour: a synthetic organization seeded with fixed names
               and timestamps (and fixed identifiers for what the SQL seeds: the organization, the
               projects and the keys), its endpoints, events and deliveries made through the machine
               API, whose identifiers change on every run, and moved to fixed times, captured with a frozen browser clock in UTC, reduced to indexed PNGs of at
               most 64 colours without metadata, and written into --screenshot-dir (default
               docs-site/src/assets/dashboard-tour/); --screenshots-only skips the quickstart and the
               samples. --screenshot-set marketing captures the marketing site's screens instead
               (marketing-site/screenshots/captures.json) on the same stack, with the tour's seed, extended
               by retried, dead-lettered and replayed deliveries that the real retry schedule makes (about
               two minutes), in both themes and both viewports, and writes them with their manifest into
               --screenshot-dir (default marketing-site/build/screenshots/, which is never committed)

Afterwards every service's log and the receiver's request log are scanned for every secret of the run
(the generated secrets, the administrator's and test users' passwords, the API keys and signing
secrets the tests and samples saw) in every encoded form; the output is redacted of them. The project
is always removed with its volumes. The site must be built first (npm run projection and npm run build
in docs-site/), and docs-site/node_modules (or --node-modules, a tree for Linux with glibc) must hold
the locked @playwright/test of the Playwright image's version. Standard library only. Exit status 0
when every check passes, 1 on a failure, 2 when a prerequisite is missing.
"""
import argparse
import collections
import concurrent.futures
import datetime
import hashlib
import importlib.util
import json
import os
import re
import secrets
import shutil
import signal
import struct
import subprocess
import sys
import tempfile
import time
import uuid
import xml.etree.ElementTree as ElementTree
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SITE = ROOT / 'docs-site'
RECEIVER_HOST = 'receiver.example.com'
# The realm that deploy/keycloak/bin/render-realm.py renders (the tests get its name, docs-site/ never
# spells the brand outside src/brand.ts).
REALM = 'hookrelay'
PLAYWRIGHT_CONFIG = 'playwright.quickstart.config.ts'
SCREENSHOT_DIR = SITE / 'src' / 'assets' / 'dashboard-tour'
SCREENS = ('organization-overview', 'project-overview', 'api-keys', 'endpoints', 'deliveries',
           'delivery-detail', 'replay', 'audit-log')
PNG_SIGNATURE = b'\x89PNG\r\n\x1a\n'
SCREEN_MAX_BYTES = 200 * 1024
TOUR_MAX_BYTES = 120 * 1024
# Written into the report directory after its last redaction; the workflows upload the reports only
# when it exists, so a cancelled or timed-out run never publishes an unredacted file.
REDACTED_MARKER = 'REDACTED.txt'
QUICKSTART_BUDGET_MS = 60_000
# The status line the curl samples print through the run's curlrc (never part of a sample).
CURL_STATUS_MARKER = 'HOOKRELAY_HTTP_STATUS'
SAMPLE_LANGUAGES = ('curl', 'node', 'python', 'go', 'java')
EVENT_TYPE = 'order.created'
# The request samples' scenario, in order: (operationId, the status this step must get). Each status
# must be one of the operation's documented 2xx statuses (check_scenario). The endpoint the
# create-endpoint sample registers (https://receiver.example.com/webhooks) answers 404, so its
# delivery is dead-lettered at once and the replay sample can replay it.
SCENARIO = (
    ('createEndpoint', 201), ('getEndpoint', 200), ('updateEndpoint', 200), ('listEndpoints', 200),
    ('subscribeEndpoint', 201), ('listEndpointSubscriptions', 200), ('sendEvent', 202), ('getEvent', 200),
    ('listEventDeliveries', 200), ('listDeliveries', 200), ('getDelivery', 200), ('listDeliveryAttempts', 200),
    ('listDeliveryCycles', 200), ('disableEndpoint', 200), ('enableEndpoint', 200), ('rotateEndpointSecret', 200),
    ('replayDelivery', 202), ('unsubscribeEndpoint', 204), ('deleteEndpoint', 204),
)
# The steps after which the harness waits: for the event's delivery to the language's endpoint to be
# dead-lettered (so that the delivery lists, the attempts and the replay have something to show).
WAIT_FOR_DEAD_LETTER_AFTER = 'getEvent'
ASSERTIONS = ('docs-stack-healthy', 'docs-realm-configured', 'docs-quickstart', 'docs-request-samples',
              'docs-screenshots', 'docs-no-secrets-in-logs')
SIGNING_SECRET = re.compile(r'whsec_[A-Za-z0-9+/]{43}=')

# The dashboard tour's synthetic data set (FRONTEND_PLAN's seeded e2e stack is the control, plan
# Section 5.5): fixed names and times, and fixed identifiers for the rows the SQL seeds (the API
# assigns the endpoints', events' and deliveries' identifiers anew on every run). TOUR_TIME is what
# the frozen browser clock shows.
TOUR_TIME = '2026-11-16T10:00:00Z'
TOUR = {
    'organizationId': '7b2f4c1e-3a5d-4e8f-9b0a-1c2d3e4f5a60', 'organizationName': 'Northwind Retail',
    'projectId': '2c9e8f71-5b3a-4d6c-8e1f-0a9b8c7d6e51', 'projectName': 'storefront',
    'stagingProjectId': '8d4a1b2c-6e7f-4a8b-9c0d-1e2f3a4b5c62', 'stagingProjectName': 'storefront-staging',
    'keys': (('a1d3c5e7-1111-4b2c-8d3e-5f6a7b8c9d01', 'Order service', 'ordersvc0001'),
             ('a1d3c5e7-2222-4b2c-8d3e-5f6a7b8c9d02', 'Billing worker', 'billing00002')),
}
TOUR_ENDPOINTS = (('/hook/ok', 'Order events', ('order.created', 'order.paid')),
                  ('/hook/gone', 'Legacy fulfilment', ('order.created',)))
TOUR_EVENTS = (('order.created', {'orderId': 'ORD-10421', 'amount': '48.20', 'currency': 'EUR'}),
               ('order.paid', {'orderId': 'ORD-10421', 'paymentId': 'PAY-77310'}),
               ('order.created', {'orderId': 'ORD-10422', 'amount': '12.00', 'currency': 'EUR'}))
# The tables whose timestamps the tour moves to fixed times after its deliveries ran (no trigger
# forbids an update of these; organization_audit_events, which one does, is seeded directly).
TOUR_SHIFTED_TABLES = ('endpoints', 'endpoint_subscriptions', 'events', 'deliveries', 'delivery_cycles',
                       'delivery_attempts')

# The marketing site's captures (--screenshot-set marketing): the tour's data set, and more of it. The
# version changes with the data, so a manifest says which data its images show.
MARKETING_DIR = ROOT / 'marketing-site' / 'screenshots'
MARKETING_OUTPUT = ROOT / 'marketing-site' / 'build' / 'screenshots'
MARKETING_SEED_VERSION = 1
MARKETING_ENDPOINTS = TOUR_ENDPOINTS + (
    # 503 once for each delivery, then 200.
    ('/hook/flaky', 'Billing ledger', ('order.created', 'order.paid')),
    # 503 until the seed moves the endpoint (seed_marketing).
    ('/hook/http503', 'Warehouse sync', ('order.shipped',)),
    ('/hook/http503?desk=returns', 'Returns desk', ('order.refunded',)))
# (event type, data, minutes before the newest event), oldest last. The first stays in retry, the second
# is dead-lettered and replayed.
MARKETING_EVENTS = (
    ('order.refunded', {'orderId': 'ORD-10418', 'amount': '19.90', 'currency': 'EUR'}, 0),
    ('order.shipped', {'orderId': 'ORD-10416', 'carrier': 'Example Post'}, 42),
    ('order.created', {'orderId': 'ORD-10425', 'amount': '129.00', 'currency': 'EUR'}, 65),
    ('order.paid', {'orderId': 'ORD-10424', 'paymentId': 'PAY-77318'}, 94),
    ('order.created', {'orderId': 'ORD-10424', 'amount': '74.50', 'currency': 'EUR'}, 97),
    ('order.paid', {'orderId': 'ORD-10423', 'paymentId': 'PAY-77315'}, 151),
    ('order.created', {'orderId': 'ORD-10423', 'amount': '31.75', 'currency': 'EUR'}, 156),
    ('order.paid', {'orderId': 'ORD-10421', 'paymentId': 'PAY-77310'}, 212),
    ('order.created', {'orderId': 'ORD-10421', 'amount': '48.20', 'currency': 'EUR'}, 218))
THEMES, VIEWPORTS, DENSITIES = ('dark', 'light'), ('desktop', 'mobile'), ('1x', '2x')
# What of the brand registry the dashboard shows: its generated name module and design tokens.
BRAND_OUTPUTS = ('frontend/src/lib/brand.ts', 'frontend/src/styles/tokens.generated.css')
# What decides how the dashboard looks and behaves: unchanged since a release, a capture shows that release.
RELEASED_SOURCES = ('frontend/src', 'frontend/public', 'frontend/next.config.ts', 'frontend/Dockerfile', 'frontend/package.json',
                    'frontend/package-lock.json', 'backend/src/main', 'backend/gradle.lockfile')


def load(name, filename):
    location = Path(__file__).with_name(filename)
    module_spec = importlib.util.spec_from_file_location(name, location)
    module = importlib.util.module_from_spec(module_spec)
    module_spec.loader.exec_module(module)
    return module


# ==================== PURE HELPERS (unit-tested in scripts/test_verify_docs_quickstart.py) ====================

def words(name):
    """sendEvent -> ['send', 'event'], as docs-site/src/reference/model.ts splits an operationId."""
    return [word.lower() for word in re.findall(r'[A-Z]?[a-z0-9]+|[A-Z]+(?![a-z])', name)]


def sample_paths(operation_id):
    """The five request samples of an operation (docs-site/src/reference/model.ts samplePaths)."""
    parts = words(operation_id)
    kebab, snake, pascal = '-'.join(parts), '_'.join(parts), ''.join(part.capitalize() for part in parts)
    return {'curl': f'docs-site/samples/curl/{kebab}.sh', 'node': f'docs-site/samples/node/requests/{kebab}.mjs',
            'python': f'docs-site/samples/python/requests/{snake}.py', 'go': f'docs-site/samples/go/requests/{snake}.go',
            'java': f'docs-site/samples/java/requests/{pascal}.java'}


def projection_operations(projection):
    """{operationId: sorted documented 2xx statuses} of the public projection."""
    found = {}
    for operations in projection.get('paths', {}).values():
        for operation in operations.values():
            if isinstance(operation, dict) and 'operationId' in operation:
                found[operation['operationId']] = sorted(int(status) for status in operation.get('responses', {})
                                                         if re.fullmatch(r'2\d\d', status))
    return found


def scenario_problems(operations, published):
    """Why the scenario cannot prove the samples: an operation it misses or does not know, a status its
    operation does not document, or a sample the allowlist does not publish."""
    problems = []
    planned = [operation_id for operation_id, _ in SCENARIO]
    for operation_id in sorted(set(operations) - set(planned)):
        problems.append(f'the scenario does not run {operation_id}')
    for operation_id, status in SCENARIO:
        if operation_id not in operations:
            problems.append(f'the scenario runs {operation_id}, which the public API does not have')
        elif status not in operations[operation_id]:
            problems.append(f'{operation_id} must get {status}, which it does not document ({operations[operation_id]})')
        for language, sample in sample_paths(operation_id).items():
            if sample not in published:
                problems.append(f'{operation_id} has no published {language} sample ({sample})')
    return problems


def parse_sample_output(language, stdout):
    """(status, body) that a request sample printed: `<status> <body>` for Node.js, Python, Go and Java,
    the body and the curlrc's `HOOKRELAY_HTTP_STATUS <status>` line for curl; (None, stdout) when the
    output has neither shape."""
    if language == 'curl':
        match = re.search(rf'\n?{CURL_STATUS_MARKER} (\d{{3}})\s*$', stdout)
        return (int(match.group(1)), stdout[:match.start()]) if match else (None, stdout)
    match = re.match(r'^(\d{3})(?: (.*))?\s*$', stdout, re.DOTALL)
    return (int(match.group(1)), (match.group(2) or '').strip()) if match else (None, stdout)


def sample_verdict(language, operation_id, expected, documented, status, exit_status=0):
    """Problems of one sample's run: a status other than the step's, a step status its operation
    does not document, or a non-zero exit status after a 2xx response."""
    problems = []
    if status is None:
        problems.append(f'{language} {operation_id}: printed no status')
    elif status != expected:
        problems.append(f'{language} {operation_id}: got {status}, the scenario expects {expected}')
    elif 200 <= status < 300 and exit_status != 0:
        problems.append(f'{language} {operation_id}: exited {exit_status} after HTTP {status}')
    if expected not in documented:
        problems.append(f'{language} {operation_id}: {expected} is not a documented status ({documented})')
    return problems


def toolchain_images(run_samples_text):
    """The pinned images of docs-site/scripts/run-samples.ts's TOOLCHAIN_IMAGES, by language."""
    block = re.search(r'export const TOOLCHAIN_IMAGES = \{(.*?)\} as const;', run_samples_text, re.DOTALL)
    images = dict(re.findall(r"^\s*(node|python|go|java): '([^']+)'", block.group(1), re.MULTILINE)) if block else {}
    if sorted(images) != ['go', 'java', 'node', 'python'] or not all(re.search(r'@sha256:[0-9a-f]{64}$', image) for image in images.values()):
        raise ValueError('docs-site/scripts/run-samples.ts has no digest-pinned TOOLCHAIN_IMAGES for node, python, go and java')
    return images


def sample_command(language, sample):
    """The container command of a request sample (mounted read-only at /samples)."""
    inside = '/samples/' + sample.removeprefix('docs-site/samples/')
    return {'curl': ['sh', inside], 'node': ['node', inside], 'python': ['python3', '-I', inside],
            'go': ['go', 'run', inside], 'java': ['java', inside]}[language]


def sample_environment(language):
    """The trust settings of a language's container (the stack's internal CA, never a sample edit)."""
    common = {'HOME': '/tmp'}
    return {
        'curl': dict(common, HOME='/curl-home'),
        'node': dict(common, NODE_EXTRA_CA_CERTS='/ca/caddy-root.crt'),
        'python': dict(common, SSL_CERT_FILE='/ca/caddy-root.crt'),
        'go': dict(common, SSL_CERT_FILE='/ca/caddy-root.crt', GOTOOLCHAIN='local', GOCACHE='/go-cache',
                   GOPATH='/tmp/go', CGO_ENABLED='0'),
        'java': dict(common, JAVA_TOOL_OPTIONS='-Djavax.net.ssl.trustStore=/ca/caddy-root.p12 -Djavax.net.ssl.trustStoreType=PKCS12'),
    }[language]


def curlrc():
    """The curl samples' configuration (HOME/.curlrc): trust the stack's CA and print the status."""
    return f'cacert = "/ca/caddy-root.crt"\nwrite-out = "\\n{CURL_STATUS_MARKER} %{{http_code}}\\n"\n'


def identifiers_from(operation_id, body, endpoint_id=None):
    """The identifiers a sample's response gives the next steps: the endpoint's ID (create), the event's
    (send), the delivery to the language's own endpoint (the event's deliveries)."""
    data = json.loads(body) if body.strip() else {}
    if operation_id == 'createEndpoint':
        return {'ENDPOINT_ID': data['id']}
    if operation_id == 'sendEvent':
        return {'EVENT_ID': data['eventId']}
    if operation_id == 'listEventDeliveries':
        own = [delivery['id'] for delivery in data.get('deliveries', []) if delivery.get('endpointId') == endpoint_id]
        if len(own) != 1:
            raise ValueError(f'the event has {len(own)} deliveries to the language\'s endpoint')
        return {'DELIVERY_ID': own[0]}
    return {}


def tour_seed_sql(user_id, keys, tour=TOUR):
    """The dashboard tour's organization, projects, owner membership, API keys and audit history, at
    fixed times before TOUR_TIME. keys holds each API key's (id, name, prefix, raw key); only its
    SHA-256 is stored, as the backend stores it. Values are fixed literals or generated hex, so the
    SQL needs no quoting."""
    base = f"timestamptz '{TOUR_TIME}'"
    at = lambda days, hours=0: f"{base} - interval '{days} days' - interval '{hours} hours'"  # noqa: E731
    org, project, staging = tour['organizationId'], tour['projectId'], tour['stagingProjectId']
    key_rows = ',\n'.join(
        f"('{key_id}', '{project}', '{name}', '{prefix}', '{hashlib.sha256(raw.encode()).hexdigest()}', {at(28 - 6 * index)}, "
        f"'{user_id}')" for index, (key_id, name, prefix, raw) in enumerate(keys))
    audit = [(30, 0, 'ORGANIZATION_CREATED', 'ORGANIZATION', org, 'NULL', '{}'),
             (29, 2, 'PROJECT_CREATED', 'PROJECT', project, f"'{project}'", '{}'),
             (29, 1, 'PROJECT_CREATED', 'PROJECT', staging, f"'{staging}'", '{}')]
    audit += [(28 - 6 * index, 0, 'API_KEY_CREATED', 'API_KEY', key_id, f"'{project}'", json.dumps({'keyPrefix': prefix}))
              for index, (key_id, _, prefix, _) in enumerate(keys)]
    audit_rows = ',\n'.join(
        f"('{uuid.uuid5(uuid.UUID(org), f'audit-{index}')}', '{org}', {project_id}, 'USER', '{user_id}', '{action}', '{target}', "
        f"'{target_id}', '{details}', NULL, {at(days, hours)})"
        for index, (days, hours, action, target, target_id, project_id, details) in enumerate(audit))
    return ('BEGIN;\n'
            f"INSERT INTO organizations (id, name, created_at, created_by_user_id) VALUES ('{org}', '{tour['organizationName']}', {at(30)}, '{user_id}');\n"
            'INSERT INTO organization_memberships (organization_id, user_id, role, created_at, updated_at) VALUES '
            f"('{org}', '{user_id}', 'owner', {at(30)}, {at(30)});\n"
            'INSERT INTO projects (id, organization_id, name, environment, created_at, created_by_user_id) VALUES '
            f"('{project}', '{org}', '{tour['projectName']}', 'production', {at(29, 2)}, '{user_id}'), "
            f"('{staging}', '{org}', '{tour['stagingProjectName']}', 'staging', {at(29, 1)}, '{user_id}');\n"
            f'INSERT INTO api_keys (id, project_id, name, key_prefix, key_hash, created_at, created_by_user_id) VALUES\n{key_rows};\n'
            'INSERT INTO organization_audit_events (id, organization_id, project_id, actor_type, actor_user_id, action, '
            f'target_type, target_id, details, request_id, created_at) VALUES\n{audit_rows};\n'
            'COMMIT;\n')


def tour_endpoint_audit_sql(user_id, endpoint_ids, tour=TOUR):
    """The audit rows of the tour's endpoints (created through the machine API, which writes no
    organization audit row), at fixed times: one ENDPOINT_CREATED per endpoint."""
    org, project = tour['organizationId'], tour['projectId']
    rows = ',\n'.join(
        f"('{uuid.uuid5(uuid.UUID(org), f'endpoint-{index}')}', '{org}', '{project}', 'USER', '{user_id}', 'ENDPOINT_CREATED', "
        f"'ENDPOINT', '{endpoint_id}', '{{}}', NULL, timestamptz '{TOUR_TIME}' - interval '{len(endpoint_ids) + 1 - index} days')"
        for index, endpoint_id in enumerate(endpoint_ids))
    return ('INSERT INTO organization_audit_events (id, organization_id, project_id, actor_type, actor_user_id, action, '
            f'target_type, target_id, details, request_id, created_at) VALUES\n{rows};\n')


def tour_shift_sql(project_id, newest_hours_before=2, now=False):
    """Moves every timestamp of the tour project's endpoints, subscriptions, events and deliveries by
    one interval, so the newest of them is `newest_hours_before` hours before TOUR_TIME and their order
    and spacing stay as they happened (every check constraint compares columns of one row or the same
    shift). With `now`, by the time since TOUR_TIME instead, so that a coming retry stays in the future.
    Then marks the first key as used an hour before TOUR_TIME."""
    interval = (f"SELECT clock_timestamp() - timestamptz '{TOUR_TIME}' INTO shift" if now else
                f"""SELECT max(created_at) - (timestamptz '{TOUR_TIME}' - interval '{newest_hours_before} hours') INTO shift
    FROM events WHERE project_id = '{project_id}'""")
    tables = ', '.join(f"'{table}'" for table in TOUR_SHIFTED_TABLES)
    return f"""DO $$
DECLARE
  shift interval;
  target record;
  assignments text;
BEGIN
  {interval};
  FOR target IN SELECT table_name FROM information_schema.tables
      WHERE table_schema = 'public' AND table_name IN ({tables}) LOOP
    SELECT string_agg(format('%I = %I - $1', column_name, column_name), ', ') INTO assignments
      FROM information_schema.columns
      WHERE table_schema = 'public' AND table_name = target.table_name AND data_type = 'timestamp with time zone';
    -- endpoint_subscriptions has no project_id: its rows belong to the project's endpoints.
    EXECUTE format('UPDATE %I SET %s WHERE %s', target.table_name, assignments,
                   CASE WHEN target.table_name = 'endpoint_subscriptions'
                        THEN 'endpoint_id IN (SELECT id FROM endpoints WHERE project_id = $2)' ELSE 'project_id = $2' END)
      USING shift, '{project_id}'::uuid;
  END LOOP;
  UPDATE api_keys SET last_used_at = timestamptz '{TOUR_TIME}' - interval '1 hour' WHERE id = '{TOUR['keys'][0][0]}';
END $$;
"""


def marketing_spread_sql(endpoint_ids, event_minutes):
    """Moves each event, with its deliveries, cycles and attempts, back by its own minutes, and each
    endpoint with its subscriptions to the day of its audit row (tour_endpoint_audit_sql), so the lists
    read like a working day. Every outcome, duration and order within an event stays as it happened."""
    of_event = 'delivery_id IN (SELECT id FROM deliveries WHERE event_id = {})'
    moves = []
    for index, endpoint_id in enumerate(endpoint_ids):
        minutes = (len(endpoint_ids) + 1 - index) * 24 * 60
        moves += [("'endpoints'", 'id = {}', endpoint_id, minutes), ("'endpoint_subscriptions'", 'endpoint_id = {}', endpoint_id, minutes)]
    for event_id, minutes in event_minutes:
        moves += [("'events'", 'id = {}', event_id, minutes), ("'deliveries'", 'event_id = {}', event_id, minutes),
                  ("'delivery_cycles'", of_event, event_id, minutes), ("'delivery_attempts'", of_event, event_id, minutes)]
    rows = ',\n'.join("({}, $q${}$q$, {})".format(table, where.format(f"'{value}'::uuid"), minutes) for table, where, value, minutes in moves)
    return f"""DO $$
DECLARE
  move record;
  assignments text;
BEGIN
  FOR move IN SELECT * FROM (VALUES
{rows}) AS moves(name, condition, minutes) LOOP
    SELECT string_agg(format('%I = %I - make_interval(mins => %s)', column_name, column_name, move.minutes), ', ') INTO assignments
      FROM information_schema.columns
      WHERE table_schema = 'public' AND table_name = move.name AND data_type = 'timestamp with time zone';
    EXECUTE format('UPDATE %I SET %s WHERE %s', move.name, assignments, move.condition);
  END LOOP;
END $$;
"""


def png_chunk(kind, data):
    return struct.pack('>I', len(data)) + kind + data + struct.pack('>I', zlib.crc32(kind + data))


def png_pixels(data):
    """(width, height, rows of RGB triples) of an 8-bit, non-interlaced RGB or opaque RGBA PNG (what a
    Playwright screenshot is); anything else raises ValueError."""
    if not data.startswith(PNG_SIGNATURE):
        raise ValueError('not a PNG')
    offset, header, compressed = len(PNG_SIGNATURE), None, []
    while offset + 8 <= len(data):
        length, kind = struct.unpack('>I4s', data[offset:offset + 8])
        body = data[offset + 8:offset + 8 + length]
        offset += 12 + length
        if kind == b'IHDR':
            header = struct.unpack('>IIBBBBB', body)
        elif kind == b'IDAT':
            compressed.append(body)
        elif kind == b'IEND':
            break
    if header is None:
        raise ValueError('no IHDR chunk')
    width, height, depth, colour_type, _, _, interlace = header
    if depth != 8 or colour_type not in (2, 6) or interlace != 0:
        raise ValueError(f'unsupported PNG (bit depth {depth}, colour type {colour_type}, interlace {interlace})')
    channels = 3 if colour_type == 2 else 4
    stride = width * channels
    raw = zlib.decompress(b''.join(compressed))
    rows, previous = [], bytearray(stride)
    for y in range(height):
        start = y * (stride + 1)
        method, line = raw[start], bytearray(raw[start + 1:start + 1 + stride])
        # The five filter types of the PNG specification (Section 9), undone in place.
        for x in range(stride):
            left = line[x - channels] if x >= channels else 0
            up = previous[x]
            if method == 1:
                line[x] = (line[x] + left) & 0xFF
            elif method == 2:
                line[x] = (line[x] + up) & 0xFF
            elif method == 3:
                line[x] = (line[x] + ((left + up) >> 1)) & 0xFF
            elif method == 4:
                corner = previous[x - channels] if x >= channels else 0
                estimate = left + up - corner
                distances = (abs(estimate - left), abs(estimate - up), abs(estimate - corner))
                line[x] = (line[x] + (left if distances[0] <= distances[1] and distances[0] <= distances[2]
                                      else up if distances[1] <= distances[2] else corner)) & 0xFF
        if channels == 4 and any(alpha != 0xFF for alpha in line[3::4]):
            raise ValueError('the screenshot has translucent pixels')
        rows.append([bytes(line[x:x + 3]) for x in range(0, stride, channels)])
        previous = line
    return width, height, rows


def indexed_png(data, colours=64):
    """The screenshot as an indexed PNG of at most `colours` colours, which keeps the tour page within
    the plan's first-load budget (Section 10): the most frequent colours form the palette (losslessly
    when the screenshot has no more), every other colour takes its nearest by squared RGB distance.
    Text stays legible at 64 colours (a screenshot holds a few thousand, mostly anti-aliasing shades).
    Deterministic for a given screenshot; no metadata chunk (the publication scanner refuses them)."""
    width, height, rows = png_pixels(data)
    counts = collections.Counter(pixel for row in rows for pixel in row)
    palette = [pixel for pixel, _ in counts.most_common(colours)]
    index = {pixel: position for position, pixel in enumerate(palette)}
    for pixel in counts:
        if pixel not in index:
            index[pixel] = min(range(len(palette)), key=lambda position: sum(
                (channel - other) ** 2 for channel, other in zip(pixel, palette[position])))
    # Filter type 0 on every row, the usual best for an indexed image.
    raw = b''.join(b'\x00' + bytes(index[pixel] for pixel in row) for row in rows)
    return (PNG_SIGNATURE + png_chunk(b'IHDR', struct.pack('>IIBBBBB', width, height, 8, 3, 0, 0, 0))
            + png_chunk(b'PLTE', b''.join(palette)) + png_chunk(b'IDAT', zlib.compress(raw, 9)) + png_chunk(b'IEND', b''))


def screenshot_problems(directory, screens=SCREENS, max_bytes=SCREEN_MAX_BYTES, total_bytes=TOUR_MAX_BYTES):
    """Each screen's PNG exists, is a PNG and is at most the plan's 200 KB per image (Section 10), and
    all of them together at most `total_bytes`: the tour page loads the first with the page, within
    the plan's 150 KB first-load budget, and a reader who opens every screenshot loads them all."""
    problems, total = [], 0
    for name in screens:
        path = Path(directory) / f'{name}.png'
        if not path.is_file():
            problems.append(f'{name}.png was not captured')
            continue
        data = path.read_bytes()
        total += len(data)
        if not data.startswith(PNG_SIGNATURE):
            problems.append(f'{name}.png is not a PNG')
        if len(data) > max_bytes:
            problems.append(f'{name}.png has {len(data)} bytes, more than {max_bytes}')
    if total_bytes is not None and total > total_bytes:
        problems.append(f'the screens have {total} bytes together, more than {total_bytes}')
    return problems


def index_screenshot(path):
    """Replaces a screenshot by its indexed form (a function of the module, so worker processes can run it)."""
    Path(path).write_bytes(indexed_png(Path(path).read_bytes()))


def marketing_files(captures):
    """Every image of the marketing capture set, without its extension."""
    return [f'{capture["id"]}-{theme}-{viewport}-{density}' for capture in captures
            for theme in THEMES for viewport in VIEWPORTS for density in DENSITIES]


def image_revision(image, run=subprocess.run):
    """The commit an image says it was built from (its revision label); '' for a build without VCS_REF."""
    label = '{{index .Config.Labels "org.opencontainers.image.revision"}}'
    return run(['docker', 'image', 'inspect', '--format', label, image], text=True, capture_output=True, check=False, timeout=60).stdout.strip()


def dashboard_source(revisions, root=ROOT, run=subprocess.run):
    """The checkout's commit and the release the capture shows: the newest release tag, or None unless the
    photographed images (their `revisions`) were built from this commit and RELEASED_SOURCES equal the
    tag's, uncommitted changes included. An image left over from another commit thus shows no release."""
    def git(*arguments):
        return run(['git', '-C', str(root), *arguments], text=True, capture_output=True, check=False, timeout=60)
    commit = git('rev-parse', 'HEAD')
    if commit.returncode != 0:
        raise RuntimeError('git rev-parse HEAD failed: the manifest needs the commit')
    tag = git('describe', '--tags', '--abbrev=0', '--match', 'v[0-9]*').stdout.strip()
    released = (all(revision == commit.stdout.strip() for revision in revisions)
                and re.fullmatch(r'v\d+\.\d+\.\d+', tag) is not None
                and git('diff', '--quiet', tag, '--', *RELEASED_SOURCES).returncode == 0
                and git('status', '--porcelain', '--', *RELEASED_SOURCES).stdout == '')
    return {'dashboardCommit': commit.stdout.strip(), 'release': tag if released else None}


def brand_hash(root=ROOT):
    """SHA-256 over BRAND_OUTPUTS, one after the other (marketing-site/src/content/screenshots.ts computes the same)."""
    return hashlib.sha256(b''.join((Path(root) / name).read_bytes() for name in BRAND_OUTPUTS)).hexdigest()


def remove_earlier_images(directory):
    """Removes the images that the directory's manifest lists, and nothing else, before a new run writes
    its own: one of a screen no longer captured would be an image without a manifest entry."""
    manifest = Path(directory) / 'manifest.json'
    if manifest.is_file():
        for capture in json.loads(manifest.read_text(encoding='utf-8'))['captures']:
            for image in capture['files'].values():
                (Path(directory) / Path(image['file']).name).unlink(missing_ok=True)


def marketing_manifest(measured, directory, source, captured_on, brand):
    """The manifest of the reduced images in `directory`: what the capture spec measured (its
    captures.json), the dashboard's source, the brand hash, and each image's size and SHA-256."""
    captures = []
    for capture in measured['captures']:
        files = {}
        for density in DENSITIES:
            data = (Path(directory) / f'{capture["file"]}-{density}.png').read_bytes()
            width, height = struct.unpack('>II', data[16:24])
            files[density] = {'file': f'{capture["file"]}-{density}.png', 'width': width, 'height': height, 'bytes': len(data),
                              'sha256': hashlib.sha256(data).hexdigest()}
        captures.append({**{key: value for key, value in capture.items() if key != 'file'}, 'files': files})
    return {'$comment': 'Written by scripts/verify-docs-quickstart.py --screenshots-only --screenshot-set marketing. Never edit it or an image: capture again.',
            'seedVersion': MARKETING_SEED_VERSION, 'capturedOn': captured_on, 'browser': measured['browser'], **source,
            'brandHash': brand, 'acceleratedRetries': False, 'captures': captures}


# ==================== RUNTIME ====================

def playwright_command(caddy, uid_gid, node_modules, state, receiver_log, output, phase, grep, image, name):
    """docker run of the docs-site Playwright CLI in Caddy's network namespace (as the dashboard
    harness runs its tests): the repository and the installed tree read-only, the state directory for
    the users and the secrets the tests record, the receiver's request log read-only."""
    return ['docker', 'run', '--rm', '--network', f'container:{caddy}', '--user', uid_gid, '--name', name,
            '--tmpfs', '/tmp:rw,exec,size=1g', '--shm-size', '1g', '--cap-drop', 'ALL',
            '--security-opt', 'no-new-privileges:true',
            '-v', f'{ROOT}:/repo:ro', '-v', f'{node_modules}:/repo/docs-site/node_modules:ro',
            '-v', f'{state}:/e2e-state', '-v', f'{state}/hosts:/etc/hosts:ro', '-v', f'{receiver_log}:/e2e-receiver:ro',
            '-v', f'{output}:/e2e-output', '-w', '/repo/docs-site',
            '-e', 'HOME=/tmp', '-e', 'CI=1', '-e', f'DOCS_E2E_OUTPUT_DIR=/e2e-output/{phase}',
            '-e', 'DOCS_E2E_STATE=/e2e-state', '-e', 'DOCS_E2E_ADMIN_USER=e2e-admin',
            '-e', 'DOCS_E2E_KEYCLOAK_URL=http://keycloak-edge:8080', '-e', f'DOCS_E2E_REALM={REALM}',
            '-e', 'DOCS_E2E_RECEIVER_LOG=/e2e-receiver/requests.jsonl',
            '-e', f'DOCS_E2E_RECEIVER_ORIGIN=https://{RECEIVER_HOST}',
            '-e', 'DOCS_E2E_CA_FILE=/e2e-state/caddy-root.crt',
            image, 'node', 'node_modules/@playwright/test/cli.js', 'test', '--config', PLAYWRIGHT_CONFIG, '--grep', grep]


def sample_container(caddy, uid_gid, language, image, sample, work, env_file, name):
    """docker run of one request sample in its toolchain image, in Caddy's network namespace, with the
    hosts file and the CA (no read-only root: a container that joins another's network namespace
    cannot be switched to its DNS configuration read-only), no capabilities, no privilege gain. The
    container is named, so the run can remove it when the CLI times out (its environment holds the key)."""
    mounts = ['-v', f'{SITE / "samples"}:/samples:ro', '-v', f'{work}/ca:/ca:ro', '-v', f'{work}/hosts:/etc/hosts:ro']
    if language == 'curl':
        mounts += ['-v', f'{work}/curl-home:/curl-home:ro']
    if language == 'go':
        mounts += ['-v', f'{work}/go-cache:/go-cache']
    environment = [argument for key, value in sample_environment(language).items() for argument in ('-e', f'{key}={value}')]
    return ['docker', 'run', '--rm', '--network', f'container:{caddy}', '--user', uid_gid, '--name', name, '--tmpfs', '/tmp:rw,exec',
            '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges', *mounts, *environment, '--env-file', str(env_file),
            image, *sample_command(language, sample)]


def pull_image(image, attempts=3, delays=(10, 30), run=None, sleep=time.sleep):
    """Whether an image is present or could be pulled, with bounded retries (as run-samples.ts pulls
    the toolchain images), so a transient registry error does not fail an unrelated change."""
    run = run or (lambda arguments: subprocess.run(arguments, capture_output=True, check=False, timeout=600).returncode)
    if run(['docker', 'image', 'inspect', image]) == 0:
        return True
    for attempt in range(attempts):
        if attempt:
            sleep(delays[min(attempt - 1, len(delays) - 1)])
        if run(['docker', 'pull', '--quiet', image]) == 0:
            return True
    return False


def redact_reports(directory, values, vde=None):
    """Rewrites every file under the report directory but the screenshots through the dashboard
    harness's redaction (every value in each of its encoded forms, and anything of a run-time
    secret's form), so the uploaded reports hold redacted evidence only: a failed test's page
    snapshot (error-context.md) may show the API key the dashboard displayed once. Returns the files
    it changed."""
    vde = vde or load('verify_dashboard_e2e_redaction', 'verify-dashboard-e2e.py')
    forms = [form for value in values if value for form in vde.encoded_forms(value)]
    rewritten = []
    for path in sorted(Path(directory).rglob('*')):
        if not path.is_file() or path.suffix == '.png':
            continue
        text = path.read_text(encoding='utf-8', errors='replace')
        redacted = vde.redact_output(text, forms)
        if redacted != text:
            path.write_text(redacted, encoding='utf-8')
            rewritten.append(path)
    return rewritten


def finish_reports(directory, values, vde=None):
    """The last redaction of the report directory, then its REDACTED_MARKER."""
    redact_reports(directory, values, vde)
    (Path(directory) / REDACTED_MARKER).write_text('every report file but the screenshots is redacted of the run\'s secrets\n')


def container_user(uid=None, gid=None):
    """The user the run's containers run as: the caller's, or 65534 when the harness runs as root (under
    sudo), as the dashboard harness runs its receiver."""
    uid = os.getuid() if uid is None else uid
    gid = os.getgid() if gid is None else gid
    return f'{uid or 65534}:{gid or 65534}'


def interrupt_on_sigterm():
    """Turns SIGTERM (a cancelled or timed-out CI job) into KeyboardInterrupt, so the run's finally block
    still redacts the reports and removes the stack."""
    def interrupt(signum, frame):
        raise KeyboardInterrupt(f'signal {signum}')
    signal.signal(signal.SIGTERM, interrupt)


def junit_ok(path, expected_tests):
    """(passed, detail) of a phase's JUnit report: exactly the expected number of tests, none failed."""
    if not Path(path).is_file():
        return False, 'no JUnit report'
    counts = {'tests': 0, 'failures': 0, 'errors': 0, 'skipped': 0}
    for case in ElementTree.parse(path).getroot().iter('testcase'):
        counts['tests'] += 1
        for key, tag in (('failures', 'failure'), ('errors', 'error'), ('skipped', 'skipped')):
            counts[key] += len(case.findall(tag))
    passed = counts['tests'] == expected_tests and not (counts['failures'] or counts['errors'] or counts['skipped'])
    return passed, f'{counts}'


class Run:
    """One run: the stack, its state directory and the secrets it has seen."""

    def __init__(self, args):
        self.args = args
        self.vde = load('verify_dashboard_e2e', 'verify-dashboard-e2e.py')
        self.vcp = self.vde.load_verify_compose_prod()
        self.helpers = self.vcp.load_compose_helpers()
        # The receiver answers as the documentation's placeholder host: verify-compose.py's TLS material
        # and the dashboard harness's receiver override read the name from this module attribute.
        self.helpers.RECEIVER_HOST = RECEIVER_HOST
        self.project = 'hookrelay-docs-quickstart-' + secrets.token_hex(4)
        self.sensitive = {}
        self.logs = {}
        self.uid_gid = container_user()

    def secret(self, label, value):
        if value:
            self.sensitive[label] = value

    def redact(self, text):
        return self.vde.redact_output(text, list(self.sensitive.values()))

    def playwright(self, phase, grep, expected_tests):
        name = f'{self.project}-playwright-{phase}'
        command = playwright_command(self.caddy, self.uid_gid, self.node_modules, self.state, self.receiver_log,
                                     self.report_dir, phase, grep, self.args.playwright_image, name)
        print(f'Running Playwright ({phase}) in {self.args.playwright_image.split("@")[0]}', flush=True)
        (self.report_dir / phase).mkdir(parents=True, exist_ok=True)
        status = self.vde.run_playwright(command, name, list(self.sensitive.values()), timeout=900)
        junit = self.report_dir / phase / 'junit.xml'
        self.vde.redact_report(junit, list(self.sensitive.values()))
        # At once, with the secrets the phase recorded: a failed test's page snapshot may show them.
        self.record_created_secrets()
        redact_reports(self.report_dir / phase, list(self.sensitive.values()), self.vde)
        passed, detail = junit_ok(junit, expected_tests)
        return status == 0 and passed, f'exit {status}; JUnit {detail}'

    def record_created_secrets(self):
        created = self.state / 'created-secrets.txt'
        for index, line in enumerate((created.read_text() if created.is_file() else '').splitlines()):
            self.secret(f'secret {index} a test recorded', line.strip())

    def api(self, method, path, api_key, body=None):
        status, _, payload = self.live.https(method, path, {'X-Api-Key': api_key}, body)
        return status, (json.loads(payload) if payload else {})

    # ---------------- samples ----------------

    def run_samples(self, report):
        projection = json.loads((SITE / 'build' / 'public-openapi.json').read_text(encoding='utf-8'))
        published = json.loads((SITE / 'public-sources.json').read_text(encoding='utf-8'))['published']
        operations = projection_operations(projection)
        problems = scenario_problems(operations, published)
        images = dict(toolchain_images((SITE / 'scripts' / 'run-samples.ts').read_text(encoding='utf-8')),
                      curl=self.args.playwright_image)
        unpulled = [image for image in sorted(set(images.values())) if not pull_image(image)]
        if unpulled:
            report.check('docs-request-samples', False, f'docker could not pull {unpulled} after 3 attempts (not verified)')
        api_key = json.loads((self.state / 'quickstart.json').read_text())['apiKey']
        work = Path(tempfile.mkdtemp(prefix='samples-', dir=self.temp))
        for directory in ('ca', 'curl-home', 'go-cache'):
            (work / directory).mkdir(mode=0o755)
        shutil.copy(self.state / 'caddy-root.crt', work / 'ca' / 'caddy-root.crt')
        self.helpers_truststore(work / 'ca' / 'caddy-root.p12')
        (work / 'curl-home' / '.curlrc').write_text(curlrc())
        shutil.copy(self.state / 'hosts', work / 'hosts')
        for path in (work / 'ca', work / 'curl-home'):
            for child in path.iterdir():
                child.chmod(0o644)
        ran = 0
        started = time.monotonic()
        for language in SAMPLE_LANGUAGES if not problems else ():
            language_ran, language_problems = self.run_language(language, images[language], operations, work, api_key)
            ran += language_ran
            problems += language_problems
        report.check('docs-request-samples', not problems,
                     f'{ran} sample runs ({len(SAMPLE_LANGUAGES)} languages x {len(SCENARIO)} operations expected), '
                     f'{time.monotonic() - started:.0f} s; ' + ('; '.join(problems[:8]) if problems else 'every status as documented'))

    def run_language(self, language, image, operations, work, api_key, run=subprocess.run):
        """Runs one language's samples through the scenario, in order, each in a named container that
        is removed afterwards even when its CLI timed out; returns (samples run, problems). The first
        failing step ends the language's run: a status other than the step's or undocumented, a
        non-zero exit after a 2xx response, no result within 600 s, an identifier missing from the
        response, or a delivery that is not dead-lettered."""
        values = {'API_BASE': f'https://{self.vcp.API_HOST}', 'API_KEY': api_key, 'EVENT_TYPE': EVENT_TYPE}
        ran, problems = 0, []
        for index, (operation_id, expected) in enumerate(SCENARIO):
            sample = sample_paths(operation_id)[language]
            if operation_id in ('sendEvent', 'replayDelivery'):
                values['IDEMPOTENCY_KEY'] = f'docs-live-{language}-{operation_id}-{secrets.token_hex(4)}'
            env_file = work / 'sample.env'
            env_file.write_text(''.join(f'{key}={value}\n' for key, value in values.items()))
            env_file.chmod(0o600)
            name = f'{self.project}-sample-{language}-{index}'
            try:
                result = run(sample_container(self.caddy, self.uid_gid, language, image, sample, work, env_file, name),
                             text=True, capture_output=True, check=False, timeout=600)
            except subprocess.TimeoutExpired:
                result = None
            finally:
                env_file.unlink(missing_ok=True)
                run(['docker', 'rm', '-f', name], capture_output=True, check=False, timeout=60)
            ran += 1
            if result is None:
                problems.append(f'{language} {operation_id}: no result within 600 s')
                break
            for found in SIGNING_SECRET.findall(result.stdout):
                self.secret(f'signing secret of a {language} sample', found)
            status, body = parse_sample_output(language, result.stdout.strip() if language != 'curl' else result.stdout)
            step = sample_verdict(language, operation_id, expected, operations.get(operation_id, []), status, result.returncode)
            print(f'[{"PASS" if not step else "FAIL"}] sample {language} {operation_id}: {status}', flush=True)
            if step:
                print(self.redact((result.stdout + result.stderr)[-800:]), flush=True)
                problems += step
                break
            try:
                values.update(identifiers_from(operation_id, body, values.get('ENDPOINT_ID')))
            except (KeyError, ValueError) as error:
                problems.append(f'{language} {operation_id}: {error}')
                break
            if operation_id == WAIT_FOR_DEAD_LETTER_AFTER and not self.wait_dead_lettered(api_key, values):
                problems.append(f'{language}: the delivery of event {values.get("EVENT_ID")} to its endpoint was not dead-lettered within 90 s')
                break
        return ran, problems

    def helpers_truststore(self, path):
        """A PKCS12 trust store holding Caddy's internal root, for the Java samples (keytool, as
        verify-compose.py builds the receiver's)."""
        keytool = self.helpers.tool('keytool')
        run_env = dict(os.environ, HR_DOCS_STOREPASS=secrets.token_hex(16))
        subprocess.run([keytool, '-J-Dkeystore.pkcs12.certProtectionAlgorithm=NONE', '-J-Dkeystore.pkcs12.macAlgorithm=NONE',
                        '-importcert', '-noprompt', '-trustcacerts', '-alias', 'hookrelay-docs-caddy-root',
                        '-file', str(self.state / 'caddy-root.crt'), '-keystore', str(path), '-storetype', 'PKCS12',
                        '-storepass:env', 'HR_DOCS_STOREPASS'], check=True, capture_output=True, env=run_env, timeout=120)

    def wait_dead_lettered(self, api_key, values):
        def dead_lettered(remaining):
            status, page = self.api('GET', f'/v1/events/{values["EVENT_ID"]}/deliveries?limit=100', api_key)
            return status == 200 and any(delivery.get('endpointId') == values['ENDPOINT_ID'] and delivery.get('status') == 'DEAD_LETTERED'
                                         for delivery in page.get('deliveries', []))
        return bool(self.helpers.poll_until(dead_lettered, 90, interval=0.5))

    # ---------------- screenshots ----------------

    def seed_project(self, endpoints):
        """The seeded organization, projects, keys and audit history (SQL), and the project's endpoints
        with their subscriptions through the machine API; returns (API key, endpoint IDs)."""
        email = json.loads((self.state / 'users.json').read_text())['tour']['email']
        user_id = self.live.psql(f"SELECT id FROM users WHERE email_normalized = lower('{email}');", timeout=60)
        if not re.fullmatch(r'[0-9a-f-]{36}', user_id or ''):
            raise RuntimeError('the tour user has no users row after signing in')
        keys = [(key_id, name, prefix, f'hr_live_{prefix}_{secrets.token_urlsafe(32)[:43]}') for key_id, name, prefix in TOUR['keys']]
        for _, name, _, raw in keys:
            self.secret(f'tour API key {name}', raw)
        self.live.psql(tour_seed_sql(user_id, keys), timeout=120)
        api_key = keys[0][3]
        endpoint_ids = []
        for path, description, event_types in endpoints:
            status, created = self.api('POST', '/v1/endpoints', api_key, {'url': f'https://{RECEIVER_HOST}{path}', 'description': description})
            if status != 201:
                raise RuntimeError(f'creating the tour endpoint {path} answered {status}')
            self.secret(f'tour signing secret {path}', created.get('signingSecret'))
            endpoint_ids.append(created['id'])
            for event_type in event_types:
                status, _ = self.api('PUT', f'/v1/endpoints/{created["id"]}/subscriptions/{event_type}', api_key)
                if status != 201:
                    raise RuntimeError(f'subscribing the tour endpoint to {event_type} answered {status}')
        self.live.psql(tour_endpoint_audit_sql(user_id, endpoint_ids), timeout=60)
        return api_key, endpoint_ids

    def send_events(self, api_key, events, key=lambda index, event_type, data: f'tour-{index}'):
        """Sends each (event type, data) through the machine API, with the idempotency key `key` makes of it
        (the event's page shows it); returns the event IDs."""
        event_ids = []
        for index, (event_type, data) in enumerate(events):
            status, _, payload = self.live.https('POST', '/v1/events', {'X-Api-Key': api_key, 'Idempotency-Key': key(index, event_type, data)},
                                                 {'eventType': event_type, 'data': data})
            if status != 202:
                raise RuntimeError(f'sending tour event {index} answered {status}')
            event_ids.append(json.loads(payload)['eventId'])
        return event_ids

    def newest_delivery(self, condition):
        return self.live.psql(f"SELECT id FROM deliveries WHERE project_id = '{TOUR['projectId']}' AND {condition} "
                              'ORDER BY created_at DESC, id LIMIT 1;', timeout=30)

    def write_tour_state(self, **values):
        (self.state / 'tour.json').write_text(json.dumps(dict(
            {key: value for key, value in TOUR.items() if key != 'keys'}, time=TOUR_TIME, **values)))

    def seed_tour(self):
        """The tour's data set: SQL for the organization, projects, keys and audit history; the machine
        API (with the seeded key) for its endpoints, subscriptions, events and deliveries; then its
        timestamps moved to fixed times before TOUR_TIME."""
        api_key, _ = self.seed_project(TOUR_ENDPOINTS)
        self.send_events(api_key, TOUR_EVENTS)
        expected = sum(len([1 for _, _, types in TOUR_ENDPOINTS if event_type in types]) for event_type, _ in TOUR_EVENTS)

        def settled(remaining):
            counted = self.live.psql(f"SELECT count(*) FROM deliveries WHERE project_id = '{TOUR['projectId']}' "
                                     "AND status IN ('DELIVERED', 'DEAD_LETTERED');", timeout=30)
            return counted == str(expected)
        if not self.helpers.poll_until(settled, 120, interval=1):
            raise RuntimeError(f'the tour\'s {expected} deliveries did not settle within 120 s')
        self.live.psql(tour_shift_sql(TOUR['projectId']), timeout=120)
        self.write_tour_state(screens=list(SCREENS), deliveredId=self.newest_delivery("status = 'DELIVERED'"),
                              deadLetteredId=self.newest_delivery("status = 'DEAD_LETTERED'"))

    def await_deliveries(self, what, condition, count, seconds):
        """Waits until exactly `count` deliveries of the project meet an SQL condition."""
        def reached(remaining):
            return self.live.psql(f"SELECT count(*) FROM deliveries WHERE project_id = '{TOUR['projectId']}' AND {condition};",
                                  timeout=30) == str(count)
        if not self.helpers.poll_until(reached, seconds, interval=1):
            raise RuntimeError(f'the marketing seed: {what}: not reached within {seconds} s')

    def move_endpoint(self, api_key, endpoint_id, path):
        status, _ = self.api('PATCH', f'/v1/endpoints/{endpoint_id}', api_key, {'url': f'https://{RECEIVER_HOST}{path}'})
        if status != 200:
            raise RuntimeError(f'moving a marketing endpoint to {path} answered {status}')

    def seed_marketing(self):
        """The marketing captures' data set: the tour's, with more endpoints and events. Every outcome is
        the product's own, on its default retry schedule: the shipped order's delivery fails twice with
        503, then gets 404 at the endpoint's new address and is dead-lettered; the address is corrected
        and the delivery replayed. The refunded order's delivery is left waiting for its third retry. The
        backend then restarts without its dispatcher, so that no attempt runs at the moved times."""
        api_key, endpoint_ids = self.seed_project(MARKETING_ENDPOINTS)
        warehouse, returns = endpoint_ids[3], endpoint_ids[4]
        event_ids = self.send_events(api_key, [event[:2] for event in reversed(MARKETING_EVENTS)],
                                     key=lambda _, event_type, data: f'{data["orderId"]}-{event_type}')[::-1]
        self.await_deliveries('second failure', f"endpoint_id = '{warehouse}' AND status = 'RETRY_SCHEDULED' AND attempt_count = 2", 1, 60)
        self.move_endpoint(api_key, warehouse, '/webhooks/shipping')
        self.await_deliveries('dead letter', f"endpoint_id = '{warehouse}' AND status = 'DEAD_LETTERED'", 1, 150)
        self.move_endpoint(api_key, warehouse, '/hook/ok?service=shipping')
        replayed = self.newest_delivery(f"endpoint_id = '{warehouse}'")
        status, _, _ = self.live.https('POST', f'/v1/deliveries/{replayed}/replay', {'X-Api-Key': api_key, 'Idempotency-Key': 'tour-replay'},
                                       {'reason': 'ops-ticket-4711'})
        if status != 202:
            raise RuntimeError(f'the marketing replay answered {status}')
        self.await_deliveries('replay delivered', f"id = '{replayed}' AND status = 'DELIVERED'", 1, 60)
        waiting = f"endpoint_id = '{returns}' AND status = 'RETRY_SCHEDULED' AND attempt_count = 3"
        self.await_deliveries('third failure', waiting, 1, 150)
        self.await_deliveries('every other delivery finished', f"endpoint_id <> '{returns}' AND status NOT IN ('DELIVERED', 'DEAD_LETTERED')", 0, 60)
        self.stop_dispatching()
        self.await_deliveries('still waiting for its retry', waiting, 1, 5)
        self.live.psql(tour_shift_sql(TOUR['projectId'], now=True), timeout=120)
        self.live.psql(marketing_spread_sql(endpoint_ids, [(event_id, event[2]) for event_id, event in zip(event_ids, MARKETING_EVENTS)]),
                       timeout=120)
        self.start_without_dispatcher()
        self.write_tour_state(replayedId=replayed, fanOutEventId=event_ids[2], endpointId=endpoint_ids[0],
                              deadLetteredId=self.newest_delivery("status = 'DEAD_LETTERED'"))

    def stop_dispatching(self):
        """Stops the backend, whose log the leak check keeps: its container is replaced at the restart."""
        self.live.compose('stop', 'backend', timeout=180)
        self.logs.update(self.vde.capture_logs(self.live, ('backend',), 'before the restart'))

    def start_without_dispatcher(self):
        override = self.temp / 'compose.no-dispatcher.yml'
        override.write_text(json.dumps({'services': {'backend': {'environment': {'DELIVERY_DISPATCHER_ENABLED': 'false'}}}}))
        self.live.command = self.vcp.compose_command([*self.compose_files, override], self.env_file, self.project)
        self.live.compose('up', '-d', '--no-deps', 'backend', timeout=300)
        if not self.vcp.wait_healthy(self.live, self.helpers, 'backend', 300):
            raise RuntimeError('the backend is not healthy after its restart without the dispatcher')

    def capture_marketing(self, report):
        signed_in, detail = self.playwright('tour-signin', '@tour-signin', 1)
        if not signed_in:
            report.check('docs-screenshots', False, f'the tour user could not sign in: {detail}')
        self.seed_marketing()
        captured, detail = self.playwright('marketing', '@marketing-capture', 1)
        output = self.report_dir / 'marketing' / 'screens'
        names = marketing_files(json.loads((MARKETING_DIR / 'captures.json').read_text(encoding='utf-8'))['captures'])
        problems = [] if captured else [f'capture: {detail}']
        if captured:
            # A 2x desktop image has 5 million pixels; the reduction is plain Python, so one process per image.
            with concurrent.futures.ProcessPoolExecutor() as pool:
                jobs = {name: pool.submit(index_screenshot, output / f'{name}.png') for name in names}
                for name, pending in jobs.items():
                    try:
                        pending.result()
                    except (OSError, ValueError, zlib.error) as error:
                        problems.append(f'{name}.png could not be indexed: {error}')
            problems += screenshot_problems(output, names, total_bytes=None)
        total = 0
        if not problems:
            manifest = marketing_manifest(json.loads((output / 'captures.json').read_text()), output,
                                          dashboard_source([image_revision(image) for image in (self.args.frontend_image, self.args.image)]),
                                          datetime.datetime.now(datetime.timezone.utc).date().isoformat(), brand_hash())
            target = Path(self.args.screenshot_dir)
            target.mkdir(parents=True, exist_ok=True)
            remove_earlier_images(target)
            for name in names:
                shutil.copyfile(output / f'{name}.png', target / f'{name}.png')
                total += (target / f'{name}.png').stat().st_size
            (target / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n', encoding='utf-8')
        report.check('docs-screenshots', not problems,
                     f'{len(names)} images into {self.args.screenshot_dir}, {total} bytes' + (f'; {problems}' if problems else ''))

    def capture_screenshots(self, report):
        signed_in, detail = self.playwright('tour-signin', '@tour-signin', 1)
        if not signed_in:
            report.check('docs-screenshots', False, f'the tour user could not sign in: {detail}')
        self.seed_tour()
        captured, detail = self.playwright('tour', '@tour-capture', 1)
        output = self.report_dir / 'tour' / 'screens'
        problems = [] if captured else [f'capture: {detail}']
        for name in SCREENS if captured else ():
            screen = output / f'{name}.png'
            try:
                screen.write_bytes(indexed_png(screen.read_bytes()))
            except (OSError, ValueError, zlib.error) as error:
                problems.append(f'{name}.png could not be indexed: {error}')
        problems += screenshot_problems(output)
        if not problems:
            target = Path(self.args.screenshot_dir)
            target.mkdir(parents=True, exist_ok=True)
            for name in SCREENS:
                shutil.copyfile(output / f'{name}.png', target / f'{name}.png')
        sizes = {name: (output / f'{name}.png').stat().st_size for name in SCREENS if (output / f'{name}.png').is_file()}
        report.check('docs-screenshots', not problems,
                     f'{len(sizes)} screens into {self.args.screenshot_dir}, bytes {sizes}' + (f'; {problems}' if problems else ''))

    # ---------------- the run ----------------

    def cleanup(self, failed, report):
        """The end of every run, whatever happened: further signals ignored, the reports' last
        redaction and their marker, the log tail of a failed run, and the teardown of the stack and
        its volumes, which runs even when one of the steps before it raises. Returns whether the run
        failed."""
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        signal.signal(signal.SIGINT, signal.SIG_IGN)
        try:
            # First the reports (the upload waits for their marker), then the log tail.
            try:
                self.record_created_secrets()
                finish_reports(self.report_dir, list(self.sensitive.values()), self.vde)
            except OSError as error:
                failed = True
                print(f'[FAIL] docs-reports: the reports could not be redacted ({type(error).__name__}); they are not marked for upload',
                      flush=True)
            if failed:
                try:
                    tail = self.live.compose('logs', '--no-color', '--tail', '25', check=False, timeout=120).stdout
                    for line in tail.splitlines():
                        print('log: ' + self.redact(line)[:300], flush=True)
                except (subprocess.SubprocessError, OSError) as error:
                    print(f'log tail unavailable: {type(error).__name__}', flush=True)
                report.not_verified()
        finally:
            if not self.vde.teardown(self.live, self.project):
                failed = True
        return failed

    def prepare_stack(self):
        """The stack's Compose files and the services that must run, as the dashboard harness starts
        them: smoke_env_file enables email, which the console requires under prod (CFG-21,
        docs/EMAIL_PLAN.md E3), so compose.email.yml mounts the backend's Resend key and
        scripts/fake-resend.py answers as api.resend.com. The receiver's and the fake's leaves come
        from one ephemeral CA, so the backend trusts both through one trust store."""
        vde, vcp, helpers = self.vde, self.vcp, self.helpers
        material = helpers.generate_tls_material(self.temp / 'tls', extra_hosts=(vcp.RESEND_HOST,))
        receiver = vde.prepare_receiver(helpers, self.temp, material)
        fake_resend, self.mailbox = vcp.prepare_fake_resend(helpers, self.temp, self.temp / 'secrets', material,
                                                            vde.RECEIVER_TRUSTSTORE)
        files = [vcp.COMPOSE_FILE, vcp.SMOKE_FILE, vcp.ALERT_PRIVATE_FILE, vcp.EMAIL_FILE, fake_resend, receiver]
        return files, (*vcp.ADDRESSES, vde.RECEIVER_SERVICE, vcp.FAKE_RESEND_SERVICE)

    def record_emailed_tokens(self):
        """The invitation tokens of the fake provider's delivered messages join the secrets that the
        log-leak check looks for (the quickstart itself invites nobody)."""
        self.sensitive.update(self.vde.mailbox_tokens(self.vcp.mailbox_messages(self.mailbox)))

    def execute(self):
        args, vde, vcp, helpers = self.args, self.vde, self.vcp, self.helpers
        selected = [name for name in ASSERTIONS
                    if not (args.screenshots_only and name in ('docs-quickstart', 'docs-request-samples'))
                    and not (args.skip_samples and name == 'docs-request-samples')
                    and not (not args.screenshots and name == 'docs-screenshots')]
        report = helpers.Report(selected)
        self.report_dir = Path(args.report_dir).resolve()
        shutil.rmtree(self.report_dir, ignore_errors=True)
        self.report_dir.mkdir(parents=True)
        self.node_modules = Path(args.node_modules).resolve()
        admin_password = ''.join(secrets.choice(vcp.ALPHANUMERIC) for _ in range(32))
        failed = False
        captured = self.logs
        with tempfile.TemporaryDirectory(prefix='hookrelay-docs-quickstart-') as scratch:
            self.temp = Path(scratch)
            self.temp.chmod(0o700)
            values = vcp.generate_secrets(self.temp / 'secrets')
            env_file = self.temp / 'env'
            vcp.smoke_env_file(env_file, args.image, self.temp / 'secrets', args.postgres_image, args.keycloak_image,
                               self.temp / 'runtime', args.frontend_image, vde.postgres_volume(self.project))
            vde.use_private_alerts(env_file)
            self.state = self.temp / 'state'
            self.state.mkdir(mode=0o700)
            (self.state / 'admin-password').write_text(admin_password + '\n')
            (self.state / 'admin-password').chmod(0o600)
            (self.state / 'hosts').write_text(vde.hosts_file())
            (self.state / 'hosts').chmod(0o644)
            for label, value in values.items():
                self.secret(label, value)
            self.secret('Keycloak bootstrap administrator password', admin_password)
            try:
                compose_files, services = self.prepare_stack()
            except (ValueError, RuntimeError, OSError, subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
                print(f'[FAIL] docs-receiver: {str(error)[:300]}', flush=True)
                return 1
            self.receiver_log = self.temp / 'receiver-log'
            self.live = vcp.Live(self.project, env_file)
            self.live.command = vcp.compose_command(compose_files, env_file, self.project)
            self.compose_files, self.env_file = compose_files, env_file
            try:
                # Inside the try, so that the cleanup removes the volume whatever happens next.
                subprocess.run(['docker', 'volume', 'create', vde.postgres_volume(self.project)], check=True, capture_output=True,
                               timeout=60)
                rendered = subprocess.run([sys.executable, str(vcp.RENDER_REALM), '--env-file', str(env_file)],
                                          text=True, capture_output=True, check=False, timeout=120)
                if rendered.returncode != 0:
                    raise RuntimeError('render-realm.py failed: ' + rendered.stderr.strip()[-300:])
                vcp.render_alertmanager(env_file)
                stack_started = time.monotonic()
                started = self.live.compose('up', '-d', '--wait', '--wait-timeout', '420', check=False)
                vde.require_containers(started, self.live, report)
                states = {service: self.live.inspect(service)['State'] for service in services}
                report.check('docs-stack-healthy',
                             started.returncode == 0 and all(state['Status'] == 'running' for state in states.values()),
                             f'{len(states)} services running in {time.monotonic() - stack_started:.0f} s; receiver as {RECEIVER_HOST}'
                             + ('' if started.returncode == 0 else f'; up failed: {started.stderr.strip()[-300:]}'))
                environment = vcp.isolated_compose_env(HOOKRELAY_COMPOSE=' '.join(self.live.command))
                self.live.compose('stop', 'keycloak', timeout=180)
                bootstrap = subprocess.run(self.live.command + [
                    'run', '--rm', '--no-deps', '-T', '-e', 'HR_E2E_ADMIN_PASSWORD', 'keycloak',
                    '--config-file=/run/secrets/keycloak.conf', 'bootstrap-admin', 'user', '--optimized',
                    '--username', vde.ADMIN_USER, '--password:env', 'HR_E2E_ADMIN_PASSWORD'],
                    text=True, capture_output=True, env=dict(environment, HR_E2E_ADMIN_PASSWORD=admin_password),
                    check=False, timeout=300)
                self.live.compose('start', 'keycloak', timeout=180)
                restarted = vcp.wait_healthy(self.live, helpers, 'keycloak', 300)
                configured = subprocess.run(['bash', str(vcp.CONFIGURE_REALM), '--admin-user', vde.ADMIN_USER], text=True,
                                            capture_output=True, input=admin_password + '\n',
                                            env=dict(environment, HOOKRELAY_ENV_FILE=str(env_file)), check=False, timeout=600)
                report.check('docs-realm-configured', bootstrap.returncode == 0 and bool(restarted) and configured.returncode == 0,
                             f'bootstrap-admin exit {bootstrap.returncode}, Keycloak healthy again {bool(restarted)}, '
                             f'configure-realm.sh exit {configured.returncode}'
                             + ('' if configured.returncode == 0 else f': {self.redact(configured.stderr.strip()[-300:])}'))
                self.caddy = self.live.container('caddy')
                self.live.port = int(vcp.host_bindings(self.live.inspect('caddy')['NetworkSettings']['Ports'])[0][2])
                self.live.cafile = self.state / 'caddy-root.crt'
                self.live.cafile.write_text(self.live.exec('caddy', 'cat', '/data/caddy/pki/authorities/local/root.crt', timeout=60).stdout)
                self.live.cafile.chmod(0o644)
                # The browser trusts the run's CA by its public keys (playwright.quickstart.config.ts):
                # Caddy presents its intermediate with each certificate.
                intermediate = self.state / 'caddy-intermediate.crt'
                intermediate.write_text(self.live.exec('caddy', 'cat', '/data/caddy/pki/authorities/local/intermediate.crt',
                                                       timeout=60).stdout)
                intermediate.chmod(0o644)

                if not args.screenshots_only:
                    passed, detail = self.playwright('quickstart', '@quickstart', 1)
                    self.record_created_secrets()
                    timing_file = self.report_dir / 'quickstart' / 'quickstart-timing.json'
                    timing = json.loads(timing_file.read_text()) if timing_file.is_file() else {}
                    report.check('docs-quickstart', passed and timing.get('elapsedMs', QUICKSTART_BUDGET_MS + 1) <= QUICKSTART_BUDGET_MS,
                                 f'steps 1 to 6 in {timing.get("elapsedMs", "?")} ms (budget {QUICKSTART_BUDGET_MS} ms); {detail}')
                    if not args.skip_samples:
                        self.run_samples(report)
                if args.screenshots and args.screenshot_set == 'marketing':
                    self.capture_marketing(report)
                elif args.screenshots:
                    self.capture_screenshots(report)
                self.record_created_secrets()
                users = json.loads((self.state / 'users.json').read_text()) if (self.state / 'users.json').is_file() else {}
                for label, user in users.items():
                    self.secret(f'password of the {label} test user', user.get('password'))
                self.record_emailed_tokens()
                captured.update(vde.capture_logs(self.live, services, 'end of run'))
                captured.update(vde.request_log_texts(self.receiver_log))
                leaks = vde.log_leaks(captured, self.sensitive)
                report.check('docs-no-secrets-in-logs', not leaks,
                             f'{len(self.sensitive)} secrets of the run (generated secrets, passwords, API keys and signing '
                             f'secrets the tests and samples saw), as written or encoded, in none of {len(captured)} logs'
                             + (f'; leaked: {leaks}' if leaks else ''))
            except helpers.SmokeFailure:
                failed = True
            except (RuntimeError, subprocess.CalledProcessError, subprocess.TimeoutExpired, OSError, KeyError, IndexError,
                    ValueError) as error:
                failed = True
                print(f'[FAIL] docs: {self.redact(repr(error))[:600]}', flush=True)
            finally:
                failed = self.cleanup(failed, report)
        print(f'Reports: {self.report_dir}', flush=True)
        return 1 if failed else 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--image', default='hookrelay-review:local', help='backend image')
    parser.add_argument('--postgres-image', default='hookrelay-postgres:local')
    parser.add_argument('--keycloak-image', default='hookrelay-keycloak:local')
    parser.add_argument('--frontend-image', default='hookrelay-frontend:local')
    parser.add_argument('--playwright-image', default=None, help='default: the dashboard harness\'s pinned image')
    parser.add_argument('--node-modules', default=str(SITE / 'node_modules'),
                        help='the docs-site tree for Linux with glibc (default docs-site/node_modules)')
    parser.add_argument('--report-dir', default=str(SITE / 'build' / 'quickstart'),
                        help='deleted first; must be below docs-site/build/ or the temporary directory')
    parser.add_argument('--skip-samples', action='store_true', help='run the quickstart only')
    parser.add_argument('--screenshots', action='store_true', help='also capture the dashboard tour')
    parser.add_argument('--screenshots-only', action='store_true', help='only the dashboard tour (implies --screenshots)')
    parser.add_argument('--screenshot-set', choices=('tour', 'marketing'), default='tour',
                        help='the documentation\'s tour or the marketing site\'s captures')
    parser.add_argument('--screenshot-dir', default=None,
                        help=f'where the PNG files go (default {SCREENSHOT_DIR.relative_to(ROOT)}, marketing {MARKETING_OUTPUT.relative_to(ROOT)})')
    args = parser.parse_args(argv)
    args.screenshot_dir = args.screenshot_dir or str(MARKETING_OUTPUT if args.screenshot_set == 'marketing' else SCREENSHOT_DIR)
    if os.geteuid() == 0:
        # Its containers would run as an unprivileged user that cannot write the root-owned state,
        # report and receiver-log directories.
        print('NOT VERIFIED: run scripts/verify-docs-quickstart.py as your own user, not as root (for example under sudo)',
              flush=True)
        return 2
    args.screenshots = args.screenshots or args.screenshots_only
    if shutil.which('docker') is None:
        print('NOT VERIFIED: docker is required', flush=True)
        return 2
    vde = load('verify_dashboard_e2e_preflight', 'verify-dashboard-e2e.py')
    args.playwright_image = args.playwright_image or vde.PLAYWRIGHT_IMAGE
    manifest = Path(args.node_modules) / '@playwright' / 'test' / 'package.json'
    installed = json.loads(manifest.read_text(encoding='utf-8')).get('version') if manifest.is_file() else None
    if installed != vde.image_version(args.playwright_image):
        print(f'NOT VERIFIED: {args.node_modules} has @playwright/test {installed or "missing"}, the image is '
              f'{vde.image_version(args.playwright_image)}; run npm ci --ignore-scripts in docs-site/ first', flush=True)
        return 2
    # Only the quickstart and the samples read the built site.
    built = () if args.screenshots_only else (SITE / 'dist' / 'quickstart' / 'index.html', SITE / 'build' / 'public-openapi.json')
    for required in built:
        if not required.is_file():
            print(f'NOT VERIFIED: {required.relative_to(ROOT)} is missing; run npm run projection and npm run build in docs-site/',
                  flush=True)
            return 2
    resolved = Path(args.report_dir).resolve()
    bounds = (SITE / 'build', Path(tempfile.gettempdir()))
    if not any(resolved != bound.resolve() and resolved.is_relative_to(bound.resolve()) for bound in bounds):
        print(f'NOT VERIFIED: --report-dir {args.report_dir} is not below {SITE / "build"} or {tempfile.gettempdir()}', flush=True)
        return 2
    interrupt_on_sigterm()
    return Run(args).execute()


if __name__ == '__main__':
    sys.exit(main())
