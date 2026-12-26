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
                       or installed one "not installed", or omits a typeface; without
                       node_modules the rule is reported as not checked, and --require-installed
                       (CI) makes that a violation

Rules 1 to 5 and 7 to 10 come from scripts/npm_lock_policy.py, which the documentation site's check
(scripts/check-docs-site.py) shares; this script supplies the dashboard's allowlists and rules 6 and
11. The root entry packages[""] is the project itself (no resolved, integrity or licence of a published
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
from pathlib import Path

import npm_lock_policy
from npm_lock_policy import LicencePolicy, PackageLicences, Violation, is_development, read_json

DEFAULT_ROOT = Path(__file__).resolve().parent.parent
FRONTEND = 'frontend'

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
LICENCE_POLICY = LicencePolicy(
    runtime=RUNTIME_LICENCES,
    development=DEVELOPMENT_ONLY_LICENCES,
    packages=(PackageLicences(OPTIONAL_IMAGE_PACKAGE, OPTIONAL_IMAGE_LICENCES),),
    with_exceptions=LICENCE_EXCEPTIONS,
)
OVERRIDES_REASON = 'forbidden without an admission record, D-F04'
PEER_REASON = 'forbidden, D-F04'

# Rule 11. The generator of the image's notices file (frontend/Dockerfile) and the lock paths that
# frontend/next.config.ts keeps out of .next/standalone (outputFileTracingExcludes), which may be
# listed as "not shipped" instead of carrying licence text.
NOTICES_GENERATOR = 'scripts/third-party-notices.mjs'
NOT_SHIPPED_PATH = re.compile(r'node_modules/(?:sharp|@img/[^/]+|@next/safe-image-optimization(?:-[^/]+)?)(?:/.*)?')
NOTICES_FONTS = ('Atkinson Hyperlegible Next', 'JetBrains Mono')


def check_manifest(package, violations):
    npm_lock_policy.check_manifest(FRONTEND, package, violations, OVERRIDES_REASON)


def check_lock(lock, violations):
    npm_lock_policy.check_lock(FRONTEND, lock, LICENCE_POLICY, INSTALL_SCRIPT_ALLOWLIST, violations)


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
    npm_lock_policy.check_settings(FRONTEND, frontend, package, violations, PEER_REASON)


def check_exceptions(root, today, violations):
    npm_lock_policy.check_exceptions(root, FRONTEND, today, violations)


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
    return npm_lock_policy.licence_summary(FRONTEND, lock)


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
