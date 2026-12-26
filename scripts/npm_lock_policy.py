"""The npm supply-chain rules shared by the repository's npm projects (ADR-038; AGENTS.md sections 4 and 15).

Used by scripts/check-frontend.py (the dashboard, step F.1 of docs/FRONTEND_PLAN.md) and
scripts/check-docs-site.py (the developer documentation site, step DD.1 of
docs/DEVELOPER_DOCS_PLAN.md), the second use case that AGENTS.md section 6 asks for before a shared
abstraction. Each project keeps its own rules (forbidden sources, notices) and its own allowlists;
the rule numbers are the same in both:

   1 exact-version     every dependency of package.json is an exact stable x.y.z version (no range,
                       tag, prerelease, alias, git or tarball specification)
   2 lockfile-version  package-lock.json has lockfileVersion 3
   3 registry          every packages.<path>.resolved starts with https://registry.npmjs.org/
   4 integrity         every package has one sha512- integrity
   5 install-script    a package declares hasInstallScript only when the project's allowlist lists it
   7 node-pin          .nvmrc equals the exact engines.node of package.json
   8 peer-workaround   .npmrc sets legacy-peer-deps or force (any value), or package.json has an
                       overrides key
   9 audit-exception   an entry of audit-exceptions.json is malformed or expired: all eight fields
                       required, a GHSA ID, an exact version, valid dates, reviewBy not after expires,
                       and expires from today to at most 90 days ahead (AGENTS.md 4.5)
  10 licence           a package's license field is missing or fails the project's allowlist: SPDX
                       expressions are evaluated exactly (parentheses, AND, OR; WITH and anything
                       unparsable fail), with separate runtime and development allowlists and
                       package-specific licences for listed optional or build-only packages

The root entry packages[""] is the project itself and is exempt from rules 3, 4 and 10. Standard
library only (Python 3.11+); not a script (imported by the two checks).
"""
import datetime
import json
import re
from collections import Counter
from dataclasses import dataclass, field

REGISTRY = 'https://registry.npmjs.org/'
DEPENDENCY_SECTIONS = ('dependencies', 'devDependencies', 'optionalDependencies', 'peerDependencies')
EXACT_VERSION = re.compile(r'(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)')
SHA512 = re.compile(r'sha512-[A-Za-z0-9+/]{86}==')
GHSA_ID = re.compile(r'GHSA(?:-[23456789cfghjmpqrvwx]{4}){3}')
EXCEPTION_FIELDS = ('advisory', 'package', 'version', 'reason', 'compensatingControls', 'owner',
                    'reviewBy', 'expires')
MAXIMUM_EXCEPTION_DAYS = 90


@dataclass(frozen=True)
class Violation:
    rule: int
    path: str
    message: str

    def __str__(self):
        return f'{self.path}: rule {self.rule}: {self.message}'


@dataclass(frozen=True)
class PackageLicences:
    """Licences allowed only for the packages whose name matches `package` (a full match)."""
    package: re.Pattern
    licences: dict
    optional_only: bool = True
    runtime_only: bool = True


@dataclass(frozen=True)
class LicencePolicy:
    """A project's licence allowlists: identifier -> reason."""
    runtime: dict
    development: dict
    packages: tuple = ()
    with_exceptions: dict = field(default_factory=dict)


class LicenceExpressionError(ValueError):
    """An SPDX expression that cannot be parsed."""


def tokenize(expression):
    tokens = re.findall(r'\(|\)|[^\s()]+', expression)
    if not tokens or ''.join(tokens) != re.sub(r'\s+', '', expression):
        raise LicenceExpressionError(f'cannot parse "{expression}"')
    return tokens


def licence_allowed(expression, allowed, with_exceptions=None):
    """Evaluates an SPDX licence expression: OR passes when any operand passes, AND only when all pass.

    `allowed` is a predicate on one licence identifier. AND binds tighter than OR; WITH passes only
    for a listed (licence, exception) pair of `with_exceptions`. Raises LicenceExpressionError when
    the text is not a complete expression (operators are upper case, as SPDX writes them).
    """
    with_exceptions = with_exceptions or {}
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
            return (token.removesuffix('+'), exception) in with_exceptions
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


