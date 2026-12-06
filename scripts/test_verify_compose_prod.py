"""Unit tests for scripts/verify-compose-prod.py (remediation step R8.3, ADR-024).

The policy checks run against fixtures shaped like `docker compose config --format json` output of
deploy/compose.prod.yml, plus Caddyfile and nftables texts; no Docker is needed. The live mode is
exercised against real containers by `verify-compose-prod.py --live` in CI.
"""
import ast
import copy
import importlib.util
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    'verify_compose_prod', Path(__file__).with_name('verify-compose-prod.py'))
verify = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verify)

DIGEST = 'sha256:' + 'a' * 64
LOGGING = {'driver': 'json-file', 'options': {'max-file': '5', 'max-size': '50m'}}
HARDENED = {
    'restart': 'unless-stopped',
    'read_only': True,
    'cap_drop': ['ALL'],
    'security_opt': ['no-new-privileges:true'],
    'logging': LOGGING,
}

COMPLIANT_CONFIG = {
    'name': 'hookrelay-prod',
    'services': {
        'caddy': {
            **HARDENED,
            'image': f'caddy:2.11.9-alpine@{DIGEST}',
            'user': '10002:10002',
            'sysctls': {'net.ipv4.ip_unprivileged_port_start': '80'},
            'tmpfs': ['/tmp:rw,nosuid,nodev,noexec,size=16m'],
            'environment': {'HOOKRELAY_PUBLIC_HOST': 'api.example.com', 'ACME_EMAIL': 'ops@example.com'},
            'ports': [{'mode': 'ingress', 'host_ip': '0.0.0.0', 'target': target, 'published': str(target),
                       'protocol': protocol}
                      for target, protocol in ((80, 'tcp'), (443, 'tcp'), (443, 'udp'))],
            'deploy': {'resources': {'limits': {'memory': '268435456', 'pids': 256}}},
            'stop_grace_period': '15s',
            'networks': {'ingress': {'ipv4_address': '172.27.0.10'},
                         'edge': {'ipv4_address': '172.30.0.10'}},
        },
        'backend': {
            **HARDENED,
            'image': f'ghcr.io/lord-lava/hookrelay@{DIGEST}',
            'tmpfs': ['/tmp:rw,nosuid,nodev,noexec,size=64m'],
            'environment': {
                'SPRING_PROFILES_ACTIVE': 'prod',
                'SPRING_DATASOURCE_URL': 'jdbc:postgresql://postgres:5432/hookrelay',
                'SPRING_DATASOURCE_USERNAME': 'hookrelay',
                'SPRING_RABBITMQ_HOST': 'rabbitmq',
                'SPRING_RABBITMQ_USERNAME': 'hookrelay',
                'SIGNING_KEY_VERSION': 'v1',
                'SIGNING_REENCRYPT_ON_STARTUP': 'false',
                'SIGNING_VERIFY_ON_STARTUP': 'false',
                'FANOUT_ENABLED': 'false',
                'DELIVERY_DISPATCHER_ENABLED': 'false',
                'RETENTION_ENABLED': 'false',
                'DB_POOL_MAX_SIZE': '24',
            },
            'secrets': [{'source': name, 'target': f'/run/secrets/{name}'}
                        for name in ('hookrelay.signing.encryption-key', 'hookrelay.signing.decryption-keys',
                                     'spring.datasource.password', 'spring.rabbitmq.password')],
            'deploy': {'resources': {'limits': {'memory': '1610612736', 'pids': 512}}},
            'stop_grace_period': '30s',
            'depends_on': {'postgres': {'condition': 'service_healthy', 'required': True, 'restart': False},
                           'rabbitmq': {'condition': 'service_healthy', 'required': True, 'restart': False}},
            'networks': {'edge': {'ipv4_address': '172.30.0.20'},
                         'data': {'ipv4_address': '172.29.0.20'},
                         'egress': {'ipv4_address': '172.28.0.20', 'gw_priority': 1}},
        },
        'postgres': {
            **HARDENED,
            'image': f'postgres:18.7-alpine@{DIGEST}',
            'user': '70:70',
            'environment': {'POSTGRES_DB': 'hookrelay', 'POSTGRES_USER': 'postgres',
                            'POSTGRES_PASSWORD_FILE': '/run/secrets/postgres-superuser-password',
                            'HOOKRELAY_DB_APP_ROLE': 'hookrelay',
                            'HOOKRELAY_DB_APP_PASSWORD_FILE': '/run/secrets/spring.datasource.password'},
            'command': ['postgres', '-c', 'log_parameter_max_length=0', '-c',
                        'log_parameter_max_length_on_error=0', '-c', 'log_lock_waits=on'],
            'secrets': [{'source': 'postgres-superuser-password',
                         'target': '/run/secrets/postgres-superuser-password'},
                        {'source': 'spring.datasource.password',
                         'target': '/run/secrets/spring.datasource.password'}],
            'healthcheck': {'test': ['CMD', 'psql', '--no-psqlrc', '--no-password', '--quiet', '--host=127.0.0.1',
                                     '--port=5432', '--username=postgres', '--dbname=hookrelay',
                                     '--tuples-only', '--command=SELECT 1'],
                            'interval': '5s', 'timeout': '3s', 'retries': 30},
            'deploy': {'resources': {'limits': {'memory': '1073741824'}}},
            'stop_grace_period': '1m0s',
            'networks': {'data': {'ipv4_address': '172.29.0.10'},
                         'backup': {'ipv4_address': '172.31.0.10', 'gw_priority': 1}},
        },
        'rabbitmq': {
            **HARDENED,
            'image': f'rabbitmq:4.4.1-management@{DIGEST}',
            'user': '999:999',
            'hostname': 'rabbitmq',
            'secrets': [{'source': 'rabbitmq-application-password.conf',
                         'target': '/etc/rabbitmq/conf.d/30-hookrelay-application-password.conf'}],
            'deploy': {'resources': {'limits': {'memory': '1073741824'}}},
            'stop_grace_period': '1m0s',
            'networks': {'data': {'ipv4_address': '172.29.0.11'}},
        },
    },
    'networks': {
        'ingress': {'driver': 'bridge', 'enable_ipv6': False,
                    'driver_opts': {'com.docker.network.bridge.name': 'hr-ingress'},
                    'ipam': {'config': [{'subnet': '172.27.0.0/24'}]}},
        'edge': {'driver': 'bridge', 'internal': True, 'enable_ipv6': False,
                 'driver_opts': {'com.docker.network.bridge.name': 'hr-edge'},
                 'ipam': {'config': [{'subnet': '172.30.0.0/24'}]}},
        'data': {'driver': 'bridge', 'internal': True, 'enable_ipv6': False,
                 'driver_opts': {'com.docker.network.bridge.name': 'hr-data'},
                 'ipam': {'config': [{'subnet': '172.29.0.0/24'}]}},
        'egress': {'driver': 'bridge', 'enable_ipv6': False,
                   'driver_opts': {'com.docker.network.bridge.name': 'hr-egress'},
                   'ipam': {'config': [{'subnet': '172.28.0.0/24'}]}},
        'backup': {'driver': 'bridge', 'enable_ipv6': False,
                   'driver_opts': {'com.docker.network.bridge.name': 'hr-backup'},
                   'ipam': {'config': [{'subnet': '172.31.0.0/24'}]}},
    },
    'secrets': {name: {'file': f'/etc/hookrelay/secrets/{name}'} for name in (
        'hookrelay.signing.encryption-key', 'hookrelay.signing.decryption-keys',
        'spring.datasource.password', 'spring.rabbitmq.password', 'postgres-superuser-password',
        'rabbitmq-application-password.conf')},
}

