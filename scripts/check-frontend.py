#!/usr/bin/env python3
"""Fail when the dashboard's npm manifest, lock file, settings or sources break the supply-chain rules.

Step F.1 of docs/FRONTEND_PLAN.md (H.2, ADR-038; AGENTS.md sections 4 and 15). Rules:

   1 exact-version     every dependency of frontend/package.json is an exact stable x.y.z version
                       (no range, tag, prerelease, alias, git or tarball specification)
   2 lockfile-version  frontend/package-lock.json has lockfileVersion 3
   3 registry          every packages.<path>.resolved starts with https://registry.npmjs.org/
   4 integrity         every package has one sha512- integrity
   5 install-script    a package declares hasInstallScript only when INSTALL_SCRIPT_ALLOWLIST lists it
   6 forbidden-source  frontend/src/ contains NEXT_PUBLIC_, dangerouslySetInnerHTML or X-Api-Key (the
                       header name in any letter case; the dashboard never uses a project API key, D-F11;
                       exempt: comment lines of the generated types, and once the one line of the API
                       key panel's sentence that names the header, maintainer decision 2026-12-09)
   7 node-pin          frontend/.nvmrc equals the exact engines.node of package.json
   8 peer-workaround   frontend/.npmrc sets legacy-peer-deps or force (any value), or package.json has
                       an overrides key (D-F04: none without an admission record)
   9 audit-exception   an entry of frontend/audit-exceptions.json is malformed or expired: all eight
                       fields required, a GHSA ID, an exact version, valid dates, reviewBy not after
                       expires, and expires from today to at most 90 days ahead (AGENTS.md 4.5)
  10 licence           a package's license field is missing or fails the allowlist: SPDX expressions
                       are evaluated exactly (parentheses, AND, OR; WITH and anything unparsable
                       fail), with separate runtime and development allowlists
  11 notices           with frontend/node_modules installed: frontend/scripts/third-party-notices.mjs
                       (which writes the image's THIRD-PARTY-NOTICES.txt) reports a problem, such as
                       a shipped package without a licence file, or its --manifest leaves a runtime
                       lock entry out, lists one twice, lists a package without licence text, calls a
                       package "not shipped" that next.config.ts does not exclude, calls a required
                       or installed one "not installed", or omits the Inter font; without
                       node_modules the rule is reported as not checked, and --require-installed
                       (CI) makes that a violation

The root entry packages[""] is the project itself (no resolved, integrity or licence of a published
package) and is exempt from rules 3, 4, 10 and 11. --summary writes
frontend/build/reports/frontend-licences.json (count per licence expression and the non-MIT
packages, runtime and development separately) as pull-request evidence. Run from any directory;
standard library only (Python 3.11+); exit status 1 on any violation.
"""
import argparse
import datetime
import json
import re
import subprocess
import sys
from collections import Counter
from dataclasses import dataclass
from pathlib import Path

DEFAULT_ROOT = Path(__file__).resolve().parent.parent
FRONTEND = 'frontend'
REGISTRY = 'https://registry.npmjs.org/'
DEPENDENCY_SECTIONS = ('dependencies', 'devDependencies', 'optionalDependencies', 'peerDependencies')
EXACT_VERSION = re.compile(r'(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)')
SHA512 = re.compile(r'sha512-[A-Za-z0-9+/]{86}==')
GHSA_ID = re.compile(r'GHSA(?:-[23456789cfghjmpqrvwx]{4}){3}')
EXCEPTION_FIELDS = ('advisory', 'package', 'version', 'reason', 'compensatingControls', 'owner',
                    'reviewBy', 'expires')
MAXIMUM_EXCEPTION_DAYS = 90

# Packages allowed to declare an install script. They never run (ignore-scripts in .npmrc, CI and
# the image); an entry documents that the package was reviewed and works without its script.
# package path -> reason. Initially empty.
INSTALL_SCRIPT_ALLOWLIST: dict[str, str] = {}

