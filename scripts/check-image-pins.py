#!/usr/bin/env python3
"""Fail when a container image that HookRelay builds from or deploys is not pinned by digest.

Remediation step R8.2 (audit B.2 "Supply chain and CI", docs/stack-versions.md note 4): a tag is
mutable, so a re-pushed tag or a registry compromise would silently change what is built or run.
A reference counts as pinned when it names a tag and the content digest:
<name>:<tag>@sha256:<64 lowercase hex>. The tag keeps the reference readable and lets Dependabot
propose updates; the digest decides what is pulled.

Rules:
  dockerfile-from   every FROM of every Dockerfile in the repository is pinned. FROM scratch and a
                    FROM that names an earlier build stage are exempt; a FROM built from a build
                    argument cannot be checked and is a violation.
  deploy-image      every image: of deploy/**/*.yml and deploy/**/*.yaml is pinned, or is a
                    required variable without a default (${NAME_IMAGE:?message}) that the operator
                    supplies at deploy time; the deploy procedure validates that value with
                    --reference (docs/release-process.md). A default (${NAME:-fallback}) is a
                    violation, because the fallback would be used unchecked.
  scanner-image     the Trivy image of scripts/scan-containers.sh is pinned.

docker-compose.yml (the local development stack) is exempt; its unpinned references are listed as
notes so they stay visible. Output: "file:line: rule: text"; exit status 1 on any violation.

--reference REF checks one reference instead, for example the HOOKRELAY_IMAGE value of a
deployment: it passes for <name>:<tag>@sha256:<digest> and for <name>@sha256:<digest> (an image
addressed by digest alone, as docs/release-process.md publishes HookRelay's own image).
Standard library only.
"""
import argparse
import re
import sys
from pathlib import Path

DEFAULT_ROOT = Path(__file__).resolve().parent.parent
SKIPPED_DIRECTORIES = frozenset({'.git', '.gradle', 'build', 'node_modules', '__pycache__'})
LOCAL_COMPOSE = 'docker-compose.yml'
SCAN_SCRIPT = 'scripts/scan-containers.sh'

_NAME = r'(?:[a-z0-9.-]+(?::[0-9]+)?/)?[a-z0-9]+(?:(?:[._]|__|-+)[a-z0-9]+)*(?:/[a-z0-9]+(?:(?:[._]|__|-+)[a-z0-9]+)*)*'
_TAG = r'[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}'
_DIGEST = r'sha256:[0-9a-f]{64}'
PINNED = re.compile(rf'^{_NAME}:{_TAG}@{_DIGEST}$')
DIGEST_ONLY = re.compile(rf'^{_NAME}@{_DIGEST}$')
REQUIRED_VARIABLE = re.compile(r'^\$\{[A-Z][A-Z0-9_]*_IMAGE:\?[^}]*\}$')

FROM_LINE = re.compile(r'^FROM\s+(?:--\S+\s+)*(?P<ref>\S+)(?:\s+AS\s+(?P<stage>\S+))?\s*$', re.IGNORECASE)
IMAGE_LINE = re.compile(r'^\s*(?:-\s+)?image:\s*(?P<value>[^#]*?)\s*(?:#.*)?$')
SCANNER_LINE = re.compile(r"""^scanner=(?P<quote>['"]?)(?P<ref>[^'"\s]+)(?P=quote)\s*$""")


def is_pinned(reference):
    return bool(PINNED.match(reference))


def logical_lines(text):
    """Dockerfile instructions with their first line number; continuations are joined and
    comment lines dropped."""
    pending, start = [], None
    for number, line in enumerate(text.splitlines(), 1):
        stripped = line.strip()
        if not pending and (not stripped or stripped.startswith('#')):
            continue
        if pending and stripped.startswith('#'):
            continue
        if start is None:
            start = number
        if stripped.endswith('\\'):
            pending.append(stripped[:-1].strip())
            continue
        pending.append(stripped)
        yield start, ' '.join(part for part in pending if part)
        pending, start = [], None
    if pending:
        yield start, ' '.join(part for part in pending if part)


