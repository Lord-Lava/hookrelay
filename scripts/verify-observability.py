#!/usr/bin/env python3
"""Smoke test of the Compose observability profile against a built backend image (R6.3, R8.6).

The smoke resolves the repository's docker-compose.yml with the "observability" profile
(`docker compose config`), so Prometheus, Grafana and Alertmanager run exactly as configured
there, and rewrites only what isolation needs: a random project name, project-scoped volumes and
networks, generated credentials, the image under test instead of a build, and ephemeral loopback
ports. It never touches the developer's normal Compose project, its volumes or its ports, and it
never publishes the backend's private management port 9090.

It then ingests one event and asserts: the hookrelay-backend, rabbitmq and alertmanager scrape
targets are up; the ingest counter has a sample; every alert rule of deploy/alerts is loaded and
evaluates, with a severity and a runbook that exists; every metric an alert reads is emitted;
Alertmanager is ready, has exactly the receivers page and ticket (step R8.6), heartbeat and
heartbeat-fail (ADR-040, decision 47; locally without integration) and is an active Alertmanager of
Prometheus;
Grafana provisions the three dashboards and its datasource reaches Prometheus; every dashboard
panel expression and every PromQL block of docs/runbooks evaluates. The project is always torn
down.

The module also holds the pure helpers that scripts/test_verify_observability.py tests without
Docker: a parser for the YAML subset of the observability files, the rule/runbook/dashboard
cross-checks and a PromQL metric-name extractor. Standard library only.
"""
import argparse
import base64
import json
import os
import re
import secrets
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
COMPOSE_FILE = ROOT / 'docker-compose.yml'
RULES_FILE = ROOT / 'deploy' / 'alerts' / 'hookrelay.rules.yml'
RULES_TEST_FILE = ROOT / 'deploy' / 'alerts' / 'tests' / 'hookrelay.rules.test.yml'
PROMETHEUS_CONFIG = ROOT / 'deploy' / 'observability' / 'prometheus' / 'prometheus.yml'
ALERTMANAGER_CONFIG = ROOT / 'deploy' / 'observability' / 'alertmanager.yml'
GRAFANA_DIR = ROOT / 'deploy' / 'observability' / 'grafana'
DASHBOARD_DIR = GRAFANA_DIR / 'dashboards'
RUNBOOK_DIR = ROOT / 'docs' / 'runbooks'

PROFILE = 'observability'
OBSERVABILITY_SERVICES = {'prometheus': 9090, 'grafana': 3000, 'alertmanager': 9093}
# The only host ports the profile may publish, all on loopback (AGENTS.md 13, ADR-022).
ALLOWED_PUBLISHED = {'prometheus': '9091', 'grafana': '3000', 'alertmanager': '9093'}
# Services of docker-compose.yml the disposable observability stack leaves out: Keycloak (step A.1)
# serves only the dashboard sign-in, which the observability checks do not use, and building its
# image would add minutes. Nothing in the stack depends on it.
SERVICES_NOT_STARTED = ('keycloak',)
SEVERITIES = ('critical', 'warning', 'info')
# Rules that fire by design on a healthy system: the dead man's switch's heartbeat (ADR-040). The
# healthy scenario of the rule tests asserts every other rule silent and these firing.
ALWAYS_FIRING = frozenset({'HookRelayAlertingHeartbeat'})
# The receivers of the local profile's Alertmanager (deploy/observability/alertmanager.yml).
LOCAL_RECEIVERS = ('page', 'ticket', 'heartbeat', 'heartbeat-fail')
# The receivers of the dead man's switch (ADR-040) and its failure signal (decision 47): no integration
# locally, a Healthchecks.io webhook on the deployment hosts only.
PING_RECEIVERS = ('heartbeat', 'heartbeat-fail')
RUNBOOK_URL_PREFIX = 'https://github.com/Lord-Lava/hookrelay/blob/main/docs/runbooks/'
RUNBOOK_SECTIONS = ('Trigger', 'Severity', 'Diagnosis', 'Actions', 'Verification', 'Rollback',
                    'Escalation')
# The canonical runbook set (ruling X-17): 21 files created by R6.3 plus the two secrets runbooks
# written by R8.4, the two Keycloak runbooks written by step A.1 of docs/AUTH_PLAN.md and the unlock
# runbook written by R8.4b, the email delivery runbook of step E5 of docs/EMAIL_PLAN.md and the
# developer documentation's deploy runbook of step DD.5 and the marketing site's three runbooks of step
# MW.5 and the waitlist's production runbook of step MW.6, which the README index links and marks "written by R8.4", "written by A.1", "written by R8.4b",
# "written by E5", "written by DD.5", "written by MW.5" and "written by MW.6".
RUNBOOK_STUBS = (
    'backend-down.md', 'broker-outage.md', 'outbox-backlog.md', 'fanout-paused.md',
    'broker-dlq-growth.md', 'dispatcher-stalled.md', 'stuck-leases.md', 'worker-saturation.md',
    'delivery-dlq-growth.md', 'database-outage.md', 'api-error-rate.md', 'auth-failure-spike.md',
    'jvm-resources.md', 'delivery-retry-storm.md', 'signing-secret-rotation.md',
    'incident-response.md', 'deploy-rollback-rollforward.md', 'restore-from-backup.md',
    'certificate-acme-failure.md', 'disk-full.md', 'api-key-compromise.md',
)
RUNBOOKS_ADDED_BY_R84 = ('signing-master-key-rotation.md', 'secret-compromise.md')
RUNBOOKS_ADDED_BY_A1 = ('keycloak-operations.md', 'keycloak-outage.md')
# Remediation step R8.4b: the unlock of the beta host after every boot (ADR-025).
RUNBOOKS_ADDED_BY_R84B = ('host-unlock.md',)
# Step E5 (docs/EMAIL_PLAN.md): the backend's transactional email.
RUNBOOKS_ADDED_BY_E5 = ('email-delivery.md',)
# Step DD.5 of docs/DEVELOPER_DOCS_PLAN.md: the developer documentation's deploy and rollback.
RUNBOOKS_ADDED_BY_DD5 = ('docs-site-deploy-rollback.md',)
# Step MW.5 of the marketing website plan: the marketing site's deploy, its Worker's secrets, its database.
RUNBOOKS_ADDED_BY_MW5 = ('marketing-deploy-rollback.md', 'marketing-waitlist-secrets.md', 'marketing-waitlist-restore.md')
# Step MW.6: the waitlist's production database and the maintainer's tools on it.
RUNBOOKS_ADDED_BY_MW6 = ('marketing-waitlist-production.md',)
# Step MW.8: the planned end of the waitlist and the deletion of its data.
RUNBOOKS_ADDED_BY_MW8 = ('marketing-waitlist-shutdown.md',)
CANONICAL_RUNBOOKS = (RUNBOOK_STUBS + RUNBOOKS_ADDED_BY_R84 + RUNBOOKS_ADDED_BY_A1
                      + RUNBOOKS_ADDED_BY_R84B + RUNBOOKS_ADDED_BY_E5 + RUNBOOKS_ADDED_BY_DD5 + RUNBOOKS_ADDED_BY_MW5
                      + RUNBOOKS_ADDED_BY_MW6 + RUNBOOKS_ADDED_BY_MW8)