COMPLIANT_CADDYFILE = '''{
\temail {$ACME_EMAIL}
\tadmin off
\tlog {
\t\tformat filter {
\t\t\trequest>headers>X-Api-Key delete
\t\t\trequest>headers>Authorization delete
\t\t\trequest>headers>Proxy-Authorization delete
\t\t\trequest>headers>Cookie delete
\t\t\tresp_headers>Set-Cookie delete
\t\t\twrap json
\t\t}
\t}
\tservers {
\t\ttimeouts {
\t\t\tread_body 10s
\t\t\tread_header 5s
\t\t\tidle 2m
\t\t}
\t\tmax_header_size 16KB
\t}
}

{$HOOKRELAY_PUBLIC_HOST} {
\tencode zstd gzip
\trequest_body {
\t\tmax_size 1MB
\t}
\theader {
\t\tStrict-Transport-Security "max-age=31536000; includeSubDomains"
\t\tX-Content-Type-Options "nosniff"
\t\tReferrer-Policy "no-referrer"
\t\t-Server
\t}
\t# The public listener exposes no management surface.
\t@actuator path /actuator /actuator/*
\trespond @actuator 404
\treverse_proxy backend:8080 {
\t\theader_up -X-Forwarded-Prefix
\t\theader_up -X-Forwarded-Port
\t\theader_up -X-Forwarded-Ssl
\t\theader_up -Forwarded
\t\thealth_uri /actuator/health/readiness
\t\thealth_port 9090
\t}
\tlog {
\t\toutput stdout
\t\tformat filter {
\t\t\trequest>headers>X-Api-Key delete
\t\t\trequest>headers>Authorization delete
\t\t\trequest>headers>Proxy-Authorization delete
\t\t\trequest>headers>Cookie delete
\t\t\tresp_headers>Set-Cookie delete
\t\t\twrap json
\t\t}
\t}
}
'''

BOGONS = ('0.0.0.0/8, 10.0.0.0/8, 100.64.0.0/10, 127.0.0.0/8, 169.254.0.0/16, 172.16.0.0/12, '
          '192.0.0.0/24, 192.0.2.0/24, 192.88.99.0/24, 192.168.0.0/16, 198.18.0.0/15, '
          '198.51.100.0/24, 203.0.113.0/24, 224.0.0.0/4, 240.0.0.0/4')
COMPLIANT_POLICY = f'''table inet hookrelay_egress {{
\tset bogons_v4 {{
\t\ttype ipv4_addr
\t\tflags interval
\t\telements = {{ {BOGONS} }}
\t}}
\tset platform_v4 {{
\t\ttype ipv4_addr
\t\tflags interval
\t\telements = {{ 168.63.129.16/32 }}
\t}}
\tset backup_endpoints_v4 {{
\t\ttype ipv4_addr
\t\tflags interval
\t}}
\tchain forward {{
\t\ttype filter hook forward priority -10; policy accept;
\t\tiifname "hr-egress" jump from_egress
\t\tiifname "hr-data" jump from_data
\t\tiifname "hr-backup" jump from_backup
\t\toifname "hr-backup" ct state new counter name "backup_denied" drop
\t\toifname "hr-ingress" ct state new jump edge_admission
\t}}
\tchain edge_admission {{
\t}}
\tchain edge_sources_only {{
\t\tip saddr @edge_sources_v4 return
\t\tcounter name "edge_admission_denied" drop
\t}}
\tchain from_egress {{
\t\tmeta nfproto ipv6 counter name "egress_denied_ipv6" drop
\t\tip saddr != 172.28.0.0/24 counter drop
\t\tct state established,related accept
\t\tip daddr @bogons_v4 counter drop
\t\ttcp dport 443 accept
\t\tcounter drop
\t}}
\tchain from_data {{
\t\tct state established,related accept
\t\tip saddr 172.29.0.20 ip daddr 172.29.0.10 tcp dport 5432 accept
\t\tip saddr 172.29.0.20 ip daddr 172.29.0.11 tcp dport 5672 accept
\t\tcounter drop
\t}}
\tchain backup_targets {{
\t}}
\tchain backup_targets_only {{
\t\tip daddr @backup_endpoints_v4 tcp dport 443 accept
\t\tcounter name "backup_denied" drop
\t}}
\tchain from_backup {{
\t\tmeta nfproto ipv6 counter name "backup_denied" drop
\t\tip saddr != 172.31.0.10 counter name "backup_denied" drop
\t\tct state established,related accept
\t\tip daddr @bogons_v4 counter name "backup_denied" drop
\t\tip daddr @platform_v4 counter name "backup_denied" drop
\t\tjump backup_targets
\t\ttcp dport 443 accept
\t\tcounter name "backup_denied" drop
\t}}
\tchain input {{
\t\ttype filter hook input priority 0; policy drop;
\t\tiif "lo" accept
\t\tct state established,related accept
\t\ttcp dport {{ 80, 443 }} jump edge_admission
\t\tudp dport 443 jump edge_admission
\t\ttcp dport {{ 80, 443 }} accept
\t\tudp dport 443 accept
\t\tcounter drop
\t}}
}}
'''


