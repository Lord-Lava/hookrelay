#!/usr/bin/env python3
"""Structure tests of the documentation site's offline container (decision D-DD32).

docs-site/scripts/run-in-container.sh runs the lint step and the unit tests, which load ESLint's
single-maintainer Astro plugin, in the pinned Playwright image. These tests keep the isolation that
the exception of docs/dependency-review.md relies on: no network, a read-only root file system, no
capabilities, no privilege gain, the repository and the installed tree mounted read-only, and the
isolation probe run before any script, the marker that the package's lint and test scripts require
(they stop without it, scripts/require-container.ts); and they keep the workflow calling the script
instead of running npm run lint or npm test on the runner. The probe itself (writes into the mounted repository
must fail inside the container) runs on every call of the script, so in CI on every pull request.
Standard library only.
"""
import json
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPT = ROOT / 'docs-site' / 'scripts' / 'run-in-container.sh'
WORKFLOW = ROOT / '.github' / 'workflows' / 'docs-site-gates.yml'
PACKAGE = ROOT / 'docs-site' / 'package.json'
GUARD = 'node scripts/require-container.ts '
MARKER = '-e DOCS_SITE_OFFLINE_CONTAINER=1'

REQUIRED_FLAGS = ('--network none', '--read-only', '--tmpfs /tmp:exec', '--cap-drop ALL',
                  '--security-opt no-new-privileges', '--pull never')


def isolation_problems(script: str) -> list[str]:
    """What the script's container lacks of the isolation D-DD32 requires."""
    problems = [f'the container is not started with {flag}' for flag in REQUIRED_FLAGS if flag not in script]
    mounts = re.findall(r'-v "([^"]+)"', script)
    if not mounts:
        problems.append('the script mounts nothing')
    problems += [f'the mount {mount} is not read-only' for mount in mounts if not mount.endswith(':ro')]
    probe = script.find('container sh -c "$probe"')
    run = script.find('container sh -c \'export PATH=')
    if probe < 0:
        problems.append('the isolation probe is not run')
    elif run >= 0 and probe > run:
        problems.append('the isolation probe runs after the scripts')
    for target in ('/repo/docs-site/scripts', '/repo/docs-site/node_modules/.bin', '/repo/.git/hooks'):
        if target not in script:
            problems.append(f'the probe does not try to write {target}')
    if MARKER not in script:
        problems.append('the container does not set the marker that npm run lint and npm test require')
    return problems


def guard_problems(package: dict) -> list[str]:
    """The package scripts that load eslint-plugin-astro but do not stop outside the container."""
    scripts = package.get('scripts', {})
    return [f'npm run {name} does not start with the container guard' for name in ('lint', 'test')
            if not scripts.get(name, '').startswith(GUARD + name + ' && ')]


def workflow_problems(workflow: str) -> list[str]:
    """Steps of the docs-site job that run the lint step or the unit tests outside the container."""
    problems = []
    runs = re.findall(r'^\s*run: (.+)$', workflow, flags=re.MULTILINE)
    for command in runs:
        if re.fullmatch(r'npm (run lint|test|run test)', command.strip()):
            problems.append(f'the workflow runs "{command.strip()}" on the runner')
    if 'scripts/run-in-container.sh lint' not in runs:
        problems.append('the workflow does not run the lint step in the container')
    if 'scripts/run-in-container.sh test' not in runs:
        problems.append('the workflow does not run the unit tests in the container')
    return problems


class DocsSiteContainerTest(unittest.TestCase):
    def test_givenRepositoryScript_whenInspected_thenIsolatedAndReadOnly(self):
        self.assertEqual([], isolation_problems(SCRIPT.read_text(encoding='utf-8')))

    def test_givenWritableMountOrMissingFlag_whenInspected_thenReported(self):
        # Given: the script as DD.2 first wrote it, with read-write mounts and no file-system flags
        script = SCRIPT.read_text(encoding='utf-8').replace(':ro"', '"').replace(' --read-only', '')

        # When
        problems = isolation_problems(script)

        # Then
        self.assertIn('the container is not started with --read-only', problems)
        self.assertIn('the mount $repository:/repo is not read-only', problems)
        self.assertIn('the mount $modules:/repo/docs-site/node_modules is not read-only', problems)

    def test_givenProbeRemoved_whenInspected_thenReported(self):
        script = SCRIPT.read_text(encoding='utf-8').replace('container sh -c "$probe"', 'true')
        self.assertIn('the isolation probe is not run', isolation_problems(script))

    def test_givenRepositoryPackage_whenInspected_thenLintAndTestStopOutsideTheContainer(self):
        self.assertEqual([], guard_problems(json.loads(PACKAGE.read_text(encoding='utf-8'))))

    def test_givenLintWithoutTheGuard_whenInspected_thenReported(self):
        # Given: the package scripts as DD.2 first wrote them
        package = json.loads(PACKAGE.read_text(encoding='utf-8'))
        package['scripts']['lint'] = package['scripts']['lint'].replace(GUARD + 'lint && ', '')

        # Then
        self.assertEqual(['npm run lint does not start with the container guard'], guard_problems(package))

    def test_givenRepositoryWorkflow_whenInspected_thenLintAndTestsRunInTheContainer(self):
        self.assertEqual([], workflow_problems(WORKFLOW.read_text(encoding='utf-8')))

    def test_givenLintOnTheRunner_whenInspected_thenReported(self):
        workflow = WORKFLOW.read_text(encoding='utf-8').replace(
            'run: scripts/run-in-container.sh lint', 'run: npm run lint')
        self.assertIn('the workflow runs "npm run lint" on the runner', workflow_problems(workflow))


if __name__ == '__main__':
    unittest.main()
