#!/usr/bin/env python3
"""Render Alertmanager's configuration for a deployment host (ADR-040; deploy/compose.prod.yml).

Alertmanager cannot read the environment, so deploy/bin/deploy.sh runs this before every `up`. It
takes the routing of deploy/observability/alertmanager.yml unchanged (everything from the line
"route:" up to the line "receivers:": the always-firing HookRelayAlertingHeartbeat to the receiver
heartbeat, HookRelayAlertEmailFailing to heartbeat-fail, critical to page, warning and info to ticket,
grouped by alertname, and the seven inhibition rules) and writes the receivers the environment file
selects into ${HOOKRELAY_RUNTIME_DIR}/alertmanager/alertmanager.yml (directory 0755, file 0644), which
compose.prod.yml mounts read-only at /etc/alertmanager/config.

  HOOKRELAY_ALERT_RECEIVER=email     the beta host and production (required there): page and ticket send
                                     email through the SMTP relay of
      HOOKRELAY_ALERT_SMTP_HOST      the relay's DNS name (the host policy admits only its addresses,
                                     HOOKRELAY_ALERT_SMTP_V4 of /etc/hookrelay/egress.conf)
      HOOKRELAY_ALERT_SMTP_PORT      465 (implicit TLS: smtp_force_implicit_tls true) or 587 (STARTTLS:
                                     smtp_force_implicit_tls false, smtp_require_tls true); TLS is always
                                     required, and Alertmanager verifies the relay's certificate against
                                     the host name
      HOOKRELAY_ALERT_SMTP_FROM      the sender address
      HOOKRELAY_ALERT_SMTP_TO        the recipient address (one; use a list address for several people)
      HOOKRELAY_ALERT_SMTP_USERNAME  the relay's login; the password is the secret file
                                     /run/secrets/alertmanager-smtp-password (auth_password_file), never
                                     a value of the configuration
  heartbeat (email mode)             pings the dead man's switch (Healthchecks.io): a POST of Alertmanager's
                                     default webhook message (one alert, the heartbeat) to the URL of the
                                     secret file /run/secrets/alertmanager-heartbeat-url (url_file, read at
                                     send time; the URL holds the check's secret UUID and is never part of
                                     the configuration), never for a resolved alert
  heartbeat-fail (email mode)        signals a failure to the same check when alert email fails (decision
                                     47 of ADR-040, HookRelayAlertEmailFailing): the same webhook to the URL
                                     of /run/secrets/alertmanager-heartbeat-fail-url, the ping URL with /fail
                                     that deploy/bin/render-secrets.sh derives from alertmanager-heartbeat-url
  HOOKRELAY_ALERT_RECEIVER=private   the staging host only (HOOKRELAY_ENVIRONMENT=staging): page, ticket,
                                     heartbeat and heartbeat-fail have no integration, so every alert is
                                     routed, grouped and inhibited and visible in Alertmanager's API, and
                                     nothing is sent (deploy/compose.alert-private.yml removes the egress
                                     network and the secrets)
Any other value, a missing setting or private outside staging refuses the render (fail closed). The
output holds no secret. The shape is provider-agnostic; the chosen provider is Resend (smtp.resend.com,
port 465, user name resend, the password an API key used by Alertmanager only; ADR-040). Standard
library only. Usage:

  deploy/observability/bin/render-alertmanager.py [--env-file deploy/.env.prod] [--routing FILE]
                                                 [--output-dir DIR | --check]

--output-dir replaces ${HOOKRELAY_RUNTIME_DIR}/alertmanager (scripts/verify-compose-prod.py --live uses
it); --check validates the settings and renders in memory only (deploy.sh before anything changes).
Exit status 1 on any refusal, 2 on a usage error.
"""
import argparse
import json
import os
import re
import sys
import tempfile
from pathlib import Path

