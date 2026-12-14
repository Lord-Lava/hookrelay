#!/usr/bin/env python3
"""Fail when application or deployment configuration carries test-only flags or unsafe values.

Remediation step R8.1 (audit M-03, ruling X-08; docs/configuration.md "Configuration hygiene").
The prod profile's ProductionConfigurationGuard refuses unsafe values when the application
starts; this check refuses them earlier, in the files that would ship them.

Scope: backend/src/main/resources/application*.yml except application-local.yml (laptops only),
and deploy/**/*.yml, deploy/**/*.yaml and deploy/**/.env* (deployment artefacts). The root
docker-compose.yml is the local stack and is not scanned.

Rules. Keys are compared in Spring Boot's relaxed form (case, dots, dashes and underscores
ignored), so a YAML key, a Compose environment entry (KEY: value or - KEY=value), a command-line
argument (--key=value) and an environment file line (KEY=value) are all recognised. A
${NAME:default} placeholder is judged by its default.
  test-flag           *.scheduling-enabled is false (a test-only switch of the outbox publisher
                      and of the email dispatch loop)
  local-profile       spring.profiles.active (or include, default) contains local
  health-details      *.show-details is always, in application-prod.yml and under deploy/ only:
                      the base configuration may show details on the private port (ruling X-17)
  error-stacktrace    server.error.include-stacktrace is always or on_param
  actuator-exposure   management.endpoints.web.exposure.include is * or lists env, heapdump,
                      threaddump, shutdown, configprops, beans or mappings
  tomcat-dehardening  *.encoded-solidus-handling is decode or passthrough, *.allow-backslash or
                      *.allow-trace is true (ruling X-08)
  undocumented-key    a hookrelay.* key of application.yml that docs/configuration.md does not
                      name in backticks

Output: ``file:line: rule: text``; exit status 1 when anything is found. Standard library only.
"""
import argparse
import re
import sys
from pathlib import Path

DEFAULT_ROOT = Path(__file__).resolve().parent.parent
RESOURCES = 'backend/src/main/resources'
BASE_CONFIG = RESOURCES + '/application.yml'
PROD_CONFIG = RESOURCES + '/application-prod.yml'
LOCAL_CONFIG = RESOURCES + '/application-local.yml'
CONFIG_DOC = 'docs/configuration.md'
SCOPE_GLOBS = (
    RESOURCES + '/application*.yml',
    'deploy/**/*.yml',
    'deploy/**/*.yaml',
    'deploy/**/.env*',
)
EXCLUDED = frozenset({LOCAL_CONFIG, 'docker-compose.yml'})

FORBIDDEN_EXPOSURE = frozenset(
    {'*', 'env', 'heapdump', 'threaddump', 'shutdown', 'configprops', 'beans', 'mappings'})

MAPPING = re.compile(r'^(\s*)(-\s+)?("[^"]*"|\'[^\']*\'|[^\s:#\'"-][^:#]*?|-[^\s:#][^:#]*?)\s*:(?:\s+(.*))?$')
LIST_ITEM = re.compile(r'^(\s*)-\s+(.*)$')
ASSIGNMENT = re.compile(r'(?:^|[\s"\'\[,])-{0,2}([A-Za-z_][A-Za-z0-9_.\-\[\]]*)=([^\s"\'\]]*)')
PLACEHOLDER = re.compile(r'^\$\{[^:}]*:([^}]*)\}$')
BLOCK_SCALAR = re.compile(r'^[|>][-+0-9]*$')
INLINE_COMMENT = re.compile(r'\s+#.*$')


def canonical(name):
    """Spring Boot's relaxed form, reduced to lowercase letters, digits and '*'."""
    return re.sub(r'[^a-z0-9*]', '', name.lower())


def clean_value(raw):
    """The scalar value without comment, quotes or placeholder syntax, in lowercase."""
    value = INLINE_COMMENT.sub('', raw or '').strip()
    if len(value) >= 2 and value[0] == value[-1] and value[0] in '"\'':
        value = value[1:-1].strip()
    placeholder = PLACEHOLDER.match(value)
    if placeholder:
        value = placeholder.group(1).strip()
    return value.lower()


def tokens(value):
    """List elements of a comma-separated, flow-sequence or single value."""
    return [token for token in re.split(r'[\s,\[\]]+', value.replace('"', '').replace("'", '')) if token]


def in_deploy(relative):
    return relative.startswith('deploy/')