# Rule 6. Each pattern with the reason it is banned.
FORBIDDEN_SOURCE = (
    ('NEXT_PUBLIC_', re.compile(r'NEXT_PUBLIC_'),
     'Next.js inlines NEXT_PUBLIC_ variables into the browser bundle'),
    ('dangerouslySetInnerHTML', re.compile(r'dangerouslySetInnerHTML'),
     'backend data is rendered as text only (D-F09)'),
    ('X-Api-Key', re.compile(r'x-api-key', re.IGNORECASE),
     'the dashboard never holds or sends a project API key (D-F11)'),
)
# openapi-typescript copies the descriptions of docs/openapi.yaml, which name the machine API's
# X-Api-Key header, into JSDoc comments. Only comment lines of this generated, type-only file are
# exempt, and only from the X-Api-Key pattern; CI regenerates it and fails on any difference, so no
# hand-written code can be added to it.
GENERATED_TYPES = 'src/server/backend/types.gen.ts'
COMMENT_LINE = re.compile(r'^\s*(?:/\*\*?|\*)')
# The API key panel tells the user that their services send the new key in the machine API's
# X-Api-Key header (docs/design/dashboard.md E.12; maintainer decision 2026-12-09, a narrow
# exemption). Exempt is exactly this line, once, in this file: the same line a second time, any
# other line of the file and every other file under src/ still fail.
API_KEY_COPY_FILE = 'src/components/CreateApiKeyForm/copy.ts'
API_KEY_COPY_LINE = "export const API_KEY_HEADER_SENTENCE = 'Send it in the X-Api-Key header of the machine API.';"

# Rule 10. Licence -> reason. Runtime entries are neither dev nor devOptional.
RUNTIME_LICENCES = {
    'MIT': 'permissive',
    'ISC': 'permissive',
    'Apache-2.0': 'permissive; NOTICE files travel with the package',
    'BSD-2-Clause': 'permissive',
    'BSD-3-Clause': 'permissive',
    '0BSD': 'permissive (tslib)',
    'BlueOak-1.0.0': 'permissive (minimatch and glob helpers)',
    'CC-BY-4.0': 'caniuse-lite browser data used at build time; attribution by the package notice',
}
DEVELOPMENT_ONLY_LICENCES = {
    'MPL-2.0': '@axe-core/playwright and axe-core: test tools, never shipped (Q-F09 approved 2026-12-07)',
    'CC0-1.0': 'data packages such as language-subtag-registry (lint only)',
    'Python-2.0': 'argparse, the CLI parser of the YAML loader in ESLint (lint only)',
}
# LGPL-3.0-or-later only for optional @img/sharp-* entries: the libvips binaries of sharp, an
# optional dependency of next that the dashboard never uses (images.unoptimized) and that
# next.config.ts excludes from .next/standalone (F.3 H.1 asserts their absence). npm records every
# platform's entry in the lock file. Flagged for the maintainer's licence review (Q-A04, Q-F09).
OPTIONAL_IMAGE_LICENCES = {
    'LGPL-3.0-or-later': 'optional libvips binaries of sharp, never shipped',
}
OPTIONAL_IMAGE_PACKAGE = re.compile(r'@img/sharp-[a-z0-9-]+')
# (licence, exception) pairs allowed with WITH. Initially empty: every WITH expression fails.
LICENCE_EXCEPTIONS: dict[tuple[str, str], str] = {}

# Rule 11. The generator of the image's notices file (frontend/Dockerfile) and the lock paths that
# frontend/next.config.ts keeps out of .next/standalone (outputFileTracingExcludes), which may be
# listed as "not shipped" instead of carrying licence text.
NOTICES_GENERATOR = 'scripts/third-party-notices.mjs'
NOT_SHIPPED_PATH = re.compile(r'node_modules/(?:sharp|@img/[^/]+|@next/safe-image-optimization(?:-[^/]+)?)(?:/.*)?')
NOTICES_FONTS = ('Inter',)


