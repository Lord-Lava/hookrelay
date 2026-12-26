#!/usr/bin/env python3
"""Decide whether a pull request changes documentation only, for the Verify workflow's path filter.

Reads the changed paths (one per line, as git diff --name-only --no-renames prints them) from
standard input and prints, per path, why it does or does not keep the change documentation-only,
then "docs_site=...", "marketing_site=...", "docs_quickstart=...",
"frontend_or_docs_site_only=...", "docs_site_only=..." and, last, "docs_only=..." (each true or
false). With --output FILE the six result lines are also appended to FILE (the job's $GITHUB_OUTPUT).

A path is documentation-only when no build, test, image, smoke test or scanner reads it, so the
checks that do read it are the documentation checks alone, which every run executes
(docs/testing.md, "Documentation-only pull requests"):

  - it is a Markdown file (*.md) at the repository root, under docs/, or frontend/README.md or
    infrastructure/README.md (read by check-docs-placeholders.py; AGENTS.md and
    docs/stack-versions.md also by check-stack-versions.py and check-dependency-records.py,
    docs/dependency-review.md by check-dependency-records.py, docs/configuration.md by
    check-config-hygiene.py, docs/stack-versions.md by check-azure-host.py; their unit tests read
    the real files too);
  - it is not one of the inputs of the Gradle test tasks (backend/build.gradle.kts):
    docs/receiving-webhooks.md, docs/observability.md, docs/identity-operations.md and
    docs/runbooks/ (which check-runbooks.py lints as well). docs/openapi.yaml and postman/ are not
    Markdown.

The frontend, frontend-e2e and static-analysis-typescript jobs (steps F.1 and F.3 of
docs/FRONTEND_PLAN.md) read no Markdown, and the dashboard image's build context excludes it
(frontend/.dockerignore): frontend/README.md stays documentation-only, and every other file under
frontend/ (sources, package.json, the lock file, .nvmrc, .npmrc, Dockerfile, e2e/) is not Markdown
and needs the full run.

The developer documentation site (step DD.1 of docs/DEVELOPER_DOCS_PLAN.md, Section 6.9) adds a
narrower class: a path under docs-site/src/content/ or docs-site/samples/ (page text and sample
files, which no backend, dashboard or image job reads) keeps the change documentation-only for those
jobs but needs the docs-site gates, so it sets docs_site=true. Every other path under docs-site/
(its package, lock file, configuration, components, scripts, tests) needs the full run.
docs/openapi.yaml and docs/receiving-webhooks.md are site inputs and Gradle test inputs, so they
keep the full run, which always includes the docs-site gates: docs_site is true whenever docs_only
is false, and for a documentation-only change when it touches the site's content or samples or any
other repository file the site publishes or its checks read (the published and checkOnly lists of
docs-site/public-sources.json, for example SECURITY.md and docs/design/dashboard.md).

A path under brand/ (the brand registry, brand/README.md) is its own class: every surface's generated
outputs, the repository-wide brand check and the rebrand rehearsal read it, so it needs the full run,
its README included (scripts/build-brand.py, scripts/check-brand.py). The class is explanatory: it
changes no decision today, since every brand/ path is either non-Markdown or Markdown outside docs/
and so already needs the full run, and none is under frontend/ or docs-site/. It names the reason
and keeps brand/ a full run if those rules change.

Everything else (Markdown under backend/, scripts/, deploy/, postman/, config/ or .github/, and
every non-Markdown file) needs the full run, and so does an empty list.

The marketing site (step MW.2 of the marketing website plan, Section 12.5) adds the same narrow
class: a path under marketing-site/src/content/ (the copy registry, which no backend, dashboard,
image or docs job reads) keeps the change documentation-only for those jobs but needs the marketing
site's gates, so it sets marketing_site=true. marketing_site is true whenever docs_only is false
(every full run includes the marketing gates), for site content, and for any of the shared inputs
the site's gates read (MARKETING_SITE_INPUTS: the brand registry brand/, which also sets docs_site;
the docs-site manifest and lock files that the site's overrides and locks must match; the docs-site
script library its publication scanner, deploy scripts, tools and tests import; the npm audit gate; the site's SBOM and secret-scan
scripts and their Trivy summary; its reusable workflow). Those are not Markdown, so they also keep
the full run; the list makes the dependency explicit and tested.

docs_quickstart decides the docs-site-quickstart job (step DD.3 of docs/DEVELOPER_DOCS_PLAN.md,
scripts/verify-docs-quickstart.py): it is true for every full run, since the quickstart depends on
the dashboard's labels and routes, the backend, the stack's deployment files and the site's build,
and for a documentation-only change that touches one of QUICKSTART_INPUTS (the quickstart page and
the samples are the documentation-only ones; the list also names the run's other inputs). Such a
change is documentation-only for the backend's jobs and still runs the scripted quickstart, on the
images job's images.

Two narrower classes skip a few jobs of a change that is not documentation-only (docs/testing.md,
"Dashboard-only and documentation-site-only pull requests"). Each holds only when every changed path
is documentation-only (as above) or under the named directories, so any other path, a renamed file's
old path included, and an empty list run those jobs:

  - frontend_or_docs_site_only: every path is documentation-only or under frontend/ or docs-site/.
    No Gradle task and no backend test reads those directories (scripts/test_classify_changes.py
    scans backend/ for such a path), so the test-shard jobs are skipped; the Gradle warm-up, the
    images (the dashboard image and the scripted quickstart need them), CodeQL, the dependency
    scans and every other job still run.
  - docs_site_only: every path is documentation-only or under docs-site/. Additionally the dashboard
    job and the jobs that run the stack's images against the dashboard and the deployment files
    (frontend, frontend-e2e, image-smoke, image-topology) are skipped: none of their scripts, the
    dashboard's sources or the deployment, Postman and configuration files reads docs-site/, and no
    image is built from it (the same test checks both). images, image-scans (with the repository's
    secret scan), the docs-site gates and the scripted quickstart still run.

Every documentation-only change is of both classes, and every docs_site_only change is
frontend_or_docs_site_only. Standard library only.
"""
import argparse
import json
import sys
from pathlib import Path

