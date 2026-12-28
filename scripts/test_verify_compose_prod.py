"""Unit tests for scripts/verify-compose-prod.py (remediation step R8.3, ADR-024).

The policy checks run against fixtures shaped like `docker compose config --format json` output of
deploy/compose.prod.yml, plus Caddyfile and nftables texts; no Docker is needed. The live mode is
exercised against real containers by `verify-compose-prod.py --live` in CI.
"""
import ast
import copy
import importlib.util
import json
import os
import re
import subprocess
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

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
            'environment': {'HOOKRELAY_PUBLIC_HOST': 'api.example.com', 'HOOKRELAY_AUTH_HOST': 'auth.example.com',
                            'HOOKRELAY_DASHBOARD_HOST': 'app.example.com', 'ACME_EMAIL': 'ops@example.com'},
            'volumes': [{'type': 'bind', 'source': f'/srv/hookrelay/deploy/caddy/{name}', 'target': f'/etc/caddy/{name}',
                         'read_only': True}
                        for name in ('Caddyfile', 'hookrelay-site.caddy', 'keycloak-site.caddy',
                                     'snippets/edge-hardening.caddy', 'dashboard-site.caddy')],
            'ports': [{'mode': 'ingress', 'host_ip': '0.0.0.0', 'target': target, 'published': str(target),
                       'protocol': protocol}
                      for target, protocol in ((80, 'tcp'), (443, 'tcp'), (443, 'udp'))],
            'deploy': {'resources': {'limits': {'cpus': 0.5, 'memory': '268435456', 'pids': 256}}},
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
                'HOOKRELAY_CONSOLE_ENABLED': 'false',
                'HOOKRELAY_EMAIL_ENABLED': 'false',
                'HOOKRELAY_OIDC_ISSUER': 'https://auth.example.com/realms/hookrelay',
                'HOOKRELAY_OIDC_JWKS_URI': 'http://keycloak-edge:8080/realms/hookrelay/protocol/openid-connect/certs',
                'HOOKRELAY_DASHBOARD_BASE_URL': 'https://app.example.com',
                'HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL': 'http://keycloak-edge:8080',
                'DB_POOL_MAX_SIZE': '24',
            },
            'secrets': [{'source': name, 'target': f'/run/secrets/{name}'}
                        for name in ('hookrelay.signing.encryption-key', 'hookrelay.signing.decryption-keys',
                                     'spring.datasource.password', 'spring.rabbitmq.password',
                                     'hookrelay.console.keycloak-admin.client-secret')],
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
                            'HOOKRELAY_DB_APP_PASSWORD_FILE': '/run/secrets/spring.datasource.password',
                            'HOOKRELAY_KEYCLOAK_DB_PASSWORD_FILE': '/run/secrets/keycloak-db-password'},
            'command': ['postgres', '-c', 'log_parameter_max_length=0', '-c',
                        'log_parameter_max_length_on_error=0', '-c', 'log_lock_waits=on',
                        '-c', 'shared_buffers=256MB', '-c', 'checkpoint_timeout=15min', '-c', 'max_wal_size=4GB'],
            'secrets': [{'source': 'postgres-superuser-password',
                         'target': '/run/secrets/postgres-superuser-password'},
                        {'source': 'spring.datasource.password',
                         'target': '/run/secrets/spring.datasource.password'},
                        {'source': 'keycloak-db-password', 'target': '/run/secrets/keycloak-db-password'}],
            'healthcheck': {'test': ['CMD', 'psql', '--no-psqlrc', '--no-password', '--quiet', '--host=127.0.0.1',
                                     '--port=5432', '--username=postgres', '--dbname=hookrelay',
                                     '--tuples-only', '--command=SELECT 1'],
                            'interval': '5s', 'timeout': '3s', 'retries': 30, 'start_period': '5m0s'},
            'deploy': {'resources': {'limits': {'memory': '1342177280'}}},
            'stop_grace_period': '2m0s',
            'networks': {'data': {'ipv4_address': '172.29.0.10'},
                         'backup': {'ipv4_address': '172.31.0.10', 'gw_priority': 1}},
        },
        'rabbitmq': {
            **HARDENED,
            'image': f'rabbitmq:4.4.2-management@{DIGEST}',
            'user': '999:999',
            'hostname': 'rabbitmq',
            'secrets': [{'source': 'rabbitmq-application-password.conf',
                         'target': '/etc/rabbitmq/conf.d/30-hookrelay-application-password.conf'}],
            'deploy': {'resources': {'limits': {'memory': '1073741824'}}},
            'stop_grace_period': '1m0s',
            'networks': {'data': {'ipv4_address': '172.29.0.11'}},
        },
        'keycloak': {
            **HARDENED,
            'image': f'ghcr.io/lord-lava/hookrelay-keycloak@{DIGEST}',
            'user': '1000:0',
            'command': ['--config-file=/run/secrets/keycloak.conf', 'start', '--optimized', '--import-realm'],
            'tmpfs': ['/tmp:rw,nosuid,nodev,noexec,size=64m',
                      '/opt/keycloak/data/tmp:rw,nosuid,nodev,noexec,size=64m,uid=1000,gid=0,mode=0700',
                      '/opt/keycloak/data/transaction-logs:rw,nosuid,nodev,noexec,size=16m,uid=1000,gid=0,mode=0700'],
            'environment': {
                'KC_DB_URL': 'jdbc:postgresql://postgres:5432/keycloak', 'KC_DB_USERNAME': 'keycloak',
                'KC_DB_POOL_INITIAL_SIZE': '2', 'KC_DB_POOL_MIN_SIZE': '2', 'KC_DB_POOL_MAX_SIZE': '10',
                'KC_HOSTNAME': 'https://auth.example.com', 'KC_HOSTNAME_ADMIN': 'http://localhost:8081',
                'KC_HOSTNAME_STRICT': 'true', 'KC_HOSTNAME_BACKCHANNEL_DYNAMIC': 'true', 'KC_HTTP_ENABLED': 'true',
                'KC_HTTP_PORT': '8080', 'KC_PROXY_HEADERS': 'xforwarded', 'KC_PROXY_TRUSTED_ADDRESSES': '172.30.0.10/32',
                'KC_LOG_CONSOLE_OUTPUT': 'json'},
            'secrets': [{'source': 'keycloak.conf', 'target': '/run/secrets/keycloak.conf'}],
            'volumes': [{'type': 'bind', 'source': '/etc/hookrelay/runtime/keycloak-import',
                         'target': '/opt/keycloak/data/import', 'read_only': True}],
            'healthcheck': {'test': ['CMD-SHELL', "exec 3<>/dev/tcp/127.0.0.1/9000 && printf 'GET /health/ready "
                                                  "HTTP/1.0\\r\\n\\r\\n' >&3 && head -n1 <&3 | grep -q ' 200 '"],
                            'interval': '15s', 'timeout': '3s', 'retries': 3, 'start_period': '5m0s',
                            'start_interval': '5s'},
            'deploy': {'resources': {'limits': {'memory': '1073741824', 'pids': 512}}},
            'stop_grace_period': '30s',
            'depends_on': {'postgres': {'condition': 'service_healthy', 'required': True}},
            'networks': {'edge': {'ipv4_address': '172.30.0.30', 'aliases': ['keycloak-edge']},
                         'data': {'ipv4_address': '172.29.0.12'}},
        },
        # The dashboard (FRONTEND_PLAN step F.3, H.2).
        'frontend': {
            **HARDENED,
            'image': f'ghcr.io/lord-lava/hookrelay-frontend@{DIGEST}',
            'user': '1000:1000',
            'tmpfs': ['/tmp:rw,nosuid,nodev,noexec,size=32m'],
            'environment': {
                'HOOKRELAY_DASHBOARD_ORIGIN': 'https://app.example.com',
                'HOOKRELAY_BACKEND_INTERNAL_URL': 'http://backend:8080',
                'HOOKRELAY_OIDC_ISSUER': 'https://auth.example.com/realms/hookrelay',
                'HOOKRELAY_OIDC_INTERNAL_BASE_URL': 'http://keycloak-edge:8080',
                'HOOKRELAY_OIDC_CLIENT_ID': 'hookrelay-dashboard',
                'HOOKRELAY_OIDC_CLIENT_SECRET_FILE': '/run/secrets/keycloak-dashboard-client-secret',
                'HOOKRELAY_KEYCLOAK_ACCOUNT_URL': 'https://auth.example.com/realms/hookrelay/account'},
            'secrets': [{'source': 'keycloak-dashboard-client-secret',
                         'target': '/run/secrets/keycloak-dashboard-client-secret'}],
            'deploy': {'resources': {'limits': {'memory': '536870912', 'pids': 256}}},
            'stop_grace_period': '15s',
            'networks': {'edge': {'ipv4_address': '172.30.0.40'}},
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
    'secrets': {name: {'file': f'/run/hookrelay/secrets/{name}'} for name in (
        'hookrelay.signing.encryption-key', 'hookrelay.signing.decryption-keys',
        'spring.datasource.password', 'spring.rabbitmq.password', 'postgres-superuser-password',
        'rabbitmq-application-password.conf', 'keycloak.conf', 'keycloak-db-password',
        'keycloak-dashboard-client-secret', 'hookrelay.console.keycloak-admin.client-secret',
        'grafana-admin-password', 'alertmanager-smtp-password', 'alertmanager-heartbeat-url',
        'alertmanager-heartbeat-fail-url')},
}

# Monitoring (ADR-040): Prometheus, Alertmanager and Grafana as compose.prod.yml resolves them.
RUNTIME_DIR = '/etc/hookrelay/runtime'
DEPLOY_DIR = str(verify.DEPLOY.resolve())


def _bind(source, target):
    return {'type': 'bind', 'source': source, 'target': target, 'read_only': True}


def _volume(source, target):
    return {'type': 'volume', 'source': source, 'target': target}


COMPLIANT_CONFIG['services'].update({
    'prometheus': {
        **HARDENED,
        'image': f'prom/prometheus:v3.16.0@{DIGEST}',
        'user': '65534:65534',
        'command': ['--config.file=/etc/prometheus/config/prometheus.prod.yml', '--storage.tsdb.path=/prometheus',
                    '--storage.tsdb.retention.time=15d', '--storage.tsdb.retention.size=2GB',
                    '--no-web.enable-lifecycle', '--web.listen-address=:9090',
                    '--web.external-url=http://localhost:9091', '--enable-feature=expand-external-labels'],
        'environment': {'HOOKRELAY_ENVIRONMENT': 'beta'},
        'volumes': [_bind(f'{DEPLOY_DIR}/observability/prometheus', '/etc/prometheus/config'),
                    _bind(f'{DEPLOY_DIR}/alerts', '/etc/prometheus/alerts'),
                    _volume('prometheus_data', '/prometheus')],
        'deploy': {'resources': {'limits': {'memory': '402653184', 'cpus': 0.5, 'pids': 256}}},
        'networks': {'edge': {'ipv4_address': '172.30.0.50'}, 'data': {'ipv4_address': '172.29.0.50'},
                     'obs': {'ipv4_address': '172.33.0.10'}},
    },
    'alertmanager': {
        **HARDENED,
        'image': f'prom/alertmanager:v0.35.1@{DIGEST}',
        'user': '65534:65534',
        'command': ['--config.file=/etc/alertmanager/config/alertmanager.yml', '--storage.path=/alertmanager',
                    '--cluster.listen-address=', '--web.listen-address=:9093',
                    '--web.external-url=http://localhost:9093'],
        'secrets': [{'source': 'alertmanager-smtp-password', 'target': '/run/secrets/alertmanager-smtp-password'},
                    {'source': 'alertmanager-heartbeat-url', 'target': '/run/secrets/alertmanager-heartbeat-url'},
                    {'source': 'alertmanager-heartbeat-fail-url', 'target': '/run/secrets/alertmanager-heartbeat-fail-url'}],
        'volumes': [_bind(f'{RUNTIME_DIR}/alertmanager', '/etc/alertmanager/config'),
                    _volume('alertmanager_data', '/alertmanager')],
        'deploy': {'resources': {'limits': {'memory': '134217728', 'cpus': 0.25, 'pids': 128}}},
        'networks': {'obs': {'ipv4_address': '172.33.0.20'},
                     'alert-egress': {'ipv4_address': '172.34.0.20', 'gw_priority': 1}},
    },
    'grafana': {
        **HARDENED,
        'image': f'grafana/grafana:13.3.3@{DIGEST}',
        'user': '472:0',
        'tmpfs': ['/tmp:rw,nosuid,nodev,noexec,size=16m'],
        'environment': dict(verify.GRAFANA_ENVIRONMENT, GF_SECURITY_ADMIN_USER='admin',
                            GF_PLUGINS_DISABLE_PLUGINS=','.join(sorted(verify.GRAFANA_DISABLED_PLUGINS))),
        'secrets': [{'source': 'grafana-admin-password', 'target': '/run/secrets/grafana-admin-password'}],
        'volumes': [_bind(f'{DEPLOY_DIR}/observability/grafana/provisioning', '/etc/grafana/provisioning'),
                    _bind(f'{DEPLOY_DIR}/observability/grafana/dashboards', '/var/lib/grafana/dashboards'),
                    _volume('grafana_data', '/var/lib/grafana')],
        'deploy': {'resources': {'limits': {'memory': '402653184', 'cpus': 0.5, 'pids': 256}}},
        'networks': {'obs': {'ipv4_address': '172.33.0.30'}},
    },
})
COMPLIANT_CONFIG['networks'].update({
    'obs': {'driver': 'bridge', 'internal': True, 'enable_ipv6': False,
            'driver_opts': {'com.docker.network.bridge.name': 'hr-obs'},
            'ipam': {'config': [{'subnet': '172.33.0.0/24'}]}},
    'alert-egress': {'driver': 'bridge', 'enable_ipv6': False,
                     'driver_opts': {'com.docker.network.bridge.name': 'hr-alert-egress'},
                     'ipam': {'config': [{'subnet': '172.34.0.0/24'}]}},
})

# The console block of the API site (step A.2 of docs/AUTH_PLAN.md, D).
CONSOLE_BLOCK = '\t@console path_regexp console ^/v1(;[^/]*)?/console(;[^/]*)?(/|$)\n\trespond @console 404\n'

COMPLIANT_CADDYFILE = '''{
\temail {$ACME_EMAIL}
\tadmin off
\tlog {
\t\texclude http.log.error
\t\tformat filter {
\t\t\trequest>headers>X-Api-Key delete
\t\t\trequest>headers>Authorization delete
\t\t\trequest>headers>Proxy-Authorization delete
\t\t\trequest>headers>Cookie delete
\t\t\trequest>headers>Referer delete
\t\t\tresp_headers>Set-Cookie delete
\t\t\trequest>uri query {
\t\t\t\treplace code REDACTED
\t\t\t\treplace state REDACTED
\t\t\t\treplace session_state REDACTED
\t\t\t\treplace iss REDACTED
\t\t\t\treplace key REDACTED
\t\t\t\treplace session_code REDACTED
\t\t\t\treplace client_data REDACTED
\t\t\t\treplace nonce REDACTED
\t\t\t\treplace id_token_hint REDACTED
\t\t\t\treplace login_hint REDACTED
\t\t\t}
\t\t\twrap json
\t\t}
\t}
\tlog edge-errors {
\t\tinclude http.log.error
\t\tlevel DEBUG
\t\tformat filter {
\t\t\trequest>headers>X-Api-Key delete
\t\t\trequest>headers>Authorization delete
\t\t\trequest>headers>Proxy-Authorization delete
\t\t\trequest>headers>Cookie delete
\t\t\trequest>headers>Referer delete
\t\t\tresp_headers>Set-Cookie delete
\t\t\trequest>uri query {
\t\t\t\treplace code REDACTED
\t\t\t\treplace state REDACTED
\t\t\t\treplace session_state REDACTED
\t\t\t\treplace iss REDACTED
\t\t\t\treplace key REDACTED
\t\t\t\treplace session_code REDACTED
\t\t\t\treplace client_data REDACTED
\t\t\t\treplace nonce REDACTED
\t\t\t\treplace id_token_hint REDACTED
\t\t\t\treplace login_hint REDACTED
\t\t\t}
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
\t@console path_regexp console ^/v1(;[^/]*)?/console(;[^/]*)?(/|$)
\trespond @console 404
\treverse_proxy backend:8080 {
\t\theader_up -X-Forwarded-Prefix
\t\theader_up -X-Forwarded-Port
\t\theader_up -X-Forwarded-Ssl
\t\theader_up -Forwarded
\t\thealth_uri /actuator/health/readiness
\t\thealth_port 9090
\t}
\thandle_errors 503 {
\t\theader {
\t\t\tStrict-Transport-Security "max-age=31536000; includeSubDomains"
\t\t\tX-Content-Type-Options "nosniff"
\t\t\t-Server
\t\t\tReferrer-Policy "no-referrer"
\t\t\tContent-Type "application/problem+json"
\t\t\tRetry-After "2"
\t\t\tCache-Control "no-store"
\t\t}
\t\trespond `{"type":"about:blank","title":"Service Unavailable","status":503,"detail":"Database is temporarily unavailable"}` 503
\t}
\thandle_errors 413 502 504 {
\t\theader {
\t\t\tStrict-Transport-Security "max-age=31536000; includeSubDomains"
\t\t\tX-Content-Type-Options "nosniff"
\t\t\t-Server
\t\t\t-Via
\t\t}
\t\theader Referrer-Policy "no-referrer"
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

{$HOOKRELAY_AUTH_HOST} {
\theader {
\t\tStrict-Transport-Security "max-age=31536000; includeSubDomains"
\t\tX-Content-Type-Options "nosniff"
\t\t-Server
\t\t-Via
\t}
\tlog {
\t\toutput stdout
\t\tformat filter {
\t\t\trequest>headers>X-Api-Key delete
\t\t\trequest>headers>Authorization delete
\t\t\trequest>headers>Proxy-Authorization delete
\t\t\trequest>headers>Cookie delete
\t\t\tresp_headers>Set-Cookie delete
\t\t\tresp_headers>Location delete
\t\t\trequest>uri query {
\t\t\t\treplace key REDACTED
\t\t\t\treplace session_code REDACTED
\t\t\t\treplace client_data REDACTED
\t\t\t\treplace state REDACTED
\t\t\t\treplace nonce REDACTED
\t\t\t\treplace id_token_hint REDACTED
\t\t\t\treplace login_hint REDACTED
\t\t\t\treplace code REDACTED
\t\t\t}
\t\t\twrap json
\t\t}
\t}
\tencode zstd gzip
\trequest_body {
\t\tmax_size 64KB
\t}
\theader {
\t\tReferrer-Policy "no-referrer"
\t\tdefer
\t}
\t@keycloak_public path /realms/hookrelay/* /resources/*
\thandle @keycloak_public {
\t\t@client_registration path_regexp client_registration (?i)^/realms/hookrelay/clients-registrations(;[^/]*)?(/|$)
\t\trespond @client_registration 404
\t\treverse_proxy 172.30.0.30:8080 {
\t\t\theader_up -X-Forwarded-Prefix
\t\t\theader_up -X-Forwarded-Port
\t\t\theader_up -X-Forwarded-Ssl
\t\t\theader_up -X-Real-IP
\t\t\theader_up -Forwarded
\t\t}
\t}
\thandle {
\t\trespond 404
\t}
}

{$HOOKRELAY_DASHBOARD_HOST} {
\theader {
\t\tStrict-Transport-Security "max-age=31536000; includeSubDomains"
\t\tX-Content-Type-Options "nosniff"
\t\t-Server
\t\t-Via
\t}
\tencode zstd gzip
\trequest_body {
\t\tmax_size 1MB
\t}
\trequest_body /invitations/stash* {
\t\tmax_size 1KiB
\t}
\theader {
\t\tReferrer-Policy "same-origin"
\t\tdefer
\t}
\treverse_proxy frontend:3000 {
\t\theader_up -X-Forwarded-Prefix
\t\theader_up -X-Forwarded-Port
\t\theader_up -X-Forwarded-Ssl
\t\theader_up -X-Real-IP
\t\theader_up -Forwarded
\t\thealth_uri /healthz
\t}
\tlog {
\t\toutput stdout
\t\tformat filter {
\t\t\trequest>headers>X-Api-Key delete
\t\t\trequest>headers>Authorization delete
\t\t\trequest>headers>Proxy-Authorization delete
\t\t\trequest>headers>Cookie delete
\t\t\trequest>headers>Referer delete
\t\t\tresp_headers>Set-Cookie delete
\t\t\tresp_headers>Location delete
\t\t\tresp_headers>X-Action-Redirect delete
\t\t\trequest>uri query {
\t\t\t\tdelete code
\t\t\t\tdelete state
\t\t\t\tdelete session_state
\t\t\t\tdelete iss
\t\t\t}
\t\t\twrap json
\t\t}
\t}
}
'''

BOGONS = ('0.0.0.0/8, 10.0.0.0/8, 100.64.0.0/10, 127.0.0.0/8, 169.254.0.0/16, 172.16.0.0/12, '
          '192.0.0.0/24, 192.0.2.0/24, 192.88.99.0/24, 192.168.0.0/16, 198.18.0.0/15, '
          '198.51.100.0/24, 203.0.113.0/24, 224.0.0.0/4, 240.0.0.0/4')
