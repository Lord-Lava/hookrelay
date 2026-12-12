#!/usr/bin/env python3
"""Fail when the documentation site's npm manifest, lock file, settings or sources break the supply-chain rules.

Step DD.1 of docs/DEVELOPER_DOCS_PLAN.md (Section 7.5; ADR-038 and ADR-039; AGENTS.md sections 4 and
15). Rules 1 to 5 and 7 to 10 are the dashboard's (scripts/npm_lock_policy.py, shared with
scripts/check-frontend.py) applied to docs-site/ with this site's allowlists:

   1 exact-version     every dependency of docs-site/package.json is an exact stable x.y.z version
   2 lockfile-version  docs-site/package-lock.json has lockfileVersion 3
   3 registry          every resolved URL starts with https://registry.npmjs.org/
   4 integrity         every package has one sha512- integrity
   5 install-script    only INSTALL_SCRIPT_ALLOWLIST may declare hasInstallScript (none runs:
                       ignore-scripts in .npmrc and npm ci --ignore-scripts in CI)
   6 forbidden-source  docs-site/src/ contains set:html, is:inline, dangerouslySetInnerHTML or
                       innerHTML: unescaped HTML sinks and inline scripts that the CSP of Section 9
                       would have to allow by hash (Starlight's own inline scripts are hashed by
                       docs-site/scripts/csp.ts)
   7 node-pin          docs-site/.nvmrc equals the exact engines.node of package.json
   8 peer-workaround   docs-site/.npmrc sets legacy-peer-deps or force, or package.json has an
                       overrides key
   9 audit-exception   an entry of docs-site/audit-exceptions.json is malformed or expired
  10 licence           a package's licence fails the allowlist below

The third-party notices of the shipped JavaScript and CSS are produced and checked by the site's
build (docs-site/scripts/third-party-notices.ts fails the build on a gap). --summary writes
docs-site/build/reports/docs-site-licences.json as pull-request evidence. Run from any directory;
standard library only (Python 3.11+); exit status 1 on any violation.
"""
import argparse
import datetime
import json
import re
import sys
from pathlib import Path

import npm_lock_policy
from npm_lock_policy import LicencePolicy, PackageLicences, Violation, read_json

DEFAULT_ROOT = Path(__file__).resolve().parent.parent
SITE = 'docs-site'
OVERRIDES_REASON = 'forbidden without an admission record, Section 7.5'
PEER_REASON = 'forbidden, Section 7.5'

# Packages allowed to declare an install script. They never run; an entry documents that the
# package was reviewed and works without its script. lock path -> reason.
INSTALL_SCRIPT_ALLOWLIST: dict[str, str] = {
    'node_modules/fsevents': ('optional macOS-only file watcher of the development server (chokidar); '
                              'never installed on Linux, and its script only rebuilds the prebuilt binary '
                              'it ships (docs/dependency-review.md, "Developer documentation site")'),
}

# Rule 6. Each pattern with the reason it is banned.
FORBIDDEN_SOURCE = (
    ('set:html', re.compile(r'\bset:html\b'), 'renders unescaped HTML'),
    ('is:inline', re.compile(r'\bis:inline\b'), 'an inline script outside the reviewed hash set (Section 9)'),
    ('dangerouslySetInnerHTML', re.compile(r'dangerouslySetInnerHTML'), 'renders unescaped HTML'),
    ('innerHTML', re.compile(r'\binnerHTML\b'), 'an unescaped HTML sink'),
)

