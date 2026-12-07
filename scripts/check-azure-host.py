#!/usr/bin/env python3
"""Check the Azure host setup of deploy/azure/ statically (remediation step R8.3a, ADR-024).

deploy/azure/cloud-init.yaml is the custom data of `az vm create`; deploy/azure/README.md is the
manual setup, whose fenced bash blocks and inline `az ...` spans are the commands an operator
copies. Neither may open a private port, carry a secret or drift from the reviewed host baseline.

Rules:
  cloud-config   the first line is exactly #cloud-config and the file parses as YAML in a strict
                 subset (block mappings and sequences, literal block scalars, plain and quoted
                 scalars, flow sequences of scalars; ambiguous YAML 1.1 forms such as yes/no,
                 0644 or 24.04 unquoted are refused); the top-level keys, the write_files paths,
                 owners and modes and the runcmd entry are exactly the reviewed ones
  no-secret      neither file holds a private or PGP key block, an SSH public key, a password key,
                 an Azure storage key, SAS token or connection string, a GUID (subscription or
                 tenant identifier), a long mixed-case base64 value, an e-mail address or a
                 public IPv4 address (the Azure platform address 168.63.129.16 excepted)
  docker-pinned  the host script installs exactly docker-ce, docker-ce-cli, containerd.io and
                 docker-compose-plugin as name=version (engine and CLI equal), without
                 recommends, holds them and verifies Docker's pinned signing-key fingerprint
                 before it trusts the repository; every pin is recorded verbatim in
                 docs/stack-versions.md; packages: names no Docker package; nothing uses
                 "latest", get.docker.com or a download piped into a shell
  host-baseline  SSH: ssh_pwauth false, disable_root true and the sshd drop-in with password,
                 keyboard-interactive and root login off; unattended upgrades on; Docker's data
                 root on the data-disk mount with the RequiresMountsFor and mountpoint drop-in;
                 the disk mounted by UUID with nofail and never wiped (no wipefs -a, no forced
                 mkfs, no partitioning tool, no dd); the deploy user added to the docker group;
                 no pipe into a reader that exits early (grep -q, grep -m, head: SIGPIPE under
                 pipefail); every apt-get and apt-mark runs through apt_retry, because apt fails
                 at once on a held lock
  egress-source  the cloud-init file embeds no copy of the host firewall (no nftables table, no
                 hookrelay-egress unit); the README hands it off to deploy/README.md
  nsg-rules      the README's `az network nsg rule create` commands allow inbound exactly 22/tcp
                 from <admin-ip>/32 and 80/tcp, 443/tcp and 443/udp from Internet, one port per
                 rule and every option explicit, followed by a deny-all rule with a larger
                 priority number; no outbound rule; `az network nsg rule update` only re-targets
                 allow-ssh-admin to <admin-ip>/32; no `az vm open-port`
  private-ports  no command opens, publishes or forwards 8080, 9090, 5432, 5672 or 15672, and the
                 cloud-init file never names them
  vm-create      `az vm create` uses Canonical:ubuntu-24_04-lts:server:<image-version>, Trusted
                 Launch, SSH key authentication for the admin user deploy, the custom data file,
                 the existing NSG, public IP and data disk, and no password or generated key
  cost-controls  an auto-shutdown schedule and a budget request with notifications are present
  storage        the storage account is StorageV2, Standard_LRS, HTTPS only, TLS 1.2, without
                 anonymous blob access and denying by default; the container is private; the SAS
                 comes from a stored access policy (rwdl, with an expiry), is HTTPS only and is
                 written to a file, never printed; no command lists keys or connection strings
  placeholders   every <placeholder> of the README is in the documented set and in its
                 placeholder table; the cloud-init file has none

Output: "file:line: rule: message"; exit status 1 on any violation. --print-json prints the parsed
cloud-init document as JSON (CI compares it with PyYAML's parse), --print-script prints the host
script (CI runs bash -n and ShellCheck on it). Standard library only.
"""
import argparse
import ipaddress
import json
import re
import shlex
import sys
from dataclasses import dataclass
from pathlib import Path

DEFAULT_ROOT = Path(__file__).resolve().parent.parent
CLOUD_INIT = 'deploy/azure/cloud-init.yaml'
README = 'deploy/azure/README.md'
STACK_VERSIONS = 'docs/stack-versions.md'

HOST_SCRIPT = '/usr/local/sbin/hookrelay-prepare-host'
SSHD_DROP_IN = '/etc/ssh/sshd_config.d/10-hookrelay.conf'
AUTO_UPGRADES = '/etc/apt/apt.conf.d/20auto-upgrades'
DAEMON_JSON = '/etc/docker/daemon.json'
DATA_DISK_DROP_IN = '/etc/systemd/system/docker.service.d/hookrelay-data-disk.conf'
WRITE_FILES = {
    SSHD_DROP_IN: '0644',
    AUTO_UPGRADES: '0644',
    DAEMON_JSON: '0644',
    DATA_DISK_DROP_IN: '0644',
    HOST_SCRIPT: '0700',
}
TOP_LEVEL_KEYS = frozenset({'package_update', 'package_upgrade', 'packages', 'ssh_pwauth',
                            'disable_root', 'write_files', 'runcmd'})