@dataclass(frozen=True)
class Violation:
    rule: int
    path: str
    message: str

    def __str__(self):
        return f'{self.path}: rule {self.rule}: {self.message}'


class LicenceExpressionError(ValueError):
    """An SPDX expression that cannot be parsed."""


def tokenize(expression):
    tokens = re.findall(r'\(|\)|[^\s()]+', expression)
    if not tokens or ''.join(tokens) != re.sub(r'\s+', '', expression):
        raise LicenceExpressionError(f'cannot parse "{expression}"')
    return tokens


def licence_allowed(expression, allowed):
    """Evaluates an SPDX licence expression: OR passes when any operand passes, AND only when all pass.

    `allowed` is a predicate on one licence identifier. AND binds tighter than OR; WITH passes only
    for a listed (licence, exception) pair. Raises LicenceExpressionError when the text is not a
    complete expression (operators are upper case, as SPDX writes them).
    """
    tokens = tokenize(expression)
    position = 0

    def peek():
        return tokens[position] if position < len(tokens) else None

    def take():
        nonlocal position
        token = peek()
        if token is None:
            raise LicenceExpressionError(f'"{expression}" ends early')
        position += 1
        return token

    def operand():
        token = take()
        if token == '(':
            value = disjunction()
            if take() != ')':
                raise LicenceExpressionError(f'unbalanced parenthesis in "{expression}"')
            return value
        if token in {')', 'AND', 'OR', 'WITH'} or not re.fullmatch(r'[A-Za-z0-9.+-]+', token):
            raise LicenceExpressionError(f'unexpected "{token}" in "{expression}"')
        if peek() == 'WITH':
            take()
            exception = take()
            return (token.removesuffix('+'), exception) in LICENCE_EXCEPTIONS
        return allowed(token)

    def conjunction():
        value = operand()
        while peek() == 'AND':
            take()
            value = operand() and value
        return value

    def disjunction():
        value = conjunction()
        while peek() == 'OR':
            take()
            value = conjunction() or value
        return value

    result = disjunction()
    if peek() is not None:
        raise LicenceExpressionError(f'unexpected "{peek()}" in "{expression}"')
    return result


def package_name(lock_path, entry):
    return entry.get('name') or lock_path.rsplit('node_modules/', 1)[-1]


def is_development(entry):
    return bool(entry.get('dev') or entry.get('devOptional'))


def licence_problem(lock_path, entry):
    """Returns why a lock entry's licence is not allowed, or None."""
    licence = entry.get('license')
    if not isinstance(licence, str) or not licence.strip():
        return 'has no license field'
    development = is_development(entry)
    optional_image = (entry.get('optional') is True and not development
                      and OPTIONAL_IMAGE_PACKAGE.fullmatch(package_name(lock_path, entry)) is not None)

    def allowed(identifier):
        return (identifier in RUNTIME_LICENCES
                or (development and identifier in DEVELOPMENT_ONLY_LICENCES)
                or (optional_image and identifier in OPTIONAL_IMAGE_LICENCES))

    try:
        passes = licence_allowed(licence, allowed)
    except LicenceExpressionError as error:
        return f'licence expression is not valid SPDX: {error}'
    if passes:
        return None
    scope = 'development' if development else 'runtime'
    return f'licence "{licence}" is not on the reviewed {scope} allowlist'


def read_json(root, relative, violations, rule):
    path = root / relative
    try:
        return json.loads(path.read_text(encoding='utf-8'))
    except FileNotFoundError:
        violations.append(Violation(rule, relative, 'file is missing'))
    except json.JSONDecodeError as error:
        violations.append(Violation(rule, relative, f'not valid JSON: {error}'))
    return None


def parse_date(value):
    if not isinstance(value, str) or not re.fullmatch(r'\d{4}-\d{2}-\d{2}', value):
        return None
    try:
        return datetime.date.fromisoformat(value)
    except ValueError:
        return None