DIAGNOSIS_LANGUAGES = ('promql', 'sql', 'shell')
# Dashboard variables, legends or alert labels must never be bound to tenant data (AGENTS.md 7.5).
TENANT_WORDS = re.compile(r'tenant|project|organi[sz]ation|endpoint|event_?id|delivery_?id|'
                          r'api_?key|customer', re.IGNORECASE)
DASHBOARD_UIDS = ('hookrelay-pipeline', 'hookrelay-delivery-engine', 'hookrelay-runtime')
# Meters registered on first use rather than at startup. The smoke ingests one event and creates
# no endpoint, so no attempt runs; EndToEndDeliveryIntegrationTest proves these after a delivery.
LAZY_METRICS = frozenset({
    'hookrelay_delivery_terminal_total',
    'hookrelay_delivery_attempt_duration_seconds_bucket',
    'hookrelay_delivery_retries_total',
    'hookrelay_delivery_preflight_failures_total',
    'hookrelay_delivery_lease_budget_exhausted_total',
})
# The transactional email meters (docs/EMAIL_PLAN.md Section 13.1) exist only on an instance with
# hookrelay.notification.email.enabled=true, and the budget gauges only while their window is on;
# the stack this script starts does not enable email, so these are not required to be emitted. Their
# names are pinned by the promtool scenarios and by EmailOutboxIntegrationTest.
EMAIL_METRICS = frozenset({
    'hookrelay_email_hold',
    'hookrelay_email_provider_requests_total',
    'hookrelay_email_queue_depth',
    'hookrelay_email_queue_oldest_due_age_seconds',
    'hookrelay_email_budget_daily_remaining',
    'hookrelay_email_budget_monthly_remaining',
})
# The beta host's lock state (remediation step R8.4b): written by deploy/bin/host-state.py into a
# textfile on the host for a node-exporter textfile collector, never by the backend, so the local
# profile has no such series (docs/observability.md, "Host lock state").
HOST_STATE_METRICS = frozenset({
    'hookrelay_host_unlocked',
    'hookrelay_host_boot_time_seconds',
    'hookrelay_host_secret_storage_ok',
    'hookrelay_host_secret_storage_checked_timestamp_seconds',
})
# Grafana's built-in interval variables, replaced for a direct Prometheus query.
GRAFANA_INTERVALS = {'$__rate_interval': '1m', '$__interval': '15s', '$__range': '5m'}
PINNED_IMAGE = re.compile(r'^[a-z0-9][a-z0-9./_-]*:[A-Za-z0-9][A-Za-z0-9._-]*@sha256:[0-9a-f]{64}$')
DURATION = re.compile(r'^(?:[0-9]+(?:ms|s|m|h|d|w|y))+$')


# ==================== YAML SUBSET ====================

class YamlSubsetError(ValueError):
    """The text uses YAML that this deliberately small parser does not support."""


def parse_yaml(text):
    """Parse the block-style YAML subset of the observability files.

    Supported: block mappings and sequences, plain, single- and double-quoted scalars, flow
    sequences of scalars, empty flow mappings, block scalars (|, |-, >, >-) and comments. Anything
    else raises YamlSubsetError instead of being misread; promtool and amtool remain the
    authoritative validators.
    """
    return _YamlSubset(text).parse()


class _YamlSubset:
    KEY = re.compile(r'^("(?:[^"\\]|\\.)*"|\'(?:[^\']|\'\')*\'|[^\s"\'#\-:][^:]*?|-[^\s:][^:]*?)'
                     r'\s*:(?:\s+(.*))?$')

    def __init__(self, text):
        if '\t' in text:
            raise YamlSubsetError('tab characters are not supported')
        self.lines = text.splitlines()
        self.index = 0

    def parse(self):
        line = self._peek()
        if line is None:
            return None
        value = self._block(line[0])
        if self._peek() is not None:
            raise YamlSubsetError(f'line {self.index + 1}: unexpected content')
        return value

    def _peek(self):
        while self.index < len(self.lines):
            raw = self.lines[self.index]
            stripped = raw.strip()
            if stripped and not stripped.startswith('#') and stripped != '---':
                return len(raw) - len(raw.lstrip(' ')), stripped
            self.index += 1
        return None

    @staticmethod
    def _is_item(text):
        return text == '-' or text.startswith('- ')

    def _block(self, indent):
        line = self._peek()
        return self._list(indent) if self._is_item(line[1]) else self._map(indent)

    def _map(self, indent):
        result = {}
        while True:
            line = self._peek()
            if line is None or line[0] < indent or (line[0] == indent and self._is_item(line[1])):
                return result
            if line[0] > indent:
                raise YamlSubsetError(f'line {self.index + 1}: unexpected indentation')
            match = self.KEY.match(line[1])
            if not match:
                raise YamlSubsetError(f'line {self.index + 1}: expected "key: value"')
            key = _scalar(match.group(1))
            if key in result:
                raise YamlSubsetError(f'line {self.index + 1}: duplicate key {key!r}')
            rest = _strip_comment(match.group(2) or '')
            self.index += 1
            if rest in ('|', '|-', '>', '>-'):
                result[key] = self._block_scalar(rest, indent)
            elif rest:
                result[key] = _scalar(rest)
            else:
                child = self._peek()
                if child is not None and (child[0] > indent
                                          or (child[0] == indent and self._is_item(child[1]))):
                    result[key] = self._block(child[0])
                else:
                    result[key] = None

    def _list(self, indent):
        items = []
        while True:
            line = self._peek()
            if line is None or line[0] < indent or not self._is_item(line[1]):
                return items
            if line[0] > indent:
                raise YamlSubsetError(f'line {self.index + 1}: unexpected indentation')
            content = line[1][1:].strip()
            if not content:
                self.index += 1
                child = self._peek()
                items.append(self._block(child[0]) if child and child[0] > indent else None)
            elif self.KEY.match(content):
                # "- key: value" opens a mapping whose keys align with "key".
                offset = indent + len(line[1]) - len(line[1][1:].lstrip())
                self.lines[self.index] = ' ' * offset + content
                items.append(self._map(offset))
            else:
                self.index += 1
                items.append(_scalar(content))

    def _block_scalar(self, style, parent_indent):
        body = []
        while self.index < len(self.lines):
            raw = self.lines[self.index]
            if raw.strip() and len(raw) - len(raw.lstrip(' ')) <= parent_indent:
                break
            body.append(raw)
            self.index += 1
        while body and not body[-1].strip():
            body.pop()
        if not body:
            return ''
        margin = min(len(line) - len(line.lstrip(' ')) for line in body if line.strip())
        lines = [line[margin:] if line.strip() else '' for line in body]
        if style.startswith('|'):
            text = '\n'.join(lines)
        else:
            paragraphs, current = [], []
            for line in lines:
                if line:
                    current.append(line.strip())
                else:
                    paragraphs.append(' '.join(current))
                    current = []
            paragraphs.append(' '.join(current))
            text = '\n'.join(paragraphs)
        return text if style.endswith('-') else text + '\n'