DEPLOY = Path(__file__).resolve().parents[2]
ROUTING = DEPLOY / 'observability' / 'alertmanager.yml'
ENV_FILE = DEPLOY / '.env.prod'
OUTPUT_NAME = 'alertmanager.yml'
PASSWORD_FILE = '/run/secrets/alertmanager-smtp-password'
HEARTBEAT_URL_FILE = '/run/secrets/alertmanager-heartbeat-url'
# The same check's /fail signal (decision 47 of ADR-040), derived by deploy/bin/render-secrets.sh.
HEARTBEAT_FAIL_URL_FILE = '/run/secrets/alertmanager-heartbeat-fail-url'
RECEIVERS = ('page', 'ticket', 'heartbeat', 'heartbeat-fail')
MAIL_RECEIVERS = ('page', 'ticket')
# Receiver -> the URL file of its Healthchecks.io webhook in email mode.
PING_RECEIVERS = {'heartbeat': HEARTBEAT_URL_FILE, 'heartbeat-fail': HEARTBEAT_FAIL_URL_FILE}
MODES = ('email', 'private')
PRIVATE_ENVIRONMENTS = ('staging',)
# Port to Alertmanager's smtp_force_implicit_tls. Alertmanager v0.35.1 (notify/email/email.go) dials TLS
# at once when it is true and skips the STARTTLS check of smtp_require_tls; when it is unset it guesses
# from the port (465 implicit). Set explicitly, so the TLS mode never depends on that guess.
SMTP_PORTS = {'465': 'true', '587': 'false'}
SETTING = re.compile(r'^([A-Z][A-Z0-9_]*)=(.*)$')
# A DNS name (Alertmanager verifies the relay's certificate against it), never an address: the last
# label starts with a letter.
HOST = re.compile(r'^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*\.[a-z]([a-z0-9-]*[a-z0-9])?$')
PLACEHOLDER_HOST = re.compile(r'(^|\.)(example\.(com|net|org)|invalid|example|localhost|test)$')
ADDRESS = re.compile(r'^[A-Za-z0-9._%+-]+@[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$')
USERNAME = re.compile(r'^[A-Za-z0-9._:/@+-]{1,256}$')
ROUTING_BLOCK = re.compile(r'^route:\n.*?(?=^receivers:\n)', re.MULTILINE | re.DOTALL)


class RenderError(Exception):
    pass


def read_settings(text):
    """KEY=VALUE lines of a deployment environment file (the format deploy/bin/deploy.sh checks)."""
    settings = {}
    for number, line in enumerate(text.splitlines(), 1):
        if not line.strip() or line.startswith('#'):
            continue
        match = SETTING.match(line)
        if not match:
            raise RenderError(f'line {number} of the environment file is not a plain KEY=VALUE line')
        settings[match.group(1)] = match.group(2)
    return settings


def routing_block(text):
    """route: and inhibit_rules: of the shared routing file, verbatim, ending with one newline."""
    match = ROUTING_BLOCK.search(text)
    if not match or 'inhibit_rules:' not in match.group(0):
        raise RenderError('the routing file has no "route:" ... "receivers:" block with inhibit_rules')
    for name in RECEIVERS:
        # A whole line, so that "receiver: heartbeat-fail" does not count for heartbeat.
        if not re.search(rf'^\s*receiver: {re.escape(name)}$', match.group(0), re.MULTILINE):
            raise RenderError(f'the routing file does not route to the receiver {name}')
    return match.group(0).rstrip('\n') + '\n'


def email_settings(settings):
    """The checked SMTP settings of HOOKRELAY_ALERT_RECEIVER=email."""
    host = settings.get('HOOKRELAY_ALERT_SMTP_HOST', '')
    if not HOST.match(host) or PLACEHOLDER_HOST.search(host):
        raise RenderError(f'HOOKRELAY_ALERT_SMTP_HOST must be the SMTP relay\'s DNS name, found {host!r}')
    port = settings.get('HOOKRELAY_ALERT_SMTP_PORT', '')
    if port not in SMTP_PORTS:
        raise RenderError(f'HOOKRELAY_ALERT_SMTP_PORT must be 465 or 587 (the host policy allows no other), found {port!r}')
    values = {'smarthost': f'{host}:{port}', 'implicit_tls': SMTP_PORTS[port]}
    for key, variable in (('from', 'HOOKRELAY_ALERT_SMTP_FROM'), ('to', 'HOOKRELAY_ALERT_SMTP_TO')):
        value = settings.get(variable, '')
        domain = value.rpartition('@')[2]
        if not ADDRESS.match(value) or PLACEHOLDER_HOST.search(domain):
            raise RenderError(f'{variable} must be an e-mail address, found {value!r}')
        values[key] = value
    username = settings.get('HOOKRELAY_ALERT_SMTP_USERNAME', '')
    if not USERNAME.match(username):
        raise RenderError('HOOKRELAY_ALERT_SMTP_USERNAME must be the relay\'s login (1 to 256 of [A-Za-z0-9._:/@+-])')
    values['username'] = username
    return values


def quoted(value):
    """A YAML double-quoted scalar (JSON strings are YAML), so no value can change the structure."""
    return json.dumps(value)