def compliant():
    return copy.deepcopy(COMPLIANT_CONFIG)


def rules(violations):
    return {violation.rule for violation in violations}


class ComposePolicyTest(unittest.TestCase):

    # ==================== COMPLIANT CONFIGURATION ====================

    def test_givenCompliantConfig_whenChecked_thenNoViolation(self):
        # Given
        config, caddyfile, policy = compliant(), COMPLIANT_CADDYFILE, COMPLIANT_POLICY

        # When
        violations = verify.check_all(config, caddyfile, policy)

        # Then
        self.assertEqual([], violations)

    # ==================== PUBLISHED PORTS (criterion 1) ====================

    def test_givenBackendPublishesPort_whenChecked_thenViolation(self):
        # Given
        config = compliant()
        config['services']['backend']['ports'] = [
            {'mode': 'ingress', 'target': 9090, 'published': '9090', 'protocol': 'tcp'}]

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn('published-ports', rules(violations))

    def test_givenCaddyPublishesAnExtraPort_whenChecked_thenViolation(self):
        # Given
        config = compliant()
        config['services']['caddy']['ports'].append(
            {'mode': 'ingress', 'target': 2019, 'published': '2019', 'protocol': 'tcp'})

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn('published-ports', rules(violations))

    def test_givenCaddyPortNotPublishedOnIpv4Only_whenChecked_thenViolation(self):
        # Given: without host_ip 0.0.0.0 Docker also listens on [::] through docker-proxy, and those
        # connections reach Caddy through the host's input chain instead of the forward chain.
        mutations = {
            'host_ip absent': lambda port: port.pop('host_ip'),
            'host_ip ::': lambda port: port.update(host_ip='::'),
            'host_ip empty': lambda port: port.update(host_ip=''),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                config = compliant()
                mutate(config['services']['caddy']['ports'][1])

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn('published-ports', rules(violations))

    def test_givenDatabaseOnHostNetwork_whenChecked_thenViolation(self):
        # Given
        config = compliant()
        config['services']['postgres']['network_mode'] = 'host'

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn('published-ports', rules(violations))

    # ==================== NETWORKS AND ADDRESSES (criterion 2) ====================

    def test_givenDataNetworkNotInternal_whenChecked_thenViolation(self):
        # Given
        config = compliant()
        config['networks']['data']['internal'] = False

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn('internal-networks', rules(violations))

    def test_givenEgressNetworkWithIpv6_whenChecked_thenViolation(self):
        # Given
        config = compliant()
        config['networks']['egress']['enable_ipv6'] = True

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn('internal-networks', rules(violations))

    def test_givenEgressSubnetChanged_whenChecked_thenViolation(self):
        # Given
        config = compliant()
        config['networks']['egress']['ipam']['config'][0]['subnet'] = '172.31.0.0/24'

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn('internal-networks', rules(violations))

    def test_givenBackendWithoutStaticDataAddress_whenChecked_thenViolation(self):
        # Given
        config = compliant()
        config['services']['backend']['networks']['data'] = None

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn('static-addresses', rules(violations))

    def test_givenPostgresOnEgressNetwork_whenChecked_thenViolation(self):
        # Given
        config = compliant()
        config['services']['postgres']['networks']['egress'] = {'ipv4_address': '172.28.0.30'}

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn('service-networks', rules(violations))

    # ==================== SECRETS (criterion 3) ====================

    def test_givenSecretPassedAsEnvironment_whenChecked_thenViolation(self):
        # Given
        config = compliant()
        config['services']['backend']['environment']['SPRING_DATASOURCE_PASSWORD'] = 'example'

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn('secret-in-environment', rules(violations))

    def test_givenSecretLikeEnvironmentNames_whenChecked_thenEveryOneIsAViolation(self):
        for name in ('SIGNING_ENCRYPTION_KEY', 'SPRING_RABBITMQ_PASSWORD', 'POSTGRES_PASSWORD',
                     'RABBITMQ_DEFAULT_PASS', 'HOOKRELAY_DEV_API_KEY', 'GRAFANA_ADMIN_PASSWORD',
                     'SOME_API_TOKEN', 'SPRING_APPLICATION_JSON'):
            with self.subTest(name=name):
                # Given
                config = compliant()
                config['services']['rabbitmq'].setdefault('environment', {})[name] = 'value'

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn('secret-in-environment', rules(violations))

    def test_givenRelaxedSigningVariableInBackend_whenChecked_thenViolation(self):
        # Spring's relaxed binding of hookrelay.signing.*: each would outrank the rendered file.
        for name in ('HOOKRELAY_SIGNING_ENCRYPTIONKEY', 'HOOKRELAY_SIGNING_DECRYPTIONKEYS_V1',
                     'HOOKRELAY_SIGNING_KEYVERSION', 'HOOKRELAY_SIGNING_REENCRYPTONSTARTUP',
                     'HOOKRELAY_SIGNING_VERIFYONSTARTUP', 'hookrelay_signing_decryptionkeys_v2',
                     'hookrelay.signing.encryption-key', 'HOOKRELAY_SIGNING'):
            with self.subTest(name=name):
                # Given
                config = compliant()
                config['services']['backend']['environment'][name] = 'value'

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn(verify.Violation('secret-in-environment', f'backend sets {name} in its environment'),
                              violations)

    def test_givenSigningPlaceholdersAndOtherHookRelayVariables_whenChecked_thenNoSecretViolation(self):
        # Given: the placeholder variables of application.yml and the non-signing HOOKRELAY_* settings
        config = compliant()
        config['services']['backend']['environment'].update({
            'SIGNING_KEY_VERSION': 'v2', 'SIGNING_REENCRYPT_ON_STARTUP': 'true', 'SIGNING_VERIFY_ON_STARTUP': 'true',
            'HOOKRELAY_ENVIRONMENT': 'beta', 'HOOKRELAY_DELIVERY_DISPATCHER_INSTANCEID': 'beta-1'})

        # When
        violations = verify.check_config(config)

        # Then
        self.assertNotIn('secret-in-environment', rules(violations))

    def test_givenFileReferenceVariables_whenChecked_thenNoSecretViolation(self):
        # Given
        config = compliant()

        # When
        violations = verify.check_config(config)

        # Then
        self.assertNotIn('secret-in-environment', rules(violations))
        self.assertIn('POSTGRES_PASSWORD_FILE', config['services']['postgres']['environment'])

    def test_givenBackendWithoutSecretFile_whenChecked_thenViolation(self):
        # Given
        config = compliant()
        config['services']['backend']['secrets'].pop()

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn('secret-files', rules(violations))

    def test_givenBackendWithoutOneOfItsSecrets_whenChecked_thenThatSecretIsNamed(self):
        for name in verify.BACKEND_SECRETS:
            with self.subTest(secret=name):
                # Given: the key ring of retired signing keys included (remediation step R8.4)
                config = compliant()
                backend = config['services']['backend']
                backend['secrets'] = [item for item in backend['secrets'] if item['source'] != name]

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn(verify.Violation('secret-files', f'backend does not mount /run/secrets/{name}'),
                              violations)

    # ==================== BACKEND AND CONTAINER HARDENING (criterion 4) ====================

    def test_givenBackendHardeningRemoved_whenChecked_thenViolation(self):
        mutations = {
            'writable root filesystem': lambda backend: backend.update(read_only=False),
            'capabilities kept': lambda backend: backend.pop('cap_drop'),
            'capability added': lambda backend: backend.update(cap_add=['NET_ADMIN']),
            'privilege escalation': lambda backend: backend.update(security_opt=[]),
            'no tmpfs': lambda backend: backend.pop('tmpfs'),
            'no memory limit': lambda backend: backend.update(deploy={}),
            'short grace period': lambda backend: backend.update(stop_grace_period='10s'),
            'local profile': lambda backend: backend['environment'].update(SPRING_PROFILES_ACTIVE='local'),
            'privileged': lambda backend: backend.update(privileged=True),
            'trust store override': lambda backend: backend['environment'].update(
                JAVA_TOOL_OPTIONS='-Djavax.net.ssl.trustStore=/x.p12'),
        }
        for label, mutate in mutations.items():
            with self.subTest(mutation=label):
                # Given
                config = compliant()
                mutate(config['services']['backend'])

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn('backend-hardening', rules(violations))

    def test_givenOperatorSwitchMissing_whenChecked_thenViolation(self):
        for name in ('FANOUT_ENABLED', 'DELIVERY_DISPATCHER_ENABLED', 'SIGNING_REENCRYPT_ON_STARTUP',
                     'SIGNING_VERIFY_ON_STARTUP'):
            with self.subTest(name=name):
                # Given
                config = compliant()
                config['services']['backend']['environment'].pop(name)

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn('backend-hardening', rules(violations))

    def test_givenServiceRunningWithCapabilities_whenChecked_thenViolation(self):
        for service in ('caddy', 'postgres', 'rabbitmq'):
            with self.subTest(service=service):
                # Given
                config = compliant()
                config['services'][service]['cap_drop'] = []

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn('container-hardening', rules(violations))

    def test_givenServiceWithoutLogRotation_whenChecked_thenViolation(self):
        # Given
        config = compliant()
        config['services']['rabbitmq']['logging'] = {'driver': 'json-file'}

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn('container-hardening', rules(violations))

    def test_givenPostgresLoggingParameters_whenChecked_thenViolation(self):
        # Given
        config = compliant()
        config['services']['postgres']['command'] = ['postgres']

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn('postgres-logging', rules(violations))

    # ==================== POSTGRESQL READINESS (v0.1.1) ====================

    def test_givenSocketHealthCheckOfV010_whenChecked_thenReadinessViolation(self):
        # Given
        config = compliant()
        config['services']['postgres']['healthcheck']['test'] = ['CMD', 'pg_isready', '-U', 'postgres', '-d', 'hookrelay']

        # When
        violations = verify.check_config(config)

        # Then
        self.assertEqual([v.rule for v in violations], ['postgres-readiness'])
        self.assertIn('expected TCP to 127.0.0.1', violations[0].detail)

    def test_givenTcpHealthCheckForms_whenChecked_thenNoReadinessViolation(self):
        for test in (['CMD', 'pg_isready', '-h', '127.0.0.1', '-p', '5432', '-U', 'postgres'],
                     ['CMD', 'pg_isready', '-h127.0.0.1', '-U', 'postgres'],
                     ['CMD-SHELL', "psql --host=127.0.0.1 --username=$${POSTGRES_USER} --command='SELECT 1'"]):
            with self.subTest(test=test):
                # Given
                config = compliant()
                config['services']['postgres']['healthcheck']['test'] = test

                # When
                violations = verify.check_readiness(config)

                # Then
                self.assertEqual(violations, [])

    def test_givenSocketDirectoryOrMissingHealthCheck_whenChecked_thenReadinessViolation(self):
        for healthcheck in ({'test': ['CMD', 'pg_isready', '-h', '/var/run/postgresql']},
                            {'test': ['CMD', 'true']}, {'test': ['NONE']}, None):
            with self.subTest(healthcheck=healthcheck):
                # Given
                config = compliant()
                config['services']['postgres']['healthcheck'] = healthcheck

                # When
                violations = verify.check_readiness(config)

                # Then
                self.assertEqual(rules(violations), {'postgres-readiness'})

    def test_givenDisabledHealthCheckWithTcpTest_whenChecked_thenReadinessViolation(self):
        # Given: Compose keeps the test, but Docker runs none (Healthcheck.Test becomes ["NONE"])
        config = compliant()
        config['services']['postgres']['healthcheck']['disable'] = True

        # When
        violations = verify.check_readiness(config)

        # Then
        self.assertEqual(len(violations), 1)
        self.assertIn('disabled', violations[0].detail)

    def test_givenShellControlSyntaxInCmdShell_whenChecked_thenReadinessViolation(self):
        for command in ('pg_isready -h 127.0.0.1 || true', 'pg_isready -h 127.0.0.1; exit 0',
                        'pg_isready -h 127.0.0.1 && true', 'pg_isready -h 127.0.0.1 | cat',
                        'pg_isready -h 127.0.0.1 > /dev/null', 'pg_isready -h $(echo 127.0.0.1)',
                        'pg_isready -h `echo 127.0.0.1`', '(pg_isready -h 127.0.0.1)',
                        'pg_isready -h 127.0.0.1 &', 'pg_isready -h 127.0.0.1\ntrue'):
            with self.subTest(command=command):
                # Given
                config = compliant()
                config['services']['postgres']['healthcheck']['test'] = ['CMD-SHELL', command]

                # When
                violations = verify.check_readiness(config)

                # Then
                self.assertEqual(rules(violations), {'postgres-readiness'})
                self.assertIn('shell control syntax', violations[0].detail)

    def test_givenOtherExplicitPort_whenChecked_thenReadinessViolation(self):
        for port_arguments in (['-p', '5433'], ['-p5433'], ['--port', '6432'], ['--port=15432']):
            with self.subTest(port=port_arguments):
                # Given
                config = compliant()
                config['services']['postgres']['healthcheck']['test'] = [
                    'CMD', 'pg_isready', '-h', '127.0.0.1', *port_arguments, '-U', 'postgres']

                # When
                violations = verify.check_readiness(config)

                # Then
                self.assertEqual(len(violations), 1)
                self.assertIn('expected 5432', violations[0].detail)

    def test_givenOmittedOrDefaultPort_whenChecked_thenNoReadinessViolation(self):
        for port_arguments in ([], ['-p', '5432'], ['-p5432'], ['--port=5432']):
            with self.subTest(port=port_arguments):
                # Given
                config = compliant()
                config['services']['postgres']['healthcheck']['test'] = [
                    'CMD', 'pg_isready', '-h', '127.0.0.1', *port_arguments]
                config['services']['postgres']['environment']['PGPORT'] = '5432'

                # When / Then
                self.assertEqual(verify.check_readiness(config), [])

    def test_givenEnvironmentThatMovesTheCheck_whenChecked_thenReadinessViolation(self):
        for variable, value in (('PGPORT', '6543'), ('PGHOSTADDR', '10.0.0.5'), ('PGSERVICE', 'other')):
            with self.subTest(variable=variable):
                # Given
                config = compliant()
                config['services']['postgres']['environment'][variable] = value

                # When
                violations = verify.check_readiness(config)

                # Then
                self.assertEqual(len(violations), 1)
                self.assertIn(variable, violations[0].detail)

    def test_givenConnectionStringAsDatabase_whenChecked_thenReadinessViolation(self):
        for database in (['--dbname=postgresql://db.example:5433/hookrelay'], ['-d', 'host=10.0.0.5 port=5433']):
            with self.subTest(database=database):
                # Given
                config = compliant()
                config['services']['postgres']['healthcheck']['test'] = [
                    'CMD', 'psql', '--host=127.0.0.1', *database, '--command=SELECT 1']

                # When
                violations = verify.check_readiness(config)

                # Then
                self.assertEqual(len(violations), 1)
                self.assertIn('connection string', violations[0].detail)

    def test_givenBackendStartsWithoutPostgresHealth_whenChecked_thenReadinessViolation(self):
        # Given
        config = compliant()
        config['services']['backend']['depends_on']['postgres']['condition'] = 'service_started'

        # When
        violations = verify.check_readiness(config)

        # Then
        self.assertEqual(len(violations), 1)
        self.assertIn('service_healthy', violations[0].detail)

    # ==================== IMAGES (criterion 5) ====================

    def test_givenImageWithoutDigest_whenChecked_thenViolation(self):
        # Given
        config = compliant()
        config['services']['postgres']['image'] = 'postgres:18.7-alpine'

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn('image-digest', rules(violations))

    # ==================== CADDY EDGE ====================

    def test_givenCaddyfileWithoutActuatorBlock_whenChecked_thenViolation(self):
        # Given
        caddyfile = COMPLIANT_CADDYFILE.replace('\t@actuator path /actuator /actuator/*\n', '') \
            .replace('\trespond @actuator 404\n', '')

        # When
        violations = verify.check_caddyfile(caddyfile)

        # Then
        self.assertIn('caddy-edge', rules(violations))

    def test_givenCaddyfileEdgeControlRemoved_whenChecked_thenViolation(self):
        removals = {
            'HSTS': '\t\tStrict-Transport-Security "max-age=31536000; includeSubDomains"\n',
            'body cap': '\trequest_body {\n\t\tmax_size 1MB\n\t}\n',
            'nosniff': '\t\tX-Content-Type-Options "nosniff"\n',
            'referrer policy': '\t\tReferrer-Policy "no-referrer"\n',
            'server banner': '\t\t-Server\n',
            'forwarded prefix': '\t\theader_up -X-Forwarded-Prefix\n',
            'forwarded header': '\t\theader_up -Forwarded\n',
            'admin api': '\tadmin off\n',
            'header timeout': '\t\t\tread_header 5s\n',
            'header size': '\t\tmax_header_size 16KB\n',
        }
        for label, text in removals.items():
            with self.subTest(control=label):
                # Given
                self.assertIn(text, COMPLIANT_CADDYFILE)
                caddyfile = COMPLIANT_CADDYFILE.replace(text, '')

                # When
                violations = verify.check_caddyfile(caddyfile)

                # Then
                self.assertIn('caddy-edge', rules(violations))

    def test_givenActuatorMatcherWithoutWildcard_whenChecked_thenViolation(self):
        # Given
        caddyfile = COMPLIANT_CADDYFILE.replace('@actuator path /actuator /actuator/*',
                                                '@actuator path /actuator/health')

        # When
        violations = verify.check_caddyfile(caddyfile)

        # Then
        self.assertIn('caddy-edge', rules(violations))

    def test_givenProxyToManagementPort_whenChecked_thenViolation(self):
        # Given
        caddyfile = COMPLIANT_CADDYFILE.replace('reverse_proxy backend:8080', 'reverse_proxy backend:9090')

        # When
        violations = verify.check_caddyfile(caddyfile)

        # Then
        self.assertIn('caddy-edge', rules(violations))

    def test_givenBodyCapBelowApplicationCap_whenChecked_thenViolation(self):
        # Given
        caddyfile = COMPLIANT_CADDYFILE.replace('max_size 1MB', 'max_size 64KB')

        # When
        violations = verify.check_caddyfile(caddyfile)

        # Then
        self.assertIn('caddy-edge', rules(violations))

    def test_givenGlobalOrSmokeLogWithoutApiKeyRedaction_whenChecked_thenViolation(self):
        # Global logger redaction missing (Caddy error log would leak X-Api-Key)
        no_global_filter = COMPLIANT_CADDYFILE.replace('\t\t\trequest>headers>X-Api-Key delete\n', '', 1)
        self.assertIn('caddy-edge', rules(verify.check_caddyfile(no_global_filter)))

        # Smoke Caddyfile global logger redaction missing
        prod = '{\n\tlog {\n\t\tformat filter {\n\t\t\trequest>headers>X-Api-Key delete\n\t\t\trequest>headers>Authorization delete\n\t\t\trequest>headers>Proxy-Authorization delete\n\t\t\trequest>headers>Cookie delete\n\t\t\twrap json\n\t\t}\n\t}\n}\n{$HOST} {\n\timport /etc/caddy/hookrelay-site.caddy\n}\n'
        smoke_unfiltered = '{\n\tadmin off\n}\n{$HOST} {\n\timport /etc/caddy/hookrelay-site.caddy\n}\n'
        self.assertIn('caddy-edge', rules(verify.check_smoke_caddyfile(prod, smoke_unfiltered)))

    def test_givenImportedSite_whenResolved_thenSnippetIsInlined(self):
        # Given
        files = {'/etc/caddy/site.caddy': '@actuator path /actuator/*\n'}
        text = '{$HOST} {\n\timport /etc/caddy/site.caddy\n}\n'

        # When
        resolved = verify.resolve_imports(text, files.__getitem__)

        # Then
        self.assertIn('@actuator path /actuator/*', resolved)
        self.assertNotIn('import', resolved)

    # ==================== EGRESS POLICY CONSISTENCY ====================

    def test_givenPolicyMissingABogonRange_whenChecked_thenViolation(self):
        # Given
        policy = COMPLIANT_POLICY.replace('169.254.0.0/16, ', '')

        # When
        violations = verify.check_egress_policy(policy)

        # Then
        self.assertIn('egress-policy', rules(violations))

    def test_givenPolicyWithoutIpv6Drop_whenChecked_thenViolation(self):
        # Given
        policy = COMPLIANT_POLICY.replace('\t\tmeta nfproto ipv6 counter name "egress_denied_ipv6" drop\n', '')

        # When
        violations = verify.check_egress_policy(policy)

        # Then
        self.assertIn('egress-policy', rules(violations))

    def test_givenPolicyAllowingAnotherPort_whenChecked_thenViolation(self):
        # Given
        policy = COMPLIANT_POLICY.replace('tcp dport 443 accept', 'tcp dport { 80, 443 } accept')

        # When
        violations = verify.check_egress_policy(policy)

        # Then
        self.assertIn('egress-policy', rules(violations))

    def test_givenPolicyWithChangedDataAddress_whenChecked_thenViolation(self):
        # Given
        policy = COMPLIANT_POLICY.replace('ip daddr 172.29.0.10 tcp dport 5432', 'ip daddr 172.29.0.12 tcp dport 5432')

        # When
        violations = verify.check_egress_policy(policy)

        # Then
        self.assertIn('egress-policy', rules(violations))

    def test_givenBackupEgressPolicyWeakened_whenChecked_thenViolation(self):
        mutations = {
            'missing forward backup egress jump': lambda p: p.replace(
                '\t\tiifname "hr-backup" jump from_backup\n', ''),
            'missing inbound hr-backup drop': lambda p: p.replace(
                '\t\toifname "hr-backup" ct state new counter name "backup_denied" drop\n', ''),
            'backup allows non-postgres source': lambda p: p.replace(
                '\t\tip saddr != 172.31.0.10 counter name "backup_denied" drop\n', ''),
            'backup omits platform drop': lambda p: p.replace(
                '\t\tip daddr @platform_v4 counter name "backup_denied" drop\n', ''),
            'backup allows port 80': lambda p: p.replace(
                '\tchain from_backup {\n\t\tmeta nfproto ipv6',
                '\tchain from_backup {\n\t\ttcp dport 80 accept\n\t\tmeta nfproto ipv6'),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                policy = mutate(COMPLIANT_POLICY)
                self.assertNotEqual(COMPLIANT_POLICY, policy)
                self.assertIn('egress-policy', rules(verify.check_egress_policy(policy)))

    # ==================== EDGE ADMISSION (decision D-07) ====================

    def test_givenEdgeAdmissionBypassable_whenChecked_thenViolation(self):
        # Given: every path into Caddy must pass the admission chain before it is accepted
        mutations = {
            'forward path without admission': lambda p: p.replace(
                '\t\toifname "hr-ingress" ct state new jump edge_admission\n', ''),
            'input accepts TCP 80/443 without admission': lambda p: p.replace(
                '\t\ttcp dport { 80, 443 } jump edge_admission\n', ''),
            'input accepts UDP 443 without admission': lambda p: p.replace(
                '\t\tudp dport 443 jump edge_admission\n', ''),
            'input admission after the accept': lambda p: p.replace(
                '\t\ttcp dport { 80, 443 } jump edge_admission\n\t\tudp dport 443 jump edge_admission\n'
                '\t\ttcp dport { 80, 443 } accept\n\t\tudp dport 443 accept\n',
                '\t\ttcp dport { 80, 443 } accept\n\t\tudp dport 443 accept\n'
                '\t\ttcp dport { 80, 443 } jump edge_admission\n\t\tudp dport 443 jump edge_admission\n'),
            'input accepts 443 for any protocol': lambda p: p.replace(
                '\t\tcounter drop\n\t}\n}', '\t\tth dport 443 accept\n\t\tcounter drop\n\t}\n}'),
            'admission chain missing': lambda p: p.replace('\tchain edge_admission {\n\t}\n', ''),
            'admission admits IPv6': lambda p: p.replace(
                '\t\tip saddr @edge_sources_v4 return\n',
                '\t\tip saddr @edge_sources_v4 return\n\t\tmeta nfproto ipv6 return\n'),
            'admission does not end with a drop': lambda p: p.replace(
                '\t\tcounter name "edge_admission_denied" drop\n', ''),
            'admission chain without the source set': lambda p: p.replace(
                '\t\tip saddr @edge_sources_v4 return\n', '\t\tip saddr 0.0.0.0/0 return\n'),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                policy = mutate(COMPLIANT_POLICY)
                self.assertNotEqual(COMPLIANT_POLICY, policy, 'the mutation must change the policy')

                # When
                violations = verify.check_egress_policy(policy)

                # Then
                self.assertIn('egress-policy', rules(violations))


STAGING_CONFIG = {
    'name': 'hookrelay-staging-receiver',
    'services': {
        'receiver': {
            **HARDENED,
            'image': f'python:3.13.18-alpine@{DIGEST}',
            'user': '10003:10003',
            'command': ['python3', '/opt/receiver/smoke-receiver.py', '--plain-http', '8080',
                        '--log-dir', '/var/log/receiver'],
            'deploy': {'resources': {'limits': {'memory': '134217728'}}},
            'networks': {'receiver': None},
        },
        'caddy': {
            **HARDENED,
            'image': f'caddy:2.11.9-alpine@{DIGEST}',
            'user': '10002:10002',
            'ports': copy.deepcopy(COMPLIANT_CONFIG['services']['caddy']['ports']),
            'deploy': {'resources': {'limits': {'memory': '134217728'}}},
            'networks': {'receiver': None},
        },
    },
    'networks': {'receiver': {'driver': 'bridge'}},
}


class StagingReceiverTest(unittest.TestCase):

    # ==================== STAGING RECEIVER (ruling X-20) ====================

    def test_givenCompliantStagingReceiver_whenChecked_thenNoViolation(self):
        # Given
        config = copy.deepcopy(STAGING_CONFIG)

        # When
        violations = verify.check_staging_receiver(config)

        # Then
        self.assertEqual([], violations)

    def test_givenStagingReceiverDeviation_whenChecked_thenViolation(self):
        mutations = {
            'receiver publishes a port': lambda c: c['services']['receiver'].update(
                ports=[{'target': 8080, 'published': '8080', 'protocol': 'tcp'}]),
            'receiver joins the production egress network': lambda c: c['services']['receiver'][
                'networks'].update(egress=None),
            'receiver serves TLS itself': lambda c: c['services']['receiver'].update(
                command=['python3', '/opt/receiver/smoke-receiver.py', '--log-dir', '/var/log/receiver']),
            'receiver keeps capabilities': lambda c: c['services']['receiver'].update(cap_drop=[]),
            'caddy image unpinned': lambda c: c['services']['caddy'].update(image='caddy:2'),
        }
        for label, mutate in mutations.items():
            with self.subTest(mutation=label):
                # Given
                config = copy.deepcopy(STAGING_CONFIG)
                mutate(config)

                # When
                violations = verify.check_staging_receiver(config)

                # Then
                self.assertIn('staging-receiver', rules(violations))

    # ==================== DEPLOY SCRIPTS ====================

    def test_givenScriptThatDoesNotParse_whenChecked_thenViolation(self):
        # Given
        script = Path(__file__)

        # When
        violations = verify.check_scripts([script], lambda path: False)

        # Then
        self.assertIn('deploy-scripts', rules(violations))


class LiveHelpersTest(unittest.TestCase):

    # ==================== DURATIONS AND SIZES ====================

    def test_givenComposeDurations_whenParsed_thenSeconds(self):
        cases = {'30s': 30, '1m0s': 60, '1m30s': 90, '1h0m0s': 3600, '500ms': 0.5}
        for text, seconds in cases.items():
            with self.subTest(text=text):
                # When / Then
                self.assertEqual(seconds, verify.parse_duration(text))

    def test_givenUnparseableDuration_whenParsed_thenValueError(self):
        # When / Then
        with self.assertRaises(ValueError):
            verify.parse_duration('soon')

    # ==================== GENERATED SECRETS ====================

    def test_givenLiveSmoke_whenSecretsGenerated_thenRenderedByRenderSecretsWithAKeyRing(self):
        with tempfile.TemporaryDirectory(prefix='verify-compose-prod-test-') as scratch:
            # Given
            temp = Path(scratch).resolve()
            temp.chmod(0o700)

            # When
            values = verify.generate_secrets(temp / 'secrets')

            # Then: exactly the secrets block of compose.prod.yml, rendered by the real script
            target = temp / 'secrets'
            self.assertEqual(sorted(verify.secret_names()), sorted(path.name for path in target.iterdir()))
            self.assertEqual(['v0'], [path.name for path in (target / verify.KEYRING_SECRET).iterdir()])
            self.assertEqual(values['spring.datasource.password'],
                             (target / 'spring.datasource.password').read_text())
            self.assertFalse((temp / 'secrets-store').exists())

    # ==================== RUNTIME OBSERVATIONS ====================

    def test_givenInspectedPorts_whenBindingsListed_thenOnlyPublishedOnesReturned(self):
        # Given
        ports = {'8080/tcp': None, '9090/tcp': None,
                 '443/tcp': [{'HostIp': '127.0.0.1', 'HostPort': '55047'}]}

        # When
        bindings = verify.host_bindings(ports)

        # Then
        self.assertEqual([('443/tcp', '127.0.0.1', '55047')], bindings)

    def test_givenEcsLogLines_whenProfileRead_thenProdIsFound(self):
        # Given
        lines = ['{"@timestamp":"x","message":"Starting HookRelayApplication"}',
                 '{"@timestamp":"x","message":"The following 1 profile is active: \\"prod\\""}',
                 'not json']

        # When / Then
        self.assertTrue(verify.profile_active(lines, 'prod'))
        self.assertFalse(verify.profile_active(lines[:1], 'prod'))

    def test_givenInspectedBackendEnvironment_whenSecretVariablesListed_thenOnlyRefusedNamesReturned(self):
        # Given: names as docker inspect lists them (image, Compose file and two stray variables)
        names = ['PATH', 'JAVA_HOME', 'LANG', 'LC_ALL', 'JAVA_VERSION', 'MANAGEMENT_SERVER_ADDRESS',
                 'SPRING_PROFILES_ACTIVE', 'SIGNING_KEY_VERSION', 'SIGNING_REENCRYPT_ON_STARTUP',
                 'SIGNING_VERIFY_ON_STARTUP', 'HOOKRELAY_ENVIRONMENT', 'HOOKRELAY_DELIVERY_DISPATCHER_INSTANCEID',
                 'HOOKRELAY_SIGNING_DECRYPTIONKEYS_V1', 'SPRING_DATASOURCE_PASSWORD']

        # When
        refused = verify.secret_variables(names)

        # Then
        self.assertEqual(['HOOKRELAY_SIGNING_DECRYPTIONKEYS_V1', 'SPRING_DATASOURCE_PASSWORD'], refused)

    def test_givenProductionFirstStartLog_whenScanned_thenEveryConnectionFailureLineFound(self):
        # Given: the v0.1.0 first start on the Azure host, as reproduced locally (v0.1.1)
        lines = ['HikariPool-1 - Starting...',
                 'HikariPool-1 - Default transaction isolation level detection failed '
                 '(An I/O error occurred while sending to the backend.).',
                 'Message    : This connection has been closed.',
                 'Unable to obtain connection from database: This connection has been closed.',
                 'Connection to postgres:5432 refused. Check that the hostname and port are correct',
                 'HikariPool-1 - Start completed.',
                 'Successfully applied 25 migrations to schema "public", now at version v25']

        # When
        failures = verify.connection_failures(lines)

        # Then
        self.assertEqual(failures, lines[1:5])

    def test_givenTimestampedPostgresLog_whenTcpListenerSearched_thenPermanentServerLineUsed(self):
        # Given: the temporary server listens on the socket only, the permanent one on TCP
        lines = ['2026-12-05T23:47:19.265123456Z LOG:  listening on Unix socket "/var/run/postgresql/.s.PGSQL.5432"',
                 '2026-12-05T23:47:19.270000000Z LOG:  database system is ready to accept connections',
                 '2026-12-05T23:47:20.357812345Z LOG:  listening on IPv4 address "0.0.0.0", port 5432']

        # When
        listening = verify.tcp_listening_at(lines)

        # Then
        self.assertEqual(listening, verify.docker_time('2026-12-05T23:47:20.357812Z'))
        self.assertIsNone(verify.tcp_listening_at(lines[:2]))
        self.assertGreater(verify.docker_time('2026-12-05T23:47:21.000000001Z'), listening)

    def test_givenHealthCheckForms_whenArgumentsRead_thenHostFound(self):
        # When / Then
        self.assertEqual(verify.healthcheck_command(['CMD', 'psql', '--host=127.0.0.1']), ['psql', '--host=127.0.0.1'])
        self.assertEqual(verify.healthcheck_command(['CMD-SHELL', "pg_isready -h 127.0.0.1 -d 'a b'"]),
                         ['pg_isready', '-h', '127.0.0.1', '-d', 'a b'])
        self.assertEqual(verify.healthcheck_command(['NONE']), [])
        self.assertIsNone(verify.tcp_host(['pg_isready', '-U', 'postgres']))
        self.assertEqual(verify.tcp_host(['psql', '--host', '127.0.0.1']), '127.0.0.1')

    def test_givenSecretValues_whenSearchedInTexts_thenLeaksNamed(self):
        # Given
        values = {'spring.datasource.password': 'f00dfeed' * 4, 'api key': 'hr_live_abc_def'}
        texts = {'backend logs': 'nothing here', 'caddy logs': 'GET hr_live_abc_def'}

        # When
        leaks = verify.find_leaks(texts, values)

        # Then
        self.assertEqual([('api key', 'caddy logs')], leaks)

    def test_givenExportedDeploymentVars_whenIsolatedComposeEnvBuilt_thenDeploymentAndComposeOverridesRemoved(self):
        # Given: exported deployment variables alongside Docker connection settings
        exported = {
            'PATH': '/usr/bin', 'HOME': '/home/runner',
            'DOCKER_HOST': 'unix:///run/docker.sock', 'DOCKER_CONTEXT': 'default',
            'DOCKER_CONFIG': '/home/runner/.docker', 'DOCKER_TLS_VERIFY': '1',
            'HOOKRELAY_IMAGE': 'evil/other:latest', 'HOOKRELAY_POSTGRES_IMAGE': 'postgres:other',
            'HOOKRELAY_SECRETS_DIR': '/tmp/wrong-secrets', 'HOOKRELAY_ARCHIVE': 'on',
            'FANOUT_ENABLED': 'false', 'DELIVERY_DISPATCHER_ENABLED': 'true',
            'RETENTION_ENABLED': 'true', 'SIGNING_KEY_VERSION': 'v99',
            'COMPOSE_PROJECT_NAME': 'wrong-project', 'COMPOSE_FILE': 'docker-compose.yml',
        }

        # When
        cleaned = verify.isolated_compose_env(exported)

        # Then: Docker settings kept; deployment and Compose overrides removed
        self.assertEqual('unix:///run/docker.sock', cleaned['DOCKER_HOST'])
        self.assertEqual('default', cleaned['DOCKER_CONTEXT'])
        self.assertEqual('/home/runner/.docker', cleaned['DOCKER_CONFIG'])
        for key in ('HOOKRELAY_IMAGE', 'HOOKRELAY_POSTGRES_IMAGE', 'HOOKRELAY_SECRETS_DIR',
                    'HOOKRELAY_ARCHIVE', 'FANOUT_ENABLED', 'DELIVERY_DISPATCHER_ENABLED',
                    'RETENTION_ENABLED', 'SIGNING_KEY_VERSION', 'COMPOSE_PROJECT_NAME', 'COMPOSE_FILE'):
            self.assertNotIn(key, cleaned)



class LiveProbeContractTest(unittest.TestCase):
    """verify-compose.py's poll_until calls probe(remaining) (CodeRabbit PR #35 M16). The live
    check's probes are nested in run_live and only run against a live stack, so this test checks
    their signatures in the source: a zero-argument probe failed the first CI run of the live
    check with TypeError."""

    # ==================== POLLING CONTRACT ====================

    def test_givenLiveCheckSource_whenProbesPassedToPollUntil_thenEachTakesTheRemainingBudget(self):
        # Given
        tree = ast.parse(Path(spec.origin).read_text(encoding='utf-8'))
        functions = {node.name: node for node in ast.walk(tree) if isinstance(node, ast.FunctionDef)}

        # When
        probes = [call.args[0].id for call in ast.walk(tree)
                  if isinstance(call, ast.Call) and isinstance(call.func, ast.Attribute)
                  and call.func.attr == 'poll_until' and call.args and isinstance(call.args[0], ast.Name)]

        # Then
        self.assertTrue(probes)
        for name in probes:
            with self.subTest(probe=name):
                arguments = functions[name].args
                self.assertEqual(1, len(arguments.args) + len(arguments.posonlyargs),
                                 f'{name} must take exactly one positional argument (remaining)')


if __name__ == '__main__':
    unittest.main()