def _strip_comment(text):
    quote = None
    for position, char in enumerate(text):
        if quote:
            if char == quote:
                quote = None
        elif char in '"\'':
            quote = char
        elif char == '#' and (position == 0 or text[position - 1] == ' '):
            return text[:position].rstrip()
    return text.strip()


def _split_flow(text):
    items, current, quote = [], [], None
    for char in text:
        if quote:
            current.append(char)
            if char == quote:
                quote = None
        elif char in '"\'':
            quote = char
            current.append(char)
        elif char == ',':
            items.append(''.join(current).strip())
            current = []
        elif char in '[]{}':
            raise YamlSubsetError(f'nested flow collections are not supported: {text}')
        else:
            current.append(char)
    tail = ''.join(current).strip()
    if tail:
        items.append(tail)
    return items


def _scalar(text):
    text = _strip_comment(text)
    if text.startswith('"'):
        try:
            return json.loads(text)
        except json.JSONDecodeError as error:
            raise YamlSubsetError(f'unsupported double-quoted scalar: {text}') from error
    if text.startswith("'"):
        if len(text) < 2 or not text.endswith("'"):
            raise YamlSubsetError(f'unterminated single-quoted scalar: {text}')
        return text[1:-1].replace("''", "'")
    if text.startswith('['):
        if not text.endswith(']'):
            raise YamlSubsetError(f'unsupported flow sequence: {text}')
        return [_scalar(item) for item in _split_flow(text[1:-1])]
    if text.startswith('{'):
        if text.replace(' ', '') != '{}':
            raise YamlSubsetError(f'flow mappings are not supported: {text}')
        return {}
    if text in ('true', 'false'):
        return text == 'true'
    if text in ('null', '~'):
        return None
    if re.fullmatch(r'-?[0-9]+', text):
        return int(text)
    if ': ' in text or text.endswith(':'):
        raise YamlSubsetError(f'a plain scalar cannot contain ": "; quote it: {text}')
    return text


# ==================== COMPOSE FILE ====================

def compose_service_block(text, service):
    """Return the raw lines of one top-level service of a docker-compose.yml."""
    lines = text.splitlines()
    start = next((i for i, line in enumerate(lines) if line.rstrip() == f'  {service}:'), None)
    if start is None:
        raise KeyError(f'service {service} not found in the Compose file')
    end = next((i for i in range(start + 1, len(lines))
                if lines[i].strip() and not lines[i].startswith('   ')), len(lines))
    return lines[start + 1:end]


def compose_image(text, service):
    """Return the image reference of a service of a docker-compose.yml."""
    for line in compose_service_block(text, service):
        match = re.match(r'^    image:\s*(\S+)\s*$', line)
        if match:
            return match.group(1)
    raise KeyError(f'service {service} has no image')


def compose_profiles(text, service):
    """Return the profiles of a service ([] when it has none)."""
    for line in compose_service_block(text, service):
        match = re.match(r'^    profiles:\s*(\[.*\])\s*$', line)
        if match:
            return _scalar(match.group(1))
    return []


def published_port_problems(config):
    """Check a resolved `docker compose config --format json` document against criterion 9."""
    problems = []
    for name, service in config.get('services', {}).items():
        for port in service.get('ports', []) or []:
            target = str(port.get('target'))
            published = str(port.get('published', ''))
            host_ip = port.get('host_ip')
            if name == 'backend' and target == '9090':
                problems.append('backend publishes the private management port 9090')
            if published == '9090':
                problems.append(f'{name} publishes host port 9090')
            if name in ALLOWED_PUBLISHED:
                if host_ip != '127.0.0.1':
                    problems.append(f'{name} publishes {published} beyond loopback ({host_ip})')
                if published != ALLOWED_PUBLISHED[name]:
                    problems.append(f'{name} publishes {published}, expected '
                                    f'{ALLOWED_PUBLISHED[name]} only')
    return problems


def isolate(config, image, ports):
    """Return a copy of a resolved Compose document safe to run beside the developer's stack.

    Drops the fixed project, network and volume names (so every network and volume belongs to the
    disposable project and `down --volumes` removes it), the service profiles and the services of
    SERVICES_NOT_STARTED, replaces the backend build by `image`, and
    replaces every published port: `ports` maps a service to the container ports it may publish on
    an ephemeral loopback port; every other service publishes nothing.
    """
    isolated = json.loads(json.dumps(config))
    isolated.pop('name', None)
    for section in ('networks', 'volumes'):
        for definition in (isolated.get(section) or {}).values():
            if isinstance(definition, dict):
                definition.pop('name', None)
    for name in SERVICES_NOT_STARTED:
        isolated['services'].pop(name, None)
    for name, service in isolated['services'].items():
        service.pop('container_name', None)
        # The profile was applied when the document was resolved; the disposable project runs
        # every service it lists.
        service.pop('profiles', None)
        if name == 'backend':
            service.pop('build', None)
            service['image'] = image
            service['pull_policy'] = 'never'
        service.pop('ports', None)
        if name in ports:
            service['ports'] = [f'127.0.0.1::{port}' for port in ports[name]]
    return isolated