REQUIRED_PACKAGES = frozenset({'nftables', 'unattended-upgrades', 'gnupg', 'curl', 'git'})
DATA_MOUNT = '/srv/hookrelay-data'
DOCKER_PACKAGES = ('docker-ce', 'docker-ce-cli', 'containerd.io', 'docker-compose-plugin')
# "Docker Release (CE deb) <docker@docker.com>", as served by https://download.docker.com/linux/ubuntu/gpg
# and keyserver.ubuntu.com on 2026-12-04 (docs/stack-versions.md, "Azure host packages").
DOCKER_KEY_FINGERPRINT = '9DC858229FC7DD38854AE2D88D81803C0EBFCD88'
DOCKER_APT_URI = 'https://download.docker.com/linux/ubuntu'
DEPLOY_USER = 'deploy'

PLACEHOLDERS = frozenset({
    'resource-group', 'region', 'vm-name', 'dns-label', 'admin-ip', 'ssh-public-key-file',
    'image-version', 'alert-email', 'storage-account', 'sas-policy', 'sas-expiry',
    'drill-policy', 'drill-expiry', 'domain'})
PRIVATE_PORTS = frozenset({8080, 9090, 5432, 5672, 15672})
EXPECTED_ALLOWS = frozenset({
    ('Tcp', 22, '<admin-ip>/32'),
    ('Tcp', 80, 'Internet'),
    ('Tcp', 443, 'Internet'),
    ('Udp', 443, 'Internet'),
})
NSG_RULE_OPTIONS = ('--resource-group', '--nsg-name', '--name', '--priority', '--direction',
                    '--access', '--protocol', '--source-address-prefixes', '--source-port-ranges',
                    '--destination-address-prefixes', '--destination-port-ranges')
IMAGE = 'Canonical:ubuntu-24_04-lts:server:<image-version>'
ALLOWED_PUBLIC_ADDRESSES = frozenset({'168.63.129.16'})
ALLOWED_EMAILS = frozenset({'docker@docker.com'})


@dataclass(frozen=True)
class Violation:
    file: str
    line: int
    rule: str
    message: str


# ==================== STRICT YAML SUBSET ====================

class YamlError(ValueError):
    def __init__(self, line, message):
        super().__init__(f'line {line}: {message}')
        self.line = line


KEY = re.compile(r'([A-Za-z0-9_][A-Za-z0-9_.-]*):(?:[ ]+(.*))?$')
AMBIGUOUS_PLAIN = (
    (re.compile(r'(?i)(y|yes|n|no|on|off)'), 'a YAML 1.1 boolean'),
    (re.compile(r'[-+]?0[0-9_]+'), 'a YAML 1.1 octal number'),
    (re.compile(r'[-+]?([0-9][0-9_]*)?\.[0-9_]*([eE][-+]?[0-9]+)?'), 'a number'),
    (re.compile(r'[0-9]{4}-[0-9]{1,2}-[0-9]{1,2}.*'), 'a date'),
    (re.compile(r'[0-9]+(:[0-5]?[0-9])+'), 'a sexagesimal number'),
)


class _Parser:
    """Recursive-descent parser for the YAML subset this repository writes cloud-config in."""

    def __init__(self, text):
        self.lines = text.split('\n')
        self.index = 0

    def peek(self):
        """(indent, content) of the next line that is neither blank nor a comment, or None."""
        while self.index < len(self.lines):
            raw = self.lines[self.index]
            stripped = raw.strip()
            if stripped and not stripped.startswith('#'):
                indent = len(raw) - len(raw.lstrip(' '))
                if raw[indent] == '\t':
                    raise YamlError(self.index + 1, 'tab in indentation')
                return indent, raw[indent:].rstrip()
            self.index += 1
        return None

    def document(self):
        node = self.block(0)
        if self.peek() is not None:
            raise YamlError(self.index + 1, 'content after the document')
        return node

    def block(self, indent):
        upcoming = self.peek()
        if upcoming is None:
            return None
        found, content = upcoming
        if found != indent:
            raise YamlError(self.index + 1, f'expected indentation {indent}, found {found}')
        if content == '-' or content.startswith('- '):
            return self.sequence(indent)
        return self.mapping(indent)

    def sequence(self, indent):
        items = []
        while True:
            upcoming = self.peek()
            if upcoming is None or upcoming[0] < indent:
                return items
            found, content = upcoming
            if found > indent:
                raise YamlError(self.index + 1, 'unexpected indentation in a sequence')
            if not content.startswith('- '):
                raise YamlError(self.index + 1, 'a sequence item must start with "- "')
            rest = content[2:].lstrip(' ')
            item_indent = indent + (len(content) - len(rest))
            if KEY.match(rest):
                # A mapping that starts on the item's line: parse that line as its first entry.
                self.lines[self.index] = ' ' * item_indent + rest
                items.append(self.mapping(item_indent))
            else:
                line = self.index + 1
                self.index += 1
                items.append(self.value(rest, indent, line))

    def mapping(self, indent):
        result = {}
        while True:
            upcoming = self.peek()
            if upcoming is None or upcoming[0] < indent:
                return result
            found, content = upcoming
            if found > indent:
                raise YamlError(self.index + 1, 'unexpected indentation in a mapping')
            match = KEY.match(content)
            if not match:
                raise YamlError(self.index + 1, 'expected "key: value"')
            key, rest = match.group(1), (match.group(2) or '').strip()
            line = self.index + 1
            if key in result:
                raise YamlError(line, f'duplicate key "{key}"')
            self.index += 1
            if rest == '' or rest.startswith('#'):
                nested = self.peek()
                result[key] = self.block(nested[0]) if nested and nested[0] > indent else None
            else:
                result[key] = self.value(rest, indent, line)

    def value(self, text, parent_indent, line):
        if text.startswith('|'):
            return self.literal(text, parent_indent, line)
        return scalar(text, line)

    def literal(self, header, parent_indent, line):
        match = re.fullmatch(r'\|([+-]?)(?:[ ]+#.*)?', header)
        if not match:
            raise YamlError(line, f'unsupported block scalar header "{header}"')
        chomping = match.group(1)
        content, indent = [], None
        while self.index < len(self.lines):
            raw = self.lines[self.index]
            if raw.strip() == '':
                content.append('')
                self.index += 1
                continue
            found = len(raw) - len(raw.lstrip(' '))
            if indent is None:
                if found <= parent_indent:
                    break
                indent = found
            if found < indent:
                break
            content.append(raw[indent:])
            self.index += 1
        trailing = 0
        while content and content[-1] == '':
            content.pop()
            trailing += 1
        text = '\n'.join(content)
        if not text:
            return ''
        if chomping == '-':
            return text
        return text + '\n' * (1 + trailing if chomping == '+' else 1)


