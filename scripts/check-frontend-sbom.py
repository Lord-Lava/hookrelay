#!/usr/bin/env python3
"""Check the image SBOM of the dashboard before it is attested (step F.3 of docs/FRONTEND_PLAN.md, H.8).

Usage: python3 scripts/check-frontend-sbom.py backend/build/reports/trivy-frontend-sbom.cdx.json

The SBOM that release.yml attests to the dashboard image is the image SBOM that
scripts/scan-containers.sh writes for that exact image (HOOKRELAY_SCAN_REPORT_NAME=frontend,
decision D-F14). This check fails, listing every offending component with its version, when a
component matches a package the image must never contain:
  sharp, @img/sharp-*          the image optimiser and its libvips binaries (LGPL-3.0-or-later);
                               images.unoptimized and next.config.ts keep them out of .next/standalone
  @next/swc-*                  the compiler's native binaries: SWC runs at build time only and is not
                               traced into the standalone output (a reviewed allowlist entry naming
                               the one package is needed should a build ever trace one)
  playwright, playwright-core, @playwright/*
                               the end-to-end test tool, a development dependency
A component matches by its npm name (CycloneDX group and name, as Trivy writes them) or by its
package URL (pkg:npm/...). The check also fails when the SBOM has no `next` component or no
operating-system component: then it is not the image SBOM, for example the lock-file inventory of
scripts/frontend-sbom.sh passed by mistake, which lists every platform's optional packages and no
operating system. Standard library only. Exit status 0 when the SBOM passes, 1 on a violation and
2 when the file cannot be read as a CycloneDX JSON document.
"""
import argparse
import json
import re
import sys
import urllib.parse
from fnmatch import fnmatchcase
from pathlib import Path

FORBIDDEN = ('sharp', '@img/sharp-*', '@next/swc-*', 'playwright', 'playwright-core', '@playwright/*')
NPM_PURL_PREFIX = 'pkg:npm/'


def components_of(document):
    """Every component of the document, nested components included, in document order."""
    pending = list(document.get('components') or [])
    found = []
    while pending:
        component = pending.pop(0)
        if isinstance(component, dict):
            found.append(component)
            pending[:0] = list(component.get('components') or [])
    return found


def npm_names(component):
    """The npm package names a component stands for: group/name and the name of its pkg:npm purl."""
    names = set()
    name = str(component.get('name') or '')
    group = str(component.get('group') or '')
    if name:
        names.add(f'{group}/{name}' if group else name)
    purl = str(component.get('purl') or '')
    if purl.startswith(NPM_PURL_PREFIX):
        path = re.split(r'[?#]', purl[len(NPM_PURL_PREFIX):], maxsplit=1)[0]
        # The version follows the last @; a leading @ (an unencoded scope) is part of the name.
        version_at = path.rfind('@')
        names.add(urllib.parse.unquote(path[:version_at] if version_at > 0 else path))
    return names


def label(component):
    name = str(component.get('name') or '?')
    group = str(component.get('group') or '')
    return f'{group + "/" if group else ""}{name}@{component.get("version") or "?"}'


def check(document):
    """The violations of one CycloneDX document (empty list: the image SBOM passes)."""
    if not isinstance(document, dict) or document.get('bomFormat') != 'CycloneDX':
        return ['not a CycloneDX document (bomFormat is not CycloneDX)']
    components = components_of(document)
    violations = []
    forbidden = sorted({label(component) for component in components
                        if any(fnmatchcase(name, pattern) for name in npm_names(component) for pattern in FORBIDDEN)})
    if forbidden:
        violations.append('the image SBOM lists packages the dashboard image must not contain: '
                          + ', '.join(forbidden))
    if not any('next' in npm_names(component) for component in components if component.get('type') == 'library'):
        violations.append('the SBOM has no next component: it does not describe the dashboard image')
    if not any(component.get('type') == 'operating-system' for component in components):
        violations.append('the SBOM has no operating-system component: it is not an image SBOM (the lock-file '
                          'inventory of scripts/frontend-sbom.sh is never attested)')
    return violations


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('sbom', type=Path, help='CycloneDX JSON image SBOM of the dashboard image')
    args = parser.parse_args(argv)
    try:
        document = json.loads(args.sbom.read_text(encoding='utf-8'))
    except (OSError, UnicodeDecodeError, ValueError) as error:
        print(f'check-frontend-sbom: cannot read {args.sbom}: {error}', file=sys.stderr)
        return 2
    violations = check(document)
    if violations and violations[0].startswith('not a CycloneDX document'):
        print(f'check-frontend-sbom: {args.sbom}: {violations[0]}', file=sys.stderr)
        return 2
    for violation in violations:
        print(f'check-frontend-sbom: {args.sbom}: {violation}')
    if violations:
        return 1
    print(f'check-frontend-sbom: {args.sbom}: {len(components_of(document))} components, the next package and '
          'the operating system present, no sharp, @img/sharp-*, @next/swc-* or Playwright package')
    return 0


if __name__ == '__main__':
    sys.exit(main())