def licence_problem(lock_path, entry, policy):
    """Returns why a lock entry's licence is not allowed by the policy, or None."""
    licence = entry.get('license')
    if not isinstance(licence, str) or not licence.strip():
        return 'has no license field'
    development = is_development(entry)
    name = package_name(lock_path, entry)
    specific = {}
    for rule in policy.packages:
        if rule.package.fullmatch(name) is None:
            continue
        if rule.optional_only and entry.get('optional') is not True:
            continue
        if rule.runtime_only and development:
            continue
        specific.update(rule.licences)

    def allowed(identifier):
        return (identifier in policy.runtime
                or (development and identifier in policy.development)
                or identifier in specific)

    try:
        passes = licence_allowed(licence, allowed, policy.with_exceptions)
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


def check_manifest(project, package, violations, overrides_reason, reviewed_overrides=None):
    """Rules 1 and 8 (the overrides key) for project/package.json.

    reviewed_overrides is the exact value with an admission record; any other value is a violation.
    """
    relative = f'{project}/package.json'
    for section in DEPENDENCY_SECTIONS:
        for name, specification in (package.get(section) or {}).items():
            if not isinstance(specification, str) or not EXACT_VERSION.fullmatch(specification):
                violations.append(Violation(1, relative, f'{section}.{name} "{specification}" is not an '
                                                         'exact stable x.y.z version'))
    if 'overrides' in package and (reviewed_overrides is None or package['overrides'] != reviewed_overrides):
        violations.append(Violation(8, relative, f'has an "overrides" key ({overrides_reason})'))


def check_lock(project, lock, policy, install_script_allowlist, violations):
    """Rules 2 to 5 and 10 for project/package-lock.json."""
    relative = f'{project}/package-lock.json'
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
        if entry.get('hasInstallScript') and lock_path not in install_script_allowlist:
            violations.append(Violation(5, label, 'declares an install script that is not on the '
                                                  'reviewed allowlist'))
        problem = licence_problem(lock_path, entry, policy)
        if problem:
            violations.append(Violation(10, label, problem))


def check_settings(project, directory, package, violations, peer_reason):
    """Rules 7 and 8 (.npmrc) for the project directory."""
    node = (package.get('engines') or {}).get('node')
    nvmrc_path = directory / '.nvmrc'
    nvmrc = nvmrc_path.read_text(encoding='utf-8').strip() if nvmrc_path.is_file() else None
    if not isinstance(node, str) or not EXACT_VERSION.fullmatch(node) or nvmrc != node:
        violations.append(Violation(7, f'{project}/.nvmrc', f'.nvmrc "{nvmrc}" differs from the exact '
                                                            f'engines.node "{node}"'))
    npmrc_path = directory / '.npmrc'
    lines = npmrc_path.read_text(encoding='utf-8').splitlines() if npmrc_path.is_file() else []
    for number, line in enumerate(lines, start=1):
        key = line.split('=', 1)[0].strip().lower()
        if not line.strip().startswith(('#', ';')) and key in {'legacy-peer-deps', 'force'}:
            violations.append(Violation(8, f'{project}/.npmrc:{number}', f'sets {key} ({peer_reason})'))


def check_exceptions(root, project, today, violations):
    """Rule 9 for project/audit-exceptions.json."""
    relative = f'{project}/audit-exceptions.json'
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
        problems = [f'{name} is missing or empty' for name in EXCEPTION_FIELDS
                    if not isinstance(entry.get(name), str) or not entry[name].strip()]
        problems += [f'unknown field {name}' for name in entry if name not in EXCEPTION_FIELDS]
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


def licence_summary(project, lock):
    """The --summary report: count per licence expression and the non-MIT packages, per scope."""
    scopes = {'runtime': [], 'development': []}
    for lock_path, entry in sorted((lock.get('packages') or {}).items()):
        if lock_path:
            scopes['development' if is_development(entry) else 'runtime'].append((lock_path, entry))
    report = {'source': f'{project}/package-lock.json',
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