def _quoted(text, line):
    """(value, rest) of a single- or double-quoted scalar at the start of text."""
    quote = text[0]
    out, position = [], 1
    while position < len(text):
        char = text[position]
        if quote == "'" and char == "'":
            if text[position + 1:position + 2] == "'":
                out.append("'")
                position += 2
                continue
            return ''.join(out), text[position + 1:]
        if quote == '"' and char == '\\':
            escape = text[position + 1:position + 2]
            mapped = {'\\': '\\', '"': '"', 'n': '\n', 't': '\t', '/': '/'}.get(escape)
            if mapped is None:
                raise YamlError(line, f'unsupported escape "\\{escape}"')
            out.append(mapped)
            position += 2
            continue
        if quote == '"' and char == '"':
            return ''.join(out), text[position + 1:]
        out.append(char)
        position += 1
    raise YamlError(line, 'unterminated quoted scalar')


def _after_scalar(rest, line):
    rest = rest.strip()
    if rest and not rest.startswith('#'):
        raise YamlError(line, f'unexpected text after a scalar: "{rest}"')


def _plain(text, line):
    text = re.sub(r'[ ]+#.*$', '', text).strip()
    if text == '':
        return None
    if text[0] in '{}&*!|>%@`,[]#' or text.startswith(('- ', '? ', ': ')):
        raise YamlError(line, f'unsupported plain scalar "{text}"')
    if ': ' in text or text.endswith(':'):
        raise YamlError(line, f'ambiguous plain scalar "{text}" (quote it)')
    if text in ('true', 'false'):
        return text == 'true'
    if text in ('null', '~'):
        return None
    if re.fullmatch(r'[-+]?(0|[1-9][0-9]*)', text):
        return int(text)
    for pattern, kind in AMBIGUOUS_PLAIN:
        if pattern.fullmatch(text):
            raise YamlError(line, f'"{text}" reads as {kind} in YAML 1.1; quote it')
    if text.lower() in ('true', 'false', 'null') or text in ('.inf', '.nan'):
        raise YamlError(line, f'"{text}" is ambiguous; quote it')
    return text


def scalar(text, line):
    text = text.strip()
    if text[0] in '\'"':
        value, rest = _quoted(text, line)
        _after_scalar(rest, line)
        return value
    if text[0] == '[':
        end = text.rfind(']')
        if end < 0:
            raise YamlError(line, 'unterminated flow sequence')
        _after_scalar(text[end + 1:], line)
        inner = text[1:end].strip()
        if not inner:
            return []
        items, rest = [], inner
        while True:
            rest = rest.lstrip()
            if rest[:1] in ('"', "'"):
                item, rest = _quoted(rest, line)
            else:
                item, _, rest = rest.partition(',')
                if any(char in item for char in '[]{}'):
                    raise YamlError(line, 'nested flow collections are not supported')
                items.append(_plain(item, line))
                if not _:
                    return items
                continue
            items.append(item)
            rest = rest.lstrip()
            if not rest:
                return items
            if not rest.startswith(','):
                raise YamlError(line, 'expected "," in a flow sequence')
            rest = rest[1:]
    return _plain(text, line)


def load_yaml(text):
    """Parse text in the supported YAML subset; raise YamlError on anything outside it."""
    return _Parser(text).document()


# ==================== MARKDOWN COMMANDS ====================

@dataclass(frozen=True)
class Command:
    line: int
    argv: tuple
    redirects: tuple
    inline: bool = False


@dataclass(frozen=True)
class Heredoc:
    line: int
    body: str


FENCE = re.compile(r'^(\s*)(`{3,})\s*([A-Za-z]*)\s*$')
HEREDOC = re.compile(r"<<-?\s*(['\"]?)([A-Za-z_][A-Za-z0-9_]*)\1")
INLINE_AZ = re.compile(r'`(az [^`]* --[^`]+)`')
PLACEHOLDER = re.compile(r'<([a-z][a-z0-9-]*)>')
OPERATORS = frozenset({'&&', '||', '|', ';', '(', ')', '&', ';;'})
REDIRECTIONS = frozenset({'>', '>>', '<', '2>', '&>', '>|'})


def _logical_lines(block_lines):
    """Join continuation lines; yield ('cmd', line, text) or ('heredoc', line, body)."""
    position = 0
    while position < len(block_lines):
        start, text = block_lines[position]
        while text.endswith('\\') and position + 1 < len(block_lines):
            position += 1
            text = text[:-1] + ' ' + block_lines[position][1].strip()
        position += 1
        yield 'cmd', start, text
        for match in HEREDOC.finditer(text):
            terminator, body = match.group(2), []
            while position < len(block_lines) and block_lines[position][1].strip() != terminator:
                body.append(block_lines[position][1])
                position += 1
            position += 1
            yield 'heredoc', start, '\n'.join(body)


