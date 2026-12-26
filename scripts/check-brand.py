#!/usr/bin/env python3
"""The repository-wide brand check (brand/README.md): the product name and domain appear in the
customer-visible trees only through the brand registry.

Reads brand/brand.json (the names: the product name, the short name, the wordmark and the contract
sources' spelling, and both domains), brand/check-scope.json (the roots it scans, the generated
outputs and the skipped paths, each with its reason) and brand/frozen-identifiers.json (the wire
contracts and internal identifiers that keep their spelling, accepted by exact token or internal
pattern). The matcher is docs-site's D-DD29 matcher (scripts/brand_registry.py): every spelling of a
name in any letter case, split by separators, entities, invisible characters, markup or a line break,
and the joined forms inside identifiers.

Fails on:
  brand              a name or domain in a root file outside the generated outputs and skipped paths
  scope              a generated output or skipped file that does not exist, or a skipped path outside the roots
  asserted-value     a brand value outside the scanned roots that must equal the registry and does not:
                     the backend email product-name and from-name defaults (application.yml), the
                     from-name default of deploy/compose.email.yml and of deploy/.env.prod.example,
                     the docs site's launch flag (docs-site/src/launch.ts, indexing.docs) and the
                     sending subdomain of deploy/bin/deploy.sh's check_notify_sender (senders.subdomain)
  frozen-identifier  an identifier whose definedIn file no longer contains its value as a whole token
                     (the same token rule as the accepted spellings, so a longer identifier that starts
                     with it does not count)

Usage: scripts/check-brand.py. Exit status 1 on any violation. Standard library only.
"""
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import brand_registry  # noqa: E402

ROOT = brand_registry.ROOT
ALWAYS_SKIPPED = frozenset({'node_modules', '.git'})
# (file, pattern with one group, registry value, description); each pattern must match exactly once.
ASSERTED = (
    ('backend/src/main/resources/application.yml', r'^\s+product-name: (.*)$', ('productName',),
     'the email product-name'),
    ('backend/src/main/resources/application.yml', r'^\s+from-name: \$\{HOOKRELAY_EMAIL_FROM_NAME:(.*)\}$',
     ('senders', 'fromName'), 'the email from-name default'),
    ('deploy/compose.email.yml', r'^\s+HOOKRELAY_EMAIL_FROM_NAME: \$\{HOOKRELAY_EMAIL_FROM_NAME:-(.*)\}$',
     ('senders', 'fromName'), 'the email overlay from-name default'),
    ('deploy/.env.prod.example', r'^HOOKRELAY_EMAIL_FROM_NAME=(.*)$', ('senders', 'fromName'),
     'the example from-name'),
    ('docs-site/src/launch.ts', r'^export const launched = (.*);$', ('indexing', 'docs'),
     'the docs launch flag (indexed only once launched)'),
    ('deploy/bin/deploy.sh', r'^\s+\[\[ \$domain =~ \^([a-z0-9-]+)\\\.\$label\(', ('senders', 'subdomain'),
     'the production sending subdomain'),
    ('deploy/bin/deploy.sh', r'^\s+\[\[ \$domain =~ .* && ! \$domain =~ \^([a-z0-9-]+)\\\.\(beta\|staging\)\\\.',
     ('senders', 'subdomain'), 'the subdomain the production rule refuses under beta and staging'),
    ('deploy/bin/deploy.sh', r'^\s+\[\[ \$domain =~ \^([a-z0-9-]+)\\\.\$environment\\\.', ('senders', 'subdomain'),
     'the beta and staging sending subdomain'),
)


def files_under(root, relative):
    """Every file below root/relative (a directory ending in / or a file), as sorted relative paths."""
    base = root / relative
    if base.is_file():
        return [relative]
    found = []
    for path in sorted(base.rglob('*')):
        parts = path.relative_to(root).parts
        if path.is_file() and not ALWAYS_SKIPPED.intersection(parts):
            found.append('/'.join(parts))
    return found