# Rule 10. Licence -> reason. "Runtime" entries are the site's dependencies: build tools whose
# output is the static site; only the JavaScript and CSS listed in the third-party notices ship.
RUNTIME_LICENCES = {
    'MIT': 'permissive',
    'ISC': 'permissive',
    'Apache-2.0': 'permissive; NOTICE files travel with the package',
    'BSD-2-Clause': 'permissive',
    'BSD-3-Clause': 'permissive',
    '0BSD': 'permissive',
    'BlueOak-1.0.0': 'permissive (lru-cache, sax and path helpers)',
    'CC0-1.0': 'public-domain dedication of data packages (mdn-data, read by the CSS minifier at build time)',
}
DEVELOPMENT_ONLY_LICENCES = {
    'MPL-2.0': '@axe-core/playwright and axe-core: test tools, never shipped (as the dashboard, Q-F09)',
}
PACKAGE_LICENCES = (
    # lightningcss: Vite's CSS transformer, run at build time only; its code never reaches dist/
    # (the third-party notices list what ships). MPL-2.0 is file-level copyleft; flagged for the
    # maintainer's licence review with the dashboard's MPL-2.0 test tools (Q-A04).
    PackageLicences(re.compile(r'lightningcss(?:-[a-z0-9-]+)?'), {'MPL-2.0': 'build-time CSS transformer, never shipped'},
                    optional_only=False),
    # sharp's optional libvips binaries: Astro's optional dependency, never loaded (the passthrough
    # image service) and never shipped; npm records every platform's entry (Section 7.2, "Images").
    PackageLicences(re.compile(r'@img/sharp-[a-z0-9-]+'), {'LGPL-3.0-or-later': 'optional libvips binaries of sharp, never loaded'}),
)
LICENCE_POLICY = LicencePolicy(runtime=RUNTIME_LICENCES, development=DEVELOPMENT_ONLY_LICENCES,
                               packages=PACKAGE_LICENCES)


def check_sources(site, violations):
    source = site / 'src'
    paths = sorted(p for p in source.rglob('*') if p.is_file()) if source.is_dir() else []
    for path in paths:
        relative = path.relative_to(site).as_posix()
        for number, line in enumerate(path.read_text(encoding='utf-8', errors='replace').splitlines(), start=1):
            for name, pattern, reason in FORBIDDEN_SOURCE:
                if pattern.search(line):
                    violations.append(Violation(6, f'{SITE}/{relative}:{number}', f'{name}: {reason}'))


def check(root, today=None):
    """Returns the list of violations for the repository at root."""
    root = Path(root)
    today = today or datetime.date.today()
    site = root / SITE
    violations = []
    package = read_json(root, f'{SITE}/package.json', violations, 1)
    lock = read_json(root, f'{SITE}/package-lock.json', violations, 2)
    if isinstance(package, dict):
        npm_lock_policy.check_manifest(SITE, package, violations, OVERRIDES_REASON)
        npm_lock_policy.check_settings(SITE, site, package, violations, PEER_REASON)
    if isinstance(lock, dict):
        npm_lock_policy.check_lock(SITE, lock, LICENCE_POLICY, INSTALL_SCRIPT_ALLOWLIST, violations)
    check_sources(site, violations)
    npm_lock_policy.check_exceptions(root, SITE, today, violations)
    return violations


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--root', type=Path, default=DEFAULT_ROOT,
                        help='repository root (default: the parent of scripts/)')
    parser.add_argument('--summary', action='store_true',
                        help='write docs-site/build/reports/docs-site-licences.json')
    parser.add_argument('--today', type=datetime.date.fromisoformat,
                        help='date for the audit-exception expiry rules (default: today, UTC)')
    args = parser.parse_args(argv)
    today = args.today or datetime.datetime.now(datetime.timezone.utc).date()
    violations = check(args.root, today)
    for violation in violations:
        print(f'FAIL {violation}')
    lock_path = args.root / SITE / 'package-lock.json'
    if args.summary and lock_path.is_file():
        report = npm_lock_policy.licence_summary(SITE, json.loads(lock_path.read_text(encoding='utf-8')))
        output = args.root / SITE / 'build' / 'reports' / 'docs-site-licences.json'
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
        print(f'Licence summary: {output.relative_to(args.root).as_posix()} ({report["packages"]} lock entries)')
    print(f'{"FAIL" if violations else "OK"}: {len(violations)} docs-site supply-chain violations', file=sys.stderr)
    return 1 if violations else 0


if __name__ == '__main__':
    sys.exit(main())