def _split(line, text, inline=False):
    # Placeholders such as <vm-name> are words, not redirections: protect them from the lexer.
    text = PLACEHOLDER.sub(lambda match: f'\x00{match.group(1)}\x01', text)
    lexer = shlex.shlex(text, posix=True, punctuation_chars=True)
    lexer.whitespace_split = True
    lexer.commenters = '#'
    try:
        tokens = list(lexer)
    except ValueError as error:
        raise ValueError(f'line {line}: {error}') from error
    tokens = [token.replace('\x00', '<').replace('\x01', '>') for token in tokens]
    commands, argv, redirects, pending = [], [], [], False
    for token in tokens:
        if pending:
            redirects.append(token)
            pending = False
        elif token in OPERATORS:
            if argv:
                commands.append(Command(line, tuple(argv), tuple(redirects), inline))
            argv, redirects = [], []
        elif token in REDIRECTIONS:
            pending = True
        elif token.startswith('<<'):
            continue
        else:
            argv.append(token)
    if argv:
        commands.append(Command(line, tuple(argv), tuple(redirects), inline))
    return commands


def readme_commands(text):
    """Return (commands, heredocs, errors) of the fenced bash blocks and of the inline `az ...`
    spans that carry an option (a span such as `az vm create` in prose names a command, it is not one)."""
    commands, heredocs, errors = [], [], []
    lines = text.splitlines()
    position = 0
    while position < len(lines):
        match = FENCE.match(lines[position])
        if not match:
            for inline in INLINE_AZ.finditer(lines[position]):
                try:
                    commands.extend(_split(position + 1, inline.group(1), inline=True))
                except ValueError as error:
                    errors.append((position + 1, str(error)))
            position += 1
            continue
        indent, fence, language = len(match.group(1)), match.group(2), match.group(3)
        block, position = [], position + 1
        while position < len(lines) and lines[position].strip() != fence:
            block.append((position + 1, lines[position][indent:] if lines[position][:indent].strip() == ''
                          else lines[position]))
            position += 1
        position += 1
        if language not in ('bash', 'sh', 'shell'):
            continue
        for kind, line, body in _logical_lines(block):
            if kind == 'heredoc':
                heredocs.append(Heredoc(line, body))
                continue
            if body.strip().startswith('#') or not body.strip():
                continue
            try:
                commands.extend(_split(line, body))
            except ValueError as error:
                errors.append((line, str(error)))
    return commands, heredocs, errors


def az_parts(command):
    """(subcommand words, {option: [values]}) of an `az` command."""
    argv = list(command.argv)
    words, position = [], 1
    while position < len(argv) and not argv[position].startswith('-'):
        words.append(argv[position])
        position += 1
    options, current = {}, None
    for token in argv[position:]:
        if token.startswith('--'):
            name, _, inline = token.partition('=')
            current = options.setdefault(name, [])
            if inline:
                current.append(inline)
        elif current is not None:
            current.append(token)
    return tuple(words), options


# ==================== RULES ====================

def _line_of(text, offset):
    return text.count('\n', 0, offset) + 1


def check_secrets(relative, text):
    found = []
    patterns = (
        (r'-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----', 'a private key block'),
        (r'-----BEGIN PGP ', 'a PGP block (the Docker key is fetched and fingerprint-checked)'),
        (r'\b(?:ssh-(?:rsa|ed25519|dss)|ecdsa-sha2-nistp[0-9]+|sk-ssh-ed25519@openssh\.com)\s+AAAA',
         'an SSH public key (pass it with --ssh-key-values)'),
        (r'(?i)\b(?:AccountKey|SharedAccessSignature|DefaultEndpointsProtocol)=', 'a storage connection string'),
        (r'(?:[?&]|\b)sig=[A-Za-z0-9%+/=]{16,}', 'a SAS signature'),
        (r'\bsv=[0-9]{4}-[0-9]{2}-[0-9]{2}&', 'a SAS token'),
        (r'(?i)\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b',
         'a GUID (subscription or tenant identifier)'),
        (r'(?im)^\s*(?:passwd|password|plain_text_passwd|hashed_passwd|chpasswd|ssh_authorized_keys)\s*:',
         'a password or key setting'),
    )
    for pattern, what in patterns:
        for match in re.finditer(pattern, text):
            found.append(Violation(relative, _line_of(text, match.start()), 'no-secret', f'{what}'))
    for match in re.finditer(r'(?<![A-Za-z0-9+/])[A-Za-z0-9+/]{40,}={0,2}', text):
        token = match.group(0)
        if re.search('[a-z]', token) and re.search('[A-Z]', token) and re.search('[0-9]', token):
            found.append(Violation(relative, _line_of(text, match.start()), 'no-secret',
                                   'a long base64 value (an account key or token?)'))
    for match in re.finditer(r'[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+', text):
        if match.group(0).lower() not in ALLOWED_EMAILS:
            found.append(Violation(relative, _line_of(text, match.start()), 'no-secret',
                                   f'an e-mail address "{match.group(0)}" (use <alert-email>)'))
    for match in re.finditer(r'(?<![0-9.])([0-9]{1,3}(?:\.[0-9]{1,3}){3})(?![0-9.])', text):
        try:
            address = ipaddress.IPv4Address(match.group(1))
        except ValueError:
            continue
        if address.is_global and str(address) not in ALLOWED_PUBLIC_ADDRESSES:
            found.append(Violation(relative, _line_of(text, match.start()), 'no-secret',
                                   f'a public IPv4 address {address} (use <admin-ip>)'))
    return found