def skipped(relative, entries):
    return any(relative == entry or (entry.endswith('/') and relative.startswith(entry)) for entry in entries)


def scan(root, scope, brand, frozen):
    """(violations, notes) of the root files."""
    patterns = brand_registry.brand_patterns(brand_registry.brand_names(brand))
    spellings = brand_registry.allowed_spellings(frozen)
    allowed = brand_registry.allowed_patterns(frozen)
    excluded = list(scope['generated']) + [entry['path'] for entry in scope['skip']]
    violations, notes, binary = [], [], 0
    for root_entry in scope['roots']:
        if not (root / root_entry).exists():
            notes.append(f'root {root_entry} does not exist (yet): nothing to scan')
            continue
        for relative in files_under(root, root_entry):
            if skipped(relative, excluded):
                continue
            try:
                text = (root / relative).read_bytes().decode('utf-8')
            except UnicodeDecodeError:
                binary += 1
                continue
            for line, match in brand_registry.findings(text, patterns, spellings, allowed):
                violations.append(f'brand: {relative}:{line}: "{match}" outside the brand registry '
                                  '(read the generated brand module, or add a reasoned entry to brand/)')
    if binary:
        notes.append(f'{binary} binary file(s) skipped')
    return violations, notes


def scope_violations(root, scope):
    problems = []
    roots = scope['roots']
    for relative in scope['generated']:
        if not (root / relative).is_file():
            problems.append(f'scope: generated output {relative} does not exist (run scripts/build-brand.py)')
    for entry in scope['skip']:
        relative = entry['path']
        if not relative.endswith('/') and not (root / relative).is_file():
            problems.append(f'scope: skipped file {relative} does not exist; remove the entry')
    for entry in scope['skip']:
        if not any(entry['path'].startswith(root_entry) for root_entry in roots):
            problems.append(f'scope: skipped path {entry["path"]} lies outside every root')
    return problems


def asserted_value_violations(root, brand):
    problems = []
    for relative, pattern, keys, description in ASSERTED:
        expected = brand
        for key in keys:
            expected = expected[key]
        if isinstance(expected, bool):
            expected = 'true' if expected else 'false'
        try:
            text = (root / relative).read_text(encoding='utf-8')
        except OSError as error:
            problems.append(f'asserted-value: {relative}: cannot read: {error}')
            continue
        values = re.findall(pattern, text, re.MULTILINE)
        if len(values) != 1:
            problems.append(f'asserted-value: {relative}: expected exactly one line for {description}, found {len(values)}')
        elif values[0] != expected:
            problems.append(f'asserted-value: {relative}: {description} is "{values[0]}", the registry says "{expected}"'
                            f' (brand/brand.json {".".join(keys)})')
    return problems


def defined_in_violations(root, frozen):
    problems = []
    for entry in frozen['identifiers']:
        path = root / entry['definedIn']
        try:
            text = path.read_text(encoding='utf-8')
        except OSError:
            problems.append(f'frozen-identifier: {entry["id"]}: {entry["definedIn"]} does not exist')
            continue
        if not brand_registry.spelling_pattern(entry['value']).search(text):
            problems.append(f'frozen-identifier: {entry["id"]}: {entry["definedIn"]} no longer contains {entry["value"]!r};'
                            ' update brand/frozen-identifiers.json')
    return problems


def main(argv=None):
    del argv
    try:
        brand = brand_registry.load_brand()
        frozen = brand_registry.load_frozen()
        scope = brand_registry.load_scope()
    except brand_registry.BrandError as error:
        print(f'check-brand: {error}')
        return 1
    violations, notes = scan(ROOT, scope, brand, frozen)
    violations += scope_violations(ROOT, scope) + asserted_value_violations(ROOT, brand) + defined_in_violations(ROOT, frozen)
    for note in notes:
        print(f'check-brand: note: {note}')
    for violation in violations:
        print(violation)
    if violations:
        print(f'check-brand: {len(violations)} violation(s)')
        return 1
    print(f'check-brand: {len(scope["roots"])} root(s) name the brand only through the registry')
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