# ==================== ALERT RULES ====================

def load_rules(text):
    """Return the alerting rules of a Prometheus rule file as dicts with a 'group' key."""
    document = parse_yaml(text) or {}
    rules = []
    for group in document.get('groups') or []:
        for rule in group.get('rules') or []:
            if 'alert' not in rule:
                raise YamlSubsetError(f'group {group.get("name")}: only alerting rules are expected')
            rules.append(dict(rule, group=group.get('name')))
    count = len(re.findall(r'^\s*- alert:', text, re.MULTILINE))
    if count != len(rules):
        raise YamlSubsetError(f'parsed {len(rules)} alerting rules, the file declares {count}')
    return rules


# ==================== ALERTMANAGER INHIBITION ====================

# One matcher of an Alertmanager matcher list: a label name, an operator and a double-quoted value.
MATCHER = re.compile(r'^\s*([A-Za-z_][A-Za-z0-9_]*)\s*(=~|!~|!=|=)\s*"((?:[^"\\]|\\.)*)"\s*$')


def parse_matcher(text):
    """(label, operator, value) of one matcher such as alertname=~"A|B"; ValueError otherwise."""
    match = MATCHER.match(text) if isinstance(text, str) else None
    if not match:
        raise ValueError(f'unsupported matcher: {text!r}')
    label, operator, value = match.groups()
    return label, operator, re.sub(r'\\(.)', r'\1', value)


def matches(matchers, labels):
    """Whether the label set satisfies every matcher. As in Alertmanager, a missing label is the
    empty string and a regular expression must match the whole value (it is anchored)."""
    for text in matchers or []:
        label, operator, value = parse_matcher(text)
        actual = labels.get(label, '')
        if operator == '=':
            satisfied = actual == value
        elif operator == '!=':
            satisfied = actual != value
        elif operator == '=~':
            satisfied = re.fullmatch(value, actual) is not None
        else:
            satisfied = re.fullmatch(value, actual) is None
        if not satisfied:
            return False
    return True


def inhibiting_rules(config, target, firing):
    """The inhibit_rules of a parsed Alertmanager configuration that silence the alert with the
    label set target while the alerts with the label sets of firing fire: the target matches the
    rule's target_matchers, a firing alert other than the target itself matches its source_matchers,
    and the labels of the rule's equal list have the same value on both (missing counts as empty).
    amtool tests routes only, so the unit tests check the inhibitions with this evaluation."""
    found = []
    for rule in config.get('inhibit_rules') or []:
        if not matches(rule.get('target_matchers'), target):
            continue
        for source in firing:
            if source != target and matches(rule.get('source_matchers'), source) and all(
                    source.get(label, '') == target.get(label, '') for label in rule.get('equal') or []):
                found.append(rule)
                break
    return found


def runbook_name(url):
    """Return the runbook file name of a runbook_url, or None when it is not a repository runbook."""
    if not isinstance(url, str) or not url.startswith(RUNBOOK_URL_PREFIX):
        return None
    name = url[len(RUNBOOK_URL_PREFIX):].split('#', 1)[0]  # the anchor is checked by check-runbooks.py
    return name if re.fullmatch(r'[a-z0-9-]+\.md', name) else None


def rule_problems(rules, runbook_dir):
    """Cross-check alerting rules against the runbook set; return a list of problems."""
    problems = []
    seen = set()
    runbook_dir = Path(runbook_dir)
    for rule in rules:
        alert = rule.get('alert')
        where = f'rule {alert}'
        if not isinstance(alert, str) or not re.fullmatch(r'HookRelay[A-Za-z0-9]+', alert):
            problems.append(f'{where}: alert name must be HookRelay<Name>')
        if alert in seen:
            problems.append(f'{where}: duplicate alert name')
        seen.add(alert)
        if not isinstance(rule.get('expr'), str) or not rule['expr'].strip():
            problems.append(f'{where}: no expression')
        if 'for' in rule and not (isinstance(rule['for'], str) and DURATION.match(rule['for'])):
            problems.append(f'{where}: invalid for duration {rule.get("for")!r}')
        labels = rule.get('labels') or {}
        if labels.get('severity') not in SEVERITIES:
            problems.append(f'{where}: labels.severity must be one of {", ".join(SEVERITIES)}')
        for label in labels:
            if TENANT_WORDS.search(str(label)):
                problems.append(f'{where}: label {label} names tenant data')
        annotations = rule.get('annotations') or {}
        for key in ('summary', 'description', 'runbook_url'):
            if not annotations.get(key):
                problems.append(f'{where}: annotations.{key} missing')
        name = runbook_name(annotations.get('runbook_url'))
        if annotations.get('runbook_url') and name is None:
            problems.append(f'{where}: runbook_url must start with {RUNBOOK_URL_PREFIX}')
        if name is None:
            continue
        if name not in CANONICAL_RUNBOOKS:
            problems.append(f'{where}: runbook {name} is not in the canonical runbook set')
        path = runbook_dir / name
        if not path.is_file():
            problems.append(f'{where}: runbook {name} does not exist')
            continue
        trigger = runbook_section_text(path.read_text(encoding='utf-8'), 'Trigger')
        if alert not in trigger:
            problems.append(f'{where}: not named in the Trigger section of {name}')
    return problems


# ==================== RUNBOOKS ====================

def _outside_fences(text):
    """Yield (line, in_fence, fence_language) for every line of a markdown text."""
    fence = None
    for line in text.splitlines():
        match = re.match(r'^\s*(`{3,}|~{3,})\s*([A-Za-z0-9_-]*)', line)
        if fence is None and match:
            fence = match.group(1)
            yield line, True, match.group(2)
            continue
        if fence is not None:
            stripped = line.strip()
            if stripped and set(stripped) == {fence[0]} and len(stripped) >= len(fence):
                fence = None
            yield line, True, None
            continue
        yield line, False, None


def runbook_sections(text):
    """Return the level-2 headings of a runbook in order, ignoring fenced code."""
    return [line[3:].strip() for line, in_fence, _ in _outside_fences(text)
            if not in_fence and line.startswith('## ')]