def _files_by_path(document):
    return {item.get('path'): item for item in document.get('write_files') or [] if isinstance(item, dict)}


def check_cloud_config(text, document):
    found = []

    def violation(message, line=1, rule='cloud-config'):
        found.append(Violation(CLOUD_INIT, line, rule, message))

    if text.split('\n', 1)[0] != '#cloud-config':
        violation('the first line must be exactly "#cloud-config"')
    if not isinstance(document, dict):
        violation('the document must be a mapping')
        return found
    keys = set(document)
    if keys != TOP_LEVEL_KEYS:
        violation(f'top-level keys must be exactly {sorted(TOP_LEVEL_KEYS)}; '
                  f'unexpected {sorted(keys - TOP_LEVEL_KEYS)}, missing {sorted(TOP_LEVEL_KEYS - keys)}')
    files = _files_by_path(document)
    if set(files) != set(WRITE_FILES) or len(files) != len(document.get('write_files') or []):
        violation(f'write_files must be exactly {sorted(WRITE_FILES)}')
    for path, mode in WRITE_FILES.items():
        item = files.get(path) or {}
        if item and (item.get('owner') != 'root:root' or item.get('permissions') != mode
                     or not isinstance(item.get('content'), str) or set(item) != {'path', 'owner', 'permissions', 'content'}):
            violation(f'{path}: owner root:root, permissions \'{mode}\' and content only')
    if document.get('runcmd') not in ([[HOST_SCRIPT]], [HOST_SCRIPT]):
        violation(f'runcmd must run only {HOST_SCRIPT}')
    for match in re.finditer(r'(?<![0-9])(8080|9090|5432|5672|15672)(?![0-9])', text):
        found.append(Violation(CLOUD_INIT, _line_of(text, match.start()), 'private-ports',
                               f'port {match.group(1)} has no business in the host setup'))
    for match in re.finditer(r'<[a-z][a-z0-9-]*>', text):
        found.append(Violation(CLOUD_INIT, _line_of(text, match.start()), 'placeholders',
                               f'{match.group(0)}: the custom data must be usable unchanged'))
    for pattern, what in ((r'table\s+(?:inet|ip|ip6)\s', 'an nftables table'),
                          (r'hookrelay_egress', 'the HookRelay firewall table'),
                          (r'hookrelay-egress\.(?:service|nft)', 'the HookRelay firewall unit or policy')):
        for match in re.finditer(pattern, text):
            found.append(Violation(CLOUD_INIT, _line_of(text, match.start()), 'egress-source',
                                   f'{what}: installed from the release checkout (deploy/README.md), never copied here'))
    return found


def _script_line(text, needle):
    position = text.find(needle)
    return _line_of(text, position) if position >= 0 else 1