COMPLIANT_POLICY = f'''table inet hookrelay_egress
delete table inet hookrelay_egress

table inet hookrelay_egress {{
\tcomment "hookrelay-egress-policy sha256:@POLICY_SHA256@"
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
\t\toifname "hr-kc-egress" ct state new counter name "kc_egress_denied" drop
\t\toifname "hr-alert-egress" ct state new counter name "alert_egress_denied" drop
\t\toifname "hr-obs" iifname != "hr-obs" ct state new counter name "obs_denied" drop
\t\tiifname "hr-egress" jump from_egress
\t\tiifname "hr-data" jump from_data
\t\tiifname "hr-backup" jump from_backup
\t\toifname "hr-backup" ct state new counter name "backup_denied" drop
\t\tiifname "hr-kc-egress" jump from_kc_egress
\t\tiifname "hr-obs" jump from_obs
\t\tiifname "hr-alert-egress" jump from_alert_egress
\t\tiifname "hr-edge" jump from_edge
\t\toifname "hr-ingress" ct state new jump edge_admission
\t\tiifname "hr-*" counter name "unknown_bridge_denied" drop
\t}}
\tchain from_edge {{
\t\tmeta nfproto ipv6 counter name "edge_denied" drop
\t\tct state established,related accept
\t\tct state invalid drop
\t\tip saddr 172.30.0.10 ip daddr 172.30.0.20 tcp dport {{ 8080, 9090 }} accept
\t\tip saddr 172.30.0.50 ip daddr 172.30.0.20 tcp dport 9090 accept
\t\tip saddr {{ 172.30.0.10, 172.30.0.20, 172.30.0.40 }} ip daddr 172.30.0.30 tcp dport 8080 accept
\t\tip saddr 172.30.0.10 ip daddr 172.30.0.40 tcp dport 3000 accept
\t\tip saddr 172.30.0.40 ip daddr 172.30.0.20 tcp dport 8080 accept
\t\tcounter name "edge_denied" drop
\t}}
\tchain from_kc_egress {{
\t\tmeta nfproto ipv6 counter name "kc_egress_denied" drop
\t\tip saddr != 172.32.0.30 counter name "kc_egress_denied" drop
\t\tct state established,related accept
\t\tip daddr @bogons_v4 counter name "kc_egress_denied" drop
\t\tip daddr @platform_v4 counter name "kc_egress_denied" drop
\t\ttcp dport 465 accept
\t\tcounter name "kc_egress_denied" drop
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
\t\tip saddr 172.29.0.12 ip daddr 172.29.0.10 tcp dport 5432 accept
\t\tip saddr 172.29.0.50 ip daddr 172.29.0.11 tcp dport 15692 accept
\t\tcounter drop
\t}}
\tset alert_smtp_v4 {{
\t\ttype ipv4_addr
\t\tflags interval
\t}}
\tchain from_obs {{
\t\tmeta nfproto ipv6 counter name "obs_denied" drop
\t\tct state established,related accept
\t\tct state invalid drop
\t\tip saddr 172.33.0.10 ip daddr 172.33.0.20 tcp dport 9093 accept
\t\tip saddr 172.33.0.30 ip daddr 172.33.0.10 tcp dport 9090 accept
\t\tcounter name "obs_denied" drop
\t}}
\tchain alert_smtp_targets {{
\t}}
\tchain alert_heartbeat_targets {{
\t}}
\tchain from_alert_egress {{
\t\tmeta nfproto ipv6 counter name "alert_egress_denied" drop
\t\tip saddr != 172.34.0.20 counter name "alert_egress_denied" drop
\t\tct state established,related accept
\t\tct state invalid drop
\t\tip daddr @dns_resolvers_v4 meta l4proto {{ tcp, udp }} th dport 53 accept
\t\tip daddr @bogons_v4 counter name "alert_egress_denied" drop
\t\tip daddr @platform_v4 counter name "alert_egress_denied" drop
\t\tjump alert_smtp_targets
\t\tjump alert_heartbeat_targets
\t\tcounter name "alert_egress_denied" drop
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

    def test_givenCaddyWithoutCpuCapOfAtMostHalfACpu_whenChecked_thenCaddyEdgeViolation(self):
        # Given: the cap confines a CPU-exhaustion attack on the public TLS handshake to Caddy
        # (deploy/trivyignore.yaml, CVE-2026-97044) and stays below the host's 0.8 vCPU base, so the
        # backend, the database and delivery keep their CPU and credits while Caddy is saturated.
        mutations = {
            'no CPU limit': lambda limits: limits.pop('cpus'),
            'zero': lambda limits: limits.update(cpus=0),
            'one CPU': lambda limits: limits.update(cpus=1),
            'two CPUs': lambda limits: limits.update(cpus=2),
            'not a number': lambda limits: limits.update(cpus='half'),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                config = compliant()
                mutate(config['services']['caddy']['deploy']['resources']['limits'])

                # When
                violations = verify.check_config(config)

                # Then
                edge = [violation.detail for violation in violations if violation.rule == 'caddy-edge']
                self.assertEqual(1, len(edge), violations)
                self.assertIn('caddy CPU limit is', edge[0])
                self.assertIn('at most 0.5', edge[0])

    def test_givenCaddyCapOfAtMostHalfACpu_whenChecked_thenNoViolation(self):
        for cpus in (0.25, 0.5, '0.5'):
            with self.subTest(cpus=cpus):
                # Given
                config = compliant()
                config['services']['caddy']['deploy']['resources']['limits']['cpus'] = cpus

                # When
                violations = verify.check_config(config)

                # Then
                self.assertEqual([], violations)

    def test_givenCpuLimits_whenCheckedAgainstAMaximum_thenOnlyValuesAboveZeroUpToTheMaximumPass(self):
        cases = {(None, 1): False, (0, 1): False, ('x', 1): False, (0.5, 1): True, (1, 1): True, ('1.0', 1): True,
                 (1.5, 1): False, (0.5, 0.5): True, (0.75, 0.5): False}
        for (cpus, maximum), passes in cases.items():
            with self.subTest(cpus=cpus, maximum=maximum):
                # Given
                limits = {} if cpus is None else {'cpus': cpus}
                service = {'deploy': {'resources': {'limits': limits}}}

                # When
                problem = verify.cpu_limit_problem(service, maximum)

                # Then
                self.assertEqual(passes, problem is None, problem)

    def test_givenResolvedService_whenNanoCpusComputed_thenMatchesDockerInspectUnits(self):
        cases = {'0.5': 500_000_000, 0.25: 250_000_000, 1: 1_000_000_000, None: None}
        for cpus, expected in cases.items():
            with self.subTest(cpus=cpus):
                # Given
                limits = {} if cpus is None else {'cpus': cpus}

                # When
                nano = verify.configured_nano_cpus({'deploy': {'resources': {'limits': limits}}})

                # Then
                self.assertEqual(expected, nano)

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

    def test_givenRabbitmqWithoutItsPasswordFile_whenChecked_thenViolation(self):
        # Step R8.4b: RabbitMQ has no check of its own; started without this file on a new volume it
        # creates its application user with the default password guest (verified with 4.4.1). The
        # file secret is its only guard: Docker refuses to start it while the file is missing.
        mutations = {
            'no password file': lambda config: config['services']['rabbitmq'].pop('secrets'),
            'password file at another path': lambda config: config['services']['rabbitmq']['secrets'][0].update(
                target='/etc/rabbitmq/conf.d/99-other.conf'),
            'password file in the backend as well': lambda config: config['services']['backend']['secrets'].append(
                {'source': 'rabbitmq-application-password.conf', 'target': '/run/secrets/rabbitmq.conf'}),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                config = copy.deepcopy(COMPLIANT_CONFIG)
                mutate(config)

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn('secret-files', rules(violations))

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
        for name in ('FANOUT_ENABLED', 'DELIVERY_DISPATCHER_ENABLED', 'HOOKRELAY_CONSOLE_ENABLED',
                     'HOOKRELAY_EMAIL_ENABLED', 'SIGNING_REENCRYPT_ON_STARTUP', 'SIGNING_VERIFY_ON_STARTUP'):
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

    # ==================== POSTGRESQL MEMORY AND CHECKPOINTS (decision 530) ====================

    def test_givenPostgresWithoutADecidedSetting_whenChecked_thenOneViolationNamesIt(self):
        cases = {
            'no shared_buffers': (lambda postgres: postgres.update(command=[part for part in postgres['command'] if 'shared_buffers' not in part]),
                                  'shared_buffers=None'),
            'a later value wins': (lambda postgres: postgres['command'].extend(['-c', 'max_wal_size=1GB']), 'max_wal_size=1GB'),
            'the old stop grace period': (lambda postgres: postgres.update(stop_grace_period='1m0s'), 'stop_grace_period is 1m0s'),
            'no start period': (lambda postgres: postgres['healthcheck'].pop('start_period'), 'start_period is 0s'),
        }
        for label, (change, message) in cases.items():
            with self.subTest(label):
                # Given
                config = compliant()
                change(config['services']['postgres'])

                # When
                violations = verify.check_config(config)

                # Then
                self.assertEqual(['postgres-settings'], [violation.rule for violation in violations])
                self.assertIn(message, violations[0].detail)

    def test_givenTheDockerDropIn_whenTheHostShutsDown_thenDockerOutlastsPostgresGracePeriod(self):
        # Given: dockerd stops the containers within the longest stop_grace_period plus 5 s
        periods = re.findall(r'^    stop_grace_period: (\w+)$', verify.COMPOSE_FILE.read_text(), re.M)
        longest = max(verify.parse_duration(period) for period in periods)

        # When
        drop_in = (verify.DEPLOY / 'egress' / 'docker-requires-egress.conf').read_text()

        # Then: systemd (90 s by default) waits longer, and the firewall condition is still there
        [timeout] = re.findall(r'^TimeoutStopSec=(\d+)$', drop_in.split('[Service]')[1], re.M)
        self.assertGreaterEqual(longest, verify.POSTGRES_STOP_SECONDS)
        self.assertGreater(int(timeout), longest + 5)
        self.assertIn('ExecStartPre=/usr/sbin/nft list table inet hookrelay_egress', drop_in)

    def test_givenSmokeOverride_whenItsPostgresCommandDiffers_thenViolation(self):
        production = compliant()
        for label, command, expected in (
                ('the production command and statement logging', production['services']['postgres']['command'] + ['-c', 'log_statement=all'], 0),
                ('a setting missing', ['postgres', '-c', 'log_statement=all'], 1), ('no command', None, 1)):
            with self.subTest(label):
                # Given
                smoke = {'services': {'postgres': {'command': command}}}

                # When / Then
                self.assertEqual(expected, len(verify.check_smoke_postgres(production, smoke)))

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

    # ==================== BACKUP REPOSITORY PATH (maintainer decision of 2026-12-09) ====================

    def test_givenPostgresWithTheExpectedRepositoryPath_whenChecked_thenNoViolation(self):
        for expected in (verify.DEFAULT_REPOSITORY_PATH, '/hookrelay-202612'):
            with self.subTest(expected=expected):
                # Given
                config = compliant()
                config['services']['postgres']['environment']['HOOKRELAY_PGBACKREST_REPO_PATH'] = expected

                # When
                violations = verify.check_backup_repository(config, expected)

                # Then
                self.assertEqual([], violations)

    def test_givenPostgresWithoutOrWithAnotherRepositoryPath_whenChecked_thenViolation(self):
        for actual in (None, '/hookrelay', ''):
            with self.subTest(actual=actual):
                # Given: Compose no longer passes the setting, or passes another value than the file's
                config = compliant()
                if actual is not None:
                    config['services']['postgres']['environment']['HOOKRELAY_PGBACKREST_REPO_PATH'] = actual

                # When
                violations = verify.check_backup_repository(config, '/hookrelay-202612')

                # Then
                self.assertEqual({'backup-repository'}, rules(violations))
                self.assertIn('/hookrelay-202612', violations[0].detail)

    def test_givenEnvironmentExample_whenRepositoryPathOverridden_thenOnlyThatLineChanges(self):
        # Given
        example = verify.ENV_EXAMPLE.read_text(encoding='utf-8')

        # When
        overridden = verify.with_repository_path(example, '/hookrelay-verify')

        # Then: the example leaves the setting empty (existing hosts keep /hookrelay)
        self.assertIn('\nHOOKRELAY_PGBACKREST_REPO_PATH=\n', example)
        changed = [(before, after) for before, after in zip(example.splitlines(), overridden.splitlines())
                   if before != after]
        self.assertEqual([('HOOKRELAY_PGBACKREST_REPO_PATH=', 'HOOKRELAY_PGBACKREST_REPO_PATH=/hookrelay-verify')],
                         changed)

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

    def test_givenApiSiteWithoutConsoleBlock_whenChecked_thenViolation(self):
        # Given: the console block of step A.2 removed
        self.assertIn(CONSOLE_BLOCK, COMPLIANT_CADDYFILE)
        caddyfile = COMPLIANT_CADDYFILE.replace(CONSOLE_BLOCK, '')

        # When
        violations = verify.check_caddyfile(caddyfile)

        # Then
        self.assertIn('caddy-edge', rules(violations))
        self.assertTrue(any('path_regexp' in violation.detail for violation in violations))

    def test_givenApiSiteConsoleBlockWithPlainPathMatcher_whenChecked_thenViolation(self):
        variants = {
            'plain path': '\t@console path /v1/console /v1/console/*\n\trespond @console 404\n',
            'plain path beside the regexp': CONSOLE_BLOCK + '\t@legacy path /v1/console/*\n\trespond @legacy 404\n',
            'other expression': '\t@console path_regexp console ^/v1/console(/|$)\n\trespond @console 404\n',
            'not answered 404': CONSOLE_BLOCK.replace('respond @console 404', 'respond @console 403'),
        }
        for label, block in variants.items():
            with self.subTest(variant=label):
                # Given
                caddyfile = COMPLIANT_CADDYFILE.replace(CONSOLE_BLOCK, block)

                # When
                violations = verify.check_caddyfile(caddyfile)

                # Then
                self.assertIn('caddy-edge', rules(violations))

    def test_givenRepositoryApiSite_whenChecked_thenConsoleBlockAccepted(self):
        # Given
        site = (verify.DEPLOY / 'caddy' / 'hookrelay-site.caddy').read_text(encoding='utf-8')

        # When
        violations = [violation for violation in verify.check_api_site(verify.strip_comments(site))
                      if 'console' in violation.detail]

        # Then
        self.assertEqual([], violations)

    def test_givenConsoleIssuerOrJwksUriWrong_whenChecked_thenViolation(self):
        mutations = {
            'http issuer': ('HOOKRELAY_OIDC_ISSUER', 'http://auth.example.com/realms/hookrelay'),
            'other realm': ('HOOKRELAY_OIDC_ISSUER', 'https://auth.example.com/realms/master'),
            'issuer missing': ('HOOKRELAY_OIDC_ISSUER', None),
            'public jwks': ('HOOKRELAY_OIDC_JWKS_URI',
                            'https://auth.example.com/realms/hookrelay/protocol/openid-connect/certs'),
            'jwks missing': ('HOOKRELAY_OIDC_JWKS_URI', None),
            'http dashboard': ('HOOKRELAY_DASHBOARD_BASE_URL', 'http://app.example.com'),
            'dashboard with path': ('HOOKRELAY_DASHBOARD_BASE_URL', 'https://app.example.com/x'),
            'dashboard missing': ('HOOKRELAY_DASHBOARD_BASE_URL', None),
            'public keycloak admin': ('HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL', 'https://auth.example.com'),
            'keycloak admin missing': ('HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL', None),
        }
        for label, (name, value) in mutations.items():
            with self.subTest(mutation=label):
                # Given
                config = compliant()
                environment = config['services']['backend']['environment']
                if value is None:
                    environment.pop(name)
                else:
                    environment[name] = value

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn('backend-hardening', rules(violations))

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

    # ==================== RESTORE NETWORK (restore review, finding M1) ====================

    def test_givenCheckoutPolicyAndHelper_whenRestoreNetworkChecked_thenNoViolation(self):
        # Given the host policy and the restore-network helper of this checkout
        policy = verify.EGRESS_POLICY.read_text(encoding='utf-8')
        helper = verify.RESTORE_NETWORK_HELPER.read_text(encoding='utf-8')
        loader = verify.EGRESS_LOADER.read_text(encoding='utf-8')

        # When
        violations = verify.check_restore_policy(policy, helper, loader) + verify.check_inbound_drop_order(policy)

        # Then
        self.assertEqual([], violations)

    def test_givenRestoreFilterWeakened_whenChecked_thenViolation(self):
        policy = verify.EGRESS_POLICY.read_text(encoding='utf-8')
        helper = verify.RESTORE_NETWORK_HELPER.read_text(encoding='utf-8')
        accept_443 = '\t\ttcp dport 443 accept\n\t\tlimit rate 10/second burst 20 packets log prefix "hookrelay-restore-deny port: "'
        policy_mutations = {
            'no jump to from_restore': lambda p: p.replace('\t\tiifname "hr-restore" jump from_restore\n', ''),
            'no inbound drop': lambda p: p.replace(
                '\t\toifname "hr-restore" ct state new counter name "restore_denied" drop\n', ''),
            'any source': lambda p: p.replace('\t\tip saddr != 172.35.0.0/24 counter name "restore_denied" drop\n', ''),
            'port 80 allowed': lambda p: p.replace(accept_443, '\t\ttcp dport 80 accept\n' + accept_443),
            'platform reachable': lambda p: p.replace(
                '\t\tip daddr @platform_v4 counter name "restore_denied" drop\n', ''),
            '443 before the bogon drop': lambda p: p.replace(
                '\t\tip daddr @bogons_v4 counter name "restore_denied" drop\n', '').replace(
                accept_443, '\t\tip daddr @bogons_v4 counter name "restore_denied" drop\n' + accept_443).replace(
                '\t\tjump backup_targets\n\t\ttcp dport 443 accept\n',
                '\t\ttcp dport 443 accept\n\t\tjump backup_targets\n', 1),
            'no final drop': lambda p: p.replace('\t\tcounter name "restore_denied" drop\n\t}', '\t}'),
            # with HOOKRELAY_BACKUP_EGRESS_V4 the restore's drops would count as backup_denied
            'pinned targets of the backups': lambda p: p.replace('\t\tjump restore_targets\n', '\t\tjump backup_targets\n'),
            'pinned drops counted elsewhere': lambda p: p.replace(
                '"hookrelay-restore-deny target: " level warn\n\t\tcounter name "restore_denied" drop',
                '"hookrelay-restore-deny target: " level warn\n\t\tcounter name "backup_denied" drop'),
            'targets filled in the file': lambda p: p.replace(
                '\tchain restore_targets {\n\t}', '\tchain restore_targets {\n\t\taccept\n\t}'),
        }
        for label, mutate in policy_mutations.items():
            with self.subTest(label):
                # Given a weakened chain
                mutated = mutate(policy)
                self.assertNotEqual(policy, mutated)

                # When / Then
                self.assertIn('egress-policy', rules(verify.check_restore_policy(mutated, helper)))
        helper_mutations = {
            'subnet of hr-backup': helper.replace('restore_subnet=172.35.0.0/24', 'restore_subnet=172.31.0.0/24'),
            'unfiltered bridge name': helper.replace('restore_bridge=hr-restore', 'restore_bridge=br-restore'),
        }
        for label, mutated in helper_mutations.items():
            with self.subTest(label):
                # Given a helper that no longer matches the policy
                self.assertNotEqual(helper, mutated)

                # When / Then
                self.assertIn('egress-policy', rules(verify.check_restore_policy(policy, mutated)))

    def test_givenLoaderWithoutTheRestoreTargets_whenChecked_thenViolation(self):
        # Given a loader that pins only the backup network to HOOKRELAY_BACKUP_EGRESS_V4
        policy = verify.EGRESS_POLICY.read_text(encoding='utf-8')
        helper = verify.RESTORE_NETWORK_HELPER.read_text(encoding='utf-8')
        loader = verify.EGRESS_LOADER.read_text(encoding='utf-8').replace(
            "\t\tprintf 'add rule inet hookrelay_egress restore_targets jump restore_targets_only\\n'\n", '')
        self.assertNotEqual(verify.EGRESS_LOADER.read_text(encoding='utf-8'), loader)

        # When / Then: a pinned host would let the restore reach every public address
        self.assertIn('egress-policy', rules(verify.check_restore_policy(policy, helper, loader)))

    def test_givenPublicSubnetDropAfterAnotherBridgesChain_whenChecked_thenViolation(self):
        # Given the policy with an inbound drop of a bridge outside the special-purpose ranges moved
        # behind another bridge's chain (which accepts TCP 443 to public addresses first)
        policy = verify.EGRESS_POLICY.read_text(encoding='utf-8')
        kc_drop = '\t\toifname "hr-kc-egress" ct state new counter name "kc_egress_denied" drop\n'
        restore_jump = '\t\tiifname "hr-restore" jump from_restore\n'
        restore_drop = '\t\toifname "hr-restore" ct state new counter name "restore_denied" drop\n'
        egress_jump = '\t\tiifname "hr-egress" jump from_egress\n'
        kc_jump = '\t\tiifname "hr-kc-egress" jump from_kc_egress\n'
        alert_drop = '\t\toifname "hr-alert-egress" ct state new counter name "alert_egress_denied" drop\n'
        alert_jump = '\t\tiifname "hr-alert-egress" jump from_alert_egress\n'
        obs_drop = '\t\toifname "hr-obs" iifname != "hr-obs" ct state new counter name "obs_denied" drop\n'
        obs_jump = '\t\tiifname "hr-obs" jump from_obs\n'
        mutations = {
            # the backend into hr-restore
            'restore drop after hr-egress': policy.replace(restore_drop + egress_jump, egress_jump + restore_drop),
            # a restore container into hr-kc-egress
            'kc-egress drop after hr-restore': policy.replace(kc_drop, '').replace(restore_drop, restore_drop + kc_drop),
            # the place of the drop before the review (the backend and the backup bridge into hr-kc-egress)
            'kc-egress drop after its own chain': policy.replace(kc_drop, '').replace(kc_jump, kc_jump + kc_drop),
            # a restore container or the backend into hr-obs
            'obs drop after hr-restore': policy.replace(obs_drop, '').replace(restore_drop, restore_drop + obs_drop),
            'obs drop after its own chain': policy.replace(obs_drop, '').replace(obs_jump, obs_jump + obs_drop),
            # the place of the drop before the rebase onto the restore network
            'alert-egress drop after its own chain': policy.replace(alert_drop, '').replace(alert_jump, alert_jump + alert_drop),
            # the restore review's note: a public-range bridge without any inbound drop is a violation too
            'no obs drop': policy.replace(obs_drop, ''),
            'no alert-egress drop': policy.replace(alert_drop, ''),
            'no kc-egress drop': policy.replace(kc_drop, ''),
        }
        for label, mutated in mutations.items():
            with self.subTest(label):
                self.assertNotEqual(policy, mutated)

                # When / Then
                self.assertIn('egress-policy', rules(verify.check_inbound_drop_order(mutated)))

    def test_givenCheckoutPolicy_whenInboundDropsChecked_thenNoViolation(self):
        # Given the host policy of this checkout, also with a leading established/invalid preamble
        policy = verify.EGRESS_POLICY.read_text(encoding='utf-8')
        forward_start = '\t\ttype filter hook forward priority -10; policy accept;\n'
        with_preamble = policy.replace(forward_start, forward_start
                                       + '\t\tct state established,related accept\n\t\tct state invalid drop\n')
        self.assertNotEqual(policy, with_preamble)

        for label, text in (('checkout', policy), ('with a preamble', with_preamble)):
            with self.subTest(label):
                # When
                violations = verify.check_egress_policy(text) + verify.check_inbound_drop_order(text)

                # Then
                self.assertEqual([], violations)

    def test_givenWeakenedOrMisplacedInboundDrop_whenChecked_thenViolation(self):
        # Given the mutations of the review of the rebased PR #95 (finding M1)
        policy = verify.EGRESS_POLICY.read_text(encoding='utf-8')
        alert_drop = '\t\toifname "hr-alert-egress" ct state new counter name "alert_egress_denied" drop\n'
        obs_drop = '\t\toifname "hr-obs" iifname != "hr-obs" ct state new counter name "obs_denied" drop\n'
        kc_drop = '\t\toifname "hr-kc-egress" ct state new counter name "kc_egress_denied" drop\n'
        obs_jump = '\t\tiifname "hr-obs" jump from_obs\n'
        mutations = {
            # (a) the drop exempts another bridge, behind the state match
            'alert-egress exempts hr-egress': policy.replace(alert_drop, alert_drop.replace(
                'ct state new ', 'ct state new iifname != "hr-egress" ')),
            # (b) the same for kc-egress and the backup bridge
            'kc-egress exempts hr-backup': policy.replace(kc_drop, kc_drop.replace(
                'ct state new ', 'ct state new iifname != "hr-backup" ')),
            # (c) a narrowed drop first, the full drop after the other bridges' chains
            'obs narrowed first, full drop late': policy.replace(obs_drop, obs_drop.replace(
                'ct state new ', 'ct state new tcp dport 22 ')).replace(obs_jump, obs_jump + obs_drop),
            # (d) an accept into the bridge before its drop
            'accept into obs before the drops': policy.replace(kc_drop, '\t\toifname "hr-obs" accept\n' + kc_drop),
            'jump without an interface before the drops': policy.replace(kc_drop, '\t\tct state new jump from_egress\n' + kc_drop),
            'wildcard accept before the drops': policy.replace(kc_drop, '\t\toifname "hr-*" accept\n' + kc_drop),
            'obs exempts hr-egress': policy.replace(obs_drop, obs_drop.replace('iifname != "hr-obs"', 'iifname != "hr-egress"')),
            # the self-exemption is hr-obs's only (SELF_EXEMPT_BRIDGES)
            'kc-egress exempts itself': policy.replace(kc_drop, kc_drop.replace(
                'oifname "hr-kc-egress" ', 'oifname "hr-kc-egress" iifname != "hr-kc-egress" ')),
        }
        for label, mutated in mutations.items():
            with self.subTest(label):
                self.assertNotEqual(policy, mutated)

                # When
                violations = verify.check_inbound_drop_order(mutated)

                # Then
                self.assertIn('egress-policy', rules(violations))

    def test_givenAnyOtherRuleBeforeTheInboundDrops_whenChecked_thenViolation(self):
        # Given the variants of the re-review of the rebased PR #95 (M1-residual): each loads in nft and
        # opens hr-obs from every other bridge, and none ends with "accept" or "jump <chain>"
        policy = verify.EGRESS_POLICY.read_text(encoding='utf-8')
        kc_drop = '\t\toifname "hr-kc-egress" ct state new counter name "kc_egress_denied" drop\n'
        variants = (
            'ip daddr 172.33.0.0/24 return',  # in a base chain, return applies the policy: accept
            'oifname "hr-obs" return',
            'ip daddr 172.33.0.0/24 accept comment "x"',
            'iifname "hr-egress" jump from_egress comment "x"',
            'ip daddr vmap { 172.33.0.0/24 : accept }',
            'ip daddr 172.33.0.0/24 accept;',
            'meta oifname "hr-ingress" accept',  # harmless, but not on the allowlist either
        )
        for rule in variants:
            with self.subTest(rule):
                mutated = policy.replace(kc_drop, f'\t\t{rule}\n' + kc_drop)
                self.assertNotEqual(policy, mutated)

                # When
                violations = verify.check_inbound_drop_order(mutated)

                # Then
                self.assertIn('egress-policy', rules(violations))
                self.assertTrue(any('before the inbound drops' in violation.detail for violation in violations), violations)

    def test_givenRestoreChainBeforeAnotherBridgesDrop_whenChecked_thenViolation(self):
        # Given hr-restore's own chain, the only allowlisted jump, moved before hr-obs's drop
        policy = verify.EGRESS_POLICY.read_text(encoding='utf-8')
        obs_drop = '\t\toifname "hr-obs" iifname != "hr-obs" ct state new counter name "obs_denied" drop\n'
        restore_jump = '\t\tiifname "hr-restore" jump from_restore\n'
        mutated = policy.replace(restore_jump, '').replace(obs_drop, restore_jump + obs_drop)
        self.assertNotEqual(policy, mutated)

        # When
        violations = verify.check_inbound_drop_order(mutated)

        # Then
        self.assertTrue(any('new connections into hr-obs' in violation.detail for violation in violations), violations)

    def test_givenPolicyStructureChanged_whenChecked_thenViolation(self):
        # Given the shapes of the re-review's finding L5: packets that never reach the forward chain's drops
        policy = verify.EGRESS_POLICY.read_text(encoding='utf-8')
        forward = '\tchain forward {\n\t\ttype filter hook forward priority -10; policy accept;\n'
        self.assertIn(forward, policy)
        start = policy.index(forward)
        forward_block = policy[start:policy.index('\n\t}\n', start) + 4]
        cases = {
            'a raw chain with notrack': (policy.replace(forward, '\tchain prerouting_raw {\n\t\ttype filter hook prerouting '
                                                        'priority -300; policy accept;\n\t\tip daddr { 172.33.0.0/24, '
                                                        '172.34.0.0/24 } notrack\n\t}\n\n' + forward), 'base chains'),
            'notrack in a regular chain': (policy.replace('\tchain edge_admission {\n\t}',
                                                          '\tchain edge_admission {\n\t\tnotrack\n\t}'), 'notrack'),
            'an earlier forward base chain': (policy.replace(forward, '\tchain forward_early {\n\t\ttype filter hook forward '
                                                             'priority -20; policy accept;\n\t\tip daddr 172.33.0.0/24 '
                                                             'accept\n\t}\n\n' + forward), 'base chains'),
            'the forward chain at another priority': (policy.replace('hook forward priority -10;', 'hook forward priority 10;'),
                                                      'base chains'),
            'the input chain open': (policy.replace('hook input priority 0; policy drop;', 'hook input priority 0; policy accept;'),
                                     'base chains'),
            'a second table first': ('table inet decoy {\n' + forward_block + '}\n\n' + policy, 'exactly one table block'),
            'a second forward chain': (policy.replace('\tchain edge_admission {\n\t}', '\tchain edge_admission {\n\t}\n\n'
                                                      + forward_block.rstrip('\n')), 'more than once'),
            'a flowtable': (policy.replace('\tchain edge_admission {\n\t}', '\tflowtable ft {\n\t\thook ingress priority 0;'
                                           '\n\t\tdevices = { eth0 }\n\t}\n\n\tchain edge_admission {\n\t}'), 'flowtable'),
        }
        for label, (mutated, detail) in cases.items():
            with self.subTest(label):
                self.assertNotEqual(policy, mutated)

                # When
                violations = verify.check_policy_structure(mutated)

                # Then
                self.assertTrue(any(detail in violation.detail for violation in violations), violations)

    def test_givenCommandOutsideTheTableBlock_whenChecked_thenViolation(self):
        # Given the mutations of the final re-review of PR #95 (M2): nft -c accepts each, and the insert and
        # the include open hr-obs from hr-egress at packet level
        policy = verify.EGRESS_POLICY.read_text(encoding='utf-8')
        kc_drop = '\t\toifname "hr-kc-egress" ct state new counter name "kc_egress_denied" drop\n'
        cases = {
            'insert rule': (policy + '\ninsert rule inet hookrelay_egress forward ip daddr 172.33.0.0/24 accept\n',
                            'outside the table block'),
            'include of a file': (policy + '\ninclude "/etc/hookrelay/extra.nft"\n', 'outside the table block'),
            'add rule': (policy + '\nadd rule inet hookrelay_egress forward ip daddr 172.33.0.0/24 accept\n',
                         'outside the table block'),
            'add chain with a hook': (policy + '\nadd chain inet hookrelay_egress sneak { type filter hook prerouting '
                                      'priority -300; policy accept; }\n', 'outside the table block'),
            'delete element': (policy + '\ndelete element inet hookrelay_egress bogons_v4 { 169.254.0.0/16 }\n',
                               'outside the table block'),
            'two commands on one line': (policy.replace('delete table inet hookrelay_egress\n',
                                                        'delete table inet hookrelay_egress; flush ruleset\n'),
                                         'outside the table block'),
            'include inside the forward chain': (policy.replace(kc_drop, '\t\tinclude "/etc/hookrelay/extra.nft"\n' + kc_drop),
                                                 "uses ['include']"),
            'define': ('define OBS = 172.33.0.0/24\n' + policy, "uses ['define']"),
        }
        for label, (mutated, detail) in cases.items():
            with self.subTest(label):
                self.assertNotEqual(policy, mutated)

                # When
                violations = verify.check_policy_structure(mutated)

                # Then
                self.assertTrue(any(detail in violation.detail for violation in violations), violations)

    def test_givenCheckoutPolicy_whenTopLevelStatementsRead_thenOnlyTheTablesCreateDeleteAndBlock(self):
        # When
        statements = verify.top_level_statements(verify.EGRESS_POLICY.read_text(encoding='utf-8'))

        # Then
        self.assertEqual(verify.TOP_LEVEL_STATEMENTS, statements)

    def test_givenCheckoutPolicy_whenStructureChecked_thenNoViolation(self):
        # When
        violations = verify.check_policy_structure(verify.EGRESS_POLICY.read_text(encoding='utf-8'))

        # Then
        self.assertEqual([], violations)

    # ==================== POSTGRES VOLUME (restore review, finding M2) ====================

    def test_givenPostgresVolumeDeclarations_whenChecked_thenOnlyTheExternalNamedOnePasses(self):
        mount = {'type': 'volume', 'source': 'postgres_data', 'target': '/var/lib/postgresql'}
        cases = {
            'external, named by the setting': ({'name': 'hookrelay-prod_postgres_data', 'external': True}, True),
            'managed by Compose': ({'name': 'hookrelay-prod_postgres_data'}, False),
            'another name': ({'name': 'hookrelay-prod_pgdata', 'external': True}, False),
        }
        for label, (declared, compliant) in cases.items():
            with self.subTest(label):
                # Given
                config = {'services': {'postgres': {'volumes': [mount]}}, 'volumes': {'postgres_data': declared}}

                # When
                violations = verify.check_postgres_volume(config, 'hookrelay-prod_postgres_data')

                # Then
                self.assertEqual(set() if compliant else {'postgres-volume'}, rules(violations))

    # ==================== EDGE ADMISSION (decision D-07) ====================

    def test_givenPolicyWithoutVersionMarkerOrBridgeCatchAll_whenChecked_thenViolation(self):
        # PR #48 review, comment 4: deploy.sh compares the loaded table's marker with the checkout's
        # file, and a bridge without a chain of its own must not leave the host unfiltered.
        catch_all = '\t\tiifname "hr-*" counter name "unknown_bridge_denied" drop\n'
        marker = '\tcomment "hookrelay-egress-policy sha256:@POLICY_SHA256@"\n'
        mutations = {
            'no catch-all': lambda policy: policy.replace(catch_all, ''),
            'catch-all before a bridge chain': lambda policy: policy.replace(catch_all, '').replace(
                '\t\tiifname "hr-egress" jump from_egress\n', catch_all + '\t\tiifname "hr-egress" jump from_egress\n'),
            'catch-all accepts': lambda policy: policy.replace(catch_all, catch_all.replace(' drop\n', ' accept\n')),
            'no version marker': lambda policy: policy.replace(marker, ''),
            'marker without the placeholder': lambda policy: policy.replace('@POLICY_SHA256@', 'v1'),
            'second marker': lambda policy: policy.replace(marker, marker + '\t# hookrelay-egress-policy sha256:@POLICY_SHA256@\n'),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                policy = mutate(COMPLIANT_POLICY)
                self.assertNotEqual(COMPLIANT_POLICY, policy, label)

                # When
                violations = verify.check_egress_policy(policy)

                # Then
                self.assertIn('egress-policy', rules(violations))

    def test_givenRepositoryPolicy_whenChecked_thenEveryComposeBridgeHasAChainBeforeTheCatchAll(self):
        # Given
        policy = (verify.DEPLOY / 'egress' / 'hookrelay-egress.nft').read_text(encoding='utf-8')
        bridges = sorted(network['bridge'] for network in verify.SMTP_NETWORKS.values())

        # When
        forward = verify.chain_rules(policy, 'forward')

        # Then
        self.assertEqual('iifname "hr-*" counter name "unknown_bridge_denied" drop', forward[-1])
        for bridge in bridges:
            self.assertTrue(any(rule.startswith(f'iifname "{bridge}" jump ') for rule in forward[:-1]), bridge)
        self.assertEqual([], verify.check_egress_policy(policy))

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


REPOSITORY = Path(__file__).resolve().parent.parent
CADDY_DIR = REPOSITORY / 'deploy' / 'caddy'


def caddy_files():
    """The committed Caddyfiles and their imported files, as caddy_reader would read them."""
    caddyfiles = {name: (CADDY_DIR / name).read_text(encoding='utf-8') for name in ('Caddyfile', 'Caddyfile.smoke')}
    files = {name: (CADDY_DIR / name).read_text(encoding='utf-8')
             for name in ('hookrelay-site.caddy', 'keycloak-site.caddy', 'snippets/edge-hardening.caddy',
                          'dashboard-site.caddy')}
    return caddyfiles, files


def global_block(caddyfile):
    """The global options block of a committed Caddyfile, comments included: up to its first top-level
    closing brace (nested blocks close indented)."""
    return caddyfile[:caddyfile.index('\n}\n') + 3]


def reader(files):
    return lambda path: files[path[len('/etc/caddy/'):]]


def keycloak_scripts():
    return {path.name: path.read_text(encoding='utf-8') for path in verify.KEYCLOAK_DB_SCRIPTS}


def compliant_email():
    """compose.prod.yml with compose.email.yml (HOOKRELAY_EMAIL_ENABLED=true, docs/EMAIL_PLAN.md)."""
    config = compliant()
    backend = config['services']['backend']
    backend['environment'].update({'HOOKRELAY_EMAIL_ENABLED': 'true',
                                   'HOOKRELAY_EMAIL_FROM_ADDRESS': 'notifications@notify.example.com',
                                   'HOOKRELAY_EMAIL_FROM_NAME': 'HookRelay', 'HOOKRELAY_EMAIL_REPLY_TO': '',
                                   'HOOKRELAY_EMAIL_BUDGET_DAILY': '60', 'HOOKRELAY_EMAIL_BUDGET_MONTHLY': '1500'})
    backend['secrets'].append({'source': 'resend-api-key',
                               'target': '/run/secrets/hookrelay.notification.email.resend.api-key'})
    config['secrets']['resend-api-key'] = {'file': '/run/hookrelay/secrets/resend-api-key'}
    return config


def compliant_smtp():
    config = compliant()
    config['networks']['kc-egress'] = {'driver': 'bridge', 'enable_ipv6': False,
                                       'driver_opts': {'com.docker.network.bridge.name': 'hr-kc-egress'},
                                       'ipam': {'config': [{'subnet': '172.32.0.0/24'}]}}
    config['services']['keycloak']['networks']['kc-egress'] = {'ipv4_address': '172.32.0.30', 'gw_priority': 1}
    # The file vault (decision D-A22): the relay's key is a file Keycloak reads, never a realm value.
    config['services']['keycloak']['environment']['KC_VAULT_DIR'] = '/run/secrets/keycloak-vault'
    config['services']['keycloak']['secrets'].append(
        {'source': 'keycloak-smtp-password', 'target': '/run/secrets/keycloak-vault/hookrelay_smtp-password'})
    config['secrets']['keycloak-smtp-password'] = {'file': '/run/hookrelay/secrets/keycloak-smtp-password'}
    return config


class KeycloakPolicyTest(unittest.TestCase):
    """Step A.1 (docs/AUTH_PLAN.md, J): the keycloak service, the sign-in site, the snippet structure,
    the host policy, the database scripts and the Keycloak database password alphabet."""

    # ==================== COMPLIANT KEYCLOAK SERVICE ====================

    def test_givenCompliantKeycloakService_whenChecked_thenNoViolation(self):
        # Given
        caddyfiles, files = caddy_files()

        # When
        violations = (verify.check_config(compliant()) + verify.check_smtp_overlay(compliant_smtp())
                      + verify.check_caddyfile(caddyfiles['Caddyfile'], reader(files))
                      + verify.check_caddyfile(caddyfiles['Caddyfile.smoke'], reader(files))
                      + verify.check_caddy_structure(caddyfiles, files)
                      + verify.check_keycloak_sql(keycloak_scripts())
                      + verify.check_render_secrets(verify.RENDER_SECRETS.read_text(encoding='utf-8')))

        # Then
        self.assertEqual([], violations)

    # ==================== KEYCLOAK SERVICE ====================

    def test_givenKeycloakPublishesPort_whenChecked_thenViolation(self):
        for target in (8080, 9000):
            with self.subTest(port=target):
                # Given
                config = compliant()
                config['services']['keycloak']['ports'] = [
                    {'mode': 'ingress', 'host_ip': '127.0.0.1', 'target': target, 'published': '8081', 'protocol': 'tcp'}]

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn('published-ports', rules(violations))
                self.assertIn('keycloak-service', rules(violations))

    def test_givenKeycloakDbPasswordInEnvironment_whenChecked_thenViolation(self):
        for name in ('KC_DB_PASSWORD', 'KC_BOOTSTRAP_ADMIN_PASSWORD', 'KC_BOOTSTRAP_ADMIN_USERNAME',
                     'KC_SPI_CONNECTIONS_JPA_DEFAULT_PASSWORD', 'KEYCLOAK_ADMIN_PASSWORD', 'KEYCLOAK_ADMIN'):
            with self.subTest(name=name):
                # Given
                config = compliant()
                config['services']['keycloak']['environment'][name] = 'value'

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn(verify.Violation('secret-in-environment', f'keycloak sets {name} in its environment'),
                              violations)

    def test_givenKeycloakNotReadOnly_whenChecked_thenViolation(self):
        # Given
        config = compliant()
        config['services']['keycloak']['read_only'] = False

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn('container-hardening', rules(violations))
        self.assertIn(verify.Violation('keycloak-service', 'keycloak root filesystem is writable'), violations)

    def test_givenKeycloakServiceDeviation_whenChecked_thenViolation(self):
        mutations = {
            'config file after start (refused by kc.sh 26.8.2)': lambda keycloak: keycloak.update(
                command=['start', '--optimized', '--import-realm', '--config-file=/run/secrets/keycloak.conf']),
            'not optimized': lambda keycloak: keycloak.update(command=['--config-file=/run/secrets/keycloak.conf', 'start']),
            'no transaction-log tmpfs': lambda keycloak: keycloak['tmpfs'].pop(),
            # Load trial of 2026-12-28: owned by root with mode 0755 after a stop and start.
            'temporary directory without an owner': lambda keycloak: keycloak['tmpfs'].__setitem__(
                1, '/opt/keycloak/data/tmp:rw,nosuid,nodev,noexec,size=64m'),
            'transaction logs without an owner': lambda keycloak: keycloak['tmpfs'].__setitem__(
                2, '/opt/keycloak/data/transaction-logs:rw,nosuid,nodev,noexec,size=16m'),
            'hostname not strict': lambda keycloak: keycloak['environment'].update(KC_HOSTNAME_STRICT='false'),
            'plain-HTTP public hostname': lambda keycloak: keycloak['environment'].update(KC_HOSTNAME='http://auth.example.com'),
            'forwarded headers ignored': lambda keycloak: keycloak['environment'].pop('KC_PROXY_HEADERS'),
            # PR #48 review, comment 11: forwarded headers only from Caddy, not from every edge peer.
            'forwarded headers trusted from every edge peer': lambda keycloak: keycloak['environment'].pop(
                'KC_PROXY_TRUSTED_ADDRESSES'),
            'forwarded headers trusted from the backend': lambda keycloak: keycloak['environment'].update(
                KC_PROXY_TRUSTED_ADDRESSES='172.30.0.0/24'),
            'admin console on the public host': lambda keycloak: keycloak['environment'].pop('KC_HOSTNAME_ADMIN'),
            'pool above the role limit': lambda keycloak: keycloak['environment'].update(KC_DB_POOL_MAX_SIZE='50'),
            'writable realm import': lambda keycloak: keycloak['volumes'][0].update(read_only=False),
            'no health check': lambda keycloak: keycloak.pop('healthcheck'),
            'waits for the backend': lambda keycloak: keycloak['depends_on'].update(backend={'condition': 'service_started'}),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                config = compliant()
                mutate(config['services']['keycloak'])

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn('keycloak-service', rules(violations))

    def test_givenKeycloakSlowToReportALostDatabase_whenChecked_thenViolation(self):
        # Game day 2026-12-14, S-A2: with 20 retries of 15 s the container stayed healthy for the whole
        # five-minute loss of its database, while every readiness check failed.
        mutations = {
            'the retries before the fix': lambda health: health.update(retries=20, start_period='2m0s'),
            'a long interval': lambda health: health.update(interval='1m0s'),
            'a long timeout': lambda health: health.update(timeout='30s'),
            'no interval': lambda health: health.pop('interval'),
            'no retries': lambda health: health.pop('retries'),
            'retries as a boolean': lambda health: health.update(retries=True),
            'not a duration': lambda health: health.update(timeout='soon'),
            'disabled': lambda health: health.update(disable=True),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                config = compliant()
                mutate(config['services']['keycloak']['healthcheck'])

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn('keycloak-service', rules(violations))

    def test_givenKeycloakStartPeriodEndingBeforeTheDeployWait_whenChecked_thenViolation(self):
        # Given: checks that fail at once reach unhealthy two intervals after the start period; with
        # 250 s that is 280 s, before deploy.sh's `up --wait --wait-timeout 300` gives up
        config = compliant()
        config['services']['keycloak']['healthcheck']['start_period'] = '4m10s'

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn(verify.Violation('keycloak-service', "keycloak can turn unhealthy 280 s after its start, before "
                                       "deploy.sh's 300 s wait ends: raise start_period"), violations)

    def test_givenComposeDurations_whenParsed_thenSeconds(self):
        # Given / When / Then: the forms `docker compose config` writes, and values that are none
        for value, seconds in (('15s', 15.0), ('3s', 3.0), ('2m0s', 120.0), ('5m0s', 300.0), ('1m30.5s', 90.5),
                               ('500ms', 0.5), ('1h0m0s', 3600.0), ('', None), (None, None), ('15', None),
                               ('15s soon', None), ('soon', None)):
            with self.subTest(value=value):
                self.assertEqual(verify.duration_seconds(value), seconds)

    def test_givenKeycloakDockerfileWithoutHealthOrMetrics_whenChecked_thenViolation(self):
        # The database check of /health/ready needs both build options (Keycloak 26.8 health guide).
        dockerfile = verify.KEYCLOAK_DOCKERFILE.read_text(encoding='utf-8')
        for option in verify.KEYCLOAK_HEALTH_BUILD_OPTIONS:
            for label, text in (('removed', dockerfile.replace(option, option.replace('=true', '=false'))),
                                ('only in a comment', '\n'.join(
                                    line if option not in line or line.lstrip().startswith('#') else '# ' + line
                                    for line in dockerfile.splitlines()))):
                with self.subTest(option=option, change=label):
                    # When
                    violations = verify.check_keycloak_build(text)

                    # Then
                    self.assertEqual([option], [option for option in verify.KEYCLOAK_HEALTH_BUILD_OPTIONS
                                                if any(option in violation.detail for violation in violations)])

    def test_givenRepositoryKeycloakDockerfile_whenChecked_thenNoViolation(self):
        # When
        violations = verify.check_keycloak_build(verify.KEYCLOAK_DOCKERFILE.read_text(encoding='utf-8'))

        # Then
        self.assertEqual([], violations)

    def test_givenBackendAddressesKeycloakOffTheEdgeAlias_whenChecked_thenViolation(self):
        # PR #48 review, comment 1: the service name keycloak resolves to Keycloak's data address for
        # the backend, which the host policy drops; only the edge-only alias keycloak-edge is allowed.
        def set_backend(name, value):
            return lambda config: config['services']['backend']['environment'].__setitem__(name, value)

        def keycloak_networks(config):
            return config['services']['keycloak']['networks']

        mutations = {
            'jwks by service name': set_backend(
                'HOOKRELAY_OIDC_JWKS_URI', 'http://keycloak:8080/realms/hookrelay/protocol/openid-connect/certs'),
            'admin by service name': set_backend('HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL', 'http://keycloak:8080'),
            'jwks by data address': set_backend(
                'HOOKRELAY_OIDC_JWKS_URI', 'http://172.29.0.12:8080/realms/hookrelay/protocol/openid-connect/certs'),
            'alias removed': lambda config: keycloak_networks(config)['edge'].pop('aliases'),
            'alias on data as well': lambda config: keycloak_networks(config)['data'].__setitem__(
                'aliases', ['keycloak-edge']),
            'alias moved to data': lambda config: keycloak_networks(config)['data'].__setitem__(
                'aliases', keycloak_networks(config)['edge'].pop('aliases')),
            'alias on another service': lambda config: config['services']['caddy']['networks']['edge'].__setitem__(
                'aliases', ['keycloak-edge']),
        }
        for label, mutate in mutations.items():
            with self.subTest(mutation=label):
                # Given
                config = compliant()
                mutate(config)

                # When
                violations = verify.check_config(config)

                # Then
                self.assertTrue(rules(violations) & {'keycloak-service', 'backend-hardening'}, label)

    def test_givenCaddyDependsOnKeycloak_whenChecked_thenViolation(self):
        for service in ('caddy', 'backend'):
            with self.subTest(service=service):
                # Given
                config = compliant()
                config['services'][service].setdefault('depends_on', {})['keycloak'] = {'condition': 'service_healthy'}

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn(verify.Violation('keycloak-service', f'{service} depends on keycloak: the machine API '
                                                                   'must start and serve while Keycloak is down'),
                              violations)

    def test_givenKeycloakSecretsMountedElsewhere_whenChecked_thenViolation(self):
        mutations = {
            'database password in keycloak': lambda config: config['services']['keycloak']['secrets'].append(
                {'source': 'keycloak-db-password', 'target': '/run/secrets/keycloak-db-password'}),
            'keycloak.conf in the backend': lambda config: config['services']['backend']['secrets'].append(
                {'source': 'keycloak.conf', 'target': '/run/secrets/keycloak.conf'}),
            'database password not in postgres': lambda config: config['services']['postgres']['secrets'].pop(),
            # Step A.7: the Keycloak admin client's secret belongs to the backend alone.
            'admin client secret in keycloak': lambda config: config['services']['keycloak']['secrets'].append(
                {'source': 'hookrelay.console.keycloak-admin.client-secret',
                 'target': '/run/secrets/hookrelay.console.keycloak-admin.client-secret'}),
            'admin client secret at another path': lambda config: config['services']['backend']['secrets'][-1].update(
                target='/run/secrets/keycloak-admin'),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                config = compliant()
                mutate(config)

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn('secret-files', rules(violations))

    # ==================== SMTP OVERLAY ====================

    def test_givenSmtpOverlayDeviation_whenChecked_thenViolation(self):
        mutations = {
            'backup subnet reused': lambda config: config['networks']['kc-egress']['ipam']['config'][0].update(
                subnet='172.31.0.0/24'),
            'IPv6 on': lambda config: config['networks']['kc-egress'].update(enable_ipv6=True),
            'backend joins kc-egress': lambda config: config['services']['backend']['networks'].update(
                {'kc-egress': {'ipv4_address': '172.32.0.20'}}),
            'not the gateway network': lambda config: config['services']['keycloak']['networks']['kc-egress'].pop(
                'gw_priority'),
            'no vault directory': lambda config: config['services']['keycloak']['environment'].pop('KC_VAULT_DIR'),
            'vault directory elsewhere': lambda config: config['services']['keycloak']['environment'].update(
                KC_VAULT_DIR='/run/secrets'),
            'vault file not mounted': lambda config: config['services']['keycloak']['secrets'].pop(),
            'vault file under another name': lambda config: config['services']['keycloak']['secrets'][-1].update(
                target='/run/secrets/keycloak-vault/smtp-password'),
            'relay key mounted into the backend': lambda config: config['services']['backend']['secrets'].append(
                {'source': 'keycloak-smtp-password', 'target': '/run/secrets/keycloak-smtp-password'}),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                config = compliant_smtp()
                mutate(config)

                # When
                violations = verify.check_smtp_overlay(config)

                # Then
                self.assertIn('smtp-overlay', rules(violations))

    def test_givenTrustWeakenedForKeycloakSmtp_whenChecked_thenViolation(self):
        mutations = {
            'host-name verification off': ('KC_TLS_HOSTNAME_VERIFIER', 'ANY'),
            'host-name verifier named at all': ('KC_TLS_HOSTNAME_VERIFIER', 'DEFAULT'),
            'extra trust store': ('KC_TRUSTSTORE_PATHS', '/opt/keycloak/conf/truststores/extra.pem'),
            'trust store SPI option': ('KC_SPI_TRUSTSTORE__FILE__HOSTNAME_VERIFICATION_POLICY', 'ANY'),
            'javax.net.ssl trust store': ('JAVA_OPTS_APPEND', '-Djavax.net.ssl.trustStore=/run/cacerts'),
            'distrust policies cleared': ('JAVA_TOOL_OPTIONS', '-Djdk.security.caDistrustPolicies='),
            'security properties replaced': ('JAVA_OPTS_APPEND', '-Djava.security.properties==/run/extra.security'),
        }
        for label, (name, value) in mutations.items():
            for checked in ('base', 'overlay'):
                with self.subTest(label, file=checked):
                    # Given: with and without compose.smtp.yml (the overlay must not add it either)
                    config = compliant() if checked == 'base' else compliant_smtp()
                    config['services']['keycloak']['environment'][name] = value

                    # When
                    violations = (verify.check_config(config) if checked == 'base'
                                  else verify.check_smtp_overlay(config))

                    # Then
                    self.assertIn('keycloak-service' if checked == 'base' else 'smtp-overlay', rules(violations))

    def test_givenTrustStoreMountedIntoKeycloak_whenChecked_thenViolation(self):
        for target in ('/opt/keycloak/conf/truststores', '/etc/pki/ca-trust/extracted/java/cacerts',
                       '/etc/pki/java', '/usr/lib/jvm/jre/lib/security/cacerts',
                       '/etc/java/java-21-openjdk/lib/security/blocked.certs'):
            with self.subTest(target=target):
                # Given
                config = compliant()
                config['services']['keycloak']['volumes'].append(
                    {'type': 'bind', 'source': '/srv/extra-trust', 'target': target, 'read_only': True})

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn(verify.Violation('keycloak-service', f'keycloak mounts {target}: it would change '
                                                                   'the trust store of the image'), violations)

    def test_givenTheVaultWithoutTheSmtpOverlay_whenChecked_thenViolation(self):
        # Given: the base file alone sets the vault directory (only compose.smtp.yml may)
        config = compliant()
        config['services']['keycloak']['environment']['KC_VAULT_DIR'] = '/run/secrets/keycloak-vault'

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn('keycloak-service', rules(violations))

    def premises(self):
        return (verify.ENV_EXAMPLE.read_text(encoding='utf-8'), verify.KEYCLOAK_DOCKERFILE.read_text(encoding='utf-8'),
                {path.name: path.read_text(encoding='utf-8') for path in verify.SMTP_PIN_SCRIPTS})

    def test_givenCommittedSmtpPremises_whenChecked_thenNoViolation(self):
        # When
        violations = verify.check_smtp_settings(*self.premises())

        # Then
        self.assertEqual([], violations)

    def test_givenSmtpPremiseDeviation_whenChecked_thenViolation(self):
        env_example, dockerfile, scripts = self.premises()
        final_from = dockerfile.rindex('\nFROM ')

        def pinned(name, old, new):
            return {**scripts, name: scripts[name].replace(old, new)}

        mutations = {
            'SMTP on by default': (env_example.replace('KEYCLOAK_SMTP_ENABLED=false', 'KEYCLOAK_SMTP_ENABLED=true'),
                                   dockerfile, scripts),
            'port 587 in the example': (env_example.replace('KEYCLOAK_SMTP_PORT=465', 'KEYCLOAK_SMTP_PORT=587'),
                                        dockerfile, scripts),
            'another relay in the example': (env_example.replace('KEYCLOAK_SMTP_HOST=smtp.resend.com',
                                                                 'KEYCLOAK_SMTP_HOST=smtp.example.org'), dockerfile, scripts),
            'password variable': (env_example + 'KEYCLOAK_SMTP_PASSWORD=\n', dockerfile, scripts),
            'API key variable': (env_example + 'KEYCLOAK_SMTP_API_KEY=\n', dockerfile, scripts),
            'deploy.sh pins another relay': (env_example, dockerfile, pinned(
                'deploy.sh', 'readonly smtp_relay_host=smtp.resend.com', 'readonly smtp_relay_host=smtp.example.org')),
            'configure-realm.sh pins port 587': (env_example, dockerfile, pinned(
                'configure-realm.sh', 'readonly smtp_relay_port=465', 'readonly smtp_relay_port=587')),
            'configure-realm.sh without a pin': (env_example, dockerfile, pinned(
                'configure-realm.sh', 'readonly smtp_relay_host=smtp.resend.com\n', '')),
            'deploy.sh pins the relay twice': (env_example, dockerfile, pinned(
                'deploy.sh', 'readonly smtp_relay_port=465\n', 'readonly smtp_relay_port=465\nreadonly smtp_relay_host=smtp.example.org\n')),
            'no file vault': (env_example, dockerfile.replace(' \\\n    KC_VAULT=file', ''), scripts),
            'trust edit before the final stage': (env_example, dockerfile[:final_from] + '\nFROM scratch AS later'
                                                  + dockerfile[final_from:].replace('FROM quay', 'FROM quay', 1)
                                                  .replace('keytool -delete', 'keytool -list'), scripts),
            'a distrusted intermediate dropped': (env_example, dockerfile.replace(
                '18FCE092FA3DDE4554223AE79B0C499A20F4114C363079D23D8EAFDC96739369', ''), scripts),
            'stages on different bases': (env_example, re.sub(r'keycloak:[0-9.]+@sha256:', 'keycloak:0.0.0@sha256:',
                                                               dockerfile, count=1), scripts),
        }
        for label, (env_text, dockerfile_text, script_texts) in mutations.items():
            with self.subTest(label):
                # Given
                self.assertNotEqual((env_example, dockerfile, scripts), (env_text, dockerfile_text, script_texts), label)

                # When
                violations = verify.check_smtp_settings(env_text, dockerfile_text, script_texts)

                # Then
                self.assertIn('smtp-overlay', rules(violations), label)

    def test_givenKcEgressInTheBaseFile_whenChecked_thenViolation(self):
        # Given: without SMTP (the beta default) Keycloak has no network with a gateway at all
        config = compliant_smtp()

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn(verify.Violation('internal-networks', 'unexpected network kc-egress'), violations)

    # ==================== EMAIL OVERLAY (docs/EMAIL_PLAN.md Section 12) ====================

    def test_givenCompliantEmailOverlay_whenChecked_thenNoViolation(self):
        # Given
        config, base = compliant_email(), compliant()

        # When
        violations = (verify.check_email_overlay(config, base)
                      + verify.check_email_overlay_text(verify.EMAIL_FILE.read_text(encoding='utf-8')))

        # Then
        self.assertEqual([], violations)

    def test_givenEmailOverlayDeviation_whenChecked_thenViolation(self):
        target = '/run/secrets/hookrelay.notification.email.resend.api-key'
        mutations = {
            'mounted into postgres as well': lambda config: config['services']['postgres']['secrets'].append(
                {'source': 'resend-api-key', 'target': '/run/secrets/resend-api-key'}),
            'wrong target': lambda config: config['services']['backend']['secrets'].__setitem__(
                -1, {'source': 'resend-api-key', 'target': '/run/secrets/resend-api-key'}),
            'not mounted': lambda config: config['services']['backend']['secrets'].remove(
                {'source': 'resend-api-key', 'target': target}),
            'another file': lambda config: config['secrets'].__setitem__(
                'resend-api-key', {'file': '/run/hookrelay/secrets/keycloak-smtp-password'}),
            'no sender': lambda config: config['services']['backend']['environment'].pop('HOOKRELAY_EMAIL_FROM_ADDRESS'),
            'empty sender': lambda config: config['services']['backend']['environment'].update(
                HOOKRELAY_EMAIL_FROM_ADDRESS=''),
            'key in the environment': lambda config: config['services']['backend']['environment'].update(
                HOOKRELAY_NOTIFICATION_EMAIL_RESEND_APIKEY='re_value'),
            'switch not a boolean': lambda config: config['services']['backend']['environment'].update(
                HOOKRELAY_EMAIL_ENABLED='yes'),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                config = compliant_email()
                mutate(config)

                # When
                violations = verify.check_email_overlay(config, compliant())

                # Then
                self.assertIn('email-overlay', rules(violations))

    def test_givenResendSecretInTheBaseFile_whenChecked_thenViolation(self):
        # Given: compose.prod.yml itself declares the secret, so a host with email disabled could not start
        base = compliant_email()

        # When
        violations = verify.check_email_overlay(compliant_email(), base)

        # Then
        self.assertIn(verify.Violation(
            'email-overlay', 'compose.prod.yml declares resend-api-key; only compose.email.yml may (a missing '
                             'secret file would stop the stack on a host with email disabled)'), violations)

    def test_givenRelaxedResendKeyVariable_whenChecked_thenViolation(self):
        # Spring's relaxed binding of hookrelay.notification.email.resend.api-key: the key belongs in a file.
        for name in ('HOOKRELAY_NOTIFICATION_EMAIL_RESEND_APIKEY', 'hookrelay.notification.email.resend.api-key',
                     'HOOKRELAY_NOTIFICATION_EMAIL_RESEND_API_KEY'):
            with self.subTest(name=name):
                # Given
                config = compliant()
                config['services']['backend']['environment'][name] = 'value'

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn(verify.Violation('secret-in-environment', f'backend sets {name} in its environment'),
                              violations)

    def test_givenEmailOverlayWithoutStopGuards_whenChecked_thenViolation(self):
        text = verify.EMAIL_FILE.read_text(encoding='utf-8')
        mutations = {
            'sender with a default': text.replace(
                '${HOOKRELAY_EMAIL_FROM_ADDRESS:?set the sender address on the sending domain}',
                '${HOOKRELAY_EMAIL_FROM_ADDRESS:-notifications@notify.example.com}'),
            'secrets directory without a guard': text.replace(
                '${HOOKRELAY_SECRETS_DIR:?set the root-owned 0700 secrets directory}', '${HOOKRELAY_SECRETS_DIR}'),
        }
        for label, mutated in mutations.items():
            with self.subTest(label):
                # Given
                self.assertNotEqual(text, mutated)

                # When
                violations = verify.check_email_overlay_text(mutated)

                # Then
                self.assertIn('email-overlay', rules(violations))

    # ==================== SIGN-IN SITE AND SNIPPETS ====================

    def test_givenAuthSiteWithoutAdminBlock_whenChecked_thenViolation(self):
        mutations = {
            'everything proxied': lambda site: site.replace(
                'handle @keycloak_public {', 'handle {').replace('handle {\n\trespond 404\n}\n', ''),
            'no catch-all 404': lambda site: site.replace('handle {\n\trespond 404\n}\n', ''),
            'admin paths in the allowlist': lambda site: site.replace(
                '@keycloak_public path /realms/hookrelay/* /resources/*',
                '@keycloak_public path /realms/hookrelay/* /resources/* /admin/*'),
            'master realm in the allowlist': lambda site: site.replace('/realms/hookrelay/*', '/realms/*'),
            'management port proxied': lambda site: site.replace('172.30.0.30:8080', '172.30.0.30:9000'),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                caddyfiles, files = caddy_files()
                site = mutate(files['keycloak-site.caddy'])
                self.assertNotEqual(files['keycloak-site.caddy'], site, 'the mutation must change the site')
                files['keycloak-site.caddy'] = site

                # When
                violations = verify.check_caddyfile(caddyfiles['Caddyfile'], reader(files))

                # Then
                self.assertIn('caddy-auth-site', rules(violations))

    def test_givenAuthSiteProxiesClientRegistration_whenChecked_thenViolation(self):
        # PR #48 review, comment 24: /realms/hookrelay/clients-registrations/* answers 404 at Caddy.
        expression = '(?i)^/realms/hookrelay/clients-registrations(;[^/]*)?(/|$)'
        mutations = {
            'block removed': lambda site: re.sub(r'\t*@client_registration [^\n]*\n\t*respond @client_registration 404\n',
                                                 '', site),
            'plain path matcher': lambda site: site.replace(f'path_regexp client_registration {expression}',
                                                            'path /realms/hookrelay/clients-registrations/*'),
            'path parameters let through': lambda site: site.replace('clients-registrations(;[^/]*)?(/|$)',
                                                                     'clients-registrations(/|$)'),
            'case-sensitive': lambda site: site.replace('(?i)^/realms', '^/realms'),
            'answered with 200': lambda site: site.replace('respond @client_registration 404',
                                                           'respond @client_registration 200'),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                caddyfiles, files = caddy_files()
                self.assertIn(expression, files['keycloak-site.caddy'])
                site = mutate(files['keycloak-site.caddy'])
                self.assertNotEqual(files['keycloak-site.caddy'], site, 'the mutation must change the site')
                files['keycloak-site.caddy'] = site

                # When
                violations = verify.check_caddyfile(caddyfiles['Caddyfile'], reader(files))

                # Then
                self.assertIn('caddy-auth-site', rules(violations))

    def test_givenAuthSiteHardeningRemoved_whenChecked_thenViolation(self):
        removals = {
            'edge headers': 'import edge-headers\n',
            'redacted access log': 'import edge-log\n',
            'forwarded-header removal': '\t\timport edge-proxy-headers\n',
            'own referrer policy': '\tReferrer-Policy "no-referrer"\n',
        }
        for label, text in removals.items():
            with self.subTest(label):
                # Given
                caddyfiles, files = caddy_files()
                self.assertIn(text, files['keycloak-site.caddy'])
                files['keycloak-site.caddy'] = files['keycloak-site.caddy'].replace(text, '')

                # When
                violations = (verify.check_caddyfile(caddyfiles['Caddyfile'], reader(files))
                              + verify.check_caddy_structure(caddyfiles, files))

                # Then
                self.assertTrue({'caddy-auth-site', 'caddy-structure'} & rules(violations), label)

    def test_givenAccessLogKeepsAQueryCredential_whenChecked_thenViolation(self):
        for key in verify.REDACTED_QUERY_KEYS:
            with self.subTest(key=key):
                # Given the shared access log without the replacement of one query value
                caddyfiles, files = caddy_files()
                line = f'\t\t\t\treplace {key} REDACTED\n'
                self.assertIn(line, files['snippets/edge-hardening.caddy'])
                files['snippets/edge-hardening.caddy'] = files['snippets/edge-hardening.caddy'].replace(line, '')

                # When
                violations = (verify.check_caddyfile(caddyfiles['Caddyfile'], reader(files))
                              + verify.check_caddy_structure(caddyfiles, files))

                # Then both the sign-in site and the snippet structure report it
                self.assertTrue({'caddy-auth-site', 'caddy-structure'} <= rules(violations), violations)

    def test_givenAccessLogKeepsTheLocationHeader_whenChecked_thenViolation(self):
        # Given the shared access log without the deletion of the response's Location header, which
        # carries the authorization code and state of Keycloak's redirect after the sign-in form
        caddyfiles, files = caddy_files()
        line = '\t\t\tresp_headers>Location delete\n'
        self.assertIn(line, files['snippets/edge-hardening.caddy'])
        files['snippets/edge-hardening.caddy'] = files['snippets/edge-hardening.caddy'].replace(line, '')

        # When
        violations = verify.check_caddy_structure(caddyfiles, files)

        # Then
        self.assertIn('caddy-structure', rules(violations), violations)

    def test_givenSiteWithoutEdgeHardeningSnippet_whenChecked_thenViolation(self):
        for file in ('hookrelay-site.caddy', 'keycloak-site.caddy'):
            with self.subTest(file=file):
                # Given: the site sets the same headers inline instead of importing the shared snippet
                caddyfiles, files = caddy_files()
                files[file] = files[file].replace('import edge-headers\n', '\n'.join((
                    'header {', '\tStrict-Transport-Security "max-age=31536000; includeSubDomains"',
                    '\tX-Content-Type-Options "nosniff"', '\t-Server', '\t-Via', '}', '')))

                # When
                violations = verify.check_caddy_structure(caddyfiles, files)

                # Then
                self.assertIn(verify.Violation('caddy-structure', f'{file} does not import edge-headers at its top level'),
                              violations)

    def test_givenSnippetsImportedInsideSiteBlock_whenChecked_thenViolation(self):
        # Given: the snippets file imported inside the API site instead of at the top level
        caddyfiles, files = caddy_files()
        moved = caddyfiles['Caddyfile'].replace('import /etc/caddy/snippets/edge-hardening.caddy\n', '').replace(
            '{$HOOKRELAY_PUBLIC_HOST} {\n', '{$HOOKRELAY_PUBLIC_HOST} {\n\timport /etc/caddy/snippets/edge-hardening.caddy\n')
        self.assertNotEqual(caddyfiles['Caddyfile'], moved)
        caddyfiles['Caddyfile'] = moved

        # When
        violations = (verify.check_caddyfile(moved, reader(files)) + verify.check_caddy_structure(caddyfiles, files))

        # Then
        details = [violation.detail for violation in violations if violation.rule == 'caddy-structure']
        self.assertTrue(any('defined inside a block' in detail for detail in details), details)
        self.assertTrue(any('names no snippet defined at the top level' in detail for detail in details), details)
        self.assertTrue(any('imports the snippets file inside site' in detail for detail in details), details)

    def test_givenEdgeHeadersSnippetWithReferrerPolicy_whenChecked_thenViolation(self):
        # Given: the dashboard site (F.3) needs same-origin, so the shared snippet must not set one
        caddyfiles, files = caddy_files()
        files['snippets/edge-hardening.caddy'] = files['snippets/edge-hardening.caddy'].replace(
            '\t\t-Via\n', '\t\t-Via\n\t\tReferrer-Policy "no-referrer"\n', 1)

        # When
        violations = verify.check_caddy_structure(caddyfiles, files)

        # Then
        self.assertIn('caddy-structure', rules(violations))

    def test_givenCaddyFileNotMounted_whenChecked_thenViolation(self):
        for file in ('keycloak-site.caddy', 'snippets/edge-hardening.caddy'):
            with self.subTest(file=file):
                # Given
                config = compliant()
                caddy = config['services']['caddy']
                caddy['volumes'] = [volume for volume in caddy['volumes'] if volume['target'] != f'/etc/caddy/{file}']

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn(verify.Violation('caddy-structure', f'caddy does not mount deploy/caddy/{file} read-only '
                                                                  f'at /etc/caddy/{file}'), violations)

    def test_givenRepositoryCaddyfiles_whenParsed_thenEverySnippetResolved(self):
        # Given
        caddyfiles, files = caddy_files()

        # When
        parsed = verify.parse_caddyfile(caddyfiles['Caddyfile'], reader(files))

        # Then
        self.assertEqual([], parsed.problems)
        self.assertEqual(sorted(verify.EDGE_SNIPPETS), sorted(parsed.snippets))
        self.assertEqual({verify.API_SITE, verify.AUTH_SITE, verify.DASHBOARD_SITE}, set(parsed.sites))
        auth = '\n'.join(parsed.sites[verify.AUTH_SITE])
        self.assertIn('header_up -X-Forwarded-Prefix', auth)
        self.assertIn('resp_headers>Set-Cookie delete', auth)
        self.assertNotIn('import', auth)

    # ==================== CADDY ERROR LOG (PR #53 review, DEPLOY 1) ====================

    def test_givenGlobalLogKeepsTheRefererOrAQueryCredential_whenChecked_thenViolation(self):
        lines = ['\t\t\trequest>headers>Referer delete\n'] + [f'\t\t\t\treplace {key} REDACTED\n'
                                                            for key in verify.ERROR_LOG_QUERY_KEYS]
        for name in ('Caddyfile', 'Caddyfile.smoke'):
            for line in lines:
                with self.subTest(caddyfile=name, line=line.strip()):
                    # Given the committed Caddyfile whose global (default, error) logger lacks one redaction
                    caddyfiles, files = caddy_files()
                    block = global_block(caddyfiles[name])
                    self.assertIn(line, block)
                    caddyfile = caddyfiles[name].replace(block, block.replace(line, '', 1), 1)

                    # When
                    violations = verify.check_caddyfile(caddyfile, reader(files))

                    # Then
                    self.assertIn('caddy-edge', rules(violations), line)

    def test_givenRepositoryCaddyfiles_whenGlobalLogComparedWithTheSites_thenEverySiteQueryRedactionIsCovered(self):
        # Given the query keys the committed site logs redact
        caddyfiles, files = caddy_files()
        query_block = re.compile(r'request>uri\s+query\s*\{([^}]*)\}')
        query_keys = re.compile(r'^\s*(?:replace|delete)\s+(\S+)', re.MULTILINE)
        site_keys = set()
        for file in ('snippets/edge-hardening.caddy', 'dashboard-site.caddy'):
            for block in verify.log_filter_blocks(files[file]):
                query = query_block.search(block)
                site_keys |= set(query_keys.findall(query.group(1))) if query else set()

        # When
        global_keys = {name: set(query_keys.findall(query_block.search(global_block(text)).group(1)))
                       for name, text in caddyfiles.items()}

        # Then the rule's key list and both global loggers cover exactly the sites' keys
        self.assertEqual(set(verify.REDACTED_QUERY_KEYS) | set(verify.DASHBOARD_REDACTED_QUERY_KEYS), site_keys)
        self.assertEqual(site_keys, set(verify.ERROR_LOG_QUERY_KEYS))
        for name, keys in global_keys.items():
            self.assertEqual(site_keys, keys, name)

    def test_givenErrorLogProbes_whenListed_thenEveryRedactedKeyIsSentToTheSignInHost(self):
        # Given / When
        probed = {key for keys in verify.ERROR_LOG_PROBES.values() for key in keys}

        # Then
        self.assertEqual(set(verify.ERROR_LOG_QUERY_KEYS), probed)
        self.assertTrue(all(path.startswith('/realms/hookrelay/') for path in verify.ERROR_LOG_PROBES))

    def test_givenCaddyErrorEntries_whenRead_thenOnlyValuesInErrorEntriesReported(self):
        # Given Caddy 2.11.9's error entries of failed proxy requests, one unredacted, and an access entry
        leaking = ('caddy-1  | {"level":"error","logger":"http.log.error.log2","msg":"no upstreams available",'
                   '"request":{"host":"app.localhost:4443","uri":"/auth/callback?code=synthetic-code-1&state=REDACTED",'
                   '"headers":{"Referer":["https://app.localhost/?code=synthetic-referer-1"]}},"status":503}')
        redacted = ('caddy-1  | {"level":"error","logger":"http.log.error.log1","msg":"dial tcp 172.30.0.30:8080",'
                    '"request":{"host":"auth.localhost:4443","uri":"/realms/hookrelay/login-actions/action-token'
                    '?key=REDACTED","headers":{}},"status":502}')
        access = ('caddy-1  | {"level":"info","logger":"http.log.access.log1","msg":"handled request",'
                  '"request":{"uri":"/realms/hookrelay/login-actions/action-token?key=synthetic-key-1"}}')
        values = {'code': 'synthetic-code-1', 'key': 'synthetic-key-1', 'Referer': 'synthetic-referer-1'}

        # When
        entries, leaked = verify.error_log_entries('\n'.join([leaking, redacted, access]), values)
        clean_entries, clean = verify.error_log_entries('\n'.join([redacted, access]), values)

        # Then
        self.assertEqual([leaking, redacted], entries)
        self.assertEqual(['Referer', 'code'], leaked)
        self.assertEqual([redacted], clean_entries)
        self.assertEqual([], clean)

    def test_givenPriorDiscoveryAndIncompleteProbes_whenMatched_thenEveryProbePathAndMarkerRequired(self):
        # Given the earlier live-api-without-keycloak discovery error, a stale probe marker, a duplicate
        # hit on one probe path, an access-log entry, and only 4 of the 5 current probe paths
        marker = 'probe-current-run'
        paths = list(verify.ERROR_LOG_PROBES)
        discovery = (f'caddy-1  | {{"level":"error","logger":"http.log.error.log1","msg":"dial tcp",'
                     f'"request":{{"host":"{verify.AUTH_HOST}:4443","uri":"{verify.DISCOVERY}"}},"status":502}}')
        stale = (f'caddy-1  | {{"level":"error","logger":"http.log.error.log1","msg":"dial tcp",'
                 f'"request":{{"host":"{verify.AUTH_HOST}:4443","uri":"{paths[4]}?code=REDACTED&probe=old-run"}},'
                 f'"status":502}}')
        wrong_host = (f'caddy-1  | {{"level":"error","logger":"http.log.error.log1","msg":"dial tcp",'
                      f'"request":{{"host":"{verify.API_HOST}:4443","uri":"{paths[4]}?code=REDACTED&probe={marker}"}},'
                      f'"status":502}}')
        access = (f'caddy-1  | {{"level":"info","logger":"http.log.access.log1","msg":"handled request",'
                  f'"request":{{"host":"{verify.AUTH_HOST}:4443","uri":"{paths[4]}?code=REDACTED&probe={marker}"}}}}')
        first_four = [
            f'caddy-1  | {{"level":"error","logger":"http.log.error.log1","msg":"dial tcp",'
            f'"request":{{"host":"{verify.AUTH_HOST}:4443","uri":"{path}?state=REDACTED&probe={marker}"}},"status":502}}'
            for path in (*paths[:4], paths[0])
        ]
        fifth = (f'caddy-1  | {{"level":"error","logger":"http.log.error.log1","msg":"dial tcp",'
                 f'"request":{{"host":"{verify.AUTH_HOST}:4443","uri":"{paths[4]}?code=REDACTED&probe={marker}"}},'
                 f'"status":502}}')

        # When only 4 probe paths have been logged alongside unrelated/stale error entries (5+ host errors total)
        partial_entries, partial_leaked = verify.error_log_entries(
            '\n'.join([discovery, stale, wrong_host, access, *first_four]), {})
        complete_entries, complete_leaked = verify.error_log_entries(
            '\n'.join([discovery, stale, wrong_host, access, *first_four, fifth]), {})

        # Then
        self.assertEqual([], partial_leaked)
        self.assertEqual(sorted(paths[:4]), verify.error_log_probe_matches(partial_entries, marker))
        self.assertLess(len(verify.error_log_probe_matches(partial_entries, marker)), len(verify.ERROR_LOG_PROBES))
        self.assertEqual([], complete_leaked)
        self.assertEqual(sorted(paths), verify.error_log_probe_matches(complete_entries, marker))

    def test_givenErrorLogChecks_whenPriorDiscoveryMasksMissingProbe_thenPollsAndRequiresAllProbes(self):
        class FakeHelpers:
            def __init__(self, max_polls=3):
                self.max_polls = max_polls
                self.polls = 0

            def call_timeout(self, remaining):
                return min(10.0, max(1.0, remaining))

            def poll_until(self, probe, timeout, interval=0.5):
                for step in range(self.max_polls):
                    self.polls += 1
                    result = probe(max(0.0, timeout - step * interval))
                    if result:
                        return result
                return False

        class FakeReport:
            def __init__(self):
                self.recorded = []

            def check(self, name, condition, detail):
                self.recorded.append((name, condition, detail))

        def make_entry(host, uri):
            return (f'caddy-1  | {{"level":"error","logger":"http.log.error.log1","msg":"dial tcp",'
                    f'"request":{{"host":"{host}:4443","uri":"{uri}"}},"status":502}}')

        class FakeLive:
            def __init__(self, complete_on_poll):
                self.sent = []
                self.stopped = []
                self.complete_on_poll = complete_on_poll
                self.log_calls = 0

            def https(self, method, path, host=None, headers=None):
                self.sent.append((host, path))
                return 502, {}, b''

            def compose(self, *args, timeout=None):
                if args and args[0] == 'stop':
                    self.stopped.append(args[1])
                    return type('ComposeResult', (), {'stdout': ''})()
                self.log_calls += 1
                sent = self.sent if self.complete_on_poll and self.log_calls >= self.complete_on_poll else self.sent[:4]
                # Redact synthetic secrets just as Caddy's global log filter does, keeping probe=<marker>.
                redacted = [(host, re.sub(r'=synthetic-[^&]+', '=REDACTED', uri)) for host, uri in sent]
                entries = [make_entry(verify.AUTH_HOST, verify.DISCOVERY)] + [
                    make_entry(host, uri) for host, uri in redacted
                ]
                return type('ComposeResult', (), {'stdout': '\n'.join(entries)})()

        # Given all 5 auth probes and the dashboard probe reach Caddy only on the second poll
        live_delayed = FakeLive(complete_on_poll=2)
        helpers_delayed = FakeHelpers(max_polls=3)
        report_delayed = FakeReport()
        verify.error_log_checks(live_delayed, helpers_delayed, report_delayed)
        self.assertEqual(['frontend'], live_delayed.stopped)
        self.assertEqual([('live-error-log-redaction', True)], [(n, c) for n, c, _ in report_delayed.recorded])
        self.assertEqual(2, helpers_delayed.polls)

        # When only 4 of the 5 auth probes ever reach the error log despite discovery making 5 host entries
        report_missing = FakeReport()
        verify.error_log_checks(FakeLive(complete_on_poll=None), FakeHelpers(max_polls=2), report_missing)
        self.assertEqual([('live-error-log-redaction', False)], [(n, c) for n, c, _ in report_missing.recorded])
        self.assertIn(f'{verify.AUTH_HOST} 4/5', report_missing.recorded[0][2])
    # ==================== HOST POLICY ====================

    def test_givenNftFromEdgeAllowsKeycloakPort9000_whenChecked_thenViolation(self):
        mutations = {
            'port set with 9000': lambda policy: policy.replace(
                'ip daddr 172.30.0.30 tcp dport 8080 accept', 'ip daddr 172.30.0.30 tcp dport { 8080, 9000 } accept'),
            'extra management rule': lambda policy: policy.replace(
                '\t\tcounter name "edge_denied" drop\n',
                '\t\tip saddr 172.30.0.20 ip daddr 172.30.0.30 tcp dport 9000 accept\n\t\tcounter name "edge_denied" drop\n'),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                policy = mutate(COMPLIANT_POLICY)
                self.assertNotEqual(COMPLIANT_POLICY, policy)

                # When
                violations = verify.check_egress_policy(policy)

                # Then
                self.assertIn('egress-policy', rules(violations))

    def test_givenNftFromEdgeWithoutKeycloakRule_whenChecked_thenViolation(self):
        mutations = {
            'rule removed': lambda policy: policy.replace(
                '\t\tip saddr {{ 172.30.0.10, 172.30.0.20, 172.30.0.40 }} ip daddr 172.30.0.30 tcp dport 8080 accept\n'
                .replace('{{', '{').replace('}}', '}'), ''),
            'any edge source': lambda policy: policy.replace(
                'ip saddr { 172.30.0.10, 172.30.0.20, 172.30.0.40 } ip daddr 172.30.0.30', 'ip daddr 172.30.0.30'),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                policy = mutate(COMPLIANT_POLICY)
                self.assertNotEqual(COMPLIANT_POLICY, policy)

                # When
                violations = verify.check_egress_policy(policy)

                # Then
                self.assertIn('egress-policy', rules(violations))

    def test_givenKeycloakDataOrSmtpPolicyWeakened_whenChecked_thenViolation(self):
        mutations = {
            'keycloak to PostgreSQL removed': lambda p: p.replace(
                '\t\tip saddr 172.29.0.12 ip daddr 172.29.0.10 tcp dport 5432 accept\n', ''),
            'keycloak to the broker': lambda p: p.replace(
                '\t\tip saddr 172.29.0.12 ip daddr 172.29.0.10 tcp dport 5432 accept\n',
                '\t\tip saddr 172.29.0.12 ip daddr 172.29.0.10 tcp dport 5432 accept\n'
                '\t\tip saddr 172.29.0.12 ip daddr 172.29.0.11 tcp dport 5672 accept\n'),
            'kc-egress not filtered': lambda p: p.replace('\t\tiifname "hr-kc-egress" jump from_kc_egress\n', ''),
            'kc-egress accepts 25': lambda p: p.replace('tcp dport 465 accept', 'tcp dport { 25, 465 } accept'),
            'kc-egress accepts 587 again': lambda p: p.replace('tcp dport 465 accept', 'tcp dport { 465, 587 } accept'),
            'kc-egress accepts 587 only': lambda p: p.replace('tcp dport 465 accept', 'tcp dport 587 accept'),
            'kc-egress reaches private ranges': lambda p: p.replace(
                '\t\tip daddr @bogons_v4 counter name "kc_egress_denied" drop\n', ''),
            'kc-egress IPv6': lambda p: p.replace('\t\tmeta nfproto ipv6 counter name "kc_egress_denied" drop\n', ''),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                policy = mutate(COMPLIANT_POLICY)
                self.assertNotEqual(COMPLIANT_POLICY, policy, label)

                # When
                violations = verify.check_egress_policy(policy)

                # Then
                self.assertIn('egress-policy', rules(violations))

    # ==================== DATABASE SCRIPTS AND SECRETS ====================

    def test_givenKeycloakSqlWithoutLoggingGuard_whenChecked_thenViolation(self):
        name = '20-keycloak-database.sh'
        mutations = {
            'no statement-log guard': lambda text: text.replace("SET log_statement = 'none';\n", ''),
            'no error-statement guard': lambda text: text.replace("SET log_min_error_statement = 'panic';\n", ''),
            'guard after the password is read': lambda text: text.replace(
                "SET log_min_duration_statement = -1;\n\\set keycloak_password `cat :'password_file'`\n",
                "\\set keycloak_password `cat :'password_file'`\nSET log_min_duration_statement = -1;\n"),
            'password kept after ALTER ROLE': lambda text: text.replace('\\unset keycloak_password\n', ''),
            'unquoted heredoc': lambda text: text.replace("<<'SQL'", '<<SQL'),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                scripts = keycloak_scripts()
                mutated = mutate(scripts[name])
                self.assertNotEqual(scripts[name], mutated, label)
                scripts[name] = mutated

                # When
                violations = verify.check_keycloak_sql(scripts)

                # Then
                self.assertIn('keycloak-database', rules(violations))

    def test_givenKeycloakDbPasswordAlphabetNotAlphanumeric_whenChecked_thenViolation(self):
        text = verify.RENDER_SECRETS.read_text(encoding='utf-8')
        mutations = {
            'base64 alphabet': lambda text: text.replace(
                "grep -Eqx '[A-Za-z0-9]{32,}' \"$path\" ||\n\t\t\tfail \"$name must be 32 or more letters or digits (LC_ALL",
                "grep -Eqx '[A-Za-z0-9+/=]{32,}' \"$path\" ||\n\t\t\tfail \"$name must be 32 or more letters or digits (LC_ALL"),
            'shared branch with the other passwords': lambda text: text.replace('\tkeycloak-db-password)\n', '\tkeycloak-db-password-unused)\n'),
            'keycloak.conf not derived': lambda text: text.replace("printf 'db-password='", "printf 'db_password='"),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                mutated = mutate(text)
                self.assertNotEqual(text, mutated, label)

                # When
                violations = verify.check_render_secrets(mutated)

                # Then
                self.assertIn('render-secrets', rules(violations))

    # ==================== SECRET STORAGE (step R8.4b, ADR-025) ====================

    def test_givenRepositoryDeployFiles_whenChecked_thenNoSecretStorageViolation(self):
        # Given the committed deploy/ files
        env_example = verify.ENV_EXAMPLE.read_text(encoding='utf-8')
        files = verify.deploy_text_files()

        # When
        violations = verify.check_secret_storage(env_example, files)

        # Then
        self.assertEqual([], [violation.detail for violation in violations])
        self.assertIn('bin/render-secrets.sh', files)
        self.assertIn('bin/check-secret-storage.py', files)

    def test_givenDiskSecretLocations_whenChecked_thenViolation(self):
        env_example = 'HOOKRELAY_SECRETS_DIR=/run/hookrelay/secrets\n'
        files = {'bin/render-secrets.sh': 'age_key=\n', 'README.md': 'Unlock with bin/unlock.sh.\n'}
        mutations = {
            'secrets directory on the OS disk': (env_example.replace('/run/hookrelay', '/etc/hookrelay'), files),
            'secrets directory on the data disk': (env_example.replace('/run/hookrelay', '/srv/hookrelay-data'), files),
            'no secrets directory': ('', files),
            # maintainer comment 8: the prefix must hold after normalisation, and .. is refused
            'parent step out of /run': (env_example.replace('/run/hookrelay', '/run/../etc/hookrelay'), files),
            'parent step inside /run': (env_example.replace('/run/hookrelay', '/run/hookrelay/../hookrelay'), files),
            'relative directory': (env_example.replace('/run/hookrelay', 'run/hookrelay'), files),
            '/run itself': ('HOOKRELAY_SECRETS_DIR=/run/\n', files),
            'secrets directory set twice': (env_example * 2, files),
            'default identity in render-secrets.sh': (env_example, dict(files, **{
                'bin/render-secrets.sh': 'age_key=/etc/hookrelay/age.key\n'})),
            'default identity elsewhere on disk': (env_example, dict(files, **{
                'bin/render-secrets.sh': 'age_key=/root/age.key\n'})),
            'README renders to the old directory': (env_example, dict(files, **{
                'README.md': '--target /etc/hookrelay/secrets\n'})),
            'README generates the identity on disk': (env_example, dict(files, **{
                'azure/README.md': 'age-keygen -o /etc/hookrelay/age.key\n'})),
        }
        for label, (example, deploy_files) in mutations.items():
            with self.subTest(label):
                # Given
                # When
                violations = verify.check_secret_storage(example, deploy_files)

                # Then
                self.assertIn('secret-storage', rules(violations))

    def test_givenRefuserNamesTheOldLocations_whenChecked_thenNoViolation(self):
        # Given check-secret-storage.py, which lists the old locations in order to refuse them
        files = {'bin/render-secrets.sh': 'age_key=\n',
                 'bin/check-secret-storage.py': "IDENTITY_PATHS = (Path('/etc/hookrelay/age.key'),)\n"}

        # When
        violations = verify.check_secret_storage('HOOKRELAY_SECRETS_DIR=/run/hookrelay/secrets\n', files)

        # Then
        self.assertEqual([], violations)

    def test_givenRepositoryDeployAndUnlockScripts_whenWiringChecked_thenNoViolation(self):
        # Given the committed scripts
        files = verify.deploy_text_files()

        # When
        violations = verify.check_storage_wiring(files['bin/deploy.sh'], files['bin/unlock.sh'])

        # Then
        self.assertEqual([], [violation.detail for violation in violations])

    def test_givenStorageCheckRemovedOrMovedOrIgnored_whenWiringChecked_thenViolation(self):
        deploy_sh = (verify.DEPLOY / 'bin' / 'deploy.sh').read_text(encoding='utf-8')
        unlock_sh = (verify.DEPLOY / 'bin' / 'unlock.sh').read_text(encoding='utf-8')
        deploy_call = '\tpython3 "$deploy_dir/bin/check-secret-storage.py" --path "$directory" >/dev/null ||\n'
        deploy_refusal = ('\t\tfail "refusing to deploy: the secrets must live in memory only (above; '
                          'docs/secrets.md, ADR-025)"\n')
        target_call = 'python3 "$deploy_dir/bin/check-secret-storage.py" --path "$secrets_dir" --unlock ||\n'
        identity_call = 'python3 "$deploy_dir/bin/check-secret-storage.py" --path "$identity_dir" >/dev/null ||\n'
        loop = '\tfor name in "${secret_files[@]}"; do\n'
        read = 'head -c $((identity_limit + 1)) >"$identity"\n'
        self.assertIn(deploy_call + deploy_refusal, deploy_sh)
        for text, needle in ((deploy_sh, loop), (unlock_sh, target_call), (unlock_sh, identity_call), (unlock_sh, read)):
            self.assertEqual(1, text.count(needle), needle)
        mutations = {
            'deploy.sh: check removed': (deploy_sh.replace(deploy_call + deploy_refusal, ''), unlock_sh),
            'deploy.sh: check commented out': (deploy_sh.replace(deploy_call, '\t# ' + deploy_call.lstrip('\t')), unlock_sh),
            'deploy.sh: refusal ignored': (deploy_sh.replace(deploy_call + deploy_refusal, deploy_call + '\t\ttrue\n'), unlock_sh),
            'deploy.sh: check after the secret-file loop': (
                deploy_sh.replace(deploy_call + deploy_refusal, '').replace(loop, loop + deploy_call + deploy_refusal), unlock_sh),
            'deploy.sh: check_secrets no longer called': (deploy_sh.replace('\ncheck_secrets\n', '\n'), unlock_sh),
            'unlock.sh: target check removed': (deploy_sh, unlock_sh.replace(target_call, 'true ||\n')),
            'unlock.sh: identity directory check removed': (deploy_sh, unlock_sh.replace(identity_call, 'true ||\n')),
            'unlock.sh: identity read before the checks': (
                deploy_sh, unlock_sh.replace(read, '').replace(target_call, read + target_call)),
        }
        for label, (mutated_deploy, mutated_unlock) in mutations.items():
            with self.subTest(label):
                # Given
                self.assertTrue(mutated_deploy != deploy_sh or mutated_unlock != unlock_sh, 'mutation did not apply')

                # When
                violations = verify.check_storage_wiring(mutated_deploy, mutated_unlock)

                # Then
                self.assertIn('secret-storage', rules(violations))

    def test_givenIgnoredLocalFilesUnderDeploy_whenListed_thenOnlyFilesGitWouldCommitAreRead(self):
        with tempfile.TemporaryDirectory() as temporary:
            # Given a checkout with a real deploy/.env.prod and alert secrets (git-ignored), a tracked
            # README and a new, not yet added file
            root = Path(temporary).resolve()
            deploy = root / 'deploy'
            (deploy / 'observability' / 'alert-secrets').mkdir(parents=True)
            (root / '.gitignore').write_text('deploy/.env.prod\n')
            (deploy / 'observability' / 'alert-secrets' / '.gitignore').write_text('*\n!.gitignore\n')
            (deploy / '.env.prod').write_text('HOOKRELAY_SECRETS_DIR=/etc/hookrelay/secrets\n')
            (deploy / 'observability' / 'alert-secrets' / 'smtp-password').write_text('/etc/hookrelay/age.key\n')
            (deploy / 'README.md').write_text('Unlock with bin/unlock.sh.\n')
            (deploy / 'NEW.md').write_text('a new file\n')
            git = ['git', '-C', str(root), '-c', 'core.hooksPath=/dev/null']
            subprocess.run(git + ['init', '-q'], check=True)
            subprocess.run(git + ['add', '.gitignore', 'deploy/README.md',
                                  'deploy/observability/alert-secrets/.gitignore'], check=True)

            # When
            with mock.patch.object(verify, 'ROOT', root), mock.patch.object(verify, 'DEPLOY', deploy):
                files = verify.deploy_text_files()

            # Then
            self.assertEqual(['NEW.md', 'README.md', 'observability/alert-secrets/.gitignore'], sorted(files))
            self.assertEqual([], verify.check_secret_storage('HOOKRELAY_SECRETS_DIR=/run/hookrelay/secrets\n',
                                                             dict(files, **{'bin/render-secrets.sh': 'age_key=\n'})))

    def test_givenNoGitCheckout_whenListed_thenEveryFileUnderDeployIsRead(self):
        with tempfile.TemporaryDirectory() as temporary:
            # Given an unpacked release archive: no .git
            root = Path(temporary).resolve()
            (root / 'deploy' / 'bin').mkdir(parents=True)
            (root / 'deploy' / 'README.md').write_text('readme\n')
            (root / 'deploy' / 'bin' / 'unlock.sh').write_text('#!/bin/sh\n')
            environment = dict(os.environ, GIT_CEILING_DIRECTORIES=str(root.parent))

            # When
            with mock.patch.object(verify, 'ROOT', root), mock.patch.object(verify, 'DEPLOY', root / 'deploy'), \
                    mock.patch.dict(os.environ, environment, clear=True):
                files = verify.deploy_text_files()

            # Then
            self.assertEqual(['README.md', 'bin/unlock.sh'], sorted(files))

    # ==================== LIVE HELPERS ====================

    def test_givenRepeatedResponseHeader_whenCollected_thenValuesJoined(self):
        # Given: a header Caddy and Keycloak would both set if Caddy's were not deferred
        pairs = [('Referrer-Policy', 'no-referrer'), ('referrer-policy', 'no-referrer'), ('Server', 'x')]

        # When
        headers = verify.response_headers(pairs)

        # Then
        self.assertEqual({'referrer-policy': 'no-referrer, no-referrer', 'server': 'x'}, headers)

    def test_givenComposePortOutput_whenRead_thenOnlyAHostBindingCounts(self):
        # Given / When / Then: Compose 5.7 prints :0 for a port that has no host binding
        self.assertFalse(verify.compose_port_published(':0'))
        self.assertFalse(verify.compose_port_published(''))
        self.assertTrue(verify.compose_port_published('127.0.0.1:18080'))
        self.assertTrue(verify.compose_port_published('0.0.0.0:8080\n'))

    def test_givenDiscoveryWithForgedPrefix_whenCompared_thenChangeDetected(self):
        # Given
        plain = {key: f'https://auth.localhost/realms/hookrelay/{key}' for key in verify.DISCOVERY_URL_KEYS}
        forged = dict(plain, token_endpoint='https://auth.localhost/evil/realms/hookrelay/token')

        # When / Then
        self.assertTrue(verify.discovery_unchanged(plain, dict(plain)))
        self.assertFalse(verify.discovery_unchanged(plain, forged))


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
            'deploy': {'resources': {'limits': {'cpus': 0.25, 'memory': '134217728'}}},
            'networks': {'receiver': None},
        },
    },
    'networks': {'receiver': {'driver': 'bridge'}},
}


COMPOSE_TEXT = (REPOSITORY / 'deploy' / 'compose.prod.yml').read_text(encoding='utf-8')


class FrontendPolicyTest(unittest.TestCase):
    """FRONTEND_PLAN step F.3 (J, Python): the frontend service, the cross-service settings, the
    host-name guards, the dashboard site of Caddy and the dashboard's flows in the host policy."""

    # ==================== COMPLIANT DASHBOARD ====================

    def test_givenCompliantFrontendAndRepositoryDashboardSite_whenChecked_thenNoViolation(self):
        # Given
        caddyfiles, files = caddy_files()
        policy = (verify.DEPLOY / 'egress' / 'hookrelay-egress.nft').read_text(encoding='utf-8')

        # When
        violations = (verify.check_config(compliant()) + verify.check_host_guards(COMPOSE_TEXT)
                      + verify.check_dashboard_site(verify.parse_caddyfile(caddyfiles['Caddyfile'], reader(files))
                                                    .sites[verify.DASHBOARD_SITE])
                      + [violation for violation in verify.check_caddy_structure(caddyfiles, files)
                         if 'dashboard' in violation.detail]
                      + verify.check_frontend_policy(policy))

        # Then
        self.assertEqual([], violations)

    # ==================== FRONTEND SERVICE ====================

    def test_givenFrontendPublishesPort_whenChecked_thenViolation(self):
        # Given
        config = compliant()
        config['services']['frontend']['ports'] = [{'mode': 'ingress', 'host_ip': '127.0.0.1', 'target': 3000,
                                                    'published': '3001', 'protocol': 'tcp'}]

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn(verify.Violation('published-ports', f'frontend publishes {config["services"]["frontend"]["ports"]}'),
                      violations)

    def test_givenFrontendOnDataNetwork_whenChecked_thenViolation(self):
        # Given: the dashboard would reach PostgreSQL and RabbitMQ directly
        config = compliant()
        config['services']['frontend']['networks']['data'] = {'ipv4_address': '172.29.0.40'}

        # When
        violations = verify.check_config(config)

        # Then
        self.assertIn(verify.Violation('service-networks', "frontend joins ['data', 'edge'], expected ['edge']"),
                      violations)

    def test_givenFrontendOnEgressNetworkOrAnotherAddress_whenChecked_thenViolation(self):
        mutations = {
            'egress network': lambda frontend: frontend['networks'].update(egress={'ipv4_address': '172.28.0.40'}),
            'another edge address': lambda frontend: frontend['networks']['edge'].update(ipv4_address='172.30.0.41'),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                config = compliant()
                mutate(config['services']['frontend'])

                # When
                violations = verify.check_config(config)

                # Then
                self.assertTrue({'service-networks', 'static-addresses'} & rules(violations), violations)

    def test_givenFrontendClientSecretInEnvironment_whenChecked_thenViolation(self):
        for variable in ('HOOKRELAY_OIDC_CLIENT_SECRET', 'KEYCLOAK_CLIENT_SECRET', 'HOOKRELAY_SESSION_TOKEN'):
            with self.subTest(variable=variable):
                # Given
                config = compliant()
                config['services']['frontend']['environment'][variable] = 'value-in-docker-inspect'

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn(verify.Violation('secret-in-environment', f'frontend sets {variable} in its environment'),
                              violations)

    def test_givenFrontendSecretFileElsewhereOrSharedWithTheBackend_whenChecked_thenViolation(self):
        mutations = {
            'no secret file': lambda services: services['frontend'].pop('secrets'),
            'another target': lambda services: services['frontend'].update(secrets=[{
                'source': 'keycloak-dashboard-client-secret', 'target': '/app/secret'}]),
            'also in the backend': lambda services: services['backend']['secrets'].append({
                'source': 'keycloak-dashboard-client-secret', 'target': '/run/secrets/keycloak-dashboard-client-secret'}),
            'secret file variable elsewhere': lambda services: services['frontend']['environment'].update(
                HOOKRELAY_OIDC_CLIENT_SECRET_FILE='/app/secret'),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                config = compliant()
                mutate(config['services'])

                # When
                violations = verify.check_config(config)

                # Then
                self.assertTrue({'secret-files', 'frontend-service'} & rules(violations), violations)

    def test_givenFrontendHardeningRemoved_whenChecked_thenViolation(self):
        mutations = {
            'writable root': (lambda frontend: frontend.update(read_only=False), 'container-hardening'),
            'capabilities kept': (lambda frontend: frontend.pop('cap_drop'), 'container-hardening'),
            'privilege escalation': (lambda frontend: frontend.update(security_opt=[]), 'container-hardening'),
            'root user': (lambda frontend: frontend.update(user='0:0'), 'container-hardening'),
            'no user': (lambda frontend: frontend.pop('user'), 'frontend-service'),
            'no memory limit': (lambda frontend: frontend.pop('deploy'), 'container-hardening'),
            'no /tmp tmpfs': (lambda frontend: frontend.pop('tmpfs'), 'frontend-service'),
            'health check disabled': (lambda frontend: frontend.update(healthcheck={'disable': True}), 'frontend-service'),
            'image by tag': (lambda frontend: frontend.update(image='ghcr.io/lord-lava/hookrelay-frontend:latest'),
                             'image-digest'),
        }
        for label, (mutate, rule) in mutations.items():
            with self.subTest(label):
                # Given
                config = compliant()
                mutate(config['services']['frontend'])

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn(rule, rules(violations), violations)

    def test_givenFrontendInternalSettingWrong_whenChecked_thenViolation(self):
        mutations = {
            # The service name resolves to Keycloak's data address, which the host policy never admits.
            'HOOKRELAY_OIDC_INTERNAL_BASE_URL': 'http://keycloak:8080',
            'HOOKRELAY_BACKEND_INTERNAL_URL': 'http://backend:9090',
            'HOOKRELAY_OIDC_CLIENT_ID': 'hookrelay-backend-admin',
        }
        for variable, value in mutations.items():
            with self.subTest(variable=variable):
                # Given
                config = compliant()
                config['services']['frontend']['environment'][variable] = value

                # When
                violations = verify.check_config(config)

                # Then
                self.assertIn('frontend-service', rules(violations))
                self.assertTrue(any(variable in violation.detail for violation in violations), violations)

    def test_givenFrontendIssuerDifferentFromBackend_whenChecked_thenViolation(self):
        # Given: the console API would refuse every token the dashboard holds
        config = compliant()
        config['services']['frontend']['environment']['HOOKRELAY_OIDC_ISSUER'] = 'https://login.example.com/realms/hookrelay'

        # When
        violations = verify.check_frontend(config)

        # Then
        details = [violation.detail for violation in violations]
        self.assertTrue(any("differs from the backend's" in detail for detail in details), details)
        self.assertTrue(any("is not Keycloak's KC_HOSTNAME/realms/hookrelay" in detail for detail in details), details)
        self.assertTrue(any('HOOKRELAY_KEYCLOAK_ACCOUNT_URL' in detail for detail in details), details)

    def test_givenDashboardOriginDifferentFromBackendBaseUrl_whenChecked_thenViolation(self):
        mutations = {
            'frontend origin': ('frontend', 'HOOKRELAY_DASHBOARD_ORIGIN', 'https://dashboard.example.com'),
            "backend's base URL": ('backend', 'HOOKRELAY_DASHBOARD_BASE_URL', 'https://dashboard.example.com'),
            "Caddy's dashboard host": ('caddy', 'HOOKRELAY_DASHBOARD_HOST', 'dashboard.example.com'),
            'plain http origin': ('frontend', 'HOOKRELAY_DASHBOARD_ORIGIN', 'http://app.example.com'),
        }
        for label, (service, variable, value) in mutations.items():
            with self.subTest(label):
                # Given
                config = compliant()
                config['services'][service]['environment'][variable] = value

                # When
                violations = verify.check_frontend(config)

                # Then
                self.assertTrue(violations, label)
                self.assertTrue(all(violation.rule == 'frontend-service' for violation in violations), violations)

    def test_givenCaddyDependsOnFrontend_whenChecked_thenViolation(self):
        # Given: Caddy, and with it the API and sign-in sites, would wait for the dashboard
        config = compliant()
        config['services']['caddy']['depends_on'] = {
            'backend': {'condition': 'service_healthy', 'required': True},
            'frontend': {'condition': 'service_healthy', 'required': True}}

        # When
        violations = verify.check_frontend(config)

        # Then
        self.assertEqual([verify.Violation('frontend-service', 'caddy depends on frontend: the API and sign-in sites '
                                                               'must start without the dashboard')], violations)

    # ==================== HOST-NAME GUARDS ====================

    def test_givenAuthHostWithoutRequiredGuard_whenChecked_thenViolation(self):
        guarded = '${HOOKRELAY_AUTH_HOST:?set the Keycloak public host}'
        self.assertIn(guarded, COMPOSE_TEXT)
        for replacement in ('${HOOKRELAY_AUTH_HOST}', '${HOOKRELAY_AUTH_HOST:-auth.example.com}',
                            '${HOOKRELAY_AUTH_HOST-auth.example.com}', '$HOOKRELAY_AUTH_HOST', '${HOOKRELAY_AUTH_HOST:?}'):
            with self.subTest(replacement=replacement):
                # Given: the frontend's issuer would become https:///realms/hookrelay or a default host
                text = COMPOSE_TEXT.replace(guarded, replacement, 1)

                # When
                violations = verify.check_host_guards(text)

                # Then
                self.assertEqual(1, len(violations), violations)
                self.assertEqual('host-guards', violations[0].rule)
                self.assertIn(replacement, violations[0].detail)

    def test_givenRepositoryComposeFile_whenHostGuardsChecked_thenEveryHostInterpolationIsRequired(self):
        # When
        violations = verify.check_host_guards(COMPOSE_TEXT)

        # Then
        self.assertEqual([], violations)
        self.assertGreaterEqual(COMPOSE_TEXT.count('${HOOKRELAY_DASHBOARD_HOST:?'), 3)

    # ==================== CADDY DASHBOARD SITE ====================

    def dashboard_violations(self, files, caddyfiles=None):
        caddyfiles = caddyfiles or caddy_files()[0]
        return (verify.check_caddyfile(caddyfiles['Caddyfile'], reader(files))
                + verify.check_caddyfile(caddyfiles['Caddyfile.smoke'], reader(files))
                + verify.check_caddy_structure(caddyfiles, files))

    def test_givenDashboardSiteImportsTheApiSite_whenChecked_thenViolation(self):
        # Given: the API site's no-referrer would make the dashboard's own forms send Origin: null
        caddyfiles, files = caddy_files()
        caddyfiles = {name: text.replace('\timport /etc/caddy/dashboard-site.caddy\n',
                                         '\timport /etc/caddy/hookrelay-site.caddy\n')
                      for name, text in caddyfiles.items()}

        # When
        violations = self.dashboard_violations(files, caddyfiles)

        # Then
        self.assertIn('caddy-dashboard-site', rules(violations))
        self.assertTrue(any('imports /etc/caddy/hookrelay-site.caddy' in violation.detail for violation in violations),
                        violations)

    def test_givenDashboardSiteHeaderOrProxyDeviation_whenChecked_thenViolation(self):
        mutations = {
            'no-referrer': ('Referrer-Policy "same-origin"', 'Referrer-Policy "no-referrer"'),
            'no edge headers': ('import edge-headers\n', ''),
            'forwarded headers kept': ('\timport edge-proxy-headers\n', ''),
            'another upstream': ('reverse_proxy frontend:3000 {', 'reverse_proxy backend:8080 {'),
            'no health check': ('\thealth_uri /healthz\n', ''),
            'larger body cap': ('max_size 1MB', 'max_size 10MB'),
            # F.4 review S1: the stash's 1 KiB holds only at the edge
            'larger stash body cap': ('max_size 1KiB', 'max_size 1MB'),
            'stash cap on another path': ('request_body /invitations/stash* {', 'request_body /invitations/accept* {'),
            'no stash body cap': ('request_body /invitations/stash* {\n\tmax_size 1KiB\n}\n', ''),
        }
        for label, (old, new) in mutations.items():
            with self.subTest(label):
                # Given
                caddyfiles, files = caddy_files()
                self.assertIn(old, files['dashboard-site.caddy'])
                files['dashboard-site.caddy'] = files['dashboard-site.caddy'].replace(old, new, 1)

                # When
                violations = self.dashboard_violations(files, caddyfiles)

                # Then
                self.assertTrue({'caddy-dashboard-site', 'caddy-structure'} & rules(violations), label)

    def test_givenDashboardAccessLogKeepsACallbackValueOrHeader_whenChecked_thenViolation(self):
        lines = ['\t\t\tdelete code\n', '\t\t\tdelete state\n', '\t\t\tdelete session_state\n', '\t\t\tdelete iss\n',
                 '\t\tresp_headers>Location delete\n', '\t\tresp_headers>X-Action-Redirect delete\n',
                 '\t\trequest>headers>Referer delete\n',
                 '\t\trequest>headers>Cookie delete\n', '\t\tresp_headers>Set-Cookie delete\n']
        for line in lines:
            with self.subTest(line=line.strip()):
                # Given
                caddyfiles, files = caddy_files()
                self.assertIn(line, files['dashboard-site.caddy'])
                files['dashboard-site.caddy'] = files['dashboard-site.caddy'].replace(line, '', 1)

                # When
                violations = self.dashboard_violations(files, caddyfiles)

                # Then
                self.assertIn('caddy-dashboard-site', rules(violations), line)

    def test_givenDashboardSiteWithASecondLogger_whenChecked_thenViolation(self):
        # Given: edge-log as well, a second logger whose redaction differs
        caddyfiles, files = caddy_files()
        files['dashboard-site.caddy'] = files['dashboard-site.caddy'].replace('import edge-headers\n',
                                                                              'import edge-headers\nimport edge-log\n', 1)

        # When
        violations = self.dashboard_violations(files, caddyfiles)

        # Then
        self.assertIn(verify.Violation('caddy-structure', 'dashboard-site.caddy must not use "import edge-log": it '
                                                          'defines its own headers and its one access log'), violations)
        self.assertIn('caddy-dashboard-site', rules(violations))

    def test_givenEdgeLogKeepsTheLocationHeader_whenChecked_thenViolation(self):
        # Given: Keycloak's redirect to the dashboard's callback carries the authorization code
        caddyfiles, files = caddy_files()
        line = '\t\t\tresp_headers>Location delete\n'
        self.assertIn(line, files['snippets/edge-hardening.caddy'])
        files['snippets/edge-hardening.caddy'] = files['snippets/edge-hardening.caddy'].replace(line, '', 1)

        # When
        violations = self.dashboard_violations(files, caddyfiles)

        # Then
        self.assertTrue({'caddy-auth-site', 'caddy-structure'} <= rules(violations), violations)

    def test_givenDashboardSiteFileNotMountedOrSiteMissing_whenChecked_thenViolation(self):
        # Given
        config = compliant()
        caddy = config['services']['caddy']
        caddy['volumes'] = [volume for volume in caddy['volumes'] if volume['target'] != '/etc/caddy/dashboard-site.caddy']
        caddyfiles, files = caddy_files()
        without_site = caddyfiles['Caddyfile'].replace('{$HOOKRELAY_DASHBOARD_HOST} {\n\timport /etc/caddy/dashboard-site.caddy\n}\n', '')
        self.assertNotEqual(caddyfiles['Caddyfile'], without_site)

        # When
        mount = verify.check_config(config)
        site = verify.check_caddyfile(without_site, reader(files))

        # Then
        self.assertIn(verify.Violation('caddy-structure', 'caddy does not mount deploy/caddy/dashboard-site.caddy '
                                                          'read-only at /etc/caddy/dashboard-site.caddy'), mount)
        self.assertIn(verify.Violation('caddy-dashboard-site', 'no site {$HOOKRELAY_DASHBOARD_HOST}'), site)

    # ==================== HOST POLICY ====================

    def test_givenNftDashboardFlowsDeviate_whenChecked_thenViolation(self):
        policy = (verify.DEPLOY / 'egress' / 'hookrelay-egress.nft').read_text(encoding='utf-8')
        mutations = {
            'frontend to the management port': (
                'ip saddr 172.30.0.40 ip daddr 172.30.0.20 tcp dport 8080 accept',
                'ip saddr 172.30.0.40 ip daddr 172.30.0.20 tcp dport { 8080, 9090 } accept'),
            'no Caddy rule': ('\t\tip saddr 172.30.0.10 ip daddr 172.30.0.40 tcp dport 3000 accept\n', ''),
            'no backend rule': ('\t\tip saddr 172.30.0.40 ip daddr 172.30.0.20 tcp dport 8080 accept\n', ''),
            'backend to the frontend': (
                '\t\tip saddr 172.30.0.40 ip daddr 172.30.0.20 tcp dport 8080 accept\n',
                '\t\tip saddr 172.30.0.40 ip daddr 172.30.0.20 tcp dport 8080 accept\n'
                '\t\tip saddr 172.30.0.20 ip daddr 172.30.0.40 tcp dport 3000 accept\n'),
        }
        for label, (old, new) in mutations.items():
            with self.subTest(label):
                # Given
                self.assertIn(old, policy)
                mutated = policy.replace(old, new, 1)

                # When
                violations = verify.check_egress_policy(mutated)

                # Then
                self.assertIn('egress-policy', rules(violations), label)
                self.assertTrue(any('172.30.0.40' in violation.detail for violation in violations), violations)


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
            'caddy without a CPU cap': lambda c: c['services']['caddy']['deploy']['resources']['limits'].pop('cpus'),
            'caddy capped at one CPU': lambda c: c['services']['caddy']['deploy']['resources']['limits'].update(
                cpus=1.0),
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


class StaticBeforeLiveTest(unittest.TestCase):
    """CI's image-topology job runs the static checks only through --live (one step since
    2026-12-16), so --live must run them first and stop on a failure."""

    # ==================== ORDER ====================

    def test_givenFailingStaticChecks_whenRunWithLive_thenLiveNeverStartsAndTheRunFails(self):
        # Given
        with mock.patch.object(verify.shutil, 'which', return_value='/usr/bin/docker'), \
                mock.patch.object(verify, 'run_static', return_value=1) as static, \
                mock.patch.object(verify, 'run_live', return_value=0) as live:
            # When
            status = verify.main(['--live'])

        # Then
        self.assertEqual(1, status)
        static.assert_called_once_with()
        live.assert_not_called()

    def test_givenPassingStaticChecks_whenRunWithLive_thenLiveRunsAfterThem(self):
        # Given
        calls = []
        with mock.patch.object(verify.shutil, 'which', return_value='/usr/bin/docker'), \
                mock.patch.object(verify, 'run_static', side_effect=lambda: calls.append('static') or 0), \
                mock.patch.object(verify, 'run_live', side_effect=lambda *_: calls.append('live') or 0):
            # When
            status = verify.main(['--live'])

        # Then
        self.assertEqual(0, status)
        self.assertEqual(['static', 'live'], calls)

    def test_givenVerifyWorkflow_whenImageTopologyRead_thenOneUnconditionalLiveRunCoversTheStaticChecks(self):
        # Given
        workflow = (Path(__file__).resolve().parent.parent / '.github' / 'workflows' / 'verify.yml').read_text(encoding='utf-8')
        start = workflow.index('\n  image-topology:\n')
        job = workflow[start:workflow.index('\n  image-scans:\n')]

        # When
        runs = [line.strip() for line in job.splitlines() if 'verify-compose-prod.py' in line and line.strip().startswith('run:')]
        step = job[job.rindex('\n      - ', 0, job.index(runs[0])):job.index(runs[0])] if runs else ''

        # Then
        self.assertEqual(1, len(runs))
        self.assertIn(' --live ', runs[0])
        self.assertNotIn('\n        if:', step)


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
            # and the backend's Resend key of compose.email.yml (the stacks enable email, CFG-21)
            target = temp / 'secrets'
            self.assertEqual(sorted([*verify.secret_names(), verify.EMAIL_SECRET]),
                             sorted(path.name for path in target.iterdir()))
            self.assertEqual(['v0'], [path.name for path in (target / verify.KEYRING_SECRET).iterdir()])
            self.assertEqual(values['spring.datasource.password'],
                             (target / 'spring.datasource.password').read_text())
            self.assertRegex(values[verify.EMAIL_SECRET], r'^re_[A-Za-z0-9_]{20,}$')
            self.assertFalse((temp / 'secrets-store').exists())
            # Decision 47: derived by render-secrets.sh, and known to the leak scans
            self.assertEqual(values['alertmanager-heartbeat-url'] + '/fail',
                             (target / 'alertmanager-heartbeat-fail-url').read_text())
            self.assertEqual(values['alertmanager-heartbeat-fail-url'],
                             (target / 'alertmanager-heartbeat-fail-url').read_text())

    # ==================== FAKE EMAIL PROVIDER (docs/EMAIL_PLAN.md E3) ====================

    def test_givenSmokeEnvironment_whenWritten_thenEmailEnabledWithTheSmokeSenderAndTheLargestMonthlyBudget(self):
        with tempfile.TemporaryDirectory(prefix='verify-compose-prod-test-') as scratch:
            # Given
            path = Path(scratch) / 'env'

            # When
            verify.smoke_env_file(path, 'image:local', Path(scratch) / 'secrets', 'postgres:local')

            # Then: the console requires email under prod (CFG-21), so the stacks send to the fake; the
            # fake has no quota, so the daily window is off, while a monthly budget of 0 would turn
            # that window off too, which email enabled refuses (review M2): the largest one instead
            values = dict(line.split('=', 1) for line in path.read_text().splitlines() if line and not line.startswith('#'))
            self.assertEqual('true', values['HOOKRELAY_CONSOLE_ENABLED'])
            self.assertEqual('true', values['HOOKRELAY_EMAIL_ENABLED'])
            self.assertEqual(verify.SMOKE_FROM_ADDRESS, values['HOOKRELAY_EMAIL_FROM_ADDRESS'])
            self.assertEqual(('0', '100000000'),
                             (values['HOOKRELAY_EMAIL_BUDGET_DAILY'], values['HOOKRELAY_EMAIL_BUDGET_MONTHLY']))

    # ==================== ONE CAPTURED MAIL (docs/EMAIL_PLAN.md E3, review L7) ====================

    @staticmethod
    def rotation_notice(**fields):
        return {'id': 'm-1', 'to': [verify.SMOKE_OWNER_ADDRESS],
                'subject': 'HookRelay: Signing secret rotated for an endpoint in Smoke / Smoke',
                'text': 'API key hr_live_prodsmke rotated the signing secret.', 'html': '<p>rotated</p>', **fields}

    def test_givenExactlyTheRotationNoticeToTheOwner_whenChecked_thenNoProblem(self):
        # When
        problems = verify.single_mail_problems([self.rotation_notice()], verify.SMOKE_OWNER_ADDRESS,
                                               verify.ROTATION_SUBJECT, absent=('whsec_rotated',))

        # Then
        self.assertEqual([], problems)

    def test_givenNoneOrTwoMessages_whenChecked_thenTheCountIsReported(self):
        for messages in ([], [self.rotation_notice(), self.rotation_notice(id='m-2')]):
            with self.subTest(count=len(messages)):
                # When
                problems = verify.single_mail_problems(messages, verify.SMOKE_OWNER_ADDRESS, verify.ROTATION_SUBJECT)

                # Then
                self.assertEqual([f'{len(messages)} message(s) delivered (expected exactly 1)'], problems)

    def test_givenTheMessageIsNotTheRotationNoticeToTheOwnerAlone_whenChecked_thenEachDefectIsReported(self):
        cases = {'another recipient': (dict(to=['someone@smoke.test']), 'not addressed to the owner alone'),
                 'a second recipient': (dict(to=[verify.SMOKE_OWNER_ADDRESS, 'someone@smoke.test']),
                                        'not addressed to the owner alone'),
                 'no recipient': (dict(to=None), 'not addressed to the owner alone'),
                 'another kind': (dict(subject='HookRelay: You are invited'), 'does not name the rotation'),
                 'the rotated secret in the text': (dict(text='secret whsec_rotated'), 'carries a secret'),
                 'the rotated secret in the HTML': (dict(html='<b>whsec_rotated</b>'), 'carries a secret')}
        for label, (fields, expected) in cases.items():
            with self.subTest(label):
                # When
                problems = verify.single_mail_problems([self.rotation_notice(**fields)], verify.SMOKE_OWNER_ADDRESS,
                                                       verify.ROTATION_SUBJECT, absent=('whsec_rotated', ''))

                # Then
                self.assertEqual(1, len(problems), problems)
                self.assertIn(expected, problems[0])

    def test_givenLiveRun_whenItsJourneysEnd_thenExactlyOneMailIsAssertedBeforeTheBackendStops(self):
        # Given
        source = Path(spec.origin).read_text(encoding='utf-8')
        body = source.split('\ndef run_live(', 1)[1].split('\ndef main(', 1)[0]

        # When
        positions = {step: body.find(step) for step in (
            "report.check('live-email-fake-provider'", 'INSERT INTO organization_memberships',
            "'/rotate-secret'", 'error_log_checks(live, helpers, report)', "report.check('live-email-one-mail'",
            "live.compose('stop', 'backend')")}

        # Then: nothing is mailed before the journeys; the owner exists before the rotation; the count is
        # taken after every journey and while the backend still runs
        self.assertNotIn(-1, positions.values(), positions)
        self.assertEqual(sorted(positions.values()), list(positions.values()))
        self.assertIn('live-email-one-mail', verify.LIVE_ASSERTIONS)
        self.assertIn('  live-email-one-mail ', verify.__doc__)

    def test_givenTlsMaterial_whenFakeResendOverrideRendered_thenHardenedAliasOnAnInternalNetwork(self):
        # Given
        helpers = mock.Mock(RECEIVER_IMAGE='python:3@' + DIGEST)
        material = {'truststore': Path('/t/truststore.p12'),
                    'leaves': {verify.RESEND_HOST: {'cert': Path('/t/api.crt'), 'key': Path('/t/api.key')}}}

        # When
        override = verify.json.loads(verify.fake_resend_override(helpers, material, Path('/s'), Path('/m'), '501:20'))

        # Then: the fake answers the production base URL's host on a network without egress
        fake = override['services'][verify.FAKE_RESEND_SERVICE]
        self.assertEqual([verify.RESEND_HOST], fake['networks'][verify.FAKE_RESEND_NETWORK]['aliases'])
        self.assertTrue(override['networks'][verify.FAKE_RESEND_NETWORK]['internal'])
        self.assertNotIn('ports', fake)
        self.assertEqual((True, ['ALL'], '501:20'), (fake['read_only'], fake['cap_drop'], fake['user']))
        self.assertIn(f'/s/{verify.EMAIL_SECRET}:/run/fake-resend/api-key:ro', fake['volumes'])
        self.assertIn('/t/api.crt:/run/fake-resend/tls.crt:ro', fake['volumes'])
        self.assertIn('/m:/var/lib/fake-resend', fake['volumes'])
        # Then: the backend trusts the run's CA through the JVM's properties and ticks every second;
        # no email property is set, so production's base URL, key file and adapter stay in force
        backend = override['services']['backend']
        self.assertEqual(f'-Djavax.net.ssl.trustStore={verify.SMOKE_TRUSTSTORE} -Djavax.net.ssl.trustStoreType=PKCS12',
                         backend['environment']['JAVA_TOOL_OPTIONS'])
        self.assertEqual('1s', backend['environment']['HOOKRELAY_NOTIFICATION_EMAIL_WORKER_POLLINTERVAL'])
        self.assertEqual({'JAVA_TOOL_OPTIONS', 'HOOKRELAY_NOTIFICATION_EMAIL_WORKER_POLLINTERVAL'},
                         set(backend['environment']))
        self.assertEqual([f'/t/truststore.p12:{verify.SMOKE_TRUSTSTORE}:ro'], backend['volumes'])
        self.assertEqual({'condition': 'service_healthy'}, backend['depends_on'][verify.FAKE_RESEND_SERVICE])

    def test_givenMailboxFiles_whenRead_thenOldestFirstAndPartialFilesSkipped(self):
        with tempfile.TemporaryDirectory(prefix='verify-compose-prod-test-') as scratch:
            # Given: two delivered messages and a file still being written
            mailbox = Path(scratch)
            (mailbox / 'b.json').write_text('{"id": "b", "receivedAt": "2026-12-12T10:00:02.000+00:00"}')
            (mailbox / 'a.json').write_text('{"id": "a", "receivedAt": "2026-12-12T10:00:01.000+00:00"}')
            (mailbox / 'c.json').write_text('{"id": ')

            # When
            messages = verify.mailbox_messages(mailbox)

            # Then
            self.assertEqual(['a', 'b'], [message['id'] for message in messages])

    def test_givenOverrides_whenLiveConstructed_thenAfterTheSmokeFileInOrder(self):
        # When
        live = verify.Live('project', Path('/env'), (verify.EMAIL_FILE, Path('/t/compose.fake-resend.yml')))

        # Then
        files = [live.command[index + 1] for index, argument in enumerate(live.command) if argument == '-f']
        self.assertEqual([str(verify.COMPOSE_FILE), str(verify.SMOKE_FILE), str(verify.EMAIL_FILE),
                          '/t/compose.fake-resend.yml'], files)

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

    def test_givenRawHttpResponse_whenParsed_thenStatusHeadersAndBodyReturned(self):
        # Given
        raw = 'HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nX-A: 1\r\nX-A: 2\r\n\r\n{"keys": []}'

        # When
        status, headers, body = verify.parse_http_response(raw)

        # Then
        self.assertEqual(200, status)
        self.assertEqual({'content-type': 'application/json', 'x-a': '1, 2'}, headers)
        self.assertEqual('{"keys": []}', body)

    def test_givenNoStatusLine_whenParsed_thenStatusIsNone(self):
        for raw in ('', 'bash: connect: Connection refused', 'HTTP/2 200\r\n\r\n'):
            with self.subTest(raw=raw):
                # When
                status, _, _ = verify.parse_http_response(raw)

                # Then
                self.assertIsNone(status)

    def test_givenAdminConsolePage_whenRead_thenItsSignInUrlOrNone(self):
        cases = (('<script id="environment" type="application/json">\n{"serverBaseUrl": "http://localhost:8081", '
                  '"adminBaseUrl": "http://x"}\n</script>', 'http://localhost:8081'),
                 ('<script id="environment">not json</script>', None), ('<html></html>', None), ('', None))
        for page, expected in cases:
            with self.subTest(page=page):
                self.assertEqual(expected, verify.console_sign_in_url(page))

    def test_givenDiscoveryDocument_whenRead_thenItsIssuerOrNone(self):
        for body, expected in (('{"issuer": "https://auth.example/realms/r"}', 'https://auth.example/realms/r'), ('', None), ('{}', None)):
            with self.subTest(body=body):
                self.assertEqual(expected, verify.issuer_of(body))

    def test_givenGetentAhostsOutput_whenRead_thenDistinctAddressesSorted(self):
        # Given
        output = ('172.30.0.30     STREAM keycloak-edge\n172.30.0.30     DGRAM  \n'
                  '172.30.0.30     RAW    \n')

        # When
        addresses = verify.ipv4_addresses(output)

        # Then
        self.assertEqual(['172.30.0.30'], addresses)
        self.assertEqual([], verify.ipv4_addresses(''))

    def test_givenExportedDeploymentVars_whenIsolatedComposeEnvBuilt_thenDeploymentAndComposeOverridesRemoved(self):
        # Given: exported deployment variables alongside Docker connection settings
        exported = {
            'PATH': '/usr/bin', 'HOME': '/home/runner',
            'DOCKER_HOST': 'unix:///run/docker.sock', 'DOCKER_CONTEXT': 'default',
            'DOCKER_CONFIG': '/home/runner/.docker', 'DOCKER_TLS_VERIFY': '1',
            'HOOKRELAY_IMAGE': 'evil/other:latest', 'HOOKRELAY_POSTGRES_IMAGE': 'postgres:other',
            'HOOKRELAY_SECRETS_DIR': '/tmp/wrong-secrets', 'HOOKRELAY_ARCHIVE': 'on',
            'HOOKRELAY_PGBACKREST_REPO_PATH': '/elsewhere',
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
                    'HOOKRELAY_ARCHIVE', 'HOOKRELAY_PGBACKREST_REPO_PATH', 'FANOUT_ENABLED',
                    'DELIVERY_DISPATCHER_ENABLED', 'RETENTION_ENABLED', 'SIGNING_KEY_VERSION',
                    'COMPOSE_PROJECT_NAME', 'COMPOSE_FILE'):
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


class LiveAssertionListTest(unittest.TestCase):

    def test_givenLiveAssertions_whenListed_thenEachNameAppearsOnce(self):
        # Given: the report keeps a name pending until it is checked once, so a duplicate stays
        # pending and is printed as NOT VERIFIED after any later failure
        names = list(verify.LIVE_ASSERTIONS)

        # When
        duplicates = sorted({name for name in names if names.count(name) > 1})

        # Then
        self.assertEqual([], duplicates)


# The API's database 503 that Caddy's own 503 repeats (DatabaseUnavailability.java).
DATABASE_PROBLEM = {'type': 'about:blank', 'title': 'Service Unavailable', 'status': 503,
                    'detail': 'Database is temporarily unavailable'}
OWN_503_BLOCK_START = '\thandle_errors 503 {\n'
# The error routes of `caddy adapt` of deploy/caddy/Caddyfile in the pinned Caddy 2.11.9 image (host
# api.example.com): the own 503's route, then the header-only route of the own 413, 502 and 504.
ADAPTED_ERRORS = json.loads(r'''{"routes": [{"handle": [{"handler": "subroute", "routes": [{"handle": [{"handler": "subroute", "routes": [{"handle": [{"handler": "headers", "response": {"deferred": true, "delete": ["Server", "Via"], "set": {"Strict-Transport-Security": ["max-age=31536000; includeSubDomains"], "X-Content-Type-Options": ["nosniff"]}}}, {"handler": "headers", "response": {"set": {"Cache-Control": ["no-store"], "Content-Type": ["application/problem+json"], "Referrer-Policy": ["no-referrer"], "Retry-After": ["2"]}}}, {"body": "{\"type\":\"about:blank\",\"title\":\"Service Unavailable\",\"status\":503,\"detail\":\"Database is temporarily unavailable\"}", "handler": "static_response", "status_code": 503}]}]}], "match": [{"expression": "{http.error.status_code} in [503]"}]}, {"handle": [{"handler": "subroute", "routes": [{"handle": [{"handler": "headers", "response": {"deferred": true, "delete": ["Server", "Via"], "set": {"Strict-Transport-Security": ["max-age=31536000; includeSubDomains"], "X-Content-Type-Options": ["nosniff"]}}}, {"handler": "headers", "response": {"set": {"Referrer-Policy": ["no-referrer"]}}}]}]}], "match": [{"expression": "{http.error.status_code} in [413, 502, 504]"}]}]}], "match": [{"host": ["api.example.com"]}], "terminal": true}]}''')


def adapted(errors=None, logs=None, servers=None):
    """An adapted configuration with the :443 server's error routes and the global loggers."""
    config = {'apps': {'http': {'servers': servers if servers is not None else
                                {'srv0': {'listen': [':443'], 'errors': copy.deepcopy(errors or ADAPTED_ERRORS)}}}},
              'logging': {'logs': logs if logs is not None else {
                  'default': {'exclude': ['http.log.access.log0', 'http.log.error']},
                  'edge-errors': {'level': 'DEBUG', 'include': ['http.log.error']}}}}
    return config


def own_503_handlers(errors):
    """The handler list of the adapted own-503 route (subroute, subroute, route)."""
    return errors['routes'][0]['handle'][0]['routes'][0]['handle'][0]['routes'][0]['handle']


def own_errors_route(errors):
    """The adapted route of Caddy's own 413, 502 and 504 (the second route of the site's subroute)."""
    return errors['routes'][0]['handle'][0]['routes'][1]


def own_errors_handlers(errors):
    """The handler list of the adapted route of Caddy's own 413, 502 and 504."""
    return own_errors_route(errors)['handle'][0]['routes'][0]['handle']


class EdgeOwn503Test(unittest.TestCase):
    """Caddy's own 503 (defect R9.2-D2, maintainer decision 2026-12-15): the API's database problem with
    Retry-After when no upstream is ready; the backend's 503, 502, 504 and other statuses unchanged."""

    # ==================== SOURCE CHECK TESTS ====================

    def test_givenRepositoryCaddyfiles_whenChecked_thenOwn503AndErrorLoggerAccepted(self):
        # Given
        caddyfiles, files = caddy_files()

        for name, text in caddyfiles.items():
            with self.subTest(caddyfile=name):
                # When
                violations = verify.check_caddyfile(text, reader(files))

                # Then
                self.assertEqual([], violations)

    def test_givenJavaSource_whenDatabaseProblemRead_thenMembersAndRetryAfter(self):
        # Given / When
        problem, retry_after = verify.api_database_problem()

        # Then: the members the API's ServiceUnavailable response carries
        self.assertEqual(DATABASE_PROBLEM, problem)
        self.assertEqual(2, retry_after)

    def test_givenJavaSourceWithoutConstants_whenDatabaseProblemRead_thenNone(self):
        # Given
        source = 'public final class DatabaseUnavailability { static final int OTHER = 1; }'

        # When
        result = verify.api_database_problem(source)

        # Then
        self.assertEqual((None, None), result)

    def test_givenApiSiteWithoutOwn503_whenChecked_thenViolation(self):
        # Given: the site as it was before the R9.2-D2 fix, Caddy's body-less 503
        start = COMPLIANT_CADDYFILE.index(OWN_503_BLOCK_START)
        end = COMPLIANT_CADDYFILE.index('\t}\n', COMPLIANT_CADDYFILE.index('\trespond `', start)) + len('\t}\n')
        caddyfile = COMPLIANT_CADDYFILE[:start] + COMPLIANT_CADDYFILE[end:]

        # When
        violations = verify.check_caddyfile(caddyfile)

        # Then
        self.assertTrue(any(v.rule == 'caddy-edge' and 'handle_errors' in v.detail for v in violations), violations)

    def test_givenOwn503Deviations_whenChecked_thenViolation(self):
        mutations = {
            'every status': ('handle_errors 503 {', 'handle_errors {'),
            '502 as well': ('handle_errors 503 {', 'handle_errors 502 503 {'),
            'no Retry-After': ('\t\t\tRetry-After "2"\n', ''),
            'other Retry-After': ('Retry-After "2"', 'Retry-After "5"'),
            'no Cache-Control': ('\t\t\tCache-Control "no-store"\n', ''),
            'plain JSON': ('Content-Type "application/problem+json"', 'Content-Type "application/json"'),
            'no HSTS': ('\t\t\tStrict-Transport-Security "max-age=31536000; includeSubDomains"\n\t\t\tX-Content-Type-Options',
                        '\t\t\tX-Content-Type-Options'),
            'Server banner kept': ('\t\t\t-Server\n\t\t\tReferrer-Policy', '\t\t\tReferrer-Policy'),
            'other detail': ('"detail":"Database is temporarily unavailable"}` 503', '"detail":"Unavailable"}` 503'),
            'other status': ('"detail":"Database is temporarily unavailable"}` 503', '"detail":"Database is temporarily unavailable"}` 500'),
            'not JSON': ('respond `{"type"', 'respond `{type'),
        }
        for name, (old, new) in mutations.items():
            with self.subTest(mutation=name):
                # Given
                self.assertIn(old, COMPLIANT_CADDYFILE)
                caddyfile = COMPLIANT_CADDYFILE.replace(old, new, 1)

                # When
                violations = verify.check_caddyfile(caddyfile)

                # Then
                self.assertIn('caddy-edge', rules(violations), name)

    def test_givenSecondHandleErrorsBlock_whenChecked_thenViolation(self):
        # Given: a catch-all route besides the 503 one would answer 502 and 504 as well
        caddyfile = COMPLIANT_CADDYFILE.replace(
            OWN_503_BLOCK_START, '\thandle_errors {\n\t\trespond 500\n\t}\n' + OWN_503_BLOCK_START, 1)

        # When
        violations = verify.check_caddyfile(caddyfile)

        # Then
        self.assertTrue(any('handle_errors blocks' in v.detail for v in violations), violations)

    def test_givenGlobalLoggersWithoutTheErrorLogger_whenChecked_thenViolation(self):
        mutations = {
            'no error logger': ('\tlog edge-errors {\n\t\tinclude http.log.error\n\t\tlevel DEBUG\n', '\tlog edge-errors {\n'),
            'error logger at INFO': ('\t\tinclude http.log.error\n\t\tlevel DEBUG\n', '\t\tinclude http.log.error\n\t\tlevel INFO\n'),
            'default keeps the entries': ('\tlog {\n\t\texclude http.log.error\n', '\tlog {\n'),
        }
        for name, (old, new) in mutations.items():
            with self.subTest(mutation=name):
                # Given
                self.assertIn(old, COMPLIANT_CADDYFILE)
                caddyfile = COMPLIANT_CADDYFILE.replace(old, new, 1)

                # When
                violations = verify.check_caddyfile(caddyfile)

                # Then
                self.assertIn('caddy-edge', rules(violations), name)

    def test_givenErrorLoggerWithoutRedaction_whenChecked_thenViolation(self):
        # Given: the error logger, which writes the failed proxy requests, keeps the API key header
        start = COMPLIANT_CADDYFILE.index('\tlog edge-errors {\n')
        head, tail = COMPLIANT_CADDYFILE[:start], COMPLIANT_CADDYFILE[start:]
        caddyfile = head + tail.replace('\t\t\trequest>headers>X-Api-Key delete\n', '', 1)

        # When
        violations = verify.check_caddyfile(caddyfile)

        # Then
        self.assertTrue(any('X-Api-Key' in v.detail for v in violations), violations)

    # ==================== ADAPTED CONFIGURATION TESTS ====================

    def test_givenAdaptedRepositoryConfiguration_whenChecked_thenNoProblem(self):
        # Given / When
        problems = verify.adapted_own_503_problems(adapted(), 'api.example.com', DATABASE_PROBLEM, 2)

        # Then
        self.assertEqual([], problems)

    def test_givenAdaptedDeviations_whenChecked_thenProblem(self):
        def other_status(errors):
            errors['routes'][0]['handle'][0]['routes'][0]['match'][0]['expression'] = '{http.error.status_code} in [502, 503]'

        def other_host(errors):
            errors['routes'][0]['match'] = [{'host': ['app.example.com']}]

        def other_body(errors):
            [handler for handler in own_503_handlers(errors) if handler['handler'] == 'static_response'][0]['body'] = '{}'

        def no_retry_after(errors):
            for handler in own_503_handlers(errors):
                ((handler.get('response') or {}).get('set') or {}).pop('Retry-After', None)

        def server_kept(errors):
            for handler in own_503_handlers(errors):
                ((handler.get('response') or {}).get('delete') or []).clear()

        def server_set(errors):
            [handler for handler in own_503_handlers(errors) if handler['handler'] == 'headers'][-1]['response']['set']['Server'] = ['Caddy']

        for mutate in (other_status, other_host, other_body, no_retry_after, server_kept, server_set):
            with self.subTest(mutation=mutate.__name__):
                # Given
                errors = copy.deepcopy(ADAPTED_ERRORS)
                mutate(errors)

                # When
                problems = verify.adapted_own_503_problems(adapted(errors), 'api.example.com', DATABASE_PROBLEM, 2)

                # Then
                self.assertNotEqual([], problems)

    def test_givenAdaptedLoggersOrServersWrong_whenChecked_thenProblem(self):
        cases = {
            'no error logger': adapted(logs={'default': {'exclude': ['http.log.error']}}),
            'default not excluding': adapted(logs={'default': {}, 'edge-errors': {'level': 'DEBUG', 'include': ['http.log.error']}}),
            'no error routes': adapted(servers={'srv0': {'listen': [':443']}}),
            'second server with error routes': adapted(servers={
                'srv0': {'listen': [':443'], 'errors': copy.deepcopy(ADAPTED_ERRORS)},
                'srv1': {'listen': [':80'], 'errors': copy.deepcopy(ADAPTED_ERRORS)}}),
        }
        for name, config in cases.items():
            with self.subTest(case=name):
                # When
                problems = verify.adapted_own_503_problems(config, 'api.example.com', DATABASE_PROBLEM, 2)

                # Then
                self.assertNotEqual([], problems)

    # ==================== LIVE RESPONSE TESTS ====================

    def own_503_headers(self):
        return {'content-type': 'application/problem+json', 'cache-control': 'no-store', 'retry-after': '2',
                'referrer-policy': 'no-referrer', 'x-content-type-options': 'nosniff',
                'strict-transport-security': 'max-age=31536000; includeSubDomains'}

    def test_givenCaddysOwn503_whenCompared_thenNoProblem(self):
        # Given
        body = json.dumps(DATABASE_PROBLEM).encode()

        # When
        problems = verify.own_503_problems(503, self.own_503_headers(), body, DATABASE_PROBLEM, 2)

        # Then
        self.assertEqual([], problems)

    def test_givenOtherEdgeResponses_whenCompared_thenProblem(self):
        body = json.dumps(DATABASE_PROBLEM).encode()
        cases = {
            'body-less 503 of the old edge': (503, {'server': 'Caddy'}, b''),
            'dial failure 502': (502, {'server': 'Caddy'}, b''),
            'backend 503 with its request ID': (503, dict(self.own_503_headers(), **{'x-request-id': 'r1'}), body),
            'no Retry-After': (503, {k: v for k, v in self.own_503_headers().items() if k != 'retry-after'}, body),
            'Server banner': (503, dict(self.own_503_headers(), server='Caddy'), body),
            'other body': (503, self.own_503_headers(), b'{"status":503}'),
        }
        for name, (status, headers, response_body) in cases.items():
            with self.subTest(case=name):
                # When
                problems = verify.own_503_problems(status, headers, response_body, DATABASE_PROBLEM, 2)

                # Then
                self.assertNotEqual([], problems)

    def test_givenLiveAssertions_whenListed_thenOwn503CheckedBeforeTheLogScan(self):
        # Given / When
        names = list(verify.LIVE_ASSERTIONS)

        # Then
        self.assertLess(names.index('live-edge-own-503'), names.index('live-no-secrets-in-logs'))


OWN_ERRORS_BLOCK = ('\thandle_errors 413 502 504 {\n\t\theader {\n'
                    '\t\t\tStrict-Transport-Security "max-age=31536000; includeSubDomains"\n'
                    '\t\t\tX-Content-Type-Options "nosniff"\n\t\t\t-Server\n\t\t\t-Via\n\t\t}\n'
                    '\t\theader Referrer-Policy "no-referrer"\n\t}\n')


class EdgeOwnErrorsTest(unittest.TestCase):
    """Caddy's own 413, 502 and 504 of the API site (follow-up of R9.2-D2): a header-only error route gives
    them the edge headers (HSTS, nosniff, Referrer-Policy no-referrer, no Server) and keeps Caddy's status
    and empty body."""

    # ==================== SOURCE CHECK TESTS ====================

    def test_givenRepositoryApiSite_whenRead_thenOneHeaderOnlyRouteForTheOwnErrors(self):
        # Given
        caddyfiles, files = caddy_files()
        site = files['hookrelay-site.caddy']

        # When
        blocks = verify.handle_errors_blocks(site)

        # Then: the 503's route and the header-only route, nothing else
        self.assertEqual(sorted([['503'], ['413', '502', '504']]), sorted(arguments for arguments, _ in blocks))

    def test_givenRepositoryApiSiteWithAResponseInTheOwnErrorsRoute_whenChecked_thenViolation(self):
        # Given: the committed files, the own-errors route of the API site answering itself
        caddyfiles, files = caddy_files()
        route = 'handle_errors 413 502 504 {\n\timport edge-headers\n'
        self.assertEqual(1, files['hookrelay-site.caddy'].count(route))
        changed = dict(files, **{'hookrelay-site.caddy': files['hookrelay-site.caddy'].replace(route, route + '\trespond 500\n')})

        for name, text in caddyfiles.items():
            with self.subTest(caddyfile=name):
                # When
                accepted = verify.check_caddyfile(text, reader(files))
                refused = verify.check_caddyfile(text, reader(changed))

                # Then: the committed route passes the header-only rule, the changed one does not
                self.assertEqual([], accepted)
                self.assertTrue(any('header directives only' in v.detail for v in refused), refused)

    def test_givenApiSiteWithoutTheOwnErrorsRoute_whenChecked_thenViolation(self):
        # Given: the site before this change, Caddy's own 413, 502 and 504 without edge headers
        self.assertIn(OWN_ERRORS_BLOCK, COMPLIANT_CADDYFILE)
        caddyfile = COMPLIANT_CADDYFILE.replace(OWN_ERRORS_BLOCK, '', 1)

        # When
        violations = verify.check_caddyfile(caddyfile)

        # Then
        self.assertTrue(any(v.rule == 'caddy-edge' and 'handle_errors blocks' in v.detail for v in violations),
                        violations)

    def test_givenOwnErrorsRouteDeviations_whenChecked_thenViolation(self):
        mutations = {
            'without 504': ('handle_errors 413 502 504 {', 'handle_errors 413 502 {'),
            'every status': ('handle_errors 413 502 504 {', 'handle_errors {'),
            'a response of its own': ('\t\theader Referrer-Policy "no-referrer"\n\t}\n',
                                      '\t\theader Referrer-Policy "no-referrer"\n\t\trespond 500\n\t}\n'),
            'an error handler': ('\t\theader Referrer-Policy "no-referrer"\n\t}\n',
                                 '\t\theader Referrer-Policy "no-referrer"\n\t\terror "gone" 410\n\t}\n'),
            'no Referrer-Policy': ('\t\theader Referrer-Policy "no-referrer"\n\t}\n', '\t}\n'),
            'other Referrer-Policy': ('header Referrer-Policy "no-referrer"\n\t}\n', 'header Referrer-Policy "origin"\n\t}\n'),
            'no HSTS': ('\t\t\tStrict-Transport-Security "max-age=31536000; includeSubDomains"\n\t\t\tX-Content-Type-Options "nosniff"\n\t\t\t-Server\n\t\t\t-Via',
                        '\t\t\tX-Content-Type-Options "nosniff"\n\t\t\t-Server\n\t\t\t-Via'),
            'short HSTS': ('\t\t\tStrict-Transport-Security "max-age=31536000; includeSubDomains"\n\t\t\tX-Content-Type-Options "nosniff"\n\t\t\t-Server\n\t\t\t-Via',
                           '\t\t\tStrict-Transport-Security "max-age=600; includeSubDomains"\n\t\t\tX-Content-Type-Options "nosniff"\n\t\t\t-Server\n\t\t\t-Via'),
            'no nosniff': ('\t\t\tX-Content-Type-Options "nosniff"\n\t\t\t-Server\n\t\t\t-Via', '\t\t\t-Server\n\t\t\t-Via'),
            'Server banner kept': ('\t\t\t-Server\n\t\t\t-Via', '\t\t\t-Via'),
            'Server set again': ('\t\theader Referrer-Policy "no-referrer"\n', '\t\theader Referrer-Policy "no-referrer"\n\t\theader Server "Caddy"\n'),
        }
        for name, (old, new) in mutations.items():
            with self.subTest(mutation=name):
                # Given: the change applied to the own-errors route only
                self.assertIn(old, OWN_ERRORS_BLOCK)
                caddyfile = COMPLIANT_CADDYFILE.replace(OWN_ERRORS_BLOCK, OWN_ERRORS_BLOCK.replace(old, new, 1), 1)

                # When
                violations = verify.check_caddyfile(caddyfile)

                # Then
                self.assertIn('caddy-edge', rules(violations), name)

    # ==================== ADAPTED CONFIGURATION TESTS ====================

    def test_givenAdaptedRepositoryConfiguration_whenOwnErrorsChecked_thenNoProblem(self):
        # Given / When
        problems = verify.adapted_own_errors_problems(adapted(), 'api.example.com')

        # Then
        self.assertEqual([], problems)

    def test_givenAdaptedOwnErrorsDeviations_whenChecked_thenProblem(self):
        def other_statuses(errors):
            own_errors_route(errors)['match'][0]['expression'] = '{http.error.status_code} in [413, 502]'

        def own_response(errors):
            own_errors_handlers(errors).append({'handler': 'static_response', 'status_code': 500})

        def no_referrer_policy(errors):
            for handler in own_errors_handlers(errors):
                ((handler.get('response') or {}).get('set') or {}).pop('Referrer-Policy', None)

        def no_hsts(errors):
            for handler in own_errors_handlers(errors):
                ((handler.get('response') or {}).get('set') or {}).pop('Strict-Transport-Security', None)

        def server_kept(errors):
            for handler in own_errors_handlers(errors):
                ((handler.get('response') or {}).get('delete') or []).clear()

        def server_set(errors):
            own_errors_handlers(errors)[-1]['response']['set']['Server'] = ['Caddy']

        for mutate in (other_statuses, own_response, no_referrer_policy, no_hsts, server_kept, server_set):
            with self.subTest(mutation=mutate.__name__):
                # Given
                errors = copy.deepcopy(ADAPTED_ERRORS)
                mutate(errors)

                # When
                problems = verify.adapted_own_errors_problems(adapted(errors), 'api.example.com')

                # Then
                self.assertNotEqual([], problems)

    # ==================== LIVE RESPONSE TESTS ====================

    EDGE_HEADERS = {'strict-transport-security': 'max-age=31536000; includeSubDomains',
                    'x-content-type-options': 'nosniff', 'referrer-policy': 'no-referrer'}

    def test_givenCaddysOwn413WithTheEdgeHeaders_whenCompared_thenNoProblem(self):
        # Given / When
        problems = verify.own_error_problems(413, dict(self.EDGE_HEADERS, **{'content-length': '0'}), b'', 413)

        # Then
        self.assertEqual([], problems)

    def test_givenOtherEdgeResponses_whenComparedWithTheOwn413_thenProblem(self):
        cases = {
            'the old edge': (413, {'server': 'Caddy', 'content-length': '0'}, b''),
            'no HSTS': (413, {k: v for k, v in self.EDGE_HEADERS.items() if k != 'strict-transport-security'}, b''),
            'no Referrer-Policy': (413, {k: v for k, v in self.EDGE_HEADERS.items() if k != 'referrer-policy'}, b''),
            'Server banner': (413, dict(self.EDGE_HEADERS, server='Caddy'), b''),
            'the API\'s 413': (413, dict(self.EDGE_HEADERS, **{'x-request-id': 'r1'}), b'{"status":413}'),
            'a body': (413, self.EDGE_HEADERS, b'too large'),
            'not the cap': (401, self.EDGE_HEADERS, b''),
        }
        for name, (status, headers, body) in cases.items():
            with self.subTest(case=name):
                # When
                problems = verify.own_error_problems(status, headers, body, 413)

                # Then
                self.assertNotEqual([], problems)

    def test_givenLiveAssertions_whenListed_thenOwn413CheckedWithTheEdgeAndBeforeTheLogScan(self):
        # Given / When
        names = list(verify.LIVE_ASSERTIONS)

        # Then
        self.assertEqual(names.index('live-edge-hides-console') + 1, names.index('live-edge-own-413'))
        self.assertLess(names.index('live-edge-own-413'), names.index('live-no-secrets-in-logs'))


if __name__ == '__main__':
    unittest.main()



def compliant_private():
    """compose.prod.yml with compose.alert-private.yml (the staging host): no email network, no SMTP
    secret, no ping URL and no /fail URL."""
    config = compliant()
    del config['networks']['alert-egress']
    del config['secrets']['alertmanager-smtp-password']
    del config['secrets']['alertmanager-heartbeat-url']
    del config['secrets']['alertmanager-heartbeat-fail-url']
    alertmanager = config['services']['alertmanager']
    del alertmanager['secrets']
    alertmanager['networks'] = {'obs': {'ipv4_address': '172.33.0.20'}}
    return config


def without_rule(policy, rule):
    """policy with one line removed (it must exist exactly once)."""
    assert policy.count(rule) == 1, rule
    return policy.replace(rule + '\n', '')


class MonitoringPolicyTest(unittest.TestCase):
    """ADR-040: Prometheus, Alertmanager and Grafana in compose.prod.yml, their configuration, the alert
    receiver modes and their flows in the host policy. Every case starts from a compliant fixture and
    changes one thing (red first: the violation names the change)."""

    def setUp(self):
        self.render = verify.load_render_alertmanager()
        self.routing = verify.ALERTMANAGER_ROUTING.read_text(encoding='utf-8')
        self.env_example = verify.ENV_EXAMPLE.read_text(encoding='utf-8')
        self.parse_yaml = verify.load_yaml_subset()

    # ==================== COMPLIANT ====================

    def test_givenCompliantMonitoring_whenChecked_thenNoViolation(self):
        # Given
        config = compliant()

        # When
        violations = (verify.check_config(config) + verify.check_monitoring(config, RUNTIME_DIR)
                      + verify.check_memory_budget(config) + verify.check_monitoring_policy(COMPLIANT_POLICY)
                      + verify.check_alert_private(compliant_private()))

        # Then
        self.assertEqual([], violations)

    def test_givenRepositoryFiles_whenChecked_thenNoViolation(self):
        # Given: the checked-in Prometheus configuration, renderer, routing and host policy
        prometheus = self.parse_yaml(verify.PROMETHEUS_PROD_CONFIG.read_text(encoding='utf-8'))
        policy = (verify.DEPLOY / 'egress' / 'hookrelay-egress.nft').read_text(encoding='utf-8')

        # When
        violations = (verify.check_prometheus_config(prometheus)
                      + verify.check_alert_receivers(self.render, self.routing, self.env_example)
                      + verify.check_monitoring_policy(policy))

        # Then
        self.assertEqual([], violations)

    # ==================== SERVICES ====================

    def test_givenMonitoringServiceDeviation_whenChecked_thenViolationNamesIt(self):
        def service(config, name):
            return config['services'][name]

        def flags(config, name):
            return service(config, name)['command']

        def retention(config, size):
            command = flags(config, 'prometheus')
            command[command.index('--storage.tsdb.retention.size=2GB')] = f'--storage.tsdb.retention.size={size}'

        def without_data(config, name):
            service(config, name)['volumes'] = [volume for volume in service(config, name)['volumes']
                                                if volume.get('type') != 'volume']

        cases = {
            'Prometheus publishes 9090': (lambda c: service(c, 'prometheus').update(
                ports=[{'target': 9090, 'published': '9091', 'host_ip': '127.0.0.1'}]), 'prometheus sets ports'),
            'Grafana as root': (lambda c: service(c, 'grafana').update(user='0:0'), "grafana runs as '0:0'"),
            'Alertmanager without a CPU limit': (lambda c: service(c, 'alertmanager')['deploy']['resources']['limits'].pop('cpus'),
                                                 'alertmanager CPU limit is None'),
            'Grafana without a process limit': (lambda c: service(c, 'grafana')['deploy']['resources']['limits'].pop('pids'),
                                                'grafana has no process limit'),
            'Prometheus with the Docker socket': (lambda c: service(c, 'prometheus')['volumes'].append(
                _bind('/var/run/docker.sock', '/var/run/docker.sock')), 'prometheus mounts the Docker socket'),
            'writable provisioning': (lambda c: service(c, 'grafana')['volumes'][0].update(read_only=False),
                                      'grafana mounts /etc/grafana/provisioning writable'),
            'host path for the rules': (lambda c: service(c, 'prometheus')['volumes'][1].update(source='/srv/rules'),
                                        'prometheus mounts /srv/rules at /etc/prometheus/alerts'),
            'Alertmanager configuration outside the runtime directory': (
                lambda c: service(c, 'alertmanager')['volumes'][0].update(source='/tmp/alertmanager'),
                'alertmanager mounts /tmp/alertmanager at /etc/alertmanager/config'),
            '30 days of retention': (lambda c: flags(c, 'prometheus').__setitem__(2, '--storage.tsdb.retention.time=30d'),
                                     'prometheus retention time is \'30d\''),
            'no size cap': (lambda c: flags(c, 'prometheus').remove('--storage.tsdb.retention.size=2GB'),
                            'prometheus retention size is None'),
            # CodeRabbit review of PR #95, comment 4897865873: the documented 2 GB cap, not only a size
            '10 GB of blocks': (lambda c: retention(c, '10GB'), "prometheus retention size is '10GB'"),
            'just above 2 GiB': (lambda c: retention(c, '2049MB'), "prometheus retention size is '2049MB'"),
            'a size of zero': (lambda c: retention(c, '0GB'), "prometheus retention size is '0GB'"),
            # CodeRabbit review of PR #95, comment 4897865871: each service's named data volume is required
            'Prometheus without its data volume': (lambda c: without_data(c, 'prometheus'),
                                                   'prometheus does not mount its data volume prometheus_data at /prometheus'),
            'Alertmanager without its data volume': (lambda c: without_data(c, 'alertmanager'),
                                                     'alertmanager does not mount its data volume alertmanager_data at /alertmanager'),
            'Grafana without its data volume': (lambda c: without_data(c, 'grafana'),
                                                'grafana does not mount its data volume grafana_data at /var/lib/grafana'),
            'lifecycle API on': (lambda c: flags(c, 'prometheus').__setitem__(4, '--web.enable-lifecycle'),
                                 'prometheus enables --web.enable-lifecycle'),
            'admin API on': (lambda c: flags(c, 'prometheus').append('--web.enable-admin-api'),
                             'prometheus enables --web.enable-admin-api'),
            'no environment label': (lambda c: flags(c, 'prometheus').remove('--enable-feature=expand-external-labels'),
                                     'prometheus does not label alerts with HOOKRELAY_ENVIRONMENT'),
            'gossip on': (lambda c: flags(c, 'alertmanager').remove('--cluster.listen-address='),
                          'alertmanager does not disable gossip'),
            # decision 11 of ADR-040: the links of alerts and notifications open through the SSH tunnel
            'Prometheus without an external URL': (lambda c: flags(c, 'prometheus').remove('--web.external-url=http://localhost:9091'),
                                                   'prometheus --web.external-url is None'),
            'Prometheus external URL with a path': (
                lambda c: flags(c, 'prometheus').__setitem__(6, '--web.external-url=http://localhost:9091/prometheus'),
                "prometheus --web.external-url is 'http://localhost:9091/prometheus'"),
            'Alertmanager without an external URL': (
                lambda c: flags(c, 'alertmanager').remove('--web.external-url=http://localhost:9093'),
                'alertmanager --web.external-url is None'),
            'Alertmanager on another port than the tunnel': (
                lambda c: flags(c, 'alertmanager').__setitem__(4, '--web.external-url=http://localhost:9094'),
                "alertmanager --web.external-url is 'http://localhost:9094'"),
            'anonymous Grafana': (lambda c: service(c, 'grafana')['environment'].update(GF_AUTH_ANONYMOUS_ENABLED='true'),
                                  "grafana GF_AUTH_ANONYMOUS_ENABLED is 'true'"),
            'Grafana sign-up': (lambda c: service(c, 'grafana')['environment'].update(GF_USERS_ALLOW_SIGN_UP='true'),
                                "grafana GF_USERS_ALLOW_SIGN_UP is 'true'"),
            'Tempo loaded': (lambda c: service(c, 'grafana')['environment'].update(
                GF_PLUGINS_DISABLE_PLUGINS=','.join(sorted(verify.GRAFANA_DISABLED_PLUGINS - {'tempo'}))),
                'grafana disables the plugins'),
        }
        for label, (change, detail) in cases.items():
            with self.subTest(label):
                # Given
                config = compliant()
                change(config)

                # When
                violations = verify.check_monitoring(config, RUNTIME_DIR)

                # Then
                self.assertIn('monitoring-services', rules(violations), label)
                self.assertTrue(any(detail in violation.detail for violation in violations),
                                f'{label}: {[violation.detail for violation in violations]}')

    def test_givenRetentionSizeUpToTwoGibibytes_whenChecked_thenNoRetentionViolation(self):
        for size in ('2GB', '2048MB', '512MB', '1GB'):
            with self.subTest(size):
                # Given
                config = compliant()
                command = config['services']['prometheus']['command']
                command[command.index('--storage.tsdb.retention.size=2GB')] = f'--storage.tsdb.retention.size={size}'

                # When
                violations = verify.check_monitoring(config, RUNTIME_DIR)

                # Then
                self.assertEqual([], violations, size)

    def test_givenGrafanaPasswordAsVariable_whenChecked_thenSecretViolation(self):
        # Given: the value itself in the environment instead of the __FILE reference
        config = compliant()
        environment = config['services']['grafana']['environment']
        environment.pop('GF_SECURITY_ADMIN_PASSWORD__FILE')
        environment['GF_SECURITY_ADMIN_PASSWORD'] = 'x' * 32

        # When
        violations = verify.check_config(config) + verify.check_monitoring(config, RUNTIME_DIR)

        # Then
        self.assertIn('secret-in-environment', rules(violations))
        self.assertIn('monitoring-services', rules(violations))

    def test_givenMonitoringOnTheWrongNetworks_whenChecked_thenViolation(self):
        cases = {
            'Grafana on edge': lambda c: c['services']['grafana']['networks'].update(edge={'ipv4_address': '172.30.0.60'}),
            'Prometheus with a gateway': lambda c: c['services']['prometheus']['networks'].update(
                egress={'ipv4_address': '172.28.0.50'}),
            'obs not internal': lambda c: c['networks']['obs'].pop('internal'),
            'Alertmanager at another address': lambda c: c['services']['alertmanager']['networks']['obs'].update(
                ipv4_address='172.33.0.99'),
        }
        for label, change in cases.items():
            with self.subTest(label):
                # Given
                config = compliant()
                change(config)

                # When
                violations = verify.check_config(config)

                # Then
                self.assertTrue(rules(violations) & {'service-networks', 'internal-networks', 'static-addresses'}, label)

    def test_givenSmtpSecretMountedElsewhere_whenChecked_thenViolation(self):
        # Given: Grafana also mounts the relay password
        config = compliant()
        config['services']['grafana']['secrets'].append(
            {'source': 'alertmanager-smtp-password', 'target': '/run/secrets/alertmanager-smtp-password'})

        # When
        violations = verify.check_secrets(config)

        # Then
        self.assertIn("secret alertmanager-smtp-password is mounted into ['alertmanager', 'grafana'], "
                      'expected alertmanager only', [violation.detail for violation in violations])

    def test_givenFailSignalUrlMountedElsewhereOrNotAtAll_whenChecked_thenViolation(self):
        # Decision 47: the derived /fail URL holds the check's secret like the ping URL, in Alertmanager only
        def elsewhere(config):
            config['services']['grafana']['secrets'].append(
                {'source': 'alertmanager-heartbeat-fail-url', 'target': '/run/secrets/alertmanager-heartbeat-fail-url'})

        def missing(config):
            config['services']['alertmanager']['secrets'] = [
                item for item in config['services']['alertmanager']['secrets']
                if item['source'] != 'alertmanager-heartbeat-fail-url']

        def renamed(config):
            config['services']['alertmanager']['secrets'][-1]['target'] = '/run/secrets/heartbeat-fail'

        cases = {'Grafana mounts it too': (elsewhere, "secret alertmanager-heartbeat-fail-url is mounted into ['alertmanager', "
                                                      "'grafana'], expected alertmanager only"),
                 'Alertmanager does not mount it': (missing, 'secret alertmanager-heartbeat-fail-url is mounted into no service, expected alertmanager only'),
                 'another target': (renamed, 'alertmanager does not mount alertmanager-heartbeat-fail-url at '
                                             '/run/secrets/alertmanager-heartbeat-fail-url')}
        for label, (change, detail) in cases.items():
            with self.subTest(label):
                # Given
                config = compliant()
                change(config)

                # When
                violations = verify.check_secrets(config)

                # Then
                self.assertIn(detail, [violation.detail for violation in violations], label)

    # ==================== MEMORY BUDGET (AUTH_PLAN.md 5.10) ====================

    def test_givenRepositoryLimits_whenBudgeted_thenTheyFitTheHostWithTheReserve(self):
        # Given / When
        total = verify.memory_total_mib(compliant())

        # Then: the fixture carries compose.prod.yml's limits for the monitoring services
        self.assertLessEqual(total, verify.HOST_MEMORY_MIB - verify.HOST_RESERVE_MIB)
        self.assertEqual([], verify.check_memory_budget(compliant()))

    def test_givenLimitsAboveTheHostBudget_whenBudgeted_thenViolation(self):
        cases = {'Grafana at 2 GiB': ('grafana', str(2 * 1024 ** 3)), 'Prometheus without a limit': ('prometheus', None)}
        for label, (name, memory) in cases.items():
            with self.subTest(label):
                # Given
                config = compliant()
                limits = config['services'][name]['deploy']['resources']['limits']
                if memory is None:
                    limits.pop('memory')
                else:
                    limits['memory'] = memory

                # When
                violations = verify.check_memory_budget(config)

                # Then
                self.assertEqual({'memory-budget'}, rules(violations), label)

    def test_givenLimitsAtAndOneByteAboveTheBudget_whenBudgeted_thenOnlyTheExcessFails(self):
        # CodeRabbit review of PR #95, comment 4897865879: the sum in bytes, not floored to MiB first
        ceiling = (verify.HOST_MEMORY_MIB - verify.HOST_RESERVE_MIB) * 1024 * 1024
        for label, excess, expected in (('at the ceiling', 0, set()), ('one byte above', 1, {'memory-budget'})):
            with self.subTest(label):
                # Given: Grafana's limit takes up exactly what the other services leave, plus excess
                config = compliant()
                services = config['services']
                others = sum(verify.memory_limit(service) for name, service in services.items() if name != 'grafana')
                services['grafana']['deploy']['resources']['limits']['memory'] = str(ceiling - others + excess)

                # When
                violations = verify.check_memory_budget(config)

                # Then
                self.assertEqual(expected, rules(violations), label)

    # ==================== PROMETHEUS CONFIGURATION ====================

    def test_givenPrometheusConfigDeviation_whenChecked_thenViolation(self):
        def jobs(config):
            return {job['job_name']: job for job in config['scrape_configs']}

        cases = {
            'backend by service name': lambda c: jobs(c)['hookrelay-backend']['static_configs'][0].update(
                targets=['backend:9090']),
            'RabbitMQ management port': lambda c: jobs(c)['rabbitmq']['static_configs'][0].update(
                targets=['172.29.0.11:15672']),
            'an extra job': lambda c: c['scrape_configs'].append({'job_name': 'postgres', 'static_configs': [
                {'targets': ['172.29.0.10:5432']}]}),
            'remote write': lambda c: c.update(remote_write=[{'url': 'https://metrics.example.com/write'}]),
            'no environment label': lambda c: c['global'].pop('external_labels'),
            'another Alertmanager': lambda c: c['alerting']['alertmanagers'][0]['static_configs'][0].update(
                targets=['alertmanager:9093']),
            'instance by address': lambda c: jobs(c)['hookrelay-backend'].pop('relabel_configs'),
            # Decision 47: Alertmanager's own metrics, at the address it takes the alerts on.
            'no Alertmanager job': lambda c: c['scrape_configs'].remove(jobs(c)['alertmanager']),
            'Alertmanager by service name': lambda c: jobs(c)['alertmanager']['static_configs'][0].update(
                targets=['alertmanager:9093']),
            'Alertmanager instance by address': lambda c: jobs(c)['alertmanager'].pop('relabel_configs'),
            'Alertmanager over TLS settings': lambda c: jobs(c)['alertmanager'].update(scheme='https'),
        }
        for label, change in cases.items():
            with self.subTest(label):
                # Given
                config = self.parse_yaml(verify.PROMETHEUS_PROD_CONFIG.read_text(encoding='utf-8'))
                change(config)

                # When
                violations = verify.check_prometheus_config(config)

                # Then
                self.assertIn('monitoring-config', rules(violations), label)

    # ==================== ALERT RECEIVERS ====================

    def test_givenRendererThatAllowsPrivateOutsideStaging_whenChecked_thenViolation(self):
        # Given: a renderer whose staging rule is weakened
        with mock.patch.object(self.render, 'PRIVATE_ENVIRONMENTS', ('staging', 'beta', 'production')):
            # When
            violations = verify.check_alert_receivers(self.render, self.routing, self.env_example)

        # Then
        details = [violation.detail for violation in violations]
        self.assertIn('private on the beta host is rendered instead of refused', details)
        self.assertIn('private in production is rendered instead of refused', details)

    def test_givenRendererWithoutTlsOrWithAnInlinePassword_whenChecked_thenViolation(self):
        original = self.render.render
        cases = {
            'TLS not required': lambda text: text.replace('smtp_require_tls: true', 'smtp_require_tls: false'),
            'implicit TLS left to the port guess': lambda text: text.replace('  smtp_force_implicit_tls: true\n', ''),
            'STARTTLS mode not explicit': lambda text: text.replace('  smtp_force_implicit_tls: false\n', ''),
            'inline password': lambda text: text.replace(
                'smtp_auth_password_file: /run/secrets/alertmanager-smtp-password', 'smtp_auth_password: "x"'),
            'routing changed': lambda text: text.replace('repeat_interval: 4h', 'repeat_interval: 1h'),
            # ADR-040: the dead man's switch is a webhook whose URL is a file, one ping per notification.
            'heartbeat URL inline': lambda text: text.replace(
                'url_file: /run/secrets/alertmanager-heartbeat-url', 'url: https://hc-ping.example.test/x'),
            'heartbeat pinging resolved alerts': lambda text: text.replace(
                'send_resolved: false', 'send_resolved: true'),
            'heartbeat mailed': lambda text: text.replace(
                '  - name: heartbeat\n    webhook_configs:',
                '  - name: heartbeat\n    email_configs:\n      - to: "ops@hookrelay-check.net"\n    webhook_configs:'),
            'heartbeat with a custom payload': lambda text: text.replace(
                '        timeout: 10s\n', '        timeout: 10s\n        payload:\n          ping: hookrelay\n'),
            'heartbeat without max_alerts': lambda text: text.replace('        max_alerts: 1\n', ''),
            # Decision 47: the /fail signal is the same kind of webhook, on its own URL file.
            'no heartbeat-fail receiver': lambda text: text.replace(
                text[text.index('  - name: heartbeat-fail\n'):], ''),
            'heartbeat-fail on the ping URL (a success ping)': lambda text: text.replace(
                'url_file: /run/secrets/alertmanager-heartbeat-fail-url', 'url_file: /run/secrets/alertmanager-heartbeat-url'),
            'heartbeat-fail URL inline': lambda text: text.replace(
                'url_file: /run/secrets/alertmanager-heartbeat-fail-url', 'url: https://hc-ping.example.test/x/fail'),
            'heartbeat-fail mailed': lambda text: text.replace(
                '  - name: heartbeat-fail\n    webhook_configs:',
                '  - name: heartbeat-fail\n    email_configs:\n      - to: "ops@hookrelay-check.net"\n    webhook_configs:'),
            'heartbeat-fail signalling for a resolved alert': lambda text: text[:text.index('  - name: heartbeat-fail\n')]
                + text[text.index('  - name: heartbeat-fail\n'):].replace('send_resolved: false', 'send_resolved: true'),
        }
        for label, change in cases.items():
            with self.subTest(label):
                # Given
                with mock.patch.object(self.render, 'render', lambda routing, settings: change(original(routing, settings))):
                    # When
                    violations = verify.check_alert_receivers(self.render, self.routing, self.env_example)

                # Then
                self.assertIn('alert-receivers', rules(violations), label)

    def test_givenRendererThatBreaksOneRenderOnly_whenChecked_thenThatRenderIsNamed(self):
        # CodeRabbit review of PR #95, comment 4897865885: the production render must not hide beta's
        original = self.render.render

        def only(environment, port, change):
            def render(routing, settings):
                text = original(routing, settings)
                matches = (settings.get('HOOKRELAY_ENVIRONMENT') == environment
                           and settings.get('HOOKRELAY_ALERT_SMTP_PORT') == port)
                return change(text) if matches else text
            return render

        cases = {
            'beta on the wrong relay port': (only('beta', '587', lambda text: text.replace(':587"', ':2525"')),
                                             'the beta email (port 587) configuration lacks smtp_smarthost'),
            'beta without TLS': (only('beta', '587', lambda text: text.replace('smtp_require_tls: true', 'smtp_require_tls: false')),
                                 'the beta email (port 587) configuration lacks smtp_require_tls: true'),
            'beta on port 465 to another relay': (
                only('beta', '465', lambda text: text.replace('smtp.relay.hookrelay-check.net:465', 'smtp.other.invalid:465')),
                'the beta email (port 465) configuration lacks smtp_smarthost'),
            'beta on port 465 dialling 587': (only('beta', '465', lambda text: text.replace(':465"', ':587"')),
                                              'the beta email (port 465) configuration lacks smtp_smarthost'),
            'production without the heartbeat file': (
                only('production', '587', lambda text: text.replace('url_file: /run/secrets/alertmanager-heartbeat-url', '')),
                "the production email (port 587) configuration does not ping the dead man's switch"),
        }
        for label, (render, detail) in cases.items():
            with self.subTest(label):
                # Given
                with mock.patch.object(self.render, 'render', render):
                    # When
                    violations = verify.check_alert_receivers(self.render, self.routing, self.env_example)

                # Then
                details = [violation.detail for violation in violations]
                self.assertTrue(any(item.startswith(detail) for item in details), f'{label}: {details}')

    def test_givenRouteExpectations_whenRead_thenTheHeartbeatGoesToItsOwnReceiverNeverToTicketOrPage(self):
        # Given / When
        heartbeat = [receiver for labels, receiver in verify.ROUTE_EXPECTATIONS if 'HookRelayAlertingHeartbeat' in labels]

        # Then: ADR-040, amtool's route test fails the check when the heartbeat would be mailed
        self.assertEqual(['heartbeat'], heartbeat)

    def test_givenRouteExpectations_whenRead_thenTheEmailFailureGoesToTheFailSignalAsACriticalAlert(self):
        # Given / When
        failing = [(labels, receiver) for labels, receiver in verify.ROUTE_EXPECTATIONS if 'HookRelayAlertEmailFailing' in labels]

        # Then: decision 47, with its severity, so a page route ahead of it would make amtool answer page
        self.assertEqual([('severity=critical alertname=HookRelayAlertEmailFailing', 'heartbeat-fail')], failing)

    def test_givenRouteExpectations_whenRead_thenTheDispatchLagAlertsKeepTheirSeverityRoutes(self):
        # Given / When: game day R9.2-D5 changed the critical rule's expression, not its route
        lag = [(labels, receiver) for labels, receiver in verify.ROUTE_EXPECTATIONS if 'HookRelayDispatchLag' in labels]

        # Then
        self.assertEqual([('severity=critical alertname=HookRelayDispatchLagCritical', 'page'),
                          ('severity=warning alertname=HookRelayDispatchLagWarning', 'ticket')], lag)
        for labels, _ in lag:
            name, severity = labels.split()[1].split('=')[1], labels.split()[0].split('=')[1]
            self.assertEqual(severity, verify.rule_severities()[name])

    # ==================== LIVE INHIBITION PROBE (R9.2-D5) ====================

    @staticmethod
    def probe_output(**changes):
        """amtool's JSON as the probe prints it, every alert as INHIBITION_EXPECTATIONS wants it, then
        `changes` ({alertname: (state, receivers) or None to leave it out})."""
        alerts = []
        for name, (state, receiver) in verify.INHIBITION_EXPECTATIONS.items():
            changed = changes.get(name, (state, [receiver]))
            if changed is None:
                continue
            state, receivers = changed
            alerts.append({'labels': {'alertname': name, 'environment': 'check'},
                           'status': {'state': state, 'inhibitedBy': ['f1'] if state == 'suppressed' else []},
                           'receivers': [{'name': item} for item in receivers]})
        return json.dumps(alerts)

    def test_givenProbeMatchingExpectations_whenChecked_thenNoViolation(self):
        # Given / When
        violations = verify.inhibition_violations('private', 0, self.probe_output(), '')

        # Then: the broker alert silences its publish and fan-out symptoms and leaves dispatch lag paging
        self.assertEqual([], violations)
        self.assertEqual(('active', 'page'), verify.INHIBITION_EXPECTATIONS['HookRelayDispatchLagCritical'])
        self.assertEqual(('suppressed', 'ticket'), verify.INHIBITION_EXPECTATIONS['HookRelayOutboxBacklogAgeWarning'])
        self.assertEqual({name for name, _ in verify.INHIBITION_PROBE_ALERTS}, set(verify.INHIBITION_EXPECTATIONS))

    def test_givenProbeDeviation_whenChecked_thenViolationNamesTheAlert(self):
        cases = {
            'dispatch lag inhibited by the broker alert': (
                {'HookRelayDispatchLagCritical': ('suppressed', ['page'])}, 'HookRelayDispatchLagCritical'),
            'warning lag inhibited': ({'HookRelayDispatchLagWarning': ('suppressed', ['ticket'])},
                                      'HookRelayDispatchLagWarning'),
            'outbox symptom not inhibited': ({'HookRelayOutboxBacklogAgeWarning': ('active', ['ticket'])},
                                             'HookRelayOutboxBacklogAgeWarning'),
            'broker alert to ticket': ({'HookRelayBrokerDisconnected': ('active', ['ticket'])},
                                       'HookRelayBrokerDisconnected'),
            'heartbeat missing': ({'HookRelayAlertingHeartbeat': None}, 'HookRelayAlertingHeartbeat'),
        }
        for label, (changes, name) in cases.items():
            with self.subTest(label):
                # When
                details = [violation.detail for violation in
                           verify.inhibition_violations('email', 0, self.probe_output(**changes), '')]

                # Then
                self.assertEqual(1, len(details), details)
                self.assertTrue(details[0].startswith(f'email: inhibition probe {name} is '), details)

    def test_givenProbeThatFailedOrPrintedNoList_whenChecked_thenOneViolation(self):
        for label, (code, stdout, stderr) in {'exit 3': (3, '', 'alertmanager did not start'),
                                               'not JSON': (0, 'SUCCESS', ''),
                                               'no labels': (0, '[{}]', '')}.items():
            with self.subTest(label):
                # When
                violations = verify.inhibition_violations('private', code, stdout, stderr)

                # Then
                self.assertEqual(1, len(violations))
                self.assertTrue(violations[0].detail.startswith('private: inhibition probe '), violations[0].detail)

    # ==================== ROUTING AND INHIBITION (decision 47) ====================

    def routing_config(self):
        return self.parse_yaml(self.routing)

    def test_givenRepositoryRouting_whenChecked_thenTheEmailFailureSignalsAndMutesOnlyTheHeartbeat(self):
        # When
        violations = verify.check_alert_routing(self.routing_config(), verify.rule_severities())

        # Then
        self.assertEqual([], violations)
        self.assertEqual('critical', verify.rule_severities()['HookRelayAlertEmailFailing'])

    def test_givenRoutingDeviation_whenChecked_thenViolation(self):
        def routes(config):
            return config['route']['routes']

        def failing_route(config):
            return next(route for route in routes(config) if route.get('receiver') == 'heartbeat-fail')

        def rule(config, source):
            return next(item for item in config['inhibit_rules'] if item['source_matchers'] == [f'alertname="{source}"'])

        def move_after_page(config):
            route = failing_route(config)
            routes(config).remove(route)
            routes(config).append(route)

        cases = {
            'routed to page': lambda c: failing_route(c).update(receiver='page'),
            'after the critical route (mailed)': move_after_page,
            'continuing to the severity routes': lambda c: failing_route(c).update({'continue': True}),
            'another alert to heartbeat-fail': lambda c: routes(c)[-1].update(receiver='heartbeat-fail'),
            'no inhibition of the heartbeat': lambda c: c['inhibit_rules'].remove(rule(c, 'HookRelayAlertEmailFailing')),
            'muting every HookRelay alert': lambda c: rule(c, 'HookRelayAlertEmailFailing').update(
                target_matchers=['alertname=~"HookRelay.+"']),
            'muting by environment as well': lambda c: rule(c, 'HookRelayAlertEmailFailing').update(equal=['environment']),
            'the backend outage muting the heartbeat': lambda c: rule(c, 'HookRelayTargetDown').update(
                target_matchers=['alertname=~"HookRelay.+"', 'alertname!~"HookRelayTargetDown|HookRelayHostLocked"']),
            'the locked host muting the email failure': lambda c: rule(c, 'HookRelayHostLocked').update(
                target_matchers=['alertname=~"HookRelay.+"', 'alertname!~"HookRelayHostLocked|HookRelayAlertingHeartbeat"']),
        }
        for label, change in cases.items():
            with self.subTest(label):
                # Given
                config = self.routing_config()
                change(config)

                # When
                violations = verify.check_alert_routing(config, verify.rule_severities())

                # Then
                self.assertIn('alert-receivers', rules(violations), label)

    def test_givenAlertmanagerMatchers_whenEvaluated_thenAnchoredLikeAlertmanager(self):
        labels = {'alertname': 'HookRelayAlertingHeartbeat', 'severity': 'info'}
        cases = {('alertname="HookRelayAlertingHeartbeat"',): True, ('alertname=~"HookRelay.+"',): True,
                 ('alertname=~"Heartbeat"',): False, ('alertname!~"HookRelayAlertingHeartbeat|x"',): False,
                 ('severity!="info"',): False, ('alertname=~"HookRelay.+"', 'severity="critical"'): False, (): True}
        for matchers, expected in cases.items():
            with self.subTest(matchers):
                # When / Then
                self.assertEqual(expected, verify.matchers_match(list(matchers), labels))

    def test_givenPrivateOverlayDeviation_whenChecked_thenViolation(self):
        cases = {
            'SMTP secret still mounted': lambda c: c['services']['alertmanager'].update(
                secrets=[{'source': 'alertmanager-smtp-password', 'target': '/run/secrets/alertmanager-smtp-password'}]),
            'ping URL secret still mounted': lambda c: c['services']['alertmanager'].update(
                secrets=[{'source': 'alertmanager-heartbeat-url', 'target': '/run/secrets/alertmanager-heartbeat-url'}]),
            'failure signal URL still mounted': lambda c: c['services']['alertmanager'].update(
                secrets=[{'source': 'alertmanager-heartbeat-fail-url',
                          'target': '/run/secrets/alertmanager-heartbeat-fail-url'}]),
            'email network still joined': lambda c: c['services']['alertmanager']['networks'].update(
                {'alert-egress': {'ipv4_address': '172.34.0.20', 'gw_priority': 1}}),
        }
        for label, change in cases.items():
            with self.subTest(label):
                # Given
                config = compliant_private()
                change(config)

                # When
                violations = verify.check_alert_private(config)

                # Then
                self.assertIn('alert-receivers', rules(violations), label)

    # ==================== HOST POLICY ====================

    def test_givenMonitoringPolicyWeakened_whenChecked_thenViolation(self):
        prometheus_edge = '\t\tip saddr 172.30.0.50 ip daddr 172.30.0.20 tcp dport 9090 accept'
        cases = {
            'Prometheus to the API port': COMPLIANT_POLICY.replace(prometheus_edge,
                                                                   prometheus_edge.replace('dport 9090', 'dport { 8080, 9090 }')),
            'Prometheus to AMQP': COMPLIANT_POLICY.replace(
                '\t\tip saddr 172.29.0.50 ip daddr 172.29.0.11 tcp dport 15692 accept',
                '\t\tip saddr 172.29.0.50 ip daddr 172.29.0.11 tcp dport { 5672, 15692 } accept'),
            'no Prometheus scrape of the backend': without_rule(COMPLIANT_POLICY, prometheus_edge),
            'Alertmanager may open Prometheus': COMPLIANT_POLICY.replace(
                '\t\tcounter name "obs_denied" drop',
                '\t\tip saddr 172.33.0.20 ip daddr 172.33.0.10 tcp dport 9090 accept\n\t\tcounter name "obs_denied" drop'),
            'obs not filtered': without_rule(COMPLIANT_POLICY, '\t\tiifname "hr-obs" jump from_obs'),
            'general SMTP': COMPLIANT_POLICY.replace('\t\tjump alert_smtp_targets',
                                                     '\t\tjump alert_smtp_targets\n\t\ttcp dport 587 accept'),
            'general HTTPS': COMPLIANT_POLICY.replace('\t\tjump alert_heartbeat_targets',
                                                      '\t\tjump alert_heartbeat_targets\n\t\ttcp dport 443 accept'),
            'heartbeat set filled in the file': COMPLIANT_POLICY.replace(
                '\tchain alert_heartbeat_targets {\n\t}',
                '\tchain alert_heartbeat_targets {\n\t\ttcp dport 443 accept\n\t}'),
            'no jump to the heartbeat targets': without_rule(COMPLIANT_POLICY, '\t\tjump alert_heartbeat_targets'),
            'special-purpose addresses after the heartbeat targets': COMPLIANT_POLICY.replace(
                '\t\tip daddr @platform_v4 counter name "alert_egress_denied" drop\n', '').replace(
                '\t\tjump alert_heartbeat_targets\n',
                '\t\tjump alert_heartbeat_targets\n\t\tip daddr @platform_v4 counter name "alert_egress_denied" drop\n'),
            'relay set filled in the file': COMPLIANT_POLICY.replace(
                '\tchain alert_smtp_targets {\n\t}',
                '\tchain alert_smtp_targets {\n\t\tip daddr 0.0.0.0/0 tcp dport 587 accept\n\t}'),
            'special-purpose addresses after the relay': COMPLIANT_POLICY.replace(
                '\t\tip daddr @bogons_v4 counter name "alert_egress_denied" drop\n', '').replace(
                '\t\tjump alert_smtp_targets\n',
                '\t\tjump alert_smtp_targets\n\t\tip daddr @bogons_v4 counter name "alert_egress_denied" drop\n'),
            'inbound into alert-egress': without_rule(
                COMPLIANT_POLICY, '\t\toifname "hr-alert-egress" ct state new counter name "alert_egress_denied" drop'),
            'inbound into obs': without_rule(
                COMPLIANT_POLICY, '\t\toifname "hr-obs" iifname != "hr-obs" ct state new counter name "obs_denied" drop'),
            # with br_netfilter Prometheus's alerts and Grafana's queries pass forward on hr-obs itself
            'obs drop without its own bridge exempt': COMPLIANT_POLICY.replace(
                'oifname "hr-obs" iifname != "hr-obs" ct state new', 'oifname "hr-obs" ct state new'),
            'Grafana on data': COMPLIANT_POLICY.replace(
                '\t\tip saddr 172.29.0.50 ip daddr 172.29.0.11 tcp dport 15692 accept',
                '\t\tip saddr 172.29.0.50 ip daddr 172.29.0.11 tcp dport 15692 accept\n'
                '\t\tip saddr 172.33.0.30 ip daddr 172.29.0.10 tcp dport 5432 accept'),
        }
        for label, policy in cases.items():
            with self.subTest(label):
                # Given
                self.assertNotEqual(COMPLIANT_POLICY, policy, label)

                # When
                violations = verify.check_monitoring_policy(policy)

                # Then
                self.assertIn('egress-policy', rules(violations), label)

    def test_givenAlertSmtpSetBeforeOrAfterAPopulatedSet_whenChecked_thenOnlyItsOwnElementsCount(self):
        # CodeRabbit review of PR #95, comment 4897865887: the set's own block, in either order
        smtp = '\tset alert_smtp_v4 {\n\t\ttype ipv4_addr\n\t\tflags interval\n\t}\n'
        filled = smtp.replace('\t\tflags interval\n', '\t\tflags interval\n\t\telements = { 192.0.2.25 }\n')
        before_platform = COMPLIANT_POLICY.replace(smtp, '').replace('\tset platform_v4 {', smtp + '\tset platform_v4 {')
        cases = {
            'empty, after the populated sets': (COMPLIANT_POLICY, False),
            'empty, before platform_v4': (before_platform, False),
            'filled, after the populated sets': (COMPLIANT_POLICY.replace(smtp, filled), True),
            'filled, before platform_v4': (before_platform.replace(smtp, filled), True),
        }
        for label, (policy, flagged) in cases.items():
            with self.subTest(label):
                # Given
                self.assertIn('set alert_smtp_v4', policy, label)

                # When
                details = [violation.detail for violation in verify.check_monitoring_policy(policy)]

                # Then
                self.assertEqual(flagged, any('set alert_smtp_v4' in detail for detail in details), f'{label}: {details}')
                self.assertEqual({'192.0.2.25'} if flagged else set(), verify.nft_set(policy, 'alert_smtp_v4'), label)

    # ==================== NATIVE VALIDATION ====================

    def test_givenMissingMonitoringImage_whenValidated_thenOnlyThePresentImagesToolRuns(self):
        # CodeRabbit review of PR #95, comment 4897865891: a missing service is check_monitoring's
        # violation, not a traceback
        cases = {
            'neither': (None, None, set()),
            'Prometheus only': ('prom/prometheus:pinned', None, {'promtool'}),
            # amtool, and sh for the live inhibition probe (Alertmanager and amtool in one container)
            'Alertmanager only': (None, 'prom/alertmanager:pinned', {'amtool', 'sh'}),
            'both': ('prom/prometheus:pinned', 'prom/alertmanager:pinned', {'promtool', 'amtool', 'sh'}),
        }
        for label, (prometheus, alertmanager, tools) in cases.items():
            with self.subTest(label):
                # Given
                calls = []

                def run(command, **kwargs):
                    calls.append(command)
                    return subprocess.CompletedProcess(command, 0, 'SUCCESS', '')

                # When
                with mock.patch.object(verify.subprocess, 'run', run):
                    verify.monitoring_validate(prometheus, alertmanager, self.render)

                # Then
                self.assertEqual(tools, {command[command.index('--entrypoint') + 1] for command in calls}, label)
                self.assertNotIn(None, [part for command in calls for part in command], label)

    # ==================== LIVE ALERT ROUTING ====================

    @staticmethod
    def notify_failed_line(time, receiver='page', integration='email[0]', alertname='HookRelayTargetDown',
                           message='Notify attempt failed, will retry later'):
        # The format of the pinned Alertmanager v0.35.1 (an unresolvable relay, run offline)
        return (f'time={time} level=WARN source=retry_stage.go:174 msg="{message}" component=dispatcher '
                f'receiver={receiver} integration={integration} '
                f'aggrGroup="{{}}/{{severity=\\"critical\\"}}:{{alertname=\\"{alertname}\\"}}" attempts=1 reason=other '
                'err="establish connection to server: dial tcp: lookup smtp.hookrelay-smoke.home.arpa: no such host"')

    def test_givenAlertmanagerLog_whenFailedPageDeliveriesRead_thenOnlyThisAlertsEmailAttemptsCount(self):
        # Given
        helpers = verify.load_compose_helpers()
        since = helpers.parse_instant('2026-12-12T20:18:00.123456789Z')
        line = self.notify_failed_line
        matching = line('2026-12-12T20:18:31.134Z')
        log = '\n'.join([
            line('2026-12-12T20:10:01.000Z'),
            line('2026-12-12T20:18:31.200Z', receiver='heartbeat', integration='webhook[0]', alertname='HookRelayAlertingHeartbeat'),
            line('2026-12-12T20:18:31.300Z', receiver='ticket'),
            line('2026-12-12T20:18:31.400Z', alertname='HookRelayOutboxBacklog'),
            line('2026-12-12T20:18:31.500Z', message='Notify success'),
            'not a log line',
            matching,
        ])

        # When
        found = verify.failed_page_deliveries(log, since, helpers.parse_instant)

        # Then: only the page email of this alert, logged after it started
        self.assertEqual([matching], found)

    def test_givenRoutedAlert_whenNoFailedEmailIsLogged_thenRoutingCheckFails(self):
        # CodeRabbit review of PR #95, comment 4897865894: the log scan must follow a failed delivery
        helpers = verify.load_compose_helpers()
        started = '2026-12-12T20:18:00.5Z'
        alerts = [
            {'labels': {'alertname': 'HookRelayTargetDown', 'environment': 'smoke', 'severity': 'critical'},
             'status': {'state': 'active'}, 'receivers': [{'name': 'page'}], 'startsAt': started,
             'generatorURL': verify.PROMETHEUS_EXTERNAL_URL + '/graph?g0.expr=up'},
            {'labels': {'alertname': 'HookRelayAlertingHeartbeat', 'environment': 'smoke', 'severity': 'none'},
             'status': {'state': 'active'}, 'receivers': [{'name': 'heartbeat'}], 'startsAt': started,
             'generatorURL': verify.PROMETHEUS_EXTERNAL_URL + '/graph?g0.expr=vector%281%29'},
        ]
        prometheus = {'data': {'alerts': [{'labels': {'alertname': 'HookRelayTargetDown'}, 'state': 'firing'}]}}

        def monitoring_json(live, helpers_, service, url, password=''):
            return alerts if service == 'alertmanager' else prometheus

        class FakeHelpers:
            parse_instant = staticmethod(helpers.parse_instant)

            @staticmethod
            def call_timeout(remaining):
                return 1.0

            @staticmethod
            def poll_until(probe, timeout, interval=5):
                return probe(timeout)

        class FakeLive:
            def __init__(self, log):
                self.log = log

            def compose(self, *arguments, check=True, timeout=None):
                return type('ComposeResult', (), {'stdout': self.log})()

        class FakeReport:
            def __init__(self):
                self.recorded = []

            def check(self, name, condition, detail):
                self.recorded.append((name, condition, detail))

        cases = {
            'a failed email after the alert started': (self.notify_failed_line('2026-12-12T20:18:31.134Z'), True),
            'no attempt logged yet (group_wait)': ('', False),
            'only an attempt of an earlier outage': (self.notify_failed_line('2026-12-12T20:01:31.134Z'), False),
        }
        for label, (log, passed) in cases.items():
            with self.subTest(label):
                # Given
                report = FakeReport()

                # When
                with mock.patch.object(verify, 'monitoring_json', monitoring_json):
                    verify.alert_routing_check(FakeLive(log), FakeHelpers(), report)

                # Then
                self.assertEqual([('live-alert-routed', passed)], [(name, condition) for name, condition, _ in report.recorded],
                                 f'{label}: {report.recorded}')

    # ==================== LIVE EMAIL FAILURE SIGNAL (decision 47) ====================

    @staticmethod
    def signal_failed_line(time, receiver='heartbeat-fail', alertname='HookRelayAlertEmailFailing'):
        # The webhook failure of the pinned Alertmanager v0.35.1 (the URL is redacted; the host never resolves)
        return (f'time={time} level=WARN source=retry_stage.go:174 msg="Notify attempt failed, will retry later" '
                f'component=dispatcher receiver={receiver} integration=webhook[0] '
                f'aggrGroup="{{}}/{{alertname=\\"{alertname}\\"}}:{{alertname=\\"{alertname}\\"}}" attempts=1 '
                'reason=other err="Post \\"<redacted>\\": dial tcp: lookup hc-ping.hookrelay-smoke.home.arpa: no such host"')

    def test_givenAlertmanagerLog_whenFailedSignalAttemptsRead_thenOnlyThisAlertsFailSignalCounts(self):
        # Given
        helpers = verify.load_compose_helpers()
        since = helpers.parse_instant('2026-12-13T08:00:00Z')
        matching = self.signal_failed_line('2026-12-13T08:00:11.000Z')
        log = '\n'.join([
            self.signal_failed_line('2026-12-13T07:59:00.000Z'),
            self.signal_failed_line('2026-12-13T08:00:12.000Z', receiver='heartbeat', alertname='HookRelayAlertingHeartbeat'),
            self.notify_failed_line('2026-12-13T08:00:13.000Z'),
            matching,
        ])

        # When
        found = verify.failed_signal_attempts(log, since, helpers.parse_instant)

        # Then
        self.assertEqual([matching], found)

    def email_failure_signal(self, alerts, log, original='receivers: []', posted=0):
        """email_failure_signal_check against fakes: alerts of /api/v2/alerts, Alertmanager's log, the
        reported configuration and amtool's exit status; returns the recorded checks."""
        helpers = verify.load_compose_helpers()
        values = {'alertmanager-heartbeat-url': 'https://hc-ping.example.test/' + 'a1b2c3d4' * 4}
        values['alertmanager-heartbeat-fail-url'] = values['alertmanager-heartbeat-url'] + '/fail'

        def monitoring_json(live, helpers_, service, url, password=''):
            return {'config': {'original': original}} if url.endswith('/api/v2/status') else alerts

        class FakeHelpers:
            parse_instant = staticmethod(helpers.parse_instant)

            @staticmethod
            def call_timeout(remaining):
                return 1.0

            @staticmethod
            def poll_until(probe, timeout, interval=5):
                return probe(timeout)

        class FakeLive:
            def __init__(self):
                self.calls = []

            def exec(self, service, *arguments, check=False, input=None, timeout=None):
                self.calls.append((service, arguments))
                return subprocess.CompletedProcess(arguments, posted, '', '')

            def compose(self, *arguments, check=True, timeout=None):
                return type('ComposeResult', (), {'stdout': log})()

        class FakeReport:
            def __init__(self):
                self.recorded = []

            def check(self, name, condition, detail):
                self.recorded.append((name, condition, detail))

        live, report = FakeLive(), FakeReport()
        with mock.patch.object(verify, 'monitoring_json', monitoring_json):
            verify.email_failure_signal_check(live, FakeHelpers(), report, values)
        return live, report.recorded, values

    def test_givenPostedEmailFailure_whenItSignalsAndMutesOnlyTheHeartbeat_thenTheLiveCheckPasses(self):
        # Given: Alertmanager's answer after the post (fingerprints as v0.35.1 reports them)
        failing = {'labels': {'alertname': 'HookRelayAlertEmailFailing', 'severity': 'critical'}, 'fingerprint': 'f1',
                   'status': {'state': 'active', 'inhibitedBy': []}, 'receivers': [{'name': 'heartbeat-fail'}]}
        heartbeat = {'labels': {'alertname': 'HookRelayAlertingHeartbeat', 'severity': 'info'}, 'fingerprint': 'h1',
                     'status': {'state': 'suppressed', 'inhibitedBy': ['f1']}, 'receivers': [{'name': 'heartbeat'}]}
        target_down = {'labels': {'alertname': 'HookRelayTargetDown', 'severity': 'critical'}, 'fingerprint': 't1',
                       'status': {'state': 'active', 'inhibitedBy': []}, 'receivers': [{'name': 'page'}]}
        silenced = {'labels': {'alertname': 'HookRelayDispatchLagWarning', 'severity': 'warning'}, 'fingerprint': 'd1',
                    'status': {'state': 'suppressed', 'inhibitedBy': ['t1']}, 'receivers': [{'name': 'ticket'}]}
        now = time.strftime('%Y-%m-%dT%H:%M:%S.000Z', time.gmtime(time.time() + 5))
        log = self.signal_failed_line(now)
        cases = {
            'as designed': ([failing, heartbeat, target_down, silenced], log, 0, True),
            'not posted': ([failing, heartbeat, target_down], log, 1, False),
            'the failure routed to page as well': ([dict(failing, receivers=[{'name': 'page'}, {'name': 'heartbeat-fail'}]),
                                                    heartbeat, target_down], log, 0, False),
            'the heartbeat still pinging': ([failing, dict(heartbeat, status={'state': 'active', 'inhibitedBy': []}),
                                             target_down], log, 0, False),
            'the backend outage muted as well': ([failing, heartbeat,
                                                  dict(target_down, status={'state': 'suppressed', 'inhibitedBy': ['f1']})],
                                                 log, 0, False),
            'no /fail attempt': ([failing, heartbeat, target_down], '', 0, False),
        }
        for label, (alerts, text, posted, passed) in cases.items():
            with self.subTest(label):
                # When
                live, recorded, values = self.email_failure_signal(alerts, text, posted=posted)

                # Then
                self.assertEqual([('live-email-failure-signal', passed)], [(name, condition) for name, condition, _ in recorded],
                                 f'{label}: {recorded}')
                self.assertEqual('amtool', live.calls[0][1][0])
                self.assertNotIn(values['alertmanager-heartbeat-url'], recorded[0][2])

    def test_givenPingUrlInTheReportedConfiguration_whenSignalChecked_thenTheLiveCheckFails(self):
        # Given: everything as designed, but the /fail URL inline (it holds the check's secret)
        failing = {'labels': {'alertname': 'HookRelayAlertEmailFailing'}, 'fingerprint': 'f1',
                   'status': {'state': 'active', 'inhibitedBy': []}, 'receivers': [{'name': 'heartbeat-fail'}]}
        heartbeat = {'labels': {'alertname': 'HookRelayAlertingHeartbeat'}, 'fingerprint': 'h1',
                     'status': {'state': 'suppressed', 'inhibitedBy': ['f1']}, 'receivers': [{'name': 'heartbeat'}]}
        target_down = {'labels': {'alertname': 'HookRelayTargetDown'}, 'fingerprint': 't1',
                       'status': {'state': 'active', 'inhibitedBy': []}, 'receivers': [{'name': 'page'}]}
        now = time.strftime('%Y-%m-%dT%H:%M:%S.000Z', time.gmtime(time.time() + 5))

        # When
        _, recorded, _ = self.email_failure_signal(
            [failing, heartbeat, target_down], self.signal_failed_line(now),
            original='url: https://hc-ping.example.test/' + 'a1b2c3d4' * 4 + '/fail')

        # Then
        self.assertEqual([('live-email-failure-signal', False)], [(name, condition) for name, condition, _ in recorded])