def check_manifest(package, violations):
    relative = f'{FRONTEND}/package.json'
    for section in DEPENDENCY_SECTIONS:
        for name, specification in (package.get(section) or {}).items():
            if not isinstance(specification, str) or not EXACT_VERSION.fullmatch(specification):
                violations.append(Violation(1, relative, f'{section}.{name} "{specification}" is not an '
                                                         'exact stable x.y.z version'))
    if 'overrides' in package:
        violations.append(Violation(8, relative, 'has an "overrides" key (forbidden without an '
                                                 'admission record, D-F04)'))


def check_lock(lock, violations):
    relative = f'{FRONTEND}/package-lock.json'
    if lock.get('lockfileVersion') != 3:
        violations.append(Violation(2, relative, f'lockfileVersion is {lock.get("lockfileVersion")}, '
                                                 'expected 3'))
    for lock_path, entry in sorted((lock.get('packages') or {}).items()):
        if lock_path == '':
            continue
        label = f'{relative}: {lock_path}'
        resolved = entry.get('resolved')
        if not isinstance(resolved, str) or not resolved.startswith(REGISTRY):
            violations.append(Violation(3, label, f'resolved "{resolved}" is not on {REGISTRY}'))
        if not isinstance(entry.get('integrity'), str) or not SHA512.fullmatch(entry['integrity']):
            violations.append(Violation(4, label, 'has no single sha512- integrity'))
        if entry.get('hasInstallScript') and lock_path not in INSTALL_SCRIPT_ALLOWLIST:
            violations.append(Violation(5, label, 'declares an install script that is not on the '
                                                  'reviewed allowlist'))
        problem = licence_problem(lock_path, entry)
        if problem:
            violations.append(Violation(10, label, problem))


def check_sources(frontend, violations):
    source = frontend / 'src'
    paths = sorted(p for p in source.rglob('*') if p.is_file()) if source.is_dir() else []
    for path in paths:
        relative = path.relative_to(frontend).as_posix()
        text = path.read_text(encoding='utf-8', errors='replace')
        copy_line_seen = False
        for number, line in enumerate(text.splitlines(), start=1):
            for name, pattern, reason in FORBIDDEN_SOURCE:
                if not pattern.search(line):
                    continue
                if name == 'X-Api-Key' and relative == GENERATED_TYPES and COMMENT_LINE.match(line):
                    continue
                if name == 'X-Api-Key' and relative == API_KEY_COPY_FILE and line == API_KEY_COPY_LINE \
                        and not copy_line_seen:
                    copy_line_seen = True
                    continue
                violations.append(Violation(6, f'{FRONTEND}/{relative}:{number}', f'{name}: {reason}'))


def check_settings(frontend, package, violations):
    node = (package.get('engines') or {}).get('node')
    nvmrc_path = frontend / '.nvmrc'
    nvmrc = nvmrc_path.read_text(encoding='utf-8').strip() if nvmrc_path.is_file() else None
    if not isinstance(node, str) or not EXACT_VERSION.fullmatch(node) or nvmrc != node:
        violations.append(Violation(7, f'{FRONTEND}/.nvmrc', f'.nvmrc "{nvmrc}" differs from the exact '
                                                             f'engines.node "{node}"'))
    npmrc_path = frontend / '.npmrc'
    lines = npmrc_path.read_text(encoding='utf-8').splitlines() if npmrc_path.is_file() else []
    for number, line in enumerate(lines, start=1):
        key = line.split('=', 1)[0].strip().lower()
        if not line.strip().startswith(('#', ';')) and key in {'legacy-peer-deps', 'force'}:
            violations.append(Violation(8, f'{FRONTEND}/.npmrc:{number}', f'sets {key} (forbidden, D-F04)'))