def check_host_script(text, document, stack_text):
    found = []
    files = _files_by_path(document) if isinstance(document, dict) else {}
    script = (files.get(HOST_SCRIPT) or {}).get('content') or ''

    def violation(rule, message, needle=None):
        found.append(Violation(CLOUD_INIT, _script_line(text, needle) if needle else 1, rule, message))

    def assignment(name):
        match = re.search(rf'^{name}=(\S+)$', script, re.MULTILINE)
        return match.group(1) if match else None

    # docker-pinned
    array = re.search(r'^DOCKER_PACKAGES=\(\n(.*?)\n\)$', script, re.MULTILINE | re.DOTALL)
    pins = {}
    for item in (array.group(1).split() if array else []):
        name, _, version = item.partition('=')
        if not re.fullmatch(r'(?:[0-9]+:)?[0-9][A-Za-z0-9.+~-]*', version):
            violation('docker-pinned', f'{item}: not name=version with an exact version', item)
        pins[name] = version
    if tuple(pins) != DOCKER_PACKAGES:
        violation('docker-pinned', f'DOCKER_PACKAGES must pin exactly {", ".join(DOCKER_PACKAGES)} in this order',
                  'DOCKER_PACKAGES=(')
    elif pins['docker-ce'] != pins['docker-ce-cli']:
        violation('docker-pinned', 'docker-ce and docker-ce-cli must have the same version', 'docker-ce-cli=')
    for name, version in pins.items():
        if f'`{name}`' not in stack_text or f'`{version}`' not in stack_text:
            violation('docker-pinned', f'{name}={version} is not recorded in {STACK_VERSIONS}', f'{name}=')
    required = (
        ('--no-install-recommends "${DOCKER_PACKAGES[@]}"', 'installs the pins without recommended packages'),
        ('apt-mark hold "${DOCKER_PACKAGES[@]%%=*}"', 'holds the pinned packages'),
        ('verify_docker_key "$key"', 'verifies the signing key before installing it'),
        ('Signed-By: $DOCKER_KEYRING', 'binds the repository to that key only'),
    )
    for needle, what in required:
        if needle not in script:
            violation('docker-pinned', f'the host script must contain {needle!r} ({what})')
    if assignment('DOCKER_KEY_FINGERPRINT') != DOCKER_KEY_FINGERPRINT:
        violation('docker-pinned', f'DOCKER_KEY_FINGERPRINT must be {DOCKER_KEY_FINGERPRINT}', 'DOCKER_KEY_FINGERPRINT=')
    if assignment('DOCKER_APT_URI') != DOCKER_APT_URI:
        violation('docker-pinned', f'DOCKER_APT_URI must be {DOCKER_APT_URI}', 'DOCKER_APT_URI=')
    for package in (document.get('packages') or []) if isinstance(document, dict) else []:
        if re.search(r'docker|containerd|moby|runc', str(package)):
            violation('docker-pinned', f'packages: {package} must come pinned from the host script', str(package))
    for pattern, what in ((r'\blatest\b', '"latest"'), (r'get\.docker\.com', 'the convenience script'),
                          (r'\|\s*(?:sudo\s+)?(?:ba)?sh\b', 'a download piped into a shell')):
        for match in re.finditer(pattern, text):
            found.append(Violation(CLOUD_INIT, _line_of(text, match.start()), 'docker-pinned', f'uses {what}'))

    # host-baseline
    if not isinstance(document, dict):
        return found
    if document.get('ssh_pwauth') is not False or document.get('disable_root') is not True:
        violation('host-baseline', 'ssh_pwauth must be false and disable_root true')
    if document.get('package_update') is not True or document.get('package_upgrade') is not True:
        violation('host-baseline', 'package_update and package_upgrade must be true')
    missing = REQUIRED_PACKAGES - set(document.get('packages') or [])
    if missing:
        violation('host-baseline', f'packages must include {sorted(missing)}')
    sshd = (files.get(SSHD_DROP_IN) or {}).get('content') or ''
    for setting in ('PasswordAuthentication no', 'KbdInteractiveAuthentication no', 'PermitRootLogin no'):
        if not re.search(rf'^{setting}$', sshd, re.MULTILINE):
            violation('host-baseline', f'{SSHD_DROP_IN} must set "{setting}"')
    upgrades = (files.get(AUTO_UPGRADES) or {}).get('content') or ''
    for setting in ('APT::Periodic::Update-Package-Lists "1";', 'APT::Periodic::Unattended-Upgrade "1";'):
        if setting not in upgrades:
            violation('host-baseline', f'{AUTO_UPGRADES} must set {setting}')
    try:
        daemon = json.loads((files.get(DAEMON_JSON) or {}).get('content') or 'null')
    except json.JSONDecodeError:
        daemon = None
    if daemon != {'data-root': f'{DATA_MOUNT}/docker'}:
        violation('host-baseline', f'{DAEMON_JSON} must set only "data-root": "{DATA_MOUNT}/docker"')
    drop_in = (files.get(DATA_DISK_DROP_IN) or {}).get('content') or ''
    for setting in (f'RequiresMountsFor={DATA_MOUNT}', f'ExecStartPre=/usr/bin/mountpoint --quiet {DATA_MOUNT}'):
        if not re.search(rf'^{re.escape(setting)}$', drop_in, re.MULTILINE):
            violation('host-baseline', f'{DATA_DISK_DROP_IN} must contain {setting}')
    if 'set -euo pipefail' not in script:
        violation('host-baseline', 'the host script must run with set -euo pipefail')
    if assignment('DATA_MOUNT') != DATA_MOUNT or assignment('DEPLOY_USER') != DEPLOY_USER:
        violation('host-baseline', f'the host script must use DATA_MOUNT={DATA_MOUNT} and DEPLOY_USER={DEPLOY_USER}')
    for needle, what in (('usermod --append --groups docker "$DEPLOY_USER"', 'adds the deploy user to the docker group'),
                         ('entry="UUID=$uuid $DATA_MOUNT ext4 defaults,nofail', 'mounts the disk by UUID with nofail'),
                         ('wipefs --noheadings --output TYPE "$device"', 'lists signatures before formatting'),
                         ('systemctl mask nftables.service', 'masks the flush-ruleset service')):
        if needle not in script:
            violation('host-baseline', f'the host script must contain {needle!r} ({what})')
    # A reader that exits before its input ends (grep -q, grep -m, head) kills the writer with SIGPIPE
    # once the output exceeds a pipe buffer, and pipefail turns that into a failure of a correct check.
    for match in re.finditer(r'(?<!\|)\|(?!\|)[ \t]*(?:grep[ \t](?:[^|\n]*[ \t])?(?:-[A-Za-z]*[qm][A-Za-z]*|--quiet|'
                             r'--silent|--max-count)\b|head\b)', script):
        start, end = script.rfind('\n', 0, match.start()) + 1, script.find('\n', match.end())
        violation('host-baseline', 'the host script pipes into a reader that exits early (SIGPIPE under '
                                   'pipefail); capture the output first', script[start:end].strip())
    # apt-daily or unattended-upgrades may hold apt's locks at first boot.
    for match in re.finditer(r'^[ \t]*(.*\bapt-(?:get|mark)\b.*)$', script, re.MULTILINE):
        line = match.group(1)
        if not line.startswith(('#', 'apt_retry apt-')):
            violation('host-baseline', 'every apt-get and apt-mark of the host script runs through apt_retry '
                                       '(apt fails at once on a held lock)', line)
    if len(re.findall(r'\bmkfs', script)) != 1:
        violation('host-baseline', 'the host script must format in exactly one place')
    for pattern, what in ((r'wipefs[ \t]+(?:\S+[ \t]+)*(?:-a|--all)\b', 'wipes signatures'),
                          (r'\bmkfs\S*[ \t]+(?:\S+[ \t]+)*(?:-F|--force)\b', 'forces mkfs'),
                          (r'\b(?:sfdisk|sgdisk|fdisk|parted)\b', 'partitions a disk'),
                          (r'\bdd\s+', 'writes raw blocks')):
        for match in re.finditer(pattern, script):
            violation('host-baseline', f'the host script {what}', match.group(0))
    return found


