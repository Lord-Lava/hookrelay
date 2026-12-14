"""Tests of the guard job of .github/workflows/docs-deploy.yml (step DD.5 of docs/DEVELOPER_DOCS_PLAN.md,
Section 8.6, job 1).

The guard's own script, read from the committed workflow with the line reader of
scripts/test_ci_cache_workflows.py, runs with bash in a scratch repository whose main branch, tags and
erratum commits each test builds, with the inputs in the environment as the workflow passes them.
The tests prove every refusal (a malformed tag or commit, a tag or commit off main, an erratum that is
not later than the tag or that changes more than the pages and samples, a tree without step DD.5)
and the outputs of an accepted run.
"""
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

import test_ci_cache_workflows as reader

DD5_FILES = ('docs-site/scripts/build-release.sh', 'docs-site/scripts/check-deployment.ts', 'docs-site/src/launch.ts')
IDENTITY = {'GIT_AUTHOR_NAME': 'Test', 'GIT_AUTHOR_EMAIL': 'test@example.invalid',
            'GIT_COMMITTER_NAME': 'Test', 'GIT_COMMITTER_EMAIL': 'test@example.invalid',
            'GIT_AUTHOR_DATE': '2026-12-14T10:00:00+05:30', 'GIT_COMMITTER_DATE': '2026-12-14T10:00:00+05:30'}


def guard_script():
    steps = reader.load('docs-deploy.yml').jobs['guard'].steps
    return next(step.run for step in steps if step.fields.get('id') == 'resolve')


class DocsDeployGuardTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.repo = Path(self.directory.name) / 'repo'
        self.repo.mkdir()
        self.git('init', '-q', '-b', 'main')
        for file in DD5_FILES + ('docs-site/src/content/docs/index.mdx', 'docs-site/samples/curl/x.sh', 'docs-site/scripts/lint.ts'):
            self.write(file, f'{file}\n')
        self.tag_sha = self.commit('release')
        self.git('tag', 'v0.3.3')
        self.publish()

    def tearDown(self):
        self.directory.cleanup()

    def git(self, *args):
        return subprocess.run(['git', *args], cwd=self.repo, env=dict(os.environ, **IDENTITY), check=True,
                              capture_output=True, text=True).stdout.strip()

    def write(self, relative, text):
        path = self.repo / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding='utf-8')

    def commit(self, message):
        self.git('add', '-A')
        self.git('commit', '-q', '-m', message)
        return self.git('rev-parse', 'HEAD')

    def publish(self):
        """What actions/checkout with fetch-depth 0 leaves: origin/main at main's head."""
        self.git('update-ref', 'refs/remotes/origin/main', 'HEAD')

    def run_guard(self, release_tag='v0.3.3', docs_commit=''):
        output = Path(self.directory.name) / 'output'
        output.write_text('', encoding='utf-8')
        environment = dict(os.environ, RELEASE_TAG=release_tag, DOCS_COMMIT=docs_commit, GITHUB_OUTPUT=str(output))
        result = subprocess.run(['bash', '-e', '-c', guard_script()], cwd=self.repo, env=environment,
                                capture_output=True, text=True, timeout=60)
        outputs = dict(line.split('=', 1) for line in output.read_text(encoding='utf-8').splitlines() if '=' in line)
        return result.returncode, outputs, result.stdout + result.stderr

    # ==================== ACCEPTED RUNS ====================

    def test_givenReleaseTagOnMain_whenGuarded_thenOutputsItsCommitTwiceAndTheCommitDateInUtc(self):
        # When
        status, outputs, log = self.run_guard()

        # Then
        self.assertEqual(0, status, log)
        self.assertEqual({'release_tag': 'v0.3.3', 'release_sha': self.tag_sha, 'docs_sha': self.tag_sha,
                          'build_date': '2026-12-14T04:30:00Z'}, outputs)

    def test_givenErratumChangingOnlyPagesSamplesOrTheDeployProject_whenGuarded_thenAccepted(self):
        # Given: a later main commit that fixes a page and a sample and updates the deploy project's Wrangler
        self.write('docs-site/src/content/docs/index.mdx', 'fixed\n')
        self.write('docs-site/samples/curl/x.sh', 'fixed\n')
        self.write('docs-site/deploy/package.json', '{}\n')
        erratum = self.commit('erratum')
        self.publish()

        # When
        status, outputs, log = self.run_guard(docs_commit=erratum)

        # Then
        self.assertEqual(0, status, log)
        self.assertEqual((self.tag_sha, erratum), (outputs['release_sha'], outputs['docs_sha']))

    # ==================== REFUSALS ====================

    def test_givenMalformedInputs_whenGuarded_thenRefusedWithoutOutputs(self):
        cases = {
            'release_tag must be vX.Y.Z': ('v0.3', ''),
            'release_tag must be vX.Y.Z ': ('v0.3.3; echo injected', ''),
            'docs_commit must be empty or a full lower-case commit SHA': ('v0.3.3', 'ABCDEF' + '0' * 34),
            'docs_commit must be empty or a full lower-case commit SHA ': ('v0.3.3', 'main'),
            'there is no tag v9.9.9': ('v9.9.9', ''),
            'is not a commit of the repository': ('v0.3.3', 'a' * 40),
        }
        for expected, (tag, commit) in cases.items():
            with self.subTest(expected):
                # When
                status, outputs, log = self.run_guard(tag, commit)

                # Then
                self.assertNotEqual(0, status, log)
                self.assertIn(expected.strip(), log)
                self.assertNotIn('injected', log.replace('v0.3.3; echo injected', ''))
                self.assertEqual({}, outputs)

    def test_givenTagOrErratumOffMain_whenGuarded_thenRefused(self):
        # Given: a tag on a side branch, and a commit only on that branch
        self.git('checkout', '-q', '-b', 'side')
        self.write('docs-site/src/content/docs/index.mdx', 'side\n')
        side = self.commit('side')
        self.git('tag', 'v0.3.4')
        self.git('checkout', '-q', 'main')

        # Then
        self.assertIn('v0.3.4 is not on main', self.run_guard('v0.3.4')[2])
        self.assertIn(f'docs_commit {side} is not on main', self.run_guard('v0.3.3', side)[2])

    def test_givenErratumOutsidePagesAndSamples_whenGuarded_thenRefusedNamingTheFile(self):
        # Given: a main commit that changes a check script of the site
        self.write('docs-site/scripts/lint.ts', 'weakened\n')
        script = self.commit('script change')
        self.publish()

        # When
        status, _, log = self.run_guard(docs_commit=script)

        # Then
        self.assertNotEqual(0, status, log)
        self.assertIn('an erratum changes only docs-site/src/content/ and docs-site/samples/, not: docs-site/scripts/lint.ts', log)

    def test_givenDocsCommitEarlierThanTheTag_whenGuarded_thenRefused(self):
        # Given: a first commit, then the tagged commit on top of it
        base = self.git('rev-parse', 'HEAD')
        self.write('docs-site/src/content/docs/index.mdx', 'next\n')
        self.commit('next release')
        self.git('tag', 'v0.3.5')
        self.publish()

        # When
        status, _, log = self.run_guard('v0.3.5', base)

        # Then
        self.assertNotEqual(0, status, log)
        self.assertIn(f'docs_commit {base} is not later than v0.3.5', log)

    def test_givenTreeWithoutStepDd5_whenGuarded_thenRefusedNamingTheMissingFile(self):
        # Given: an older release whose tree has no deploy contract
        self.git('rm', '-q', 'docs-site/scripts/check-deployment.ts')
        self.commit('older tree')
        self.git('tag', 'v0.2.9')
        self.publish()

        # When
        status, _, log = self.run_guard('v0.2.9')

        # Then
        self.assertNotEqual(0, status, log)
        self.assertIn('has no docs-site/scripts/check-deployment.ts; only a release with step DD.5 can be deployed', log)


if __name__ == '__main__':
    unittest.main()