def render(routing_text, settings):
    """The complete configuration for the receiver mode of the environment file."""
    mode = settings.get('HOOKRELAY_ALERT_RECEIVER', '')
    if mode not in MODES:
        raise RenderError(f'HOOKRELAY_ALERT_RECEIVER must be email or private, found {mode!r}')
    environment = settings.get('HOOKRELAY_ENVIRONMENT', '')
    if mode == 'private' and environment not in PRIVATE_ENVIRONMENTS:
        raise RenderError(f'HOOKRELAY_ALERT_RECEIVER=private is for the staging host only (HOOKRELAY_ENVIRONMENT=staging), '
                          f'not {environment!r}: the beta host and production send alert email')
    lines = ['# Rendered by deploy/observability/bin/render-alertmanager.py; do not edit (ADR-040).',
             f'# Receiver mode {mode}; routing and inhibition: deploy/observability/alertmanager.yml.']
    if mode == 'email':
        smtp = email_settings(settings)
        lines += ['global:',
                  f'  smtp_smarthost: {quoted(smtp["smarthost"])}',
                  f'  smtp_from: {quoted(smtp["from"])}',
                  f'  smtp_auth_username: {quoted(smtp["username"])}',
                  f'  smtp_auth_password_file: {PASSWORD_FILE}',
                  f'  smtp_force_implicit_tls: {smtp["implicit_tls"]}',
                  '  smtp_require_tls: true']
    text = '\n'.join(lines) + '\n' + routing_block(routing_text) + '\nreceivers:\n'
    for name in RECEIVERS:
        text += f'  - name: {name}\n'
        if mode == 'email' and name in MAIL_RECEIVERS:
            subject = '[HookRelay ' + name + '] {{ template "email.default.subject" . }}'
            text += ('    email_configs:\n'
                     f'      - to: {quoted(smtp["to"])}\n'
                     '        send_resolved: true\n'
                     '        headers:\n'
                     f'          Subject: {quoted(subject)}\n')
        elif mode == 'email':
            # The dead man's switch and its failure signal: one ping per notification with Alertmanager
            # v0.35.1's default webhook message (maintainer decision 2026-12-12), at most the one alert of
            # the route, no ping for a resolution (a resolved HookRelayAlertEmailFailing must not signal
            # /fail again; the heartbeat's next ping turns the check up).
            text += ('    webhook_configs:\n'
                     f'      - url_file: {PING_RECEIVERS[name]}\n'
                     '        send_resolved: false\n'
                     '        max_alerts: 1\n'
                     '        timeout: 10s\n')
    return text


def write(directory, text):
    """Writes directory/alertmanager.yml atomically: directory 0755, file 0644 (Alertmanager runs as 65534)."""
    directory.mkdir(mode=0o755, parents=True, exist_ok=True)
    directory.chmod(0o755)
    handle, temporary = tempfile.mkstemp(prefix='.alertmanager.', dir=directory)
    try:
        with os.fdopen(handle, 'w', encoding='utf-8') as file:
            file.write(text)
        os.chmod(temporary, 0o644)
        os.replace(temporary, directory / OUTPUT_NAME)
    except BaseException:
        Path(temporary).unlink(missing_ok=True)
        raise
    return directory / OUTPUT_NAME


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--env-file', type=Path, default=Path(os.environ.get('HOOKRELAY_ENV_FILE', ENV_FILE)))
    parser.add_argument('--routing', type=Path, default=ROUTING)
    target = parser.add_mutually_exclusive_group()
    target.add_argument('--output-dir', type=Path)
    target.add_argument('--check', action='store_true', help='validate only; write nothing')
    args = parser.parse_args(argv)
    try:
        settings = read_settings(args.env_file.read_text(encoding='utf-8'))
        if args.check:
            render(args.routing.read_text(encoding='utf-8'), settings)
            print(f'render-alertmanager: settings valid (receiver mode {settings["HOOKRELAY_ALERT_RECEIVER"]}); nothing written')
            return 0
        if args.output_dir is None:
            runtime = settings.get('HOOKRELAY_RUNTIME_DIR', '')
            if not runtime.startswith('/'):
                raise RenderError('HOOKRELAY_RUNTIME_DIR must be an absolute directory in the environment file')
            args.output_dir = Path(runtime) / 'alertmanager'
        rendered = render(args.routing.read_text(encoding='utf-8'), settings)
        path = write(args.output_dir, rendered)
    except (RenderError, OSError) as error:
        print(f'render-alertmanager: {error}', file=sys.stderr)
        return 1
    print(f'render-alertmanager: wrote {path} (receiver mode {settings["HOOKRELAY_ALERT_RECEIVER"]})')
    return 0


if __name__ == '__main__':
    sys.exit(main())