RULES = (
    ('test-flag', ('schedulingenabled',), lambda value: value == 'false', lambda path: True),
    ('local-profile', ('springprofilesactive', 'springprofilesinclude', 'springprofilesdefault'),
     lambda value: 'local' in tokens(value), lambda path: True),
    ('health-details', ('showdetails',), lambda value: value == 'always',
     lambda path: path == PROD_CONFIG or in_deploy(path)),
    ('error-stacktrace', ('servererrorincludestacktrace',),
     lambda value: value in ('always', 'on_param', 'on-param'), lambda path: True),
    ('actuator-exposure', ('managementendpointswebexposureinclude',),
     lambda value: any(canonical(token) in FORBIDDEN_EXPOSURE for token in tokens(value)),
     lambda path: True),
    ('tomcat-dehardening', ('encodedsolidushandling',),
     lambda value: value in ('decode', 'passthrough'), lambda path: True),
    ('tomcat-dehardening', ('allowbackslash', 'allowtrace'), lambda value: value == 'true',
     lambda path: True),
)


def entries(text):
    """Yield (line number, dotted key path, raw value) for every key/value of a YAML-like file.

    A deliberately small reader for block-style YAML: it tracks the key path by indentation,
    treats '- item' lines as values of the enclosing key, skips comments and block-scalar
    content, and also yields every KEY=value assignment on a line (Compose environment lists,
    command-line arguments and environment files).
    """
    stack = []
    block_indent = None
    for number, line in enumerate(text.splitlines(), 1):
        stripped = line.strip()
        indent = len(line) - len(line.lstrip(' '))
        if block_indent is not None:
            if not stripped or indent > block_indent:
                continue
            block_indent = None
        if not stripped or stripped.startswith('#'):
            continue
        if stripped == '---':
            stack = []
            continue
        for key, value in ASSIGNMENT.findall(INLINE_COMMENT.sub('', line)):
            yield number, key, value
        mapping = MAPPING.match(line)
        if mapping:
            key_indent = len(mapping.group(1)) + len(mapping.group(2) or '')
            key = mapping.group(3).strip().strip('"\'')
            value = mapping.group(4) or ''
            while stack and stack[-1][0] >= key_indent:
                stack.pop()
            stack.append((key_indent, key))
            if BLOCK_SCALAR.match(INLINE_COMMENT.sub('', value).strip()):
                block_indent = key_indent
            elif value.strip():
                yield number, '.'.join(name for _, name in stack), value
            continue
        item = LIST_ITEM.match(line)
        if item:
            parents = [name for level, name in stack if level < len(item.group(1)) + 1]
            yield number, '.'.join(parents + ['[]']), item.group(2)


def violations(relative, text):
    """Rule findings of one scanned file: (line, rule, text)."""
    found = []
    for number, key, raw in entries(text):
        path = canonical(key.replace('[]', ''))
        value = clean_value(raw)
        for rule, suffixes, is_unsafe, applies in RULES:
            if applies(relative) and path.endswith(suffixes) and is_unsafe(value):
                found.append((number, rule, f'{key} = {raw.strip()}'))
    return sorted(set(found))


def hookrelay_keys(text):
    """Leaf hookrelay.* keys of application.yml with their line numbers."""
    keys = {}
    for number, key, _ in entries(text):
        if key.startswith('hookrelay.') and '[]' not in key and '=' not in key and ' ' not in key:
            keys.setdefault(key, number)
    return keys


def undocumented(root):
    base = root / BASE_CONFIG
    if not base.is_file():
        return []
    keys = hookrelay_keys(base.read_text(encoding='utf-8'))
    doc = root / CONFIG_DOC
    documented = doc.read_text(encoding='utf-8') if doc.is_file() else ''
    return [(BASE_CONFIG, number, 'undocumented-key', f'{key} is not named in {CONFIG_DOC}')
            for key, number in sorted(keys.items(), key=lambda item: item[1])
            if f'`{key}`' not in documented]


def scope(root):
    files = set()
    for pattern in SCOPE_GLOBS:
        for path in root.glob(pattern):
            relative = path.relative_to(root).as_posix()
            if path.is_file() and relative not in EXCLUDED:
                files.add(relative)
    return sorted(files)


def scan(root):
    """Return (files scanned, findings as (file, line, rule, text))."""
    files = scope(root)
    findings = []
    for relative in files:
        text = (root / relative).read_text(encoding='utf-8')
        findings.extend((relative, line, rule, detail) for line, rule, detail in violations(relative, text))
    findings.extend(undocumented(root))
    return files, sorted(findings)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--root', type=Path, default=DEFAULT_ROOT, help='repository root')
    arguments = parser.parse_args(argv)
    files, findings = scan(arguments.root.resolve())
    for relative, line, rule, detail in findings:
        print(f'{relative}:{line}: {rule}: {detail}')
    if findings:
        print(f'check-config-hygiene: {len(findings)} finding(s) in {len(files)} file(s)', file=sys.stderr)
        return 1
    print(f'check-config-hygiene: OK ({len(files)} file(s) scanned)')
    return 0


if __name__ == '__main__':
    sys.exit(main())
