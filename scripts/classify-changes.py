#!/usr/bin/env python3
"""Decide whether a pull request changes documentation only, for the Verify workflow's path filter.

Reads the changed paths (one per line, as git diff --name-only --no-renames prints them) from
standard input and prints, per path, why it does or does not keep the change documentation-only,
then "docs_only=true" or "docs_only=false". With --output FILE the last line is also appended to
FILE (the job's $GITHUB_OUTPUT).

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

Everything else (Markdown under backend/, scripts/, deploy/, postman/, config/ or .github/, and
every non-Markdown file) needs the full run, and so does an empty list. Standard library only.
"""
import argparse
import sys
from pathlib import Path

DOCUMENTATION_FILES = frozenset({'frontend/README.md', 'infrastructure/README.md'})
GRADLE_TEST_INPUTS = frozenset(
    {'docs/receiving-webhooks.md', 'docs/observability.md', 'docs/identity-operations.md'})
GRADLE_TEST_INPUT_DIRECTORIES = ('docs/runbooks/',)


def classify(path):
    """Returns (documentation_only, reason) for one changed path."""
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


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--output', type=Path, help='file to append "docs_only=..." to')
    args = parser.parse_args(argv)
    documentation_only, lines = decide(sys.stdin.read().splitlines())
    result = f'docs_only={"true" if documentation_only else "false"}'
    for line in lines:
        print(line)
    print(result)
    if args.output:
        with args.output.open('a', encoding='utf-8') as output:
            output.write(result + '\n')
    return 0


if __name__ == '__main__':
    sys.exit(main())