def runbook_section_text(text, section):
    """Return the text of one level-2 section (without its heading), or '' when absent."""
    lines, inside = [], False
    for line, in_fence, _ in _outside_fences(text):
        if not in_fence and line.startswith('## '):
            inside = line[3:].strip() == section
            continue
        if inside:
            lines.append(line)
    return '\n'.join(lines)


def code_blocks(text, languages=None):
    """Return [(language, code)] of the fenced blocks of a markdown text."""
    blocks, current, language = [], None, None
    for line, in_fence, fence_language in _outside_fences(text):
        if in_fence and fence_language is not None:
            current, language = [], fence_language
        elif in_fence and current is not None and not re.match(r'^\s*(`{3,}|~{3,})\s*$', line):
            current.append(line)
        elif current is not None:
            if languages is None or language in languages:
                blocks.append((language, '\n'.join(current)))
            current = None
    return blocks


# A bind placeholder (?, :name or $1) cannot run verbatim; psql's own \? and casts (::text) can.
SQL_PLACEHOLDER = re.compile(r'(?<![\w:\\])\?(?!\w)|(?<![\w:]):[A-Za-z_]\w*|\$[0-9]+')
# A <value> token in a Diagnosis block is a value the operator would have to fill in.
ANGLE_PLACEHOLDER = re.compile(r'<[a-z][a-z0-9_ -]*>')
TEMPLATE_RESIDUE = re.compile(r'\{\{|\}\}|(?<![A-Za-z0-9_])(?:TODO|TBD|FIXME|XXX)(?![A-Za-z0-9_])')


def runbook_problems(name, text):
    """Check one runbook against the seven-section schema; return a list of problems."""
    problems = []
    sections = runbook_sections(text)
    if tuple(sections) != RUNBOOK_SECTIONS:
        problems.append(f'{name}: sections {sections}, expected {list(RUNBOOK_SECTIONS)} in order')
    if not text.startswith('# '):
        problems.append(f'{name}: no level-1 title on the first line')
    diagnosis = runbook_section_text(text, 'Diagnosis')
    blocks = code_blocks(diagnosis)
    if not any(language in DIAGNOSIS_LANGUAGES for language, _ in blocks):
        problems.append(f'{name}: Diagnosis has no promql, sql or shell block')
    for language, code in blocks:
        if language not in DIAGNOSIS_LANGUAGES:
            problems.append(f'{name}: Diagnosis block language {language!r} is not one of '
                            f'{", ".join(DIAGNOSIS_LANGUAGES)}')
        if language == 'sql' and SQL_PLACEHOLDER.search(code):
            problems.append(f'{name}: Diagnosis SQL uses a bind placeholder: '
                            f'{SQL_PLACEHOLDER.search(code).group(0)}')
        if ANGLE_PLACEHOLDER.search(code):
            problems.append(f'{name}: Diagnosis block has a value to fill in: '
                            f'{ANGLE_PLACEHOLDER.search(code).group(0)}')
    for number, line in enumerate(text.splitlines(), start=1):
        if TEMPLATE_RESIDUE.search(line):
            problems.append(f'{name}:{number}: template residue: {line.strip()}')
    for language, code in code_blocks(text, ('sql',)):
        if re.search(r'\bUPDATE\s+deliveries\b', code, re.IGNORECASE):
            problems.append(f'{name}: a manual UPDATE deliveries is never a runbook action')
    return problems


def index_problems(readme, rules):
    """Check docs/runbooks/README.md: canonical list, schema, severity policy and alert mapping."""
    problems = []
    for name in CANONICAL_RUNBOOKS:
        if f'`{name}`' not in readme and f'({name})' not in readme:
            problems.append(f'README: canonical runbook {name} not listed')
    for names, step in ((RUNBOOKS_ADDED_BY_R84, 'R8.4'), (RUNBOOKS_ADDED_BY_A1, 'A.1'),
                        (RUNBOOKS_ADDED_BY_R84B, 'R8.4b'), (RUNBOOKS_ADDED_BY_E5, 'E5'),
                        (RUNBOOKS_ADDED_BY_DD5, 'DD.5'), (RUNBOOKS_ADDED_BY_MW5, 'MW.5'),
                        (RUNBOOKS_ADDED_BY_MW6, 'MW.6'), (RUNBOOKS_ADDED_BY_MW8, 'MW.8')):
        for name in names:
            row = next((line for line in readme.splitlines() if name in line), '')
            if f']({name})' not in row or f'written by {step}' not in row:
                problems.append(f'README: {name} is not linked and marked "written by {step}"')
    schema = runbook_section_text(readme, 'Section schema')
    positions = [schema.find(f'**{section}**') for section in RUNBOOK_SECTIONS]
    if -1 in positions or positions != sorted(positions):
        problems.append('README: the section schema does not name the seven sections in order')
    policy = runbook_section_text(readme, 'Severity policy')
    for severity in SEVERITIES:
        if f'`{severity}`' not in policy:
            problems.append(f'README: severity policy does not define {severity}')
    mapping = runbook_section_text(readme, 'Alert to runbook mapping')
    for rule in rules:
        name = runbook_name((rule.get('annotations') or {}).get('runbook_url'))
        row = next((line for line in mapping.splitlines() if f'`{rule.get("alert")}`' in line), None)
        if row is None:
            problems.append(f'README: alert {rule.get("alert")} missing from the mapping')
        elif name and name not in row:
            problems.append(f'README: alert {rule.get("alert")} is not mapped to {name}')
    match = re.search(r'\b(\d+) runbooks\b', readme)
    if not match or int(match.group(1)) != len(CANONICAL_RUNBOOKS):
        problems.append(f'README: does not state the canonical count of {len(CANONICAL_RUNBOOKS)} '
                        'runbooks')
    return problems


# ==================== DASHBOARDS ====================

def dashboard_panels(dashboard):
    """Return every panel of a dashboard, including the panels of collapsed rows."""
    panels = []
    for panel in dashboard.get('panels') or []:
        panels.append(panel)
        panels.extend(panel.get('panels') or [])
    return panels


def dashboard_expressions(dashboard):
    """Return [(panel title, expr)] for every query target of a dashboard."""
    return [(panel.get('title'), target.get('expr'))
            for panel in dashboard_panels(dashboard) if panel.get('type') != 'row'
            for target in panel.get('targets') or []]


def _seconds(duration):
    match = re.fullmatch(r'([0-9]+)(s|m|h)', duration or '')
    return None if not match else int(match.group(1)) * {'s': 1, 'm': 60, 'h': 3600}[match.group(2)]