def check_exceptions(root, today, violations):
    relative = f'{FRONTEND}/audit-exceptions.json'
    entries = read_json(root, relative, violations, 9)
    if entries is None:
        return
    if not isinstance(entries, list):
        violations.append(Violation(9, relative, 'must be a JSON array'))
        return
    for index, entry in enumerate(entries):
        label = f'{relative}: entry {index}'
        if not isinstance(entry, dict):
            violations.append(Violation(9, label, 'is not an object'))
            continue
        problems = [f'{field} is missing or empty' for field in EXCEPTION_FIELDS
                    if not isinstance(entry.get(field), str) or not entry[field].strip()]
        problems += [f'unknown field {field}' for field in entry if field not in EXCEPTION_FIELDS]
        if not problems:
            expires, review_by = parse_date(entry['expires']), parse_date(entry['reviewBy'])
            if not GHSA_ID.fullmatch(entry['advisory']):
                problems.append(f'advisory {entry["advisory"]} is not a GHSA ID')
            if not EXACT_VERSION.fullmatch(entry['version']):
                problems.append(f'version {entry["version"]} is not an exact version')
            if expires is None or review_by is None:
                problems.append('expires and reviewBy must be valid YYYY-MM-DD dates')
            else:
                if expires < today:
                    problems.append(f'expired on {entry["expires"]}')
                if expires > today + datetime.timedelta(days=MAXIMUM_EXCEPTION_DAYS):
                    problems.append(f'expires {entry["expires"]} is more than {MAXIMUM_EXCEPTION_DAYS} '
                                    'days ahead')
                if review_by > expires:
                    problems.append('reviewBy is after expires')
        violations.extend(Violation(9, label, problem) for problem in problems)


def run_notices_generator(frontend):
    """(manifest, None) of `node scripts/third-party-notices.mjs --manifest` in frontend, or (None, why)."""
    try:
        result = subprocess.run(['node', NOTICES_GENERATOR, '--manifest'], cwd=frontend, capture_output=True,
                                text=True, timeout=120, check=False)
    except FileNotFoundError:
        return None, 'node is not installed'
    except subprocess.TimeoutExpired:
        return None, 'the generator did not finish within 120 s'
    try:
        manifest = json.loads(result.stdout)
    except ValueError:
        return None, f'the generator printed no manifest (exit status {result.returncode})'
    if not isinstance(manifest, dict):
        return None, 'the generator printed no manifest object'
    return manifest, None


def check_notices(lock, manifest, frontend, violations):
    """Rule 11: the generator's classification covers every runtime lock entry exactly once."""
    label = f'{FRONTEND}/{NOTICES_GENERATOR}'
    for problem in manifest.get('problems') or []:
        violations.append(Violation(11, label, f'the generator reports: {problem}'))
    packages = lock.get('packages') or {}
    runtime = {path for path, entry in packages.items() if path and not is_development(entry)}
    listed = Counter()
    for group in ('included', 'notShipped', 'notInstalled'):
        for item in manifest.get(group) or []:
            path = item.get('path') if isinstance(item, dict) else None
            listed[path] += 1
            if path not in runtime:
                violations.append(Violation(11, label, f'{group} lists {path}, which is not a runtime lock entry'))
            elif group == 'included' and not item.get('licenceFiles'):
                violations.append(Violation(11, label, f'{path} is included without licence text'))
            elif group == 'notShipped' and not NOT_SHIPPED_PATH.fullmatch(path):
                violations.append(Violation(11, label, f'{path} is listed as not shipped, but next.config.ts '
                                                       'does not exclude it from .next/standalone'))
            elif group == 'notInstalled' and (packages[path].get('optional') is not True
                                              or (frontend / path / 'package.json').exists()):
                violations.append(Violation(11, label, f'{path} is listed as not installed, but it is required '
                                                       'or installed'))
    for path in sorted(runtime - set(listed)):
        violations.append(Violation(11, label, f'runtime lock entry {path} is missing from the notices'))
    for path, count in sorted((path, count) for path, count in listed.items() if count > 1):
        violations.append(Violation(11, label, f'{path} is listed {count} times'))
    fonts = {font.get('name') for font in manifest.get('fonts') or [] if isinstance(font, dict)}
    for font in NOTICES_FONTS:
        if font not in fonts:
            violations.append(Violation(11, label, f'the {font} font and its licence are missing from the notices'))