def check_readme(text, commands, heredocs, errors):
    found = [Violation(README, line, 'readme-syntax', message) for line, message in errors]

    def violation(line, rule, message):
        found.append(Violation(README, line, rule, message))

    az = [(command, *az_parts(command)) for command in commands if command.argv[0] == 'az']

    def select(*words):
        """The fenced commands of one az command group; inline spans repeat them in prose."""
        return [(command, options) for command, sub, options in az
                if sub[:len(words)] == words and not command.inline]

    # nsg-rules
    allows, denies = {}, []
    for command, options in select('network', 'nsg', 'rule', 'create'):
        missing = [option for option in NSG_RULE_OPTIONS if not options.get(option)]
        if missing:
            violation(command.line, 'nsg-rules', f'NSG rule without explicit {", ".join(missing)} '
                                                  '(the defaults are port 80 and any source)')
            continue
        direction, access = options['--direction'][0], options['--access'][0]
        protocol, priority = options['--protocol'][0], options['--priority'][0]
        if direction != 'Inbound':
            violation(command.line, 'nsg-rules', 'no outbound NSG rule: egress is the host policy (deploy/egress)')
        elif access == 'Allow':
            for port in options['--destination-port-ranges']:
                if not port.isdigit():
                    violation(command.line, 'nsg-rules', f'allow rules open single ports only, not "{port}"')
                    continue
                for source in options['--source-address-prefixes']:
                    allows.setdefault((protocol, int(port), source), (command.line, int(priority)))
        elif access == 'Deny':
            denies.append((command, options))
    for extra in sorted(set(allows) - EXPECTED_ALLOWS, key=str):
        violation(allows[extra][0], 'nsg-rules', f'unexpected inbound allow {extra}')
    for absent in sorted(EXPECTED_ALLOWS - set(allows), key=str):
        violation(1, 'nsg-rules', f'missing inbound allow {absent}')
    deny_all = [(command, options) for command, options in denies
                if all(options[option] == ['*'] for option in ('--protocol', '--source-address-prefixes',
                                                                '--destination-address-prefixes', '--source-port-ranges',
                                                                '--destination-port-ranges'))]
    if not deny_all:
        violation(1, 'nsg-rules', 'missing the inbound deny-all rule')
    elif allows and int(deny_all[0][1]['--priority'][0]) <= max(priority for _, priority in allows.values()):
        violation(deny_all[0][0].line, 'nsg-rules', 'the deny-all rule must come after every allow rule')
    for command, options in select('network', 'nsg', 'rule', 'update'):
        if (options.get('--name') != ['allow-ssh-admin'] or options.get('--source-address-prefixes') != ['<admin-ip>/32']
                or set(options) - {'--resource-group', '--nsg-name', '--name', '--source-address-prefixes'}):
            violation(command.line, 'nsg-rules', 'an NSG update may only re-target allow-ssh-admin to <admin-ip>/32')
    for command, sub, _ in az:
        if sub[:2] == ('vm', 'open-port'):
            violation(command.line, 'nsg-rules', 'az vm open-port bypasses the reviewed NSG rules')

    # private-ports
    for command in commands:
        for position, token in enumerate(command.argv):
            values = []
            name, _, inline = token.partition('=')
            if command.argv[0] == 'az' and name.startswith('--') and 'port' in name and name != '--source-port-ranges':
                # An az option takes every value up to the next option (as az_parts reads them).
                values = [inline] if inline else []
                for value in command.argv[position + 1:]:
                    if value.startswith('--'):
                        break
                    values.append(value)
            elif command.argv[0] in ('docker', 'ssh') and token in ('-p', '--publish', '-L', '-R'):
                values = list(command.argv[position + 1:position + 2])
            for value in values:
                for number in re.findall(r'[0-9]+', value):
                    if int(number) in PRIVATE_PORTS:
                        violation(command.line, 'private-ports', f'{token} {value} opens a private port')
                for low, high in re.findall(r'([0-9]+)-([0-9]+)', value):
                    if any(int(low) <= port <= int(high) for port in PRIVATE_PORTS):
                        violation(command.line, 'private-ports', f'{token} {value} covers a private port')

    # vm-create
    creates = select('vm', 'create')
    if not creates:
        violation(1, 'vm-create', 'no az vm create command')
    for command, options in creates:
        expected = {'--image': [IMAGE], '--authentication-type': ['ssh'],
                    '--ssh-key-values': ['<ssh-public-key-file>'], '--admin-username': [DEPLOY_USER],
                    '--custom-data': [CLOUD_INIT], '--security-type': ['TrustedLaunch'],
                    '--enable-secure-boot': ['true'], '--enable-vtpm': ['true'],
                    '--nsg': ['<vm-name>-nsg'], '--public-ip-address': ['<vm-name>-ip'],
                    '--attach-data-disks': ['<vm-name>-data']}
        for option, value in expected.items():
            if options.get(option) != value:
                violation(command.line, 'vm-create', f'{option} must be {" ".join(value)}')
        for option in ('--admin-password', '--generate-ssh-keys', '--nsg-rule', '--data-disk-sizes-gb'):
            if option in options:
                violation(command.line, 'vm-create', f'{option} is not part of the reviewed VM')

    # cost-controls
    if not any('--time' in options for _, options in select('vm', 'auto-shutdown')):
        violation(1, 'cost-controls', 'no az vm auto-shutdown schedule')
    budgets = [command for command, options in select('rest')
               if options.get('--method') == ['put'] and 'Microsoft.Consumption/budgets' in ' '.join(options.get('--url', []))]
    if not budgets or not any('"notifications"' in heredoc.body and '"thresholdType"' in heredoc.body
                              for heredoc in heredocs):
        violation(1, 'cost-controls', 'no budget request with notifications')

    # storage
    expected_account = {'--kind': ['StorageV2'], '--sku': ['Standard_LRS'], '--https-only': ['true'],
                        '--min-tls-version': ['TLS1_2'], '--allow-blob-public-access': ['false'],
                        '--default-action': ['Deny']}
    accounts = select('storage', 'account', 'create')
    if not accounts:
        violation(1, 'storage', 'no az storage account create command')
    for command, options in accounts:
        for option, value in expected_account.items():
            if options.get(option) != value:
                violation(command.line, 'storage', f'{option} must be {value[0]}')
    for command, options in select('storage', 'container-rm', 'create'):
        if options.get('--public-access') != ['off']:
            violation(command.line, 'storage', 'the backup container must be private (--public-access off)')
    for command, options in select('storage', 'container', 'policy', 'create'):
        # rwdl is the pgBackRest credential; rl is the read-only credential of a restore drill.
        if options.get('--permissions') not in (['rwdl'], ['rl']) or not options.get('--expiry'):
            violation(command.line, 'storage', 'the stored access policy grants rwdl (backups) or rl (drills) with an expiry')
    sas = select('storage', 'container', 'generate-sas')
    if not sas:
        violation(1, 'storage', 'no SAS generation')
    for command, options in sas:
        if (not options.get('--policy-name') or '--https-only' not in options or options.get('--output') != ['tsv']
                or not command.redirects or '--permissions' in options or '--expiry' in options):
            violation(command.line, 'storage', 'the SAS comes from the stored access policy, HTTPS only, '
                                               'written to a file with --output tsv, never printed')
    for command, sub, options in az:
        if sub[:3] in (('storage', 'account', 'keys'),) and sub[3:4] == ('list',) \
                or sub[:3] == ('storage', 'account', 'show-connection-string') \
                or any(not value.startswith('$') for value in options.get('--account-key', [])):
            violation(command.line, 'storage', 'never print or paste an account key or connection string')

    # egress-source
    if '../README.md#provisioning-order' not in text:
        violation(1, 'egress-source', 'the README must hand off to deploy/README.md#provisioning-order')

    # placeholders
    table = set(re.findall(r'^\| `<([a-z][a-z0-9-]*)>` \|', text, re.MULTILINE))
    if table != PLACEHOLDERS:
        violation(1, 'placeholders', f'the placeholder table must list exactly {sorted(PLACEHOLDERS)}')
    for match in PLACEHOLDER.finditer(text):
        if match.group(1) not in PLACEHOLDERS:
            violation(_line_of(text, match.start()), 'placeholders', f'undocumented placeholder <{match.group(1)}>')
    return found