def dashboard_problems(name, dashboard):
    """Check a dashboard's hygiene (criterion 7); return a list of problems."""
    problems = []
    if not dashboard.get('uid'):
        problems.append(f'{name}: no uid')
    if not str(dashboard.get('title', '')).startswith('HookRelay / '):
        problems.append(f'{name}: title must start with "HookRelay / "')
    if 'hookrelay' not in (dashboard.get('tags') or []):
        problems.append(f'{name}: tags must include hookrelay')
    refresh = dashboard.get('refresh')
    if refresh and (_seconds(refresh) is None or _seconds(refresh) < 15):
        problems.append(f'{name}: refresh {refresh} is below the 15 s guard')
    for interval in (dashboard.get('timepicker') or {}).get('refresh_intervals') or []:
        if _seconds(interval) is None or _seconds(interval) < 15:
            problems.append(f'{name}: refresh interval {interval} is below the 15 s guard')
    for variable in (dashboard.get('templating') or {}).get('list') or []:
        text = json.dumps(variable)
        if TENANT_WORDS.search(text):
            problems.append(f'{name}: template variable {variable.get("name")} is bound to '
                            'tenant data')
    ids = [panel.get('id') for panel in dashboard_panels(dashboard)]
    if len(ids) != len(set(ids)) or None in ids:
        problems.append(f'{name}: panel ids must be present and unique')
    for panel in dashboard_panels(dashboard):
        if panel.get('type') == 'row':
            continue
        title = panel.get('title') or f'panel {panel.get("id")}'
        if (panel.get('datasource') or {}).get('uid') != 'prometheus':
            problems.append(f'{name}: {title}: datasource uid must be prometheus')
        targets = panel.get('targets') or []
        if not targets:
            problems.append(f'{name}: {title}: no query target')
        for target in targets:
            expr = target.get('expr')
            if not isinstance(expr, str) or not expr.strip():
                problems.append(f'{name}: {title}: target {target.get("refId")} has no expr')
                continue
            if (target.get('datasource') or {}).get('uid') != 'prometheus':
                problems.append(f'{name}: {title}: target datasource uid must be prometheus')
            for window in re.findall(r'\[([^\]]+)\]', expr):
                if window != '$__rate_interval':
                    problems.append(f'{name}: {title}: range [{window}] must be '
                                    '[$__rate_interval]')
            if TENANT_WORDS.search(expr) or TENANT_WORDS.search(target.get('legendFormat', '')):
                problems.append(f'{name}: {title}: query or legend names tenant data')
        if panel.get('type') == 'stat':
            problems += stat_panel_problems(name, title, panel)
    return problems


def stat_panel_problems(name, title, panel):
    """A stat panel shows a current status: instant queries, and no data never looks healthy.

    A range query keeps the last sample of a stopped instance on display for the whole time range
    (reducer lastNotNull); Grafana colours "No data" with the base threshold step.
    """
    problems = []
    for target in panel.get('targets') or []:
        if target.get('instant') is not True or target.get('range') is not False:
            problems.append(f'{name}: {title}: target {target.get("refId")} of a stat panel '
                            'must be an instant query (instant true, range false)')
    thresholds = ((panel.get('fieldConfig') or {}).get('defaults') or {}).get('thresholds') or {}
    base = next((step for step in thresholds.get('steps') or [] if step.get('value') is None), None)
    if base is None or 'green' in str(base.get('color', '')).lower():
        problems.append(f'{name}: {title}: the base threshold step colours "No data"; it must '
                        'exist and must not be green')
    return problems


def grafana_to_promql(expr):
    """Replace Grafana's interval variables so Prometheus can evaluate a panel expression."""
    for variable, value in GRAFANA_INTERVALS.items():
        expr = expr.replace(variable, value)
    return expr


# ==================== PROMQL ====================

PROMQL_KEYWORDS = frozenset({'and', 'or', 'unless', 'by', 'without', 'on', 'ignoring',
                             'group_left', 'group_right', 'bool', 'offset', 'inf', 'nan'})


def promql_metric_names(expr):
    """Return the metric names an expression selects (functions, keywords and labels excluded)."""
    text = re.sub(r'"(?:[^"\\]|\\.)*"|\'(?:[^\'\\]|\\.)*\'', '""', expr)
    text = re.sub(r'\{[^}]*\}', ' ', text)
    text = re.sub(r'\[[^\]]*\]', ' ', text)
    text = re.sub(r'\b(?:by|without|on|ignoring|group_left|group_right)\s*\([^)]*\)', ' ', text)
    names = set()
    for match in re.finditer(r'(?<![\w.:$])[A-Za-z_:][A-Za-z0-9_:]*', text):
        token = match.group(0)
        if token.lower() in PROMQL_KEYWORDS or text[match.end():].lstrip().startswith('('):
            continue
        names.add(token)
    return names


# ==================== SMOKE ====================

def http(method, url, auth=None, body=None, headers=None, timeout=10):
    """Return (status, bytes) of one HTTP request; HTTP errors are returned, not raised."""
    headers = dict(headers or {})
    if auth:
        headers['Authorization'] = 'Basic ' + base64.b64encode(':'.join(auth).encode()).decode()
    data = None if body is None else json.dumps(body).encode()
    if data is not None:
        headers['Content-Type'] = 'application/json'
    request = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        response = urllib.request.urlopen(request, timeout=timeout)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        return response.status, response.read()


def heartbeat_receiver_block(original, name='heartbeat'):
    """The lines of receiver name (the dead man's switch's heartbeat by default) in Alertmanager's
    reported configuration (config.original of /api/v2/status, top-level list items at column 0): ''
    for a receiver without any line, None when there is no such receiver."""
    receivers = ('\n' + original).split('\nreceivers:\n', 1)
    if len(receivers) != 2:
        return None
    block, found, inside = [], False, False
    for line in receivers[1].splitlines():
        if line.startswith('- name: '):
            inside = line == f'- name: {name}'
            found = found or inside
            continue
        if line and not line.startswith(' '):
            break  # the next top-level key
        if inside:
            block.append(line)
    return '\n'.join(block) if found else None


