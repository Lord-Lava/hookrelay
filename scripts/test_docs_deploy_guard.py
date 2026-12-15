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
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

import test_ci_cache_workflows as reader

DD5_FILES = ('docs-site/scripts/build-release.sh', 'docs-site/scripts/check-deployment.ts', 'docs-site/src/launch.ts')
IDENTITY = {'GIT_AUTHOR_NAME': 'Test', 'GIT_AUTHOR_EMAIL': 'test@example.invalid',
            'GIT_COMMITTER_NAME': 'Test', 'GIT_COMMITTER_EMAIL': 'test@example.invalid',
            'GIT_AUTHOR_DATE': '2026-12-14T10:00:00+05:30', 'GIT_COMMITTER_DATE': '2026-12-14T10:00:00+05:30'}


LAUNCH_TS = '// Whether the developer documentation has launched.\nexport const launched = {};\n'


def launch_record(passed=12, verdict='PASS', review='APPROVE by A. Reviewer on 2026-12-20',
                  naming='the name stays HookRelay, on 2026-12-19', extra_rows=(), extra_lines=()):
    """A launch record with `passed` of the 12 criteria at PASS, its verdict, naming and review lines."""
    rows = [f'| {number} | Criterion {number}. | Evidence. | {"PASS" if number <= passed else "Pending (deployment)"} |' for number in range(1, 13)]
    return '\n'.join(['# Launch record', '', f'Verdict: {verdict}', *extra_lines, '',
                      f'Naming decision (#75): {naming}' if naming else 'Naming decision (#75): not yet', '',
                      '| # | Criterion | Evidence | State |', '|---|---|---|---|', *rows, *extra_rows, '',
                      f'Independent review: {review}' if review else 'Independent review: not yet', ''])