def check(root):
    """Return (violations, document) for the repository at root."""
    root = Path(root)
    violations = []
    texts = {}
    for relative in (CLOUD_INIT, README, STACK_VERSIONS):
        path = root / relative
        if not path.is_file():
            violations.append(Violation(relative, 1, 'missing', 'file not found'))
            texts[relative] = ''
        else:
            texts[relative] = path.read_text(encoding='utf-8')
            if not texts[relative].strip():
                violations.append(Violation(relative, 1, 'missing', 'file is empty'))
    cloud_init, readme = texts[CLOUD_INIT], texts[README]
    document, parsed = None, False
    if cloud_init.strip():
        try:
            document = load_yaml(cloud_init)
            parsed = True
        except YamlError as error:
            violations.append(Violation(CLOUD_INIT, error.line, 'cloud-config', str(error)))
    if parsed:
        violations.extend(check_cloud_config(cloud_init, document))
        if isinstance(document, dict):
            violations.extend(check_host_script(cloud_init, document, texts[STACK_VERSIONS]))
    for relative in (CLOUD_INIT, README):
        violations.extend(check_secrets(relative, texts[relative]))
    if readme.strip():
        commands, heredocs, errors = readme_commands(readme)
        violations.extend(check_readme(readme, commands, heredocs, errors))
    return violations, document


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--root', type=Path, default=DEFAULT_ROOT,
                        help='repository root (default: the parent of scripts/)')
    output = parser.add_mutually_exclusive_group()
    output.add_argument('--print-json', action='store_true',
                        help='print the parsed cloud-init document as JSON and exit')
    output.add_argument('--print-script', action='store_true',
                        help='print the host script embedded in the cloud-init file and exit')
    args = parser.parse_args(argv)
    violations, document = check(args.root)
    if args.print_json or args.print_script:
        if document is None:
            print('cloud-init document does not parse', file=sys.stderr)
            return 1
        if args.print_json:
            print(json.dumps(document, indent=2, sort_keys=True))
        else:
            sys.stdout.write(_files_by_path(document).get(HOST_SCRIPT, {}).get('content', ''))
        return 0
    for violation in violations:
        print(f'{violation.file}:{violation.line}: {violation.rule}: {violation.message}')
    status = 'FAIL' if violations else 'OK'
    print(f'{status}: {len(violations)} Azure host setup violations', file=sys.stderr)
    return 1 if violations else 0


if __name__ == '__main__':
    sys.exit(main())