def check_dockerfile(relative, text):
    findings, stages = [], set()
    for number, instruction in logical_lines(text):
        match = FROM_LINE.match(instruction)
        if not match:
            continue
        reference, stage = match.group('ref'), match.group('stage')
        exempt = reference.lower() == 'scratch' or reference.lower() in stages
        if stage:
            stages.add(stage.lower())
        if exempt or is_pinned(reference):
            continue
        reason = ('a build argument cannot be checked' if '$' in reference
                  else 'not pinned as <name>:<tag>@sha256:<digest>')
        findings.append((relative, number, 'dockerfile-from', f'{reference} ({reason})'))
    return findings


def image_references(text):
    for number, line in enumerate(text.splitlines(), 1):
        match = IMAGE_LINE.match(line)
        if match and match.group('value'):
            yield number, match.group('value').strip('\'"')


def check_deploy_file(relative, text):
    findings = []
    for number, reference in image_references(text):
        if is_pinned(reference) or REQUIRED_VARIABLE.match(reference):
            continue
        findings.append((relative, number, 'deploy-image',
                         f'{reference} (not pinned as <name>:<tag>@sha256:<digest> and not a required '
                         '${NAME_IMAGE:?message} variable)'))
    return findings


def check_scan_script(relative, text):
    for number, line in enumerate(text.splitlines(), 1):
        match = SCANNER_LINE.match(line.strip())
        if match:
            if is_pinned(match.group('ref')):
                return []
            return [(relative, number, 'scanner-image', f'{match.group("ref")} (not pinned by digest)')]
    return [(relative, 0, 'scanner-image', "no scanner='<image>' assignment found")]


def walk(root, predicate):
    for path in sorted(root.rglob('*')):
        relative = path.relative_to(root)
        if SKIPPED_DIRECTORIES.intersection(relative.parts[:-1]) or not path.is_file():
            continue
        if predicate(relative):
            yield relative.as_posix(), path.read_text(encoding='utf-8')


def is_dockerfile(relative):
    name = relative.name
    return name == 'Dockerfile' or name.startswith('Dockerfile.') or name.endswith('.Dockerfile')


def is_deploy_yaml(relative):
    return relative.parts[0] == 'deploy' and relative.suffix in ('.yml', '.yaml')


def scan(root):
    """Returns (violations, notes); each item is (file, line, rule, text)."""
    root = Path(root)
    violations = []
    for relative, text in walk(root, is_dockerfile):
        violations.extend(check_dockerfile(relative, text))
    for relative, text in walk(root, is_deploy_yaml):
        violations.extend(check_deploy_file(relative, text))
    script = root / SCAN_SCRIPT
    if script.is_file():
        violations.extend(check_scan_script(SCAN_SCRIPT, script.read_text(encoding='utf-8')))
    else:
        violations.append((SCAN_SCRIPT, 0, 'scanner-image', 'file missing'))
    notes = []
    local = root / LOCAL_COMPOSE
    if local.is_file():
        notes = [(LOCAL_COMPOSE, number, 'exempt-local', reference)
                 for number, reference in image_references(local.read_text(encoding='utf-8'))
                 if not is_pinned(reference)]
    return violations, notes


def check_reference(reference):
    return bool(PINNED.match(reference) or DIGEST_ONLY.match(reference))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--root', type=Path, default=DEFAULT_ROOT, help='Repository root (default: this repository)')
    parser.add_argument('--reference', help='Check one image reference instead of the repository')
    args = parser.parse_args(argv)
    if args.reference is not None:
        if check_reference(args.reference):
            print(f'pinned: {args.reference}')
            return 0
        print(f'not pinned by digest: {args.reference!r} (expected <name>[:<tag>]@sha256:<64 hex>)')
        return 1
    violations, notes = scan(args.root)
    for file, line, rule, text in notes:
        print(f'note: {file}:{line}: {rule}: {text} (local development stack, not checked)')
    for file, line, rule, text in violations:
        print(f'{file}:{line}: {rule}: {text}')
    if violations:
        print(f'{len(violations)} image reference(s) not pinned by digest; see docs/release-process.md.')
        return 1
    print('Every Dockerfile FROM, deploy image and the scanner image is pinned by digest.')
    return 0


if __name__ == '__main__':
    sys.exit(main())