def wait_for(description, condition, timeout, interval=1.0):
    """Poll condition() until it returns a truthy value; raise after timeout seconds."""
    deadline = time.monotonic() + timeout
    last = None
    while True:
        try:
            result = condition()
            if result:
                return result
        except (urllib.error.URLError, ConnectionError, TimeoutError, ValueError, KeyError) as error:
            last = error
        if time.monotonic() >= deadline:
            raise RuntimeError(f'{description}: not reached within {timeout} s'
                               + (f' (last error: {type(last).__name__})' if last else ''))
        time.sleep(interval)


def prometheus_query(base, expr):
    status, payload = http('GET', base + '/api/v1/query?' + urllib.parse.urlencode({'query': expr}))
    return status, json.loads(payload)


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--image', default='hookrelay-review:local')
    parser.add_argument('--print-image', choices=sorted(OBSERVABILITY_SERVICES),
                        help='print the pinned image of an observability service and exit')
    args = parser.parse_args()
    compose_text = COMPOSE_FILE.read_text(encoding='utf-8')
    if args.print_image:
        image = compose_image(compose_text, args.print_image)
        if not PINNED_IMAGE.match(image):
            raise SystemExit(f'{args.print_image} image is not pinned by tag and digest: {image}')
        print(image)
        return

    # Static checks first: they need no Docker and fail fast.
    rules = load_rules(RULES_FILE.read_text(encoding='utf-8'))
    problems = rule_problems(rules, RUNBOOK_DIR)
    dashboards = {}
    for path in sorted(DASHBOARD_DIR.glob('*.json')):
        dashboards[path.name] = json.loads(path.read_text(encoding='utf-8'))
        problems += dashboard_problems(path.name, dashboards[path.name])
    if problems:
        raise SystemExit('\n'.join(problems))

    api_key = 'hr_live_observea_' + secrets.token_hex(24)
    grafana_auth = ('admin', secrets.token_hex(24))
    password = secrets.token_hex(24)
    # Generated credentials only. An empty --env-file keeps a developer's .env out of the spec.
    environment = dict(os.environ, **{
        'SIGNING_ENCRYPTION_KEY': base64.b64encode(secrets.token_bytes(32)).decode(),
        'POSTGRES_PASSWORD': password, 'RABBITMQ_DEFAULT_PASS': password,
        'HOOKRELAY_DEV_API_KEY': api_key,
        'GRAFANA_ADMIN_USER': grafana_auth[0], 'GRAFANA_ADMIN_PASSWORD': grafana_auth[1],
    })
    project = 'hookrelay-observe-' + secrets.token_hex(4)
    with tempfile.TemporaryDirectory(prefix='hookrelay-observe-') as directory:
        empty_env = Path(directory) / 'empty.env'
        empty_env.write_text('')
        resolved = json.loads(subprocess.run(
            ['docker', 'compose', '--env-file', str(empty_env), '-f', str(COMPOSE_FILE),
             '--profile', PROFILE, 'config', '--format', 'json'],
            check=True, text=True, capture_output=True, env=environment).stdout)
        problems = published_port_problems(resolved)
        missing = set(OBSERVABILITY_SERVICES) - set(resolved['services'])
        if problems or missing:
            raise SystemExit('\n'.join(problems + [f'service {name} missing' for name in missing]))
        isolated = isolate(resolved, args.image,
                           {'backend': [8080], **{name: [port] for name, port in
                                                  OBSERVABILITY_SERVICES.items()}})
        # The dispatcher and fan-out run so that the loop, sampler and fan-out meters exist. No
        # endpoint is created, so no webhook leaves the disposable network.
        isolated['services']['backend']['environment'].update({
            'DELIVERY_DISPATCHER_ENABLED': 'true', 'FANOUT_ENABLED': 'true',
            'FANOUT_ROLLOUT_REVIEWED': 'true', 'FANOUT_ACCEPT_EVENTS_FROM': '2000-01-01T00:00:00Z'})
        spec = Path(directory) / 'compose.json'
        spec.write_text(json.dumps(isolated, indent=2))
        spec.chmod(0o600)
        command = ['docker', 'compose', '--project-name', project, '-f', str(spec)]

        def run(*arguments, **kwargs):
            return subprocess.run(command + list(arguments), check=True, text=True,
                                  env=environment, **kwargs)

        def address(service, port):
            return 'http://' + run('port', service, str(port), capture_output=True).stdout.strip()

        try:
            run('up', '-d', '--wait', '--wait-timeout', '240')
            backend = address('backend', 8080)
            prometheus = address('prometheus', 9090)
            grafana = address('grafana', 3000)
            alertmanager = address('alertmanager', 9093)
            verify(rules, dashboards, api_key, grafana_auth, backend, prometheus, grafana,
                   alertmanager)
        except Exception:
            subprocess.run(command + ['logs', '--no-color', '--tail', '60', 'prometheus',
                                      'alertmanager', 'grafana', 'backend'], env=environment)
            raise
        finally:
            run('down', '--volumes', '--remove-orphans', '--timeout', '10')


