#!/usr/bin/env python3
"""Build-artifact smoke test in disposable Compose services; optional Newman runs.
Never connects to the developer's normal Compose project or database volumes.
"""
import argparse
import base64
import hashlib
import json
import secrets
import shutil
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEFINITIONS = ROOT / 'config' / 'rabbitmq' / 'definitions.json'


def yaml_str(v, indent=0):
    pad = "  " * indent
    if isinstance(v, dict):
        lines = []
        for k, val in v.items():
            lines.append(f"{pad}{k}:")
            lines.append(yaml_str(val, indent + 1))
        return "\n".join(lines)
    if isinstance(v, list):
        return "\n".join(f"{pad}- {yaml_str(item, indent + 1).strip()}" for item in v)
    if isinstance(v, str):
        return f"{pad}{json.dumps(v)}"
    if isinstance(v, bool):
        return f"{pad}{str(v).lower()}"
    return f"{pad}{v}"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--image', default='hookrelay-review:local')
    parser.add_argument('--fanout', action='store_true', help='Enable reviewed fan-out in this disposable deployment and verify durable delivery creation')
    parser.add_argument('--newman', help='Optional path to an externally installed Newman binary')
    args = parser.parse_args()
    key_a = 'hr_live_verifyaa_' + secrets.token_hex(24)
    key_b = 'hr_live_verifybb_' + secrets.token_hex(24)
    password = secrets.token_hex(24)
    project_a = '22222222-2222-4222-8222-222222222222'
    project_b = str(uuid.uuid4())
    compose_name = 'hookrelay-verify-' + secrets.token_hex(4)
    with tempfile.TemporaryDirectory(prefix='hookrelay-verify-') as directory:
        temp = Path(directory)
        compose = {
            'services': {
                'postgres': {
                    'image': 'postgres:18.7-alpine',
                    'environment': {'POSTGRES_DB': 'hookrelay', 'POSTGRES_USER': 'hookrelay', 'POSTGRES_PASSWORD': password},
                    'healthcheck': {'test': ['CMD-SHELL', 'pg_isready -U hookrelay -d hookrelay'], 'interval': '2s', 'timeout': '3s', 'retries': 30}},
                'rabbitmq': {
                    'image': 'rabbitmq:4.4.1-management',
                    'environment': {'RABBITMQ_DEFAULT_USER': 'hookrelay', 'RABBITMQ_DEFAULT_PASS': password},
                    'healthcheck': {'test': ['CMD', 'rabbitmq-diagnostics', '-q', 'ping'], 'interval': '5s', 'timeout': '5s', 'retries': 30}},
                'backend': {
                    'image': args.image,
                    # The verifier publishes the management port on an ephemeral loopback port for
                    # itself only; docker-compose.yml never publishes it (ADR-022).
                    'ports': ['127.0.0.1::8080', '127.0.0.1::9090'],
                    'environment': {'SPRING_PROFILES_ACTIVE': 'local', 'HOOKRELAY_DEV_API_KEY': key_a,
                        'SIGNING_ENCRYPTION_KEY': base64.b64encode(secrets.token_bytes(32)).decode(),
                        'SPRING_DATASOURCE_URL': 'jdbc:postgresql://postgres:5432/hookrelay',
                        'SPRING_DATASOURCE_USERNAME': 'hookrelay', 'SPRING_DATASOURCE_PASSWORD': password,
                        'SPRING_RABBITMQ_HOST': 'rabbitmq', 'SPRING_RABBITMQ_USERNAME': 'hookrelay', 'SPRING_RABBITMQ_PASSWORD': password,
                        'RETENTION_ENABLED': 'true'},
                    'depends_on': {'postgres': {'condition': 'service_healthy'}, 'rabbitmq': {'condition': 'service_healthy'}}}}}
        if args.fanout:
            compose['services']['backend']['environment'].update({
                'FANOUT_ENABLED': 'true', 'FANOUT_ROLLOUT_REVIEWED': 'true',
                'FANOUT_ACCEPT_EVENTS_FROM': '2000-01-01T00:00:00Z'})
        config = temp / 'compose.yml'
        config.write_text(yaml_str(compose))
        config.chmod(0o600)
        command = ['docker', 'compose', '--project-name', compose_name, '-f', str(config)]
        def run(*arguments, **kwargs):
            return subprocess.run(command + list(arguments), check=True, text=True, **kwargs)
        try:
            run('up', '-d', '--wait', '--wait-timeout', '180')
            address = run('port', 'backend', '8080', capture_output=True).stdout.strip()
            base = 'http://' + address
            management = 'http://' + run('port', 'backend', '9090', capture_output=True).stdout.strip()
            def fetch(method, url, key=None, body=None):
                headers = {'Content-Type': 'application/json'}
                if key:
                    headers['X-Api-Key'] = key
                data = None if body is None else json.dumps(body).encode()
                req = urllib.request.Request(url, data=data, headers=headers, method=method)
                try:
                    response = urllib.request.urlopen(req, timeout=10)
                except urllib.error.HTTPError as error:
                    response = error
                with response:
                    return response.status, response.headers, response.read()
            def request(method, path, key=None, body=None):
                status, headers, payload = fetch(method, base + path, key, body)
                return status, headers, json.loads(payload) if payload else None
            def scrape():
                status, _, payload = fetch('GET', management + '/actuator/prometheus')
                assert status == 200, status
                return payload.decode()
            # Readiness is served on the private management listener only (ADR-011, ADR-022).
            deadline = time.monotonic() + 90
            while True:
                try:
                    if fetch('GET', management + '/actuator/health/readiness')[0] == 200:
                        break
                except (urllib.error.URLError, TimeoutError, ConnectionError):
                    pass
                if time.monotonic() >= deadline:
                    raise RuntimeError('Backend readiness deadline exceeded')
                time.sleep(0.5)
            # Inside the Compose network the service name reaches the management port, which the
            # image binds to 0.0.0.0 (busybox wget of the PostgreSQL image; the backend image has
            # no HTTP client).
            in_network = run('exec', '-T', 'postgres', 'wget', '-q', '-O', '-',
                             'http://backend:9090/actuator/health/readiness', capture_output=True).stdout
            readiness = json.loads(in_network)
            assert readiness['status'] == 'UP', in_network
            # Health semantics (R6.2, audit M-02): readiness is the readiness state plus PostgreSQL,
            # and no health response depends on RabbitMQ.
            assert set(readiness.get('components', {})) == {'readinessState', 'db'}, in_network
            status, _, aggregate = fetch('GET', management + '/actuator/health')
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
            run('exec', '-T', 'postgres', 'psql', '-U', 'hookrelay', '-d', 'hookrelay', '-v', 'ON_ERROR_STOP=1', input=sql, capture_output=True)
            assert request('GET', '/v1/endpoints')[0] == 401
            status, headers, endpoint = request('POST', '/v1/endpoints', key_a, {'url':'https://8.8.8.8/compose-check'})
            assert status == 201 and headers['Cache-Control'] == 'no-store'
            path = '/v1/endpoints/' + endpoint['id']
            assert request('GET', path, key_a)[0] == 200
            assert request('GET', path, key_b)[0] == 404
            if args.fanout:
                assert request('PUT', path + '/subscriptions/test.compose', key_a)[0] in (200, 201)
            status, headers, accepted = request('POST', '/v1/events', key_a, {'eventType':'test.compose','data':{'synthetic':True}})
            assert status == 202
            # Every response carries a request ID (R6.2); without a client value it is a UUID.
            assert uuid.UUID(headers['X-Request-Id']).version == 4, headers['X-Request-Id']
            # The queues exist once the backend has opened its first broker connection (Spring AMQP
            # declares them then). Without fan-out nothing connects at startup (no health response
            # consults RabbitMQ, ADR-022), so the policies are checked after the first event, which
            # the outbox publisher sends within its 1 s poll interval.
            apply_and_assert_queue_policies(run)
            if args.fanout:
                # The Compose stack has no webhook receiver, so this smoke stops at a committed
                # PENDING delivery. Executed delivery is proven by the backend's
                # EndToEndDeliveryIntegrationTest; remediation step R7.3 adds a receiver here.
                event_id = str(uuid.UUID(accepted['eventId']))
                endpoint_id = str(uuid.UUID(endpoint['id']))
                query = f"""SELECT count(*) FROM event_fanouts f
JOIN deliveries d ON d.project_id=f.project_id AND d.event_id=f.event_id
WHERE f.project_id='{project_a}' AND f.event_id='{event_id}'
AND d.endpoint_id='{endpoint_id}' AND f.recipient_count=1 AND d.status='PENDING';"""
                deadline = time.monotonic() + 30
                while True:
                    result = run('exec', '-T', 'postgres', 'psql', '-U', 'hookrelay', '-d', 'hookrelay',
                                 '-At', '-v', 'ON_ERROR_STOP=1', input=query, capture_output=True)
                    if result.stdout.strip() == '1':
                        break
                    if time.monotonic() >= deadline:
                        raise RuntimeError('Committed fan-out deadline exceeded')
                    time.sleep(0.2)
                print('Compose fan-out smoke: accepted event -> outbox -> RabbitMQ -> committed pending delivery passed.', flush=True)
            # The public listener serves no Actuator path (ADR-016 and ADR-022): 401 without a key
            # (default-deny), 404 with one.
            for actuator in ['/actuator/health', '/actuator/health/readiness', '/actuator/metrics',
                             '/actuator/prometheus', '/actuator/info']:
                status, headers, _ = request('GET', actuator)
                assert status == 401 and headers['WWW-Authenticate'] == 'ApiKey realm="hookrelay"', (actuator, status)
                assert headers['Cache-Control'] == 'no-store'
                assert headers['X-Request-Id'], actuator
                assert request('GET', actuator, key_a)[0] == 404, actuator
            # The management listener serves Prometheus and nothing of the API.
            assert fetch('GET', management + '/v1/endpoints', key_a)[0] == 404
            exposition = scrape()
            expected = ['hookrelay_events_ingested_total{', 'hookrelay_auth_requests_total{',
                        'hikaricp_connections_active{', 'jvm_memory_used_bytes{']
            if args.fanout:
                expected.append('hookrelay_fanout_messages_total{')
            for metric in expected:
                assert metric in exposition, 'missing from the scrape: ' + metric
            for line in exposition.splitlines():
                if line.startswith(('hookrelay_events_ingested_total{', 'hookrelay_fanout_messages_total{')):
                    print('scrape: ' + line, flush=True)
            assert request('DELETE', path, key_a)[0] == 204
            # The local profile prints human-readable lines (R6.2), with the MDC in brackets.
            logs = run('logs', '--no-color', '--no-log-prefix', 'backend', capture_output=True).stdout.splitlines()
            assert logs and not any(line.lstrip().startswith('{') for line in logs), logs[:5]
            assert any('Event accepted' in line and 'requestId=' in line and 'projectId=' in line for line in logs), \
                'no plain-text "Event accepted" line with requestId and projectId'
            assert not any(key_a in line or key_b in line for line in logs), 'an API key was logged'
            for line in logs[:5]:
                print('backend log: ' + line[:200], flush=True)
            print('Compose image smoke: readiness, auth, signing, tenant isolation, ingestion, private management port, Prometheus scrape and plain-text local logs passed.', flush=True)
            if args.newman:
                newman = shutil.which(args.newman)
                if not newman:
                    raise RuntimeError('Requested Newman executable not found')
                env_file = temp / 'postman.json'
                env_file.write_text(json.dumps({'values':[{'key':key,'value':value,'enabled':True} for key,value in {'base_url':base,'management_url':management,'api_key':key_a,'other_api_key':key_b,'project_id':project_a}.items()]}))
                env_file.chmod(0o600)
                for collection in ['HookRelay%20Smoke%20Tests', 'HookRelay%20API']:
                    subprocess.run([newman, 'run', str(ROOT/'postman'/f'{collection}.postman_collection.json'), '-e', str(env_file), '--bail', '--timeout-request', '15000'], check=True)
        finally:
            run('down', '--volumes', '--remove-orphans', '--timeout', '10')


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
    deadline = time.monotonic() + 30
    while True:
        queues = json.loads(run('exec', '-T', 'rabbitmq', 'rabbitmqctl', '-q', 'list_queues', '-p', '/',
                                'name', 'policy', '--formatter', 'json', capture_output=True).stdout)
        effective = {q['name']: q.get('policy') for q in queues}
        if all(effective.get(queue) == name for queue, name in expected.items()):
            break
        if time.monotonic() >= deadline:
            raise RuntimeError('Queue policies not effective: ' + json.dumps(effective))
        time.sleep(0.5)
    print('Compose broker bounds: hookrelay-events and hookrelay-dlq applied, listed and effective on their queues.', flush=True)


if __name__ == '__main__':
    main()