DOCUMENTATION_FILES = frozenset({'frontend/README.md', 'infrastructure/README.md'})
GRADLE_TEST_INPUTS = frozenset(
    {'docs/receiving-webhooks.md', 'docs/observability.md', 'docs/identity-operations.md'})
GRADLE_TEST_INPUT_DIRECTORIES = ('docs/runbooks/',)
DOCS_SITE_CONTENT_DIRECTORIES = ('docs-site/src/content/', 'docs-site/samples/')
DASHBOARD_DIRECTORY = 'frontend/'
DOCS_SITE_DIRECTORY = 'docs-site/'
BRAND_DIRECTORY = 'brand/'
QUICKSTART_INPUTS = (
    'docs-site/src/content/docs/quickstart.mdx', 'docs-site/samples/', 'docs/openapi.yaml', 'docs/receiving-webhooks.md',
    'docs-site/src/brand.ts', 'docs-site/src/reference/', 'docs-site/src/components/', 'docs-site/astro.config.mjs',
    'docs-site/public-sources.json', 'docs-site/.nvmrc', 'docs-site/scripts/lib/quickstart.ts',
    'docs-site/scripts/lib/html.ts', 'docs-site/scripts/check-quickstart.ts', 'docs-site/scripts/check-requests.ts',
    'docs-site/scripts/run-samples.ts', 'docs-site/scripts/public-openapi.ts', 'docs-site/e2e-quickstart/',
    'docs-site/playwright.quickstart.config.ts', 'docs-site/package.json', 'docs-site/package-lock.json',
    'scripts/verify-docs-quickstart.py', 'scripts/verify-dashboard-e2e.py', 'scripts/verify-compose-prod.py',
    'scripts/verify-compose.py', 'scripts/smoke-receiver.py', 'scripts/ci-images.py', '.github/workflows/verify.yml')
MARKETING_SITE_CONTENT_DIRECTORIES = ('marketing-site/src/content/',)
MARKETING_SITE_INPUTS = (
    'marketing-site/', 'brand/', 'docs-site/package.json', 'docs-site/package-lock.json',
    'docs-site/deploy/package-lock.json', 'docs-site/scripts/lib/',
    'frontend/scripts/audit-gate.mjs', 'scripts/marketing-site-sbom.sh', 'scripts/marketing-site-secret-scan.sh',
    'scripts/trivy-summary.py', '.github/workflows/marketing-site-gates.yml')
PUBLIC_SOURCES = Path(__file__).resolve().parent.parent / 'docs-site' / 'public-sources.json'


def docs_site_inputs(sources_file=PUBLIC_SOURCES):
    """The repository files and directories (ending in /) that the site publishes or its checks read."""
    sources = json.loads(sources_file.read_text(encoding='utf-8'))
    return tuple(sorted(set(sources.get('published', [])) | set(sources.get('checkOnly', []))))