def as_filled(template, filled=True):
    """The committed record's structure with every criterion, the verdict, the naming decision and the
    review set to passed (filled) or to not run, whatever state is committed (security review blocker)."""
    state = 'PASS' if filled else 'Pending'
    text = re.sub(r'(?m)^(\| (?:1[0-2]|[1-9]) \|.*\| )[^|]+( \|)$', rf'\g<1>{state}\2', template)
    text = re.sub(r'(?m)^Verdict: .*$', f'Verdict: {"PASS" if filled else "NOT RUN"}', text)
    text = re.sub(r'(?m)^Naming decision \(#75\): .*$',
                  'Naming decision (#75): the name stays HookRelay, on 2026-12-19' if filled else 'Naming decision (#75): not yet', text)
    return re.sub(r'(?m)^Independent review: .*$',
                  'Independent review: APPROVE by A. Reviewer on 2026-12-20' if filled else 'Independent review: not yet', text)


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
        self.write('docs-site/src/launch.ts', LAUNCH_TS.format('false'))
        self.write('docs/verification/developer-docs-launch.md', launch_record(passed=0, verdict='NOT RUN', review=None))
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

    def run_guard(self, release_tag='v0.3.3', docs_commit='', first_deploy='false'):
        output = Path(self.directory.name) / 'output'
        output.write_text('', encoding='utf-8')
        environment = dict(os.environ, RELEASE_TAG=release_tag, DOCS_COMMIT=docs_commit, FIRST_DEPLOY=first_deploy,
                           GITHUB_OUTPUT=str(output))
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


    # ==================== THE LAUNCH ERRATUM (DD.6) ====================

    def launch(self, launched='true', record=None, extra=None):
        """A main commit after the tag that sets the launch state, with the launch record."""
        self.write('docs-site/src/launch.ts', extra if extra is not None else LAUNCH_TS.format(launched))
        self.write('docs/verification/developer-docs-launch.md', record if record is not None else launch_record())
        erratum = self.commit('launch')
        self.publish()
        return erratum

    def test_givenLaunchErratumWithAPassedApprovedRecord_whenGuarded_thenAcceptedWithoutANewRelease(self):
        # Given: the only non-content change since the tag is launched = false -> true
        erratum = self.launch()

        # When
        status, outputs, log = self.run_guard(docs_commit=erratum)

        # Then
        self.assertEqual(0, status, log)
        self.assertEqual(erratum, outputs['docs_sha'])
        self.assertIn('a launch erratum', log)

    def test_givenLaunchErratumWithoutAFullyPassedApprovedRecord_whenGuarded_thenRefused(self):
        cases = {
            "the launch record does not say 'Verdict: PASS' exactly once": launch_record(verdict='NOT RUN'),
            'the launch record has no single independent APPROVE': launch_record(review=None),
            'the launch record has criteria of Section 12 that are not at PASS': launch_record(passed=11),
        }
        for expected, record in cases.items():
            with self.subTest(expected):
                self.tearDown()
                self.setUp()
                status, _, log = self.run_guard(docs_commit=self.launch(record=record))
                self.assertNotEqual(0, status, log)
                self.assertIn(expected, log)

    def test_givenLaunchFileChangedOtherwiseOrBackToFalse_whenGuarded_thenRefused(self):
        # Given: a launch.ts change that is more than the one line
        status, _, log = self.run_guard(docs_commit=self.launch(extra=LAUNCH_TS.format('true') + 'export const also = 1;\n'))
        self.assertNotEqual(0, status, log)
        self.assertIn("a launch erratum changes only the line 'export const launched = false;'", log)

        # And: a release tagged after the launch, and an erratum that would unlaunch it
        self.tearDown()
        self.setUp()
        self.write('docs-site/src/launch.ts', LAUNCH_TS.format('true'))
        self.commit('launched release')
        self.git('tag', 'v0.4.1')
        status, _, log = self.run_guard('v0.4.1', self.launch(launched='false'))
        self.assertNotEqual(0, status, log)
        self.assertIn("a launch erratum changes only the line 'export const launched = false;'", log)

    def test_givenLaunchStateChangedAndChangedBackSinceTheTag_whenGuarded_thenRefused(self):
        # Given: a launch erratum on main, then a later main commit that sets it back to false
        self.launch()
        unlaunched = self.launch(launched='false')

        # When
        status, _, log = self.run_guard(docs_commit=unlaunched)

        # Then
        self.assertNotEqual(0, status, log)
        self.assertIn('the launch state changed since v0.3.3 and was set back; an erratum never unlaunches', log)

    def test_givenTheCommittedLaunchRecord_whenUnfilledOrFilledIn_thenRefusedOrAccepted(self):
        # Given: the repository's own record, normalised both ways whatever state it is committed in
        template = (Path(__file__).resolve().parent.parent / 'docs' / 'verification' / 'developer-docs-launch.md').read_text(encoding='utf-8')

        # Then
        status, _, log = self.run_guard(docs_commit=self.launch(record=as_filled(template, filled=False)))
        self.assertNotEqual(0, status, log)
        self.tearDown()
        self.setUp()
        status, _, log = self.run_guard(docs_commit=self.launch(record=as_filled(template, filled=True)))
        self.assertEqual(0, status, log)

    # ==================== THE LAUNCH ERRATUM: REVIEW FIXES ====================

    def test_givenLaunchFileWithAnExtraLineThatADiffFilterWouldDrop_whenGuarded_thenRefused(self):
        # Given: an added line starting with "++ " (a JavaScript prefix increment runs any expression)
        status, _, log = self.run_guard(docs_commit=self.launch(extra=LAUNCH_TS.format('true') + "++ globalThis[(console.log('x'), 'y')];\n"))
        self.assertNotEqual(0, status, log)
        self.assertIn("a launch erratum changes only the line 'export const launched = false;'", log)

    def test_givenRecordWithADuplicateRowTwoVerdictsOrNoNamingDecision_whenGuarded_thenRefused(self):
        cases = {
            'exactly one row for each of the 12 criteria': launch_record(passed=11, extra_rows=('| 12 | Again. | Evidence. | PASS |',)),
            "does not say 'Verdict: PASS' exactly once": launch_record(verdict='NOT RUN', extra_lines=('Verdict: PASS',)),
            'does not record the naming decision (#75)': launch_record(naming=None),
        }
        for expected, record in cases.items():
            with self.subTest(expected):
                self.tearDown()
                self.setUp()
                status, _, log = self.run_guard(docs_commit=self.launch(record=record))
                self.assertNotEqual(0, status, log)
                self.assertIn(expected, log)

    def test_givenLaunchedMain_whenTheTagOrAnEarlierErratumIsDeployed_thenRefusedAsAnUnlaunch(self):
        # Given: a content erratum, then the launch erratum, on main
        self.write('docs-site/src/content/docs/index.mdx', 'fixed\n')
        earlier = self.commit('content erratum')
        self.launch()

        # Then: neither the tag itself nor the earlier erratum may deploy launched = false now
        for docs_commit in ('', earlier):
            with self.subTest(docs_commit=docs_commit):
                status, _, log = self.run_guard(docs_commit=docs_commit)
                self.assertNotEqual(0, status, log)
                self.assertIn('main is launched; deploying launched = false would unlaunch the site', log)

    def test_givenTagThatIsAlreadyLaunched_whenGuardedWithAnUnfilledRecord_thenRefused(self):
        # Given: a release tagged with launched = true while the launch record is not filled in
        self.write('docs-site/src/launch.ts', LAUNCH_TS.format('true'))
        self.commit('launched release')
        self.git('tag', 'v0.4.1')
        self.publish()

        # When
        status, _, log = self.run_guard('v0.4.1')

        # Then
        self.assertNotEqual(0, status, log)
        self.assertIn("the launch record does not say 'Verdict: PASS' exactly once", log)

    def test_givenTagWhoseLaunchFileSaysTrueInAnotherForm_whenGuarded_thenRefused(self):
        # Given: forms the build evaluates as launched (or cannot be sure about) that a line match misses
        forms = {
            'a space before the semicolon': 'export const launched = true ;\n',
            'a trailing comment': 'export const launched = true; // launched\n',
            'split over two lines': 'export const launched =\n  true;\n',
            'the canonical line hidden in a block comment': '/*\nexport const launched = false;\n*/ export const launched = true;\n',
        }
        for case, body in forms.items():
            with self.subTest(case):
                self.tearDown()
                self.setUp()
                self.write('docs-site/src/launch.ts', '// Whether the developer documentation has launched.\n' + body)
                self.commit('launched release')
                self.git('tag', 'v0.4.1')
                self.publish()

                # When
                status, _, log = self.run_guard('v0.4.1')

                # Then
                self.assertNotEqual(0, status, log)
                self.assertIn('must hold only // comment lines, blank lines and exactly one line export const launched', log)

    def test_givenRecordWithLooselyFormattedOrPlaceholderLines_whenGuarded_thenRefused(self):
        cases = {
            "does not say 'Verdict: PASS' exactly once": launch_record(extra_lines=('**Verdict:** FAIL',)),
            'exactly one row for each of the 12 criteria': launch_record(extra_rows=('|  3 | Again. | Evidence. | FAIL |',)),
            'does not record the naming decision (#75) exactly once': launch_record(naming='DECISION, on 2026-12-19'),
            'has no single independent APPROVE': launch_record(review='APPROVE by NAME on 2026-12-20'),
        }
        for expected, record in cases.items():
            with self.subTest(expected):
                self.tearDown()
                self.setUp()
                status, _, log = self.run_guard(docs_commit=self.launch(record=record))
                self.assertNotEqual(0, status, log)
                self.assertIn(expected, log)

    # ==================== THE FIRST DEPLOY (first_deploy input) ====================

    def test_givenFirstDeployOfTheTagItself_whenGuarded_thenAccepted(self):
        # When
        status, outputs, log = self.run_guard(first_deploy='true')

        # Then
        self.assertEqual(0, status, log)
        self.assertEqual(self.tag_sha, outputs['docs_sha'])

    def test_givenFirstDeployWithAnErratumDocsCommit_whenGuarded_thenRefused(self):
        # Given: an erratum commit on main
        self.write('docs-site/src/content/docs/index.mdx', 'fixed\n')
        erratum = self.commit('content erratum')

        # When
        status, _, log = self.run_guard(docs_commit=erratum, first_deploy='true')

        # Then
        self.assertNotEqual(0, status, log)
        self.assertIn('first_deploy deploys the release tag itself; it refuses a docs_commit', log)

    def test_givenFirstDeployThatIsNotABoolean_whenGuarded_thenRefused(self):
        for value in ('', 'yes', 'True', 'true '):
            with self.subTest(value=value):
                status, _, log = self.run_guard(first_deploy=value)
                self.assertNotEqual(0, status, log)
                self.assertIn('first_deploy must be true or false', log)

if __name__ == '__main__':
    unittest.main()
