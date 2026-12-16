#!/usr/bin/env python3
"""Fail when a pinned library lacks its dependency-review record or stack-versions row.

Remediation step R8.7 (audit findings L-22 and L-26). AGENTS.md 4.1 requires an admission or
override record for every dependency outside the Spring Boot BOM, and docs/stack-versions.md
lists every pin. This check reads the library versions of backend/gradle/libs.versions.toml (plugin
and formatter versions are excluded), requires a heading that names the library in
docs/dependency-review.md and a mention of the library with its version in docs/stack-versions.md,
and requires a "Netty decision" heading, because Netty stays on the production classpath
(the exclusion experiment of docs/dependency-review.md failed and is recorded there).

A catalog library without an entry in LIBRARY_TOKENS fails, so a new pin must be registered here
together with its record. Every direct dependency of the dashboard (frontend/package.json
dependencies and devDependencies, step F.1 of docs/FRONTEND_PLAN.md) needs an admission table row
in docs/dependency-review.md whose first two cells are the package name in backticks and its exact
version, so a version bump cannot merge without its review; so does every direct dependency of the
developer documentation site (docs-site/package.json, step DD.1 of docs/DEVELOPER_DOCS_PLAN.md) and
of its deploy project (docs-site/deploy/package.json, Wrangler, step DD.5), and of the marketing
site's deploy project (marketing-site/deploy/package.json, the waitlist Worker's Wrangler, step MW.4,
MW-D32). Standard library only (Python 3.11+);
exit status 1 on any problem.
"""
import json
import re
import sys
import tomllib
from pathlib import Path

DEFAULT_ROOT = Path(__file__).resolve().parent.parent
CATALOG = 'backend/gradle/libs.versions.toml'
REVIEW = 'docs/dependency-review.md'
STACK_VERSIONS = 'docs/stack-versions.md'
FRONTEND_PACKAGE = 'frontend/package.json'
DOCS_SITE_PACKAGE = 'docs-site/package.json'
DOCS_DEPLOY_PACKAGE = 'docs-site/deploy/package.json'
MARKETING_DEPLOY_PACKAGE = 'marketing-site/deploy/package.json'
FRONTEND_SECTIONS = ('dependencies', 'devDependencies')

# Catalog version key -> lowercase token that must appear in a review heading and in stack-versions.
LIBRARY_TOKENS = {
    'lombok': 'lombok',
    'rabbitmqAmqpClient': 'amqp-client',
    'apacheHttpClient5': 'httpclient5',
}
# Catalog versions that configure build tooling and are not runtime or compile libraries.
NON_LIBRARY_KEYS = {'google-java-format'}


def library_versions(catalog: dict) -> dict[str, str]:
    """Catalog versions that no plugin references and that are not build tooling."""
    plugin_refs = {
        spec.get('version', {}).get('ref')
        for spec in catalog.get('plugins', {}).values()
        if isinstance(spec, dict)
    }
    return {
        key: value
        for key, value in catalog.get('versions', {}).items()
        if key not in plugin_refs and key not in NON_LIBRARY_KEYS
    }


def review_headings(review_text: str) -> list[str]:
    return [line.lower() for line in review_text.splitlines() if re.match(r'#{2,4} ', line)]


def frontend_problems(root: Path, review_text: str, manifest: str = FRONTEND_PACKAGE,
                      project: str = 'dashboard') -> list[str]:
    """Direct dependencies of an npm project without a '| `name` | version |' row in the review."""
    try:
        package = json.loads((root / manifest).read_text(encoding='utf-8'))
    except (FileNotFoundError, json.JSONDecodeError) as error:
        return [f'{manifest}: cannot be read ({error})']
    problems = []
    for section in FRONTEND_SECTIONS:
        for name, version in sorted((package.get(section) or {}).items()):
            row = re.compile(rf'^\|\s*`{re.escape(name)}`\s*\|\s*{re.escape(str(version))}\s*\|', re.MULTILINE)
            if not row.search(review_text):
                problems.append(f'{REVIEW}: no admission row "| `{name}` | {version} |" for the {project} '
                                f'dependency ({manifest} {section})')
    return problems


def check(root: Path) -> list[str]:
    problems: list[str] = []
    catalog = tomllib.loads((root / CATALOG).read_text(encoding='utf-8'))
    review_text = (root / REVIEW).read_text(encoding='utf-8')
    headings = review_headings(review_text)
    stack = (root / STACK_VERSIONS).read_text(encoding='utf-8').lower()
    for key, version in sorted(library_versions(catalog).items()):
        token = LIBRARY_TOKENS.get(key)
        if token is None:
            problems.append(f'{CATALOG}: library version "{key}" has no entry in LIBRARY_TOKENS '
                            f'(scripts/check-dependency-records.py); register it with its record')
            continue
        if not any(token in heading for heading in headings):
            problems.append(f'{REVIEW}: no heading names "{token}" (admission or override record '
                            f'required for {key} {version})')
        if token not in stack or version not in stack:
            problems.append(f'{STACK_VERSIONS}: "{token}" with version {version} is not documented')
    if not any('netty decision' in heading for heading in headings):
        problems.append(f'{REVIEW}: no "Netty decision" heading (L-26 decision record required)')
    problems.extend(frontend_problems(root, review_text))
    problems.extend(frontend_problems(root, review_text, DOCS_SITE_PACKAGE, 'documentation site'))
    problems.extend(frontend_problems(root, review_text, DOCS_DEPLOY_PACKAGE, 'documentation deploy'))
    problems.extend(frontend_problems(root, review_text, MARKETING_DEPLOY_PACKAGE, 'marketing waitlist Worker'))
    return problems


def main() -> int:
    problems = check(DEFAULT_ROOT)
    for problem in problems:
        print(f'FAIL {problem}')
    if problems:
        return 1
    print('Dependency records: every catalog library has a review record and a stack-versions row; '
          'the Netty decision is recorded; every direct dashboard and documentation-site dependency has an '
          'admission row')
    return 0


if __name__ == '__main__':
    sys.exit(main())