def verify(rules, dashboards, api_key, grafana_auth, backend, prometheus, grafana, alertmanager):
    def ingest():
        status, _ = http('POST', backend + '/v1/events', body={
            'eventType': 'test.observability', 'data': {'synthetic': True}},
            headers={'X-Api-Key': api_key})
        return status == 202
    wait_for('one event accepted by the backend', ingest, 180)
    print('Observability smoke: one event accepted on 8080.', flush=True)

    assert http('GET', prometheus + '/-/ready')[0] == 200
    # --web.enable-lifecycle is off: the reload endpoint is closed.
    assert http('POST', prometheus + '/-/reload')[0] == 403, 'lifecycle API is enabled'

    def targets_up():
        targets = json.loads(http('GET', prometheus + '/api/v1/targets')[1])['data']['activeTargets']
        health = {target['labels']['job']: target['health'] for target in targets}
        return health if all(health.get(job) == 'up' for job in
                             ('hookrelay-backend', 'rabbitmq', 'prometheus', 'alertmanager')) else None
    health = wait_for('scrape targets up', targets_up, 60)
    print('Prometheus targets: ' + ', '.join(f'{job}={state}' for job, state in sorted(health.items())),
          flush=True)

    def ingested():
        status, result = prometheus_query(
            prometheus, 'sum(hookrelay_events_ingested_total{job="hookrelay-backend",outcome="created"})')
        values = result['data']['result']
        return values and float(values[0]['value'][1]) >= 1 and values[0]['value'][1]
    print('Prometheus sample: hookrelay_events_ingested_total{outcome="created"} = '
          + wait_for('ingest counter sample', ingested, 60), flush=True)

    expected = {rule['alert'] for rule in rules}

    def rules_evaluated():
        groups = json.loads(http('GET', prometheus + '/api/v1/rules?type=alert')[1])['data']['groups']
        loaded = [rule for group in groups for rule in group['rules']]
        if {rule['name'] for rule in loaded} != expected or len(loaded) != len(expected):
            raise ValueError('loaded rules differ from the rule file')
        if all(rule.get('health') == 'ok' and not rule.get('lastEvaluation', '').startswith('0001')
               for rule in loaded):
            return loaded
        return None
    loaded = wait_for('every alert rule loaded and evaluated', rules_evaluated, 90)
    for rule in loaded:
        assert rule['labels'].get('severity') in SEVERITIES, rule['name']
        name = runbook_name(rule['annotations'].get('runbook_url'))
        assert name and (RUNBOOK_DIR / name).is_file(), (rule['name'], name)
    print(f'Prometheus rules: {len(loaded)} alerting rules loaded and evaluated (health ok), each '
          'with a severity and an existing runbook.', flush=True)

    read = set().union(*(promql_metric_names(rule['expr']) for rule in rules))
    # The missing names of the last successful read of the name list; None until a read succeeds.
    observed = {'absent': None}

    def alert_inputs_emitted():
        # A series exists only after a scrape that follows its first emission: RabbitMQ's
        # per-queue series appear once the backend has declared the queues and Prometheus has
        # scraped the broker again, so poll instead of reading the name list once.
        names = set(json.loads(http('GET', prometheus + '/api/v1/label/__name__/values')[1])['data'])
        observed['absent'] = sorted(read - LAZY_METRICS - HOST_STATE_METRICS - EMAIL_METRICS - names)
        return not observed['absent']
    try:
        wait_for('every metric the alert rules read emitted', alert_inputs_emitted, 60)
    except RuntimeError:
        if observed['absent'] is None:
            # No read succeeded: keep wait_for's error, which names the last query failure.
            raise
        raise AssertionError('metrics read by alert rules but not emitted: '
                             + ', '.join(observed['absent'])) from None
    print(f'Alert inputs: {len(read - LAZY_METRICS - HOST_STATE_METRICS - EMAIL_METRICS)} of the {len(read)} metric names '
          'the rules read are emitted; registered on first use and not checked here: '
          + ', '.join(sorted(read & LAZY_METRICS)) + '; written on the beta host by deploy/bin/host-state.py, '
          'not by the backend: ' + ', '.join(sorted(read & HOST_STATE_METRICS))
          + '; present only with email enabled, which this stack does not enable: '
          + ', '.join(sorted(read & EMAIL_METRICS)) + '.', flush=True)

    wait_for('Alertmanager ready', lambda: http('GET', alertmanager + '/-/ready')[0] == 200, 60)
    receivers = [receiver['name'] for receiver in
                 json.loads(http('GET', alertmanager + '/api/v2/receivers')[1])]
    # page and ticket (remediation step R8.6), since ADR-040 the dead man's switch's heartbeat and since
    # decision 47 its failure signal heartbeat-fail.
    assert sorted(receivers) == sorted(LOCAL_RECEIVERS), receivers
    # Locally neither ping receiver has an integration: no URL file, nothing sent anywhere.
    original = json.loads(http('GET', alertmanager + '/api/v2/status')[1])['config']['original']
    for name in PING_RECEIVERS:
        block = heartbeat_receiver_block(original, name)
        assert block is not None and '_configs' not in block, (name, block)

    def heartbeat_routed():
        # The always-firing HookRelayAlertingHeartbeat is active in Alertmanager for heartbeat alone.
        alerts = json.loads(http('GET', alertmanager + '/api/v2/alerts')[1])
        found = [sorted(receiver['name'] for receiver in alert.get('receivers') or []) for alert in alerts
                 if alert.get('labels', {}).get('alertname') == 'HookRelayAlertingHeartbeat'
                 and alert.get('status', {}).get('state') == 'active']
        return found if found == [['heartbeat']] else None
    wait_for('HookRelayAlertingHeartbeat routed to heartbeat alone', heartbeat_routed, 120, interval=2.0)

    def registered():
        data = json.loads(http('GET', prometheus + '/api/v1/alertmanagers')[1])['data']
        return [entry['url'] for entry in data['activeAlertmanagers']
                if '//alertmanager:9093/' in entry['url']]
    print('Alertmanager: ready, receivers ' + ', '.join(receivers) + '; active in Prometheus as '
          + ', '.join(wait_for('Alertmanager registered in Prometheus', registered, 60)), flush=True)

    wait_for('Grafana healthy', lambda: http('GET', grafana + '/api/health')[0] == 200, 120)

    def provisioned():
        found = json.loads(http('GET', grafana + '/api/search?type=dash-db', auth=grafana_auth)[1])
        uids = {item['uid'] for item in found}
        return uids if uids == set(DASHBOARD_UIDS) else None
    uids = wait_for('three dashboards provisioned', provisioned, 60)
    status, payload = http('GET', grafana + '/api/datasources/uid/prometheus/health', auth=grafana_auth)
    assert status == 200 and json.loads(payload).get('status') == 'OK', payload
    print('Grafana: healthy; dashboards ' + ', '.join(sorted(uids))
          + '; datasource prometheus reaches Prometheus.', flush=True)

    evaluated = 0
    for name, dashboard in sorted(dashboards.items()):
        for title, expr in dashboard_expressions(dashboard):
            status, result = prometheus_query(prometheus, grafana_to_promql(expr))
            assert status == 200 and result.get('status') == 'success', (name, title, expr, result)
            evaluated += 1
    print(f'Dashboards: {evaluated} panel expressions evaluated with status success.', flush=True)

    runbook_queries = 0
    for path in sorted(RUNBOOK_DIR.glob('*.md')):
        for _, code in code_blocks(path.read_text(encoding='utf-8'), ('promql',)):
            for expr in [line for line in code.splitlines() if line.strip()]:
                status, result = prometheus_query(prometheus, expr)
                assert status == 200 and result.get('status') == 'success', (path.name, expr, result)
                runbook_queries += 1
    print(f'Runbooks: {runbook_queries} PromQL diagnosis queries evaluated with status success.',
          flush=True)
    print('Observability profile smoke passed.', flush=True)


if __name__ == '__main__':
    sys.exit(main())