def classify(path):
    """Returns (documentation_only, reason) for one changed path."""
    if path.startswith(DOCS_SITE_CONTENT_DIRECTORIES):
        return True, 'documentation site content: the docs-site gates only'
    if path.startswith(MARKETING_SITE_CONTENT_DIRECTORIES):
        return True, 'marketing site content: the marketing-site gates only'
    if path.startswith(BRAND_DIRECTORY):
        return False, 'the brand registry: every generated output, the brand check and the rehearsal read it'
    if not path.endswith('.md'):
        return False, 'not a Markdown file'
    if path in GRADLE_TEST_INPUTS or path.startswith(GRADLE_TEST_INPUT_DIRECTORIES):
        return False, 'an input of the Gradle test tasks'
    if '/' not in path or path.startswith('docs/') or path in DOCUMENTATION_FILES:
        return True, 'read by the documentation checks only'
    return False, 'Markdown next to code, scripts or deployment files'


def decide(paths):
    """Returns (documentation_only, lines explaining the decision)."""
    paths = [path.strip() for path in paths if path.strip()]
    if not paths:
        return False, ['no changed paths: full run']
    lines = []
    documentation_only = True
    for path in paths:
        only, reason = classify(path)
        documentation_only = documentation_only and only
        lines.append(f'{"docs " if only else "full "} {path}: {reason}')
    return documentation_only, lines


def docs_site_needed(paths, documentation_only, inputs=None):
    """Whether the docs-site gates run: on every full run, for site content or samples, and for any
    repository file of docs-site/public-sources.json's published and checkOnly lists."""
    inputs = docs_site_inputs() if inputs is None else inputs

    def site_input(path):
        return path.startswith(DOCS_SITE_CONTENT_DIRECTORIES + (BRAND_DIRECTORY,)) or any(
            path == entry or (entry.endswith('/') and path.startswith(entry)) for entry in inputs)

    return not documentation_only or any(site_input(path.strip()) for path in paths if path.strip())


def marketing_site_needed(paths, documentation_only):
    """Whether the marketing site's gates run: on every full run, for its content, for the brand
    registry and for every shared input of MARKETING_SITE_INPUTS."""
    return not documentation_only or any(
        path == entry or (entry.endswith('/') and path.startswith(entry))
        for path in (path.strip() for path in paths) if path for entry in MARKETING_SITE_INPUTS)


def docs_quickstart_needed(paths, documentation_only):
    """Whether the scripted quickstart and the live request samples run: on every full run, and for a
    documentation-only change that touches one of QUICKSTART_INPUTS."""
    return not documentation_only or any(path == entry or (entry.endswith('/') and path.startswith(entry))
                                         for path in (path.strip() for path in paths) if path for entry in QUICKSTART_INPUTS)


def _only_under(paths, directories):
    """Whether there is a changed path and every one is documentation-only or under directories."""
    paths = [path.strip() for path in paths if path.strip()]
    return bool(paths) and all(classify(path)[0] or path.startswith(directories) for path in paths)


def frontend_or_docs_site_only(paths, documentation_only):
    """Whether no changed path is one that the Gradle build or a backend test reads: every one is
    documentation-only or under frontend/ or docs-site/ (the test-shard jobs are skipped)."""
    return documentation_only or _only_under(paths, (DASHBOARD_DIRECTORY, DOCS_SITE_DIRECTORY))


def docs_site_only(paths, documentation_only):
    """Whether every changed path is documentation-only or under docs-site/ (the test shards, the
    dashboard job and the jobs that run the dashboard and the deployment on the images are skipped)."""
    return documentation_only or _only_under(paths, (DOCS_SITE_DIRECTORY,))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--output', type=Path, help='file to append the six results to')
    args = parser.parse_args(argv)
    paths = sys.stdin.read().splitlines()
    documentation_only, lines = decide(paths)
    text = {True: 'true', False: 'false'}
    results = [f'docs_site={text[docs_site_needed(paths, documentation_only)]}',
               f'marketing_site={text[marketing_site_needed(paths, documentation_only)]}',
               f'docs_quickstart={text[docs_quickstart_needed(paths, documentation_only)]}',
               f'frontend_or_docs_site_only={text[frontend_or_docs_site_only(paths, documentation_only)]}',
               f'docs_site_only={text[docs_site_only(paths, documentation_only)]}',
               f'docs_only={text[documentation_only]}']
    for line in lines + results:
        print(line)
    if args.output:
        with args.output.open('a', encoding='utf-8') as output:
            output.write('\n'.join(results) + '\n')
    return 0


if __name__ == '__main__':
    sys.exit(main())
