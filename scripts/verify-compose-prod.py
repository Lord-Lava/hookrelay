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
                        PostgreSQL reads its passwords from mounted secret files; RabbitMQ mounts its
                        password file into conf.d (without it the broker would use its default password)
  backend-hardening     read-only root filesystem, every capability dropped and none added,
                        no-new-privileges, a /tmp tmpfs, a memory limit, stop_grace_period >= 30 s,
                        SPRING_PROFILES_ACTIVE=prod, the operator switches (fan-out, dispatcher,
                        console, transactional email) true or false, the console's issuer https://<auth host>/realms/hookrelay
                        and its JWKS URI on the internal Keycloak listener, no trust store override,
                        not privileged
  container-hardening   every service: read-only, no capability, no-new-privileges, a memory limit,
                        json-file logs with max-size and max-file, a restart policy, a non-root user
  image-digest          every image is <name>[:<tag>]@sha256:<digest>
  frontend-service      the dashboard (FRONTEND_PLAN step F.3, H.2): the image's non-root user, its
                        internal backend and Keycloak URLs and client id, the client secret as the
                        file /run/secrets/keycloak-dashboard-client-secret, a health check that is not
                        disabled, nothing depending on it (Caddy starts without it); its dashboard
                        origin equals the backend's HOOKRELAY_DASHBOARD_BASE_URL and https://<Caddy's
                        HOOKRELAY_DASHBOARD_HOST>, its issuer equals the backend's HOOKRELAY_OIDC_ISSUER
                        and Keycloak's KC_HOSTNAME/realms/hookrelay, its account URL is under the issuer
                        (its ports, networks, address and hardening are the general rules above)
  host-guards           every interpolation of HOOKRELAY_PUBLIC_HOST, HOOKRELAY_AUTH_HOST and
                        HOOKRELAY_DASHBOARD_HOST in compose.prod.yml is the required form ${NAME:?message}:
                        a missing host name stops Compose instead of yielding https:// or a default
  email-overlay         compose.prod.yml with deploy/compose.email.yml (HOOKRELAY_EMAIL_ENABLED=true,
                        docs/EMAIL_PLAN.md Section 12): every compose rule still holds; only the
                        backend mounts the file secret resend-api-key, at
                        /run/secrets/hookrelay.notification.email.resend.api-key (its configuration-tree
                        property); the sender address is interpolated with a stop guard and set; no
                        variable binds the API key (HOOKRELAY_NOTIFICATION_EMAIL_RESEND_APIKEY once
                        relaxed); compose.prod.yml alone declares no such secret, because a missing
                        secret file would stop the stack on a host with email disabled
  postgres-logging      PostgreSQL logs statements without bound parameter values
  postgres-settings     PostgreSQL gets the decided memory and checkpoint settings (POSTGRES_SETTINGS), a stop
                        grace period for its last checkpoint and a start period for crash recovery;
                        compose.smoke.yml starts it with the same command plus log_statement=all
  postgres-readiness    PostgreSQL's health check connects over TCP to 127.0.0.1:5432 (never the Unix
                        socket, on which the entrypoint's temporary initialisation server also
                        answers) and the backend starts only once that check passes (service_healthy)
  postgres-volume       PostgreSQL's data directory is the external volume that HOOKRELAY_PG_VOLUME of the
                        environment file names (Compose never creates or deletes it; restore-host.sh
                        switches the setting after a restore): hookrelay-prod_postgres_data with
                        deploy/.env.prod.example, and the file's value once it names another (resolved
                        again with a restore's name)
  backup-repository     PostgreSQL gets HOOKRELAY_PGBACKREST_REPO_PATH of the environment file: /hookrelay
                        with deploy/.env.prod.example (empty: the repository of every host deployed
                        before the setting), and the file's value once it sets one (resolved again
                        with /hookrelay-verify)
  caddy-edge            the effective Caddyfile (imports resolved) answers 404 for /actuator and
                        /actuator/*, and for the console API with the path_regexp matcher of step A.2
                        (a plain path matcher would let /v1;x/console/me through), sends HSTS (max-age >= 1 year), nosniff and no-referrer, removes
                        the Server banner, caps request bodies between the application's cap and
                        1 MiB (the configured 1MB is 1,000,000 bytes), sets the slow-client timeouts and header cap, disables the admin API,
                        has a global (default, error) logger that deletes the credential, cookie and
                        Referer headers and replaces or deletes every query value either site redacts,
                        proxies only to backend:8080 and strips client forwarded headers; Caddy's own
                        503 answers the API's database problem (R9.2-D2) and its own 413, 502 and
                        504 keep their status and empty body with the edge headers (a header-only error
                        route, follow-up of R9.2-D2); the smoke Caddyfile shares the same site snippet;
                        the caddy service's CPU limit is more than 0 and at most 0.5 CPU, the control that
                        confines a handshake CPU-exhaustion attack to the edge (CVE-2026-97044)
  caddy-dashboard-site  the dashboard site of F.3 (H.3): HSTS, nosniff and its own Referrer-Policy
                        same-origin (never no-referrer, so never hookrelay-site.caddy), no Server or Via,
                        a body cap of at most 1MB and of at most 1KiB for /invitations/stash*, only
                        frontend:3000 proxied with the /healthz health
                        check and the forwarded-header removal, and exactly one access log that deletes
                        the credential, cookie, Referer and Location headers and the callback's code,
                        state, session_state and iss query values; the snippet structure (edge-headers
                        and edge-proxy-headers, never edge-log) is rule caddy-structure
  egress-policy         deploy/egress/hookrelay-egress.nft matches the topology: the bogon set
                        holds every special-purpose IPv4 range, IPv6 is dropped from the egress
                        bridge, only TCP 443 leaves it, the data rules name the fixed addresses, and
                        every path into Caddy (forward and input chain) passes the edge admission
                        before 80/443 is accepted, which admits only the edge sources' IPv4 ranges; on
                        edge the dashboard (172.30.0.40) has exactly three flows: Caddy to its 3000, and
                        it to the backend's 8080 and Keycloak's 8080 (never 9090 or 9000); the restore
                        network's chain matches scripts/backup/restore-network.sh, and every bridge
                        outside the special-purpose ranges (kc-egress, obs, alert-egress, restore) has an
                        inbound drop that comes before every other bridge's chain
  staging-receiver      deploy/staging-receiver/compose.yml: hardened services, only its Caddy
                        publishes 80/443, the receiver runs --plain-http, no production network, and
                        its Caddy has a CPU cap of at most 0.5 CPU like the production edge
  deploy-scripts        every shell script under deploy/ is executable and parses (bash -n)
  secret-storage        ADR-025's tmpfs decision (step R8.4b): deploy/.env.prod.example puts
                        HOOKRELAY_SECRETS_DIR under /run/ (tmpfs), render-secrets.sh has no default
                        age identity, and no file under deploy/ names the R8.4 disk locations
                        /etc/hookrelay/secrets or /etc/hookrelay/age.key, except
                        bin/check-secret-storage.py, which refuses them. The files are those Git
                        would commit (git ls-files: tracked, or new and not ignored), never an
                        ignored local file such as a real deploy/.env.prod; outside a Git checkout
                        every file under deploy/. And the refusal is wired: bin/deploy.sh calls
                        check_secrets, whose check-secret-storage.py --path "$directory" (failing
                        the deployment) precedes the secret-file loop, and bin/unlock.sh runs it,
                        failing, on "$secrets_dir" before it creates anything and on
                        "$identity_dir" before it reads the identity (head -c)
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
  live-email-fake-provider    email is enabled (the console requires it, CFG-21) and the backend's Resend
                              adapter, unchanged, reaches scripts/fake-resend.py as api.resend.com on an
                              internal network of the run (a leaf of the run's ephemeral CA, trusted through
                              the JVM's trust-store properties); the fake is healthy and nothing was sent yet;
                              no request ever reaches the real provider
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
  live-edge-hides-console     with the console enabled, /v1/console/me, /v1;x/console/me,
                              /v1/console;x/me and /v1/%63onsole/me answer 404 at the edge, while the
                              backend's own listener answers the console's 401 Bearer challenge
  live-edge-own-413           a POST /v1/events announcing a body above the edge's 1MB cap (Content-Length
                              with Expect: 100-continue, no body sent) gets Caddy's own 413 with an empty
                              body, HSTS, nosniff, Referrer-Policy no-referrer and no Server, Via or
                              X-Request-Id (follow-up of R9.2-D2)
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
  live-postgres-settings      the running server's shared_buffers, checkpoint_timeout and max_wal_size are the
                              decided ones and come from its command line
  live-ingest-through-edge    an event posted through Caddy is accepted (202) and fanned out through
                              RabbitMQ; a spoofed X-Forwarded-Prefix does not reach the application
  live-broker-policies        rabbitmqctl import_definitions applies the two queue policies
  live-admin-console-tunnel   after configure-realm.sh, Keycloak's admin console on its own listener signs in
                              at KC_HOSTNAME_ADMIN (the SSH tunnel), realm master's issuer is under it, realm
                              hookrelay's is still the public one, and the edge answers 404 for realm master
  live-error-log-redaction    with Keycloak stopped, sign-in requests with synthetic credentials in the
                              query string and a Referer answer 502/503/504; Caddy's error entries of the
                              sign-in host (the global logger edge-errors, PR #53 review DEPLOY 1) carry none of them
  live-dashboard-edge         the dashboard host (FRONTEND_PLAN step F.3): /healthz through Caddy answers 200
                              with HSTS, nosniff, one Referrer-Policy same-origin, a nonce CSP with
                              frame-ancestors 'none' and no Server or Via; favicon.ico (not seen by the
                              proxy) gets Caddy's same-origin and HSTS; /auth/login redirects to the sign-in
                              host's authorization endpoint; a sign-out POST from https://evil.localhost is 403
  live-dashboard-stash-cap    a POST of 2 KB JSON to /invitations/stash is 413 from Caddy (F.4 review S1:
                              Next.js buffers a body for the proxy before the stash's handler can bound it);
                              a small malformed one reaches the handler (400)
  live-dashboard-log-redaction
                              a callback with synthetic code, state, session_state and iss values and the
                              login redirect's state and nonce: Caddy's access log records /auth/callback and
                              none of the values
  live-frontend-hardening     the frontend runs as 1000:1000 without capabilities on a read-only root (touch
                              /app/probe fails, /tmp is writable), healthy, with only its client secret under
                              /run/secrets, no secret variable, and the image's NODE_OPTIONS heap cap
  live-error-log-redaction    with the frontend and Keycloak stopped, a callback and a login action with
                              synthetic credentials in the query string (and a Referer on the dashboard host)
                              answer 502/503/504; Caddy's error log (the global logger edge-errors, PR #53
                              review DEPLOY 1) has entries of both hosts and none of the values
  live-email-one-mail         after every journey the fake provider holds exactly one message: the
                              security notice of a machine-API signing-secret rotation, to the smoke
                              organization's one verified owner (seeded by SQL) alone, without a secret
                              of the run; email_messages has that one row, SENT, and none waiting
                              (docs/EMAIL_PLAN.md E3, review L7)
  live-edge-own-503           with the backend stopped, once Caddy's health check finds no ready upstream,
                              POST /v1/events through Caddy answers Caddy's own 503 with the API's
                              database problem (members of DatabaseUnavailability.java), Retry-After,
                              Cache-Control no-store, HSTS, nosniff, Referrer-Policy no-referrer, no Server
                              banner and no X-Request-Id (defect R9.2-D2)
  live-no-secrets-in-logs     no generated secret or the API key appears in any container log
Each assertion prints [PASS]/[FAIL]; the first failure stops the run and the rest are listed as NOT
VERIFIED. Secret values are generated per run, kept in mode-0444 files of a 0700 temporary directory
and never printed. That directory is not tmpfs on macOS or on CI runners, which is acceptable here:
the smoke starts Compose itself and never runs deploy/bin/deploy.sh or unlock.sh, whose storage
check (deploy/bin/check-secret-storage.py, step R8.4b) is never disabled and is proven by
scripts/test_check_secret_storage.py and on a real kernel (docs/secrets.md, verification record).
"""
import argparse
import base64
import hashlib
import http.client
import ipaddress
import importlib.util
import json
import os
import posixpath
import re
import secrets
import shlex
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import time
import urllib.parse
import uuid
from collections import namedtuple
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEPLOY = ROOT / 'deploy'
COMPOSE_FILE = DEPLOY / 'compose.prod.yml'
SMOKE_FILE = DEPLOY / 'compose.smoke.yml'
SMTP_FILE = DEPLOY / 'compose.smtp.yml'
ALERT_PRIVATE_FILE = DEPLOY / 'compose.alert-private.yml'
PROMETHEUS_PROD_CONFIG = DEPLOY / 'observability' / 'prometheus' / 'prometheus.prod.yml'
ALERTMANAGER_ROUTING = DEPLOY / 'observability' / 'alertmanager.yml'
RENDER_ALERTMANAGER = DEPLOY / 'observability' / 'bin' / 'render-alertmanager.py'
EMAIL_FILE = DEPLOY / 'compose.email.yml'
ENV_EXAMPLE = DEPLOY / '.env.prod.example'
CADDYFILE = DEPLOY / 'caddy' / 'Caddyfile'
SMOKE_CADDYFILE = DEPLOY / 'caddy' / 'Caddyfile.smoke'
SITE_SNIPPET = 'hookrelay-site.caddy'
AUTH_SITE_FILE = 'keycloak-site.caddy'
DASHBOARD_SITE_FILE = 'dashboard-site.caddy'
SNIPPETS_FILE = 'snippets/edge-hardening.caddy'
API_SITE = '{$HOOKRELAY_PUBLIC_HOST}'
AUTH_SITE = '{$HOOKRELAY_AUTH_HOST}'
DASHBOARD_SITE = '{$HOOKRELAY_DASHBOARD_HOST}'
EDGE_SNIPPETS = ('edge-headers', 'edge-proxy-headers', 'edge-log')
# Every file the Caddyfiles import, bind-mounted read-only at the same path under /etc/caddy.
CADDY_FILES = ('Caddyfile', SITE_SNIPPET, AUTH_SITE_FILE, SNIPPETS_FILE, DASHBOARD_SITE_FILE)
# The pinned Caddy image of compose.prod.yml (the caddy-validate rule runs it).
CADDY_IMAGE_LINE = re.compile(r'^\s*image:\s*(caddy:[^\s@]+@sha256:[0-9a-f]{64})\s*$', re.MULTILINE)
KEYCLOAK_DB_SCRIPTS = (DEPLOY / 'postgres' / 'initdb' / '20-keycloak-database.sh',
                       DEPLOY / 'postgres' / 'bin' / 'ensure-keycloak-database.sh')
EGRESS_POLICY = DEPLOY / 'egress' / 'hookrelay-egress.nft'
# The network of repository restores and drills, outside Compose (scripts/backup/restore-network.sh).
RESTORE_NETWORK_HELPER = ROOT / 'scripts' / 'backup' / 'restore-network.sh'
EGRESS_LOADER = DEPLOY / 'egress' / 'load-egress-policy.sh'
RESTORE_NETWORK = {'network': 'hookrelay-restore', 'bridge': 'hr-restore', 'subnet': '172.35.0.0/24'}
KEYCLOAK_DOCKERFILE = DEPLOY / 'keycloak' / 'Dockerfile'
# The SMTP relay pinned by deploy/bin/deploy.sh and deploy/keycloak/bin/configure-realm.sh (AUTH_PLAN
# D-A23, Resend) and its implicit-TLS port, the only one chain from_kc_egress may accept (D-A25).
SMTP_RELAY_HOST = 'smtp.resend.com'
SMTP_RELAY_PORT = '465'
SMTP_PIN_SCRIPTS = (DEPLOY / 'bin' / 'deploy.sh', DEPLOY / 'keycloak' / 'bin' / 'configure-realm.sh')
STAGING_COMPOSE = DEPLOY / 'staging-receiver' / 'compose.yml'
STAGING_ENV_EXAMPLE = DEPLOY / 'staging-receiver' / '.env.example'

Violation = namedtuple('Violation', 'rule detail')

RULES = ('published-ports', 'internal-networks', 'static-addresses', 'service-networks',
         'secret-in-environment', 'secret-files', 'backend-hardening', 'container-hardening',
         'image-digest', 'postgres-logging', 'postgres-settings', 'postgres-readiness', 'postgres-volume', 'backup-repository', 'keycloak-service',
         'frontend-service', 'monitoring-services', 'monitoring-config', 'monitoring-validate', 'alert-receivers',
         'memory-budget', 'host-guards', 'smtp-overlay', 'email-overlay', 'caddy-edge', 'caddy-auth-site',
         'caddy-dashboard-site', 'caddy-structure', 'caddy-validate', 'egress-policy', 'keycloak-database',
         'render-secrets', 'staging-receiver', 'deploy-scripts', 'secret-storage')

# The topology the host policy keys on (deploy/compose.prod.yml header).
NETWORKS = {
    'ingress': {'internal': False, 'subnet': '172.27.0.0/24', 'bridge': 'hr-ingress'},
    'edge': {'internal': True, 'subnet': '172.30.0.0/24', 'bridge': 'hr-edge'},
    'data': {'internal': True, 'subnet': '172.29.0.0/24', 'bridge': 'hr-data'},
    'egress': {'internal': False, 'subnet': '172.28.0.0/24', 'bridge': 'hr-egress'},
    'backup': {'internal': False, 'subnet': '172.31.0.0/24', 'bridge': 'hr-backup'},
    # Monitoring (ADR-040): Prometheus, Alertmanager and Grafana among themselves, and Alertmanager's email.
    'obs': {'internal': True, 'subnet': '172.33.0.0/24', 'bridge': 'hr-obs'},
    'alert-egress': {'internal': False, 'subnet': '172.34.0.0/24', 'bridge': 'hr-alert-egress'},
}
ADDRESSES = {
    'caddy': {'ingress': '172.27.0.10', 'edge': '172.30.0.10'},
    'backend': {'edge': '172.30.0.20', 'data': '172.29.0.20', 'egress': '172.28.0.20'},
    'postgres': {'data': '172.29.0.10', 'backup': '172.31.0.10'},
    'rabbitmq': {'data': '172.29.0.11'},
    'keycloak': {'edge': '172.30.0.30', 'data': '172.29.0.12'},
    # The dashboard (FRONTEND_PLAN step F.3): edge only, so it has no route to data or the Internet.
    'frontend': {'edge': '172.30.0.40'},
    # Monitoring (ADR-040): Prometheus scrapes the backend on edge and RabbitMQ on data; Alertmanager's
    # only gateway network is alert-egress (email); Grafana is on obs only.
    'prometheus': {'edge': '172.30.0.50', 'data': '172.29.0.50', 'obs': '172.33.0.10'},
    'alertmanager': {'obs': '172.33.0.20', 'alert-egress': '172.34.0.20'},
    'grafana': {'obs': '172.33.0.30'},
}
# The staging host's compose.alert-private.yml: no email and no dead man's switch, so no alert-egress
# network, no SMTP secret and no ping URL.
PRIVATE_NETWORKS = {name: network for name, network in NETWORKS.items() if name != 'alert-egress'}
PRIVATE_ADDRESSES = dict(ADDRESSES, alertmanager={'obs': '172.33.0.20'})
# Keycloak's SMTP egress, added only by the overlay compose.smtp.yml (KEYCLOAK_SMTP_ENABLED=true).
# 172.31.0.0/24 is hr-backup, so kc-egress takes 172.32.0.0/24.
SMTP_NETWORKS = dict(NETWORKS, **{'kc-egress': {'internal': False, 'subnet': '172.32.0.0/24', 'bridge': 'hr-kc-egress'}})
SMTP_ADDRESSES = dict(ADDRESSES, keycloak=dict(ADDRESSES['keycloak'], **{'kc-egress': '172.32.0.30'}))
CADDY_PORTS = {(80, 'tcp'), (443, 'tcp'), (443, 'udp')}
IPV4_ANY = '0.0.0.0'
EDGE_PORTS = frozenset({'80', '443'})
KEYRING_SECRET = 'hookrelay.signing.decryption-keys'
BACKEND_SECRETS = ('hookrelay.signing.encryption-key', KEYRING_SECRET, 'spring.datasource.password',
                   'spring.rabbitmq.password', 'hookrelay.console.keycloak-admin.client-secret')
RENDER_SECRETS = DEPLOY / 'bin' / 'render-secrets.sh'
RENDER_REALM = DEPLOY / 'keycloak' / 'bin' / 'render-realm.py'
CONFIGURE_REALM = DEPLOY / 'keycloak' / 'bin' / 'configure-realm.sh'
ENSURE_KEYCLOAK_DATABASE = DEPLOY / 'postgres' / 'bin' / 'ensure-keycloak-database.sh'
FORBIDDEN_ENVIRONMENT = frozenset({
    'SIGNING_ENCRYPTION_KEY', 'SPRING_DATASOURCE_PASSWORD', 'SPRING_RABBITMQ_PASSWORD',
    'POSTGRES_PASSWORD', 'RABBITMQ_DEFAULT_PASS', 'RABBITMQ_DEFAULT_PASS_FILE',
    'HOOKRELAY_DEV_API_KEY', 'SPRING_APPLICATION_JSON',
    # Keycloak (step A.1): its database password is a line of the keycloak.conf file secret, and the
    # bootstrap administrator is created interactively (docs/runbooks/keycloak-operations.md).
    'KC_DB_PASSWORD', 'KC_BOOTSTRAP_ADMIN_PASSWORD', 'KC_BOOTSTRAP_ADMIN_USERNAME', 'KEYCLOAK_ADMIN',
    'KEYCLOAK_ADMIN_PASSWORD'})
# KC_SPI_*PASSWORD* (an SPI option carrying a password) is refused by SECRET_NAME below as well.
FORBIDDEN_ENVIRONMENT_PATTERN = re.compile(r'^(KC_SPI_.*PASSWORD|KC_BOOTSTRAP_ADMIN_)')
SECRET_NAME = re.compile(r'(PASS|SECRET|TOKEN|CREDENTIAL|(^|_)KEY($|_))')
# Variables whose name matches SECRET_NAME but whose value is not secret.
NOT_SECRET = frozenset({'SIGNING_KEY_VERSION',
                        # Grafana: do not download grafana.com's plugin-signing public key (a switch).
                        'GF_PLUGINS_PUBLIC_KEY_RETRIEVAL_DISABLED'})
# Relaxed binding of hookrelay.signing.* from the environment (HOOKRELAY_SIGNING_ENCRYPTIONKEY,
# HOOKRELAY_SIGNING_DECRYPTIONKEYS_<V>, HOOKRELAY_SIGNING_KEYVERSION, ...). Such a variable outranks
# the rendered configuration-tree file (SigningPropertiesBindingTest), so it would put the master key
# into docker inspect or silently replace a file or a placeholder. Matched after relaxed_name().
RELAXED_SIGNING = re.compile(r'^HOOKRELAY_SIGNING($|_)')
# The Resend API key of the backend is a file secret only (docs/EMAIL_PLAN.md Section 9.6): a variable
# that Spring's relaxed binding reads as hookrelay.notification.email.resend.api-key would put it into
# docker inspect and outrank the file. Matched after relaxed_name().
RELAXED_RESEND_KEY = re.compile(r'^HOOKRELAY_NOTIFICATION_EMAIL_RESEND_API_?KEY$')
EMAIL_SECRET = 'resend-api-key'
EMAIL_SECRET_TARGET = '/run/secrets/hookrelay.notification.email.resend.api-key'
OPERATOR_SWITCHES = ('FANOUT_ENABLED', 'DELIVERY_DISPATCHER_ENABLED', 'HOOKRELAY_CONSOLE_ENABLED',
                     'HOOKRELAY_EMAIL_ENABLED')
# The console API (step A.2 of docs/AUTH_PLAN.md, D): Caddy's block of the API site, which must match
# the unescaped, cleaned path (path_regexp), and the backend's token issuer and key source.
CONSOLE_PATH_REGEXP = '^/v1(;[^/]*)?/console(;[^/]*)?(/|$)'
CONSOLE_ISSUER = re.compile(r'^https://[a-z0-9]([a-z0-9.-]*[a-z0-9])?/realms/hookrelay$')
# The backend addresses Keycloak by an alias that exists on edge only (PR #48 review, comment 1): for
# a container on edge and data, Docker's embedded DNS answers the service name keycloak with
# Keycloak's data address 172.29.0.12, to which the host policy lets the backend open nothing, so
# JWKS and Admin API calls by service name would time out on the host. The alias has no dot, so the
# production guard's internal-host rule (CFG-14, CFG-16) accepts it.
KEYCLOAK_EDGE_ALIAS = 'keycloak-edge'
CONSOLE_JWKS_URI = f'http://{KEYCLOAK_EDGE_ALIAS}:8080/realms/hookrelay/protocol/openid-connect/certs'
# Keycloak's internal origin for the Admin REST API (step A.7, rule CFG-16; decision D-A18).
KEYCLOAK_ADMIN_BASE_URL = f'http://{KEYCLOAK_EDGE_ALIAS}:8080'
# The dashboard origin of the invitation accept links (step A.4 of docs/AUTH_PLAN.md, rule CFG-15):
# https:// and a host name only. docs/FRONTEND_PLAN.md F.3 adds the comparison with the frontend.
CONSOLE_DASHBOARD_BASE_URL = re.compile(r'^https://[a-z0-9]([a-z0-9.-]*[a-z0-9])?$')
# The sign-in site's block of the realm's client registration (PR #48 review, comment 24).
CLIENT_REGISTRATION_REGEXP = '(?i)^/realms/hookrelay/clients-registrations(;[^/]*)?(/|$)'
CONSOLE_EDGE_PATHS = ('/v1/console/me', '/v1;x/console/me', '/v1/console;x/me', '/v1/%63onsole/me')
CONSOLE_CHALLENGE = 'Bearer realm="hookrelay-console"'
# One-shot jobs of a master-key rotation (remediation step R8.4); false unless the runbook says so.
ROTATION_SWITCHES = ('SIGNING_REENCRYPT_ON_STARTUP', 'SIGNING_VERIFY_ON_STARTUP')
MIN_STOP_GRACE_SECONDS = 30
# Secret -> (the only service that mounts it, its target): Keycloak's password reaches PostgreSQL as
# a file of its own and Keycloak only inside keycloak.conf (step A.1, G.4).
SECRET_CONSUMERS = {'keycloak.conf': ('keycloak', '/run/secrets/keycloak.conf'),
                    'keycloak-db-password': ('postgres', '/run/secrets/keycloak-db-password'),
                    # Step A.7: only the backend holds the Keycloak admin client's secret.
                    'hookrelay.console.keycloak-admin.client-secret':
                        ('backend', '/run/secrets/hookrelay.console.keycloak-admin.client-secret'),
                    # Step R8.4b: RabbitMQ has no check of its own; without this file it would create
                    # its application user with the default password guest on a new volume. The file
                    # secret is its guard: Docker refuses to start it while the file is missing.
                    'rabbitmq-application-password.conf':
                        ('rabbitmq', '/etc/rabbitmq/conf.d/30-hookrelay-application-password.conf'),
                    # FRONTEND_PLAN step F.3: only the dashboard holds its Keycloak client's secret.
                    'keycloak-dashboard-client-secret':
                        ('frontend', '/run/secrets/keycloak-dashboard-client-secret'),
                    # Monitoring (ADR-040): Grafana's administrator password, the alert email's relay
                    # password, the dead man's switch's ping URL and its /fail URL (decision 47, derived
                    # by render-secrets.sh), each in its one service.
                    'grafana-admin-password': ('grafana', '/run/secrets/grafana-admin-password'),
                    'alertmanager-smtp-password': ('alertmanager', '/run/secrets/alertmanager-smtp-password'),
                    'alertmanager-heartbeat-url': ('alertmanager', '/run/secrets/alertmanager-heartbeat-url'),
                    'alertmanager-heartbeat-fail-url': ('alertmanager', '/run/secrets/alertmanager-heartbeat-fail-url')}
# Alertmanager's three secret files (ADR-040), all absent with the staging host's compose.alert-private.yml.
ALERTMANAGER_SECRETS = ('alertmanager-smtp-password', 'alertmanager-heartbeat-url', 'alertmanager-heartbeat-fail-url')
# The dashboard's settings of FRONTEND_PLAN section 8 that are the same on every host (step F.3, H.2):
# the internal origins of the backend and of Keycloak's edge alias (decision D-A18), the client and
# the secret file. Its origin, issuer and account URL derive from the host names and are compared
# with the backend's, Caddy's and Keycloak's settings instead.
FRONTEND_SECRET_FILE = '/run/secrets/keycloak-dashboard-client-secret'
FRONTEND_ENVIRONMENT = {'HOOKRELAY_BACKEND_INTERNAL_URL': 'http://backend:8080',
                        'HOOKRELAY_OIDC_INTERNAL_BASE_URL': f'http://{KEYCLOAK_EDGE_ALIAS}:8080',
                        'HOOKRELAY_OIDC_CLIENT_ID': 'hookrelay-dashboard',
                        'HOOKRELAY_OIDC_CLIENT_SECRET_FILE': FRONTEND_SECRET_FILE}
# The host names whose interpolations must stop Compose when unset (rule host-guards).
HOST_VARIABLES = ('HOOKRELAY_PUBLIC_HOST', 'HOOKRELAY_AUTH_HOST', 'HOOKRELAY_DASHBOARD_HOST')
KEYCLOAK_COMMAND = ['--config-file=/run/secrets/keycloak.conf', 'start', '--optimized', '--import-realm']
KEYCLOAK_TMPFS = ('/tmp', '/opt/keycloak/data/tmp', '/opt/keycloak/data/transaction-logs')
# The image has no directory at these paths, so after a stop and start Docker mounts them owned by root
# with mode 0755 unless the mount names Keycloak's user (seen on staging, 2026-12-28).
KEYCLOAK_OWNED_TMPFS = KEYCLOAK_TMPFS[1:]
KEYCLOAK_TMPFS_OWNER = {'uid=1000', 'mode=0700'}
KEYCLOAK_ENVIRONMENT = {'KC_DB_URL': 'jdbc:postgresql://postgres:5432/keycloak', 'KC_DB_USERNAME': 'keycloak',
                        'KC_HOSTNAME_ADMIN': 'http://localhost:8081', 'KC_HOSTNAME_STRICT': 'true',
                        'KC_HOSTNAME_BACKCHANNEL_DYNAMIC': 'true', 'KC_HTTP_ENABLED': 'true',
                        'KC_HTTP_PORT': '8080', 'KC_PROXY_HEADERS': 'xforwarded',
                        # Only Caddy's forwarded headers (PR #48 review, comment 11): every other edge
                        # peer (the backend, the frontend) could otherwise set the client address and,
                        # with backchannel-dynamic, the backchannel URLs.
                        'KC_PROXY_TRUSTED_ADDRESSES': f'{ADDRESSES["caddy"]["edge"]}/32',
                        'KC_LOG_CONSOLE_OUTPUT': 'json'}
KEYCLOAK_IMPORT = '/opt/keycloak/data/import'
# Keycloak's outbound TLS (its SMTP client; AUTH_PLAN Q-A03): no variable may change the trust store
# or host-name verification (https://www.keycloak.org/server/keycloak-truststore). tls-hostname-verifier
# ANY disables the SMTP client's host-name check (mail.smtp.ssl.checkserveridentity=false); a trust
# store option or javax.net.ssl property could bring back the eMudhra roots that
# deploy/keycloak/Dockerfile removes (CVE-2026-91403, deploy/keycloak/trivyignore.yaml).
KEYCLOAK_TRUST_ENVIRONMENT = re.compile(r'^(KC_TLS_HOSTNAME_VERIFIER|KC_TRUSTSTORE_.*|KC_SPI_TRUSTSTORE_.*)$')
KEYCLOAK_JAVA_OPTIONS = ('JAVA_OPTS', 'JAVA_OPTS_APPEND', 'JAVA_OPTS_KC_HEAP', 'JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS')
KEYCLOAK_JAVA_TRUST_OPTION = re.compile(r'javax\.net\.ssl\.|jdk\.security\.caDistrustPolicies|java\.security\.properties|truststore',
                                       re.IGNORECASE)
# Mounts that would add certificates (conf/truststores, which Keycloak reads by default) or replace
# the trust store or the JDK's security files (lib/security resolves to /etc/java/... on UBI 9).
KEYCLOAK_TRUST_PATHS = ('/opt/keycloak/conf', '/etc/pki', '/etc/java', '/usr/lib/jvm')
# The file vault of compose.smtp.yml (decision D-A22): KC_VAULT_DIR and the realm hookrelay's file of
# the key smtp-password, the secret keycloak-smtp-password; only the SMTP overlay sets either.
KEYCLOAK_VAULT_DIR = '/run/secrets/keycloak-vault'
SMTP_SECRET = 'keycloak-smtp-password'
KEYCLOAK_VAULT_FILE = f'{KEYCLOAK_VAULT_DIR}/hookrelay_smtp-password'
FINGERPRINT = re.compile(r'\b[0-9A-F]{64}\b')
PINNED_IMAGE = re.compile(r'^[a-z0-9][a-z0-9._/:-]*@sha256:[0-9a-f]{64}$')
APPLICATION_BODY_CAP = 270_336
# The API's database 503 (common/DatabaseUnavailability.java, components.responses.ServiceUnavailable):
# the edge answers its own 503 (no healthy upstream) with the same problem members and Retry-After
# (defect R9.2-D2, maintainer decision 2026-12-15); the constants are read from the Java source, so the edge
# cannot drift from the API.
DATABASE_UNAVAILABILITY = ROOT / 'backend' / 'src' / 'main' / 'java' / 'com' / 'hookrelay' / 'common' / 'DatabaseUnavailability.java'
OWN_503_HEADERS = {'Content-Type': 'application/problem+json', 'Cache-Control': 'no-store',
                   'Referrer-Policy': 'no-referrer', 'X-Content-Type-Options': 'nosniff'}
# Caddy logs every error of a server that has error routes at DEBUG (Caddy 2.11.9, checked against the
# pinned image: the API site's handle_errors moves the error entries of all three sites there), so the
# global options keep them visible through a logger of their own.
ERROR_LOGGER_NAMESPACE = 'http.log.error'
# Caddy's other own errors on the API site (follow-up of R9.2-D2): a header-only error route gives them the edge
# headers, which error routes start without, and keeps Caddy's status and empty body.
OWN_ERROR_STATUSES = ('413', '502', '504')
OWN_ERROR_HEADERS = {'Strict-Transport-Security': 'max-age=31536000; includeSubDomains',
                     'X-Content-Type-Options': 'nosniff', 'Referrer-Policy': 'no-referrer'}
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


def cpu_limit_problem(service, maximum):
    """Why the service's CPU limit (deploy.resources.limits.cpus) is not more than 0 and at most
    maximum CPUs, or None."""
    limits = ((service.get('deploy') or {}).get('resources') or {}).get('limits') or {}
    try:
        cpus = float(limits.get('cpus'))
    except (TypeError, ValueError):
        cpus = 0.0
    if 0 < cpus <= maximum:
        return None
    return f'CPU limit is {limits.get("cpus")!r}, expected more than 0 and at most {maximum:g}'


def configured_nano_cpus(service):
    """The service's configured CPU limit in nano-CPUs (docker inspect's HostConfig.NanoCpus), or None."""
    cpus = ((service.get('deploy') or {}).get('resources') or {}).get('limits', {}).get('cpus')
    return round(float(cpus) * 1e9) if cpus else None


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


def check_networks(config, expected_networks=None, addresses=None):
    expected_networks = NETWORKS if expected_networks is None else expected_networks
    addresses = ADDRESSES if addresses is None else addresses
    found = []
    networks = config.get('networks') or {}
    for name, expected in expected_networks.items():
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
    for name in sorted(set(networks) - set(expected_networks)):
        found.append(Violation('internal-networks', f'unexpected network {name}'))
    for service, attachments in addresses.items():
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
        if (upper in FORBIDDEN_ENVIRONMENT or FORBIDDEN_ENVIRONMENT_PATTERN.match(upper) or secret_like
                or RELAXED_SIGNING.match(relaxed_name(variable))
                or RELAXED_RESEND_KEY.match(relaxed_name(variable))):
            refused.append(variable)
    return refused


def check_secrets(config, consumers=None):
    consumers = SECRET_CONSUMERS if consumers is None else consumers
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
    for secret, (consumer, target) in consumers.items():
        users = sorted(name for name, service in config.get('services', {}).items()
                       if any(item.get('source') == secret for item in service.get('secrets') or []))
        if users != [consumer]:
            found.append(Violation('secret-files', f'secret {secret} is mounted into {users or "no service"}, '
                                                   f'expected {consumer} only'))
        service = config.get('services', {}).get(consumer) or {}
        if not any(item.get('source') == secret and item.get('target') == target for item in service.get('secrets') or []):
            found.append(Violation('secret-files', f'{consumer} does not mount {secret} at {target}'))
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
    if not CONSOLE_ISSUER.match(environment.get('HOOKRELAY_OIDC_ISSUER') or ''):
        problem(f'backend HOOKRELAY_OIDC_ISSUER is {environment.get("HOOKRELAY_OIDC_ISSUER")!r}, '
                'expected https://<auth host>/realms/hookrelay')
    if environment.get('HOOKRELAY_OIDC_JWKS_URI') != CONSOLE_JWKS_URI:
        problem(f'backend HOOKRELAY_OIDC_JWKS_URI is {environment.get("HOOKRELAY_OIDC_JWKS_URI")!r}, '
                f'expected {CONSOLE_JWKS_URI}')
    if not CONSOLE_DASHBOARD_BASE_URL.match(environment.get('HOOKRELAY_DASHBOARD_BASE_URL') or ''):
        problem(f'backend HOOKRELAY_DASHBOARD_BASE_URL is {environment.get("HOOKRELAY_DASHBOARD_BASE_URL")!r}, '
                'expected https://<dashboard host>')
    if environment.get('HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL') != KEYCLOAK_ADMIN_BASE_URL:
        problem(f'backend HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL is '
                f'{environment.get("HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL")!r}, expected {KEYCLOAK_ADMIN_BASE_URL}')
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


# Maintainer decision 530 of 2026-12-27 (ADR-024 amendment). A change needs a new decision: they set the
# memory within the container's limit, the WAL on the data disk and the length of a crash recovery.
POSTGRES_SETTINGS = {'shared_buffers': '256MB', 'checkpoint_timeout': '15min', 'max_wal_size': '4GB'}
# The last checkpoint of a clean stop writes at most shared_buffers: 32,768 pages, 66 s at 500 IOPS.
POSTGRES_STOP_SECONDS = 120
# deploy.sh waits 300 s for a healthy stack; crash recovery refuses connections until it ends.
POSTGRES_START_SECONDS = 300


def command_settings(command):
    """The -c NAME=VALUE options of a postgres command line; the last value of a repeated name counts."""
    return dict(value.split('=', 1) for option, value in zip(command, command[1:]) if option == '-c' and '=' in value)


def check_postgres_settings(config):
    postgres = config.get('services', {}).get('postgres') or {}
    actual = command_settings(postgres.get('command') or [])
    found = [f'postgres starts with {name}={actual.get(name)}, expected {value} (decision 530)'
             for name, value in POSTGRES_SETTINGS.items() if actual.get(name) != value]
    grace = postgres.get('stop_grace_period', '10s')
    if parse_duration(grace) < POSTGRES_STOP_SECONDS:
        found.append(f'postgres stop_grace_period is {grace}, expected at least {POSTGRES_STOP_SECONDS} s: a stop that '
                     'outlives it ends in crash recovery at the next start')
    start = (postgres.get('healthcheck') or {}).get('start_period', '0s')
    if parse_duration(start) < POSTGRES_START_SECONDS:
        found.append(f'postgres health check start_period is {start}, expected at least {POSTGRES_START_SECONDS} s: a long '
                     'crash recovery would count as unhealthy')
    return [Violation('postgres-settings', detail) for detail in found]


def check_smoke_postgres(config, smoke):
    """compose.smoke.yml replaces the whole command, so it must repeat the production one."""
    production, actual = (list((document.get('services', {}).get('postgres') or {}).get('command') or [])
                          for document in (config, smoke))
    if actual == production + ['-c', 'log_statement=all']:
        return []
    return [Violation('postgres-settings', 'compose.smoke.yml does not start postgres with the production command plus '
                                           'log_statement=all')]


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


# The pgBackRest repository path (maintainer decision of 2026-12-09, docs/secrets.md): optional in
# deploy/.env.prod, and /hookrelay when empty or unset, so an existing host keeps its repository.
REPOSITORY_PATH_SETTING = 'HOOKRELAY_PGBACKREST_REPO_PATH'
DEFAULT_REPOSITORY_PATH = '/hookrelay'
OVERRIDE_REPOSITORY_PATH = '/hookrelay-verify'


def check_backup_repository(config, expected):
    """PostgreSQL renders its pgBackRest repository path from HOOKRELAY_PGBACKREST_REPO_PATH, which
    must arrive as expected (the environment file's value, or the default)."""
    actual = environment_of((config.get('services', {}).get('postgres') or {})).get(REPOSITORY_PATH_SETTING)
    if actual == expected:
        return []
    return [Violation('backup-repository', f'postgres gets {REPOSITORY_PATH_SETTING}={actual!r}, expected '
                      f'{expected!r}: the host would write to another pgBackRest repository than its environment file names')]


POSTGRES_VOLUME_SETTING = 'HOOKRELAY_PG_VOLUME'
DEFAULT_POSTGRES_VOLUME = 'hookrelay-prod_postgres_data'
OVERRIDE_POSTGRES_VOLUME = 'hookrelay-prod_postgres_data-20261212T101500Z'


def check_postgres_volume(config, expected):
    """The data volume of postgres (/var/lib/postgresql) is declared external with the name
    HOOKRELAY_PG_VOLUME resolves to (expected): Compose must neither create nor delete it, and a
    restore switches to a new volume by changing the setting only."""
    postgres = (config.get('services', {}).get('postgres') or {})
    mounts = [mount for mount in postgres.get('volumes') or [] if mount.get('target') == '/var/lib/postgresql']
    if len(mounts) != 1 or mounts[0].get('type') != 'volume':
        return [Violation('postgres-volume', 'postgres does not mount exactly one named volume at /var/lib/postgresql')]
    declared = (config.get('volumes') or {}).get(mounts[0].get('source')) or {}
    if not declared.get('external') or declared.get('name') != expected:
        return [Violation('postgres-volume', f'the PostgreSQL volume is {declared}, expected external: true with the name '
                          f'{expected!r} from {POSTGRES_VOLUME_SETTING}')]
    return []


def with_postgres_volume(env_text, name):
    """deploy/.env.prod.example's text with HOOKRELAY_PG_VOLUME set to name."""
    return re.sub(rf'^{POSTGRES_VOLUME_SETTING}=.*$', f'{POSTGRES_VOLUME_SETTING}={name}', env_text, flags=re.MULTILINE)


def with_repository_path(env_text, path):
    """deploy/.env.prod.example's text with HOOKRELAY_PGBACKREST_REPO_PATH set to path."""
    return re.sub(rf'^{REPOSITORY_PATH_SETTING}=.*$', f'{REPOSITORY_PATH_SETTING}={path}', env_text,
                  flags=re.MULTILINE)


# Keycloak's health check (game day 2026-12-14, S-A2, R9.2-GD2-IDENTITY-READINESS): /health/ready
# holds Keycloak's database check, which hangs past the check's timeout and then answers 503 while the
# database is unreachable. With 20 retries the container stayed healthy for the whole five-minute loss
# of its database; the container must turn unhealthy within a minute of failing checks. Start-up is
# covered by the start period instead, and the two together must outlast deploy.sh's
# `up --wait --wait-timeout 300`, which fails as soon as a container is unhealthy.
KEYCLOAK_READINESS_LOSS_SECONDS = 60
DEPLOY_WAIT_SECONDS = 300
# The database check of /health/ready needs both build options (https://www.keycloak.org/observability/health,
# "Available Checks": Database requires metrics).
KEYCLOAK_HEALTH_BUILD_OPTIONS = ('KC_HEALTH_ENABLED=true', 'KC_METRICS_ENABLED=true')
DURATION_PART = re.compile(r'(\d+(?:\.\d+)?)(h|ms|m|s|us|µs|ns)')
DURATION_UNITS = {'h': 3600.0, 'm': 60.0, 's': 1.0, 'ms': 1e-3, 'us': 1e-6, 'µs': 1e-6, 'ns': 1e-9}


def duration_seconds(value):
    """Seconds of a Compose duration as `docker compose config` writes it ('15s', '2m0s', '1m30.5s'),
    or None when it is absent or not a duration."""
    text = str(value or '')
    parts = DURATION_PART.findall(text)
    if not text or ''.join(number + unit for number, unit in parts) != text:
        return None
    return sum(float(number) * DURATION_UNITS[unit] for number, unit in parts)


def check_keycloak_healthcheck(healthcheck):
    """Keycloak's health check turns the container unhealthy within KEYCLOAK_READINESS_LOSS_SECONDS
    of failing checks and lets a start outlast deploy.sh's wait; problems as strings."""
    if healthcheck.get('disable'):
        return ['keycloak health check is disabled']
    interval, timeout = duration_seconds(healthcheck.get('interval')), duration_seconds(healthcheck.get('timeout'))
    start_period = duration_seconds(healthcheck.get('start_period'))
    retries = healthcheck.get('retries')
    if (interval is None or timeout is None or start_period is None or isinstance(retries, bool)
            or not isinstance(retries, int) or retries < 1):
        return [f'keycloak health check sets no explicit interval, timeout, retries and start_period: {healthcheck}']
    problems = []
    # Docker starts the next check an interval after the previous one ended: while the check hangs to
    # its timeout, `retries` failures take at most retries * (interval + timeout) from the loss; checks
    # that fail at once after the start period reach unhealthy (retries - 1) intervals after it ends.
    slowest = retries * (interval + timeout)
    earliest = start_period + (retries - 1) * interval
    if slowest > KEYCLOAK_READINESS_LOSS_SECONDS:
        problems.append(f'keycloak turns unhealthy only after {retries} failed checks, up to {slowest:g} s: a lost '
                        f'database must show within {KEYCLOAK_READINESS_LOSS_SECONDS} s (game day S-A2)')
    if earliest < DEPLOY_WAIT_SECONDS:
        problems.append(f'keycloak can turn unhealthy {earliest:g} s after its start, before deploy.sh\'s '
                        f'{DEPLOY_WAIT_SECONDS} s wait ends: raise start_period')
    return problems


def check_keycloak_build(dockerfile):
    """deploy/keycloak/Dockerfile builds with the health and metrics options (outside comments),
    without which /health/ready has no database check."""
    instructions = '\n'.join(line for line in dockerfile.splitlines() if not line.lstrip().startswith('#'))
    words = set(instructions.split())
    return [Violation('keycloak-service', f'deploy/keycloak/Dockerfile does not build with {option}: /health/ready '
                      'would not check the database')
            for option in KEYCLOAK_HEALTH_BUILD_OPTIONS if option not in words]


def check_keycloak(config):
    """The keycloak service of step A.1 (G.1): optimized start with the file secret, the three
    tmpfs mounts of a read-only root, the hostname and proxy settings, the read-only realm import, the
    management-port health check (unhealthy within a minute of failing checks, a start period beyond
    deploy.sh's wait), PostgreSQL as its only dependency, and nothing depending on it."""
    services = config.get('services', {})
    keycloak = services.get('keycloak')
    if keycloak is None:
        return [Violation('keycloak-service', 'no keycloak service')]
    found = []

    def problem(detail):
        found.append(Violation('keycloak-service', detail))

    if list(keycloak.get('command') or []) != KEYCLOAK_COMMAND:
        problem(f'keycloak command is {keycloak.get("command")}, expected {KEYCLOAK_COMMAND}')
    if keycloak.get('read_only') is not True:
        problem('keycloak root filesystem is writable')
    if keycloak.get('ports'):
        problem(f'keycloak publishes {keycloak.get("ports")}')
    mounted = {path: set(options.split(',')) for path, _, options in
               (str(entry).partition(':') for entry in keycloak.get('tmpfs') or [])}
    for path in KEYCLOAK_TMPFS:
        if path not in mounted:
            problem(f'keycloak has no tmpfs at {path}')
        elif path in KEYCLOAK_OWNED_TMPFS and not KEYCLOAK_TMPFS_OWNER <= mounted[path]:
            problem(f'keycloak mounts {path} without uid=1000 and mode=0700: it is not writable after a stop and start')
    environment = environment_of(keycloak)
    for variable, value in KEYCLOAK_ENVIRONMENT.items():
        if environment.get(variable) != value:
            problem(f'keycloak {variable} is {environment.get(variable)!r}, expected {value!r}')
    hostname = environment.get('KC_HOSTNAME') or ''
    if not re.fullmatch(r'https://[a-z0-9.-]+', hostname):
        problem(f'keycloak KC_HOSTNAME is {hostname!r}, expected https://<sign-in host>')
    try:
        pool = int(environment.get('KC_DB_POOL_MAX_SIZE', '100'))
    except ValueError:
        pool = 100
    if pool > 20:
        problem(f'keycloak KC_DB_POOL_MAX_SIZE is {pool}, above the role\'s CONNECTION LIMIT 20')
    if 'password' in (environment.get('KC_DB_URL') or '').lower():
        problem('keycloak KC_DB_URL carries a password')
    for variable, value in sorted(environment.items()):
        if KEYCLOAK_TRUST_ENVIRONMENT.match(variable):
            problem(f'keycloak sets {variable}: its trust store and host-name verification stay the image defaults')
        elif variable in KEYCLOAK_JAVA_OPTIONS and KEYCLOAK_JAVA_TRUST_OPTION.search(str(value or '')):
            problem(f'keycloak {variable} changes the Java trust settings')
    for volume in keycloak.get('volumes') or []:
        target = str(volume.get('target') or '') if isinstance(volume, dict) else ''
        if any(target == path or target.startswith(path + '/') for path in KEYCLOAK_TRUST_PATHS):
            problem(f'keycloak mounts {target}: it would change the trust store of the image')
    smtp = 'kc-egress' in (keycloak.get('networks') or {})
    if 'KC_VAULT_DIR' in environment and (not smtp or environment['KC_VAULT_DIR'] != KEYCLOAK_VAULT_DIR):
        problem(f'keycloak KC_VAULT_DIR is {environment["KC_VAULT_DIR"]!r}: only compose.smtp.yml sets it, '
                f'to {KEYCLOAK_VAULT_DIR}')
    imports = [volume for volume in keycloak.get('volumes') or [] if volume.get('target') == KEYCLOAK_IMPORT]
    if len(imports) != 1 or not imports[0].get('read_only'):
        problem(f'keycloak does not mount the realm import read-only at {KEYCLOAK_IMPORT}')
    probe = ' '.join(((keycloak.get('healthcheck') or {}).get('test')) or [])
    if '/dev/tcp/127.0.0.1/9000' not in probe or '/health/ready' not in probe:
        problem('keycloak has no health check of /health/ready on 127.0.0.1:9000')
    elif keycloak.get('healthcheck'):
        for detail in check_keycloak_healthcheck(keycloak['healthcheck']):
            problem(detail)
    if set(keycloak.get('depends_on') or {}) != {'postgres'}:
        problem(f'keycloak depends on {sorted(keycloak.get("depends_on") or {})}, expected postgres only')
    for name, service in services.items():
        if 'keycloak' in (service.get('depends_on') or {}):
            problem(f'{name} depends on keycloak: the machine API must start and serve while Keycloak is down')
    edge = ((keycloak.get('networks') or {}).get('edge')) or {}
    if list(edge.get('aliases') or []) != [KEYCLOAK_EDGE_ALIAS]:
        problem(f'keycloak has the edge aliases {edge.get("aliases")}, expected [{KEYCLOAK_EDGE_ALIAS!r}]: the '
                'backend reaches Keycloak by that name on edge only')
    for name, service in services.items():
        for network, settings in (service.get('networks') or {}).items():
            if (name, network) != ('keycloak', 'edge') and KEYCLOAK_EDGE_ALIAS in ((settings or {}).get('aliases') or []):
                problem(f'{name} carries the alias {KEYCLOAK_EDGE_ALIAS} on {network}: it must name Keycloak on edge only')
    return found


def check_frontend(config):
    """The dashboard service of FRONTEND_PLAN step F.3 (H.2): its fixed internal settings, the client
    secret as a file, the image's health check, nothing depending on it, and the cross-service
    agreement of its origin and issuer with the backend, Caddy and Keycloak. Its ports, networks,
    address, hardening, image and secret consumers are the general rules."""
    services = config.get('services', {})
    frontend = services.get('frontend')
    if frontend is None:
        return [Violation('frontend-service', 'no frontend service')]
    found = []

    def problem(detail):
        found.append(Violation('frontend-service', detail))

    environment = environment_of(frontend)
    for variable, value in FRONTEND_ENVIRONMENT.items():
        if environment.get(variable) != value:
            problem(f'frontend {variable} is {environment.get(variable)!r}, expected {value!r}')
    if (frontend.get('user') or '').split(':', 1)[0] in ('', '0', 'root'):
        problem(f'frontend user is {frontend.get("user")!r}, expected the image\'s non-root user 1000:1000')
    if (frontend.get('healthcheck') or {}).get('disable'):
        problem('frontend disables the image\'s health check of /healthz')
    if not any(str(entry).split(':', 1)[0] == '/tmp' for entry in frontend.get('tmpfs') or []):
        problem('frontend has no /tmp tmpfs (its only writable path)')
    for name, service in services.items():
        if 'frontend' in (service.get('depends_on') or {}):
            problem(f'{name} depends on frontend: the API and sign-in sites must start without the dashboard')
    backend = environment_of(services.get('backend') or {})
    caddy = environment_of(services.get('caddy') or {})
    keycloak = environment_of(services.get('keycloak') or {})
    origin = environment.get('HOOKRELAY_DASHBOARD_ORIGIN') or ''
    if not CONSOLE_DASHBOARD_BASE_URL.match(origin):
        problem(f'frontend HOOKRELAY_DASHBOARD_ORIGIN is {origin!r}, expected https://<dashboard host>')
    if origin != backend.get('HOOKRELAY_DASHBOARD_BASE_URL'):
        problem(f'frontend HOOKRELAY_DASHBOARD_ORIGIN {origin!r} differs from the backend\'s HOOKRELAY_DASHBOARD_BASE_URL '
                f'{backend.get("HOOKRELAY_DASHBOARD_BASE_URL")!r} (invitation links would point elsewhere)')
    if origin != f'https://{caddy.get("HOOKRELAY_DASHBOARD_HOST")}':
        problem(f'frontend HOOKRELAY_DASHBOARD_ORIGIN {origin!r} is not https://<Caddy\'s HOOKRELAY_DASHBOARD_HOST> '
                f'(https://{caddy.get("HOOKRELAY_DASHBOARD_HOST")})')
    issuer = environment.get('HOOKRELAY_OIDC_ISSUER') or ''
    if not CONSOLE_ISSUER.match(issuer):
        problem(f'frontend HOOKRELAY_OIDC_ISSUER is {issuer!r}, expected https://<auth host>/realms/hookrelay')
    if issuer != backend.get('HOOKRELAY_OIDC_ISSUER'):
        problem(f'frontend HOOKRELAY_OIDC_ISSUER {issuer!r} differs from the backend\'s {backend.get("HOOKRELAY_OIDC_ISSUER")!r} '
                '(the console API would refuse every dashboard token)')
    if issuer != f'{keycloak.get("KC_HOSTNAME")}/realms/hookrelay':
        problem(f'frontend HOOKRELAY_OIDC_ISSUER {issuer!r} is not Keycloak\'s KC_HOSTNAME/realms/hookrelay')
    if environment.get('HOOKRELAY_KEYCLOAK_ACCOUNT_URL') != f'{issuer}/account':
        problem(f'frontend HOOKRELAY_KEYCLOAK_ACCOUNT_URL is {environment.get("HOOKRELAY_KEYCLOAK_ACCOUNT_URL")!r}, '
                f'expected {issuer}/account')
    return found


def check_host_guards(compose_text):
    """Rule host-guards on the text of compose.prod.yml (docker compose config has already
    substituted the values): every interpolation of a public host name is ${NAME:?message}."""
    found = []
    for number, line in enumerate(compose_text.splitlines(), 1):
        code = re.sub(r'(^|\s)#.*$', '', line)
        for name in HOST_VARIABLES:
            for match in re.finditer(rf'\$(\{{{name}(?P<rest>[^}}]*)\}}|{name}\b)', code):
                rest = match.group('rest')
                if rest is None or not re.fullmatch(r':\?\S.*', rest):
                    found.append(Violation('host-guards', f'compose.prod.yml line {number}: {match.group(0)} is not the '
                                                          f'required form ${{{name}:?message}}'))
    return found


def check_config(config, networks=None, addresses=None, consumers=None):
    """Every compose-level rule; returns the list of violations (empty = compliant)."""
    return (check_ports(config) + check_networks(config, networks, addresses) + check_secrets(config, consumers)
            + check_backend(config) + check_containers(config) + check_images(config) + check_postgres(config)
            + check_postgres_settings(config) + check_readiness(config) + check_keycloak(config) + check_frontend(config) + check_caddy_mounts(config)
            + check_caddy_cpu(config))


# ==================== MONITORING (ADR-040; pure, scripts/test_verify_compose_prod.py) ====================

# Service -> the image's own non-root user.
MONITORING_USERS = {'prometheus': '65534:65534', 'alertmanager': '65534:65534', 'grafana': '472:0'}
# Service -> {target: source relative to deploy/} of its read-only bind mounts; None is
# ${HOOKRELAY_RUNTIME_DIR}/alertmanager (the rendered configuration).
MONITORING_MOUNTS = {
    'prometheus': {'/etc/prometheus/config': 'observability/prometheus', '/etc/prometheus/alerts': 'alerts'},
    'alertmanager': {'/etc/alertmanager/config': None},
    'grafana': {'/etc/grafana/provisioning': 'observability/grafana/provisioning',
                '/var/lib/grafana/dashboards': 'observability/grafana/dashboards'},
}
MONITORING_VOLUMES = {'prometheus': ('prometheus_data', '/prometheus'),
                      'alertmanager': ('alertmanager_data', '/alertmanager'),
                      'grafana': ('grafana_data', '/var/lib/grafana')}
MAX_RETENTION_DAYS = 15
# The documented cap of Prometheus's blocks (docs/observability.md: 15 days or 2 GB). Prometheus reads
# the size's units as binary, so 2GB is 2 GiB.
MAX_RETENTION_BYTES = 2 * 1024 ** 3
RETENTION_UNITS = {'B': 1, 'KB': 1024, 'MB': 1024 ** 2, 'GB': 1024 ** 3, 'TB': 1024 ** 4}
PROMETHEUS_FORBIDDEN_FLAGS = ('--web.enable-lifecycle', '--web.enable-admin-api',
                              '--web.enable-remote-write-receiver', '--web.enable-otlp-receiver')
GRAFANA_ENVIRONMENT = {'GF_SECURITY_ADMIN_PASSWORD__FILE': '/run/secrets/grafana-admin-password',
                       'GF_USERS_ALLOW_SIGN_UP': 'false', 'GF_AUTH_ANONYMOUS_ENABLED': 'false',
                       'GF_PLUGINS_PREINSTALL_DISABLED': 'true', 'GF_PLUGINS_PLUGIN_ADMIN_ENABLED': 'false',
                       'GF_PLUGINS_PUBLIC_KEY_RETRIEVAL_DISABLED': 'true',
                       'GF_ANALYTICS_REPORTING_ENABLED': 'false', 'GF_ANALYTICS_CHECK_FOR_UPDATES': 'false',
                       'GF_ANALYTICS_CHECK_FOR_PLUGIN_UPDATES': 'false', 'GF_NEWS_NEWS_FEED_ENABLED': 'false',
                       'GF_SNAPSHOTS_EXTERNAL_ENABLED': 'false', 'GF_SECURITY_DISABLE_GRAVATAR': 'true',
                       'GF_UNIFIED_ALERTING_ENABLED': 'false'}
# Every data source plugin of Grafana 13.3, bundled or built in, except Prometheus (the only one the
# dashboards use): live-grafana asserts that Prometheus is then the only data source plugin loaded.
GRAFANA_DISABLED_PLUGINS = frozenset({
    'alertmanager', 'cloudwatch', 'elasticsearch', 'grafana-azure-monitor-datasource', 'grafana-postgresql-datasource',
    'grafana-pyroscope-datasource', 'grafana-testdata-datasource', 'graphite', 'influxdb', 'jaeger', 'loki', 'mssql',
    'mysql', 'opentsdb', 'stackdriver', 'tempo', 'zipkin'})
# The flows the host policy admits for monitoring: (source, destination, port).
PROMETHEUS_BACKEND_SCRAPE = (ADDRESSES['prometheus']['edge'], ADDRESSES['backend']['edge'], 9090)
PROMETHEUS_RABBITMQ_SCRAPE = (ADDRESSES['prometheus']['data'], ADDRESSES['rabbitmq']['data'], 15692)
PROMETHEUS_TO_ALERTMANAGER = (ADDRESSES['prometheus']['obs'], ADDRESSES['alertmanager']['obs'], 9093)
# Prometheus also scrapes Alertmanager's own metrics over that flow (decision 47 of ADR-040).
ALERTMANAGER_INSTANCE = 'alertmanager:9093'
# Decision 11 of ADR-040: the operator's ends of the SSH tunnel of deploy/README.md, Monitoring (local
# ports 9091 and 9093), so alert links open through it and no notification names a container. No
# path: the route prefix stays /, which the probes, the smoke's API paths and Grafana's data source use.
PROMETHEUS_EXTERNAL_URL = 'http://localhost:9091'
ALERTMANAGER_EXTERNAL_URL = 'http://localhost:9093'
GRAFANA_TO_PROMETHEUS = (ADDRESSES['grafana']['obs'], ADDRESSES['prometheus']['obs'], 9090)
BACKEND_INSTANCE = 'backend:9090'
RABBITMQ_INSTANCE = 'rabbitmq:15692'
# Standard_B2s_v2 of the beta and staging hosts, and the share docs/AUTH_PLAN.md 5.10 keeps outside the
# container limits (kernel, page cache, Docker, the JVMs' memory outside their heaps' accounting).
HOST_MEMORY_MIB = 8192
HOST_RESERVE_MIB = 1536


def flag_values(command):
    """--name=value flags of a command list -> {name: value}; a flag without = maps to ''."""
    values = {}
    for item in command or []:
        if str(item).startswith('--'):
            name, _, value = str(item).partition('=')
            values[name] = value
    return values


def _days(value):
    match = re.fullmatch(r'(\d+)(h|d)', value or '')
    if not match:
        return None
    return int(match.group(1)) / (24 if match.group(2) == 'h' else 1)


def check_monitoring(config, runtime_dir):
    """The three monitoring services (ADR-040): the image users, no host path other than their
    read-only configuration, their data volumes, CPU and process limits, bounded retention, no
    lifecycle or admin API, no gossip, and Grafana's sign-in settings."""
    found = []
    services = config.get('services', {})
    for name, user in MONITORING_USERS.items():
        service = services.get(name)

        def problem(detail, service_name=name):
            found.append(Violation('monitoring-services', f'{service_name} {detail}'))

        if service is None:
            problem('is missing')
            continue
        if service.get('user') != user:
            problem(f'runs as {service.get("user")!r}, expected its image user {user}')
        for key in ('ports', 'expose', 'devices', 'network_mode', 'pid', 'ipc', 'userns_mode', 'cap_add'):
            if service.get(key):
                problem(f'sets {key}')
        limits = ((service.get('deploy') or {}).get('resources') or {}).get('limits') or {}
        cpu_problem = cpu_limit_problem(service, 1)
        if cpu_problem:
            problem(cpu_problem)
        if not limits.get('pids'):
            problem('has no process limit')
        expected = MONITORING_MOUNTS[name]
        mounted = set()
        data_mounted = False
        for volume in service.get('volumes') or []:
            target = volume.get('target')
            if volume.get('type') == 'volume':
                if (volume.get('source'), target) != MONITORING_VOLUMES[name]:
                    problem(f'mounts volume {volume.get("source")} at {target}, expected {MONITORING_VOLUMES[name]}')
                else:
                    data_mounted = True
                continue
            source = str(volume.get('source') or '')
            if volume.get('type') != 'bind' or target not in expected:
                problem(f'mounts {volume.get("type")} {source} at {target}, which is not one of its configuration directories')
                continue
            want = (f'{runtime_dir.rstrip("/")}/alertmanager' if expected[target] is None
                    else str((DEPLOY / expected[target]).resolve()))
            if str(Path(source).resolve() if expected[target] is not None else source) != want:
                problem(f'mounts {source} at {target}, expected {want}')
            if volume.get('read_only') is not True:
                problem(f'mounts {target} writable')
            mounted.add(target)
        for target in sorted(set(expected) - mounted):
            problem(f'does not mount {target}')
        # Its data on its named volume (CodeRabbit review of PR #95, comment 4897865871): without it the
        # data would land on the read-only root file system, or in an anonymous volume.
        if not data_mounted:
            source, target = MONITORING_VOLUMES[name]
            problem(f'does not mount its data volume {source} at {target}')
        if any('docker.sock' in str(volume.get('source') or '') for volume in service.get('volumes') or []):
            problem('mounts the Docker socket')

    prometheus = services.get('prometheus') or {}
    flags = flag_values(prometheus.get('command'))
    days = _days(flags.get('--storage.tsdb.retention.time'))
    if days is None or days > MAX_RETENTION_DAYS:
        found.append(Violation('monitoring-services', f'prometheus retention time is {flags.get("--storage.tsdb.retention.time")!r}, '
                                                      f'expected at most {MAX_RETENTION_DAYS} days'))
    size = re.fullmatch(r'(\d+)(B|KB|MB|GB|TB)', flags.get('--storage.tsdb.retention.size') or '')
    size_bytes = int(size.group(1)) * RETENTION_UNITS[size.group(2)] if size else 0
    if not 0 < size_bytes <= MAX_RETENTION_BYTES:
        # CodeRabbit review of PR #95, comment 4897865873: the cap itself, not only its presence.
        found.append(Violation('monitoring-services', f'prometheus retention size is {flags.get("--storage.tsdb.retention.size")!r}, '
                                                      'expected a positive size of at most 2GB (--storage.tsdb.retention.size)'))
    if '--no-web.enable-lifecycle' not in flags:
        found.append(Violation('monitoring-services', 'prometheus does not turn its lifecycle API off'))
    for flag in PROMETHEUS_FORBIDDEN_FLAGS:
        if flag in flags:
            found.append(Violation('monitoring-services', f'prometheus enables {flag}'))
    if flags.get('--config.file') != '/etc/prometheus/config/prometheus.prod.yml':
        found.append(Violation('monitoring-services', 'prometheus does not read /etc/prometheus/config/prometheus.prod.yml'))
    if flags.get('--enable-feature') != 'expand-external-labels' or not environment_of(prometheus).get('HOOKRELAY_ENVIRONMENT'):
        found.append(Violation('monitoring-services', 'prometheus does not label alerts with HOOKRELAY_ENVIRONMENT '
                                                      '(--enable-feature=expand-external-labels)'))
    if flags.get('--web.external-url') != PROMETHEUS_EXTERNAL_URL:
        found.append(Violation('monitoring-services', f'prometheus --web.external-url is {flags.get("--web.external-url")!r}, '
                                                      f'expected the SSH tunnel\'s {PROMETHEUS_EXTERNAL_URL!r}'))
    manager = flag_values((services.get('alertmanager') or {}).get('command'))
    if manager.get('--web.external-url') != ALERTMANAGER_EXTERNAL_URL:
        found.append(Violation('monitoring-services', f'alertmanager --web.external-url is {manager.get("--web.external-url")!r}, '
                                                      f'expected the SSH tunnel\'s {ALERTMANAGER_EXTERNAL_URL!r}'))
    if manager.get('--cluster.listen-address', None) != '':
        found.append(Violation('monitoring-services', 'alertmanager does not disable gossip (--cluster.listen-address=)'))
    if manager.get('--config.file') != '/etc/alertmanager/config/alertmanager.yml':
        found.append(Violation('monitoring-services', 'alertmanager does not read the rendered /etc/alertmanager/config/alertmanager.yml'))
    grafana = environment_of(services.get('grafana') or {})
    for variable, value in GRAFANA_ENVIRONMENT.items():
        if grafana.get(variable) != value:
            found.append(Violation('monitoring-services', f'grafana {variable} is {grafana.get(variable)!r}, expected {value!r}'))
    disabled = {item.strip() for item in (grafana.get('GF_PLUGINS_DISABLE_PLUGINS') or '').split(',') if item.strip()}
    if disabled != GRAFANA_DISABLED_PLUGINS:
        found.append(Violation('monitoring-services', f'grafana disables the plugins {sorted(disabled)}, expected every bundled '
                                                      f'data source except Prometheus: {sorted(GRAFANA_DISABLED_PLUGINS)}'))
    if 'prometheus' in disabled:
        found.append(Violation('monitoring-services', 'grafana disables its Prometheus data source'))
    return found


def check_memory_budget(config, host_mib=HOST_MEMORY_MIB, reserve_mib=HOST_RESERVE_MIB):
    """The memory limits of every service fit Standard_B2s_v2 with reserve_mib left (AUTH_PLAN.md 5.10)."""
    services = config.get('services', {})
    missing = sorted(name for name, service in services.items() if memory_limit(service) is None)
    if missing:
        return [Violation('memory-budget', f'services without a memory limit: {missing}')]
    # In bytes (CodeRabbit review of PR #95, comment 4897865879): MiB only for the message.
    total = sum(memory_limit(service) for service in services.values())
    if total > (host_mib - reserve_mib) * 1024 * 1024:
        return [Violation('memory-budget', f'the memory limits add up to {total} bytes ({total / 1024 / 1024:.2f} MiB), above '
                                           f'{host_mib} - {reserve_mib} MiB')]
    return []


def memory_total_mib(config):
    return sum(memory_limit(service) or 0 for service in config.get('services', {}).values()) // (1024 * 1024)


def _relabelled_instance(job):
    for relabel in job.get('relabel_configs') or []:
        if relabel.get('target_label') == 'instance' and set(relabel) <= {'target_label', 'replacement'}:
            return relabel.get('replacement')
    return None


def check_prometheus_config(config):
    """prometheus.prod.yml (parsed): exactly the four jobs at the addresses the host policy admits
    (Alertmanager's own metrics at the address it takes alerts on, decision 47), alerts to
    Alertmanager's obs address, the mounted rule files, the environment label, no remote storage."""
    found = []

    def problem(detail):
        found.append(Violation('monitoring-config', f'prometheus.prod.yml {detail}'))

    for key in ('remote_write', 'remote_read', 'scrape_config_files', 'storage', 'tracing', 'otlp'):
        if key in config:
            problem(f'has {key}')
    if (config.get('global') or {}).get('external_labels') != {'environment': '${HOOKRELAY_ENVIRONMENT}'}:
        problem('does not label every alert with environment: ${HOOKRELAY_ENVIRONMENT}')
    if config.get('rule_files') != ['/etc/prometheus/alerts/*.yml']:
        problem(f'rule_files {config.get("rule_files")}, expected ["/etc/prometheus/alerts/*.yml"]')
    target = f'{PROMETHEUS_TO_ALERTMANAGER[1]}:{PROMETHEUS_TO_ALERTMANAGER[2]}'
    if config.get('alerting') != {'alertmanagers': [{'static_configs': [{'targets': [target]}]}]}:
        problem(f'alerting {config.get("alerting")}, expected only Alertmanager {target}')
    jobs = {job.get('job_name'): job for job in config.get('scrape_configs') or []}
    if (sorted(jobs) != ['alertmanager', 'hookrelay-backend', 'prometheus', 'rabbitmq']
            or len(jobs) != len(config.get('scrape_configs') or [])):
        problem(f'scrape jobs {sorted(jobs)}, expected alertmanager, hookrelay-backend, prometheus and rabbitmq')
    expected = {
        'hookrelay-backend': ([f'{PROMETHEUS_BACKEND_SCRAPE[1]}:{PROMETHEUS_BACKEND_SCRAPE[2]}'], '/actuator/prometheus',
                              BACKEND_INSTANCE),
        'prometheus': (['localhost:9090'], None, None),
        'rabbitmq': ([f'{PROMETHEUS_RABBITMQ_SCRAPE[1]}:{PROMETHEUS_RABBITMQ_SCRAPE[2]}'], '/metrics/detailed',
                     RABBITMQ_INSTANCE),
        'alertmanager': ([f'{PROMETHEUS_TO_ALERTMANAGER[1]}:{PROMETHEUS_TO_ALERTMANAGER[2]}'], None, ALERTMANAGER_INSTANCE),
    }
    for name, (targets, path, instance) in expected.items():
        job = jobs.get(name) or {}
        if job.get('static_configs') != [{'targets': targets}]:
            problem(f'job {name} targets {job.get("static_configs")}, expected {targets}')
        if job.get('metrics_path') != path:
            problem(f'job {name} metrics_path {job.get("metrics_path")!r}, expected {path!r}')
        if _relabelled_instance(job) != instance:
            problem(f'job {name} instance label {_relabelled_instance(job)!r}, expected {instance!r}')
        for key in ('scheme', 'basic_auth', 'authorization', 'oauth2', 'proxy_url', 'tls_config', 'honor_labels'):
            if key in job:
                problem(f'job {name} sets {key}')
    if (jobs.get('rabbitmq') or {}).get('params') != {'family': ['queue_coarse_metrics']}:
        problem('job rabbitmq does not read the queue_coarse_metrics family')
    return found


def receiver_blocks(text):
    """{name: the indented lines below '  - name: <name>'} of a rendered configuration's receivers."""
    blocks, name = {}, None
    for line in text.split('\nreceivers:\n', 1)[-1].splitlines():
        match = re.fullmatch(r'  - name: (\S+)', line)
        if match:
            name = match.group(1)
            blocks[name] = ''
        elif name is not None:
            blocks[name] += line + '\n'
    return blocks


# Receiver -> the URL file of its Healthchecks.io webhook in email mode: the dead man's switch's ping and
# its failure signal (decision 47 of ADR-040).
PING_RECEIVERS = {'heartbeat': '/run/secrets/alertmanager-heartbeat-url',
                  'heartbeat-fail': '/run/secrets/alertmanager-heartbeat-fail-url'}
RENDERED_RECEIVERS = ['page', 'ticket', 'heartbeat', 'heartbeat-fail']


def check_alert_receivers(render_module, routing_text, env_text):
    """render-alertmanager.py (ADR-040): the routing of alertmanager.yml unchanged; email receivers with
    TLS and the password as a file; the heartbeat and its failure signal as webhooks whose URL is a
    file; private receivers without integration on staging only; placeholders (the example environment
    file itself) and private outside staging refused."""
    found = []

    def problem(detail):
        found.append(Violation('alert-receivers', detail))

    base = {'HOOKRELAY_ALERT_SMTP_HOST': 'smtp.relay.hookrelay-check.net', 'HOOKRELAY_ALERT_SMTP_PORT': '587',
            'HOOKRELAY_ALERT_SMTP_FROM': 'alerts@hookrelay-check.net', 'HOOKRELAY_ALERT_SMTP_TO': 'ops@hookrelay-check.net',
            'HOOKRELAY_ALERT_SMTP_USERNAME': 'alerts@hookrelay-check.net'}
    routing = render_module.routing_block(routing_text)

    def check_email(label, email, port):
        # Port 465 (the chosen provider, Resend) must dial TLS at once, never rely on Alertmanager's port guess.
        implicit = 'true' if port == '465' else 'false'
        for required in ('smtp_require_tls: true', 'smtp_auth_password_file: /run/secrets/alertmanager-smtp-password',
                         f'smtp_smarthost: "smtp.relay.hookrelay-check.net:{port}"', f'smtp_force_implicit_tls: {implicit}'):
            if required not in email:
                problem(f'the {label} configuration lacks {required}')
        if email.count('email_configs:') != 2 or re.search(r'smtp_auth_password:|auth_password:', email):
            problem(f'the {label} configuration does not send both receivers by email with the password as a file only')
        # The dead man's switch and its failure signal (decision 47): one webhook each, whose URL is a file
        # (the URL holds the check's secret), no resolved pings (a resolved HookRelayAlertEmailFailing must
        # not signal /fail), at most the route's one alert in Alertmanager's default message (no custom
        # payload, maintainer decision 2026-12-12), and never an email.
        receivers = email.split('\nreceivers:\n', 1)[-1]
        blocks = receiver_blocks(email)
        if list(blocks) != RENDERED_RECEIVERS:
            problem(f'the {label} configuration has the receivers {list(blocks)}, expected {RENDERED_RECEIVERS}')
        for name, url_file in PING_RECEIVERS.items():
            block = blocks.get(name, '')
            if (block.count('webhook_configs:') != 1 or block.count('- url_file:') != 1 or 'email_configs' in block
                    or f'url_file: {url_file}\n' not in block
                    or 'send_resolved: false' not in block or 'max_alerts: 1' not in block or 'payload:' in block
                    or receivers.count('webhook_configs:') != len(PING_RECEIVERS)
                    or re.search(r'^\s+url:|https?://', receivers, re.MULTILINE)):
                problem(f'the {label} configuration does not ping the dead man\'s switch with a webhook of the receiver '
                        f'{name} (url_file {url_file}, send_resolved false, max_alerts 1, the default message, no URL '
                        'in the file)')

    # Every render is checked on its own (CodeRabbit review of PR #95, comment 4897865885): the beta
    # host and production both send email, and beta's port 465 render dials the configured relay.
    for mode, environment, port in (('email', 'beta', '587'), ('email', 'production', '587'), ('email', 'beta', '465'),
                                    ('private', 'staging', '587')):
        label = f'{environment} {mode}' + (f' (port {port})' if mode == 'email' else '')
        settings = dict(base, HOOKRELAY_ALERT_RECEIVER=mode, HOOKRELAY_ENVIRONMENT=environment, HOOKRELAY_ALERT_SMTP_PORT=port)
        try:
            text = render_module.render(routing_text, settings)
        except render_module.RenderError as error:
            problem(f'{label} is refused: {error}')
            continue
        if routing not in text:
            problem(f'the {label} configuration does not carry alertmanager.yml\'s routing unchanged')
        if mode == 'email':
            check_email(label, text, port)
        elif '_configs:' in text.split('receivers:')[-1] or list(receiver_blocks(text)) != RENDERED_RECEIVERS:
            problem(f'the {label} configuration has an integration, or not the receivers {RENDERED_RECEIVERS}')
    refused = {
        'private on the beta host': dict(base, HOOKRELAY_ALERT_RECEIVER='private', HOOKRELAY_ENVIRONMENT='beta'),
        'private in production': dict(base, HOOKRELAY_ALERT_RECEIVER='private', HOOKRELAY_ENVIRONMENT='production'),
        'no receiver mode': dict(base, HOOKRELAY_ENVIRONMENT='beta'),
        'port 25': dict(base, HOOKRELAY_ALERT_RECEIVER='email', HOOKRELAY_ENVIRONMENT='beta', HOOKRELAY_ALERT_SMTP_PORT='25'),
        'the example environment file': render_module.read_settings(env_text),
    }
    for label, settings in refused.items():
        try:
            render_module.render(routing_text, settings)
        except render_module.RenderError:
            continue
        problem(f'{label} is rendered instead of refused')
    return found


MATCHER = re.compile(r'^([A-Za-z_][A-Za-z0-9_]*)(=~|!~|!=|=)"(.*)"$')


def matchers_match(matchers, labels):
    """Whether every Alertmanager matcher of the list (name="v", name!="v", name=~"re", name!~"re",
    regular expressions anchored as Alertmanager anchors them) holds for the labels."""
    for matcher in matchers or []:
        parsed = MATCHER.match(str(matcher).strip())
        if not parsed:
            raise ValueError(f'unsupported matcher {matcher!r}')
        name, operator, value = parsed.groups()
        actual = labels.get(name, '')
        holds = {'=': actual == value, '!=': actual != value,
                 '=~': re.fullmatch(value, actual) is not None, '!~': re.fullmatch(value, actual) is None}[operator]
        if not holds:
            return False
    return True


HEARTBEAT_ALERT = 'HookRelayAlertingHeartbeat'
EMAIL_FAILING_ALERT = 'HookRelayAlertEmailFailing'


def check_alert_routing(routing, alerts):
    """deploy/observability/alertmanager.yml (parsed) against the rule file's alerts ({alertname:
    severity}): decision 47 of ADR-040. HookRelayAlertEmailFailing has its own route to heartbeat-fail
    before every other route that could match it, and no other route names heartbeat-fail; exactly one
    inhibition rule mutes the heartbeat, with HookRelayAlertEmailFailing as its source, and it mutes no
    other alert; no rule mutes HookRelayAlertEmailFailing (it reports that a page was not delivered)."""
    found = []

    def problem(detail):
        found.append(Violation('alert-receivers', f'alertmanager.yml {detail}'))

    routes = (routing.get('route') or {}).get('routes') or []
    failing = {'alertname': EMAIL_FAILING_ALERT, 'severity': alerts.get(EMAIL_FAILING_ALERT, '')}
    first = next((route for route in routes if matchers_match(route.get('matchers'), failing)), None)
    if (first is None or first.get('receiver') != 'heartbeat-fail' or first.get('continue')
            or first.get('matchers') != [f'alertname="{EMAIL_FAILING_ALERT}"']):
        problem(f'does not route {EMAIL_FAILING_ALERT} first and only to heartbeat-fail: {first}')
    others = [route.get('receiver') for route in routes if route is not first and route.get('receiver') == 'heartbeat-fail']
    if others or (routing.get('route') or {}).get('receiver') == 'heartbeat-fail':
        problem(f'routes something other than {EMAIL_FAILING_ALERT} to heartbeat-fail')
    rules = routing.get('inhibit_rules') or []

    def muted_by(alertname):
        labels = {'alertname': alertname, 'severity': alerts.get(alertname, '')}
        return [rule for rule in rules if matchers_match(rule.get('target_matchers'), labels)]

    heartbeat = muted_by(HEARTBEAT_ALERT)
    if [rule.get('source_matchers') for rule in heartbeat] != [[f'alertname="{EMAIL_FAILING_ALERT}"']]:
        problem(f'mutes {HEARTBEAT_ALERT} by {[rule.get("source_matchers") for rule in heartbeat]}, expected by '
                f'{EMAIL_FAILING_ALERT} alone (decision 47)')
    for rule in heartbeat:
        silenced = sorted(name for name, severity in alerts.items()
                          if name != HEARTBEAT_ALERT and matchers_match(rule.get('target_matchers'),
                                                                        {'alertname': name, 'severity': severity}))
        if silenced or rule.get('equal'):
            problem(f'the inhibition rule of {rule.get("source_matchers")} also mutes {silenced} or sets equal')
    if muted_by(EMAIL_FAILING_ALERT):
        problem(f'mutes {EMAIL_FAILING_ALERT} by {[rule.get("source_matchers") for rule in muted_by(EMAIL_FAILING_ALERT)]}')
    return found


def check_alert_private(config):
    """compose.prod.yml with the staging host's compose.alert-private.yml: every compose rule, with
    Alertmanager on obs only, without the SMTP secret and the ping URL, and no network alert-egress."""
    consumers = {name: consumer for name, consumer in SECRET_CONSUMERS.items() if name not in ALERTMANAGER_SECRETS}
    found = [Violation('alert-receivers', f'with compose.alert-private.yml: {violation.detail}')
             for violation in check_config(config, PRIVATE_NETWORKS, PRIVATE_ADDRESSES, consumers)]
    alertmanager = config.get('services', {}).get('alertmanager') or {}
    if alertmanager.get('secrets'):
        found.append(Violation('alert-receivers', 'with compose.alert-private.yml alertmanager still mounts a secret'))
    if 'alert-egress' in (config.get('networks') or {}):
        found.append(Violation('alert-receivers', 'with compose.alert-private.yml the network alert-egress still exists'))
    return found


def check_smtp_overlay(config):
    """compose.prod.yml with compose.smtp.yml: every compose rule with network kc-egress, which only
    keycloak joins (at 172.32.0.30, its gateway network)."""
    found = [Violation('smtp-overlay', violation.detail)
             for violation in check_config(config, SMTP_NETWORKS, SMTP_ADDRESSES)]
    joined = sorted(name for name, service in config.get('services', {}).items()
                    if 'kc-egress' in (service.get('networks') or {}))
    if joined != ['keycloak']:
        found.append(Violation('smtp-overlay', f'kc-egress is joined by {joined}, expected keycloak only'))
    keycloak = config.get('services', {}).get('keycloak') or {}
    attachment = (keycloak.get('networks') or {}).get('kc-egress') or {}
    if attachment.get('gw_priority') != 1:
        found.append(Violation('smtp-overlay', 'kc-egress is not keycloak\'s gateway network (gw_priority 1)'))
    # The file vault (decision D-A22): the relay's key reaches Keycloak as one file of KC_VAULT_DIR.
    if environment_of(keycloak).get('KC_VAULT_DIR') != KEYCLOAK_VAULT_DIR:
        found.append(Violation('smtp-overlay', f'keycloak KC_VAULT_DIR is not {KEYCLOAK_VAULT_DIR}'))
    if not any(item.get('source') == SMTP_SECRET and item.get('target') == KEYCLOAK_VAULT_FILE
               for item in keycloak.get('secrets') or []):
        found.append(Violation('smtp-overlay', f'keycloak does not mount {SMTP_SECRET} at {KEYCLOAK_VAULT_FILE}'))
    users = sorted(name for name, service in config.get('services', {}).items()
                   if any(item.get('source') == SMTP_SECRET for item in service.get('secrets') or []))
    if users != ['keycloak']:
        found.append(Violation('smtp-overlay', f'secret {SMTP_SECRET} is mounted into {users}, expected keycloak only'))
    return found


def relay_pins(script):
    """The values of the script's `readonly smtp_relay_host=...` and `readonly smtp_relay_port=...` lines."""
    return {name: re.findall(rf'^readonly {name}=(\S*)$', script, re.MULTILINE)
            for name in ('smtp_relay_host', 'smtp_relay_port')}


def keycloak_stages(dockerfile):
    """The FROM references of deploy/keycloak/Dockerfile and the text of its final stage."""
    references = re.findall(r'^FROM\s+(\S+)', dockerfile, re.MULTILINE)
    final = dockerfile[dockerfile.rindex('\nFROM '):] if '\nFROM ' in dockerfile else ''
    return references, final


def check_smtp_settings(env_example, dockerfile, scripts):
    """The premises of Keycloak's SMTP (AUTH_PLAN Q-A03, decisions D-A19 to D-A26):
    deploy/bin/deploy.sh and deploy/keycloak/bin/configure-realm.sh (scripts: name -> text) each pin
    the relay smtp.resend.com and port 465 exactly once; deploy/.env.prod.example
    keeps SMTP off, names that relay and port and no secret (the relay's API key is the secret file
    keycloak-smtp-password only); deploy/keycloak/Dockerfile builds the file vault and edits the Java
    trust of its final stage itself: the eMudhra root deleted and the cross-certified eMudhra
    intermediates blocked by fingerprint (CVE-2026-91403), with every stage on the same base."""
    found = []

    def problem(detail):
        found.append(Violation('smtp-overlay', detail))

    relay_host, relay_port = SMTP_RELAY_HOST, SMTP_RELAY_PORT
    for name, script in sorted(scripts.items()):
        pins = relay_pins(script)
        if pins != {'smtp_relay_host': [relay_host], 'smtp_relay_port': [relay_port]}:
            problem(f'{name} pins the SMTP relay as {pins}, expected readonly smtp_relay_host={relay_host} and '
                    f'smtp_relay_port={relay_port} once each (D-A23, D-A25)')
    settings = {}
    for line in env_example.splitlines():
        if line and not line.startswith('#') and '=' in line:
            key, value = line.split('=', 1)
            settings[key] = value
    if settings.get('KEYCLOAK_SMTP_ENABLED') != 'false':
        problem(f'.env.prod.example KEYCLOAK_SMTP_ENABLED is {settings.get("KEYCLOAK_SMTP_ENABLED")!r}, expected false')
    if settings.get('KEYCLOAK_SMTP_HOST') != relay_host:
        problem(f'.env.prod.example KEYCLOAK_SMTP_HOST is {settings.get("KEYCLOAK_SMTP_HOST")!r}, expected {relay_host!r}')
    if settings.get('KEYCLOAK_SMTP_PORT') != relay_port:
        problem(f'.env.prod.example KEYCLOAK_SMTP_PORT is {settings.get("KEYCLOAK_SMTP_PORT")!r}, expected {relay_port!r}')
    for key in sorted(settings):
        if key.startswith('KEYCLOAK_SMTP_') and SECRET_NAME.search(key):
            problem(f'.env.prod.example sets {key}: the SMTP password is the secret file keycloak-smtp-password')
    references, final = keycloak_stages(dockerfile)
    if len(references) < 2 or len(set(references)) != 1:
        problem(f'deploy/keycloak/Dockerfile stages are not on one base: {references}')
    builder = dockerfile[:dockerfile.rindex('\nFROM ')] if '\nFROM ' in dockerfile else dockerfile
    if not re.search(r'^\s*KC_VAULT=file\b', builder, re.MULTILINE):
        problem('deploy/keycloak/Dockerfile does not build the file vault (KC_VAULT=file in the builder stage)')
    if 'keytool -delete' not in final or 'blocked.certs' not in final:
        problem('the final stage of deploy/keycloak/Dockerfile does not delete the eMudhra root and block the '
                'cross-certified intermediates')
    if len(set(FINGERPRINT.findall(final))) != 7:
        problem(f'the final stage of deploy/keycloak/Dockerfile blocks {len(set(FINGERPRINT.findall(final)))} '
                'intermediates, expected the 7 eMudhra intermediates that USERTrust certifies (CCADB, 2026-12-12)')
    return found


def check_email_overlay(config, base=None):
    """compose.prod.yml with compose.email.yml (HOOKRELAY_EMAIL_ENABLED=true): every compose rule, only
    the backend mounts resend-api-key at the API key's configuration-tree path, the sender is set, and
    base (compose.prod.yml alone) declares no such secret."""
    found = [Violation('email-overlay', violation.detail) for violation in check_config(config)]

    def problem(detail):
        found.append(Violation('email-overlay', detail))

    services = config.get('services', {})
    users = sorted(name for name, service in services.items()
                   if any(item.get('source') == EMAIL_SECRET for item in service.get('secrets') or []))
    if users != ['backend']:
        problem(f'secret {EMAIL_SECRET} is mounted into {users or "no service"}, expected backend only')
    backend = services.get('backend') or {}
    if not any(item.get('source') == EMAIL_SECRET and item.get('target') == EMAIL_SECRET_TARGET
               for item in backend.get('secrets') or []):
        problem(f'backend does not mount {EMAIL_SECRET} at {EMAIL_SECRET_TARGET}')
    secret_file = str(((config.get('secrets') or {}).get(EMAIL_SECRET) or {}).get('file') or '')
    if not secret_file.endswith(f'/{EMAIL_SECRET}'):
        problem(f'secret {EMAIL_SECRET} is not the file {EMAIL_SECRET} of HOOKRELAY_SECRETS_DIR')
    if not environment_of(backend).get('HOOKRELAY_EMAIL_FROM_ADDRESS'):
        problem('backend HOOKRELAY_EMAIL_FROM_ADDRESS is not set')
    if base is not None and EMAIL_SECRET in (base.get('secrets') or {}):
        problem(f'compose.prod.yml declares {EMAIL_SECRET}; only compose.email.yml may (a missing secret file '
                'would stop the stack on a host with email disabled)')
    return found


def check_email_overlay_text(text):
    """compose.email.yml interpolates the sender and the secrets directory only with stop guards."""
    found = []
    for name in ('HOOKRELAY_EMAIL_FROM_ADDRESS', 'HOOKRELAY_SECRETS_DIR'):
        for match in re.finditer(r'\$\{' + name + r'([^}]*)\}', text):
            if not re.fullmatch(r':\?\S.*', match.group(1)):
                found.append(Violation('email-overlay', f'compose.email.yml interpolates {match.group(0)}, not the '
                                                        f'required form ${{{name}:?message}}'))
        if not re.search(r'\$\{' + name + r':\?', text):
            found.append(Violation('email-overlay', f'compose.email.yml does not require {name}'))
    return found


# ==================== CADDYFILE ====================

def strip_comments(text):
    return '\n'.join(re.sub(r'(^|\s)#.*$', '', line) for line in text.splitlines())


def resolve_imports(text, read):
    """Inlines `import <path>` lines of files; read(path) returns the imported file's text. Snippet
    imports (`import <name>`) are left as they are (parse_caddyfile resolves them)."""
    lines = []
    for line in strip_comments(text).splitlines():
        match = re.match(r'^\s*import\s+(/\S+)\s*$', line)
        lines.extend(resolve_imports(read(match.group(1)), read).splitlines() if match else [line])
    return '\n'.join(lines)


def opens_block(line):
    """A Caddyfile block opens with a brace that ends its line ({$VAR} placeholders are not blocks)."""
    stripped = line.strip()
    return stripped == '{' or (stripped.endswith('{') and stripped[-2:-1].isspace())


def caddy_items(lines):
    """The items of one block level: (head, body lines) for a block, (head, None) for a single line."""
    items, index = [], 0
    while index < len(lines):
        head = lines[index].strip()
        index += 1
        if not head:
            continue
        if not opens_block(head):
            items.append((head, None))
            continue
        depth, body = 1, []
        while index < len(lines):
            line = lines[index]
            index += 1
            stripped = line.strip()
            if stripped == '}':
                depth -= 1
                if depth == 0:
                    break
            elif opens_block(stripped):
                depth += 1
            body.append(line)
        items.append((head[:-1].strip(), body))
    return items


CaddyConfig = namedtuple('CaddyConfig', 'global_block snippets sites problems')
SNIPPET_HEAD = re.compile(r'\(([A-Za-z0-9_.-]+)\)')


def refuse_import(path):
    raise ValueError(f'import of {path} without a file reader')


def expand(lines, snippets, read, problems, where, depth=0):
    """Lines of a block with every `import <file>` and `import <snippet>` inlined. A snippet
    definition inside a block is a problem: Caddy accepts snippets at the top level only."""
    if depth > 8:
        problems.append(f'{where}: imports nest more than 8 levels')
        return []
    out = []
    for line in strip_comments('\n'.join(lines)).splitlines():
        stripped = line.strip()
        match = re.fullmatch(r'import\s+(\S+)', stripped)
        if opens_block(stripped) and SNIPPET_HEAD.fullmatch(stripped[:-1].strip()):
            problems.append(f'{where}: snippet {stripped[:-1].strip()} is defined inside a block; '
                            'snippets are valid only at the top level')
            out.append(line)
        elif match and match.group(1).startswith('/'):
            out.extend(expand(read(match.group(1)).splitlines(), snippets, read, problems, match.group(1), depth + 1))
        elif match:
            name = match.group(1)
            if name in snippets:
                out.extend(expand(snippets[name], snippets, read, problems, name, depth + 1))
            else:
                problems.append(f'{where}: import {name} names no snippet defined at the top level')
        else:
            out.append(line)
    return out


def parse_caddyfile(text, read=None):
    """The effective configuration of a Caddyfile: the global options block, the snippets defined at
    the top level (also by top-level file imports), and every site's lines with all imports inlined."""
    read = read or refuse_import
    global_block, snippets, sites, problems = [], {}, {}, []

    def top(content, source, first):
        for head, body in caddy_items(strip_comments(content).splitlines()):
            match = re.fullmatch(r'import\s+(\S+)', head)
            if body is None and match and match.group(1).startswith('/'):
                top(read(match.group(1)), match.group(1), False)
            elif body is None:
                problems.append(f'{source}: top-level line {head!r} is neither a file import nor a block')
            elif head == '':
                if not first:
                    problems.append(f'{source}: the global options block is not the first block')
                global_block.extend(body)
            elif SNIPPET_HEAD.fullmatch(head):
                snippets[head[1:-1]] = body
            else:
                sites[head] = body
            first = False

    top(text, 'Caddyfile', True)
    expanded = {address: expand(body, snippets, read, problems, address) for address, body in sites.items()}
    return CaddyConfig(global_block, snippets, expanded, problems)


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
    """Extract `log [name] { ... }` blocks by brace matching (the default logger and named ones)."""
    blocks = []
    for match in re.finditer(r'^\s*log(?:\s+[A-Za-z0-9_.-]+)?\s*\{', text, re.MULTILINE):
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


# Query parameters whose values the access log of the sign-in site replaces (pull request #48 review,
# extended by FRONTEND_PLAN F.3 and the PR #53 review): Keycloak's action tokens (password reset
# and email verification links), its login-flow session code, the sign-in's client_data (its
# redirect URI and state), state and nonce, the ID token of a logout, a login hint (an address)
# and an authorization code.
REDACTED_QUERY_KEYS = ('key', 'session_code', 'client_data', 'state', 'nonce', 'id_token_hint', 'login_hint', 'code')


def caddy_redacts_query(block, keys=REDACTED_QUERY_KEYS):
    query = re.search(r'request>uri\s+query\s*\{([^}]*)\}', block)
    return query is not None and all(
        re.search(rf'^\s*(replace\s+{key}\s+\S+|delete\s+{key})\s*$', query.group(1), re.MULTILINE) is not None
        for key in keys)


def check_global_options(text):
    found = []

    def require(condition, detail):
        if not condition:
            found.append(Violation('caddy-edge', detail))

    for setting in ('read_body', 'read_header', 'idle'):
        require(re.search(rf'timeouts\s*\{{[^}}]*\b{setting}\s+\S+', text), f'servers timeouts lack {setting}')
    require(re.search(r'max_header_size\s+\S+', text), 'servers max_header_size is not set')
    require(re.search(r'^\s*admin\s+off\s*$', text, re.MULTILINE), 'the admin API is not off')
    blocks = log_filter_blocks(text)
    require(blocks and all(caddy_redacts_secrets(block) for block in blocks),
            'a global logger does not redact X-Api-Key and credentials (default and error logs)')
    # PR #53 review, DEPLOY 1: the error entry of a failed proxy request (logger http.log.error.logN)
    # is written by a global logger, never by a site's access log, with the full request URI and
    # headers, so every global logger needs the union of the sites' redactions while an upstream is down.
    require(blocks and all(re.search(r'request>headers>Referer\s+delete\b', block) for block in blocks),
            'a global logger does not delete the Referer (default and error logs)')
    missing = [key for key in ERROR_LOG_QUERY_KEYS
               if not all(caddy_redacts_query(block, (key,)) for block in blocks)]
    require(blocks and not missing, f'a global logger does not replace or delete the query values {missing} '
                                    '(default and error logs of a failed proxy request)')
    # Error routes (the API site's own 503) make Caddy log every error of the server at DEBUG: one
    # logger takes that namespace at DEBUG, and the default logger leaves it out (no duplicate entry).
    namespace = re.escape(ERROR_LOGGER_NAMESPACE)
    error_loggers = [block for block in blocks if re.search(rf'^\s*include\s+{namespace}\s*$', block, re.MULTILINE)]
    require(len(error_loggers) == 1 and re.search(r'^\s*level\s+DEBUG\s*$', error_loggers[0], re.MULTILINE),
            f'no single global logger that includes {ERROR_LOGGER_NAMESPACE} at level DEBUG (Caddy logs the errors of '
            'a server with error routes at DEBUG, so the error entries of failed proxy requests would be lost)')
    defaults = [block for block in blocks if re.match(r'\s*log\s*\{', block)]
    require(len(defaults) == 1 and re.search(rf'^\s*exclude\s+{namespace}\s*$', defaults[0], re.MULTILINE),
            f'the default logger does not exclude {ERROR_LOGGER_NAMESPACE} (the error logger writes those entries)')
    return found


def api_database_problem(source=None):
    """(problem members, Retry-After seconds) of the API's database 503, read from
    DatabaseUnavailability.java; (None, None) when the constants are not found."""
    text = source if source is not None else DATABASE_UNAVAILABILITY.read_text(encoding='utf-8')
    detail = re.search(r'\bDETAIL\s*=\s*"([^"\\]+)"\s*;', text)
    retry = re.search(r'\bRETRY_AFTER_SECONDS\s*=\s*(\d+)\s*;', text)
    if not detail or not retry:
        return None, None
    return ({'type': 'about:blank', 'title': 'Service Unavailable', 'status': 503, 'detail': detail.group(1)},
            int(retry.group(1)))


def handle_errors_blocks(body):
    """(arguments, inner text) of every `handle_errors [codes] { ... }` block of a site's lines."""
    blocks = []
    for match in re.finditer(r'^\s*handle_errors((?:[ \t]+\S+)*?)[ \t]*\{[ \t]*$', body, re.MULTILINE):
        depth = 0
        for index in range(match.end() - 1, len(body)):
            if body[index] == '{' and (index + 1 == len(body) or body[index + 1] in '\n \t'):
                depth += 1
            elif body[index] == '}' and (index == 0 or body[index - 1] in '\n \t'):
                depth -= 1
                if depth == 0:
                    blocks.append((match.group(1).split(), body[match.end():index]))
                    break
    return blocks


def check_own_503(body, problem=None, retry_after=None):
    """The API site's own 503 (defect R9.2-D2): one handle_errors for status 503 only,
    answering the API's database problem with Retry-After, Cache-Control no-store and the edge headers."""
    if problem is None:
        problem, retry_after = api_database_problem()
    found = []

    def require(condition, detail):
        if not condition:
            found.append(Violation('caddy-edge', detail))

    if problem is None:
        require(False, f'DETAIL or RETRY_AFTER_SECONDS not found in {DATABASE_UNAVAILABILITY.relative_to(ROOT)}')
        return found
    blocks = handle_errors_blocks(body)
    require(sorted(arguments for arguments, _ in blocks) == sorted([['503'], list(OWN_ERROR_STATUSES)]),
            f'handle_errors blocks {[arguments for arguments, _ in blocks]}, expected exactly one for status 503 '
            f'and one for {" ".join(OWN_ERROR_STATUSES)} (Caddy\'s own 503 answers the API\'s database problem; its '
            f'own {", ".join(OWN_ERROR_STATUSES)} keep Caddy\'s answer with the edge headers; no other status is matched)')
    own_errors = [inner for arguments, inner in blocks if arguments == list(OWN_ERROR_STATUSES)]
    if len(own_errors) == 1:
        found += check_own_error_headers(own_errors[0])
    own_503 = [inner for arguments, inner in blocks if arguments == ['503']]
    if len(own_503) != 1:
        return found
    inner = own_503[0]
    expected = dict(OWN_503_HEADERS, **{'Retry-After': str(retry_after)})
    for name, value in expected.items():
        require(re.search(rf'^\s*{re.escape(name)}\s+"{re.escape(value)}"\s*$', inner, re.MULTILINE),
                f'Caddy\'s own 503 does not set {name} "{value}"')
    hsts = re.search(r'Strict-Transport-Security\s+"max-age=(\d+);\s*includeSubDomains"', inner)
    require(hsts and int(hsts.group(1)) >= 31_536_000,
            'Caddy\'s own 503 does not set Strict-Transport-Security (error routes start without the edge headers)')
    require(re.search(r'^\s*-Server\s*$', inner, re.MULTILINE), 'Caddy\'s own 503 does not remove the Server banner')
    responds = re.findall(r'^\s*respond\s+`([^`]*)`\s+(\d{3})\s*$', inner, re.MULTILINE)
    try:
        bodies = [(json.loads(text), int(status)) for text, status in responds]
    except ValueError:
        bodies = []
    require(bodies == [(problem, 503)],
            f'Caddy\'s own 503 does not respond with exactly the API\'s database problem {problem} and status 503')
    return found


def check_own_error_headers(inner):
    """Caddy's own 413, 502 and 504 of the API site (follow-up of R9.2-D2): a route of header directives only, which
    sets the edge headers and removes the Server banner (and sets none), and writes no response of its own,
    so Caddy keeps its status and empty body. The directive scan counts braces per line, also inside quoted
    values; rule caddy-validate's check of the adapted handlers (adapted_own_errors_problems) is exact."""
    found = []

    def require(condition, detail):
        if not condition:
            found.append(Violation('caddy-edge', detail))

    label = f'Caddy\'s own {", ".join(OWN_ERROR_STATUSES)}'
    depth, directives = 0, []
    for line in inner.splitlines():
        words = line.split()
        if not words or words[0].startswith('#'):
            continue
        if depth == 0 and words[0] != '}':
            directives.append(words[0])
        depth += line.count('{') - line.count('}')
    require(directives and set(directives) == {'header'},
            f'{label}: the error route has directives {directives}, expected header directives only '
            '(no respond, error, reverse_proxy or other handler: Caddy keeps its status and empty body)')
    for name, value in OWN_ERROR_HEADERS.items():
        if name == 'Strict-Transport-Security':
            hsts = re.search(r'Strict-Transport-Security\s+"max-age=(\d+);\s*includeSubDomains"', inner)
            require(hsts and int(hsts.group(1)) >= 31_536_000,
                    f'{label} do not set Strict-Transport-Security (error routes start without the edge headers)')
        else:
            require(re.search(rf'^\s*(header\s+)?{re.escape(name)}\s+"{re.escape(value)}"\s*$', inner, re.MULTILINE),
                    f'{label} do not set {name} "{value}"')
    require(re.search(r'^\s*-Server\s*$', inner, re.MULTILINE), f'{label} do not remove the Server banner')
    require(not re.search(r'^\s*(header\s+)?Server\s', inner, re.MULTILINE), f'{label} set a Server header')
    return found


def adapted_error_routes(adapted, host):
    """(problems, {match expressions: [handler, ...]}) of `caddy adapt` JSON: the :443 server must be the
    only one with error routes, and they must be exactly one route for host."""
    servers = (((adapted.get('apps') or {}).get('http') or {}).get('servers') or {})
    with_errors = {name: server for name, server in servers.items() if (server.get('errors') or {}).get('routes')}
    if len(with_errors) != 1 or ':443' not in next(iter(with_errors.values())).get('listen', []):
        return [f'servers with error routes {sorted(with_errors)}, expected only the :443 server'], {}
    routes = next(iter(with_errors.values()))['errors']['routes']
    if len(routes) != 1 or routes[0].get('match') != [{'host': [host]}]:
        return [f'error routes {[route.get("match") for route in routes]}, expected one route for host {host}'], {}

    def walk(node, matches):
        for route in node.get('routes', []):
            current = matches + [match.get('expression') for match in route.get('match', []) if 'expression' in match]
            for handler in route.get('handle', []):
                if handler.get('handler') == 'subroute':
                    yield from walk(handler, current)
                else:
                    yield current, handler

    groups = {}
    for matches, handler in walk({'routes': [dict(routes[0], match=[])]}, []):
        groups.setdefault(tuple(matches), []).append(handler)
    return [], groups


def response_headers_of(handlers):
    """(set, deleted) response headers of the headers handlers among handlers."""
    headers, deleted = {}, set()
    for handler in handlers:
        if handler.get('handler') == 'headers':
            response = handler.get('response') or {}
            headers.update({name: values for name, values in (response.get('set') or {}).items()})
            deleted.update(response.get('delete') or [])
    return headers, deleted


def adapted_own_errors_problems(adapted, host):
    """Problems of `caddy adapt` JSON for Caddy's own 413, 502 and 504 (follow-up of R9.2-D2): their error handlers
    are headers handlers only, which set the edge headers and delete Server."""
    problems, groups = adapted_error_routes(adapted, host)
    if problems:
        return problems
    expression = f'{{http.error.status_code}} in [{", ".join(OWN_ERROR_STATUSES)}]'
    handlers = groups.get((expression,), [])
    kinds = sorted({handler.get('handler') for handler in handlers})
    if kinds != ['headers']:
        return [f'error handlers under {expression}: {kinds}, expected headers handlers only']
    headers, deleted = response_headers_of(handlers)
    wrong = {name: headers.get(name) for name, value in OWN_ERROR_HEADERS.items() if headers.get(name) != [value]}
    if wrong or 'Server' not in deleted or 'Server' in headers:
        return [f'own {", ".join(OWN_ERROR_STATUSES)} headers differ: {wrong}, Server deleted: {"Server" in deleted}, '
                f'set: {"Server" in headers}']
    return []


def adapted_own_503_problems(adapted, host, problem, retry_after):
    """Problems of `caddy adapt` JSON for the own 503: the :443 server's error routes are exactly one
    route for host, whose handlers run under status 503 or Caddy's own 413, 502 and 504 only; the 503's
    carry the problem body, its headers and the edge headers (adapted_own_errors_problems checks the
    others), and the global loggers take the error namespace as check_global_options requires."""
    problems, groups = adapted_error_routes(adapted, host)
    if problems:
        return problems
    expected_expressions = sorted([('{http.error.status_code} in [503]',),
                                   (f'{{http.error.status_code}} in [{", ".join(OWN_ERROR_STATUSES)}]',)])
    if sorted(groups) != expected_expressions:
        problems.append(f'error handlers run under {sorted(groups)}, expected only {expected_expressions}')
    handlers = groups.get(('{http.error.status_code} in [503]',), [])
    responses = [handler for handler in handlers if handler.get('handler') == 'static_response']
    try:
        bodies = [(json.loads(handler.get('body', '')), handler.get('status_code')) for handler in responses]
    except ValueError:
        bodies = []
    if bodies not in ([(problem, 503)], [(problem, '503')]):
        problems.append(f'static responses {bodies}, expected the API\'s database problem with status 503')
    headers, deleted = response_headers_of(handlers)
    expected = dict(OWN_503_HEADERS, **{'Retry-After': str(retry_after),
                                        'Strict-Transport-Security': 'max-age=31536000; includeSubDomains'})
    wrong = {name: headers.get(name) for name, value in expected.items() if headers.get(name) != [value]}
    if wrong or 'Server' not in deleted or 'Server' in headers:
        problems.append(f'own 503 headers differ: {wrong}, Server deleted: {"Server" in deleted}, set: {"Server" in headers}')
    logs = ((adapted.get('logging') or {}).get('logs') or {})
    error_logs = [name for name, log in logs.items()
                  if ERROR_LOGGER_NAMESPACE in (log.get('include') or []) and log.get('level') == 'DEBUG']
    default = logs.get('default') or {}
    if len(error_logs) != 1 or ERROR_LOGGER_NAMESPACE not in (default.get('exclude') or []):
        problems.append(f'loggers taking {ERROR_LOGGER_NAMESPACE} at DEBUG {error_logs}, default excludes it: '
                        f'{ERROR_LOGGER_NAMESPACE in (default.get("exclude") or [])}')
    return problems


def check_api_site(body):
    """Edge rules of the API site (remediation step R8.3), on its lines with imports inlined."""
    found = []

    def require(condition, detail):
        if not condition:
            found.append(Violation('caddy-edge', detail))

    matchers = {name: paths.split() for name, paths in re.findall(r'@(\w+)\s+path\s+([^\n{]+)', body)}
    blocked = [name for name, paths in matchers.items()
               if '/actuator/*' in paths and '/actuator' in paths
               and re.search(rf'^\s*respond\s+@{name}\s+404\s*$', body, re.MULTILINE)]
    require(blocked, 'no "respond @<matcher> 404" for a path matcher covering /actuator and /actuator/*')
    plain_console = [name for name, paths in matchers.items()
                     if any(path.startswith('/v1/console') for path in paths)]
    require(not plain_console,
            f'console matcher @{", @".join(plain_console)} uses path, which compares the path as sent '
            f'and lets /v1;x/console/me through; use path_regexp {CONSOLE_PATH_REGEXP}')
    console = [name for name, expression in
               re.findall(r'@(\w+)\s+path_regexp\s+(?:\w+\s+)?(\S+)\s*$', body, re.MULTILINE)
               if expression == CONSOLE_PATH_REGEXP
               and re.search(rf'^\s*respond\s+@{name}\s+404\s*$', body, re.MULTILINE)]
    require(console, f'no "respond @<matcher> 404" for a path_regexp matcher {CONSOLE_PATH_REGEXP} '
                     '(the console API is for the BFF on the internal network only)')
    hsts = re.search(r'Strict-Transport-Security\s+"?max-age=(\d+)', body)
    require(hsts and int(hsts.group(1)) >= 31_536_000, 'no Strict-Transport-Security with max-age >= 31536000')
    require(re.search(r'X-Content-Type-Options\s+"?nosniff', body), 'no X-Content-Type-Options nosniff')
    require(re.search(r'Referrer-Policy\s+"?no-referrer', body), 'no Referrer-Policy no-referrer')
    require(re.search(r'^\s*-Server\s*$', body, re.MULTILINE), 'the Server banner is not removed')
    cap = re.search(r'request_body\s*\{[^}]*max_size\s+(\S+)', body)
    size = size_bytes(cap.group(1)) if cap else None
    require(size is not None and APPLICATION_BODY_CAP <= size <= 1024 ** 2,
            f'request_body max_size must lie between the application cap ({APPLICATION_BODY_CAP} bytes) and 1MB')
    upstreams = re.findall(r'reverse_proxy\s+([^\s{]+)', body)
    require(upstreams == ['backend:8080'], f'reverse_proxy upstreams {upstreams}, expected only backend:8080')
    for header in ('X-Forwarded-Prefix', 'Forwarded'):
        require(re.search(rf'header_up\s+-{header}\s*$', body, re.MULTILINE),
                f'client {header} is not removed before proxying')
    require(any(caddy_redacts_secrets(block) for block in log_filter_blocks(body)),
            'the site log does not redact X-Api-Key and credentials')
    found += check_own_503(body)
    return found


def check_auth_site(lines):
    """The sign-in site of step A.1 (G.2): the shared edge headers and log, only /realms/hookrelay/*
    and /resources/* proxied to Keycloak's HTTP listener, and a final 404 for everything else."""
    found = []

    def require(condition, detail):
        if not condition:
            found.append(Violation('caddy-auth-site', detail))

    body = '\n'.join(lines)
    hsts = re.search(r'Strict-Transport-Security\s+"max-age=(\d+);\s*includeSubDomains"', body)
    require(hsts and int(hsts.group(1)) >= 31_536_000,
            'no Strict-Transport-Security with max-age >= 31536000 and includeSubDomains')
    require(re.search(r'X-Content-Type-Options\s+"?nosniff', body), 'no X-Content-Type-Options nosniff')
    require(re.search(r'Referrer-Policy\s+"?no-referrer"?\s*$', body, re.MULTILINE), 'no Referrer-Policy no-referrer')
    for banner in ('Server', 'Via'):
        require(re.search(rf'^\s*-{banner}\s*$', body, re.MULTILINE), f'the {banner} header is not removed')
    require(any(caddy_redacts_secrets(block) and re.search(r'resp_headers>Set-Cookie\s+delete\b', block)
                for block in log_filter_blocks(body)),
            'the access log does not delete credential headers and Keycloak\'s Set-Cookie values')
    require(any(re.search(r'resp_headers>Location\s+delete\b', block) for block in log_filter_blocks(body)),
            'the access log does not delete the Location header (Keycloak\'s redirect to the dashboard\'s callback '
            'carries the authorization code; FRONTEND_PLAN F.3)')
    require(any(caddy_redacts_query(block) for block in log_filter_blocks(body)),
            f'the access log does not replace the query values {", ".join(REDACTED_QUERY_KEYS)}')
    cap = re.search(r'request_body\s*\{[^}]*max_size\s+(\S+)', body)
    size = size_bytes(cap.group(1)) if cap else None
    require(size is not None and size <= 1024 ** 2, 'request_body max_size is missing or above 1MB')
    upstreams = re.findall(r'reverse_proxy\s+([^\s{]+)', body)
    require(upstreams == ['172.30.0.30:8080'],
            f'reverse_proxy upstreams {upstreams}, expected only Keycloak\'s HTTP listener 172.30.0.30:8080')
    items = caddy_items(lines)
    require(not [head for head, _ in items if head.split()[0] in ('reverse_proxy', 'route', 'handle_path', 'rewrite', 'uri')],
            'a reverse_proxy, route or rewrite outside the two handle blocks')
    matchers = {name: sorted(paths.split()) for name, paths in re.findall(r'^\s*@(\w+)\s+path\s+([^\n{]+?)\s*$', body, re.MULTILINE)}
    handles = [(head.split()[1:], inner) for head, inner in items if inner is not None and head.split()[0] == 'handle']
    matched = [(arguments[0][1:], inner) for arguments, inner in handles if len(arguments) == 1 and arguments[0].startswith('@')]
    catch_all = [inner for arguments, inner in handles if not arguments]
    require(len(matched) == 1 and matchers.get(matched[0][0]) == ['/realms/hookrelay/*', '/resources/*']
            and re.findall(r'reverse_proxy\s+([^\s{]+)', '\n'.join(matched[0][1])) == ['172.30.0.30:8080'],
            'Keycloak is not proxied in exactly one handle of path /realms/hookrelay/* /resources/*')
    require(len(handles) == 2 and len(catch_all) == 1
            and [line.strip() for line in catch_all[0] if line.strip()] == ['respond 404'],
            'no final "handle { respond 404 }": /admin/*, /realms/master/*, /metrics and /health would reach Keycloak')
    proxied = '\n'.join(matched[0][1]) if matched else ''
    # PR #48 review, comment 24: the realm's client registration answers 404 before the proxy.
    registration = re.search(rf'^\s*@(\w+)\s+path_regexp\s+(?:\w+\s+)?{re.escape(CLIENT_REGISTRATION_REGEXP)}\s*$',
                             proxied, re.MULTILINE)
    require(registration and re.search(rf'^\s*respond\s+@{registration.group(1)}\s+404\s*$', proxied, re.MULTILINE),
            f'the proxied handle does not answer 404 for path_regexp {CLIENT_REGISTRATION_REGEXP} '
            '(Keycloak\'s client registration would be public)')
    for header in ('X-Forwarded-Prefix', 'X-Forwarded-Port', 'Forwarded'):
        require(re.search(rf'header_up\s+-{header}\s*$', proxied, re.MULTILINE),
                f'client {header} is not removed before proxying to Keycloak')
    return found


# Query values of the dashboard's sign-in callback that its access log deletes (F.3 H.3).
DASHBOARD_REDACTED_QUERY_KEYS = ('code', 'state', 'session_state', 'iss')
# The default (error) logger of both Caddyfiles redacts the union of both sites' query values.
ERROR_LOG_QUERY_KEYS = tuple(dict.fromkeys(DASHBOARD_REDACTED_QUERY_KEYS + REDACTED_QUERY_KEYS))
DASHBOARD_FORWARDED_HEADERS = ('X-Forwarded-Prefix', 'X-Forwarded-Port', 'X-Forwarded-Ssl', 'X-Real-IP', 'Forwarded')
# The invitation stash's body limit (frontend/src/server/invitations/stash.ts STASH_MAX_BODY_BYTES).
STASH_MAX_BODY_BYTES = 1024


def check_dashboard_site(lines):
    """The dashboard site of FRONTEND_PLAN step F.3 (H.3), on its lines with imports inlined."""
    found = []

    def require(condition, detail):
        if not condition:
            found.append(Violation('caddy-dashboard-site', detail))

    body = '\n'.join(lines)
    hsts = re.search(r'Strict-Transport-Security\s+"max-age=(\d+);\s*includeSubDomains"', body)
    require(hsts and int(hsts.group(1)) >= 31_536_000,
            'no Strict-Transport-Security with max-age >= 31536000 and includeSubDomains')
    require(re.search(r'X-Content-Type-Options\s+"?nosniff', body), 'no X-Content-Type-Options nosniff')
    policies = re.findall(r'Referrer-Policy\s+"?([A-Za-z-]+)"?', body)
    require(policies == ['same-origin'],
            f'Referrer-Policy values {policies}, expected exactly same-origin (no-referrer makes the dashboard\'s own '
            'form posts send Origin: null, decision D-F13)')
    for banner in ('Server', 'Via'):
        require(re.search(rf'^\s*-{banner}\s*$', body, re.MULTILINE), f'the {banner} header is not removed')
    cap = re.search(r'request_body\s*\{[^}]*max_size\s+(\S+)', body)
    size = size_bytes(cap.group(1)) if cap else None
    require(size is not None and size <= 1024 ** 2, 'request_body max_size is missing or above 1MB')
    # F.4 review S1: Next.js reads a request body for proxy.ts before any route handler, so the
    # invitation stash's 1 KiB limit (F.4 H.2) holds only at the edge.
    stash = re.search(r'^\s*request_body\s+/invitations/stash\*\s*\{[^}]*max_size\s+(\S+)', body, re.MULTILINE)
    stash_size = size_bytes(stash.group(1)) if stash else None
    require(stash_size is not None and stash_size <= STASH_MAX_BODY_BYTES,
            f'no request_body /invitations/stash* with max_size at most 1KiB (the stash\'s limit; Next.js buffers a '
            'body for the proxy before the route handler reads it)')
    upstreams = re.findall(r'reverse_proxy\s+([^\s{]+)', body)
    require(upstreams == ['frontend:3000'], f'reverse_proxy upstreams {upstreams}, expected only frontend:3000')
    require(re.search(r'^\s*health_uri\s+/healthz\s*$', body, re.MULTILINE),
            'the proxy has no active health check of /healthz')
    for header in DASHBOARD_FORWARDED_HEADERS:
        require(re.search(rf'header_up\s+-{header}\s*$', body, re.MULTILINE),
                f'client {header} is not removed before proxying to the dashboard')
    blocks = log_filter_blocks(body)
    require(len(blocks) == 1, f'{len(blocks)} log blocks, expected exactly one (the site\'s own, never edge-log)')
    block = blocks[0] if blocks else ''
    require(caddy_redacts_secrets(block), 'the access log does not delete X-Api-Key and the credential headers')
    for field in ('resp_headers>Set-Cookie', 'resp_headers>Location', 'resp_headers>X-Action-Redirect',
                  'request>headers>Referer'):
        require(re.search(rf'{re.escape(field)}\s+delete\b', block),
                f'the access log does not delete {field} (session cookies, the redirects\' state, nonce and '
                'ID-token hint, also in a Server Action\'s redirect; FRONTEND_PLAN F.3 and F.7)')
    query = re.search(r'request>uri\s+query\s*\{([^}]*)\}', block)
    deleted = re.findall(r'^\s*delete\s+(\S+)\s*$', query.group(1), re.MULTILINE) if query else []
    missing = [key for key in DASHBOARD_REDACTED_QUERY_KEYS if key not in deleted]
    require(not missing, f'the access log does not delete the callback\'s query values {missing}')
    return found


def check_caddyfile(text, read=None):
    """Edge rules of a production Caddyfile; read(path) returns an imported file's text."""
    config = parse_caddyfile(text, read)
    found = [Violation('caddy-structure', problem) for problem in config.problems]
    found += check_global_options('\n'.join(config.global_block))
    if API_SITE in config.sites:
        found += check_api_site('\n'.join(config.sites[API_SITE]))
    else:
        found.append(Violation('caddy-edge', f'no site {API_SITE}'))
    if AUTH_SITE in config.sites:
        found += check_auth_site(config.sites[AUTH_SITE])
    else:
        found.append(Violation('caddy-auth-site', f'no site {AUTH_SITE}'))
    if DASHBOARD_SITE in config.sites:
        found += check_dashboard_site(config.sites[DASHBOARD_SITE])
    else:
        found.append(Violation('caddy-dashboard-site', f'no site {DASHBOARD_SITE}'))
    for address in sorted(set(config.sites) - {API_SITE, AUTH_SITE, DASHBOARD_SITE}):
        found.append(Violation('caddy-edge', f'unexpected site {address}'))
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


def check_caddy_structure(caddyfiles, files):
    """The snippet structure of Section 5.3: caddyfiles maps Caddyfile and Caddyfile.smoke to their
    text, files maps the imported files (relative to /etc/caddy) to theirs. Each Caddyfile imports
    the snippets file once at the top level and each site file inside its site; the snippets file
    defines exactly the three edge snippets (edge-headers without Referrer-Policy); both site files
    import edge-headers and edge-log, and every reverse_proxy imports edge-proxy-headers."""
    found = []

    def problem(detail):
        found.append(Violation('caddy-structure', detail))

    for name, text in caddyfiles.items():
        items = caddy_items(strip_comments(text).splitlines())
        top = [head for head, body in items if body is None]
        if top.count(f'import /etc/caddy/{SNIPPETS_FILE}') != 1:
            problem(f'{name} does not import /etc/caddy/{SNIPPETS_FILE} exactly once at the top level')
        sites = {head: body for head, body in items if body is not None and head}
        for site, file in ((API_SITE, SITE_SNIPPET), (AUTH_SITE, AUTH_SITE_FILE), (DASHBOARD_SITE, DASHBOARD_SITE_FILE)):
            lines = [line.strip() for line in sites.get(site) or []]
            if f'import /etc/caddy/{file}' not in lines:
                problem(f'{name} site {site} does not import /etc/caddy/{file}')
        dashboard = [line.strip() for line in sites.get(DASHBOARD_SITE) or []]
        for file in (SITE_SNIPPET, AUTH_SITE_FILE):
            if f'import /etc/caddy/{file}' in dashboard:
                problem(f'{name} site {DASHBOARD_SITE} imports /etc/caddy/{file}; the dashboard has its own headers and log')
        for site, body in sites.items():
            if any(SNIPPETS_FILE in line for line in body):
                problem(f'{name} imports the snippets file inside site {site}; snippets are valid only at the top level')
    snippets_text = files.get(SNIPPETS_FILE, '')
    items = caddy_items(strip_comments(snippets_text).splitlines())
    defined = {head[1:-1]: body for head, body in items if body is not None and SNIPPET_HEAD.fullmatch(head)}
    if sorted(defined) != sorted(EDGE_SNIPPETS) or len(items) != len(EDGE_SNIPPETS):
        problem(f'{SNIPPETS_FILE} defines {sorted(defined)} and {len(items) - len(defined)} other item(s), '
                f'expected exactly {list(EDGE_SNIPPETS)}')
    if any('Referrer-Policy' in line for line in defined.get('edge-headers') or []):
        problem('edge-headers sets Referrer-Policy; it is per site (no-referrer for API and sign-in, same-origin for the dashboard)')
    proxy_headers = ' '.join(defined.get('edge-proxy-headers') or [])
    for header in ('X-Forwarded-Prefix', 'X-Forwarded-Port', 'X-Forwarded-Ssl', 'X-Real-IP', 'Forwarded'):
        if not re.search(rf'header_up\s+-{header}(\s|$)', proxy_headers):
            problem(f'edge-proxy-headers does not remove {header}')
    edge_log = log_filter_blocks('\n'.join(defined.get('edge-log') or []))
    if not any(caddy_redacts_secrets(block) for block in edge_log):
        problem('edge-log does not redact X-Api-Key and credentials')
    if not any(caddy_redacts_query(block) for block in edge_log):
        problem(f'edge-log does not replace the query values {", ".join(REDACTED_QUERY_KEYS)}')
    if not any(re.search(r'resp_headers>Location\s+delete\b', block) for block in edge_log):
        problem('edge-log does not delete the Location header (Keycloak\'s redirect after the sign-in form '
                'and to the dashboard\'s callback carries the authorization code and state)')
    for file in (SITE_SNIPPET, AUTH_SITE_FILE):
        lines = strip_comments(files.get(file, '')).splitlines()
        stripped = [line.strip() for line in lines]
        for snippet in ('edge-headers', 'edge-log'):
            if f'import {snippet}' not in [head for head, body in caddy_items(lines) if body is None]:
                problem(f'{file} does not import {snippet} at its top level')
        for head, body in caddy_items(lines):
            if head.startswith('handle'):
                body_items = caddy_items(body)
            else:
                body_items = [(head, body)]
            for inner_head, inner in body_items:
                if inner_head.startswith('reverse_proxy') and 'import edge-proxy-headers' not in [l.strip() for l in inner or []]:
                    problem(f'{file}: {inner_head} does not import edge-proxy-headers')
        if any(opens_block(line) and SNIPPET_HEAD.fullmatch(line[:-1].strip()) for line in stripped if line):
            problem(f'{file} defines a snippet; snippets live in {SNIPPETS_FILE}')
    # The dashboard site (F.3 H.3): edge-headers and edge-proxy-headers, its own single log, never
    # edge-log (a second logger) nor another site's file.
    lines = strip_comments(files.get(DASHBOARD_SITE_FILE, '')).splitlines()
    top = [head for head, body in caddy_items(lines) if body is None]
    if 'import edge-headers' not in top:
        problem(f'{DASHBOARD_SITE_FILE} does not import edge-headers at its top level')
    for refused in ('import edge-log', f'import /etc/caddy/{SITE_SNIPPET}', f'import /etc/caddy/{AUTH_SITE_FILE}'):
        if any(line.strip() == refused for line in lines):
            problem(f'{DASHBOARD_SITE_FILE} must not use "{refused}": it defines its own headers and its one access log')
    for head, body in caddy_items(lines):
        if head.startswith('reverse_proxy') and 'import edge-proxy-headers' not in [line.strip() for line in body or []]:
            problem(f'{DASHBOARD_SITE_FILE}: {head} does not import edge-proxy-headers')
    if any(opens_block(line.strip()) and SNIPPET_HEAD.fullmatch(line.strip()[:-1].strip()) for line in lines if line.strip()):
        problem(f'{DASHBOARD_SITE_FILE} defines a snippet; snippets live in {SNIPPETS_FILE}')
    return found


# The Caddy services' CPU cap: below the 40 % base (0.8 vCPU) of the hosts' Standard_B2s_v2, so a saturated
# edge cannot spend the CPU credits the rest of the host needs.
CADDY_MAX_CPUS = 0.5


def caddy_cpu_problem(service):
    """Why the Caddy service has no CPU cap of more than 0 and at most CADDY_MAX_CPUS, or None. The cap
    confines a CPU-exhaustion attack on the public TLS handshake to the edge (deploy/trivyignore.yaml,
    CVE-2026-97044: Caddy 2.11.9 remains exposed to a public-edge availability issue), so
    the services behind it keep their CPU."""
    problem = cpu_limit_problem(service, CADDY_MAX_CPUS)
    return f'caddy {problem} (CVE-2026-97044 compensating control)' if problem else None


def check_caddy_cpu(config):
    problem = caddy_cpu_problem(config.get('services', {}).get('caddy') or {})
    return [Violation('caddy-edge', problem)] if problem else []


def check_caddy_mounts(config):
    """Every file the Caddyfiles import is bind-mounted read-only into caddy at /etc/caddy/<file>."""
    caddy = config.get('services', {}).get('caddy') or {}
    mounts = {volume.get('target'): volume for volume in caddy.get('volumes') or []}
    found = []
    for file in CADDY_FILES:
        volume = mounts.get(f'/etc/caddy/{file}')
        source = str((volume or {}).get('source', ''))
        if volume is None or not volume.get('read_only') or not source.endswith(f'caddy/{file}'):
            found.append(Violation('caddy-structure', f'caddy does not mount deploy/caddy/{file} read-only at /etc/caddy/{file}'))
    return found


# ==================== EGRESS POLICY ====================

def nft_block(text, kind, name):
    """The body of the first `<kind> <name> {` block of text, up to its own closing brace (braces of
    nested blocks counted), or ''."""
    match = re.search(rf'(?:^|\s){kind}\s+{re.escape(name)}\s*\{{', text)
    if not match:
        return ''
    depth, start = 1, match.end()
    for index in range(start, len(text)):
        if text[index] == '{':
            depth += 1
        elif text[index] == '}':
            depth -= 1
            if depth == 0:
                return text[start:index]
    return text[start:]


def nft_set(text, name):
    """The elements of set name, read within that set's own block only (CodeRabbit review of PR #95,
    comment 4897865887: an empty set must not read the next declaration's elements)."""
    match = re.search(r'elements\s*=\s*\{([^}]*)\}', nft_block(strip_comments(text), 'set', name))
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
    require(any(is_inbound_drop(rule, 'hr-backup') for rule in chain_rules(text, 'forward')),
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
    # PR #48 review, comment 4: the loader writes the file's digest into this marker, and deploy.sh
    # refuses a host whose loaded table carries another; a bridge without a chain is dropped last.
    require(text.count(POLICY_MARKER) == 1 and re.search(rf'^\s*comment\s+"{re.escape(POLICY_MARKER)}"\s*$', text, re.MULTILINE),
            f'the table does not carry the version marker comment "{POLICY_MARKER}" exactly once')
    rules = chain_rules(text, 'forward')
    require(rules and rules[-1] == UNKNOWN_BRIDGE_RULE,
            f'the forward chain does not end with "{UNKNOWN_BRIDGE_RULE}" (a bridge without a chain would be unfiltered)')
    require(not [rule for rule in rules[:-1] if rule.startswith('iifname "hr-*"') and not rule.startswith('iifname "hr-*" limit ')],
            'a catch-all for hr-* bridges precedes the forward chain\'s last rule')
    found.extend(check_policy_structure(text))
    found.extend(check_edge_admission(text))
    found.extend(check_keycloak_policy(text))
    found.extend(check_frontend_policy(text))
    found.extend(check_monitoring_policy(text))
    return found


# The policy's only base chains (re-review of the rebased PR #95, finding L5): any other hook, an earlier
# priority, a second table or chain of the same name, untracked traffic or a flowtable would let packets
# pass around the forward chain's drops (an untracked packet never matches "ct state new").
BASE_CHAINS = {'forward': ('filter', 'forward', '-10', 'accept'), 'input': ('filter', 'input', '0', 'drop')}
POLICY_TABLE = ('inet', 'hookrelay_egress')
# The file's only top-level statements (final re-review of PR #95, M2): create the table, delete it, and
# define it again, so that one `nft -f` transaction replaces it atomically. Any other command outside the
# block (insert rule, add rule, add chain, delete element, flush ...) would change the loaded policy past
# every check of the block, and include or define could bring in text that no check reads.
TOP_LEVEL_STATEMENTS = ['table inet hookrelay_egress', 'delete table inet hookrelay_egress',
                        'table inet hookrelay_egress {...}']


def top_level_statements(text):
    """The statements of the policy file outside any block, comments removed, whitespace normalised,
    and each block shown as {...}. A backslash at the end of a line continues it, as nft reads it; a
    newline or a semicolon outside quotes and braces ends a statement."""
    body = strip_comments(text).replace('\\\n', ' ')
    statements, current, depth, quoted = [], [], 0, False
    for char in body + '\n':
        if char == '"':
            quoted = not quoted
        elif not quoted and char == '{':
            depth += 1
            if depth == 1:
                current.append('{...}')
            continue
        elif not quoted and char == '}':
            depth = max(depth - 1, 0)
            continue
        if depth:
            continue
        if not quoted and char in '\n;':
            statement = ' '.join(''.join(current).split())
            if statement:
                statements.append(statement)
            current = []
        else:
            current.append(char)
    return statements


def check_policy_structure(text):
    """The file holds exactly one table block, inet hookrelay_egress (besides its create and delete
    statements); every chain name occurs once; the base chains are exactly forward (filter, priority -10,
    policy accept) and input (filter, priority 0, policy drop); and nothing anywhere uses notrack or a
    flowtable."""
    found = []
    body = strip_comments(text)
    outside = top_level_statements(text)
    if outside != TOP_LEVEL_STATEMENTS:
        found.append(Violation('egress-policy', f'the statements outside the table block are {outside}, expected exactly '
                               f'{TOP_LEVEL_STATEMENTS}: any other command changes the loaded policy past the checks'))
    unquoted = re.sub(r'"[^"\n]*"', '""', body)
    directives = sorted(set(re.findall(r'(?<![\w-])(include|define|redefine|undefine)(?![\w-])', unquoted)))
    if directives:
        found.append(Violation('egress-policy', f'the policy uses {directives}: text from elsewhere, or a variable, that no check reads'))
    statements = re.findall(r'^\s*(?:(add|create|delete)\s+)?table\s+(\S+)\s+([^\s{]+)\s*(\{)?', body, re.MULTILINE)
    blocks = [(family, name) for _, family, name, brace in statements if brace]
    if blocks != [POLICY_TABLE]:
        found.append(Violation('egress-policy', f'the file must hold exactly one table block, {" ".join(POLICY_TABLE)}; it holds {blocks}'))
    others = sorted({(family, name) for _, family, name, _ in statements} - {POLICY_TABLE})
    if others:
        found.append(Violation('egress-policy', f'the file names other tables: {others}'))
    chains = re.findall(r'^\s*chain\s+(\S+)\s*\{', body, re.MULTILINE)
    repeated = sorted({name for name in chains if chains.count(name) > 1})
    if repeated:
        found.append(Violation('egress-policy', f'chains defined more than once: {repeated}'))
    bases = {}
    for name in dict.fromkeys(chains):
        for rule in chain_rules(text, name):
            if re.search(r'\bhook\b', rule) or rule.startswith('type '):
                hook = re.fullmatch(r'type (\S+) hook (\S+) priority (-?\w+); policy (\w+);', rule)
                bases.setdefault(name, []).append(hook.groups() if hook else rule)
    expected = {name: [spec] for name, spec in BASE_CHAINS.items()}
    if bases != expected:
        found.append(Violation('egress-policy', f'the base chains are {bases}, expected exactly {expected}'))
    if re.search(r'\bnotrack\b', body):
        found.append(Violation('egress-policy', 'the policy uses notrack: untracked packets never match the "ct state new" drops'))
    if re.search(r'\bflowtable\b', body):
        found.append(Violation('egress-policy', 'the policy defines a flowtable: offloaded connections bypass the forward chain'))
    return found


def chain_rules(text, name):
    """The rules of a chain, one per line, with whitespace normalised."""
    return [' '.join(line.split()) for line in nft_chain(text, name).splitlines() if line.strip()]


# The policy's version marker (the loader replaces the placeholder) and the forward chain's last rule.
POLICY_MARKER = 'hookrelay-egress-policy sha256:@POLICY_SHA256@'
UNKNOWN_BRIDGE_RULE = 'iifname "hr-*" counter name "unknown_bridge_denied" drop'
OBS_INBOUND_DROP = 'oifname "hr-obs" iifname != "hr-obs" ct state new counter name "obs_denied" drop'
# Bridges whose inbound drop may exempt the bridge itself (iifname != "<bridge>"): those whose containers
# open connections to each other and whose own chain comes after the drop. Only hr-obs needs it (Prometheus
# to Alertmanager, Grafana to Prometheus); hr-restore's own chain comes before its drop instead, and every
# other public-range bridge has one member.
SELF_EXEMPT_BRIDGES = frozenset({'hr-obs'})


def is_inbound_drop(rule, bridge):
    """rule is exactly the inbound drop of bridge: every new connection whose output interface is the
    bridge is counted and dropped, with nothing narrowing it (no port, address or other interface), and
    at most the bridge itself exempted, for SELF_EXEMPT_BRIDGES only."""
    name = re.escape(bridge)
    exempt = f'(?:iifname != "{name}" )?' if bridge in SELF_EXEMPT_BRIDGES else ''
    return re.fullmatch(rf'oifname "{name}" {exempt}ct state new counter name "[a-z_]+" drop', rule) is not None
KEYCLOAK_EDGE_RULE = 'ip saddr { 172.30.0.10, 172.30.0.20, 172.30.0.40 } ip daddr 172.30.0.30 tcp dport 8080 accept'
KEYCLOAK_DATA_RULE = 'ip saddr 172.29.0.12 ip daddr 172.29.0.10 tcp dport 5432 accept'
# FRONTEND_PLAN step F.3 (H.4): Caddy to the dashboard, the dashboard to the backend's API listener.
FRONTEND_EDGE_RULES = ('ip saddr 172.30.0.10 ip daddr 172.30.0.40 tcp dport 3000 accept',
                       'ip saddr 172.30.0.40 ip daddr 172.30.0.20 tcp dport 8080 accept')


def check_frontend_policy(text):
    """Step F.3 (H.4): on edge the dashboard (172.30.0.40) has exactly three flows, Caddy to its
    listener 3000, and it to the backend's API listener 8080 and (A.1's rule) Keycloak's 8080; never
    the management ports 9090 or 9000."""
    edge = chain_rules(text, 'from_edge')
    found = [Violation('egress-policy', f'from_edge lacks "{rule}"') for rule in FRONTEND_EDGE_RULES if rule not in edge]
    accepted = [rule for rule in edge if rule.endswith('accept') and '172.30.0.40' in rule]
    expected = sorted((KEYCLOAK_EDGE_RULE,) + FRONTEND_EDGE_RULES)
    if sorted(accepted) != expected:
        found.append(Violation('egress-policy', f'from_edge accepts these flows of the dashboard 172.30.0.40: {accepted}; '
                                                f'expected exactly {expected}'))
    return found


def check_monitoring_policy(text):
    """ADR-040: Prometheus opens only the backend's 9090 on edge and RabbitMQ's 15692 on data; on obs only
    Prometheus to Alertmanager's 9093 and Grafana to Prometheus's 9090; Alertmanager's alert-egress
    reaches only the loader's SMTP relay set on one port and, with the dead man's switch, TCP 443
    (nothing in the file itself for either), never a special-purpose or platform address, no IPv6, and
    no new connection enters that bridge."""
    found = []

    def require(condition, detail):
        if not condition:
            found.append(Violation('egress-policy', detail))

    def flow_rule(flow):
        return f'ip saddr {flow[0]} ip daddr {flow[1]} tcp dport {flow[2]} accept'

    edge, data = chain_rules(text, 'from_edge'), chain_rules(text, 'from_data')
    for chain, rules, flow, address in (('from_edge', edge, PROMETHEUS_BACKEND_SCRAPE, PROMETHEUS_BACKEND_SCRAPE[0]),
                                        ('from_data', data, PROMETHEUS_RABBITMQ_SCRAPE, PROMETHEUS_RABBITMQ_SCRAPE[0])):
        accepted = [rule for rule in rules if rule.endswith('accept') and re.search(rf'\b{re.escape(address)}\b', rule)]
        require(accepted == [flow_rule(flow)], f'{chain} accepts these flows of Prometheus {address}: {accepted}; '
                                               f'expected exactly "{flow_rule(flow)}"')
    monitoring_addresses = {address for name in ('alertmanager', 'grafana') for address in ADDRESSES[name].values()}
    for chain in ('from_edge', 'from_data', 'from_egress', 'from_backup', 'from_kc_egress', 'from_ingress'):
        leaked = [rule for rule in chain_rules(text, chain) if rule.endswith('accept')
                  and any(re.search(rf'\b{re.escape(address)}\b', rule) for address in monitoring_addresses)]
        require(not leaked, f'{chain} accepts flows of Alertmanager or Grafana: {leaked}')
    forward = chain_rules(text, 'forward')
    for rule in ('iifname "hr-obs" jump from_obs', 'iifname "hr-alert-egress" jump from_alert_egress'):
        require(rule in forward, f'the forward chain lacks "{rule}"')
    require(any(is_inbound_drop(rule, 'hr-alert-egress') for rule in forward),
            'new inbound connections into hr-alert-egress are not dropped')
    # hr-obs is internal, but its subnet is public space: new connections from another bridge are dropped,
    # while its own containers' traffic (Prometheus to Alertmanager, Grafana to Prometheus) passes to
    # from_obs. (The place of both drops is check_inbound_drop_order's.)
    require(OBS_INBOUND_DROP in forward, f'the forward chain lacks "{OBS_INBOUND_DROP}"')
    obs = chain_rules(text, 'from_obs')
    require(obs and re.match(r'^meta nfproto ipv6\b.*\bdrop$', obs[0]), 'IPv6 on hr-obs is not dropped first')
    accepted = sorted(rule for rule in obs if rule.endswith('accept') and not rule.startswith('ct state'))
    expected = sorted(flow_rule(flow) for flow in (PROMETHEUS_TO_ALERTMANAGER, GRAFANA_TO_PROMETHEUS))
    require(accepted == expected, f'from_obs accepts {accepted}, expected exactly {expected}')
    require(obs and obs[-1].endswith('drop'), 'the obs chain does not end with a drop')
    alert = chain_rules(text, 'from_alert_egress')
    require(alert and re.match(r'^meta nfproto ipv6\b.*\bdrop$', alert[0]), 'IPv6 from hr-alert-egress is not dropped first')
    source = ADDRESSES['alertmanager']['alert-egress']
    require(any(re.match(rf'^ip saddr != {re.escape(source)}\b.*\bdrop$', rule) for rule in alert),
            f'from_alert_egress does not restrict the source to Alertmanager {source}')
    jumps = {chain: next((index for index, rule in enumerate(alert) if rule == f'jump {chain}'), None)
             for chain in ('alert_smtp_targets', 'alert_heartbeat_targets')}
    for chain, jump in jumps.items():
        require(jump is not None, f'from_alert_egress does not jump to {chain}')
    for name in ('bogons_v4', 'platform_v4'):
        position = next((index for index, rule in enumerate(alert) if re.match(rf'^ip daddr @{name}\b.*\bdrop$', rule)), None)
        require(position is not None and None not in jumps.values() and position < min(jumps.values()),
                f'from_alert_egress does not drop @{name} before the SMTP relay and heartbeat targets')
    require(not [rule for rule in alert if re.search(r'\bdport\b', rule) and rule.endswith('accept')
                 and not rule.startswith('ip daddr @dns_resolvers_v4')],
            'from_alert_egress accepts a port itself; only alert_smtp_targets and alert_heartbeat_targets '
            '(filled by the loader) may')
    require(alert and alert[-1].endswith('drop'), 'the alert-egress chain does not end with a drop')
    require(chain_rules(text, 'alert_smtp_targets') == [] and re.search(r'chain\s+alert_smtp_targets\s*\{', text),
            'chain alert_smtp_targets must exist and be empty in the file (the loader fills it from egress.conf)')
    require(chain_rules(text, 'alert_heartbeat_targets') == [] and re.search(r'chain\s+alert_heartbeat_targets\s*\{', text),
            'chain alert_heartbeat_targets must exist and be empty in the file (the loader fills it from egress.conf)')
    require(re.search(r'set\s+alert_smtp_v4\s*\{[^}]*type\s+ipv4_addr', text) and not nft_set(text, 'alert_smtp_v4'),
            'set alert_smtp_v4 must exist, IPv4, and be empty in the file (the loader fills it)')
    return found


def check_keycloak_policy(text):
    """Step A.1 (G.3): on edge only Caddy, the backend and the frontend reach Keycloak, on 8080 only
    (never the management port 9000); on data Keycloak reaches PostgreSQL only; kc-egress lets Keycloak
    reach its SMTP relay's port (465, SMTP_RELAY_PORT) on public addresses only."""
    found = []

    def require(condition, detail):
        if not condition:
            found.append(Violation('egress-policy', detail))

    edge = chain_rules(text, 'from_edge')
    require(edge and re.match(r'^meta nfproto ipv6\b.*\bdrop$', edge[0]), 'IPv6 from the edge bridge is not dropped first')
    require('ip saddr 172.30.0.10 ip daddr 172.30.0.20 tcp dport { 8080, 9090 } accept' in edge,
            'from_edge does not allow Caddy to the backend on 8080 and 9090')
    require(KEYCLOAK_EDGE_RULE in edge, f'from_edge lacks "{KEYCLOAK_EDGE_RULE}"')
    accepted = [rule for rule in edge if rule.endswith('accept') and not rule.startswith('ct state')]
    to_keycloak = [rule for rule in accepted if '172.30.0.30' in rule]
    require(to_keycloak == [KEYCLOAK_EDGE_RULE], f'from_edge accepts other flows to Keycloak: {to_keycloak}')
    require(not [rule for rule in accepted if re.search(r'\b9000\b', rule)],
            'from_edge accepts Keycloak\'s management port 9000 (health, metrics): only its own health check may use it')
    require(edge and edge[-1].endswith('drop'), 'the edge chain does not end with a drop')
    data = chain_rules(text, 'from_data')
    require(KEYCLOAK_DATA_RULE in data, f'from_data lacks "{KEYCLOAK_DATA_RULE}"')
    require([rule for rule in data if '172.29.0.12' in rule] == [KEYCLOAK_DATA_RULE],
            'from_data accepts other flows from Keycloak than PostgreSQL 5432')
    forward = chain_rules(text, 'forward')
    require('iifname "hr-kc-egress" jump from_kc_egress' in forward, 'hr-kc-egress is not filtered')
    require(any(is_inbound_drop(rule, 'hr-kc-egress') for rule in forward),
            'new inbound connections into hr-kc-egress are not dropped')
    smtp = chain_rules(text, 'from_kc_egress')
    require(smtp and re.match(r'^meta nfproto ipv6\b.*\bdrop$', smtp[0]), 'IPv6 from the kc-egress bridge is not dropped first')
    require(any(re.match(r'^ip saddr != 172\.32\.0\.30\b.*\bdrop$', rule) for rule in smtp),
            'from_kc_egress does not restrict the source to Keycloak 172.32.0.30')
    for name in ('bogons_v4', 'platform_v4'):
        require(any(re.match(rf'^ip daddr @{name}\b.*\bdrop$', rule) for rule in smtp),
                f'from_kc_egress does not drop @{name}')
    ports = [match.group(1) for rule in smtp for match in [re.match(r'^tcp dport (.+) accept$', rule)] if match]
    require(ports == [SMTP_RELAY_PORT], f'from_kc_egress accepts TCP ports {ports}, expected only {SMTP_RELAY_PORT} '
                                        '(the pinned relay port, D-A25)')
    require(smtp and smtp[-1].endswith('drop'), 'the kc-egress chain does not end with a drop')
    return found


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


def check_restore_policy(text, helper, loader=None):
    """The restore network (remediation steps R8.5/R8.6 review, finding M1): restore-host.sh and
    restore-drill.sh run their containers, which hold the backup SAS and the cipher passphrase, on the
    network of scripts/backup/restore-network.sh (helper's text). Its name, bridge and subnet must be
    those of RESTORE_NETWORK, the subnet must overlap no network of compose.prod.yml or the SMTP
    overlay, and the host policy (text) must filter the bridge like hr-backup: chain from_restore drops
    IPv6 and every source outside the subnet, accepts replies, the restore's own containers, name
    resolution and TCP 443 after the special-purpose, platform and backup-target rules, and drops the
    rest; no new connection may enter the bridge."""
    found = []

    def require(condition, detail):
        if not condition:
            found.append(Violation('egress-policy', detail))

    values = dict(re.findall(r'^restore_(network|bridge|subnet)=(\S+)$', helper, re.MULTILINE))
    require(values == RESTORE_NETWORK, f'restore-network.sh defines {values}, expected {RESTORE_NETWORK}')
    subnet = ipaddress.ip_network(RESTORE_NETWORK['subnet'])
    overlapping = sorted(name for name, network in SMTP_NETWORKS.items()
                         if ipaddress.ip_network(network['subnet']).overlaps(subnet))
    require(not overlapping, f'the restore subnet {subnet} overlaps the networks {overlapping}')
    forward = chain_rules(text, 'forward')
    bridge, network = RESTORE_NETWORK['bridge'], RESTORE_NETWORK['subnet']
    require(f'iifname "{bridge}" jump from_restore' in forward, f'{bridge} egress is not filtered (no jump to from_restore)')
    require(f'oifname "{bridge}" ct state new counter name "restore_denied" drop' in forward,
            f'new inbound connections into {bridge} are not dropped')
    # (The order of these two rules against the other bridges' chains is check_inbound_drop_order's.)
    rules = chain_rules(text, 'from_restore')
    require(rules[:2] == ['meta nfproto ipv6 counter name "restore_denied" drop',
                          f'ip saddr != {network} counter name "restore_denied" drop'],
            f'from_restore does not first drop IPv6 and every source outside {network}')
    accepted = [rule for rule in rules if rule.endswith('accept')]
    expected = ['ct state established,related accept', f'oifname "{bridge}" ip daddr {network} accept',
                'ip daddr @dns_resolvers_v4 meta l4proto { tcp, udp } th dport 53 accept', 'tcp dport 443 accept']
    require(accepted == expected, f'from_restore accepts {accepted}, expected exactly {expected}')
    ordered = ['ip daddr @bogons_v4 counter name "restore_denied" drop',
               'ip daddr @platform_v4 counter name "restore_denied" drop', 'jump restore_targets', 'tcp dport 443 accept']
    positions = [rules.index(rule) if rule in rules else -1 for rule in ordered]
    require(-1 not in positions and positions == sorted(positions),
            'from_restore must drop special-purpose and platform destinations and jump to restore_targets before it accepts TCP 443')
    require(bool(rules) and rules[-1] == 'counter name "restore_denied" drop', 'the restore chain does not end with a drop')
    # Pinned repository targets (HOOKRELAY_BACKUP_EGRESS_V4): the loader fills restore_targets as it
    # fills backup_targets, and the restore's drops count as restore_denied.
    require(chain_rules(text, 'restore_targets') == [], 'restore_targets must be empty in the file (the loader fills it)')
    require(chain_rules(text, 'restore_targets_only') == [
        'ip daddr @backup_endpoints_v4 tcp dport 443 accept',
        'limit rate 10/second burst 20 packets log prefix "hookrelay-restore-deny target: " level warn',
        'counter name "restore_denied" drop'],
        'restore_targets_only must admit only @backup_endpoints_v4 on TCP 443 and drop the rest as restore_denied')
    if loader is not None:
        require("printf 'add rule inet hookrelay_egress restore_targets jump restore_targets_only\\n'" in loader,
                'load-egress-policy.sh does not pin the restore network to the backup targets with HOOKRELAY_BACKUP_EGRESS_V4')
    return found


# The only rules that may come before the last inbound drop of the forward chain, besides the leading
# preamble and the bridges' exact inbound drops (re-review of the rebased PR #95, M1-residual): the
# restore network's own chain, which comes before its drop because its containers talk to each other.
FORWARD_PREAMBLE = ('ct state established,related accept', 'ct state invalid drop')
OWN_CHAINS_BEFORE_DROPS = {'hr-restore': 'iifname "hr-restore" jump from_restore'}


def check_inbound_drop_order(text):
    """A bridge whose subnet lies outside every range of bogons_v4 (kc-egress's 172.32.0.0/24, obs's
    172.33.0.0/24, alert-egress's 172.34.0.0/24, the restore network's 172.35.0.0/24; review of the
    restore network, 2026-12-12) is not kept out by the other chains' drops of special-purpose
    destinations, while from_egress, from_backup, from_restore and from_ingress accept TCP 443 (or 80) to
    public addresses. Every such bridge needs its exact inbound drop (is_inbound_drop), and the forward
    chain up to the last of those drops is an allowlist (re-review of the rebased PR #95, M1-residual):
    a leading preamble of "ct state established,related accept" and "ct state invalid drop", the exact
    inbound drops of the known bridges, and OWN_CHAINS_BEFORE_DROPS (hr-restore's own chain, which comes
    before its drop because its containers talk to each other, and after every other bridge's drop).
    Anything else there is a violation, whatever its verdict or form (return, vmap, a comment after
    the verdict, a second statement on the line). hr-obs's drop exempts hr-obs itself instead
    (SELF_EXEMPT_BRIDGES): with br_netfilter its containers' traffic passes the forward chain with the
    bridge as both interfaces."""
    found = []
    bogons = [ipaddress.ip_network(item) for item in BOGONS_V4]
    forward = [rule for rule in chain_rules(text, 'forward') if not rule.startswith('type ')]
    preamble = 0
    while preamble < len(forward) and forward[preamble] in FORWARD_PREAMBLE:
        preamble += 1
    known = {network['bridge']: network['subnet'] for network in SMTP_NETWORKS.values() if network.get('bridge')}
    known[RESTORE_NETWORK['bridge']] = RESTORE_NETWORK['subnet']
    public = {bridge: subnet for bridge, subnet in sorted(known.items())
              if not any(ipaddress.ip_network(subnet).subnet_of(bogon) for bogon in bogons)}
    drops = {}
    for bridge, subnet in public.items():
        indexes = [index for index, rule in enumerate(forward) if is_inbound_drop(rule, bridge)]
        if indexes:
            drops[bridge] = indexes[0]
        else:
            found.append(Violation('egress-policy', f'{bridge} ({subnet} lies outside the special-purpose ranges) has no '
                                   f'exact inbound drop (oifname "{bridge}" ct state new counter name ... drop) in the '
                                   'forward chain: the chains that accept public destinations reach it'))
    if not drops:
        return found
    allowed = set(OWN_CHAINS_BEFORE_DROPS.values())
    unexpected = [rule for rule in forward[preamble:max(drops.values())]
                  if rule not in allowed and not any(is_inbound_drop(rule, bridge) for bridge in known)]
    if unexpected:
        found.append(Violation('egress-policy', f'the forward chain has {unexpected} before the inbound drops of the '
                               f'public-range bridges; only the preamble {list(FORWARD_PREAMBLE)}, the exact inbound drops and '
                               f'{sorted(allowed)} may come first'))
    for bridge, index in drops.items():
        earlier = [rule for rule in forward[preamble:index]
                   if rule in allowed and rule != OWN_CHAINS_BEFORE_DROPS.get(bridge)]
        if earlier:
            found.append(Violation('egress-policy', f'new connections into {bridge} ({public[bridge]} lies outside the '
                                   f'special-purpose ranges) are dropped only after {earlier}, which may accept them first'))
    return found


def check_all(config, caddyfile, egress_policy):
    return check_config(config) + check_caddyfile(caddyfile) + check_egress_policy(egress_policy)


# ==================== KEYCLOAK DATABASE AND SECRETS ====================

LOGGING_GUARD = ("SET log_statement = 'none';", "SET log_min_error_statement = 'panic';",
                 "SET log_min_duration_statement = -1;")


def heredoc_sql(text):
    """The SQL of a quoted heredoc (<<'SQL' ... SQL), in which the shell expands nothing."""
    match = re.search(r"<<'SQL'\n(.*?)\nSQL\n", text, re.DOTALL)
    return match.group(1) if match else None


def check_keycloak_sql(scripts):
    """The two scripts that create role keycloak (step A.1, E): scripts maps a name to its text.
    Each pipes a quoted heredoc to psql with --no-psqlrc, ON_ERROR_STOP and the password file as a
    psql variable; the three SET log_* lines of the logging guard come before the \\set that reads
    the password, \\unset follows the ALTER ROLE that uses it, no password literal appears, and both
    scripts pipe the same SQL."""
    found, bodies = [], {}

    def problem(detail):
        found.append(Violation('keycloak-database', detail))

    for name, text in scripts.items():
        sql = heredoc_sql(text)
        if sql is None:
            problem(f'{name} pipes no quoted heredoc (<<\'SQL\') to psql')
            continue
        bodies[name] = sql
        lines = [line.strip() for line in sql.splitlines()]
        setter = next((index for index, line in enumerate(lines) if line.startswith('\\set keycloak_password')), -1)
        alter = next((index for index, line in enumerate(lines)
                      if line.startswith('ALTER ROLE keycloak WITH PASSWORD :\'keycloak_password\'')), -1)
        unset = lines.index('\\unset keycloak_password') if '\\unset keycloak_password' in lines else -1
        guard = [lines.index(line) if line in lines else -1 for line in LOGGING_GUARD]
        if setter < 0 or -1 in guard or max(guard) > setter:
            problem(f'{name}: the logging guard ({"; ".join(LOGGING_GUARD)}) does not precede \\set keycloak_password')
        if setter >= 0 and lines[setter] != "\\set keycloak_password `cat :'password_file'`":
            problem(f'{name}: the password is not read from the password file by psql')
        if alter < 0 or unset < alter:
            problem(f'{name}: \\unset keycloak_password does not follow ALTER ROLE keycloak WITH PASSWORD')
        if re.search(r"PASSWORD\s+'", sql):
            problem(f'{name}: a password literal appears in the SQL')
        for option in ('--no-psqlrc', '--set ON_ERROR_STOP=1', '--set password_file='):
            if option not in text:
                problem(f'{name}: psql runs without {option}')
    if len(set(bodies.values())) > 1:
        problem(f'{" and ".join(bodies)} pipe different SQL; keep them identical')
    return found


def render_secrets_branch(text, name):
    """The body of the case branch of render-secrets.sh that validates exactly this store name."""
    match = re.search(rf'^\s*{re.escape(name)}\)\s*\n(.*?)^\s*;;', text, re.DOTALL | re.MULTILINE)
    return match.group(1) if match else ''


def check_render_secrets(text):
    """deploy/bin/render-secrets.sh accepts only [A-Za-z0-9] for keycloak-db-password (G.4) and
    derives keycloak.conf from it."""
    found = []
    branch = render_secrets_branch(text, 'keycloak-db-password')
    if not re.search(r"grep -Eqx '\[A-Za-z0-9\]\{32,\}'", branch):
        found.append(Violation('render-secrets', 'render-secrets.sh does not restrict keycloak-db-password to '
                                                 '32 or more of [A-Za-z0-9] in a branch of its own'))
    if not re.search(r"printf 'db-password='\n\s*cat \"\$store/keycloak-db-password\"", text):
        found.append(Violation('render-secrets', 'render-secrets.sh does not derive keycloak.conf from keycloak-db-password'))
    return found


# ADR-025's decision of 2026-12-05 (step R8.4b): rendered secrets in tmpfs, no host identity at rest.
SECRETS_DIR_ROOT = '/run/'
DISK_SECRET_LOCATIONS = ('/etc/hookrelay/secrets', '/etc/hookrelay/age.key')
# The one file that names them: it refuses them on the host.
DISK_LOCATION_REFUSER = 'bin/check-secret-storage.py'
AGE_KEY_DEFAULT = re.compile(r'^\s*age_key=\S', re.MULTILINE)


def check_secret_storage(env_example, deploy_files):
    """env_example is deploy/.env.prod.example, deploy_files maps a path relative to deploy/ to its
    text: the beta's secrets directory is under /run/ (tmpfs), render-secrets.sh gives the SOPS
    provider no default identity file, and no other deploy file names a disk location of R8.4."""
    found = []
    values = re.findall(r'^HOOKRELAY_SECRETS_DIR=(.*)$', env_example, re.MULTILINE)
    # A directory below /run/ after normalisation, without .. components (/run/../etc passes a prefix check).
    if (len(values) != 1 or '..' in values[0].split('/')
            or not posixpath.normpath(values[0]).startswith(SECRETS_DIR_ROOT)):
        found.append(Violation('secret-storage', f'.env.prod.example sets HOOKRELAY_SECRETS_DIR to {values}, '
                                                 f'expected one directory under {SECRETS_DIR_ROOT} (tmpfs, ADR-025)'))
    if AGE_KEY_DEFAULT.search(deploy_files.get('bin/render-secrets.sh', '')):
        found.append(Violation('secret-storage', 'render-secrets.sh gives --age-key a default; the identity '
                                                 'is never stored on a disk (unlock.sh supplies it on tmpfs)'))
    for name, text in sorted(deploy_files.items()):
        if name == DISK_LOCATION_REFUSER:
            continue
        for location in DISK_SECRET_LOCATIONS:
            if location in text:
                found.append(Violation('secret-storage', f'deploy/{name} names {location}, a disk location of '
                                                         'the R8.4 procedure (secrets live in tmpfs, ADR-025)'))
    return found


STORAGE_CHECK = r'python3 "\$deploy_dir/bin/check-secret-storage\.py" --path "\${name}"(?: --unlock)?(?: >/dev/null)?'


def guarded_call(lines, name):
    """The index of the first line that runs check-secret-storage.py --path "$<name>" and fails when it
    refuses (`|| fail ...` on the line or `||` and then a line starting with fail), else None."""
    call = re.compile(r'^\s*' + STORAGE_CHECK.replace('{name}', re.escape(name)) + r' \|\|\s*(.*)$')
    for index, line in enumerate(lines):
        match = call.match(line)
        if not match:
            continue
        rest = match.group(1) or (lines[index + 1].strip() if index + 1 < len(lines) else '')
        if re.match(r'^fail\b', rest):
            return index
    return None


def first_line(lines, pattern):
    return next((index for index, line in enumerate(lines) if re.search(pattern, line)), None)


def check_storage_wiring(deploy_sh, unlock_sh):
    """The storage refusal of check-secret-storage.py is wired into both callers: bin/deploy.sh's
    check_secrets runs it on the secrets directory, failing, before its secret-file loop, and the
    main flow calls check_secrets; bin/unlock.sh runs it, failing, on the secrets directory before it
    creates the private directory and on that directory before it reads the identity."""
    found = []

    def problem(detail):
        found.append(Violation('secret-storage', detail))

    function = re.search(r'^check_secrets\(\) \{\n(.*?)^\}', deploy_sh, re.DOTALL | re.MULTILINE)
    body = function.group(1).splitlines() if function else []
    check = guarded_call(body, 'directory')
    loop = first_line(body, r'^\s*for name in "\$\{secret_files\[@\]\}"; do$')
    if check is None:
        problem('bin/deploy.sh: check_secrets does not run bin/check-secret-storage.py --path "$directory" '
                'and fail when it refuses (secrets in memory only, ADR-025)')
    elif loop is None or check > loop:
        problem('bin/deploy.sh: check_secrets must run bin/check-secret-storage.py before its secret-file loop')
    main = deploy_sh.splitlines()
    called, starts = first_line(main, r'^check_secrets$'), first_line(main, r'^if \$check_only; then$')
    if called is None or starts is None or called > starts:
        problem('bin/deploy.sh does not call check_secrets before it can change a container')
    lines = unlock_sh.splitlines()
    read, create = first_line(lines, r'^head -c '), first_line(lines, r'mktemp -d ')
    target, private = guarded_call(lines, 'secrets_dir'), guarded_call(lines, 'identity_dir')
    if target is None or create is None or target > create:
        problem('bin/unlock.sh does not run bin/check-secret-storage.py --path "$secrets_dir", failing, '
                'before it creates its private directory')
    if private is None or read is None or private > read:
        problem('bin/unlock.sh does not run bin/check-secret-storage.py --path "$identity_dir", failing, '
                'before it reads the identity (head -c)')
    return found


def deploy_files(root=None):
    """The files under deploy/ that Git would commit: tracked ones and new ones that no .gitignore
    excludes (git ls-files --cached --others --exclude-standard), so an ignored local file such as a
    real deploy/.env.prod or deploy/observability/alert-secrets/* is never read. Outside a Git
    checkout of this repository (an unpacked release archive), every file under deploy/."""
    root = Path(root or ROOT)
    deploy = root / 'deploy'
    try:
        top = subprocess.run(['git', '-C', str(root), 'rev-parse', '--show-toplevel'], check=True,
                             capture_output=True, text=True).stdout.strip()
        if Path(top).resolve() != root.resolve():
            raise ValueError(top)
        listed = subprocess.run(['git', '-C', str(root), 'ls-files', '-z', '--cached', '--others',
                                 '--exclude-standard', '--', 'deploy'], check=True, capture_output=True).stdout
    except (OSError, ValueError, subprocess.CalledProcessError):
        return sorted(path for path in deploy.rglob('*') if path.is_file())
    return sorted({root / name for name in listed.decode('utf-8').split('\0') if name} - {root})


def deploy_text_files():
    """Every text file of deploy_files() (path relative to deploy/ -> text)."""
    files = {}
    for path in deploy_files(ROOT):
        relative = path.relative_to(ROOT / 'deploy')
        if path.is_file() and path.suffix not in ('.pyc', '.png', '.svg') and '__pycache__' not in relative.parts:
            try:
                files[str(relative)] = path.read_text(encoding='utf-8')
            except UnicodeDecodeError:
                continue
    return files


def caddy_validate(image, caddy_dir):
    """`caddy validate` of both Caddyfiles in the pinned Caddy image, with deploy/caddy mounted at
    /etc/caddy and placeholder host names: proves the snippet structure and every import to Caddy."""
    found = []
    for name in ('Caddyfile', 'Caddyfile.smoke'):
        result = subprocess.run(
            ['docker', 'run', '--rm', '--read-only', '--user', '10002:10002',
             '--tmpfs', '/data:rw,uid=10002,gid=10002', '--tmpfs', '/config:rw,uid=10002,gid=10002',
             '-v', f'{caddy_dir}:/etc/caddy:ro', '-e', 'HOOKRELAY_PUBLIC_HOST=api.example.com',
             '-e', 'HOOKRELAY_AUTH_HOST=auth.example.com', '-e', 'HOOKRELAY_DASHBOARD_HOST=app.example.com',
             '-e', 'ACME_EMAIL=operations@example.com', image,
             'caddy', 'validate', '--adapter', 'caddyfile', '--config', f'/etc/caddy/{name}'],
            text=True, capture_output=True, check=False, timeout=120)
        if result.returncode != 0 or 'Valid configuration' not in result.stdout + result.stderr:
            found.append(Violation('caddy-validate', f'caddy validate of {name} failed: '
                                                     f'{(result.stderr or result.stdout).strip()[-300:]}'))
    problem, retry_after = api_database_problem()
    for name in ('Caddyfile', 'Caddyfile.smoke'):
        result = subprocess.run(
            ['docker', 'run', '--rm', '--read-only', '--user', '10002:10002',
             '--tmpfs', '/data:rw,uid=10002,gid=10002', '--tmpfs', '/config:rw,uid=10002,gid=10002',
             '-v', f'{caddy_dir}:/etc/caddy:ro', '-e', 'HOOKRELAY_PUBLIC_HOST=api.example.com',
             '-e', 'HOOKRELAY_AUTH_HOST=auth.example.com', '-e', 'HOOKRELAY_DASHBOARD_HOST=app.example.com',
             '-e', 'ACME_EMAIL=operations@example.com', image,
             'caddy', 'adapt', '--adapter', 'caddyfile', '--config', f'/etc/caddy/{name}'],
            text=True, capture_output=True, check=False, timeout=120)
        try:
            adapted = json.loads(result.stdout) if result.returncode == 0 else None
        except ValueError:
            adapted = None
        if adapted is None:
            found.append(Violation('caddy-validate', f'caddy adapt of {name} failed: '
                                                     f'{(result.stderr or result.stdout).strip()[-300:]}'))
        elif problem is None:
            found.append(Violation('caddy-validate', 'the API\'s database problem constants were not found'))
        else:
            found += [Violation('caddy-validate', f'caddy adapt of {name}: {detail}')
                      for detail in adapted_own_503_problems(adapted, 'api.example.com', problem, retry_after)
                      + adapted_own_errors_problems(adapted, 'api.example.com')]
    return found


def load_render_alertmanager():
    """deploy/observability/bin/render-alertmanager.py as a module (one implementation of the render)."""
    module_spec = importlib.util.spec_from_file_location('render_alertmanager', RENDER_ALERTMANAGER)
    module = importlib.util.module_from_spec(module_spec)
    module_spec.loader.exec_module(module)
    return module


def load_observability():
    """scripts/verify-observability.py as a module (its YAML subset parser and rule loader)."""
    module_spec = importlib.util.spec_from_file_location('verify_observability', Path(__file__).with_name('verify-observability.py'))
    module = importlib.util.module_from_spec(module_spec)
    module_spec.loader.exec_module(module)
    return module


def load_yaml_subset():
    """parse_yaml of scripts/verify-observability.py (the YAML subset of the observability files)."""
    return load_observability().parse_yaml


def rule_severities():
    """{alertname: severity} of deploy/alerts/hookrelay.rules.yml."""
    rules = load_observability().load_rules((DEPLOY / 'alerts' / 'hookrelay.rules.yml').read_text(encoding='utf-8'))
    return {rule['alert']: (rule.get('labels') or {}).get('severity', '') for rule in rules}


ROUTE_EXPECTATIONS = (('severity=critical alertname=HookRelayTargetDown', 'page'),
                      ('severity=warning alertname=HookRelayFanoutPaused', 'ticket'),
                      ('severity=info alertname=HookRelayDeadLetterAge', 'ticket'),
                      # The dead man's switch (ADR-040): the always-firing heartbeat goes only to its own receiver,
                      # never to ticket (it would be mailed) and never to page.
                      ('severity=info alertname=HookRelayAlertingHeartbeat', 'heartbeat'),
                      # Decision 47: the email failure goes only to the /fail signal, never to page (whose mail fails).
                      ('severity=critical alertname=HookRelayAlertEmailFailing', 'heartbeat-fail'),
                      # Game day R9.2-D5: the dispatch-lag alerts keep their severity routes.
                      ('severity=critical alertname=HookRelayDispatchLagCritical', 'page'),
                      ('severity=warning alertname=HookRelayDispatchLagWarning', 'ticket'))

# The live inhibition probe of both rendered configurations (game day R9.2-D5): the pinned Alertmanager,
# offline and on tmpfs, receives these alerts from amtool, all with one environment, and each must end
# in the state and with the receiver given. HookRelayBrokerDisconnected silences the publish and fan-out
# symptoms it explains, never the dispatch-lag alerts: dispatch does not use the broker, so lag during an
# outage is a second fault, and the drain after it is excluded in HookRelayDispatchLagCritical's
# expression instead (promtool covers it). The heartbeat stays active for its own receiver.
INHIBITION_PROBE_ALERTS = (('HookRelayBrokerDisconnected', 'critical'),
                           ('HookRelayOutboxBacklogAgeWarning', 'warning'),
                           ('HookRelayOutboxPublishFailureRatio', 'warning'),
                           ('HookRelayFanoutPaused', 'warning'),
                           ('HookRelayDispatchLagWarning', 'warning'),
                           ('HookRelayDispatchLagCritical', 'critical'),
                           ('HookRelayAlertingHeartbeat', 'info'))
INHIBITION_EXPECTATIONS = {'HookRelayBrokerDisconnected': ('active', 'page'),
                           'HookRelayOutboxBacklogAgeWarning': ('suppressed', 'ticket'),
                           'HookRelayOutboxPublishFailureRatio': ('suppressed', 'ticket'),
                           'HookRelayFanoutPaused': ('suppressed', 'ticket'),
                           'HookRelayDispatchLagWarning': ('active', 'ticket'),
                           'HookRelayDispatchLagCritical': ('active', 'page'),
                           'HookRelayAlertingHeartbeat': ('active', 'heartbeat')}
# Runs in the Alertmanager image (busybox sh): Alertmanager on loopback with tmpfs storage, the alerts
# "name:severity" of the arguments added with amtool, then every alert, inhibited ones included, as JSON.
INHIBITION_PROBE = r"""
alertmanager --config.file=/etc/alertmanager/config/alertmanager.yml --storage.path=/tmp/alertmanager \
  --web.listen-address=127.0.0.1:9093 --cluster.listen-address= >/tmp/alertmanager.log 2>&1 &
url=--alertmanager.url=http://127.0.0.1:9093
tries=0
until amtool "$url" config show >/dev/null 2>&1; do
  tries=$((tries + 1))
  if [ "$tries" -gt 150 ]; then tail -n 20 /tmp/alertmanager.log >&2; exit 3; fi
  sleep 0.1
done
for alert in "$@"; do
  amtool "$url" alert add "alertname=${alert%%:*}" "severity=${alert#*:}" environment=check || exit 4
done
sleep 2
amtool "$url" alert query --active --inhibited --silenced -o json
"""


def monitoring_validate(prometheus_image, alertmanager_image, render_module):
    """promtool check config of prometheus.prod.yml (with the rule directory mounted where Prometheus
    reads it) and amtool check-config, route tests and the live inhibition probe of both rendered
    Alertmanager configurations, in the pinned images of compose.prod.yml, offline. A missing image (its service is missing, which
    check_monitoring reports) skips that tool's checks instead of failing with a traceback (CodeRabbit
    review of PR #95, comment 4897865891)."""
    found = []
    base = ['docker', 'run', '--rm', '--network', 'none', '--read-only', '--user', '65534:65534']
    if prometheus_image:
        found.extend(_promtool_check(base, prometheus_image))
    if alertmanager_image:
        found.extend(_amtool_checks(base, alertmanager_image, render_module))
    return found


def _promtool_check(base, prometheus_image):
    found = []
    result = subprocess.run(base + ['--entrypoint', 'promtool', '-e', 'HOOKRELAY_ENVIRONMENT=check',
                                    '-v', f'{PROMETHEUS_PROD_CONFIG.parent}:/etc/prometheus/config:ro',
                                    '-v', f'{DEPLOY / "alerts"}:/etc/prometheus/alerts:ro', prometheus_image,
                                    'check', 'config', '/etc/prometheus/config/prometheus.prod.yml'],
                            text=True, capture_output=True, check=False, timeout=120)
    if result.returncode != 0 or 'SUCCESS' not in result.stdout + result.stderr:
        found.append(Violation('monitoring-validate', 'promtool check config of prometheus.prod.yml failed: '
                                                      f'{(result.stderr or result.stdout).strip()[-300:]}'))
    return found


def _amtool_checks(base, alertmanager_image, render_module):
    found = []
    routing = ALERTMANAGER_ROUTING.read_text(encoding='utf-8')
    smtp = {'HOOKRELAY_ALERT_SMTP_HOST': 'smtp.relay.hookrelay-check.net', 'HOOKRELAY_ALERT_SMTP_PORT': '465',
            'HOOKRELAY_ALERT_SMTP_FROM': 'alerts@hookrelay-check.net', 'HOOKRELAY_ALERT_SMTP_TO': 'ops@hookrelay-check.net',
            'HOOKRELAY_ALERT_SMTP_USERNAME': 'alerts'}
    with tempfile.TemporaryDirectory(prefix='hookrelay-alertmanager-') as scratch:
        for mode, environment in (('email', 'production'), ('private', 'staging')):
            directory = Path(scratch) / mode
            directory.mkdir()
            (directory / 'alertmanager.yml').write_text(render_module.render(
                routing, dict(smtp, HOOKRELAY_ALERT_RECEIVER=mode, HOOKRELAY_ENVIRONMENT=environment)))
            directory.chmod(0o755)
            (directory / 'alertmanager.yml').chmod(0o644)
            command = base + ['--entrypoint', 'amtool', '-v', f'{directory}:/etc/alertmanager/config:ro', alertmanager_image]
            checked = subprocess.run(command + ['check-config', '/etc/alertmanager/config/alertmanager.yml'],
                                     text=True, capture_output=True, check=False, timeout=120)
            if checked.returncode != 0 or 'SUCCESS' not in checked.stdout:
                found.append(Violation('monitoring-validate', f'amtool check-config of the {mode} configuration failed: '
                                                              f'{(checked.stderr or checked.stdout).strip()[-300:]}'))
            for labels, receiver in ROUTE_EXPECTATIONS:
                routed = subprocess.run(command + ['config', 'routes', 'test',
                                                   '--config.file=/etc/alertmanager/config/alertmanager.yml', *labels.split()],
                                        text=True, capture_output=True, check=False, timeout=120)
                if routed.stdout.strip() != receiver:
                    found.append(Violation('monitoring-validate', f'{mode}: {labels} routes to {routed.stdout.strip()!r}, '
                                                                  f'expected {receiver}'))
            probed = subprocess.run(base + ['--tmpfs', '/tmp:rw,size=16m', '--entrypoint', 'sh',
                                            '-v', f'{directory}:/etc/alertmanager/config:ro', alertmanager_image,
                                            '-c', INHIBITION_PROBE, 'inhibition-probe',
                                            *[f'{name}:{severity}' for name, severity in INHIBITION_PROBE_ALERTS]],
                                    text=True, capture_output=True, check=False, timeout=120)
            found.extend(inhibition_violations(mode, probed.returncode, probed.stdout, probed.stderr))
    return found


def inhibition_violations(mode, returncode, stdout, stderr):
    """The live inhibition probe's amtool JSON (a list of alerts with status.state and receivers) against
    INHIBITION_EXPECTATIONS: a violation per alert that is missing or in another state or receiver."""
    def violation(detail):
        return Violation('monitoring-validate', f'{mode}: inhibition probe {detail}')
    if returncode != 0:
        return [violation(f'failed (exit {returncode}): {(stderr or stdout).strip()[-300:]}')]
    try:
        alerts = json.loads(stdout)
        states = {alert['labels']['alertname']: (alert['status']['state'],
                                                 sorted(receiver['name'] for receiver in alert['receivers']))
                  for alert in alerts}
    except (ValueError, KeyError, TypeError):
        return [violation(f'printed no alert list: {stdout.strip()[-300:]!r}')]
    found = []
    for name, (state, receiver) in INHIBITION_EXPECTATIONS.items():
        if states.get(name) != (state, [receiver]):
            found.append(violation(f'{name} is {states.get(name)}, expected {state} for {receiver}'))
    return found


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
    found += [Violation('staging-receiver', violation.detail) for violation in check_caddy_cpu(config)]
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


def compose_port_published(output):
    """Whether `docker compose port` printed a host binding; Compose 5 prints ':0' (or nothing) for a
    port without one."""
    return re.search(r':[1-9][0-9]*\s*$', output.strip()) is not None


def response_headers(pairs):
    """Lower-case header names; a repeated header's values joined with ', ' (so a duplicate shows)."""
    headers = {}
    for name, value in pairs:
        key = name.lower()
        headers[key] = f'{headers[key]}, {value}' if key in headers else value
    return headers


DISCOVERY_URL_KEYS = ('issuer', 'authorization_endpoint', 'token_endpoint', 'jwks_uri', 'end_session_endpoint',
                      'userinfo_endpoint')


def discovery_unchanged(plain, spoofed):
    """The URLs of a discovery document fetched with forged forwarded headers equal the plain one's."""
    return all(plain.get(key) and plain.get(key) == spoofed.get(key) for key in DISCOVERY_URL_KEYS)


def parse_http_response(text):
    """(status, lower-case headers, body) of a raw HTTP/1.x response; status None without a status line."""
    parts = re.split(r'\r?\n\r?\n', text, maxsplit=1)
    lines = parts[0].splitlines()
    status = re.match(r'^HTTP/1\.[01] (\d{3})\b', lines[0]) if lines else None
    headers = response_headers((name, value.strip()) for name, value in
                               (line.split(':', 1) for line in lines[1:] if ':' in line))
    return (int(status.group(1)) if status else None), headers, parts[1] if len(parts) > 1 else ''


def console_sign_in_url(page):
    """The base URL at which Keycloak's admin console signs in (serverBaseUrl of the page's environment), or None."""
    environment = re.search(r'<script id="environment"[^>]*>(.*?)</script>', page, re.S)
    try:
        return json.loads(environment.group(1)).get('serverBaseUrl') if environment else None
    except ValueError:
        return None


def issuer_of(discovery):
    """The issuer of an OIDC discovery document, or None when it is not one."""
    try:
        return json.loads(discovery).get('issuer')
    except ValueError:
        return None


def ipv4_addresses(getent_output):
    """The sorted distinct addresses of `getent ahostsv4 NAME` output."""
    return sorted({line.split()[0] for line in getent_output.splitlines() if line.strip()})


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


def secret_names(path=COMPOSE_FILE):
    """The secret file names of a Compose file's top-level secrets block (compose.prod.yml by default)."""
    text = path.read_text(encoding='utf-8')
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
        for name in secret_names() + secret_names(SMTP_FILE):
            if name == KEYRING_SECRET:
                (secrets_dir / name).mkdir()
            else:
                (secrets_dir / name).write_text('placeholder')
        config = resolved_config([COMPOSE_FILE], ENV_EXAMPLE, secrets_dir)
        smtp_config = resolved_config([COMPOSE_FILE, SMTP_FILE], ENV_EXAMPLE, secrets_dir)
        private_config = resolved_config([COMPOSE_FILE, ALERT_PRIVATE_FILE], ENV_EXAMPLE, secrets_dir)
        (secrets_dir / EMAIL_SECRET).write_text('placeholder')
        email_config = resolved_config([COMPOSE_FILE, EMAIL_FILE], ENV_EXAMPLE, secrets_dir)
        override_env = Path(scratch) / 'env-repository-path'
        override_env.write_text(with_postgres_volume(with_repository_path(ENV_EXAMPLE.read_text(encoding='utf-8'),
                                                                          OVERRIDE_REPOSITORY_PATH),
                                                     OVERRIDE_POSTGRES_VOLUME), encoding='utf-8')
        override_config = resolved_config([COMPOSE_FILE], override_env, secrets_dir)
        smoke_config = resolved_config([COMPOSE_FILE, SMOKE_FILE], ENV_EXAMPLE, secrets_dir)
    staging = json.loads(subprocess.run(
        compose_command([STAGING_COMPOSE], STAGING_ENV_EXAMPLE) + ['config', '--format', 'json'],
        check=True, text=True, capture_output=True).stdout)
    scripts = sorted(path.relative_to(ROOT) for path in DEPLOY.rglob('*.sh'))
    prod = CADDYFILE.read_text(encoding='utf-8')
    smoke = SMOKE_CADDYFILE.read_text(encoding='utf-8')
    imported = set()

    def recording_reader(path):
        imported.add(path)
        return caddy_reader(path)

    caddy = (check_caddyfile(prod, recording_reader) + check_caddyfile(smoke, recording_reader)
             + check_smoke_caddyfile(prod, smoke)
             + check_caddy_structure({'Caddyfile': prod, 'Caddyfile.smoke': smoke},
                                     {file: (DEPLOY / 'caddy' / file).read_text(encoding='utf-8')
                                      for file in CADDY_FILES[1:]}))
    caddy += [Violation('caddy-structure', f'{path} is imported but not in the mounted file list {CADDY_FILES}')
              for path in sorted(imported) if path[len('/etc/caddy/'):] not in CADDY_FILES]
    caddy_image = CADDY_IMAGE_LINE.search(COMPOSE_FILE.read_text(encoding='utf-8'))
    caddy += (caddy_validate(caddy_image.group(1), DEPLOY / 'caddy') if caddy_image
              else [Violation('caddy-validate', 'no pinned Caddy image in compose.prod.yml')])
    deploy_sources = deploy_text_files()
    env_text = ENV_EXAMPLE.read_text(encoding='utf-8')
    runtime_dir = (re.search(r'^HOOKRELAY_RUNTIME_DIR=(.*)$', env_text, re.MULTILINE) or [None, ''])[1]
    render_module = load_render_alertmanager()
    services = config['services']
    groups = {
        'compose': (check_config(config) + check_smoke_postgres(config, smoke_config) + check_host_guards(COMPOSE_FILE.read_text(encoding='utf-8'))
                    + check_keycloak_build(KEYCLOAK_DOCKERFILE.read_text(encoding='utf-8'))),
        'smtp': (check_smtp_overlay(smtp_config)
                 + check_smtp_settings(ENV_EXAMPLE.read_text(encoding='utf-8'),
                                       KEYCLOAK_DOCKERFILE.read_text(encoding='utf-8'),
                                       {path.relative_to(ROOT).as_posix(): path.read_text(encoding='utf-8')
                                        for path in SMTP_PIN_SCRIPTS})),
        'postgres-volume': (check_postgres_volume(config, DEFAULT_POSTGRES_VOLUME)
                            + check_postgres_volume(override_config, OVERRIDE_POSTGRES_VOLUME)),
        'monitoring': (check_monitoring(config, runtime_dir) + check_memory_budget(config)
                       + check_memory_budget(smtp_config)
                       + check_prometheus_config(load_yaml_subset()(PROMETHEUS_PROD_CONFIG.read_text(encoding='utf-8')))
                       + check_alert_receivers(render_module, ALERTMANAGER_ROUTING.read_text(encoding='utf-8'), env_text)
                       + check_alert_routing(load_yaml_subset()(ALERTMANAGER_ROUTING.read_text(encoding='utf-8')),
                                             rule_severities())
                       + check_alert_private(private_config)
                       + monitoring_validate((services.get('prometheus') or {}).get('image'),
                                             (services.get('alertmanager') or {}).get('image'), render_module)),
        'email': (check_email_overlay(email_config, config)
                  + check_email_overlay_text(EMAIL_FILE.read_text(encoding='utf-8'))),
        'backup-repository': (check_backup_repository(config, DEFAULT_REPOSITORY_PATH)
                              + check_backup_repository(override_config, OVERRIDE_REPOSITORY_PATH)),
        'caddy': caddy,
        'egress': (check_egress_policy(EGRESS_POLICY.read_text(encoding='utf-8'))
                   + check_restore_policy(EGRESS_POLICY.read_text(encoding='utf-8'),
                                          RESTORE_NETWORK_HELPER.read_text(encoding='utf-8'),
                                          EGRESS_LOADER.read_text(encoding='utf-8'))
                   + check_inbound_drop_order(EGRESS_POLICY.read_text(encoding='utf-8'))),
        'keycloak': (check_keycloak_sql({path.name: path.read_text(encoding='utf-8') for path in KEYCLOAK_DB_SCRIPTS})
                     + check_render_secrets(RENDER_SECRETS.read_text(encoding='utf-8'))),
        'staging': check_staging_receiver(staging),
        'scripts': check_scripts([ROOT / path for path in scripts], bash_syntax_ok),
        'secret-storage': (check_secret_storage(ENV_EXAMPLE.read_text(encoding='utf-8'), deploy_sources)
                           + check_storage_wiring(deploy_sources.get('bin/deploy.sh', ''),
                                                  deploy_sources.get('bin/unlock.sh', ''))),
    }
    violations = [violation for group in groups.values() for violation in group]
    failing = {violation.rule for violation in violations}
    for rule in RULES:
        print(f'[{"FAIL" if rule in failing else "PASS"}] {rule}', flush=True)
    for violation in violations:
        print(f'  {violation.rule}: {violation.detail}', flush=True)
    print(f'Static policy: {len(RULES) - len(failing)} of {len(RULES)} rules pass over '
          f'{len(config["services"])} services, {len(config["networks"])} networks and '
          f'{len(config.get("secrets", {}))} file secrets of {COMPOSE_FILE.relative_to(ROOT)} (and with '
          f'{SMTP_FILE.relative_to(ROOT)}, {ALERT_PRIVATE_FILE.relative_to(ROOT)} or {EMAIL_FILE.relative_to(ROOT)}; memory limits '
          f'{memory_total_mib(config)} MiB of {HOST_MEMORY_MIB} MiB, at least {HOST_RESERVE_MIB} MiB kept free), '
          f'both Caddyfiles (caddy validate), the '
          f'{len(staging["services"])} services of {STAGING_COMPOSE.relative_to(ROOT)} and '
          f'{len(scripts)} shell scripts under deploy/.', flush=True)
    return 1 if violations else 0


# ==================== LIVE MODE ====================

def load_trust_check():
    """trust_problems, expected_fingerprints and BLOCKED_CERTS of scripts/check-keycloak-trust.py."""
    location = Path(__file__).with_name('check-keycloak-trust.py')
    module_spec = importlib.util.spec_from_file_location('check_keycloak_trust', location)
    module = importlib.util.module_from_spec(module_spec)
    module_spec.loader.exec_module(module)
    return module


def load_compose_helpers():
    """Report, SmokeFailure, poll_until and redact from scripts/verify-compose.py (one implementation)."""
    location = Path(__file__).with_name('verify-compose.py')
    module_spec = importlib.util.spec_from_file_location('verify_compose', location)
    module = importlib.util.module_from_spec(module_spec)
    module_spec.loader.exec_module(module)
    return module


LIVE_ASSERTIONS = ('live-readiness-not-init-server', 'live-stack-healthy', 'live-email-fake-provider', 'live-fresh-start', 'live-published-ports', 'live-tls-401-hsts',
                   'live-edge-hides-management', 'live-edge-hides-console', 'live-edge-own-413',
                   'live-liveness-unpublished',
                   'live-read-only',
                   'live-prod-profile', 'live-secrets-as-files', 'live-least-privilege', 'live-postgres-settings',
                   'live-ingest-through-edge', 'live-broker-policies', 'live-auth-discovery',
                   'live-auth-hides-admin', 'live-auth-forwarded-headers', 'live-auth-log-redaction',
                   'live-keycloak-database', 'live-configure-realm', 'live-admin-console-tunnel', 'live-keycloak-smtp-off',
                   'live-backend-keycloak-by-name',
                   'live-keycloak-trusted-proxy', 'live-api-without-keycloak', 'live-error-log-redaction',
                   'live-dashboard-edge', 'live-dashboard-stash-cap', 'live-dashboard-log-redaction',
                   'live-frontend-hardening', 'live-edge-cpu-cap', 'live-monitoring', 'live-grafana', 'live-email-one-mail',
                   'live-edge-own-503', 'live-alert-routed', 'live-email-failure-signal', 'live-no-secrets-in-logs')
# The smoke's host names (compose.smoke.yml): Caddy's internal CA issues both certificates.
API_HOST = 'api.localhost'
AUTH_HOST = 'auth.localhost'
DASHBOARD_HOST = 'app.localhost'
DISCOVERY = '/realms/hookrelay/.well-known/openid-configuration'
# Everything but the realm's paths answers 404 at the sign-in site (step A.1, G.2 and I), also in
# the forms a path-normalising upstream would resolve to the master realm or the admin console.
AUTH_HIDDEN_PATHS = ('/', '/admin/', '/admin/master/console/', '/admin/realms/hookrelay/users',
                     '/realms/master/.well-known/openid-configuration', '/realms/master/protocol/openid-connect/token',
                     '/metrics', '/health', '/health/ready', '/realms/hookrelay/../master/.well-known/openid-configuration',
                     '/realms/hookrelay/%2e%2e/master/.well-known/openid-configuration',
                     '/resources/../admin/master/console/', '/realms/hookrelay/..%2fmaster/.well-known/openid-configuration',
                     # Client registration (PR #48 review, comment 24), in the forms Keycloak would route.
                     '/realms/hookrelay/clients-registrations/default/hookrelay-dashboard',
                     '/realms/hookrelay/clients-registrations/openid-connect/hookrelay-dashboard',
                     '/realms/hookrelay/clients-registrations;x/default/hookrelay-dashboard',
                     '/realms/hookrelay/%63lients-registrations/default/hookrelay-dashboard',
                     '/REALMS/HOOKRELAY/Clients-Registrations/default/hookrelay-dashboard',
                     '/resources/../realms/hookrelay/clients-registrations/default/hookrelay-dashboard')
SMOKE_ADMIN = 'smoke-admin'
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
# GET /v1/console/me on the backend's own API listener (bash /dev/tcp, no token); the response is
# small, the read is bounded.
# A GET from the backend container with bash /dev/tcp: $0 host, $1 port, $2 path, $3 extra header
# lines (with \r\n escapes, printed with %b); an optional bearer token on standard input.
BACKEND_HTTP = ("IFS= read -r token; exec 3<>\"/dev/tcp/$0/$1\" || exit 3; "
                "{ printf 'GET %s HTTP/1.0\\r\\nHost: %s:%s\\r\\n' \"$2\" \"$0\" \"$1\"; "
                "[ -z \"$token\" ] || printf 'Authorization: Bearer %s\\r\\n' \"$token\"; "
                "printf '%b\\r\\n' \"$3\"; } >&3; timeout 20 cat <&3")
CONSOLE_PROBE = ("exec 3<>/dev/tcp/127.0.0.1/8080 && printf 'GET /v1/console/me HTTP/1.0\\r\\n"
                 "Host: localhost\\r\\n\\r\\n' >&3 && head -c 8192 <&3")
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
        # Keycloak (step A.1): [A-Za-z0-9] only for the database password (G.4), base64url client secrets.
        'keycloak-db-password': ''.join(secrets.choice(ALPHANUMERIC) for _ in range(40)),
        'keycloak-dashboard-client-secret': secrets.token_urlsafe(32),
        'hookrelay.console.keycloak-admin.client-secret': secrets.token_urlsafe(32),
        # Monitoring (ADR-040): the smoke's relay never exists (a .home.arpa name, RFC 8375).
        'grafana-admin-password': secrets.token_hex(32),
        'alertmanager-smtp-password': 'smoke-' + secrets.token_urlsafe(24),
        # The dead man's switch's ping URL, with a host that never resolves, so nothing is contacted.
        'alertmanager-heartbeat-url': f'https://hc-ping.{SMOKE_SMTP_DOMAIN}/' + secrets.token_hex(16),
        # The backend's Resend API key (docs/EMAIL_PLAN.md E3): only scripts/fake-resend.py accepts it.
        EMAIL_SECRET: 're_smoke_' + secrets.token_hex(24),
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
    # Derived by render-secrets.sh, never in the store (decision 47 of ADR-040): the check's /fail signal.
    values['alertmanager-heartbeat-fail-url'] = values['alertmanager-heartbeat-url'] + '/fail'
    return values


ALPHANUMERIC = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789'
SMOKE_SMTP_DOMAIN = 'hookrelay-smoke.home.arpa'
SMOKE_SMTP_HOST = f'smtp.{SMOKE_SMTP_DOMAIN}'
# HTTP GET of argv[1] from inside a monitoring container's network namespace (the smoke receiver's
# Python image joins it), with Grafana's administrator password read from standard input, so it is
# never a process argument: prints {"status": ..., "body": ...}.
MONITORING_HTTP = (
    "import base64, json, sys, urllib.error, urllib.request\n"
    "password = sys.stdin.readline().rstrip('\\n')\n"
    "request = urllib.request.Request(sys.argv[1])\n"
    "if password:\n"
    "    request.add_header('Authorization', 'Basic ' + base64.b64encode(('admin:' + password).encode()).decode())\n"
    "try:\n"
    "    with urllib.request.urlopen(request, timeout=10) as response:\n"
    "        status, body = response.status, response.read().decode()\n"
    "except urllib.error.HTTPError as error:\n"
    "    status, body = error.code, error.read().decode()\n"
    "print(json.dumps({'status': status, 'body': body}))\n")


def render_alertmanager(env_file):
    """Alertmanager's configuration into the runtime directory of env_file, as deploy.sh renders it
    before `up` (render-alertmanager.py; ADR-040). The live smoke and the dashboard e2e harness both
    start a stack from compose.prod.yml, which mounts it."""
    rendered = subprocess.run([sys.executable, str(RENDER_ALERTMANAGER), '--env-file', str(env_file)],
                              text=True, capture_output=True, check=False)
    if rendered.returncode != 0:
        raise RuntimeError('render-alertmanager.py failed: ' + rendered.stderr.strip()[-300:])


# ==================== FAKE EMAIL PROVIDER (docs/EMAIL_PLAN.md E3, Section 18) ====================

FAKE_RESEND_SCRIPT = ROOT / 'scripts' / 'fake-resend.py'
FAKE_RESEND_SERVICE = 'fake-resend'
FAKE_RESEND_NETWORK = 'fake-resend'
# The backend's production base URL (CFG-20): the fake answers it as a network alias of the run.
RESEND_HOST = 'api.resend.com'
SMOKE_TRUSTSTORE = '/run/smoke-tls/truststore.p12'
SMOKE_FROM_ADDRESS = 'notifications@notify.smoke.test'
# The one mail of the live run (docs/EMAIL_PLAN.md E3, review L7): the smoke organization's owner,
# seeded by SQL as an active user with a verified address, receives the security notice of a
# machine-API rotation of a new endpoint's signing secret. The live stack has no dashboard session to
# invite with (the dashboard e2e proves the invitation mail), and no other journey mails anyone. The
# endpoint receives nothing: it has no subscription and the dispatcher is off.
SMOKE_OWNER_ADDRESS = 'smoke-owner@smoke.test'
SMOKE_ENDPOINT_URL = 'https://8.8.8.8/live-email-check'
ROTATION_SUBJECT = 'Signing secret rotated for an endpoint'
# The dispatch loop's tick in the stacks: journeys wait about a second per email, not five.
EMAIL_POLL_INTERVAL = '1s'


def fake_resend_override(helpers, material, secrets_dir, mailbox_dir, uid_gid, truststore_target=SMOKE_TRUSTSTORE):
    """The Compose override (a temporary file, never committed) of the fake email provider:
    scripts/fake-resend.py over HTTPS on 443 as the alias api.resend.com of an internal network of
    the run, non-root, read-only and without capabilities, with the leaf for api.resend.com of the
    run's ephemeral CA (material from verify-compose.py's generate_tls_material with extra_hosts
    (RESEND_HOST,)) and the rendered resend-api-key as the only key it accepts. The backend joins the
    network, trusts the CA through the JVM's standard trust-store properties (the same values as the
    e2e receiver's, so both overrides merge) and ticks the email loop every EMAIL_POLL_INTERVAL;
    every email property and its Resend adapter stay production's. Delivered messages land as JSON
    files in mailbox_dir, which the e2e journeys read."""
    leaf = material['leaves'][RESEND_HOST]
    return json.dumps({
        'services': {
            'backend': {
                'environment': {
                    'JAVA_TOOL_OPTIONS': f'-Djavax.net.ssl.trustStore={truststore_target} -Djavax.net.ssl.trustStoreType=PKCS12',
                    'HOOKRELAY_NOTIFICATION_EMAIL_WORKER_POLLINTERVAL': EMAIL_POLL_INTERVAL,
                },
                'volumes': [f'{material["truststore"]}:{truststore_target}:ro'],
                'networks': {FAKE_RESEND_NETWORK: {}},
                'depends_on': {FAKE_RESEND_SERVICE: {'condition': 'service_healthy'}},
            },
            FAKE_RESEND_SERVICE: {
                'image': helpers.RECEIVER_IMAGE,
                'user': uid_gid,
                'command': ['python3', '/opt/fake-resend/fake-resend.py', '--cert', '/run/fake-resend/tls.crt',
                            '--key', '/run/fake-resend/tls.key', '--api-key-file', '/run/fake-resend/api-key',
                            '--mailbox', '/var/lib/fake-resend', '--port', '443'],
                'volumes': [f'{FAKE_RESEND_SCRIPT}:/opt/fake-resend/fake-resend.py:ro',
                            f'{leaf["cert"]}:/run/fake-resend/tls.crt:ro',
                            f'{leaf["key"]}:/run/fake-resend/tls.key:ro',
                            f'{Path(secrets_dir) / EMAIL_SECRET}:/run/fake-resend/api-key:ro',
                            f'{mailbox_dir}:/var/lib/fake-resend'],
                'environment': {'PYTHONDONTWRITEBYTECODE': '1', 'PYTHONUNBUFFERED': '1'},
                'read_only': True,
                'cap_drop': ['ALL'],
                'security_opt': ['no-new-privileges:true'],
                'sysctls': {'net.ipv4.ip_unprivileged_port_start': '443'},
                'networks': {FAKE_RESEND_NETWORK: {'aliases': [RESEND_HOST]}},
                'healthcheck': {'test': ['CMD', 'python3', '-c',
                                         "import socket; socket.create_connection(('127.0.0.1', 443), 2).close()"],
                                'interval': '1s', 'timeout': '3s', 'retries': 30},
                'deploy': {'resources': {'limits': {'memory': '64m', 'pids': 64}}},
            },
        },
        'networks': {FAKE_RESEND_NETWORK: {'driver': 'bridge', 'internal': True, 'enable_ipv6': False}},
    }, indent=2) + '\n'


def prepare_fake_resend(helpers, temp, secrets_dir, material=None, truststore_target=SMOKE_TRUSTSTORE):
    """Writes the fake provider's override of this run into temp: the TLS material (generated here
    unless the caller's, which must hold a leaf for api.resend.com) and the mailbox directory, owned
    by the invoking user like the fake's process. Returns (override path, mailbox directory)."""
    if material is None:
        material = helpers.generate_tls_material(temp / 'email-tls', extra_hosts=(RESEND_HOST,))
    mailbox = temp / 'mailbox'
    mailbox.mkdir(mode=0o755)
    override = temp / 'compose.fake-resend.yml'
    override.write_text(fake_resend_override(helpers, material, secrets_dir, mailbox,
                                             f'{os.getuid() or 65534}:{os.getgid() or 65534}', truststore_target))
    return override, mailbox


def mailbox_messages(mailbox):
    """The fake provider's delivered messages, oldest first (unparseable or partial files skipped)."""
    messages = []
    for path in Path(mailbox).glob('*.json'):
        try:
            messages.append(json.loads(path.read_text(encoding='utf-8')))
        except (OSError, ValueError):
            continue
    return sorted(messages, key=lambda message: message.get('receivedAt') or '')


def single_mail_problems(messages, recipient, subject_part, absent=()):
    """Why the fake provider's delivered messages are not exactly one, to recipient alone, whose
    subject contains subject_part and whose fields contain none of the absent values (the run's
    secrets); [] when they are. No problem names an address or a value."""
    if len(messages) != 1:
        return [f'{len(messages)} message(s) delivered (expected exactly 1)']
    message = messages[0]
    problems = []
    if message.get('to') != [recipient]:
        problems.append('the message is not addressed to the owner alone')
    if subject_part not in (message.get('subject') or ''):
        problems.append(f'the subject does not name the rotation ("{subject_part}")')
    content = json.dumps(message)
    if any(value and value in content for value in absent):
        problems.append('the message carries a secret of the run')
    return problems


def smoke_env_file(path, image, secrets_dir, postgres_image, keycloak_image='hookrelay-keycloak:local',
                   runtime_dir='/nonexistent', frontend_image='hookrelay-frontend:local',
                   postgres_volume='hookrelay-prod-smoke_postgres_data'):
    # The smoke project's own external PostgreSQL volume (run_live creates and removes it), never the
    # production name of deploy/.env.prod.example.
    overrides = {'HOOKRELAY_IMAGE': image, 'HOOKRELAY_POSTGRES_IMAGE': postgres_image,
                 POSTGRES_VOLUME_SETTING: postgres_volume,
                 'HOOKRELAY_FRONTEND_IMAGE': frontend_image,
                 'HOOKRELAY_BACKUP_AZURE_ACCOUNT': 'smokebackups', 'HOOKRELAY_ARCHIVE': 'off', 'HOOKRELAY_PUBLIC_HOST': API_HOST,
                 'HOOKRELAY_AUTH_HOST': AUTH_HOST, 'HOOKRELAY_DASHBOARD_HOST': DASHBOARD_HOST,
                 'KEYCLOAK_IMAGE': keycloak_image, 'HOOKRELAY_RUNTIME_DIR': str(runtime_dir),
                 'KEYCLOAK_SMTP_ENABLED': 'false',
                 'ACME_EMAIL': 'smoke@example.invalid', 'HOOKRELAY_SECRETS_DIR': str(secrets_dir),
                 'FANOUT_ENABLED': 'true', 'FANOUT_ROLLOUT_REVIEWED': 'true',
                 'FANOUT_ACCEPT_EVENTS_FROM': '2000-01-01T00:00:00Z',
                 'DELIVERY_DISPATCHER_ENABLED': 'false', 'RETENTION_ENABLED': 'false',
                 'HOOKRELAY_CONSOLE_ENABLED': 'true', 'HOOKRELAY_ENVIRONMENT': 'smoke',
                 # Alert email as on the beta host, to a relay name that never resolves (RFC 8375).
                 'HOOKRELAY_ALERT_RECEIVER': 'email', 'HOOKRELAY_ALERT_SMTP_HOST': SMOKE_SMTP_HOST,
                 'HOOKRELAY_ALERT_SMTP_PORT': '587', 'HOOKRELAY_ALERT_SMTP_FROM': f'alerts@{SMOKE_SMTP_DOMAIN}',
                 'HOOKRELAY_ALERT_SMTP_TO': f'operations@{SMOKE_SMTP_DOMAIN}',
                 'HOOKRELAY_ALERT_SMTP_USERNAME': f'alerts@{SMOKE_SMTP_DOMAIN}',
                 # The console requires email under prod (CFG-21): the stacks send through the fake
                 # provider of fake_resend_override, which has no team quota: no daily window, and the
                 # largest monthly budget, because a monthly 0 (no limit) is refused while email is
                 # enabled (docs/EMAIL_PLAN.md Section 7.5, review M2).
                 'HOOKRELAY_EMAIL_ENABLED': 'true', 'HOOKRELAY_EMAIL_FROM_ADDRESS': SMOKE_FROM_ADDRESS,
                 'HOOKRELAY_EMAIL_BUDGET_DAILY': '0', 'HOOKRELAY_EMAIL_BUDGET_MONTHLY': '100000000'}
    lines = []
    for line in ENV_EXAMPLE.read_text(encoding='utf-8').splitlines():
        key = line.split('=', 1)[0]
        lines.append(f'{key}={overrides.pop(key)}' if key in overrides and not line.startswith('#') else line)
    lines.extend(f'{key}={value}' for key, value in overrides.items())
    path.write_text('\n'.join(lines) + '\n')
    path.chmod(0o600)


class Live:
    """The running smoke project: compose, inspect and HTTPS helpers."""

    def __init__(self, project, env_file, overrides=()):
        # overrides: compose.email.yml with the fake provider's override (never the email overlay
        # alone, which would point the backend at the real provider), then any others.
        self.command = compose_command([COMPOSE_FILE, SMOKE_FILE, *overrides], env_file, project)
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

    def psql(self, sql, user='postgres', timeout=None, database='hookrelay'):
        result = self.exec('postgres', 'psql', '-U', user, '-d', database, '-At', '-v',
                           'ON_ERROR_STOP=1', input=sql, timeout=timeout)
        if result.returncode != 0:
            raise RuntimeError(f'psql failed: {result.stderr.strip()[:300]}')
        return result.stdout.strip()

    def https(self, method, path, headers=None, body=None, timeout=10, host=API_HOST, form=None):
        """A TLS request through Caddy that verifies its certificate for host against the internal
        CA's root; returns (status, headers, body). A repeated response header is joined with ', '."""
        context = ssl.create_default_context(cafile=str(self.cafile))
        raw = socket.create_connection(('127.0.0.1', self.port), timeout=timeout)
        connection = http.client.HTTPSConnection(host, self.port, context=context, timeout=timeout)
        connection.sock = context.wrap_socket(raw, server_hostname=host)
        try:
            data = None if body is None else json.dumps(body).encode()
            sent = dict(headers or {})
            if data is not None:
                sent['Content-Type'] = 'application/json'
            if form is not None:
                data = urllib.parse.urlencode(form).encode()
                sent['Content-Type'] = 'application/x-www-form-urlencoded'
            connection.request(method, path, body=data, headers=sent)
            response = connection.getresponse()
            return response.status, response_headers(response.getheaders()), response.read()
        finally:
            connection.close()

    def oversized_post(self, path, length, timeout=10, host=API_HOST):
        """POST path through Caddy with Content-Length length and Expect: 100-continue, never sending the
        body: Caddy's request_body cap answers before reading it, so a cap test needs no megabyte upload
        (which the server may reset while it is still being sent). Returns (status, headers, body)."""
        context = ssl.create_default_context(cafile=str(self.cafile))
        with socket.create_connection(('127.0.0.1', self.port), timeout=timeout) as raw, \
                context.wrap_socket(raw, server_hostname=host) as connection:
            connection.sendall((f'POST {path} HTTP/1.1\r\nHost: {host}\r\nContent-Type: application/json\r\n'
                                f'Content-Length: {length}\r\nExpect: 100-continue\r\n\r\n').encode())
            response = http.client.HTTPResponse(connection, method='POST')
            response.begin()
            return response.status, response_headers(response.getheaders()), response.read()

    def keycloak_http(self, path, token):
        """Status line of GET path on Keycloak's own listener (127.0.0.1:8080 inside its container, bash
        /dev/tcp) with a bearer token read from standard input: the Admin REST API is never routed by Caddy."""
        script = ('IFS= read -r token; exec 3<>/dev/tcp/127.0.0.1/8080 && printf "GET %s HTTP/1.0\\r\\nHost: '
                  'keycloak:8080\\r\\nAuthorization: Bearer %s\\r\\n\\r\\n" "$0" "$token" >&3 && head -n1 <&3')
        return self.exec('keycloak', 'bash', '-c', script, path, input=token + '\n', timeout=60).stdout.strip()

    def keycloak_page(self, path):
        """GET path on Keycloak's own listener from inside its container; (status, headers, body)."""
        return parse_http_response(self.exec('keycloak', 'bash', '-c', BACKEND_HTTP, '127.0.0.1', '8080', path, '',
                                             input='\n', timeout=60).stdout)

    def backend_http(self, host, port, path, token='', headers=None):
        """GET http://host:port/path from inside the backend container (bash /dev/tcp resolves host with
        the container's resolver, as the JVM does), a bearer token read from standard input; returns
        (status, headers, body) of parse_http_response."""
        extra = ''.join(f'{name}: {value}\\r\\n' for name, value in (headers or {}).items())
        result = self.exec('backend', 'bash', '-c', BACKEND_HTTP, host, str(port), path, extra,
                           input=token + '\n', timeout=60)
        return parse_http_response(result.stdout)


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


def wait_healthy(live, helpers, service, timeout):
    """Polls docker inspect until the service's health check reports healthy."""
    def healthy(remaining):
        try:
            return (live.inspect(service)['State'].get('Health') or {}).get('Status') == 'healthy'
        except (subprocess.CalledProcessError, json.JSONDecodeError, IndexError):
            return False
    return helpers.poll_until(healthy, timeout, interval=2)


def basic_auth(client_id, secret):
    return 'Basic ' + base64.b64encode(
        f'{urllib.parse.quote(client_id, safe="")}:{urllib.parse.quote(secret, safe="")}'.encode()).decode()


def keycloak_checks(live, helpers, report, env_file, values, api_key, admin_password, bearer, cookie):
    """The sign-in host, Keycloak's database and role, configure-realm.sh and the machine API without
    Keycloak (step A.1, J "Live")."""
    token_path = '/realms/hookrelay/protocol/openid-connect/token'
    callback = f'https://{DASHBOARD_HOST}/auth/callback'

    def discovery_ready(remaining):
        try:
            return live.https('GET', DISCOVERY, host=AUTH_HOST, timeout=helpers.call_timeout(remaining))[0] == 200
        except (OSError, ssl.SSLError, http.client.HTTPException):
            return False
    if not helpers.poll_until(discovery_ready, 120, interval=1):
        raise RuntimeError(f'https://{AUTH_HOST}{DISCOVERY} did not answer 200 within 120 s')
    status, headers, body = live.https('GET', DISCOVERY, host=AUTH_HOST)
    plain = json.loads(body)
    issuer = f'https://{AUTH_HOST}/realms/hookrelay'
    report.check('live-auth-discovery',
                 status == 200 and plain.get('issuer') == issuer
                 and 'S256' in (plain.get('code_challenge_methods_supported') or [])
                 and headers.get('strict-transport-security') == 'max-age=31536000; includeSubDomains'
                 and headers.get('x-content-type-options') == 'nosniff'
                 and headers.get('referrer-policy') == 'no-referrer'
                 and 'server' not in headers and 'via' not in headers,
                 f'GET https://{AUTH_HOST}{DISCOVERY}: HTTP {status}, issuer {plain.get("issuer")}, '
                 f'code_challenge_methods_supported {plain.get("code_challenge_methods_supported")}, '
                 f'Strict-Transport-Security "{headers.get("strict-transport-security")}", Referrer-Policy '
                 f'"{headers.get("referrer-policy")}", Server {headers.get("server", "absent")}, '
                 f'Via {headers.get("via", "absent")}')

    hidden = {path: live.https('GET', path, host=AUTH_HOST)[0] for path in AUTH_HIDDEN_PATHS}
    # An anonymous OIDC dynamic registration attempt (PR #48 review, comment 24).
    hidden['POST /realms/hookrelay/clients-registrations/openid-connect'] = live.https(
        'POST', '/realms/hookrelay/clients-registrations/openid-connect', host=AUTH_HOST,
        body={'redirect_uris': ['https://evil.example/callback'], 'client_name': 'smoke'})[0]
    bindings = host_bindings(live.inspect('keycloak')['NetworkSettings']['Ports'])
    ports = {port: live.compose('port', 'keycloak', port, check=False).stdout.strip() for port in ('8080', '9000')}
    report.check('live-auth-hides-admin',
                 all(code == 404 for code in hidden.values()) and not bindings
                 and not any(compose_port_published(value) for value in ports.values()),
                 f'at https://{AUTH_HOST}: ' + ', '.join(f'{path} {code}' for path, code in hidden.items())
                 + f'; docker compose port keycloak 8080 "{ports["8080"]}", 9000 "{ports["9000"]}" (no host binding)')

    status, _, spoofed_body = live.https('GET', DISCOVERY, host=AUTH_HOST, headers={
        'X-Forwarded-Prefix': '/evil', 'X-Forwarded-Host': 'evil.example', 'X-Forwarded-Port': '8443',
        'X-Forwarded-Proto': 'http', 'Forwarded': 'host=evil.example;proto=http'})
    spoofed = json.loads(spoofed_body or b'{}')
    report.check('live-auth-forwarded-headers',
                 status == 200 and discovery_unchanged(plain, spoofed)
                 and b'/evil' not in spoofed_body and b'evil.example' not in spoofed_body,
                 f'forged X-Forwarded-Prefix /evil, X-Forwarded-Host, -Port, -Proto and Forwarded: HTTP {status}, '
                 f'discovery URLs unchanged: {discovery_unchanged(plain, spoofed)} '
                 f'(token_endpoint {spoofed.get("token_endpoint")})')

    verifier = secrets.token_urlsafe(32)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b'=').decode()
    login = '/realms/hookrelay/protocol/openid-connect/auth?' + urllib.parse.urlencode({
        'client_id': 'hookrelay-dashboard', 'redirect_uri': callback, 'response_type': 'code', 'scope': 'openid',
        'state': secrets.token_hex(8), 'nonce': secrets.token_hex(8), 'code_challenge': challenge,
        'code_challenge_method': 'S256'})
    status, login_headers, _ = live.https('GET', login, host=AUTH_HOST, headers={
        'Authorization': f'Bearer {bearer}', 'Cookie': f'KEYCLOAK_IDENTITY={cookie}'})
    session_values = [part.split('=', 1)[1].split(';', 1)[0] for part in re.split(r',\s*(?=[A-Za-z_]+=)',
                      login_headers.get('set-cookie', '')) if '=' in part]
    session_values = [value for value in session_values if len(value) >= 8]
    # An action-token link (password reset, email verification) and a logout with an ID token: both
    # carry a credential in the query string, which the access log must replace.
    action_token = 'synthetic-action-token-' + secrets.token_hex(16)
    id_token_hint = 'synthetic-id-token-' + secrets.token_hex(16)
    live.https('GET', '/realms/hookrelay/login-actions/action-token?' + urllib.parse.urlencode(
        {'key': action_token, 'client_id': 'hookrelay-dashboard'}), host=AUTH_HOST)
    live.https('GET', '/realms/hookrelay/protocol/openid-connect/logout?' + urllib.parse.urlencode(
        {'id_token_hint': id_token_hint}), host=AUTH_HOST)
    caddy_log = live.compose('logs', '--no-color', 'caddy').stdout
    # The login's state and nonce are replaced too (PR #53 review and FRONTEND_PLAN F.3: the sign-in's state never reaches
    # the access log); the code challenge is a hash and stays, so the request can be found by it.
    query = urllib.parse.parse_qs(urllib.parse.urlsplit(login).query)
    leaked = [label for label, value in [('bearer token', bearer), ('cookie', cookie), ('action token', action_token),
                                         ('id_token_hint', id_token_hint), ('state', query['state'][0]),
                                         ('nonce', query['nonce'][0])]
              + [(f'Set-Cookie value {index}', value) for index, value in enumerate(session_values)] if value in caddy_log]
    # The query filter re-encodes the logged query string with sorted keys, so the login request is
    # found by its path, its code challenge and the replaced state rather than by the exact URL.
    logged = any('/realms/hookrelay/protocol/openid-connect/auth?' in line and f'code_challenge={challenge}' in line
                 and 'state=REDACTED' in line and 'nonce=REDACTED' in line for line in caddy_log.splitlines())
    report.check('live-auth-log-redaction',
                 status == 200 and session_values and not leaked and logged and 'key=REDACTED' in caddy_log
                 and 'id_token_hint=REDACTED' in caddy_log,
                 f'login page HTTP {status} with Authorization: Bearer and a Cookie sent and {len(session_values)} '
                 f'Keycloak session cookies set, an action-token link and a logout with id_token_hint: the access '
                 f'log records the requests and none of the values' + (f'; leaked: {leaked}' if leaked else ''))

    environment = isolated_compose_env(HOOKRELAY_COMPOSE=' '.join(live.command))
    ensured = subprocess.run(['bash', str(ENSURE_KEYCLOAK_DATABASE)], text=True, capture_output=True,
                             env=environment, check=False, timeout=120)
    refusals = {}
    for user, database in (('hookrelay', 'keycloak'), ('keycloak', 'hookrelay')):
        result = live.exec('postgres', 'psql', '-U', user, '-d', database, '-At', '-c', 'SELECT 1', timeout=60)
        refusals[f'{user} -> {database}'] = (result.returncode != 0
                                              and f'permission denied for database "{database}"' in result.stderr)
    keycloak_role = live.psql("SELECT rolsuper, rolcreatedb, rolcreaterole, rolreplication, rolbypassrls, rolconnlimit "
                              "FROM pg_roles WHERE rolname = 'keycloak';"
                              "SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname = 'keycloak';"
                              "SHOW log_statement;")
    realm_rows = live.psql("SELECT count(*) FROM realm WHERE name = 'hookrelay';", database='keycloak')
    postgres_log = live.compose('logs', '--no-color', 'postgres').stdout
    password_logged = values['keycloak-db-password'] in postgres_log
    report.check('live-keycloak-database',
                 ensured.returncode == 0 and all(refusals.values()) and realm_rows == '1' and not password_logged
                 and keycloak_role.splitlines() == ['f|f|f|f|f|20', 'keycloak', 'all'],
                 f'ensure-keycloak-database.sh on the existing volume: exit {ensured.returncode}; psql refusals '
                 f'(permission denied for database): {refusals}; role keycloak no superuser, CREATEDB, CREATEROLE, '
                 f'REPLICATION or BYPASSRLS, CONNECTION LIMIT 20, owns database keycloak: '
                 f'{keycloak_role.splitlines()[:2]}; realm rows {realm_rows}; with log_statement=all the Keycloak '
                 f'database password is in the postgres log: {password_logged}'
                 + ('' if ensured.returncode == 0 else f'; {ensured.stderr.strip()[-200:]}'))

    # The operator procedure of docs/runbooks/keycloak-operations.md: stop Keycloak, create a bootstrap
    # administrator with the server's own options (here non-interactively through --password:env), start
    # Keycloak, then configure the realm (twice: it is idempotent).
    live.compose('stop', 'keycloak')
    bootstrap_environment = dict(environment, HR_SMOKE_ADMIN_PASSWORD=admin_password)
    bootstrap = subprocess.run(live.command + [
        'run', '--rm', '--no-deps', '-T', '-e', 'HR_SMOKE_ADMIN_PASSWORD', 'keycloak',
        '--config-file=/run/secrets/keycloak.conf', 'bootstrap-admin', 'user', '--optimized',
        '--username', SMOKE_ADMIN, '--password:env', 'HR_SMOKE_ADMIN_PASSWORD'],
        text=True, capture_output=True, env=bootstrap_environment, check=False, timeout=300)
    live.compose('start', 'keycloak')
    restarted = wait_healthy(live, helpers, 'keycloak', 300)
    configure_environment = dict(environment, HOOKRELAY_ENV_FILE=str(env_file))
    runs = [subprocess.run(['bash', str(CONFIGURE_REALM), '--admin-user', SMOKE_ADMIN], text=True, capture_output=True,
                           input=admin_password + '\n', env=configure_environment, check=False, timeout=600)
            for _ in range(2)]
    dashboard_secret = values['keycloak-dashboard-client-secret']
    admin_secret = values['hookrelay.console.keycloak-admin.client-secret']
    bogus_code = {'grant_type': 'authorization_code', 'code': 'not-a-code', 'redirect_uri': callback}
    dashboard_ok = live.https('POST', token_path, host=AUTH_HOST, form=bogus_code,
                              headers={'Authorization': basic_auth('hookrelay-dashboard', dashboard_secret)})
    dashboard_wrong = live.https('POST', token_path, host=AUTH_HOST, form=bogus_code,
                                 headers={'Authorization': basic_auth('hookrelay-dashboard', secrets.token_urlsafe(32))})
    granted = live.https('POST', token_path, host=AUTH_HOST, form={'grant_type': 'client_credentials'},
                         headers={'Authorization': basic_auth('hookrelay-backend-admin', admin_secret)})
    service_token = json.loads(granted[2] or b'{}').get('access_token', '')
    users = live.keycloak_http('/admin/realms/hookrelay/users?max=1', service_token)
    clients = live.keycloak_http('/admin/realms/hookrelay/clients', service_token)
    password_grant = live.https('POST', token_path, host=AUTH_HOST, form={
        'grant_type': 'password', 'client_id': 'admin-cli', 'username': SMOKE_ADMIN, 'password': admin_password})
    report.check('live-configure-realm',
                 bootstrap.returncode == 0 and bool(restarted) and all(run.returncode == 0 for run in runs)
                 and dashboard_ok[0] == 400 and b'invalid_grant' in dashboard_ok[2] and dashboard_wrong[0] == 401
                 and granted[0] == 200 and ' 200 ' in users + ' ' and ' 403 ' in clients + ' '
                 and password_grant[0] == 400 and b'unauthorized_client' in password_grant[2]
                 and 'default-roles-hookrelay grants no offline_access' in runs[1].stdout,
                 f'bootstrap-admin user --optimized with the server\'s options: exit {bootstrap.returncode}; Keycloak '
                 f'healthy again: {bool(restarted)}; configure-realm.sh twice: exit {[run.returncode for run in runs]}; '
                 f'dashboard client_secret_basic accepted (bogus code HTTP {dashboard_ok[0]} invalid_grant), wrong '
                 f'secret HTTP {dashboard_wrong[0]}; hookrelay-backend-admin client_credentials HTTP {granted[0]}, '
                 f'Admin API users "{users}", clients "{clients}"; admin-cli password grant HTTP {password_grant[0]}'
                 + ''.join(f'; run {index}: {run.stderr.strip()[-200:]}' for index, run in enumerate(runs) if run.returncode)
                 + ('' if bootstrap.returncode == 0 else f'; bootstrap: {bootstrap.stderr.strip()[-200:]}'))

    # The admin console signs in at its realm's frontend URL, not at KC_HOSTNAME_ADMIN: configure-realm.sh
    # points realm master, and only it, at the SSH tunnel (game day 3, R9.2-GD3-GA2-ADMIN-URL). Read on
    # Keycloak's own listener; realm master stays unreachable at the edge.
    tunnel = KEYCLOAK_ENVIRONMENT['KC_HOSTNAME_ADMIN']
    console_status, _, console_body = live.keycloak_page('/admin/master/console/')
    issuers = {name: issuer_of(live.keycloak_page(f'/realms/{name}/.well-known/openid-configuration')[2])
               for name in ('master', 'hookrelay')}
    edge_status = live.https('GET', '/realms/master/.well-known/openid-configuration', host=AUTH_HOST)[0]
    report.check('live-admin-console-tunnel',
                 console_status == 200 and console_sign_in_url(console_body) == tunnel and edge_status == 404
                 and issuers == {'master': f'{tunnel}/realms/master', 'hookrelay': issuer},
                 f'admin console HTTP {console_status}, signs in at {console_sign_in_url(console_body)}; issuers {issuers}; '
                 f'realm master at the edge HTTP {edge_status}')

    # SMTP off, the smoke's and every deployment's default (staging enables it for a verification window
    # only): configure-realm.sh cleared the realm's SMTP server and turned "Forgot password" off
    # (decision D-A20), and the running image trusts no eMudhra root and blocks the cross-certified
    # eMudhra intermediates of deploy/keycloak/Dockerfile (decision D-A21; scripts/check-keycloak-trust.py).
    trust = load_trust_check()
    kcadm_config = '/tmp/kcadm.smoke'
    signed_in = subprocess.run(live.command + [
        'exec', '-T', '-e', 'KC_CLI_PASSWORD', 'keycloak', '/opt/keycloak/bin/kcadm.sh', 'config', 'credentials',
        '--config', kcadm_config, '--server', 'http://localhost:8080', '--realm', 'master', '--user', SMOKE_ADMIN],
        text=True, capture_output=True, env=dict(environment, KC_CLI_PASSWORD=admin_password), stdin=subprocess.DEVNULL,
        check=False, timeout=120)
    realm_settings = live.exec('keycloak', '/opt/keycloak/bin/kcadm.sh', 'get', 'realms/hookrelay', '--fields',
                               'resetPasswordAllowed,smtpServer', '--config', kcadm_config, timeout=120)
    cooldowns = {}
    for action in ('VERIFY_EMAIL', 'UPDATE_EMAIL'):
        action_config = live.exec('keycloak', '/opt/keycloak/bin/kcadm.sh', 'get',
                                  f'authentication/required-actions/{action}/config', '-r', 'hookrelay',
                                  '--config', kcadm_config, timeout=120)
        try:
            document = json.loads(action_config.stdout or '{}')
        except json.JSONDecodeError:
            document = None
        config = document.get('config') if isinstance(document, dict) else None
        cooldowns[action] = config.get('emailResendCooldownSeconds') if isinstance(config, dict) else None
    live.exec('keycloak', 'rm', '-f', kcadm_config, timeout=30)
    try:
        realm = json.loads(realm_settings.stdout or '{}')
    except json.JSONDecodeError:
        realm = {}
    listing = live.exec('keycloak', 'keytool', '-list', '-v', '-cacerts', '-storepass', 'changeit', timeout=120).stdout
    blocked = live.exec('keycloak', 'bash', '-c', trust.BLOCKED_CERTS, timeout=60).stdout
    trust_findings = trust.trust_problems(
        listing, blocked, trust.expected_fingerprints(KEYCLOAK_DOCKERFILE.read_text(encoding='utf-8')))
    report.check('live-keycloak-smtp-off',
                 signed_in.returncode == 0 and realm_settings.returncode == 0 and realm.get('resetPasswordAllowed') is False
                 and not realm.get('smtpServer') and 'forgot password off' in runs[1].stdout and not trust_findings
                 and set(cooldowns.values()) == {'120'},
                 f'realm hookrelay: resetPasswordAllowed {realm.get("resetPasswordAllowed")!r}, smtpServer '
                 f'{"empty" if not realm.get("smtpServer") else "set"}; emailResendCooldownSeconds {cooldowns}; '
                 f'trust store {listing.count("trustedCertEntry")} '
                 f'entries; findings {trust_findings or "none"}'
                 + ('' if signed_in.returncode == 0 else f'; sign-in: {signed_in.stderr.strip()[-200:]}'))

    # PR #48 review, comment 1: the backend reaches Keycloak by the host names of its own configuration,
    # and each must resolve to Keycloak's edge address alone, the only one the host policy lets the
    # backend open (the service name keycloak resolves to the data address; shown for the record).
    backend_environment = dict(item.split('=', 1) for item in live.inspect('backend')['Config']['Env'] if '=' in item)
    jwks = urllib.parse.urlsplit(backend_environment.get('HOOKRELAY_OIDC_JWKS_URI', ''))
    admin = urllib.parse.urlsplit(backend_environment.get('HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL', ''))
    names = sorted({jwks.hostname or '', admin.hostname or '', 'keycloak'} - {''})
    resolved = {name: ipv4_addresses(live.exec('backend', 'getent', 'ahostsv4', name, timeout=30).stdout)
                for name in names}
    jwks_status, _, jwks_body = live.backend_http(jwks.hostname or '', jwks.port or 80, jwks.path)
    users_status = live.backend_http(admin.hostname or '', admin.port or 80,
                                     admin.path.rstrip('/') + '/admin/realms/hookrelay/users?max=1',
                                     token=service_token)[0]
    edge_only = all(resolved.get(url.hostname) == [ADDRESSES['keycloak']['edge']] for url in (jwks, admin))
    report.check('live-backend-keycloak-by-name',
                 edge_only and jwks_status == 200 and '"keys"' in jwks_body and users_status == 200,
                 f'inside the backend: getent ahostsv4 {resolved}; GET {jwks.geturl()} HTTP {jwks_status}; GET '
                 f'{admin.geturl().rstrip("/")}/admin/realms/hookrelay/users with the hookrelay-backend-admin token '
                 f'HTTP {users_status} (the host policy admits the backend to {ADDRESSES["keycloak"]["edge"]}:8080 only)')

    # PR #48 review, comment 11: only Caddy's forwarded headers count. The backend is an edge peer as
    # well; with backchannel-dynamic, forged headers it sends would otherwise rewrite the backchannel
    # URLs of the discovery document (and the client address of Keycloak's events and sessions).
    _, _, plain_body = live.backend_http(jwks.hostname or '', jwks.port or 80, DISCOVERY)
    forged_status, _, forged_body = live.backend_http(jwks.hostname or '', jwks.port or 80, DISCOVERY, headers={
        'X-Forwarded-Host': 'evil.example', 'X-Forwarded-Proto': 'https', 'X-Forwarded-Port': '8443',
        'X-Forwarded-For': '203.0.113.7'})
    try:
        plain_backchannel, forged_backchannel = json.loads(plain_body), json.loads(forged_body)
    except ValueError:
        plain_backchannel, forged_backchannel = {}, {}
    report.check('live-keycloak-trusted-proxy',
                 forged_status == 200 and 'evil.example' not in forged_body
                 and discovery_unchanged(plain_backchannel, forged_backchannel),
                 f'discovery from the backend (not a trusted proxy) with forged X-Forwarded-Host, -Proto, -Port and '
                 f'-For: HTTP {forged_status}, URLs unchanged: {discovery_unchanged(plain_backchannel, forged_backchannel)} '
                 f'(token_endpoint {forged_backchannel.get("token_endpoint")})')

    live.compose('stop', 'keycloak')
    status_401 = live.https('GET', '/v1/endpoints')[0]
    status_202, _, accepted = live.https('POST', '/v1/events', {'X-Api-Key': api_key},
                                         {'eventType': 'smoke.keycloak.down', 'data': {'synthetic': True}})
    sign_in = live.https('GET', DISCOVERY, host=AUTH_HOST)[0]
    report.check('live-api-without-keycloak', status_401 == 401 and status_202 == 202 and sign_in in (502, 503, 504),
                 f'with Keycloak stopped: GET https://{API_HOST}/v1/endpoints HTTP {status_401}, POST /v1/events with '
                 f'the API key HTTP {status_202}, the sign-in host HTTP {sign_in}')


def own_503_problems(status, headers, body, problem, retry_after):
    """How a response differs from Caddy's own 503 (check_own_503): an empty list when it matches."""
    problems = []
    if status != 503:
        return [f'HTTP {status}, expected 503']
    expected = {name.lower(): value for name, value in OWN_503_HEADERS.items()}
    expected.update({'retry-after': str(retry_after), 'strict-transport-security': 'max-age=31536000; includeSubDomains'})
    problems += [f'{name}: {headers.get(name)!r}, expected {value!r}' for name, value in expected.items()
                 if headers.get(name) != value]
    problems += [f'{name} present' for name in ('server', 'x-request-id') if name in headers]
    try:
        document = json.loads(body)
    except ValueError:
        document = None
    if document != problem:
        problems.append(f'body is not the API\'s database problem {problem}')
    return problems


def own_error_problems(status, headers, body, expected_status):
    """How a response differs from Caddy's own error expected_status with the edge headers (follow-up of R9.2-D2):
    Caddy's status, an empty body, HSTS, nosniff, Referrer-Policy no-referrer, no Server banner and no
    X-Request-Id (the request never reached the API); an empty list when it matches."""
    if status != expected_status:
        return [f'HTTP {status}, expected {expected_status}']
    expected = {name.lower(): value for name, value in OWN_ERROR_HEADERS.items()}
    problems = [f'{name}: {headers.get(name)!r}, expected {value!r}' for name, value in expected.items()
                if headers.get(name) != value]
    problems += [f'{name} present' for name in ('server', 'via', 'x-request-id') if name in headers]
    if body:
        problems.append(f'a body of {len(body)} bytes, expected none')
    return problems


def error_log_entries(caddy_log, values):
    """Caddy's error-log entries (logger http.log.error.*, written by the global logger edge-errors) in caddy_log, and the
    sorted labels of the values that appear in one of them."""
    entries = [line for line in caddy_log.splitlines() if '"logger":"http.log.error.' in line]
    return entries, sorted(label for label, value in values.items() if value and any(value in entry for entry in entries))


# Sign-in requests whose query strings carry every value the error log redacts: an authorization
# request, a login action, an action-token link, a logout and a callback on the sign-in host.
ERROR_LOG_PROBES = {
    '/realms/hookrelay/protocol/openid-connect/auth': ('state', 'nonce', 'login_hint'),
    '/realms/hookrelay/login-actions/authenticate': ('session_code', 'client_data'),
    '/realms/hookrelay/login-actions/action-token': ('key',),
    '/realms/hookrelay/protocol/openid-connect/logout': ('id_token_hint',),
    '/realms/hookrelay/account/': ('code', 'state', 'session_state', 'iss'),
}


def error_log_probe_matches(entries, marker, paths=ERROR_LOG_PROBES, host=AUTH_HOST):
    """Sorted probe paths logged as Caddy error entries for host with this run's probe marker."""
    matched = set()
    for entry in entries:
        start = entry.find('{')
        if start < 0:
            continue
        try:
            record = json.loads(entry[start:])
        except ValueError:
            continue
        if not isinstance(record, dict):
            continue
        request = record.get('request')
        if not isinstance(request, dict):
            continue
        if str(request.get('host') or '').split(':', 1)[0] != host:
            continue
        path, _, query = str(request.get('uri') or '').partition('?')
        if path in paths and urllib.parse.parse_qs(query).get('probe') == [marker]:
            matched.add(path)
    return sorted(matched)


def error_log_checks(live, helpers, report):
    """PR #53 review, DEPLOY 1: while an upstream is down, Caddy's global logger edge-errors (never a site's
    access log) writes an error entry with the request's URI and headers. Keycloak is already stopped
    (live-api-without-keycloak); the frontend is stopped here, and every probe request on both hosts
    must produce an error entry matching this run's probe marker that carries none of the synthetic values."""
    live.compose('stop', 'frontend')
    synthetic = {key: f'synthetic-{key}-' + secrets.token_hex(16) for key in ERROR_LOG_QUERY_KEYS}
    referer = 'synthetic-referer-' + secrets.token_hex(16)
    # Non-sensitive per-run marker (outside ERROR_LOG_QUERY_KEYS so Caddy keeps it in request.uri);
    # distinguishes each of these probe entries from earlier smoke entries on AUTH_HOST and DASHBOARD_HOST.
    marker = 'probe-' + secrets.token_hex(12)
    dashboard_probes = {'/auth/callback': DASHBOARD_REDACTED_QUERY_KEYS}

    def send_probes(probes, host):
        return {
            path: live.https(
                'GET',
                path + '?' + urllib.parse.urlencode(dict({key: synthetic[key] for key in keys}, probe=marker)),
                host=host,
                headers={'Referer': f'https://{host}/?code={referer}'},
            )[0]
            for path, keys in probes.items()
        }

    auth_statuses = send_probes(ERROR_LOG_PROBES, AUTH_HOST)
    dashboard_statuses = send_probes(dashboard_probes, DASHBOARD_HOST)
    all_statuses = list(auth_statuses.values()) + list(dashboard_statuses.values())
    values = dict(synthetic, Referer=referer)
    observed = {}

    def all_probes_logged(remaining):
        try:
            caddy_log = live.compose('logs', '--no-color', 'caddy', timeout=helpers.call_timeout(remaining)).stdout
        except subprocess.TimeoutExpired:
            return False
        entries, leaked = error_log_entries(caddy_log, values)
        auth_matched = error_log_probe_matches(entries, marker, ERROR_LOG_PROBES, AUTH_HOST)
        dashboard_matched = error_log_probe_matches(entries, marker, dashboard_probes, DASHBOARD_HOST)
        observed.update(auth_matched=auth_matched, dashboard_matched=dashboard_matched, leaked=leaked)
        return len(auth_matched) == len(ERROR_LOG_PROBES) and len(dashboard_matched) == len(dashboard_probes)

    logged = bool(helpers.poll_until(all_probes_logged, 15, interval=0.5))
    auth_matched = observed.get('auth_matched', [])
    dashboard_matched = observed.get('dashboard_matched', [])
    leaked = observed.get('leaked', [])
    report.check('live-error-log-redaction',
                 all(status in (502, 503, 504) for status in all_statuses) and logged and not leaked,
                 f'with the frontend and Keycloak stopped: {len(auth_statuses)} {AUTH_HOST} and '
                 f'{len(dashboard_statuses)} {DASHBOARD_HOST} requests with synthetic {", ".join(ERROR_LOG_QUERY_KEYS)} '
                 f'and Referer answered {sorted(set(all_statuses))}; Caddy error entries matched '
                 f'{AUTH_HOST} {len(auth_matched)}/{len(ERROR_LOG_PROBES)}, '
                 f'{DASHBOARD_HOST} {len(dashboard_matched)}/{len(dashboard_probes)}; values in them: {leaked or "none"}')


# The dashboard's run-time settings of the image (frontend/Dockerfile) that the live smoke expects.
FRONTEND_USER = '1000:1000'
FRONTEND_NODE_OPTIONS = '--max-old-space-size=384'


def dashboard_checks(live, helpers, report):
    """The dashboard host and the frontend container (FRONTEND_PLAN step F.3, H.2 and H.3)."""
    def dashboard_ready(remaining):
        try:
            return live.https('GET', '/healthz', host=DASHBOARD_HOST, timeout=helpers.call_timeout(remaining))[0] == 200
        except (OSError, ssl.SSLError, http.client.HTTPException):
            return False
    if not helpers.poll_until(dashboard_ready, 120, interval=1):
        raise RuntimeError(f'https://{DASHBOARD_HOST}/healthz did not answer 200 within 120 s')
    status, headers, body = live.https('GET', '/healthz', host=DASHBOARD_HOST)
    favicon_status, favicon_headers, _ = live.https('GET', '/favicon.ico', host=DASHBOARD_HOST)
    login_status, login_headers, _ = live.https('GET', '/auth/login?returnTo=%2Forganizations', host=DASHBOARD_HOST)
    location = login_headers.get('location', '')
    forged = live.https('POST', '/auth/logout', host=DASHBOARD_HOST, form={},
                        headers={'Origin': 'https://evil.localhost'})[0]
    csp = headers.get('content-security-policy', '')
    nonce_csp = "frame-ancestors 'none'" in csp and "'nonce-" in csp
    authorization = f'https://{AUTH_HOST}/realms/hookrelay/protocol/openid-connect/auth?'

    def edge_headers(found):
        hsts = re.search(r'max-age=(\d+)', found.get('strict-transport-security', ''))
        return (hsts is not None and int(hsts.group(1)) >= 31_536_000 and found.get('referrer-policy') == 'same-origin'
                and found.get('x-content-type-options') == 'nosniff' and 'server' not in found and 'via' not in found)
    report.check('live-dashboard-edge',
                 status == 200 and body == b'ok' and edge_headers(headers) and nonce_csp
                 and favicon_status == 200 and edge_headers(favicon_headers)
                 and login_status == 303 and location.startswith(authorization) and forged == 403,
                 f'GET https://{DASHBOARD_HOST}/healthz HTTP {status} {body[:8]!r}, Strict-Transport-Security '
                 f'"{headers.get("strict-transport-security")}", Referrer-Policy "{headers.get("referrer-policy")}", '
                 f'X-Content-Type-Options {headers.get("x-content-type-options")}, Server '
                 f'{headers.get("server", "absent")}, Via {headers.get("via", "absent")}, nonce CSP with '
                 f'frame-ancestors none: {nonce_csp}; /favicon.ico HTTP '
                 f'{favicon_status}, Referrer-Policy "{favicon_headers.get("referrer-policy")}"; /auth/login HTTP '
                 f'{login_status} to the sign-in host: {location.startswith(authorization)}; POST /auth/logout with '
                 f'Origin https://evil.localhost HTTP {forged}')

    # F.4 review S1: Caddy refuses a stash body above 1 KiB before the dashboard reads it; a small one
    # still reaches the stash's handler, whose own checks answer (a malformed token: 400).
    dashboard_origin = {'Origin': f'https://{DASHBOARD_HOST}'}
    oversized = live.https('POST', '/invitations/stash', headers=dashboard_origin, host=DASHBOARD_HOST,
                           body={'token': 'x' * 2048})[0]
    small = live.https('POST', '/invitations/stash', headers=dashboard_origin, host=DASHBOARD_HOST,
                       body={'token': 'hri_short'})[0]
    report.check('live-dashboard-stash-cap', oversized == 413 and small == 400,
                 f'POST /invitations/stash with a 2 KB JSON body HTTP {oversized} (Caddy\'s request_body limit), with a '
                 f'small malformed one HTTP {small} (the stash handler)')

    query = urllib.parse.parse_qs(urllib.parse.urlsplit(location).query)
    login_state, login_nonce = query.get('state', [''])[0], query.get('nonce', [''])[0]
    synthetic = {'code': 'synthetic-code-' + secrets.token_hex(16), 'state': 'synthetic-state-' + secrets.token_hex(16),
                 'session_state': 'synthetic-session-' + secrets.token_hex(16),
                 'iss': f'https://{AUTH_HOST}/realms/hookrelay'}
    callback_status = live.https('GET', '/auth/callback?' + urllib.parse.urlencode(synthetic), host=DASHBOARD_HOST)[0]
    caddy_log = live.compose('logs', '--no-color', 'caddy').stdout
    values = dict(synthetic, **{'login state': login_state, 'login nonce': login_nonce})
    values.pop('iss')
    leaked = sorted(label for label, value in values.items() if value and value in caddy_log)
    logged = [line for line in caddy_log.splitlines() if '/auth/callback' in line and DASHBOARD_HOST in line]
    report.check('live-dashboard-log-redaction',
                 callback_status == 400 and bool(logged) and not leaked and bool(login_state) and bool(login_nonce),
                 f'GET /auth/callback with synthetic code, state, session_state and iss: HTTP {callback_status} '
                 f'(no login transaction); Caddy logged it {len(logged)} time(s); the login redirect carried a state '
                 f'and a nonce: {bool(login_state and login_nonce)}; values in Caddy\'s log: {leaked or "none"}')

    inspected = live.inspect('frontend')
    environment = dict(item.split('=', 1) for item in inspected['Config']['Env'] if '=' in item)
    touch = live.exec('frontend', 'touch', '/app/probe')
    tmp_write = live.exec('frontend', 'sh', '-c', 'echo probe > /tmp/probe && rm /tmp/probe')
    mounted = sorted(live.exec('frontend', 'ls', '/run/secrets').stdout.split())
    refused = secret_variables(environment)
    health = (inspected['State'].get('Health') or {}).get('Status')
    report.check('live-frontend-hardening',
                 inspected['Config']['User'] == FRONTEND_USER and inspected['HostConfig']['ReadonlyRootfs'] is True
                 and 'ALL' in (inspected['HostConfig'].get('CapDrop') or []) and not inspected['HostConfig'].get('CapAdd')
                 and touch.returncode != 0 and 'Read-only file system' in touch.stderr and tmp_write.returncode == 0
                 and mounted == ['keycloak-dashboard-client-secret'] and not refused
                 and environment.get('NODE_OPTIONS') == FRONTEND_NODE_OPTIONS and health == 'healthy',
                 f'frontend user {inspected["Config"]["User"]}, CapDrop {inspected["HostConfig"].get("CapDrop")}, '
                 f'ReadonlyRootfs {inspected["HostConfig"]["ReadonlyRootfs"]} (touch /app/probe: '
                 f'"{touch.stderr.strip()}"; /tmp writable: {tmp_write.returncode == 0}), health {health}, '
                 f'/run/secrets {mounted}, secret variables {refused or "none"}, NODE_OPTIONS '
                 f'{environment.get("NODE_OPTIONS")}')


def monitoring_get(live, helpers, service, url, password=''):
    """(status, body) of GET url from inside service's network namespace (MONITORING_HTTP)."""
    # Not --read-only: Docker rewrites /etc/resolv.conf of a container that joins a namespace with a
    # gateway network (Alertmanager's alert-egress), which a read-only root refuses.
    result = subprocess.run(['docker', 'run', '--rm', '-i', '--network', f'container:{live.container(service)}',
                             '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges:true',
                             '--user', '65534:65534', helpers.RECEIVER_IMAGE, 'python3', '-c', MONITORING_HTTP, url],
                            input=password + '\n', text=True, capture_output=True, timeout=60, check=False)
    if result.returncode != 0:
        raise RuntimeError(f'GET {url} in {service} failed: {result.stderr.strip()[-200:]}')
    data = json.loads(result.stdout)
    return data['status'], data['body']


def monitoring_json(live, helpers, service, url, password=''):
    status, body = monitoring_get(live, helpers, service, url, password)
    if status != 200:
        raise RuntimeError(f'GET {url} in {service}: HTTP {status}')
    return json.loads(body)


def monitoring_checks(live, helpers, report, values, rule_names):
    """ADR-040 on the running topology: Prometheus scrapes both targets with the local profile's
    instance names and the environment label, loads every rule, sends to Alertmanager only, and runs
    with its retention and without its lifecycle API; Alertmanager runs the rendered email receivers
    with TLS and the password as a file; Grafana refuses anonymous access, provisions its data source
    and the three dashboards, and loads no bundled data source but Prometheus."""
    prometheus = 'http://127.0.0.1:9090'

    def targets(remaining):
        try:
            found = monitoring_json(live, helpers, 'prometheus', f'{prometheus}/api/v1/targets')['data']['activeTargets']
        except (RuntimeError, subprocess.TimeoutExpired, ValueError):
            return None
        health = {target['labels']['job']: (target['health'], target['labels'].get('instance')) for target in found}
        jobs = ('hookrelay-backend', 'rabbitmq', 'alertmanager')
        return health if all(health.get(job, ('',))[0] == 'up' for job in jobs) else None
    health = helpers.poll_until(targets, 120, interval=3)
    groups = monitoring_json(live, helpers, 'prometheus', f'{prometheus}/api/v1/rules')['data']['groups']
    loaded = {rule['name'] for group in groups for rule in group['rules']}
    managers = monitoring_json(live, helpers, 'prometheus', f'{prometheus}/api/v1/alertmanagers')['data']
    active = [entry['url'] for entry in managers['activeAlertmanagers']]
    flags = monitoring_json(live, helpers, 'prometheus', f'{prometheus}/api/v1/status/flags')['data']
    configured = monitoring_json(live, helpers, 'prometheus', f'{prometheus}/api/v1/status/config')['data']['yaml']
    status = monitoring_json(live, helpers, 'alertmanager', 'http://127.0.0.1:9093/api/v2/status')
    original = status['config']['original']
    email = (original.count('email_configs:') == 2 and 'smtp_require_tls: true' in original
             and 'smtp_force_implicit_tls: false' in original
             and 'smtp_auth_password_file: /run/secrets/alertmanager-smtp-password' in original
             and f'smtp_smarthost: {SMOKE_SMTP_HOST}:587' in original
             and values['alertmanager-smtp-password'] not in original)
    # The dead man's switch and its failure signal (decision 47): webhooks that read their URL from the
    # secret files; neither URL (each holds the check's secret) is in the configuration Alertmanager
    # reports or in its log, and the mounted /fail URL is the ping URL with /fail (render-secrets.sh).
    heartbeat_url = values['alertmanager-heartbeat-url']
    fail_url = values['alertmanager-heartbeat-fail-url']
    heartbeat_log = live.compose('logs', '--no-color', 'alertmanager', check=False).stdout
    pinging = (original.count('webhook_configs:') == 2 and 'url_file: /run/secrets/alertmanager-heartbeat-url' in original
               and 'url_file: /run/secrets/alertmanager-heartbeat-fail-url' in original
               and original.count('send_resolved: false') == 2 and original.count('max_alerts: 1') == 2
               and 'payload:' not in original and heartbeat_url not in original + heartbeat_log
               and heartbeat_url.rsplit('/', 1)[-1] not in original + heartbeat_log)
    derived = live.exec('alertmanager', 'cat', '/run/secrets/alertmanager-heartbeat-fail-url').stdout == fail_url
    # The input of HookRelayAlertEmailFailing: Alertmanager's email counter, scraped, from Alertmanager's start.
    query = urllib.parse.urlencode(
        {'query': 'count(alertmanager_notifications_failed_total{job="alertmanager",integration="email"})'})
    counted = monitoring_json(live, helpers, 'prometheus', f'{prometheus}/api/v1/query?{query}')['data']['result']
    scraped = bool(counted) and int(counted[0]['value'][1]) > 0
    mounted = sorted(live.exec('alertmanager', 'ls', '/run/secrets').stdout.split())
    # The limits the engine applied (docker inspect), compared with the resolved configuration. docker
    # stats is a usage sample only: under some runtimes (sysbox) it prints the host's memory as the limit.
    resolved = json.loads(live.compose('config', '--format', 'json').stdout)['services']
    applied, wanted = {}, {}
    for name in MONITORING_USERS:
        host_config = live.inspect(name)['HostConfig']
        applied[name] = (host_config.get('Memory'), host_config.get('NanoCpus'))
        wanted[name] = (memory_limit(resolved[name]), configured_nano_cpus(resolved[name]))
    limits_applied = all(applied[name] == wanted[name] and None not in wanted[name] for name in MONITORING_USERS)
    # The edge's CPU cap (rule caddy-edge), as the engine applied it.
    caddy_nano_cpus = live.inspect('caddy')['HostConfig'].get('NanoCpus')
    caddy_wanted = configured_nano_cpus(resolved['caddy'])
    report.check('live-edge-cpu-cap',
                 caddy_wanted is not None and caddy_nano_cpus == caddy_wanted
                 and caddy_cpu_problem(resolved['caddy']) is None,
                 f'caddy NanoCpus {caddy_nano_cpus}, configured {caddy_wanted}')
    usage = subprocess.run(['docker', 'stats', '--no-stream', '--format', '{{.Name}} {{.MemUsage}} {{.CPUPerc}}',
                            *(live.container(name) for name in MONITORING_USERS)],
                           text=True, capture_output=True, check=False, timeout=60).stdout.split('\n')
    report.check('live-monitoring',
                 health and health.get('hookrelay-backend') == ('up', BACKEND_INSTANCE)
                 and health.get('rabbitmq') == ('up', RABBITMQ_INSTANCE)
                 and health.get('alertmanager') == ('up', ALERTMANAGER_INSTANCE) and scraped and loaded == rule_names
                 and active == [f'http://{PROMETHEUS_TO_ALERTMANAGER[1]}:{PROMETHEUS_TO_ALERTMANAGER[2]}/api/v2/alerts']
                 and 'environment: smoke' in configured and flags.get('storage.tsdb.retention.time') == '15d'
                 # Prometheus's size units are binary: 2GB is printed as 2GiB.
                 and flags.get('storage.tsdb.retention.size') in ('2GB', '2GiB') and flags.get('web.enable-lifecycle') == 'false'
                 and flags.get('web.enable-admin-api') == 'false' and flags.get('web.external-url') == PROMETHEUS_EXTERNAL_URL
                 and email and pinging and derived
                 and mounted == ['alertmanager-heartbeat-fail-url', 'alertmanager-heartbeat-url', 'alertmanager-smtp-password']
                 and limits_applied,
                 f'targets {health}; {len(loaded)} of {len(rule_names)} rules loaded; active Alertmanagers {active}; '
                 f'external label environment: {"smoke" if "environment: smoke" in configured else "missing"}; retention '
                 f'{flags.get("storage.tsdb.retention.time")}/{flags.get("storage.tsdb.retention.size")}, lifecycle API '
                 f'{flags.get("web.enable-lifecycle")}, admin API {flags.get("web.enable-admin-api")}, external URL '
                 f'{flags.get("web.external-url")}; Alertmanager runs '
                 f'the rendered email receivers with TLS required and the password as a file: {email}; the heartbeat '
                 f'and heartbeat-fail receivers ping through url_file, with neither URL in its configuration or its log: '
                 f'{pinging}; the mounted /fail URL is the ping URL with /fail: {derived}; Prometheus holds '
                 f'alertmanager_notifications_failed_total{{integration="email"}} of job alertmanager: '
                 f'{counted[0]["value"][1] if counted else "no"} series; its /run/secrets {mounted}; applied '
                 f'limits (bytes, nano-CPUs) as configured: {limits_applied} '
                 f'{ {name: applied[name] for name in MONITORING_USERS} }; docker stats (one sample; memory used, CPU): '
                 + '; '.join(' '.join([next((n for n in MONITORING_USERS if f'-{n}-' in fields[0]), fields[0]),
                                       fields[1], fields[-1]])
                             for fields in (line.split() for line in usage if line.strip()) if len(fields) >= 3))

    grafana = 'http://127.0.0.1:3000'
    password = values['grafana-admin-password']
    anonymous = monitoring_get(live, helpers, 'grafana', f'{grafana}/api/search')[0]
    wrong = monitoring_get(live, helpers, 'grafana', f'{grafana}/api/search', 'wrong-' + secrets.token_hex(8))[0]

    def dashboards(remaining):
        try:
            found = monitoring_json(live, helpers, 'grafana', f'{grafana}/api/search?type=dash-db', password)
        except (RuntimeError, subprocess.TimeoutExpired, ValueError):
            return None
        uids = sorted(item['uid'] for item in found)
        return uids if len(uids) >= 3 else None
    uids = helpers.poll_until(dashboards, 90, interval=3) or []
    datasource = monitoring_json(live, helpers, 'grafana', f'{grafana}/api/datasources/uid/prometheus/health', password)
    plugins = {plugin['id'] for plugin in monitoring_json(live, helpers, 'grafana', f'{grafana}/api/plugins?type=datasource',
                                                           password)}
    settings = monitoring_json(live, helpers, 'grafana', f'{grafana}/api/frontend/settings', password)
    toggles = sorted(name for name, enabled in (settings.get('featureToggles') or {}).items()
                     if enabled and re.search(r'zanzana|openfga', name, re.IGNORECASE))
    report.check('live-grafana',
                 anonymous == 401 and wrong == 401
                 and uids == ['hookrelay-delivery-engine', 'hookrelay-pipeline', 'hookrelay-runtime']
                 and datasource.get('status') == 'OK' and plugins == {'prometheus'} and not toggles,
                 f'anonymous /api/search HTTP {anonymous}, a wrong password HTTP {wrong}; dashboards {uids}; data '
                 f'source prometheus {datasource.get("status")} ({datasource.get("message")}); data source plugins '
                 f'loaded {sorted(plugins)}; OpenFGA (Zanzana) feature toggles on: {toggles or "none"}')


def failed_page_deliveries(log_text, since, parse_instant):
    """The lines of Alertmanager's log (v0.35.1, logged without the Compose prefix) in which an email of
    HookRelayTargetDown to the receiver page failed at or after since: the smoke's relay never resolves,
    so every attempt fails and is retried."""
    found = []
    for line in log_text.splitlines():
        stamp = re.match(r'time=(\S+) ', line)
        if not (stamp and 'msg="Notify attempt failed, will retry later"' in line and ' receiver=page ' in line
                and ' integration=email[' in line and 'alertname=\\"HookRelayTargetDown\\"' in line):
            continue
        try:
            if parse_instant(stamp.group(1)) >= since:
                found.append(line)
        except ValueError:
            continue
    return found


def alert_routing_check(live, helpers, report):
    """With the backend stopped, HookRelayTargetDown (for: 2m) fires in Prometheus and is active in
    Alertmanager for the receiver page, carrying the environment label; meanwhile the always-firing
    HookRelayAlertingHeartbeat stays active (not inhibited by HookRelayTargetDown) for the receiver
    heartbeat alone (never ticket: it would be mailed). Alertmanager then tries to mail it, and the
    attempt fails because the smoke's relay never resolves; the log scan after this check reads that
    failed delivery. The smoke's ping URL never resolves either, so Healthchecks.io is not contacted."""
    started = time.monotonic()

    def routed(remaining):
        try:
            alerts = monitoring_json(live, helpers, 'alertmanager', 'http://127.0.0.1:9093/api/v2/alerts')
        except (RuntimeError, subprocess.TimeoutExpired, ValueError):
            return None
        for alert in alerts:
            if alert.get('labels', {}).get('alertname') == 'HookRelayTargetDown' and alert.get('status', {}).get('state') == 'active':
                return alert
        return None
    alert = helpers.poll_until(routed, 330, interval=5)
    elapsed = time.monotonic() - started
    # The page route sends its first email group_wait (30 s) after the alert arrives, so its routing
    # alone would let the log scan run before Alertmanager has tried the relay (CodeRabbit review of
    # PR #95, comment 4897865894). Wait for a failed attempt of this alert, logged after it started.
    try:
        since = helpers.parse_instant(str((alert or {}).get('startsAt') or ''))
    except ValueError:
        since = None

    def delivery_failed(remaining):
        log = live.compose('logs', '--no-color', '--no-log-prefix', 'alertmanager', check=False,
                           timeout=helpers.call_timeout(remaining)).stdout
        return failed_page_deliveries(log, since, helpers.parse_instant)
    attempts = (helpers.poll_until(delivery_failed, 120, interval=5) or []) if since else []
    receivers = sorted(receiver.get('name') for receiver in (alert or {}).get('receivers') or [])
    firing = [item['state'] for item in monitoring_json(live, helpers, 'prometheus', 'http://127.0.0.1:9090/api/v1/alerts')
              ['data']['alerts'] if item['labels'].get('alertname') == 'HookRelayTargetDown']
    active = monitoring_json(live, helpers, 'alertmanager', 'http://127.0.0.1:9093/api/v2/alerts')
    heartbeat = [(alert_item.get('status', {}).get('state'), sorted(r.get('name') for r in alert_item.get('receivers') or []),
                  alert_item.get('labels', {}).get('environment'))
                 for alert_item in active if alert_item.get('labels', {}).get('alertname') == 'HookRelayAlertingHeartbeat']
    # Decision 11 of ADR-040: every alert links to Prometheus through the SSH tunnel, never a container.
    links = sorted({str(alert_item.get('generatorURL') or '').split('/graph', 1)[0] for alert_item in active})
    report.check('live-alert-routed',
                 bool(alert) and receivers == ['page'] and firing == ['firing']
                 and alert['labels'].get('environment') == 'smoke' and alert['labels'].get('severity') == 'critical'
                 and heartbeat == [('active', ['heartbeat'], 'smoke')] and links == [PROMETHEUS_EXTERNAL_URL]
                 and bool(attempts),
                 f'backend stopped: HookRelayTargetDown {firing} in Prometheus, active in Alertmanager for {receivers} '
                 f'with labels {(alert or {}).get("labels")} about {elapsed:.0f} s later (for: 2m; the email itself '
                 f'goes to {SMOKE_SMTP_HOST}, which never resolves: {len(attempts)} failed attempt(s) to mail it to '
                 f'page in Alertmanager\'s log since it started at {(alert or {}).get("startsAt")}); '
                 f'HookRelayAlertingHeartbeat meanwhile (state, receivers, environment): {heartbeat}, not inhibited; '
                 f'generatorURL bases {links}')


def failed_signal_attempts(log_text, since, parse_instant):
    """The lines of Alertmanager's log (v0.35.1, without the Compose prefix) in which the webhook of the
    receiver heartbeat-fail failed at or after since: the smoke's ping URL never resolves, so every
    attempt of the /fail signal fails and is retried."""
    found = []
    for line in log_text.splitlines():
        stamp = re.match(r'time=(\S+) ', line)
        if not (stamp and 'msg="Notify attempt failed, will retry later"' in line and ' receiver=heartbeat-fail ' in line
                and ' integration=webhook[0]' in line and f'alertname=\\"{EMAIL_FAILING_ALERT}\\"' in line):
            continue
        try:
            if parse_instant(stamp.group(1)) >= since:
                found.append(line)
        except ValueError:
            continue
    return found


def email_failure_signal_check(live, helpers, report, values):
    """Decision 47 of ADR-040 on the running topology, after alert_routing_check (the backend stopped,
    HookRelayTargetDown active for page): a HookRelayAlertEmailFailing posted to Alertmanager is active
    for heartbeat-fail alone; it inhibits HookRelayAlertingHeartbeat and nothing else (HookRelayTargetDown
    stays active for page); Alertmanager tries the /fail signal, which fails because the smoke's ping URL
    never resolves (so Healthchecks.io is not contacted); neither ping URL is in its configuration or log.
    The rule itself (sustained email failures for 10 minutes) is promtool's to prove."""
    posted_at = time.time()
    ends = time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime(posted_at + 900))
    posted = live.exec('alertmanager', 'amtool', 'alert', 'add', EMAIL_FAILING_ALERT, 'severity=critical', 'environment=smoke',
                       '--annotation=summary=smoke test of decision 47', f'--end={ends}',
                       '--alertmanager.url=http://127.0.0.1:9093', timeout=60)

    def state(remaining):
        try:
            alerts = monitoring_json(live, helpers, 'alertmanager', 'http://127.0.0.1:9093/api/v2/alerts')
        except (RuntimeError, subprocess.TimeoutExpired, ValueError):
            return None
        found = {}
        for item in alerts:
            name = (item.get('labels') or {}).get('alertname')
            found.setdefault(name, []).append((item.get('status', {}).get('state'),
                                               sorted(receiver.get('name') for receiver in item.get('receivers') or []),
                                               sorted(item.get('status', {}).get('inhibitedBy') or []),
                                               item.get('fingerprint')))
        failing = found.get(EMAIL_FAILING_ALERT) or []
        heartbeat = found.get(HEARTBEAT_ALERT) or []
        if failing and failing[0][0] == 'active' and heartbeat and heartbeat[0][0] == 'suppressed':
            return found
        return None
    found = helpers.poll_until(state, 90, interval=3) or {}
    failing = found.get(EMAIL_FAILING_ALERT) or []
    heartbeat = found.get(HEARTBEAT_ALERT) or []
    target_down = found.get('HookRelayTargetDown') or []
    fingerprint = failing[0][3] if failing else None
    since = helpers.parse_instant(time.strftime('%Y-%m-%dT%H:%M:%S.000Z', time.gmtime(posted_at - 1)))

    def signal_failed(remaining):
        log = live.compose('logs', '--no-color', '--no-log-prefix', 'alertmanager', check=False,
                           timeout=helpers.call_timeout(remaining)).stdout
        return failed_signal_attempts(log, since, helpers.parse_instant)
    attempts = helpers.poll_until(signal_failed, 90, interval=5) or []
    original = monitoring_json(live, helpers, 'alertmanager', 'http://127.0.0.1:9093/api/v2/status')['config']['original']
    log = live.compose('logs', '--no-color', 'alertmanager', check=False).stdout
    token = values['alertmanager-heartbeat-url'].rsplit('/', 1)[-1]
    hidden = all(secret not in original + log for secret in (values['alertmanager-heartbeat-fail-url'],
                                                             values['alertmanager-heartbeat-url'], token))
    # Inhibited by the failure alert: the heartbeat alone (another alert may be suppressed by
    # HookRelayTargetDown, which is not this rule's business).
    others = sorted(name for name, entries in found.items()
                    if name != HEARTBEAT_ALERT and any(fingerprint and fingerprint in entry[2] for entry in entries))
    report.check('live-email-failure-signal',
                 posted.returncode == 0 and [entry[:2] for entry in failing] == [('active', ['heartbeat-fail'])]
                 and [entry[:3] for entry in heartbeat] == [('suppressed', ['heartbeat'], [fingerprint])]
                 and [entry[:2] for entry in target_down] == [('active', ['page'])] and not others
                 and bool(attempts) and hidden,
                 f'{EMAIL_FAILING_ALERT} posted (amtool exit {posted.returncode}): (state, receivers) {[e[:2] for e in failing]}; '
                 f'{HEARTBEAT_ALERT} (state, receivers, inhibited by the failure alert) '
                 f'{[(e[0], e[1], e[2] == [fingerprint]) for e in heartbeat]}; HookRelayTargetDown meanwhile '
                 f'{[e[:2] for e in target_down]}; other alerts it inhibits: {others or "none"}; {len(attempts)} failed '
                 f'attempt(s) of the /fail signal of heartbeat-fail in Alertmanager\'s log (its URL never resolves); '
                 f'neither ping URL in its configuration or log: {hidden}')


def run_live(image, postgres_image, keycloak_image='hookrelay-keycloak:local', frontend_image='hookrelay-frontend:local'):
    helpers = load_compose_helpers()
    report = helpers.Report(LIVE_ASSERTIONS)
    project = 'hookrelay-prod-smoke-' + secrets.token_hex(4)
    api_key = 'hr_live_prodsmke_' + secrets.token_hex(24)
    admin_password = ''.join(secrets.choice(ALPHANUMERIC) for _ in range(32))
    bearer = 'smoke-bearer-' + secrets.token_hex(16)
    cookie = 'smoke-cookie-' + secrets.token_hex(16)
    failed = False
    with tempfile.TemporaryDirectory(prefix='hookrelay-prod-live-') as scratch:
        temp = Path(scratch)
        temp.chmod(0o700)
        values = generate_secrets(temp / 'secrets')
        sensitive = dict(values, **{'api key': api_key, 'Keycloak smoke administrator password': admin_password,
                                    'bearer token': bearer, 'cookie': cookie})
        env_file = temp / 'env'
        runtime = temp / 'runtime'
        postgres_volume = project + '_postgres_data'
        smoke_env_file(env_file, image, temp / 'secrets', postgres_image, keycloak_image, runtime, frontend_image,
                       postgres_volume)
        fake_resend, mailbox = prepare_fake_resend(helpers, temp, temp / 'secrets')
        live = Live(project, env_file, (EMAIL_FILE, fake_resend))
        # compose.prod.yml mounts an external volume: created here as on a new host, removed below.
        subprocess.run(['docker', 'volume', 'create', postgres_volume], check=True, capture_output=True)
        try:
            health_test = json.loads(live.compose('config', '--format', 'json').stdout)['services']['postgres']['healthcheck']['test']
            socket_during, health_during, health_after = probe_init_readiness(
                helpers, postgres_image, health_test, project + '-initprobe', temp)
            report.check('live-readiness-not-init-server', socket_during and not health_during and health_after,
                         f'while the temporary initialisation server ran: v0.1.0 socket check '
                         f'{"passed" if socket_during else "failed"} (expected passed: the defect), '
                         f'compose.prod.yml health check {"passed" if health_during else "failed"} (expected failed); '
                         f'after the release on the permanent server: {"passed" if health_after else "failed"}')

            rendered = subprocess.run([sys.executable, str(RENDER_REALM), '--env-file', str(env_file)],
                                      text=True, capture_output=True, check=False)
            if rendered.returncode != 0:
                raise RuntimeError('render-realm.py failed: ' + rendered.stderr.strip()[-300:])
            render_alertmanager(env_file)
            started = live.compose('up', '-d', '--wait', '--wait-timeout', '420', check=False)
            states = {service: live.inspect(service)['State'] for service in ADDRESSES}
            healthy = (started.returncode == 0 and all(state['Status'] == 'running' for state in states.values())
                       and all((states[name].get('Health') or {}).get('Status') == 'healthy'
                               for name in ('backend', 'postgres', 'rabbitmq', 'keycloak', 'frontend',
                                            'prometheus', 'alertmanager', 'grafana')))
            report.check('live-stack-healthy', healthy,
                         ', '.join(f'{name} {state["Status"]}/{(state.get("Health") or {}).get("Status", "no healthcheck")}'
                                   for name, state in states.items())
                         + ('' if started.returncode == 0 else f'; up failed: {started.stderr.strip()[-300:]}'))

            fake_state = live.inspect(FAKE_RESEND_SERVICE)['State']
            backend_inspected = live.inspect('backend')
            backend_env = dict(item.split('=', 1) for item in backend_inspected['Config']['Env'] if '=' in item)
            backend_networks = sorted(backend_inspected['NetworkSettings']['Networks'])
            on_fake_network = any(name.endswith(f'_{FAKE_RESEND_NETWORK}') for name in backend_networks)
            report.check('live-email-fake-provider',
                         fake_state['Status'] == 'running' and (fake_state.get('Health') or {}).get('Status') == 'healthy'
                         and backend_env.get('HOOKRELAY_EMAIL_ENABLED') == 'true' and on_fake_network
                         and not mailbox_messages(mailbox),
                         f'{FAKE_RESEND_SERVICE} {fake_state["Status"]}/{(fake_state.get("Health") or {}).get("Status")} '
                         f'as {RESEND_HOST} on an internal network; backend email enabled '
                         f'{backend_env.get("HOOKRELAY_EMAIL_ENABLED")}, on that network {on_fake_network}; '
                         f'{len(mailbox_messages(mailbox))} message(s) delivered before any journey (expected 0)')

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
                         f'caddy {caddy_bindings}; {", ".join(bindings)} publish '
                         f'{[b for b in bindings.values() if b] or "nothing"} (8080, 9090, 5432, 5672, 15672, '
                         f'Keycloak\'s 8080 and 9000 and the frontend\'s 3000 unpublished)')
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
                         f'GET https://{API_HOST}/v1/endpoints (certificate verified against the internal CA '
                         f'for {API_HOST}): HTTP {status}, Strict-Transport-Security "{hsts}", '
                         f'X-Content-Type-Options {headers.get("x-content-type-options")}, Referrer-Policy '
                         f'{headers.get("referrer-policy")}, Server {headers.get("server", "absent")}, '
                         f'Via {headers.get("via", "absent")}')

            edge = {path: live.https('GET', path)[0] for path in
                    ('/actuator/health', '/actuator/health/liveness', '/actuator/health/readiness',
                     '/actuator/prometheus', '/actuator/info', '/actuator')}
            report.check('live-edge-hides-management', all(code == 404 for code in edge.values()),
                         'at the edge: ' + ', '.join(f'{path} {code}' for path, code in edge.items()))

            console_edge = {path: live.https('GET', path, headers={'Authorization': f'Bearer {bearer}'})[0]
                            for path in CONSOLE_EDGE_PATHS}
            # The same route on the backend's own listener: the console is enabled, so the 404s above
            # are Caddy's block and not an absent route.
            direct = live.exec('backend', 'bash', '-c', CONSOLE_PROBE, timeout=30)
            # Status line and headers: everything before the first empty line.
            backend_lines = [line.strip() for line in re.split(r'\r?\n\r?\n', direct.stdout, maxsplit=1)[0].splitlines()]
            backend_status = next((line for line in backend_lines if line.startswith('HTTP/')), 'no status line')
            backend_challenge = any(line.lower() == f'www-authenticate: {CONSOLE_CHALLENGE}'.lower()
                                    for line in backend_lines)
            report.check('live-edge-hides-console',
                         all(code == 404 for code in console_edge.values())
                         and re.match(r'^HTTP/1\.[01] 401\b', backend_status) is not None and backend_challenge,
                         'at the edge: ' + ', '.join(f'{path} {code}' for path, code in console_edge.items())
                         + f'; 127.0.0.1:8080/v1/console/me inside the backend container: {backend_status}, '
                         f'WWW-Authenticate {CONSOLE_CHALLENGE if backend_challenge else "absent"}')

            # Follow-up of R9.2-D2: Caddy's own 413 (the API site's 1MB request_body cap) keeps its status and empty
            # body and now carries the edge headers. 502 and 504 share the route; they are checked statically
            # and in `caddy adapt` (a live 502 or 504 needs a failing upstream that the health check still
            # passes).
            try:
                status, headers, body = live.oversized_post('/v1/events', 1024 ** 2 + 1)
                differences = own_error_problems(status, headers, body, 413)
            except (OSError, ssl.SSLError, http.client.HTTPException) as error:
                # A cap above the announced length answers 100 Continue and then waits for the body.
                differences = [f'no answer: {type(error).__name__}']
            report.check('live-edge-own-413', not differences,
                         f'POST https://{API_HOST}/v1/events with Content-Length {1024 ** 2 + 1}: '
                         + ('; '.join(differences) if differences else
                            'Caddy\'s own 413 with an empty body, HSTS, nosniff and Referrer-Policy no-referrer, '
                            'no Server, Via or X-Request-Id'))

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
            # With email enabled (CFG-21) the backend also holds the Resend key file of compose.email.yml.
            expected_mounts = sorted((*BACKEND_SECRETS, posixpath.basename(EMAIL_SECRET_TARGET)))
            report.check('live-secrets-as-files',
                         sorted(mounted) == expected_mounts and retired == ['v0']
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

            active = dict(line.split('|', 1) for line in live.psql(
                "SELECT name, current_setting(name) || ' ' || source FROM pg_settings WHERE name IN ("
                + ', '.join(f"'{name}'" for name in POSTGRES_SETTINGS) + ')').splitlines())
            report.check('live-postgres-settings',
                         active == {name: f'{value} command line' for name, value in POSTGRES_SETTINGS.items()},
                         f'pg_settings (value and source): {active}')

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

            # The run's one mail (SMOKE_OWNER_ADDRESS above): a verified owner, then a machine-API
            # rotation, whose notice the dispatch loop (1 s ticks) sends to the fake provider.
            owner_id = uuid.uuid4()
            live.psql(f"""INSERT INTO users (id, subject, email, email_normalized, email_verified)
VALUES ('{owner_id}', '{uuid.uuid4()}', '{SMOKE_OWNER_ADDRESS}', '{SMOKE_OWNER_ADDRESS}', true);
INSERT INTO organization_memberships (organization_id, user_id, role)
VALUES ('{SMOKE_ORGANIZATION_ID}', '{owner_id}', 'owner');""")
            created_status, _, created = live.https('POST', '/v1/endpoints', authenticated, {'url': SMOKE_ENDPOINT_URL})
            endpoint = json.loads(created) if created_status == 201 else {}
            rotated_status, rotated = None, {}
            if endpoint.get('id'):
                rotated_status, _, body = live.https(
                    'POST', '/v1/endpoints/' + str(uuid.UUID(endpoint['id'])) + '/rotate-secret', authenticated)
                rotated = json.loads(body) if rotated_status == 200 else {}
            for label, value in (('endpoint signing secret', endpoint.get('signingSecret')),
                                 ('rotated endpoint signing secret', rotated.get('signingSecret'))):
                if value:
                    sensitive[label] = value
            def mailed(remaining):
                return bool(mailbox_messages(mailbox))
            helpers.poll_until(mailed, 90, interval=0.5)

            imported = live.exec('rabbitmq', 'rabbitmqctl', '-q', 'import_definitions', '/etc/rabbitmq/definitions.json')
            policies = json.loads(live.exec('rabbitmq', 'rabbitmqctl', '-q', 'list_policies', '-p', '/',
                                            '--formatter', 'json').stdout or '[]')
            report.check('live-broker-policies',
                         imported.returncode == 0 and {p['name'] for p in policies} == {'hookrelay-events', 'hookrelay-dlq'},
                         f'rabbitmqctl import_definitions (as deploy/bin/deploy.sh runs it): policies '
                         f'{sorted(p["name"] for p in policies)}')

            dashboard_checks(live, helpers, report)
            rule_names = {name for name in re.findall(r'^\s*- alert: (\S+)\s*$',
                                                     (DEPLOY / 'alerts' / 'hookrelay.rules.yml').read_text(encoding='utf-8'),
                                                     re.MULTILINE)}
            monitoring_checks(live, helpers, report, values, rule_names)
            keycloak_checks(live, helpers, report, env_file, values, api_key, admin_password, bearer, cookie)
            error_log_checks(live, helpers, report)

            # After every journey, while the backend still runs: the rotation notice is the only mail.
            waiting = live.psql("SELECT count(*) FROM email_messages WHERE state IN ('PENDING', 'SENDING', 'RETRY_SCHEDULED');")
            outbox = live.psql('SELECT kind, state FROM email_messages ORDER BY created_at;').splitlines()
            problems = single_mail_problems(mailbox_messages(mailbox), SMOKE_OWNER_ADDRESS, ROTATION_SUBJECT,
                                            absent=[value for value in sensitive.values() if value])
            report.check('live-email-one-mail',
                         created_status == 201 and rotated_status == 200 and not problems and waiting == '0'
                         and outbox == ['ENDPOINT_SIGNING_SECRET_ROTATED|SENT'],
                         f'POST /v1/endpoints HTTP {created_status}, machine-API rotate-secret HTTP {rotated_status}; '
                         f'after every journey the fake provider holds '
                         + ('; '.join(problems) if problems else
                            "exactly one message, the rotation notice to the smoke organization's verified owner, "
                            'without a secret of the run')
                         + f'; email_messages {outbox}, {waiting} waiting')

            # Force a proxy error with X-Api-Key sent so Caddy's error logger (edge-errors) is also verified.
            live.compose('stop', 'backend')
            proxy_error_status, _, _ = live.https(
                'POST', '/v1/events', authenticated, {'eventType': 'smoke.proxy.error', 'data': {'synthetic': True}})
            # Caddy's own 503 once its health check (every 5 s, 3 s timeout) finds no ready upstream; until
            # then a request fails to dial the stopped backend (502).
            problem, retry_after = api_database_problem()
            observed_503 = {}

            def edge_own_503(remaining):
                status, headers, body = live.https(
                    'POST', '/v1/events', authenticated, {'eventType': 'smoke.own.503', 'data': {'synthetic': True}},
                    timeout=helpers.call_timeout(remaining))
                observed_503.update(status=status, headers=headers, body=body)
                return status == 503

            helpers.poll_until(edge_own_503, 30, interval=1)
            differences = (own_503_problems(observed_503.get('status'), observed_503.get('headers') or {},
                                            observed_503.get('body') or b'', problem, retry_after)
                           if problem else ['the API\'s database problem constants were not found'])
            report.check('live-edge-own-503', not differences,
                         'with the backend stopped, POST /v1/events through Caddy: '
                         + ('; '.join(differences) if differences else
                            f'Caddy\'s own 503 with the API\'s database problem, Retry-After {retry_after}, '
                            'Cache-Control no-store and the edge headers, no Server or X-Request-Id'))
            # The stopped backend is also the smoke's alert (ADR-040): before the log scan below, so
            # Alertmanager's failed delivery to the smoke relay is scanned too.
            alert_routing_check(live, helpers, report)
            email_failure_signal_check(live, helpers, report, values)

            texts = {f'{service} logs': live.compose('logs', '--no-color', service).stdout for service in ADDRESSES}
            leaks = find_leaks(texts, sensitive)
            report.check('live-no-secrets-in-logs', not leaks and proxy_error_status in (502, 503, 504),
                         f'no generated password (the Keycloak database password included, with PostgreSQL '
                         f'logging every statement), client secret, signing key or the API key in any container log '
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
            subprocess.run(['docker', 'volume', 'rm', '-f', postgres_volume], check=False, capture_output=True)
    if failed:
        return 1
    print('Production topology live smoke passed.', flush=True)
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--live', action='store_true', help='also start the topology and assert its runtime behaviour')
    parser.add_argument('--image', default='hookrelay-review:local', help='backend image for --live')
    parser.add_argument('--postgres-image', default='hookrelay-postgres:local', help='hookrelay-postgres image for --live')
    parser.add_argument('--keycloak-image', default='hookrelay-keycloak:local',
                        help='hookrelay-keycloak image (deploy/keycloak/Dockerfile) for --live')
    parser.add_argument('--frontend-image', default='hookrelay-frontend:local',
                        help='hookrelay-frontend image (frontend/Dockerfile, the dashboard) for --live')
    args = parser.parse_args(argv)
    if shutil.which('docker') is None:
        print('NOT VERIFIED: docker is required', flush=True)
        return 2
    status = run_static()
    if status or not args.live:
        return status
    return run_live(args.image, args.postgres_image, args.keycloak_image, args.frontend_image)


if __name__ == '__main__':
    sys.exit(main())