def check(root, today=None, require_installed=False, notices_runner=run_notices_generator):
    """Returns the list of violations for the repository at root."""
    root = Path(root)
    today = today or datetime.date.today()
    frontend = root / FRONTEND
    violations = []
    package = read_json(root, f'{FRONTEND}/package.json', violations, 1)
    lock = read_json(root, f'{FRONTEND}/package-lock.json', violations, 2)
    if isinstance(package, dict):
        check_manifest(package, violations)
        check_settings(frontend, package, violations)
    if isinstance(lock, dict):
        check_lock(lock, violations)
        if notices_checkable(root):
            manifest, error = notices_runner(frontend)
            if error is not None:
                violations.append(Violation(11, f'{FRONTEND}/{NOTICES_GENERATOR}', error))
            else:
                check_notices(lock, manifest, frontend, violations)
        elif require_installed:
            violations.append(Violation(11, f'{FRONTEND}/node_modules', 'is missing: run npm ci first (the '
                                                                        'notices need the installed packages)'))
    check_sources(frontend, violations)
    check_exceptions(root, today, violations)
    return violations


def notices_checkable(root):
    """Rule 11 runs only on an installed tree: the generator reads the packages' licence files."""
    return (Path(root) / FRONTEND / 'node_modules').is_dir()


def licence_summary(lock):
    """The --summary report: count per licence expression and the non-MIT packages, per scope."""
    scopes = {'runtime': [], 'development': []}
    for lock_path, entry in sorted((lock.get('packages') or {}).items()):
        if lock_path:
            scopes['development' if is_development(entry) else 'runtime'].append((lock_path, entry))
    report = {'source': f'{FRONTEND}/package-lock.json',
              'packages': sum(len(entries) for entries in scopes.values())}
    for scope, entries in scopes.items():
        report[scope] = {
            'counts': dict(Counter(str(entry.get('license')) for _, entry in entries).most_common()),
            'nonMit': sorted(({'name': package_name(path, entry), 'version': entry.get('version'),
                               'license': entry.get('license'), 'optional': bool(entry.get('optional'))}
                              for path, entry in entries if entry.get('license') != 'MIT'),
                             key=lambda item: (item['name'], str(item['version']))),
        }
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--root', type=Path, default=DEFAULT_ROOT,
                        help='repository root (default: the parent of scripts/)')
    parser.add_argument('--summary', action='store_true',
                        help='write frontend/build/reports/frontend-licences.json')
    parser.add_argument('--today', type=datetime.date.fromisoformat,
                        help='date for the audit-exception expiry rules (default: today, UTC)')
    parser.add_argument('--require-installed', action='store_true',
                        help='fail rule 11 when frontend/node_modules is missing (CI, after npm ci)')
    args = parser.parse_args(argv)
    today = args.today or datetime.datetime.now(datetime.timezone.utc).date()
    violations = check(args.root, today, require_installed=args.require_installed)
    if not args.require_installed and not notices_checkable(args.root):
        print('NOT CHECKED rule 11 (notices): frontend/node_modules is missing; run npm ci first', file=sys.stderr)
    for violation in violations:
        print(f'FAIL {violation}')
    if args.summary:
        lock_path = args.root / FRONTEND / 'package-lock.json'
        if lock_path.is_file():
            report = licence_summary(json.loads(lock_path.read_text(encoding='utf-8')))
            output = args.root / FRONTEND / 'build' / 'reports' / 'frontend-licences.json'
            output.parent.mkdir(parents=True, exist_ok=True)
            output.write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
            print(f'Licence summary: {output.relative_to(args.root).as_posix()} '
                  f'({report["packages"]} lock entries)')
    print(f'{"FAIL" if violations else "OK"}: {len(violations)} frontend supply-chain violations',
          file=sys.stderr)
    return 1 if violations else 0


if __name__ == '__main__':
    sys.exit(main())
